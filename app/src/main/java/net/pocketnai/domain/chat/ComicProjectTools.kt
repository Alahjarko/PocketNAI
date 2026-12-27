package net.pocketnai.domain.chat

import kotlinx.serialization.json.*
import net.pocketnai.domain.agent.*
import net.pocketnai.domain.comic.*

internal object ComicProjectTools {
    const val LIST = AgentTools.LIST_COMICS

    val list = ImageChatTools.function(LIST, "漫画、权限、book_revision 与图片编号。", buildJsonObject {}, emptyList())

    val mutate = ImageChatTools.function(AgentTools.MUTATE_COMIC,
        "按用户要求修改漫画。先 list_comics 取 book_revision。批量换图传 replacements（一次最多 64 页，保留全部气泡文字），单页换图需 revision。页码从 1 开始。",
        buildJsonObject {
            fun field(type: String, note: String = "") = buildJsonObject {
                put("type", type)
                if (note.isNotEmpty()) put("description", note)
            }
            put("action", buildJsonObject {
                put("type", "string")
                put("enum", JsonArray(AgentTools.actions.map(::JsonPrimitive)))
            })
            val target = buildJsonObject {
                put("book_id", field("string")); put("page", field("integer")); put("revision", field("string"))
            }
            target.forEach { (key, value) -> put(key, value) }
            put("book_revision", field("string", "换图和删页必填"))
            put("source_revision", field("string"))
            put("ref_id", field("string")); put("panel", field("integer"))
            put("mode", buildJsonObject {
                put("type", "string")
                put("enum", buildJsonArray { add("whole_page"); add("multi_panel"); add("page"); add("panels") })
            })
            put("source", buildJsonObject {
                put("type", "object"); put("properties", target)
                put("required", JsonArray(target.keys.map(::JsonPrimitive)))
            })
            put("replacement", ComicTools.assemble.getValue("function").jsonObject.getValue("parameters").jsonObject
                .getValue("properties").jsonObject.getValue("pages").jsonObject.getValue("items"))
            put("replacements", buildJsonObject {
                put("type", "array"); put("minItems", 1); put("maxItems", ArtworkRequest.MAX)
                put("items", buildJsonObject {
                    put("type", "object")
                    put("properties", buildJsonObject {
                        put("page", field("integer", "目标页"))
                        put("panel", field("integer", "拼页格号，从 1 开始"))
                        put("ref_id", field("string", "本对话已生成的图片编号"))
                    })
                    put("required", buildJsonArray { add("page"); add("ref_id") })
                })
            })
            put("source_book_id", field("string", "来源作品。指定合并顺序或插页时与 book_id 一起传"))
            put("first_page", field("integer", "insert、move 的起始页，从 1 开始"))
            put("last_page", field("integer", "末页，含此页。省略表示单页"))
            put("to_page", field("integer", "操作完成后该段第一页的最终页码，从 1 开始"))
        }, listOf("action"))

    data class Change(val target: ComicBook, val updated: ComicBook, val source: ComicBook?, val message: String)

    fun linked(chat: ChatConversation, books: List<ComicBook>): List<ComicBook> {
        val byId = books.associateBy { it.id }
        return chat.entries.flatMap { it.comicIds }.distinct().mapNotNull(byId::get)
    }

    fun describe(
        books: List<ComicBook>, current: ComicBook?, paused: Set<String>,
        permissions: AgentPermissionsSnapshot = AgentPermissionsSnapshot(), canUndo: (String) -> Boolean = { false },
    ) = buildJsonObject {
        current?.let { put("current_book_id", it.id) }
        put("books", buildJsonArray {
            books.forEachIndexed { i, book ->
                add(buildJsonObject {
                    put("book_id", book.id); put("title", book.title.take(100))
                    put("book_revision", book.orderRevision())
                    put("reading_direction", book.readingDirection.name.lowercase())
                    val level = permissions.comicAccess[book.id] ?: ComicAccessLevel.NONE
                    put("access", if (level.canEdit) "edit" else "read")
                    if (!level.canRead) put("requires_confirmation", true)
                    put("order", i + 1); put("pages", if (book.blankCover() != null) 0 else book.pages.size)
                    put("paused", book.id in paused)
                    put("can_undo", level != ComicAccessLevel.READ && book.id !in paused &&
                        (canUndo(book.id) || book.arrangement?.restore(book, books) != null))
                })
            }
        })
    }

    private val optionalMutateKeys = setOf(
        "book_id", "page", "revision", "book_revision", "source_revision", "ref_id", "panel",
        "mode", "source", "replacement", "replacements", "source_book_id", "first_page", "last_page", "to_page",
    )

    internal fun stripOptionalNulls(args: JsonObject): JsonObject =
        JsonObject(args.filterNot { (key, value) -> value is JsonNull && key in optionalMutateKeys })

    fun plan(rawArgs: JsonObject, books: List<ComicBook>, current: ComicBook?, paused: Set<String>, picked: List<String> = emptyList()): Change {
        val args = stripOptionalNulls(rawArgs)
        fun book(key: String): ComicBook {
            val id = args[key]?.jsonPrimitive?.takeIf { it.isString }?.content
            return books.singleOrNull { it.id == id } ?: throw ChatFailure("请使用本对话中有效的漫画编号")
        }
        fun page(key: String): Int = args[key]?.jsonPrimitive?.takeUnless { it.isString }?.intOrNull
            ?.takeIf { it > 0 } ?: throw ChatFailure("请使用从 1 开始的整数页码")
        val action = args.string("action")
        val implicitPair = action == "merge" && "book_id" !in args && "source_book_id" !in args
        val pair = if (!implicitPair || picked.isEmpty()) books.takeLast(2) else {
            if (picked.size != 2) throw ChatFailure("请明确指定要合并的两本漫画")
            picked.map { id -> books.singleOrNull { it.id == id } ?: throw ChatFailure("所选作品已删除") }
        }
        val source = when {
            implicitPair -> pair.lastOrNull()
            action == "merge" || action == "insert" -> book("source_book_id")
            else -> null
        }
        val target = when {
            implicitPair -> pair.getOrNull(pair.size - 2)
            "book_id" in args -> book("book_id")
            else -> current
        } ?: throw ChatFailure("本对话没有足够的漫画，请先关联作品")
        if (target.id in paused || source?.id in paused) throw ChatFailure("请先完成待续画的漫画计划")
        if ("book_revision" in args && args["book_revision"] != JsonPrimitive(target.orderRevision()))
            throw ChatFailure("漫画已变化，请用 list_comics 获取最新版本")
        if (source != null && !implicitPair && args["source_revision"] != JsonPrimitive(source.orderRevision()))
            throw ChatFailure("请提供最新的 source_revision")
        val allowed = mutableSetOf("action", "book_id", "book_revision")
        if (source != null && !implicitPair) allowed.add("source_revision")
        if (source != null) allowed.add("source_book_id")
        if (action == "insert" || action == "move") allowed.addAll(listOf("first_page", "last_page", "to_page"))
        if (!allowed.containsAll(args.keys)) throw ChatFailure("漫画整理参数有误")
        if (action == "merge" && source != null && !target.canAppend(source)) throw ChatFailure("不能合并自身或重复合并已关联的作品")
        val updated = when (action) {
            "merge" -> target.appendCopy(checkNotNull(source))
            "undo" -> target.arrangement?.restore(target, books)
                ?: throw ChatFailure("没有可安全撤销的整理操作，作品保持原样")
            "move", "insert" -> {
                val first = page("first_page")
                val last = if ("last_page" in args) page("last_page") else first
                val to = page("to_page")
                val origin = source ?: target
                if (first > last || last > origin.pages.size) throw ChatFailure("所选页超出作品范围")
                if (source == null) {
                    if (to > target.pages.size - (last - first) || to == first) throw ChatFailure("目标页码无效或页序未变化")
                    target.moveRange(first..last, to)
                } else {
                    if (to > target.pages.size + 1) throw ChatFailure("目标页码超出作品范围")
                    if (!target.canInsert(source, source.pages.subList(first - 1, last)))
                        throw ChatFailure("不能从自身插入或重复插入已有页面")
                    target.insertCopies(source, first..last, to - 1)
                }
            }
            else -> throw ChatFailure("未知的漫画整理操作")
        }
        val label = updated.arrangement?.action ?: "撤销${target.arrangement?.action}"
        return Change(target, updated, source, "已$label · 《${target.title}》共 ${updated.pages.size} 页")
    }
}
