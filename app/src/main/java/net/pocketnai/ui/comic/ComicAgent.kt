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
import net.pocketnai.domain.agent.*
import net.pocketnai.domain.mcp.McpComics
import net.pocketnai.domain.mcp.McpComicPlan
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
    internal var permissions = AgentPermissionsSnapshot()
    private val approvals = mutableMapOf<String, ComicReview>()
    private val scriptApprovals = mutableMapOf<String, ComicReview>()
    private val edits = mutableSetOf<JsonObject>()
    private val versions = java.util.concurrent.ConcurrentHashMap<String, Pair<String, ComicPage>>()
    private suspend fun allowedArt(paths: List<String>) = allowed(paths.filter { it.isNotBlank() }.distinct())
    private val previews = ReviewBuffer(::allowedArt)
    private val editsPerPage = mutableMapOf<Pair<String, String>, Int>()
    private val zooms = mutableMapOf<String, Int>()
    private val imageAccess = mutableMapOf<String, Boolean>()
    private val json = Json { encodeDefaults = true }

    internal suspend fun ready() {
        if (withTimeoutOrNull(5000) { store.books.filterNotNull().first() } == null)
            throw ChatFailure("漫画草稿暂不可用")
    }

    internal fun usesArtwork(path: String) = store.usesArtwork(path)

    internal fun canUndoEdit(id: String) = store.historyState.value[id]?.canUndo == true

    internal suspend fun undoEdit(
        snapshot: List<ComicBook>, book: ComicBook, args: JsonObject, active: () -> Boolean,
    ): JsonObject {
        permissions.checkWrite(book.id)
        if (args.keys.any { it !in setOf("action", "book_id", "book_revision") } ||
            ("book_revision" in args && args["book_revision"] != JsonPrimitive(book.orderRevision())))
            throw ChatFailure("漫画已变化，请用 list_comics 获取最新版本")
        val previous = store.previousEdit(book.id) ?: throw ChatFailure("没有可撤销的编辑")
        if (!allowedArt((previous.pages + book.pages).flatMap { it.paths })) throw ChatFailure("当前页面受 SFW 模式保护")
        val updated = store.undoChecked(snapshot, previous, active)
        versions.clear()
        previews.clear()
        return buildJsonObject {
            put("status", "succeeded"); put("book_id", updated.id); put("message", "已撤销上次编辑")
            put("pages", updated.pages.size); put("book_revision", updated.orderRevision())
        }
    }

    internal suspend fun arrangeShared(
        snapshot: List<ComicBook>, change: ComicProjectTools.Change, active: () -> Boolean = { true },
    ) {
        permissions.checkWrite(change.target.id)
        if (!allowedArt((change.target.pages + change.updated.pages).flatMap { it.paths }))
            throw ChatFailure("当前页面受 SFW 模式保护")
        withContext(Dispatchers.Main.immediate) {
            if (!active()) throw ChatFailure("共享已变化，请重新检查")
            store.arrange(snapshot, change.target, change.updated, change.source)
        }
        versions.clear()
        previews.clear()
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
        if (!allowedArt(paths)) throw ChatFailure("当前页面受 SFW 模式保护")
        withContext(Dispatchers.IO) {
            for (path in paths) {
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(resolve(path).path, bounds)
                if (bounds.outWidth <= 0 || bounds.outHeight <= 0) throw ChatFailure("漫画底图已失效")
            }
        }
    }

    internal fun hasRevision(page: ComicPage, revision: String) = versions[page.id] == (revision to page)

    internal fun checkRevision(page: ComicPage, revision: String) {
        if (!hasRevision(page, revision)) throw ChatFailure("请重新读取该页后按最新版本修改")
    }

    internal suspend fun replaceSharedArtwork(
        snapshot: List<ComicBook>, book: ComicBook, updated: ComicBook, numbers: Set<Int>, active: () -> Boolean,
    ) {
        val before = numbers.map { book.pages[it - 1] }
        if (!allowedArt(before.flatMap { it.paths })) throw ChatFailure("当前页面受 SFW 模式保护")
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
        source: ComicBook?, vision: Boolean, active: () -> Boolean,
    ): JsonObject {
        val old = book.pages[number - 1]
        val next = checkNotNull(updated.arrangement).replacement
        if (!allowedArt(old.paths)) throw ChatFailure("当前页面受 SFW 模式保护")
        if (next != null) checkArtwork(listOf(next))
        val proof = next?.takeIf { vision && permissions.visionReviewEnabled }?.let {
            pageProof("${book.id} 第${number}页", old, it, null, resolve) {
                shelf.value?.find { b -> b.id == book.id }?.pages?.getOrNull(number - 1) == it
            }
        }
        val metadata = withContext(Dispatchers.Default) {
            buildJsonObject { if (next != null) pageDetails(next) }
        }
        if (proof != null && !allowedArt(proof.paths)) throw ChatFailure("校样受 SFW 模式保护")
        withContext(Dispatchers.Main.immediate) {
            if (!active()) throw ChatFailure("本次授权或漫画状态已变化，请重新读取")
            store.arrange(snapshot, book, updated, source)
        }
        versions.remove(old.id)
        if (next == null) return metadata
        if (proof != null) previews.add(next.id, proof)
        return JsonObject(metadata + ("revision" to JsonPrimitive(issueRevision(next))))
    }

    private suspend fun pendingBooks(chat: ChatConversation): Set<String> {
        val pending = chat.entries.asSequence().flatMap { it.allNestedEntries() }
            .mapNotNull { it.comicQueue?.work?.bookId }.toSet()
        if (chat.entries.none { it.comicIds.isNotEmpty() }) return pending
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
        currentBook(chat)?.let {
            val count = if (it.blankCover() == null) it.pages.size else 0
            append("当前漫画 book_id=${it.id}，已有 $count 页，续篇从第 ${count + 1} 页开始。")
        }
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
        val rawArgs = ComicTools.parse { Json.parseToJsonElement(call.arguments).jsonObject }
        if (call.name == ComicProjectTools.LIST) {
            if (rawArgs.isNotEmpty()) throw ChatFailure("查看作品无需参数")
            val data = withContext(Dispatchers.Default) {
                val books = ComicProjectTools.describe(linked, current, paused, permissions, ::canUndoEdit)
                val refs = chat.availableReferenceImages().filter { it.source == "generated" }.takeLast(ArtworkRequest.MAX)
                JsonObject(books + ("generated_refs" to JsonArray(refs.map { JsonPrimitive(it.refId) })))
            }
            return ProjectResult(data.toString(), "本对话共 ${linked.size} 本漫画")
        }
        if (call.name != AgentTools.MUTATE_COMIC) throw ChatFailure("不支持该操作")
        val args = ComicProjectTools.stripOptionalNulls(rawArgs)
        val action = args.string("action")
        val target = if ("book_id" in args) linked.singleOrNull { it.id == args.string("book_id") } else current
        val implicitPair = action == "merge" && "book_id" !in args && "source_book_id" !in args
        if (!implicitPair) {
            if (target == null) throw ChatFailure("请使用本对话中有效的漫画编号")
            permissions.checkWrite(target.id)
            if (target.id in paused) throw ChatFailure("请先完成待续画的漫画计划")
            if (action == "undo" && canUndoEdit(target.id)) {
                if (!edits.add(args)) throw ChatFailure("本轮已处理相同请求，请勿重复执行")
                val restored = undoEdit(snapshot, target, args) { true }
                return ProjectResult(restored.toString(), "已撤销上次编辑", target.id)
            }
        }
        val delete = action == "delete_page"
        if (delete || (action == "replace_art" && "replacements" in args)) {
            if (target == null) throw ChatFailure("请先关联漫画")
            val input = JsonObject(args + ("book_id" to JsonPrimitive(target.id)))
            if (withContext(Dispatchers.Default) { target.orderRevision() } != args.string("book_revision"))
                throw ChatFailure("漫画已变化，请用 list_comics 获取最新版本")
            val changes: List<ArtChange>
            val updated: ComicBook
            if (delete) {
                val mutation = ComicMutation.parse(input, target)
                mutation.revision?.let { checkRevision(mutation.old, it) }
                val number = mutation.number
                changes = listOf(ArtChange(target.title, number, null, null, target.pages[number - 1].paths.first(), null))
                updated = target.changePage(number, null)
            } else {
                val swaps = ArtworkRequest.parse(input)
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
                if (!allowedArt(originals)) throw ChatFailure("当前页面受 SFW 模式保护")
                if (!delete) checkArtwork(numbers.map { updated.pages[it - 1] })
            }
            checkAccess()
            if (!edits.add(args)) throw ChatFailure("本轮已处理相同请求，请勿重复执行")
            if (permissions.comicAccess[target.id] != ComicAccessLevel.EDIT && !confirm(changes)) throw ChatFailure("已取消本次修改，请勿重试")
            if (target.id in pendingBooks(chat)) throw ChatFailure("漫画正在续画，未修改页面")
            checkAccess()
            currentCoroutineContext().ensureActive()
            store.arrange(snapshot, target, updated, null)
            versions.clear()
            previews.clear()
            val data = buildJsonObject {
                put("status", "succeeded"); put("book_id", target.id); put("pages", updated.pages.size)
                put("book_revision", updated.orderRevision())
                if (delete) { put("deleted_page", numbers.single()); put("deleted", true) }
                else put("replaced_pages", JsonArray(numbers.map(::JsonPrimitive)))
            }
            val notice = if (delete) "已删除第 ${numbers.single()} 页" else "已替换 ${numbers.size} 页 · ${changes.size} 处底图"
            return ProjectResult(data.toString(), notice, target.id)
        }
        val picked = chat.entries.lastOrNull { it.role == "user" }?.linkedComicIds.orEmpty()
        val change = ComicTools.parse {
            ComicProjectTools.plan(args, linked, current, paused, picked)
        }
        if (!edits.add(args)) throw ChatFailure("本轮已处理相同的整理请求，请勿重复执行")
        currentCoroutineContext().ensureActive()
        arrangeShared(snapshot, change)
        val updated = change.updated
        val data = buildJsonObject {
            put("status", "succeeded"); put("book_id", updated.id); put("title", updated.title)
            put("pages", updated.pages.size); put("next_page", updated.pages.size + 1)
            put("message", change.message); put("book_revision", updated.orderRevision())
            change.source?.let {
                put("source_preserved", true)
                put("first_page", updated.pages.indexOfFirst { page -> page.id == updated.lastPage } + 1)
                put("added_pages", updated.pages.size - change.target.pages.size)
            }
        }
        return ProjectResult(data.toString(), change.message, updated.id)
    }

    private suspend fun plan(
        call: ToolCall, chat: ChatConversation, mode: ComicMode, layout: Layout, provider: String,
    ): Pair<ComicBook?, McpComicPlan> {
        ready()
        val rawArgs = ComicTools.parse { Json.parseToJsonElement(call.arguments).jsonObject }
        val args = ComicTools.parse { McpComics.stripOptionalNulls(rawArgs) }
        val previous = when {
            "book_id" in args -> ComicProjectTools.linked(chat, shelf.value.orEmpty()).singleOrNull {
                args["book_id"] == JsonPrimitive(it.id)
            } ?: throw ChatFailure("只能向本对话的漫画追加页面")
            args["new_book"] == JsonPrimitive(true) || call.name == AgentTools.CREATE_OR_APPEND_COMIC -> null
            else -> currentBook(chat)
        }
        if (previous != null) {
            permissions.checkWrite(previous.id)
            if (previous.id in pendingBooks(chat)) throw ChatFailure("请先完成待续画的漫画计划")
        }
        val plan = withContext(Dispatchers.Default) {
            val parsed = McpComics.parse(call.name, args, previous, mode, layout, provider)
            if (parsed.generate && parsed.prompts.first().string("provider") != provider)
                throw ChatFailure("请先切换到所选生图服务")
            val pages = parsed.draft.pages.mapIndexed { index, page -> typeset(page, parsed.overlays[index]) }
            parsed.copy(draft = parsed.draft.copy(pages = pages))
        }
        return previous to plan
    }

    internal suspend fun assemble(
        call: ToolCall, chat: ChatConversation,
        confirmAppend: suspend (String, Int) -> Boolean = { _, _ -> false },
    ): ProjectResult {
        val (previous, plan) = plan(call, chat, ComicMode.Page, Layout.Free, "novelai")
        val refs = chat.availableReferenceImages().associate { it.refId to it.relativePath }
        val pages = if (plan.blank) plan.draft.pages else plan.refs.mapIndexed { index, ids ->
            plan.page(index, ids.map { refs[it] ?: throw ChatFailure("请使用本对话已生成或已上传的图片编号") })
        }
        val draft = plan.draft.copy(pages = pages)
        val starter = previous?.blankCover()
        val expected = previous?.pages.orEmpty().map { it.id }
        val input = Json.parseToJsonElement(call.arguments).jsonObject
        if (!edits.add(input)) throw ChatFailure("本轮已处理相同请求，请勿重复执行")
        if (previous != null && permissions.comicAccess[previous.id] != ComicAccessLevel.EDIT &&
            !confirmAppend(previous.title, pages.size)) throw ChatFailure("已取消追加，请勿重试")
        addPages(draft, expected, starter) { true }
        val first = if (starter == null) expected.size + 1 else 1
        val count = if (plan.blank) 0 else pages.size
        val result = buildJsonObject {
            put("status", "succeeded"); put("book_id", draft.id); put("first_page", first)
            put("pages_added", count); put("pages", first - 1 + count); put("next_page", first + count)
        }
        return ProjectResult(result.toString(), "已保存《${draft.title}》 · 新增 $count 页", draft.id)
    }

    internal suspend fun generationPlan(
        call: ToolCall, chat: ChatConversation, mode: ComicMode, layout: Layout, provider: String,
    ): ComicPlan {
        val (previous, plan) = plan(call, chat, mode, layout, provider)
        val rows = plan.prompts.map { JsonObject(it - "provider") }
        val body = rows.singleOrNull() ?: buildJsonObject { put("images", JsonArray(rows)) }
        return ComicPlan(plan.draft, plan.mode, call.copy(name = AgentTools.GENERATE_IMAGE, arguments = body.toString()),
            rows.size, previous?.id, previous == null, provider)
    }

    internal suspend fun prepareQueue(
        plan: ComicPlan, chat: ChatConversation, images: ChatImageGenerator,
    ): ComicCheckpoint {
        val previous = plan.appendTo?.let { id ->
            permissions.checkWrite(id)
            if (chat.entries.none { id in it.comicIds }) throw ChatFailure("只能向本对话的漫画追加页面")
            if (id in pendingBooks(chat)) throw ChatFailure("请先在原对话完成已有计划")
            store.books.value?.find { it.id == id } ?: throw ChatFailure("漫画已删除")
        }
        val draft = if (previous == null) plan.draft else plan.draft.copy(id = previous.id, title = previous.title)
        val base = images.currentParams()
        val refs = chat.availableReferenceImages().associate { it.refId to it.relativePath }
        val starter = previous?.blankCover()
        val original = if (starter != null) emptyList() else previous?.pages.orEmpty().map { it.id }
        if (plan.provider == "openai") {
            val openAi = images.openAiParams()?.copy(outputFormat = "png") ?: throw ChatFailure("请先切换至 OpenAI 生图")
            val parsed = withContext(Dispatchers.Default) {
                plan.rows().mapIndexed { i, row ->
                    ImageChatTools.parseOpenAiWithReferences(plan.batch.copy(id = "${plan.batch.id}-$i",
                        arguments = row.toString()), openAi, refs)
                }
            }
            return ComicCheckpoint(ComicWork(chat.id, draft, plan.mode, original, emptyList(), parsed, starter))
        }
        val parsed = withContext(Dispatchers.Default) { plan.parseItems(base, refs) }
        val prepared = images.prepare(parsed.map { it.params })
        val items = parsed.mapIndexed { i, item -> item.copy(params = prepared[i]) }
        return ComicCheckpoint(ComicWork(chat.id, draft, plan.mode, original, items, starter = starter))
    }

    internal fun validate(queue: ComicCheckpoint) = store.validate(queue)
    internal suspend fun attach(queue: ComicCheckpoint) = store.append(queue)

    internal suspend fun takePreviews() = previews.take()

    internal suspend fun takeToolImages() = previews.takeImages(remember = false)
    internal fun forgetPreviews() = previews.clear()

    internal suspend fun checkSource(source: ChatReferenceCandidate) {
        if (!allowedArt(listOf(source.relativePath))) throw ChatFailure("图片受 SFW 模式保护")
        if (!resolve(source.relativePath).isFile) throw ChatFailure("图片已失效")
    }

    internal suspend fun inspectImage(
        source: ChatReferenceCandidate, region: Area?, before: ChatReferenceCandidate? = null,
        approved: Boolean = false, confirm: suspend () -> Boolean = { false },
    ) {
        permissions.checkVision()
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
        request: ComicRead, book: ComicBook, approve: suspend (String, Int) -> ComicReview,
    ): Pair<String, String> {
        val count = if (book.blankCover() == null) book.pages.size else 0
        val start = request.firstPage ?: (count - 3).coerceAtLeast(1)
        if (start !in 1..count.coerceAtLeast(1)) throw ChatFailure("漫画页码无效")
        val pages = book.pages.take(count).drop(start - 1).take(4)
        val review = if (permissions.comicAccess[book.id]?.canRead == true) ComicReview.Text
            else approvals[book.id] ?: scriptApprovals.getOrPut(book.id) { approve(book.title, book.pages.size) }
        if (review == ComicReview.Cancel) throw ChatFailure("已取消读取，请勿重试")
        if (!allowedArt(pages.flatMap { it.paths })) throw ChatFailure("当前页面受 SFW 模式保护")
        if (store.books.value?.find { it.id == book.id } != book) throw ChatFailure("漫画已变化，请重新读取")
        return book.id to buildJsonObject {
            put("book_id", book.id); put("pages", count); put("style", book.style.take(800))
            put("reading_direction", book.readingDirection.name.lowercase())
            put("book_revision", book.orderRevision())
            put("review", "text_only"); put("next_page", count + 1)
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
        visionEnabled: Boolean = permissions.visionReviewEnabled,
        approve: suspend (String, Int) -> ComicReview,
    ): Pair<String, String> {
        ready()
        val snapshot = checkNotNull(shelf.value)
        val args = ComicTools.parse { Json.parseToJsonElement(call.arguments).jsonObject }
        val read = if (call.name == AgentTools.READ_COMIC) ComicRead.parse(args) else null
        val linked = ComicProjectTools.linked(chat, snapshot)
        val book = (if ("book_id" in args) linked.singleOrNull { args["book_id"] == JsonPrimitive(it.id) }
            else currentBook(chat)) ?: throw ChatFailure("仅可访问本对话关联的漫画")
        if (read != null && read.page == null) return outline(read, book, approve)

        val edit = read == null
        if (edit) permissions.checkWrite(book.id)
        val mutation = if (call.name == AgentTools.MUTATE_COMIC) {
            ComicMutation.parse(JsonObject(args + ("book_id" to JsonPrimitive(book.id))), book)
        } else null
        val req = when {
            read != null -> ComicEdit(book.id, checkNotNull(read.page))
            mutation != null -> ComicEdit(book.id, mutation.number, mutation.revision)
            call.name == AgentTools.LETTER_COMIC_PAGE -> ComicTools.parse { json.decodeFromString<ComicEdit>(call.arguments) }
            else -> throw ChatFailure("不支持该操作")
        }
        val page = book.pages.getOrNull(req.page - 1) ?: throw ChatFailure("漫画页码无效")
        if (edit && (mutation == null || req.revision != null)) checkRevision(page, req.revision.orEmpty())
        val level = permissions.comicAccess[book.id]
        val visual = visionEnabled && permissions.visionReviewEnabled
        val review = when {
            level?.canRead != true -> approvals.getOrPut(book.id) { approve(book.title, book.pages.size) }
            visual -> ComicReview.Vision
            else -> ComicReview.Text
        }
        val vision = visual && review == ComicReview.Vision
        if (!vision) previews.clear()
        if (review == ComicReview.Cancel) throw ChatFailure("已取消排字，请勿重试")
        val region = read?.region
        if (region != null && !vision && visual)
            throw ChatFailure("本轮仅排字，未授权发送校样")
        if (region != null && vision && (zooms[page.id] ?: 0) >= 4) throw ChatFailure("本轮该页放大次数已用完")
        if (vision && !previews.hasRoom(page.id)) throw ChatFailure("请先检查本轮四张校样")
        val editKey = page.id to call.name
        val count = editsPerPage[editKey] ?: 0
        if (edit && vision && count >= 1 + ReviewTools.MAX_CORRECTIONS)
            throw ChatFailure("该页已复核修正两次，停止修改并报告剩余问题")
        if (!allowedArt(page.paths)) throw ChatFailure("当前页面受 SFW 模式保护")
        if (mutation != null) {
            val source = mutation.source
            val other = source?.let { src -> linked.singleOrNull { it.id == src.bookId }
                ?: throw ChatFailure("请先关联来源漫画") }
            val original = source?.let { src ->
                val from = other?.pages?.getOrNull(src.page - 1) ?: throw ChatFailure("来源页码无效")
                checkRevision(from, src.revision)
                from
            }
            val blocked = pendingBooks(chat)
            if (book.id in blocked || other?.id in blocked) throw ChatFailure("请先完成待续画的漫画计划")
            val refs = chat.availableReferenceImages().filter { it.source == "generated" || mutation.plan != null }
                .associate { it.refId to it.relativePath }
            val resolved = mutation.resolve(refs, original) ?: throw ChatFailure("删页请使用页面管理操作")
            val next = typeset(resolved, mutation.plan?.overlays?.single())
            if (!allowedArt(next.paths)) throw ChatFailure("替换图受 SFW 模式保护")
            val index = (mutation.panel ?: 1) - 1
            if (level != ComicAccessLevel.EDIT && mutation.mode == null && !confirmReplacement(
                    ArtChange(book.title, req.page, mutation.panel, mutation.ref, page.paths[index], next.paths[index])))
                throw ChatFailure("已取消换图，请勿重试")
            val changed = book.changePage(req.page, next)
            val proof = vision && mutation.mode == null
            val details = changeSharedPage(snapshot, book, req.page, changed, other, proof, canCommit)
            if (proof) editsPerPage[editKey] = count + 1
            return book.id to buildJsonObject {
                put("status", "succeeded"); put("book_id", book.id); put("page", req.page)
                put("book_revision", changed.orderRevision())
                mutation.ref?.let { put("ref_id", it) }
                mutation.panel?.let { put("panel", it) }
                details.forEach { (key, value) -> put(key, value) }
                put("review", if (proof) "preview_attached" else "text_only")
            }.toString()
        }
        val updated = if (edit) typeset(page, req) else page
        val revision = if (region != null) versions[page.id]?.takeIf { it.second == page }?.first
            ?: UUID.randomUUID().toString() else UUID.randomUUID().toString()
        val proof = if (vision) pageProof("${book.id} 第${req.page}页", page, updated, region, resolve) {
            store.books.value?.find { it.id == book.id }?.pages?.getOrNull(req.page - 1) == updated
        } else null
        val reply = withContext(Dispatchers.Default) {
            buildJsonObject {
                put("book_id", book.id); put("page", req.page); put("revision", revision)
                put("book_revision", (if (edit) book.edit(updated) else book).orderRevision())
                pageDetails(updated)
                put("review", if (vision) "preview_attached" else "text_only")
                if (vision && edit) put("corrections_left", ReviewTools.MAX_CORRECTIONS - count)
            }.toString()
        }
        currentCoroutineContext().ensureActive()
        if (!canCommit()) throw ChatFailure("本次授权已结束")
        if (edit && !store.replacePage(book.id, req.page - 1, page, updated))
            throw ChatFailure("漫画已修改，请重新读取")
        if (!edit && shelf.value?.find { it.id == book.id }?.pages?.getOrNull(req.page - 1) != page)
            throw ChatFailure("页面已变化，请重新读取")
        versions[page.id] = revision to updated
        if (proof != null) {
            if (edit) editsPerPage[editKey] = count + 1
            if (region != null) zooms[page.id] = (zooms[page.id] ?: 0) + 1
            previews.add(page.id, proof)
        }
        return book.id to reply
    }

    private fun JsonObjectBuilder.pageDetails(page: ComicPage) {
        if (page.isWholePage && page.bakedLetters) put("baked_letters", true)
        put("layout", page.layout.name.lowercase()); put("right_to_left", page.rightToLeft)
        put("art", if (page.isWholePage) "whole_page" else "assembled")
        put("page_mode", page.pageMode.name.lowercase())
        put("panels", page.paths.size)
        if (page.layout == Layout.Free) put("composition", page.composition)
        put("scenes", JsonArray(page.activeScenes.map(::JsonPrimitive)))
        put("letters", buildJsonArray {
            page.overlays.forEach { l ->
                add(buildJsonObject {
                    put("id", l.id); put("kind", l.kind.name.lowercase()); put("text", l.text)
                    put("speaker", l.speaker); put("tail", l.tail.name); put("x", l.x); put("y", l.y); put("size", l.size)
                    if (l.vertical) put("vertical", true)
                    l.boxStyle?.let { put("box_style", it.name) }
                    if (l.rotationDeg != 0f) put("rotation_deg", l.rotationDeg)
                    l.textColor?.let { put("text_color", it) }
                    l.fillColor?.let { put("fill_color", it) }
                    l.strokeColor?.let { put("stroke_color", it) }
                    val area = LetterShape(l).bounds(l.x, l.y)
                    put("bounds", json.encodeToJsonElement(area))
                })
            }
        })
    }

}

internal suspend fun typeset(page: ComicPage, edit: ComicEdit?): ComicPage =
    if (edit == null) page else withContext(Dispatchers.Default) { ComicTools.parse { fitLetters(page, edit) } }

internal fun fitLetters(page: ComicPage, request: ComicEdit): ComicPage {
    val changes = request.letters.orEmpty()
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
