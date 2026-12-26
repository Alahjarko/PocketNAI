package net.pocketnai.ui.chat

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import com.mikepenz.markdown.m3.Markdown
import com.mikepenz.markdown.m3.markdownTypography
import com.mikepenz.markdown.model.*
import com.mikepenz.markdown.model.State as MarkdownRenderState
import kotlinx.coroutines.delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.collect
import org.intellij.markdown.flavours.gfm.GFMFlavourDescriptor
import org.intellij.markdown.parser.MarkdownParser
import net.pocketnai.domain.chat.ChatTextLayout

private val fencePattern = Regex("^ {0,3}(`{3,}|~{3,})(.*)$")
private val listPattern = Regex("(?m)^\\s*(?:[-+] |\\d+[.)] )")
private val rulePattern = Regex("(?m)^ {0,3}(?:(?:-[ \\t]*){3,}|(?:\\*[ \\t]*){3,}|(?:_[ \\t]*){3,})$")
private val setextPattern = Regex("(?m)^ {0,3}={2,}[ \\t]*$")
private val tableDividerPattern = Regex("^\\s*\\|?(?:\\s*:?-{3,}:?\\s*\\|)+\\s*:?-{3,}:?\\s*\\|?\\s*$")

internal fun isStandaloneHorizontalRule(text: String): Boolean {
    val trimmed = text.trim()
    return trimmed.isNotEmpty() && !trimmed.contains('\n') && rulePattern.matches(trimmed)
}

internal fun needsMarkdownFormatting(text: String): Boolean =
    text.any { it in "*`_#[]>|~" } ||
        listPattern.containsMatchIn(text) ||
        rulePattern.containsMatchIn(text) ||
        setextPattern.containsMatchIn(text)

private suspend fun parseChatMarkdown(text: String): MarkdownRenderState {
    val flavour = GFMFlavourDescriptor()
    return MarkdownState(Input(text, true, flavour, MarkdownParser(flavour), ReferenceLinkHandlerImpl())).parse()
}

/** Lazy reader pages retain fenced-code and GFM table context without measuring a giant block. */
internal fun markdownReaderPages(text: String): List<String> = markdownSections(text).flatMap { section ->
    if (section.length <= 1400) listOf(section)
    else {
        val lines = section.lineSequence().toList()
        val first = lines.first()
        val fence = fencePattern.find(first)?.groupValues?.get(1)
        if (fence != null) {
            val rest = lines.drop(1)
            val closing = rest.lastOrNull()?.trim().orEmpty()
            val closed = closing.length >= fence.length && closing.all { it == fence.first() }
            val body = (if (closed) rest.dropLast(1) else rest).joinToString("\n")
            ChatTextLayout.pages(body).map { "$first\n$it\n$fence" }
        } else if (lines.size >= 3 && lines[0].contains('|') && tableDividerPattern.matches(lines[1])) {
            val header = "${lines[0]}\n${lines[1]}"
            val body = lines.drop(2).joinToString("\n")
            ChatTextLayout.pages(body).map { "$header\n${it.trimEnd()}" }
        } else {
            ChatTextLayout.pages(section)
        }
    }
}

/** Small display-only cache also bridges the streamed/final message handoff. Never persisted. */
private object ParsedChatMarkdown {
    private val values = object : LinkedHashMap<String, MarkdownRenderState.Success>(128, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, MarkdownRenderState.Success>) = size > 256
    }
    private var tail: Pair<String, MarkdownRenderState.Success>? = null
    @Synchronized fun get(text: String, promote: Boolean = false): MarkdownRenderState.Success? {
        values[text]?.let { return it }
        val hit = tail?.takeIf { it.first == text }?.second ?: return null
        if (promote) values[text] = hit
        return hit
    }
    @Synchronized fun put(text: String, state: MarkdownRenderState.Success, committed: Boolean) {
        if (committed) values[text] = state else tail = text to state
    }
}

/** 小范围后台预热；不测量不可见消息，也不解析整份历史。 */
internal suspend fun warmChatMarkdown(text: String) = withContext(Dispatchers.Default) {
    markdownSections(ChatTextLayout.preview(text)).take(80).forEach { section ->
        if (!isStandaloneHorizontalRule(section) &&
            ParsedChatMarkdown.get(section) == null &&
            needsMarkdownFormatting(section)
        ) {
            val parsed = parseChatMarkdown(section)
            if (parsed is MarkdownRenderState.Success) ParsedChatMarkdown.put(section, parsed, true)
        }
    }
}

/** Stable completed paragraphs keep their parser state; only the changing tail is reparsed. */
internal fun markdownSections(text: String): List<String> = buildList {
    val buffer = StringBuilder()
    var fence: String? = null
    text.lineSequence().forEach { line ->
        val marker = fencePattern.find(line)
        if (marker != null) {
            val run = marker.groupValues[1]
            val current = fence
            if (current == null) fence = run
            else if (run.first() == current.first() && run.length >= current.length && marker.groupValues[2].isBlank()) fence = null
        }
        if (line.isBlank() && fence == null && buffer.isNotEmpty()) {
            add(buffer.toString().trimEnd()); buffer.clear()
        } else {
            if (buffer.isNotEmpty()) buffer.append('\n')
            buffer.append(line)
        }
    }
    if (buffer.isNotBlank()) add(buffer.toString().trimEnd())
}

/** Hide an unfinished inline marker in the projection, keeping the stored/wire text untouched. */
internal fun pendingMarkdown(text: String): String {
    if (text.trimStart().startsWith("```") || text.trimStart().startsWith("~~~")) return text
    var result = text
    for (marker in listOf("**", "__", "`")) {
        val inlineCode = if (marker == "`") emptyList() else Regex("(?s)(?<!\\\\)`[^`]*`").findAll(result).map { it.range }.toList()
        var open = -1
        var offset = 0
        while (offset < result.length) {
            val next = result.indexOf(marker, offset)
            if (next < 0) break
            if ((next == 0 || result[next - 1] != '\\') && inlineCode.none { next in it }) open = if (open < 0) next else -1
            offset = next + marker.length
        }
        if (open >= 0) result = result.removeRange(open, open + marker.length)
    }
    return result
}

@Composable
private fun revealStreamingText(text: String, streaming: Boolean): String {
    var shown by remember { mutableStateOf(if (streaming) "" else text) }
    val latest by rememberUpdatedState(text)
    LaunchedEffect(streaming) {
        if (!streaming) { shown = latest; return@LaunchedEffect }
        var previousFrame = 0L
        while (true) {
            val frame = withFrameNanos { it }
            val elapsed = if (previousFrame == 0L) 16L else (frame - previousFrame) / 1_000_000L
            previousFrame = frame
            val target = latest
            if (!target.startsWith(shown)) shown = ""
            if (shown.length < target.length) {
                shown = target.substring(0, ChatTextLayout.nextVisibleEnd(target, shown.length, elapsed))
            }
        }
    }
    return if (streaming) shown else text
}

@Composable
internal fun ChatMarkdownText(text: String, streaming: Boolean = false, small: Boolean = false) {
    val displayed = revealStreamingText(text, streaming)
    val sections = remember(displayed) { markdownSections(displayed) }
    val style = if (small) MaterialTheme.typography.bodyMedium else MaterialTheme.typography.bodyLarge
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        sections.forEachIndexed { index, section ->
            key(index) {
                val committed = !streaming || index < sections.lastIndex
                val projected = remember(section, committed) { if (committed) section else pendingMarkdown(section) }
                MarkdownSection(projected, style, Modifier.testTag("chat-markdown-block:$index"), committed = committed)
            }
        }
    }
}

@Composable
private fun MarkdownSection(text: String, style: TextStyle, modifier: Modifier, committed: Boolean) {
    if (remember(text) { isStandaloneHorizontalRule(text) }) {
        HorizontalDivider(
            modifier = modifier.fillMaxWidth().padding(vertical = 4.dp),
            thickness = 0.8.dp,
            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.7f),
        )
        return
    }
    // Plain prose does not need to construct an AST at all.
    val formatted = remember(text) { needsMarkdownFormatting(text) }
    if (!formatted) { SelectionContainer { Text(text, modifier, style = style) }; return }
    val cached = remember(text, committed) { ParsedChatMarkdown.get(text, promote = committed) }
    val parsed: MarkdownRenderState? = if (committed && cached != null) {
        cached
    } else if (committed) {
        produceState<MarkdownRenderState?>(initialValue = null, key1 = text) {
            val ready = ParsedChatMarkdown.get(text, promote = true) ?: withContext(Dispatchers.Default) {
                parseChatMarkdown(text)
            }
            if (ready is MarkdownRenderState.Success) ParsedChatMarkdown.put(text, ready, true)
            value = ready
        }.value
    } else {
        val latestText by rememberUpdatedState(text)
        val latestCommitted by rememberUpdatedState(committed)
        produceState<MarkdownRenderState?>(initialValue = cached) {
            // Sequential conflation keeps a useful parse instead of repeatedly cancelling the tail.
            snapshotFlow { latestText to latestCommitted }.conflate().collect { (next, cache) ->
                val ready = ParsedChatMarkdown.get(next, promote = cache) ?: withContext(Dispatchers.Default) {
                    parseChatMarkdown(next)
                }
                if (ready is MarkdownRenderState.Success) ParsedChatMarkdown.put(next, ready, cache)
                value = ready
                if (!cache) delay(32)
            }
        }.value
    }
    val uriHandler = LocalUriHandler.current
    val safeLinks = remember(uriHandler) { object : androidx.compose.ui.platform.UriHandler {
        override fun openUri(uri: String) {
            if (uri.startsWith("https://", true) || uri.startsWith("http://", true)) runCatching { uriHandler.openUri(uri) }
        }
    } }
    CompositionLocalProvider(LocalUriHandler provides safeLinks) {
        SelectionContainer {
            val current = parsed
            if (current is MarkdownRenderState.Success) Markdown(
                state = current, modifier = modifier.fillMaxWidth(),
                typography = markdownTypography(text = style, paragraph = style, ordered = style, bullet = style, list = style,
                    h1 = MaterialTheme.typography.headlineSmall, h2 = MaterialTheme.typography.titleLarge,
                    h3 = MaterialTheme.typography.titleMedium, h4 = MaterialTheme.typography.titleMedium),
                padding = markdownPadding(block = 0.dp, listItemTop = 2.dp, listItemBottom = 2.dp),
                animations = markdownAnimations(animateTextSize = { this }),
            ) else Text(text.replace("**", "").replace("__", "").replace("```", "").replace("`", ""), modifier, style = style)
        }
    }
}
