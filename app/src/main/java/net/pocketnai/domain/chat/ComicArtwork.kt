package net.pocketnai.domain.chat

import java.security.MessageDigest
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import net.pocketnai.domain.comic.ComicBook
import net.pocketnai.domain.comic.ComicPage
import net.pocketnai.domain.comic.replaceArtwork

// Both clients can swap artwork without first sending the page images to the model.
// Bind the revision to lettering and artwork as well as page order.
private val revisionJson = Json { encodeDefaults = true }
internal fun ComicBook.orderRevision(): String {
    val data = id + ":" + revisionJson.encodeToString(pages) + ":" + arrangement?.changeId.orEmpty()
    return MessageDigest.getInstance("SHA-256").digest(data.toByteArray()).joinToString("") { "%02x".format(it) }
}

internal data class ArtworkRequest(val page: Int, val ref: String, val panel: Int?) {
    companion object {
        const val MAX = 64
        fun parse(rawArgs: JsonObject): List<ArtworkRequest> {
            val args = ComicProjectTools.stripOptionalNulls(rawArgs)
            if (args.keys != setOf("action", "book_id", "book_revision", "replacements") ||
                args.string("action") != "replace_art") throw ChatFailure("换图需提供 book_id、book_revision 和 replacements")
            val rows = args["replacements"] as? JsonArray
            if (rows == null || rows.size !in 1..MAX) throw ChatFailure("replacements 须为 1–$MAX 项")
            val swaps = rows.map { row ->
                val rawItem = row as? JsonObject ?: throw ChatFailure("每项需提供 page 和 ref_id")
                if (rawItem.keys.any { it !in setOf("page", "panel", "ref_id") }) throw ChatFailure("不支持的换图参数")
                val item = JsonObject(rawItem.filterNot { (k, v) -> k == "panel" && v is JsonNull })
                fun number(key: String) = (item[key] as? JsonPrimitive)?.takeUnless { it.isString }
                    ?.intOrNull?.takeIf { it > 0 } ?: throw ChatFailure("请提供从 1 开始的整数 $key")
                val ref = (item["ref_id"] as? JsonPrimitive)?.takeIf { it.isString && it.content.isNotBlank() }
                    ?: throw ChatFailure("请提供有效的 ref_id")
                ArtworkRequest(number("page"), ref.content, if ("panel" in item) number("panel") else null)
            }
            if (swaps.distinctBy { it.page to it.panel }.size != swaps.size) throw ChatFailure("换图位置重复")
            return swaps
        }
    }
}

internal fun ComicBook.swapArtwork(swaps: List<ArtworkRequest>, paths: Map<String, String>): ComicBook {
    val changed = mutableMapOf<Int, ComicPage>()
    for (swap in swaps) {
        val current = changed[swap.page] ?: pages.getOrNull(swap.page - 1) ?: throw ChatFailure("漫画页码无效")
        val path = paths[swap.ref] ?: throw ChatFailure("找不到对应的替换图，请检查 ref_id")
        changed[swap.page] = try {
            current.withArtwork(path, swap.panel)
        } catch (error: ChatFailure) {
            throw ChatFailure("第 ${swap.page} 页：${error.userMessage}，未修改任何页面")
        }
    }
    return replaceArtwork(changed)
}
