package net.pocketnai.domain.comic

import com.google.common.truth.Truth.assertThat
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import net.pocketnai.data.comic.ComicStore
import net.pocketnai.data.comic.EditHistoryState
import net.pocketnai.domain.chat.Layer
import net.pocketnai.domain.chat.withArtwork
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ComicV2MigrationAndUndoTest {
    @get:Rule val folder = TemporaryFolder()

    // Literal legacy data, including inactive frames, mixed directions and an unrendered free page.
    private val v1 = """
        {
          "title":"灯塔","id":"book","style":"ink","lastPage":"p2","arrangement":null,
          "pages":[
            {"id":"p1","layout":"Pair","rightToLeft":true,"fullArt":"whole.png","bakedLetters":true,
             "scenes":["pier","ocean","boat","bird"],"pictures":["a.png","b.png","c.png","d.png"],
             "cast":["keeper"],"letters":[{"id":"l1","text":"回家吧","kind":"Thought","speaker":"keeper",
             "x":0.7,"y":0.1,"size":0.05,"tail":"up_left"}],"composition":"night"},
            {"id":"p2","layout":"Grid","rightToLeft":false,"fullArt":null,"bakedLetters":false,
             "scenes":["A","B","C","D"],"pictures":["1","","3",""],"cast":[],"letters":[]},
            {"id":"p3","layout":"Free","composition":"diagonal","scenes":["one","two","three","four","five"]}
          ]
        }
    """.trimIndent()

    @Test fun versionlessJsonMigratesOnceWithoutReorderingOrDiscardingAnyPageData() {
        val decoded = Json.decodeFromString<ComicBook>(v1)
        assertThat(decoded.schemaVersion).isEqualTo(1)
        assertThat(ComicBook("new").schemaVersion).isEqualTo(2)
        val migrated = decoded.migrateIfNeeded()
        val first = ComicPage(
            id = "p1", layout = Layout.Pair, rightToLeft = true, fullArt = "whole.png", bakedLetters = true,
            scenes = listOf("pier", "ocean", "boat", "bird"), pictures = listOf("a.png", "b.png", "c.png", "d.png"),
            cast = listOf("keeper"), composition = "night",
            letters = listOf(Letter("回家吧", LetterKind.Thought, "keeper", .7f, .1f, .05f, Tail.up_left, "l1")),
            pageMode = PageMode.WHOLE_PAGE, panelSlots = listOf(
                PanelSlot("p1:0", "pier", "a.png", height = .49f),
                PanelSlot("p1:1", "ocean", "b.png", top = .51f, height = .49f),
            ),
        )
        val grid = decoded.pages[1].copy(pageMode = PageMode.MULTI_PANEL, panelSlots = listOf(
            PanelSlot("p2:0", "A", "1", 0f, 0f, .49f, .49f),
            PanelSlot("p2:1", "B", "", .51f, 0f, .49f, .49f),
            PanelSlot("p2:2", "C", "3", 0f, .51f, .49f, .49f),
            PanelSlot("p2:3", "D", "", .51f, .51f, .49f, .49f),
        ))
        val free = decoded.pages[2].copy(pageMode = PageMode.WHOLE_PAGE, panelSlots = listOf(PanelSlot("p3:0", "one")))
        assertThat(migrated).isEqualTo(ComicBook("灯塔", "book", "ink", listOf(first, grid, free), "p2",
            readingDirection = ReadingDirection.RTL, schemaVersion = 2))
        assertThat(migrated.migrateIfNeeded()).isSameInstanceAs(migrated)
        assertThat(Json.decodeFromString<ComicBook>(Json.encodeToString(migrated))).isEqualTo(migrated)
        val custom = PanelSlot(prompt = "custom", cropScale = 1.5f, cropOffsetY = -.1f)
        val old = decoded.copy(pages = listOf(free.copy(panelSlots = listOf(custom))), readingDirection = ReadingDirection.RTL)
        assertThat(old.migrateIfNeeded()).isEqualTo(old.copy(schemaVersion = 2))
        val future = decoded.copy(schemaVersion = 3)
        assertThat(future.migrateIfNeeded()).isSameInstanceAs(future)
    }

    @Test fun directionSyncAndPageInheritanceAreExplicit() {
        val book = Json.decodeFromString<ComicBook>(v1).migrateIfNeeded().copy(defaultCast = listOf("default"))
        val rtl = book.withReadingDirection(ReadingDirection.RTL)
        assertThat(rtl.pages.all { it.rightToLeft }).isTrue()
        val ltr = rtl.withReadingDirection(ReadingDirection.LTR)
        assertThat(ltr.readingDirection).isEqualTo(ReadingDirection.LTR)
        assertThat(ltr.pages.none { it.rightToLeft }).isTrue()
        val blank = rtl.newPage()
        assertThat(blank).isEqualTo(ComicPage(id = blank.id, layout = Layout.Free, rightToLeft = true, cast = book.defaultCast))
        val next = rtl.newPage(book.pages[1])
        assertThat(next).isEqualTo(ComicPage(id = next.id, layout = Layout.Grid, rightToLeft = true, cast = book.defaultCast))
        val afterWhole = ltr.newPage(book.pages.first())
        assertThat(afterWhole).isEqualTo(ComicPage(id = afterWhole.id, layout = Layout.Pair,
            pageMode = PageMode.WHOLE_PAGE, cast = listOf("keeper")))
    }

    @Test fun switchModesAndUndoArtworkPreserveInactiveLayersAndSlots() {
        val first = Json.decodeFromString<ComicBook>(v1).migrateIfNeeded().pages.first()
        val panels = first.switchPageMode(PageMode.MULTI_PANEL)
        assertThat(panels.frames).isEqualTo(Layout.Pair.panels)
        assertThat(panels.paths).containsExactly("a.png", "b.png").inOrder()
        assertThat(panels.fullArt).isEqualTo(first.fullArt)
        assertThat(panels.switchPageMode(PageMode.WHOLE_PAGE)).isEqualTo(first)
        val replacement = panels.withArtwork("new", 2)
        assertThat(replacement.panelSlots[1]).isEqualTo(panels.panelSlots[1].copy(imagePath = "new"))
        val book = ComicBook("book", pages = listOf(panels))
        val updated = book.replaceArtwork(mapOf(1 to replacement))
        val loaded = Json.decodeFromString<ComicBook>(Json.encodeToString(updated))
        assertThat(loaded.arrangement!!.restore(loaded, emptyList())).isEqualTo(book)
        val whole = replacement.withWholeImage("next", baked = true)
        assertThat(whole.paths).containsExactly("next")
        assertThat(whole.pictures).containsExactly("a.png", "new", "c.png", "d.png").inOrder()
        assertThat(whole.switchPageMode(PageMode.MULTI_PANEL)).isEqualTo(replacement.copy(fullArt = "next"))
        val free = first.switchPageMode(PageMode.WHOLE_PAGE, Layout.Free)
        assertThat(free.switchPageMode(PageMode.MULTI_PANEL, Layout.Free).layout).isEqualTo(Layout.Grid)
        assertThat(free.switchPageMode(PageMode.MULTI_PANEL, Layout.Strip).layout).isEqualTo(Layout.Strip)
    }

    @Test fun migratedCoversAndExistingUndoRecordsRemainUsable() {
        val blank = ComicBook("blank", schemaVersion = 1).migrateIfNeeded()
        assertThat(blank.blankCover()).isEqualTo(blank.pages.single())
        val source = ComicBook("art", pages = listOf(ComicPage(fullArt = "one")))
        val copied = blank.appendCopy(source)
        assertThat(copied.pages).hasSize(1)
        assertThat(copied.arrangement!!.restore(copied, listOf(source))).isEqualTo(blank)
        val started = blank.pages.single().copy(panelSlots = listOf(PanelSlot(prompt = "draft")))
        assertThat(blank.edit(started).blankCover()).isNull()
        val old = Json.decodeFromString<ComicBook>(v1)
        val changed = old.replaceArtwork(mapOf(2 to old.pages[1].withArtwork("two", 2))).migrateIfNeeded()
        assertThat(changed.arrangement!!.restore(changed, emptyList())).isEqualTo(old.migrateIfNeeded())
    }

    @Test fun panelHelpersUseOnlyDrawableActiveScenesAndKeepShortLegacyListsSafe() {
        val page = ComicPage(layout = Layout.Grid, scenes = listOf(" sky ", " ", "tree", "rain", "inactive"),
            pictures = listOf("", " ", "done"), fullArt = "backup")
        assertThat(page.blankPanelIndices()).containsExactly(0, 1, 3).inOrder()
        assertThat(page.blankDrawablePanelIndices()).containsExactly(0, 3).inOrder()
        assertThat(page.panelPrompt(" ink ", 0)).endsWith("ink\nsky")
        assertThat(page.panelPrompt("", 3)).doesNotContain("tree")
        assertThat(page.hasPanelScene(-1)).isFalse()
        for (i in listOf(-1, 1, 4, 10)) assertThat(runCatching { page.panelPrompt("", i) }.isFailure).isTrue()
        for (bad in listOf("a|b", "TeXt: extra")) {
            assertThat(runCatching { page.panelPrompt(bad, 0) }.isFailure).isTrue()
            assertThat(runCatching { page.copy(scenes = listOf(bad)).panelPrompt("", 0) }.isFailure).isTrue()
        }
        assertThat(page.withPanelImage(3, "new")).isEqualTo(page.copy(pictures = listOf("", " ", "done", "new")))
        assertThat(runCatching { page.withPanelImage(4, "invalid") }.isFailure).isTrue()
    }

    @Test fun layerStyleDefaultsOverridesAndPartialEditsSurviveSerialization() {
        val shapes = mapOf(LetterKind.Speech to BubbleShape.OVAL, LetterKind.Thought to BubbleShape.CLOUD,
            LetterKind.Caption to BubbleShape.RECT, LetterKind.Shout to BubbleShape.BURST, LetterKind.Sound to BubbleShape.NONE)
        for ((kind, shape) in shapes) {
            val letter = Letter("test", kind)
            assertThat(letter.effectiveShape).isEqualTo(shape)
            assertThat(letter.supportsTail).isEqualTo(kind !in listOf(LetterKind.Caption, LetterKind.Sound))
        }
        val patch = Json.decodeFromString<Layer>("""{"kind":"shout","text":"嘿","x":0.2,"y":0.3,"vertical":true,
            "box_style":"RECT","rotation_deg":-180,"text_color":4294967295,"fill_color":0,"stroke_color":27}""")
        val styled = patch.applyTo(null)
        assertThat(styled).isEqualTo(Letter("嘿", LetterKind.Shout, x = .2f, y = .3f, size = .036f, id = styled.id, vertical = true,
            boxStyle = BubbleShape.RECT, rotationDeg = -180f, textColor = 0xffffffffL, fillColor = 0L, strokeColor = 27L))
        assertThat(styled.effectiveShape).isEqualTo(BubbleShape.RECT)
        assertThat(styled.supportsTail).isFalse()
        assertThat(Json.decodeFromString<Letter>(Json.encodeToString(styled))).isEqualTo(styled)
        assertThat(Layer("好", "shout", .2f, .3f).applyTo(styled)).isEqualTo(styled.copy(text = "好"))
        // Switching kind without explicit box_style clears stale shape override; matching default normalizes to null.
        val switchedToSpeech = Layer("普通话", "speech", .2f, .3f).applyTo(styled)
        assertThat(switchedToSpeech.kind).isEqualTo(LetterKind.Speech)
        assertThat(switchedToSpeech.boxStyle).isNull()
        assertThat(switchedToSpeech.effectiveShape).isEqualTo(BubbleShape.OVAL)
        val redundantBurst = Json.decodeFromString<Layer>("""{"kind":"shout","text":"吼","x":0.5,"y":0.5,"box_style":"BURST"}""").applyTo(null)
        assertThat(redundantBurst.boxStyle).isNull()
        assertThat(redundantBurst.effectiveShape).isEqualTo(BubbleShape.BURST)
        for (angle in listOf(-181f, 181f, Float.NaN)) {
            assertThat(runCatching { patch.copy(rotation_deg = angle).applyTo(styled) }.isFailure).isTrue()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun withStore(test: suspend (ComicStore, File) -> Unit) = runBlocking {
        val file = File(folder.root, "comic-books.json").apply { writeText("[$v1]") }
        val job = SupervisorJob()
        Dispatchers.setMain(Dispatchers.Unconfined)
        try {
            val store = ComicStore(folder.root, CoroutineScope(job + Dispatchers.Default))
            withTimeout(10_000) {
                store.books.filterNotNull().first()
                test(store, file)
            }
        } finally {
            job.cancelAndJoin()
            Dispatchers.resetMain()
        }
    }

    private fun ComicStore.book() = checkNotNull(books.value).single { it.id == "book" }
    private fun File.savedBook() = Json.decodeFromString<List<ComicBook>>(readText()).single()

    @Test fun storeMigratesBeforePublishingAndTracksRealEditsWithoutRecordingNavigation() = withStore { store, file ->
        val original = store.book()
        assertThat(original).isEqualTo(Json.decodeFromString<ComicBook>(v1).migrateIfNeeded())
        assertThat(file.savedBook()).isEqualTo(original)
        assertThat(store.historyState.value).isEmpty()
        val id = original.id
        val page = original.pages.first()
        val moved = page.overlays.single().copy(x = .2f, y = .4f)
        store.moveLetter(id, page.id, moved)
        store.selectPage(id, "p3")
        val afterMove = store.book()
        assertThat(afterMove.pages.first().overlays.single()).isEqualTo(moved)
        assertThat(store.reorder(afterMove, 0, 1)).isTrue()
        val reordered = store.book()
        val before = reordered.pages[1]
        val after = before.withLetter(moved.copy(size = .07f))
        assertThat(store.replacePage(id, 1, before, after)).isTrue()
        assertThat(store.replacePage(id, 1, before, after)).isFalse()
        store.save(store.book().copy(title = "edited"))
        val edited = store.book()
        assertThat(store.historyState.value[id]).isEqualTo(EditHistoryState(canUndo = true))
        assertThat(store.undoEdit(id)).isTrue()
        assertThat(store.book()).isEqualTo(reordered.edit(after))
        store.selectPage(id, "p3")
        assertThat(store.undoEdit(id)).isTrue()
        assertThat(store.book()).isEqualTo(reordered.copy(lastPage = "p3"))
        assertThat(store.undoEdit(id)).isTrue()
        assertThat(store.book()).isEqualTo(afterMove)
        assertThat(store.undoEdit(id)).isTrue()
        assertThat(store.book()).isEqualTo(original.copy(lastPage = "p3"))
        assertThat(store.undoEdit(id)).isFalse()
        assertThat(store.historyState.value[id]).isEqualTo(EditHistoryState(canRedo = true))
        repeat(4) { assertThat(store.redoEdit(id)).isTrue() }
        assertThat(store.book()).isEqualTo(edited.copy(lastPage = "p3"))
        assertThat(store.redoEdit(id)).isFalse()
        assertThat(store.undoEdit(id)).isTrue()
        store.save(store.book().copy(style = "watercolor"))
        assertThat(store.redoEdit(id)).isFalse()
    }

    @Test fun historyIsBoundedPerBookAndClearedOnDelete() = withStore { store, _ ->
        val original = store.book()
        val other = ComicBook("other")
        store.save(other)
        store.save(other.copy(title = "second"))
        repeat(32) { store.save(original.copy(title = "edit $it")) }
        repeat(30) { assertThat(store.undoEdit(original.id)).isTrue() }
        assertThat(store.book().title).isEqualTo("edit 1")
        assertThat(store.undoEdit(original.id)).isFalse()
        assertThat(store.undoEdit(other.id)).isTrue()
        assertThat(store.books.value.orEmpty()).contains(other)
        assertThat(store.redoEdit(original.id)).isTrue()
        store.delete(original.id)
        assertThat(store.historyState.value).doesNotContainKey(original.id)
        store.save(original)
        assertThat(store.undoEdit(original.id)).isFalse()
        assertThat(store.redoEdit(original.id)).isFalse()
        assertThat(store.redoEdit(other.id)).isTrue()
    }

    @Test fun everyPanelIsDurableBeforeTheNextRequestEvenIfTheBatchFails() = withStore { store, file ->
        val initial = store.book()
        val page = initial.pages.first()
        store.renderPanel(initial, page, 0) { "first.png" }
        store.rendering.first { it == null }
        val one = store.book()
        val first = one.pages.first()
        assertThat(first.pageMode).isEqualTo(PageMode.MULTI_PANEL)
        assertThat(first.fullArt).isEqualTo("whole.png")
        assertThat(first.paths).containsExactly("first.png", "b.png").inOrder()
        assertThat(file.savedBook()).isEqualTo(one)
        val calls = mutableListOf<Int>()
        var checkpoint: ComicBook? = null
        store.renderPanels(one, first, listOf(1, 0)) { index ->
            calls += index
            if (index == 0) {
                checkpoint = file.savedBook()
                error("offline failure")
            }
            "second.png"
        }
        store.rendering.first { it == null }
        assertThat(calls).containsExactly(1, 0).inOrder()
        assertThat(store.error.value).isEqualTo("offline failure")
        val partial = one.edit(first.withPanelImage(1, "second.png"))
        assertThat(checkpoint).isEqualTo(partial)
        assertThat(store.book()).isEqualTo(partial)
        assertThat(file.savedBook()).isEqualTo(partial)
        store.render(partial, partial.pages.first(), baked = false) { "new-whole.png" }
        store.rendering.first { it == null }
        val whole = store.book().pages.first()
        assertThat(whole).isEqualTo(partial.pages.first().withWholeImage("new-whole.png"))
        assertThat(file.savedBook()).isEqualTo(store.book())
    }

    @Test fun busyBookBlocksUndoAndRedoAndStaleResultsCannotOverwriteEdits() = withStore { store, _ ->
        val initial = store.book()
        store.save(initial.copy(title = "1"))
        store.save(initial.copy(title = "2"))
        assertThat(store.undoEdit(initial.id)).isTrue()
        val book = store.book()
        val page = book.pages.first()
        val started = CompletableDeferred<Unit>()
        val pending = CompletableDeferred<String>()
        val calls = mutableListOf<Int>()
        store.renderPanels(book, page, listOf(0, 1)) {
            calls += it
            started.complete(Unit)
            pending.await()
        }
        started.await()
        assertThat(store.rendering.value).isEqualTo(page.id)
        assertThat(store.undoEdit(book.id)).isFalse()
        assertThat(store.redoEdit(book.id)).isFalse()
        val edited = book.edit(page.copy(composition = "manual"))
        store.save(edited)
        pending.complete("late.png")
        store.rendering.first { it == null }
        assertThat(calls).containsExactly(0)
        assertThat(store.book()).isEqualTo(edited)
        assertThat(store.error.value).contains("页面已修改")
        assertThat(store.undoEdit(book.id)).isTrue()
        assertThat(store.book()).isEqualTo(book)
    }
}
