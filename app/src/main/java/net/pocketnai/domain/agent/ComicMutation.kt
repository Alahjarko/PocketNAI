package net.pocketnai.domain.agent

import kotlinx.serialization.json.*
import net.pocketnai.domain.chat.*
import net.pocketnai.domain.comic.*
import net.pocketnai.domain.mcp.McpComicPlan
import net.pocketnai.domain.mcp.McpComics

/** Single page operations are resolved against a snapshot before touching the store. */
internal class ComicMutation private constructor(
    val number: Int, val old: ComicPage, val revision: String?,
    val ref: String? = null, val panel: Int? = null, val plan: McpComicPlan? = null,
    val source: Source? = null, val mode: PageMode? = null,
) {
    data class Source(val bookId: String, val page: Int, val revision: String)
    val refs get() = plan?.refs?.single() ?: listOfNotNull(ref)

    fun resolve(paths: Map<String, String>, original: ComicPage? = null): ComicPage? = ComicTools.parse {
        fun path(id: String) = paths[id] ?: throw ChatFailure("请使用有效的图片编号")
        when {
            mode != null -> old.switchPageMode(mode)
            ref != null -> old.withArtwork(path(ref), panel)
            plan != null -> plan.page(0, refs.map(::path)).copy(id = old.id)
            source != null -> {
                requireNotNull(original)
                require(original.id != old.id)
                original.copy(id = old.id, sourceBookId = source.bookId, sourcePageId = original.id)
            }
            else -> null
        }.also { if (it == old) throw ChatFailure("页面内容未变化") }
    }

    companion object {
        fun parse(rawArgs: JsonObject, book: ComicBook): ComicMutation = ComicTools.parse {
            val args = ComicProjectTools.stripOptionalNulls(rawArgs)
            fun JsonObject.number(key: String) = getValue(key).jsonPrimitive.let { require(!it.isString && it.int > 0); it.int }
            fun JsonObject.text(key: String) = getValue(key).jsonPrimitive.let { require(it.isString && it.content.isNotBlank()); it.content }
            val action = args.text("action")
            require(args["book_id"] == JsonPrimitive(book.id))
            if (action != "switch_mode" || "book_revision" in args) {
                if (args["book_revision"] != JsonPrimitive(book.orderRevision()))
                    throw ChatFailure("漫画已变化，请用 list_comics 获取最新版本")
            }
            val number = args.number("page")
            val old = book.pages.getOrNull(number - 1) ?: throw ChatFailure("漫画页码无效")
            val revision = if ("revision" in args) args.text("revision") else null
            val fields = args.keys - setOf("book_id", "book_revision", "page", "revision", "action")
            when (action) {
                "switch_mode" -> {
                    require(fields == setOf("mode"))
                    val mode = when (args.text("mode")) {
                        "whole_page" -> PageMode.WHOLE_PAGE
                        "multi_panel" -> PageMode.MULTI_PANEL
                        else -> throw ChatFailure("无效的页面模式")
                    }
                    ComicMutation(number, old, revision, mode = mode)
                }
                "delete_page" -> {
                    require(fields.isEmpty())
                    if (book.pages.size < 2) throw ChatFailure("至少保留一页")
                    ComicMutation(number, old, revision)
                }
                "replace_art" -> {
                    requireNotNull(revision)
                    when (fields) {
                        setOf("ref_id"), setOf("ref_id", "panel") -> ComicMutation(number, old, revision,
                            ref = args.text("ref_id"), panel = if ("panel" in args) args.number("panel") else null)
                        setOf("replacement"), setOf("replacement", "mode") -> {
                            val plan = McpComics.parse(AgentTools.CREATE_OR_APPEND_COMIC, buildJsonObject {
                                args["mode"]?.let { put("mode", it) }
                                put("pages", buildJsonArray { add(args.getValue("replacement")) })
                            }, book)
                            ComicMutation(number, old, revision, plan = plan)
                        }
                        setOf("source") -> {
                            val src = args.getValue("source").jsonObject
                            require(src.keys == setOf("book_id", "page", "revision"))
                            ComicMutation(number, old, revision, source = Source(src.text("book_id"), src.number("page"), src.text("revision")))
                        }
                        else -> throw ChatFailure("换页请选择 ref_id、replacement 或 source 其中一种")
                    }
                }
                else -> throw ChatFailure("未知的单页操作")
            }
        }
    }
}
