package net.pocketnai.ui.comic

import android.graphics.BitmapFactory
import java.io.File
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import net.pocketnai.data.comic.ComicStore
import net.pocketnai.domain.chat.*
import net.pocketnai.domain.comic.*

enum class ComicReview { Cancel, Text, Vision }

data class ArtChange(
    val title: String, val page: Int, val panel: Int?, val refId: String?, val before: String, val after: String?,
)

/** One turn. Approvals, revisions and image bytes never carry over to another turn. */
class ComicAgent internal constructor(
    private val store: ComicStore,
    private val resolve: (String) -> File,
    private val allowed: suspend (List<String>) -> Boolean,
) {
    private val approvals = mutableMapOf<String, ComicReview>()
    private val scriptApprovals = mutableMapOf<String, ComicReview>()
    private val edits = mutableSetOf<JsonObject>()
    private val versions = java.util.concurrent.ConcurrentHashMap<String, Pair<String, ComicPage>>()
    private val previews = ReviewBuffer(allowed)
    private val editsPerPage = mutableMapOf<Pair<String, String>, Int>()
    private val zooms = mutableMapOf<String, Int>()
    private val imageAccess = mutableMapOf<String, Boolean>()
    private val json = Json { encodeDefaults = true }

    internal suspend fun ready() {
        if (withTimeoutOrNull(5000) { store.books.filterNotNull().first() } == null)
            throw ChatFailure("漫画草稿暂不可用")
    }

    internal suspend fun arrangeShared(snapshot: List<ComicBook>, change: ComicProjectTools.Change) {
        store.arrange(snapshot, change.target, change.updated, change.source)
    }

    internal fun save(plan: ComicPlan, images: List<ChatImage>) = plan.assemble(images).also(store::save)

    internal val shelf get() = store.books
    internal var otherPlans: suspend (String) -> Set<String> = { emptySet() }

    internal fun issueRevision(page: ComicPage): String = UUID.randomUUID().toString().also {
        versions[page.id] = it to page
    }

    internal suspend fun checkAppend(bookId: String, expected: List<String>, starter: ComicPage?) {
        if (bookId in otherPlans("mcp")) throw ChatFailure("请先在绘伴完成已有漫画计划")
        val current = shelf.value?.find { it.id == bookId }
        if (starter != null && current?.pages?.singleOrNull() != starter) throw ChatFailure("空白首页已修改，请重新检查")
        if ((current == null) != expected.isEmpty() || current?.pages.orEmpty().map { it.id } != expected)
            throw ChatFailure("漫画已删除或页序已变化，请重新检查")
    }

    internal suspend fun addPages(draft: ComicBook, expected: List<String>, starter: ComicPage?, active: () -> Boolean) {
        checkAppend(draft.id, expected, starter)
        checkArtwork(draft.pages)
        store.addPages(draft, expected, starter, active)
    }

    private suspend fun checkArtwork(pages: List<ComicPage>) {
        val paths = pages.flatMap { it.paths }.filter { it.isNotBlank() }.distinct()
        if (!allowed(paths)) throw ChatFailure("当前页面受 SFW 模式保护")
        withContext(Dispatchers.IO) {
            for (path in paths) {
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(resolve(path).path, bounds)
                if (bounds.outWidth <= 0 || bounds.outHeight <= 0) throw ChatFailure("漫画底图已失效")
            }
        }
    }

    internal fun checkRevision(page: ComicPage, revision: String) {
        if (versions[page.id] != (revision to page)) throw ChatFailure("请重新读取该页后按最新版本修改")
    }

    internal suspend fun replaceSharedArtwork(
        snapshot: List<ComicBook>, book: ComicBook, updated: ComicBook, numbers: Set<Int>, active: () -> Boolean,
    ) {
        val before = numbers.map { book.pages[it - 1] }
        if (!allowed(before.flatMap { it.paths })) throw ChatFailure("当前页面受 SFW 模式保护")
        checkArtwork(numbers.map { updated.pages[it - 1] })
        if (book.id in otherPlans("mcp")) throw ChatFailure("请先在绘伴完成已有漫画计划")
        withContext(Dispatchers.Main.immediate) {
            if (!active()) throw ChatFailure("本次授权或漫画状态已变化，请重新读取")
            store.arrange(snapshot, book, updated, null)
        }
        before.forEach { versions.remove(it.id) }
    }

    internal suspend fun changeSharedPage(
        snapshot: List<ComicBook>, book: ComicBook, number: Int, updated: ComicBook,
        source: ComicBook?, active: () -> Boolean,
    ): Pair<JsonObject, List<Pair<String, String>>> {
        val old = book.pages[number - 1]
        val next = checkNotNull(updated.arrangement).replacement
        if (!allowed(old.paths)) throw ChatFailure("当前页面受 SFW 模式保护")
        val proof = next?.let {
            checkArtwork(listOf(it))
            pageProof("${book.id} 第${number}页", old, it, null, resolve) {
                shelf.value?.find { b -> b.id == book.id }?.pages?.getOrNull(number - 1) == it
            }
        }
        val metadata = withContext(Dispatchers.Default) {
            buildJsonObject { if (next != null) pageDetails(next) }
        }
        if (proof != null && !allowed(proof.paths)) throw ChatFailure("校样受 SFW 模式保护")
        withContext(Dispatchers.Main.immediate) {
            if (!active()) throw ChatFailure("本次授权或漫画状态已变化，请重新读取")
            store.arrange(snapshot, book, updated, source)
        }
        versions.remove(old.id)
        if (next == null || proof == null) return metadata to emptyList()
        val revision = issueRevision(next)
        previews.add(next.id, proof)
        return try {
            JsonObject(metadata + ("revision" to JsonPrimitive(revision))) to takeToolImages()
        } finally { forgetPreviews() }
    }

    private suspend fun pendingBooks(chat: ChatConversation): Set<String> {
        val pending = chat.entries.asSequence().flatMap { it.allNestedEntries() }
            .mapNotNull { it.comicQueue?.work?.bookId }.toSet()
        if (chat.entries.none { it.linkedComicIds.isNotEmpty() }) return pending
        return pending + otherPlans(chat.id)
    }

    internal fun currentBook(chat: ChatConversation): ComicBook? {
        val linked = chat.entries.asReversed().asSequence().flatMap { it.comicIds.asReversed() }.toSet()
        val books = store.books.value.orEmpty().filter { it.id in linked }
        val latest = linked.firstNotNullOfOrNull { id -> books.find { it.id == id } } ?: return null
        if (chat.entries.lastOrNull { it.comicIds.isNotEmpty() }?.linkedComicIds?.lastOrNull() == latest.id)
            return latest
        // The second volume may be the latest tool result even after a manual merge.
        return books.find { book -> book.pages.any { it.sourceBookId == latest.id } } ?: latest
    }

    internal fun projectGuide(chat: ChatConversation) = buildString {
        val picked = chat.entries.lastOrNull { it.role == "user" }?.linkedComicIds.orEmpty()
        if (picked.isNotEmpty()) append("本轮用户按顺序选中 book_id：${picked.joinToString()}。优先使用这些作品。")
        currentBook(chat)?.let { append("当前漫画 book_id=${it.id}，已有 ${it.pages.size} 页，续篇从第 ${it.pages.size + 1} 页开始。") }
    }

    internal data class ProjectResult(val data: String, val notice: String, val bookId: String? = null)

    internal suspend fun project(
        call: ToolCall, chat: ChatConversation,
        confirm: suspend (List<ArtChange>) -> Boolean = { false },
    ): ProjectResult {
        ready()
        val snapshot = checkNotNull(store.books.value)
        val linked = ComicProjectTools.linked(chat, snapshot)
        val paused = pendingBooks(chat)
        val current = currentBook(chat)
        val args = ComicTools.parse { Json.parseToJsonElement(call.arguments).jsonObject }
        if (call.name == ComicProjectTools.LIST) {
            if (args.isNotEmpty()) throw ChatFailure("查看作品无需参数")
            val data = withContext(Dispatchers.Default) {
                val books = ComicProjectTools.describe(linked, current, paused)
                val refs = chat.availableReferenceImages().filter { it.source == "generated" }.takeLast(ArtworkRequest.MAX)
                JsonObject(books + ("generated_refs" to JsonArray(refs.map { JsonPrimitive(it.refId) })))
            }
            return ProjectResult(data.toString(), "本对话共 ${linked.size} 本漫画")
        }
        val delete = call.name == ComicProjectTools.DELETE
        if (delete || (call.name == ComicProjectTools.EDIT && args.string("action") == "replace")) {
            val target = linked.singleOrNull { it.id == args.string("book_id") }
                ?: throw ChatFailure("请使用本对话中有效的漫画编号")
            if (target.id in paused) throw ChatFailure("请先完成待续画的漫画计划")
            if (withContext(Dispatchers.Default) { target.orderRevision() } != args.string("order_revision"))
                throw ChatFailure("漫画已变化，请用 list_comics 获取最新版本")
            val changes: List<ArtChange>
            val updated: ComicBook
            if (delete) {
                if (args.keys != setOf("book_id", "order_revision", "page")) throw ChatFailure("删页参数有误")
                val number = (args["page"] as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull
                    ?.takeIf { it in 1..target.pages.size } ?: throw ChatFailure("漫画页码无效")
                if (target.pages.size == 1) throw ChatFailure("至少保留一页")
                changes = listOf(ArtChange(target.title, number, null, null, target.pages[number - 1].paths.first(), null))
                updated = target.changePage(number, null)
            } else {
                val swaps = ArtworkRequest.parse(args)
                val refs = chat.availableReferenceImages().filter { it.source == "generated" }.associate { it.refId to it.relativePath }
                updated = target.swapArtwork(swaps, refs)
                changes = swaps.map {
                    val before = target.pages[it.page - 1].paths[(it.panel ?: 1) - 1]
                    ArtChange(target.title, it.page, it.panel, it.ref, before, refs.getValue(it.ref))
                }
            }
            val numbers = changes.map { it.page }.distinct()
            val originals = numbers.flatMap { target.pages[it - 1].paths }
            suspend fun checkAccess() {
                if (!allowed(originals)) throw ChatFailure("当前页面受 SFW 模式保护")
                if (!delete) checkArtwork(numbers.map { updated.pages[it - 1] })
            }
            checkAccess()
            if (!edits.add(args)) throw ChatFailure("本轮已处理相同请求，请勿重复执行")
            if (!confirm(changes)) throw ChatFailure("已取消本次修改，请勿重试")
            if (target.id in pendingBooks(chat)) throw ChatFailure("漫画正在续画，未修改页面")
            checkAccess()
            currentCoroutineContext().ensureActive()
            store.arrange(snapshot, target, updated, null)
            versions.clear()
            previews.clear()
            val data = buildJsonObject {
                put("status", "succeeded"); put("book_id", target.id); put("pages", updated.pages.size)
                if (delete) put("deleted_page", numbers.single())
                else put("replaced_pages", JsonArray(numbers.map(::JsonPrimitive)))
            }
            val notice = if (delete) "已删除第 ${numbers.single()} 页" else "已替换 ${numbers.size} 页 · ${changes.size} 处底图"
            return ProjectResult(data.toString(), notice, target.id)
        }
        if (call.name != ComicProjectTools.EDIT) throw ChatFailure("不支持该操作")
        val picked = chat.entries.lastOrNull { it.role == "user" }?.linkedComicIds.orEmpty()
        val change = ComicTools.parse {
            ComicProjectTools.plan(args, linked, current, paused, picked)
        }
        if (!edits.add(args)) throw ChatFailure("本轮已处理相同的整理请求，请勿重复执行")
        currentCoroutineContext().ensureActive()
        store.arrange(snapshot, change.target, change.updated, change.source)
        versions.clear()
        previews.clear()
        val updated = change.updated
        val data = buildJsonObject {
            put("status", "succeeded"); put("book_id", updated.id); put("title", updated.title)
            put("pages", updated.pages.size); put("next_page", updated.pages.size + 1)
            put("message", change.message)
            change.source?.let {
                put("source_preserved", true)
                put("first_page", updated.pages.indexOfFirst { page -> page.id == updated.lastPage } + 1)
                put("added_pages", updated.pages.size - change.target.pages.size)
            }
        }
        return ProjectResult(data.toString(), change.message, updated.id)
    }

    internal suspend fun prepareQueue(
        plan: ComicPlan, chat: ChatConversation, images: ChatImageGenerator,
    ): ComicCheckpoint {
        val previous = plan.appendTo?.let { id ->
            if (chat.entries.none { id in it.comicIds }) throw ChatFailure("只能向本对话的漫画追加页面")
            if (id in pendingBooks(chat)) throw ChatFailure("请先在原对话完成已有计划")
            store.books.value?.find { it.id == id } ?: throw ChatFailure("漫画已删除")
        }
        val draft = if (previous == null) plan.draft else plan.draft.copy(id = previous.id, title = previous.title)
        val base = images.currentParams()
        val refs = chat.availableReferenceImages().associate { it.refId to it.relativePath }
        val parsed = withContext(Dispatchers.Default) { plan.parseItems(base, refs) }
        val prepared = images.prepare(parsed.map { it.params })
        val items = parsed.mapIndexed { i, item -> item.copy(params = prepared[i]) }
        return ComicCheckpoint(ComicWork(chat.id, draft, plan.mode, previous?.pages.orEmpty().map { it.id }, items))
    }

    internal fun validate(queue: ComicCheckpoint) = store.validate(queue)
    internal suspend fun attach(queue: ComicCheckpoint) = store.append(queue)

    internal suspend fun takePreviews() = previews.take()

    internal suspend fun takeToolImages() = previews.takeImages(remember = false)
    internal fun forgetPreviews() = previews.clear()

    internal suspend fun checkSource(source: ChatReferenceCandidate) {
        if (!allowed(listOf(source.relativePath))) throw ChatFailure("图片受 SFW 模式保护")
        if (!resolve(source.relativePath).isFile) throw ChatFailure("图片已失效")
    }

    internal suspend fun inspectImage(
        source: ChatReferenceCandidate, region: Area?, before: ChatReferenceCandidate? = null,
        approved: Boolean = false, confirm: suspend () -> Boolean = { false },
    ) {
        val path = source.relativePath
        checkSource(source)
        if (!previews.hasRoom(path)) throw ChatFailure("本批最多四张，请分批查看")
        if (approved) imageAccess[path] = true
        if (!imageAccess.getOrPut(path) { confirm() }) {
            previews.clear()
            throw ChatFailure("用户未授权查看图片，请勿重试")
        }
        if ((zooms[path] ?: 0) >= 4) throw ChatFailure("本轮已查看该图四次")
        checkSource(source)
        if (before != null) checkSource(before)
        val proof = makeProof(source.refId, listOfNotNull(path, before?.relativePath), region,
            before?.let { ref -> { decodeReviewImage(resolve(ref.relativePath)) } },
            { decodeReviewImage(resolve(path)) })
        previews.add(path, proof)
        zooms[path] = (zooms[path] ?: 0) + 1
    }

    private suspend fun outline(
        call: ToolCall, chat: ChatConversation, approve: suspend (String, Int) -> ComicReview,
    ): Pair<String, String> {
        ready()
        val args = ComicTools.parse {
            Json.parseToJsonElement(call.arguments).jsonObject.also {
                require(it.keys.all { key -> key == "book_id" || key == "first_page" })
            }
        }
        val book = if ("book_id" in args) {
            ComicProjectTools.linked(chat, store.books.value.orEmpty()).find { it.id == args.string("book_id") }
        } else currentBook(chat)
        if (book == null) throw ChatFailure("请先关联漫画")
        val start = ComicTools.parse {
            args["first_page"]?.jsonPrimitive?.let { require(!it.isString); it.int }
        } ?: (book.pages.size - 3).coerceAtLeast(1)
        if (start !in 1..book.pages.size) throw ChatFailure("漫画页码无效")
        val pages = book.pages.drop(start - 1).take(4)
        val review = approvals[book.id] ?: scriptApprovals.getOrPut(book.id) { approve(book.title, book.pages.size) }
        if (review == ComicReview.Cancel) throw ChatFailure("已取消读取，请勿重试")
        if (!allowed(pages.flatMap { it.paths })) throw ChatFailure("当前页面受 SFW 模式保护")
        if (store.books.value?.find { it.id == book.id } != book) throw ChatFailure("漫画已变化，请重新读取")
        return book.id to buildJsonObject {
            put("book_id", book.id); put("pages", book.pages.size); put("style", book.style.take(800))
            put("review", "text_only"); put("next_page", book.pages.size + 1)
            put("outline", buildJsonArray {
                pages.forEachIndexed { i, page ->
                    add(buildJsonObject {
                        put("page", start + i); put("layout", page.layout.name.lowercase())
                        put("right_to_left", page.rightToLeft)
                        put("scenes", page.activeScenes.joinToString(" / ").take(480))
                        put("dialogue", page.overlays.joinToString(" / ") {
                            if (it.speaker.isBlank()) it.text else "${it.speaker}：${it.text}"
                        }.take(300))
                    })
                }
            })
        }.toString()
    }

    internal suspend fun handle(
        call: ToolCall, chat: ChatConversation,
        confirmReplacement: suspend (ArtChange) -> Boolean = { false },
        canCommit: () -> Boolean = { true },
        approve: suspend (String, Int) -> ComicReview,
    ): Pair<String, String> {
        if (call.name == ComicProjectTools.OUTLINE) return outline(call, chat, approve)
        val zoom = if (call.name == ReviewTools.REGION)
            ComicTools.parse { json.decodeFromString<ReviewTools.Zoom>(call.arguments) } else null
        val replacement = if (call.name == ComicTools.REPLACE)
            ComicTools.parse { Json.decodeFromString<ComicReplacement>(call.arguments) } else null
        val req = zoom?.let { ComicEdit(it.book_id, it.page) } ?: replacement?.let { ComicEdit(it.book_id, it.page, it.revision) }
            ?: ComicTools.parse { Json.decodeFromString<ComicEdit>(call.arguments) }
        val edit = call.name == ComicTools.LETTER || replacement != null
        if (chat.entries.none { req.book_id in it.comicIds }) throw ChatFailure("仅可访问本对话关联的漫画")
        ready()
        val book = store.books.value?.find { it.id == req.book_id } ?: throw ChatFailure("漫画已删除")
        val page = book.pages.getOrNull(req.page - 1) ?: throw ChatFailure("漫画页码无效")
        if (page.bakedLetters && edit) throw ChatFailure("原图文字无法分层编辑")
        if (edit && versions[page.id] != (req.revision to page)) throw ChatFailure("请重新读取该页后按最新版本修改")
        val review = approvals.getOrPut(book.id) { approve(book.title, book.pages.size) }
        if (review != ComicReview.Vision) previews.clear()
        if (review == ComicReview.Cancel) throw ChatFailure("已取消排字，请勿重试")
        val vision = review == ComicReview.Vision
        if (zoom != null && !vision) throw ChatFailure("本轮仅排字，未授权发送校样")
        if (zoom != null && (zooms[page.id] ?: 0) >= 4) throw ChatFailure("本轮该页放大次数已用完")
        if (vision && !previews.hasRoom(page.id)) throw ChatFailure("请先检查本轮四张校样")
        val editKey = page.id to call.name
        val count = editsPerPage[editKey] ?: 0
        if (edit && vision && count >= 1 + ReviewTools.MAX_CORRECTIONS)
            throw ChatFailure("该页已复核修正两次，停止修改并报告剩余问题")
        if (!allowed(page.paths)) throw ChatFailure("当前页面受 SFW 模式保护")
        val updated = when {
            replacement != null -> replaceArt(book.title, page, replacement, chat, confirmReplacement)
            edit -> withContext(Dispatchers.Default) { ComicTools.parse { fitLetters(page, req) } }
            else -> page
        }
        val revision = if (zoom != null) versions[page.id]?.takeIf { it.second == page }?.first
            ?: UUID.randomUUID().toString() else UUID.randomUUID().toString()
        val proof = if (vision) pageProof("${book.id} 第${req.page}页", page, updated, zoom?.region, resolve) {
            store.books.value?.find { it.id == book.id }?.pages?.getOrNull(req.page - 1) == updated
        } else null
        val reply = withContext(Dispatchers.Default) {
            buildJsonObject {
                put("book_id", book.id); put("page", req.page); put("revision", revision)
                pageDetails(updated)
                if (replacement != null) {
                    put("ref_id", replacement.ref_id)
                    replacement.panel?.let { put("panel", it) }
                }
                put("review", if (vision) "preview_attached" else "text_only 未看图，不可声称已检查画面")
                if (vision && edit) put("corrections_left", ReviewTools.MAX_CORRECTIONS - count)
            }.toString()
        }
        currentCoroutineContext().ensureActive()
        if (!canCommit()) throw ChatFailure("本次授权已结束")
        if (replacement != null) {
            val snapshot = store.books.value ?: throw ChatFailure("漫画暂不可用")
            store.arrange(snapshot, book, book.changePage(req.page, updated), null)
        } else if (edit && !store.replacePage(book.id, req.page - 1, page, updated))
            throw ChatFailure("漫画已修改，请重新读取")
        if (!edit && store.books.value?.find { it.id == book.id }?.pages?.getOrNull(req.page - 1) != page)
            throw ChatFailure("页面已变化，请重新读取")
        versions[page.id] = revision to updated
        if (proof != null) {
            if (edit) editsPerPage[editKey] = count + 1
            if (zoom != null) zooms[page.id] = (zooms[page.id] ?: 0) + 1
            previews.add(page.id, proof)
        }
        return book.id to reply
    }

    private fun JsonObjectBuilder.pageDetails(page: ComicPage) {
        if (page.bakedLetters) put("baked_letters", true)
        put("layout", page.layout.name.lowercase()); put("right_to_left", page.rightToLeft)
        put("art", if (page.fullArt != null) "whole_page" else "assembled")
        if (page.fullArt == null) put("panels", page.paths.size)
        if (page.layout == Layout.Free) put("composition", page.composition)
        put("scenes", JsonArray(page.activeScenes.map(::JsonPrimitive)))
        put("letters", buildJsonArray {
            page.overlays.forEach { l ->
                add(buildJsonObject {
                    put("id", l.id); put("kind", l.kind.name.lowercase()); put("text", l.text)
                    put("speaker", l.speaker); put("tail", l.tail.name); put("x", l.x); put("y", l.y); put("size", l.size)
                    val area = LetterShape(l).bounds(l.x, l.y)
                    put("bounds", json.encodeToJsonElement(area))
                })
            }
        })
    }

    private suspend fun replaceArt(
        title: String, page: ComicPage, replacement: ComicReplacement, chat: ChatConversation,
        confirmReplacement: suspend (ArtChange) -> Boolean,
    ): ComicPage {
        val ref = chat.availableReferenceImages().singleOrNull {
            it.refId == replacement.ref_id && it.source == "generated"
        } ?: throw ChatFailure("请使用本对话已生成的图片编号")
        val panel = replacement.panel
        val path = ref.relativePath
        val candidate = page.withArtwork(path, panel)
        if (!allowed(candidate.paths)) throw ChatFailure("替换图受 SFW 模式保护")
        val change = ArtChange(title, replacement.page, panel, ref.refId, page.paths[(panel ?: 1) - 1], path)
        if (!confirmReplacement(change)) throw ChatFailure("已取消换图，请勿重试")
        if (!allowed(candidate.paths)) throw ChatFailure("替换图受 SFW 模式保护")
        withContext(Dispatchers.IO) {
            val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(resolve(path).path, options)
            if (options.outWidth <= 0 || options.outHeight <= 0) throw ChatFailure("替换图已失效")
        }
        return candidate
    }


}

internal fun fitLetters(page: ComicPage, request: ComicEdit): ComicPage {
    val changes = requireNotNull(request.letters)
    val touched = changes.mapNotNull { it.id } + request.remove_ids
    require(changes.isNotEmpty() || touched.isNotEmpty())
    require(touched.distinct().size == touched.size && touched.all { id -> page.letters.any { it.id == id } })
    val fixed = page.letters.filterNot { it.id in touched }
    require(fixed.size + changes.size <= 32 && request.avoid.size <= 32)
    val occupied = (request.avoid + fixed.map { LetterShape(it).bounds(it.x, it.y) }).toMutableList()
    val result = changes.map { patch ->
        val letter = patch.applyTo(page.letters.find { it.id == patch.id })
        val frame = page.frames.firstOrNull { letter.x in it.left..(it.left + it.width) && letter.y in it.top..(it.top + it.height) }
            ?: throw ChatFailure("文字中心落在分格间隙")
        // Keep displacement local. Never jump to a different panel to make a bubble fit.
        for (scale in listOf(1f, .9f, .8f, .7f)) {
            val shape = LetterShape(letter.copy(size = (letter.size * scale).coerceAtLeast(.024f)))
            for (radius in 0..4) for (dx in -radius..radius) for (dy in -radius..radius) {
                if (maxOf(kotlin.math.abs(dx), kotlin.math.abs(dy)) != radius) continue
                val x = letter.x + .035f * dx
                val y = letter.y + .024f * dy
                val area = shape.bounds(x, y)
                if (area.left < frame.left || area.top < frame.top || area.right > frame.left + frame.width ||
                    area.bottom > frame.top + frame.height || occupied.any { it.intersects(area) }) continue
                occupied += area
                return@map shape.placed(x, y)
            }
        }
        throw ChatFailure("文字与分格、保护区或其他气泡冲突，本页未修改，请换位置或调整换行")
    }
    return page.copy(letters = fixed + result)
}
