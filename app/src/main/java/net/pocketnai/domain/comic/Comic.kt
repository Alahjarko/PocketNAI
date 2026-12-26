package net.pocketnai.domain.comic

import java.util.UUID
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KeepGeneratedSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonTransformingSerializer
import kotlinx.serialization.json.jsonObject

@Serializable
internal enum class ReadingDirection { LTR, RTL }

@Serializable
internal enum class PageMode { WHOLE_PAGE, MULTI_PANEL }

@Serializable
internal enum class BubbleShape(val label: String) {
    OVAL("椭圆"), CLOUD("云朵"), RECT("方框"), BURST("爆发"), NONE("无框"),
}

@Serializable
internal data class PanelSlot(
    val id: String = UUID.randomUUID().toString(),
    val prompt: String = "",
    val imagePath: String = "",
    val left: Float = 0f,
    val top: Float = 0f,
    val width: Float = 1f,
    val height: Float = 1f,
    val cropScale: Float = 1f,
    val cropOffsetX: Float = 0f,
    val cropOffsetY: Float = 0f,
)

// Missing versions belong to V1, even when decoding a book nested in a chat checkpoint.
@OptIn(ExperimentalSerializationApi::class)
internal object ComicBookSerializer : JsonTransformingSerializer<ComicBook>(ComicBook.generatedSerializer()) {
    override fun transformDeserialize(element: JsonElement): JsonElement {
        val fields = element.jsonObject
        return if ("schemaVersion" in fields) fields else JsonObject(fields + ("schemaVersion" to JsonPrimitive(1)))
    }
}

@OptIn(ExperimentalSerializationApi::class)
@KeepGeneratedSerializer
@Serializable(with = ComicBookSerializer::class)
internal data class ComicBook(
    val title: String,
    val id: String = UUID.randomUUID().toString(),
    val style: String = "",
    val pages: List<ComicPage> = listOf(ComicPage(layout = Layout.Free)),
    val lastPage: String = "",
    val arrangement: ComicArrangement? = null,
    val readingDirection: ReadingDirection = ReadingDirection.LTR,
    val defaultCast: List<String> = emptyList(),
    @EncodeDefault val schemaVersion: Int = CURRENT_SCHEMA_VERSION,
) {
    companion object {
        const val CURRENT_SCHEMA_VERSION = 2
    }

    fun withReadingDirection(direction: ReadingDirection) = copy(
        readingDirection = direction,
        pages = pages.map { it.copy(rightToLeft = direction == ReadingDirection.RTL) },
    )

    fun newPage(after: ComicPage? = null) = ComicPage(
        pageMode = after?.pageMode ?: PageMode.WHOLE_PAGE,
        layout = after?.layout ?: Layout.Free,
        rightToLeft = readingDirection == ReadingDirection.RTL,
        cast = after?.cast?.takeIf { it.isNotEmpty() } ?: defaultCast,
    )

    fun migrateIfNeeded(): ComicBook {
        if (schemaVersion >= CURRENT_SCHEMA_VERSION) return this
        val rtl = readingDirection == ReadingDirection.RTL || pages.any { it.rightToLeft }
        return copy(
            readingDirection = if (rtl) ReadingDirection.RTL else ReadingDirection.LTR,
            pages = pages.map { it.migrateSlots() },
            arrangement = arrangement?.migrateSlots(),
            schemaVersion = CURRENT_SCHEMA_VERSION,
        )
    }

    fun canAppend(source: ComicBook) = id != source.id && source.pages.isNotEmpty() &&
        pages.none { it.sourceBookId == source.id } && source.pages.none { it.sourceBookId == id }

    fun canInsert(source: ComicBook, selected: List<ComicPage>): Boolean {
        if (id == source.id || selected.isEmpty() || source.pages.any { it.sourceBookId == id }) return false
        val ids = selected.mapTo(hashSetOf()) { it.id }
        return pages.none { it.sourceBookId == source.id && (it.sourcePageId == null || it.sourcePageId in ids) }
    }

    fun appendCopy(source: ComicBook) = insertCopies(source, 1..source.pages.size, pages.size)

    fun edit(page: ComicPage) = copy(pages = pages.map { if (it.id == page.id) page else it })
    fun move(page: ComicPage, offset: Int): ComicBook {
        val index = pages.indexOfFirst { it.id == page.id }
        if (index < 0 || index + offset !in pages.indices) return this
        return copy(pages = pages.toMutableList().apply { add(index + offset, removeAt(index)) })
    }
}

internal data class Panel(val name: String, val left: Float, val top: Float, val width: Float, val height: Float)

@Serializable
internal enum class Layout(val title: String, val description: String, val panels: List<Panel>) {
    Single("单幅", "single full-page illustration", listOf(Panel("Full page", 0f, 0f, 1f, 1f))),
    Pair("双格", "two stacked panels", listOf(Panel("Top", 0f, 0f, 1f, .49f), Panel("Bottom", 0f, .51f, 1f, .49f))),
    Strip("三格", "three wide panels stacked vertically", listOf(
        Panel("Top", 0f, 0f, 1f, .32f), Panel("Middle", 0f, .34f, 1f, .32f), Panel("Bottom", 0f, .68f, 1f, .32f))),
    Grid("四格", "four panels, 2 by 2 grid", listOf(
        Panel("Top left", 0f, 0f, .49f, .49f), Panel("Top right", .51f, 0f, .49f, .49f),
        Panel("Bottom left", 0f, .51f, .49f, .49f), Panel("Bottom right", .51f, .51f, .49f, .49f))),
    // The model draws all gutters in one image. There are no physical slots for individual shots.
    Free("自由", "dynamic manga composition", Single.panels);

    companion object {
        val nativeChoices = listOf(Free, Single, Pair, Strip, Grid)
    }
}

@Serializable
internal enum class LetterKind(val title: String, val description: String) {
    Speech("对白", "white speech bubble"), Thought("心声", "thought bubble"),
    Caption("旁白", "rectangular narration box without a tail"), Sound("拟声", "bold sound effect outside any bubble"),
    Shout("爆发", "jagged shouting speech bubble");

    val defaultShape: BubbleShape get() = when (this) {
        Speech -> BubbleShape.OVAL
        Thought -> BubbleShape.CLOUD
        Caption -> BubbleShape.RECT
        Shout -> BubbleShape.BURST
        Sound -> BubbleShape.NONE
    }
}

@Serializable
internal enum class Tail(val title: String, val left: Boolean, val up: Boolean) {
    up_left("左上", true, true), up_right("右上", false, true),
    down_left("左下", true, false), down_right("右下", false, false),
}

@Serializable
internal data class Letter(
    val text: String,
    val kind: LetterKind = LetterKind.Speech,
    val speaker: String = "",
    val x: Float = .5f,
    val y: Float = .2f,
    val size: Float = .043f,
    val tail: Tail = Tail.down_right,
    val id: String = UUID.randomUUID().toString(),
    val vertical: Boolean = false,
    val boxStyle: BubbleShape? = null,
    val rotationDeg: Float = 0f,
    val textColor: Long? = null,
    val fillColor: Long? = null,
    val strokeColor: Long? = null,
) {
    val effectiveShape: BubbleShape get() = boxStyle ?: kind.defaultShape
    val supportsTail: Boolean get() = when (effectiveShape) {
        BubbleShape.OVAL, BubbleShape.CLOUD, BubbleShape.BURST -> true
        BubbleShape.RECT, BubbleShape.NONE -> false
    }
}

@Serializable
internal data class ComicPage(
    val id: String = UUID.randomUUID().toString(),
    val layout: Layout = Layout.Single,
    val rightToLeft: Boolean = false,
    val scenes: List<String> = List(4) { "" },
    val pictures: List<String> = List(4) { "" },
    val cast: List<String> = emptyList(),
    val letters: List<Letter> = emptyList(),
    val fullArt: String? = null,
    val bakedLetters: Boolean = false,
    val composition: String = "",
    val sourceBookId: String? = null,
    val sourcePageId: String? = null,
    val pageMode: PageMode = if (fullArt != null || layout == Layout.Free) PageMode.WHOLE_PAGE else PageMode.MULTI_PANEL,
    val panelSlots: List<PanelSlot> = emptyList(),
) {
    val isWholePage: Boolean get() = pageMode == PageMode.WHOLE_PAGE
    val frames: List<Panel> get() = if (isWholePage) Layout.Single.panels else layout.panels
    val paths: List<String> get() = if (isWholePage) listOf(fullArt.orEmpty()) else pictures.take(frames.size)
    val overlays: List<Letter> get() = letters
    val activeScenes: List<String> get() = if (layout == Layout.Free) scenes.filter { it.isNotBlank() }
        else scenes.take(layout.panels.size)
    val hasScene: Boolean get() = activeScenes.any { it.isNotBlank() }

    internal fun migrateSlots(): ComicPage {
        if (panelSlots.isNotEmpty()) return this
        return copy(panelSlots = layout.panels.mapIndexed { index, panel ->
            // Copies and arrangement snapshots must agree on the original slot identity.
            PanelSlot(id = "${sourcePageId ?: id}:$index", prompt = scenes.getOrNull(index).orEmpty(),
                imagePath = pictures.getOrNull(index).orEmpty(), left = panel.left, top = panel.top,
                width = panel.width, height = panel.height)
        })
    }

    fun switchPageMode(next: PageMode, targetLayout: Layout? = null): ComicPage {
        val resolved = when (next) {
            PageMode.MULTI_PANEL -> targetLayout?.takeIf { it != Layout.Free }
                ?: if (layout == Layout.Free) Layout.Grid else layout
            PageMode.WHOLE_PAGE -> targetLayout ?: layout
        }
        return switchLayout(resolved).copy(pageMode = next)
    }

    fun hasPanelScene(panelIndex: Int) = scenes.getOrNull(panelIndex)?.isNotBlank() == true

    fun blankPanelIndices() = layout.panels.indices.filter { pictures.getOrNull(it).isNullOrBlank() }

    fun blankDrawablePanelIndices() = blankPanelIndices().filter(::hasPanelScene)

    fun panelPrompt(style: String, panelIndex: Int): String {
        val scene = scenes.getOrNull(panelIndex).orEmpty().trim()
        require(panelIndex in layout.panels.indices && scene.isNotBlank()) { "请填写该格分镜" }
        val prompt = "Single borderless manga panel, no text, no speech bubbles, ${style.trim().ifEmpty { "clean ink lines" }}\n$scene"
        require('|' !in prompt && !prompt.contains("text:", ignoreCase = true)) { "分镜中含有提示词分隔符" }
        return prompt
    }

    fun withPanelImage(panelIndex: Int, path: String): ComicPage {
        require(panelIndex in layout.panels.indices) { "格位无效" }
        val updated = pictures.toMutableList()
        while (updated.size <= panelIndex) updated.add("")
        updated[panelIndex] = path
        return withPanelImages(updated)
    }

    internal fun withPanelImages(paths: List<String>) = copy(
        pictures = paths,
        panelSlots = panelSlots.mapIndexed { index, slot ->
            if (index in paths.indices && pictures.getOrNull(index) != paths[index]) slot.copy(imagePath = paths[index])
            else slot
        },
    )

    fun withWholeImage(path: String, baked: Boolean = false) =
        copy(fullArt = path, bakedLetters = baked, pageMode = PageMode.WHOLE_PAGE)

    fun switchLayout(next: Layout): ComicPage {
        if (layout == next) return this
        // Free scripts are in reading order. Grid slots are stored left-to-right, even on right-read pages.
        val slots = scenes.toMutableList()
        while (slots.size < 4) slots.add("")
        if (rightToLeft && (layout == Layout.Grid || next == Layout.Grid) &&
            (layout == Layout.Free || next == Layout.Free)) {
            java.util.Collections.swap(slots, 0, 1)
            java.util.Collections.swap(slots, 2, 3)
        }
        return copy(layout = next, scenes = slots)
    }
    fun withLetter(value: Letter) = copy(letters = letters.map { if (it.id == value.id) value else it })
    fun panelFor(l: Letter): Int = layout.panels.indices.minBy { i ->
        val p = layout.panels[i]
        val dx = p.left + p.width / 2 - l.x
        val dy = p.top + p.height / 2 - l.y
        dx * dx + dy * dy
    }

    fun orderedLetters(): List<Letter> = letters.sortedWith(compareBy<Letter> {
        val i = panelFor(it)
        if (layout == Layout.Grid && rightToLeft) i xor 1 else i
    }.thenBy { it.y }.thenBy { if (rightToLeft) -it.x else it.x })

    fun prompt(style: String, printText: Boolean): String {
        val entries = if (printText) orderedLetters().filter { it.text.isNotBlank() } else emptyList()
        val literal = entries.joinToString("\n\n") { it.text.trim().replace(Regex("\\n[ \\t]*\\n+"), "\n") }
        val visual = buildString {
            append("Manga page, ")
            when (layout) {
                Layout.Free -> append("${composition.trim().ifEmpty { layout.description }}, ")
                Layout.Single -> append("single full-page illustration, ")
                else -> append("exactly ${layout.description}, narrow white gutters, ")
            }
            append(if (rightToLeft) "read right to left" else "read left to right")
            append(", top to bottom. ")
            if (entries.isEmpty()) append("Silent comic, no text, no speech bubbles. ")
            else {
                append("text, ")
                if (literal.any { it in '一'..'鿿' } && literal.none { it in 'ぁ'..'ヿ' }) append("chinese text, ")
                if (literal.any { it in 'ぁ'..'ヿ' }) append("japanese text, ")
                if (literal.any { it in 'a'..'z' || it in 'A'..'Z' }) append("english text, ")
                if (entries.any { it.kind == LetterKind.Speech }) append("speech bubble, ")
            }
            appendLine(style.trim().ifEmpty { "clean ink lines" })
            val panels = if (rightToLeft && layout == Layout.Grid) listOf(1, 0, 3, 2) else layout.panels.indices.toList()
            for (i in panels) {
                val p = layout.panels[i]
                if (layout == Layout.Free) {
                    append(activeScenes.joinToString("\n") { it.trim() })
                } else append("${p.name}: ${scenes.getOrNull(i).orEmpty().trim()}")
                for (l in entries.filter { panelFor(it) == i }) {
                    val row = when ((l.y - p.top) / p.height) { in 0f..0.33f -> "upper"; in .67f..1f -> "lower"; else -> "middle" }
                    val col = when ((l.x - p.left) / p.width) { in 0f..0.33f -> "left"; in .67f..1f -> "right"; else -> "center" }
                    append(" One ${l.kind.description} at $row $col")
                    if (l.speaker.isNotBlank() && l.supportsTail)
                        append(" pointing to ${l.speaker.trim()}")
                    append(".")
                }
                appendLine()
            }
        }.trimEnd()
        require(!Regex("(?i)\\btext:").containsMatchIn(visual) && '|' !in visual && '|' !in literal) {
            "分镜与文字中含有提示词分隔符"
        }
        return if (entries.isEmpty()) visual else "$visual\nText: $literal"
    }
}
