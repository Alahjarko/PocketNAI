package net.pocketnai.data.chat

import net.pocketnai.domain.chat.ChatWebPage

/** Plain text only. Direct pages and Tavily markdown share the same disclosure and excerpt limits. */
internal data class WebPageText(val title: String, val content: String) {
    fun toPage(url: String, key: String, focus: String?, via: String = "direct"): ChatWebPage {
        fun redact(value: String) = if (key.isBlank()) value else value.replace(key, "[API Key 已隐藏]")
        val text = redact(content)
        return ChatWebPage(
            title = redact(title).take(300),
            url = url,
            content = excerpt(text, focus),
            via = via,
            truncated = text.length > MAX_PAGE_CHARS,
        )
    }

    private fun excerpt(text: String, focus: String?): String {
        if (text.length <= MAX_PAGE_CHARS) return text
        if (focus.isNullOrBlank()) return text.take(MAX_PAGE_CHARS)
        val tokens = focus.trim().split(WHITESPACE).filter { it.isNotBlank() }
        val result = StringBuilder(text.take(INTRO_CHARS))
        for (paragraph in text.substring(INTRO_CHARS).lineSequence()) {
            val remaining = MAX_PAGE_CHARS - result.length - 1
            if (remaining <= 0) break
            val match = paragraph.indexOfAny(tokens, ignoreCase = true)
            if (match < 0) continue
            // A wiki may put an entire section on a single line. Keep the match in the window.
            val start = (match - remaining / 3).coerceIn(0, (paragraph.length - remaining).coerceAtLeast(0))
            result.append('\n').append(paragraph, start, minOf(start + remaining, paragraph.length))
        }
        return if (result.length == INTRO_CHARS) text.take(MAX_PAGE_CHARS) else result.toString()
    }

    companion object {
        private const val MAX_PAGE_CHARS = 10_000
        private const val INTRO_CHARS = 2_500
        private val WHITESPACE = Regex("""[\s\p{Z}]+""")
        private val TAG = Regex("""<(/?)([a-zA-Z][a-zA-Z0-9:_-]*)""")
        private val BLOCKS = setOf(
            "p", "br", "hr", "div", "article", "section", "main", "header", "blockquote",
            "li", "ul", "ol", "dl", "dt", "dd", "pre", "figure", "figcaption", "table",
            "tr", "th", "td", "h1", "h2", "h3", "h4", "h5", "h6",
        )
        private val OMIT = setOf("noscript", "svg", "nav", "footer", "aside")
        private val RAW_END = listOf("script", "style", "title").associateWith { Regex("</$it\\s*>", RegexOption.IGNORE_CASE) }

        // Scan forward once, respecting quoted attributes and skipping raw script/style bodies
        // without interpreting their contents as markup. Never execute scripts or load subresources.
        fun fromHtml(html: String): WebPageText {
            val body = StringBuilder()
            var title = ""
            var hidden: String? = null
            var depth = 0
            var cursor = 0
            while (cursor < html.length) {
                val start = html.indexOf('<', cursor).let { if (it < 0) html.length else it }
                if (hidden == null) body.append(html, cursor, start)
                if (start == html.length) break
                if (html.startsWith("<!--", start)) {
                    val end = html.indexOf("-->", start + 4)
                    if (end < 0) break
                    cursor = end + 3
                    continue
                }
                val match = TAG.matchAt(html, start)
                if (match == null) {
                    if (html.getOrNull(start + 1) == '!' || html.getOrNull(start + 1) == '?') {
                        cursor = tagEnd(html, start + 2)
                    } else {
                        if (hidden == null) body.append('<')
                        cursor = start + 1
                    }
                    continue
                }
                val closing = match.groupValues[1].isNotEmpty()
                val tag = match.groupValues[2].lowercase()
                cursor = tagEnd(html, match.range.last + 1)
                val rawEnd = RAW_END[tag]
                if (!closing && rawEnd != null) {
                    val end = rawEnd.find(html, cursor) ?: break
                    if (tag == "title" && hidden == null && title.isEmpty()) {
                        title = cleanLine(html.substring(cursor, end.range.first))
                    }
                    cursor = end.range.last + 1
                } else if (tag in OMIT && (hidden == null || hidden == tag)) {
                    if (closing && depth > 0) {
                        if (--depth == 0) hidden = null
                    } else if (!closing && html.getOrNull(cursor - 2) != '/') {
                        hidden = tag
                        depth++
                    }
                    if (hidden == null) body.append('\n')
                } else if (hidden == null && tag in BLOCKS) {
                    body.append('\n')
                }
            }
            val text = body.lineSequence().map(::cleanLine).filter { it.isNotEmpty() }.joinToString("\n")
            return WebPageText(title, text)
        }

        private fun tagEnd(html: String, start: Int): Int {
            var quote: Char? = null
            for (i in start until html.length) {
                val c = html[i]
                if (quote != null) {
                    if (c == quote) quote = null
                } else if (c == '\'' || c == '"') quote = c
                else if (c == '>') return i + 1
            }
            return html.length
        }

        private val ENTITY = Regex("""&(#(?:[xX][0-9a-fA-F]{1,8}|[0-9]{1,10})|[a-zA-Z]{2,10});""")
        private val NAMED = mapOf(
            "amp" to "&", "lt" to "<", "gt" to ">", "quot" to "\"", "apos" to "'",
            "nbsp" to " ", "ensp" to " ", "emsp" to " ", "thinsp" to " ",
            "ndash" to "–", "mdash" to "—", "hellip" to "…", "middot" to "·", "bull" to "•",
            "lsquo" to "‘", "rsquo" to "’", "ldquo" to "“", "rdquo" to "”", "copy" to "©", "reg" to "®",
        )

        private fun cleanLine(line: String): String {
            val decoded = ENTITY.replace(line) { match ->
                val name = match.groupValues[1]
                val code = when {
                    name.startsWith("#x", ignoreCase = true) -> name.drop(2).toIntOrNull(16)
                    name.startsWith('#') -> name.drop(1).toIntOrNull()
                    else -> return@replace NAMED[name.lowercase()] ?: match.value
                }
                if (code != null && code in 1..0x10ffff && code !in 0xd800..0xdfff)
                    String(Character.toChars(code)) else match.value
            }
            return decoded.replace(WHITESPACE, " ").trim()
        }
    }
}
