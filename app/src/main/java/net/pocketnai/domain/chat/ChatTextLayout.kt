package net.pocketnai.domain.chat

/** 界面投影只限制极端超长文本的初始排版量；协议和持久化始终保留完整消息。 */
object ChatTextLayout {
    const val ASSISTANT_COLLAPSE_CHARS = 16_000
    const val ASSISTANT_PREVIEW_CHARS = 14_000
    const val USER_COLLAPSE_CHARS = 4_000
    const val USER_PREVIEW_CHARS = 3_000
    const val FULL_READER_MENU_MIN_CHARS = 1_500

    const val COLLAPSE_CHARS = ASSISTANT_COLLAPSE_CHARS
    const val PREVIEW_CHARS = ASSISTANT_PREVIEW_CHARS
    const val LIVE_CHARS = 2400
    const val PAGE_CHARS = 600

    private val fencePattern = Regex("^ {0,3}(`{3,}|~{3,})(.*)$")

    fun isLong(text: String, collapseChars: Int = COLLAPSE_CHARS) = text.length > collapseChars

    fun preview(
        text: String,
        collapseChars: Int = COLLAPSE_CHARS,
        previewChars: Int = PREVIEW_CHARS,
        closeCodeFence: Boolean = true,
    ): String {
        if (!isLong(text, collapseChars)) return text
        var end = minOf(text.length, previewChars)
        val floor = (previewChars * 2) / 3
        val paragraph = text.lastIndexOf("\n\n", end)
        if (paragraph >= floor) {
            end = paragraph
        } else {
            val newline = text.lastIndexOf('\n', end)
            if (newline >= floor) end = newline
        }
        val slice = text.substring(0, safeEnd(text, end)).trimEnd()
        val unclosedFence = if (closeCodeFence) trailingOpenFence(slice) else null
        return if (unclosedFence != null) "$slice\n$unclosedFence" else slice
    }

    private fun trailingOpenFence(text: String): String? {
        var openFence: String? = null
        text.lineSequence().forEach { line ->
            val match = fencePattern.find(line) ?: return@forEach
            val run = match.groupValues[1]
            val current = openFence
            if (current == null) {
                openFence = run
            } else if (run.first() == current.first() && run.length >= current.length && match.groupValues[2].isBlank()) {
                openFence = null
            }
        }
        return openFence
    }

    fun liveTail(text: String): String {
        var start = (text.length - LIVE_CHARS).coerceAtLeast(0)
        if (start > 0 && text[start].isLowSurrogate() && text[start - 1].isHighSurrogate()) start++
        return text.substring(start)
    }

    /** 即使没有换行的极长字符串也分块，不会交给一个 Text 测量。 */
    fun pages(text: String): List<String> = buildList {
        var start = 0
        while (start < text.length) {
            val limit = minOf(start + PAGE_CHARS, text.length)
            val newline = text.lastIndexOf('\n', limit - 1)
            val end = if (limit < text.length && newline >= start + PAGE_CHARS / 2) newline + 1
                else safeEnd(text, limit)
            add(text.substring(start, end))
            start = end
        }
    }

    /** 按帧追上已收到的正文，不拆开代理对、组合符和常见 ZWJ emoji。 */
    fun nextVisibleEnd(text: String, shown: Int, elapsedMillis: Long = 16): Int {
        if (shown >= text.length) return text.length
        val backlog = text.length - shown
        val step = kotlin.math.ceil(backlog * elapsedMillis.coerceIn(1, 48) / 100.0).toInt().coerceIn(1, 128)
        var end = (shown + step).coerceAtMost(text.length)
        if (end < text.length && text[end].isLowSurrogate() && text[end - 1].isHighSurrogate()) end++
        while (end < text.length) {
            val next = text.codePointAt(end)
            val previous = text.codePointBefore(end)
            val kind = Character.getType(next)
            val continuation = next == 0x200D || previous == 0x200D || next in 0xFE00..0xFE0F ||
                next in 0x1F3FB..0x1F3FF || kind == Character.NON_SPACING_MARK.toInt() ||
                kind == Character.COMBINING_SPACING_MARK.toInt() || kind == Character.ENCLOSING_MARK.toInt()
            if (!continuation) break
            end += Character.charCount(next)
        }
        if (end > shown && end == text.length && (text[end - 1].isHighSurrogate() || text[end - 1] == '\u200D')) end--
        return end
    }

    private fun safeEnd(text: String, end: Int): Int =
        if (end > 0 && end < text.length && text[end - 1].isHighSurrogate() && text[end].isLowSurrogate()) end - 1 else end
}
