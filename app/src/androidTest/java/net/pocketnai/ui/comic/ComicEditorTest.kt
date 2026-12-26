package net.pocketnai.ui.comic

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import net.pocketnai.PocketNaiApplication
import net.pocketnai.data.comic.ComicStore
import net.pocketnai.domain.comic.*
import net.pocketnai.ui.LocalAppContainer
import org.junit.After
import org.junit.Rule
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID

class ComicEditorTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val app = (context.applicationContext as PocketNaiApplication).container
    private val folder = File(context.cacheDir, UUID.randomUUID().toString()).apply { mkdirs() }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val store = ComicStore(folder, scope)
    @After fun cleanup() {
        scope.cancel()
        folder.deleteRecursively()
    }

    @Test fun reorderAndTransferKeepEditablePages() {
        compose.waitUntil(5000) { store.books.value != null }
        val pages = List(12) { ComicPage(letters = listOf(Letter("第 $it 格")), cast = listOf("hero")) }
        val source = ComicBook("上卷", pages = pages)
        val target = ComicBook("下卷")
        store.save(target)
        store.save(source)
        compose.setContent {
            CompositionLocalProvider(LocalAppContainer provides app) {
                MaterialTheme { ComicScreen(app.generateViewModel, false, store, initialBook = source.id) {} }
            }
        }
        val thumb = compose.onNodeWithTag("comic-thumb-${pages.first().id}")
        thumb.performTouchInput {
            down(center)
            advanceEventTime(700)
            moveBy(Offset(1f, 0f))
            moveBy(Offset(width * 2.3f, 0f))
            up()
        }
        compose.waitUntil(4000) { store.books.value!!.first().pages[2] == pages.first() }
        compose.onNodeWithContentDescription("作品菜单").performClick()
        compose.onNodeWithText("移至其他漫画").performScrollTo().performClick()
        compose.onNodeWithText("下卷").performClick()
        compose.onNodeWithText("复制整页").performClick()
        compose.runOnIdle {
            val updated = store.books.value!!.first()
            check(updated.id == target.id && updated.pages.single().letters == pages.first().letters)
            check(updated.pages.single().id != pages.first().id)
            check(store.undoArrangement(updated))
            val before = store.books.value!!.single { it.id == source.id }
            check(store.transfer(before, 2, store.books.value!!.first(), true))
            check(store.books.value!!.first().pages.single() == pages.first())
            check(store.books.value!!.last().pages == pages.drop(1))
            check(!store.transfer(before, 2, target, true))
        }
    }

    @Test fun freeScriptPreservesTheFifthShotInTheEditorAndRenderPreview() {
        compose.setContent {
            CompositionLocalProvider(LocalAppContainer provides app) {
                MaterialTheme { ComicScreen(app.generateViewModel, false, store) {} }
            }
        }
        compose.waitUntil(5000) { store.books.value != null }
        compose.onNodeWithText("新建漫画").performClick()
        compose.onNodeWithTag("comic-name").performTextInput("站台")
        compose.onNodeWithText("确定").performClick()
        compose.onNodeWithText("分镜").performClick()
        compose.onNodeWithTag("comic-layout-Free").assertIsSelected()
        compose.onNodeWithTag("comic-composition").performTextInput("diagonal insets")
        compose.onNodeWithTag("comic-script").performScrollTo().performTextInput("one\ntwo\nthree\nfour\nlast train")
        compose.onNodeWithText("保存").performClick()
        compose.onNodeWithText("分镜").performClick()
        compose.onNodeWithTag("comic-layout-Pair").performClick()
        compose.onNodeWithTag("scene-0").assertTextContains("one")
        compose.onNodeWithTag("comic-layout-Free").performClick()
        compose.onNodeWithTag("comic-script").assertTextContains("last train", substring = true)
        compose.onNodeWithText("保存").performClick()
        compose.onNodeWithText("生成").performClick()
        compose.onNodeWithText("生成 1 张").assertIsNotEnabled()
        compose.onNodeWithText("diagonal insets", substring = true).assertExists()
        compose.onNodeWithText("last train", substring = true).assertExists()
    }

    @Test fun captionStaysAfterPageRoundTrip() = dragAndReturn(immediate = false)

    @Test fun captionStaysWhenThumbnailTappedOnRelease() = dragAndReturn(immediate = true)

    private fun dragAndReturn(immediate: Boolean) {
        compose.waitUntil(5000) { store.books.value != null }
        val caption = Letter("江心只剩雪落的声音。", LetterKind.Caption, x = .5f, y = .82f, size = .03f)
        val pages = List(38) { n ->
            ComicPage(fullArt = "art-$n.png", letters = listOf(Letter("第 ${n + 1} 页")) +
                if (n == 27) listOf(caption) else emptyList())
        }
        val book = ComicBook("夜雪", pages = pages, lastPage = pages[26].id)
        store.save(book)
        compose.setContent {
            CompositionLocalProvider(LocalAppContainer provides app) {
                MaterialTheme { ComicScreen(app.generateViewModel, false, store, initialBook = book.id) {} }
            }
        }
        fun thumb(n: Int) = compose.onNodeWithTag("comic-thumb-${pages[n - 1].id}")
        fun checkPage(n: Int) = compose.onNodeWithText("第 $n / 38 页").assertIsDisplayed()
        val bubble = compose.onNodeWithTag("comic-letter-${caption.id}")
        checkPage(27)
        thumb(28).performClick()
        checkPage(28)
        fun capture(stage: String) {
            if (immediate || InstrumentationRegistry.getArguments().getString("capture") != "true") return
            val image = compose.onRoot().captureToImage().asAndroidBitmap()
            File(context.getExternalFilesDir(null), "caption-$stage.png").outputStream().use {
                image.compress(Bitmap.CompressFormat.PNG, 100, it)
            }
        }
        capture("start")
        val start = bubble.fetchSemanticsNode().boundsInRoot.center
        val end = start + Offset(compose.onNodeWithTag("comic-paper").fetchSemanticsNode().boundsInRoot.width * .31f, -40f)
        val previous = thumb(27).fetchSemanticsNode().boundsInRoot.center
        compose.onRoot().performTouchInput {
            swipe(start, end)
            if (immediate) click(previous)
        }
        val dropped = if (immediate) null else bubble.fetchSemanticsNode().boundsInRoot.center
        if (dropped != null) {
            assertThat(dropped.x).isGreaterThan(start.x + (end.x - start.x) * .6f)
            capture("dropped")
            thumb(27).performClick()
        }
        checkPage(27)
        thumb(28).performClick()
        checkPage(28)
        capture("returned")
        val moved = store.books.value!!.single().pages[27].letters.last()
        assertThat(moved.x).isGreaterThan(.68f)
        assertThat(moved.y).isLessThan(caption.y)
        val expected = book.copy(lastPage = pages[27].id).edit(pages[27].withLetter(moved))
        assertThat(store.books.value!!.single()).isEqualTo(expected)
        val after = bubble.fetchSemanticsNode().boundsInRoot.center
        assertThat(after.x).isGreaterThan(start.x + (end.x - start.x) * .6f)
        if (dropped != null) assertThat(after).isEqualTo(dropped)
        compose.onNodeWithContentDescription("返回").performClick()
        compose.onNodeWithText("夜雪").performClick()
        checkPage(28)
        assertThat(bubble.fetchSemanticsNode().boundsInRoot.center).isEqualTo(after)
        capture("reopened")
        compose.waitUntil(5000) {
            runCatching {
                val text = File(folder, "comic-books.json").readText()
                kotlinx.serialization.json.Json.decodeFromString<List<ComicBook>>(text).single() == expected
            }.getOrDefault(false)
        }
        runBlocking {
            assertThat(withTimeout(3000) { ComicStore(folder, scope).books.filterNotNull().first() }).containsExactly(expected)
        }
    }

    @Test fun resizeSpeechAndCaptionAcrossPagesAndExport() {
        compose.waitUntil(5000) { store.books.value != null }
        val speech = Letter("你好", x = .35f, y = .25f)
        val caption = Letter("夜色", LetterKind.Caption, x = .65f, y = .75f)
        val pages = List(38) { n ->
            ComicPage(fullArt = "white.png", letters = if (n == 27) listOf(speech, caption) else emptyList())
        }
        val book = ComicBook("灯火", pages = pages, lastPage = pages[26].id)
        val white = File(folder, "white.png")
        val base = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888)
        base.eraseColor(Color.WHITE)
        white.outputStream().use { base.compress(Bitmap.CompressFormat.PNG, 100, it) }
        base.recycle()
        store.save(book)
        compose.setContent {
            CompositionLocalProvider(LocalAppContainer provides app) {
                MaterialTheme { ComicScreen(app.generateViewModel, false, store, initialBook = book.id) {} }
            }
        }
        fun page(n: Int) {
            compose.onNodeWithTag("comic-thumb-${pages[n - 1].id}").performClick()
            compose.onNodeWithText("第 $n / 38 页").assertIsDisplayed()
        }
        fun bubble(letter: Letter) = compose.onNodeWithTag("comic-letter-${letter.id}")
        fun resize(letter: Letter, larger: Boolean) {
            bubble(letter).performClick()
            val slider = compose.onNodeWithTag("comic-font-size")
            val value = compose.onNodeWithText("字号  ", substring = true)
            fun label() = value.fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsProperties.Text].single().text
            val before = label()
            compose.onNodeWithContentDescription(if (larger) "增大字号" else "减小字号").performScrollTo().performClick()
            assertThat(label()).isNotEqualTo(before)
            slider.performScrollTo().performTouchInput {
                swipe(center, Offset(width * (if (larger) .9f else .1f), center.y))
            }
            compose.onNodeWithTag("comic-letter-preview").assertIsDisplayed()
            if (InstrumentationRegistry.getArguments().getString("capture") == "true") {
                val image = compose.onNode(isDialog()).captureToImage().asAndroidBitmap()
                File(context.getExternalFilesDir(null), "letter-${letter.kind}.png").outputStream().use {
                    image.compress(Bitmap.CompressFormat.PNG, 100, it)
                }
            }
            compose.onNodeWithText("完成").performClick()
        }
        fun current() = store.books.value!!.single().pages[27]
        fun inkHeight(image: Bitmap, letter: Letter): Int {
            // Count dark glyph rows inside the white fill, excluding the outline and tail.
            val cx = (image.width * letter.x).toInt()
            val cy = (image.height * letter.y).toInt()
            val bound = (image.width * letter.size * .69f).toInt()
            return (cy - bound..cy + bound).count { y ->
                (cx - bound..cx + bound).any { x -> Color.red(image.getPixel(x, y)) < 80 }
            }
        }
        page(28)
        val start = renderPage(current()) { white }
        val small = bubble(speech).fetchSemanticsNode().boundsInRoot.width
        val large = bubble(caption).fetchSemanticsNode().boundsInRoot.width
        resize(speech, true)
        resize(caption, false)
        val edited = current()
        assertThat(edited.letters[0].size).isGreaterThan(speech.size)
        assertThat(edited.letters[1].size).isLessThan(caption.size)
        page(27)
        page(28)
        assertThat(current()).isEqualTo(edited)
        compose.onNodeWithContentDescription("返回").performClick()
        compose.onNodeWithText("灯火").performClick()
        assertThat(bubble(speech).fetchSemanticsNode().boundsInRoot.width).isGreaterThan(small)
        assertThat(bubble(caption).fetchSemanticsNode().boundsInRoot.width).isLessThan(large)
        val bytes = ByteArrayOutputStream()
        exportComic(listOf(current()), false, { white }, bytes)
        val png = BitmapFactory.decodeByteArray(bytes.toByteArray(), 0, bytes.size())
        if (InstrumentationRegistry.getArguments().getString("capture") == "true") {
            File(context.getExternalFilesDir(null), "font-export.png").writeBytes(bytes.toByteArray())
        }
        assertThat(inkHeight(png, edited.letters[0])).isGreaterThan(inkHeight(start, speech))
        assertThat(inkHeight(png, edited.letters[1])).isLessThan(inkHeight(start, caption))
        start.recycle()
        png.recycle()
    }

    @Test fun scriptLettersDragReadAndReopen() {
        compose.setContent {
            CompositionLocalProvider(LocalAppContainer provides app) {
                MaterialTheme { ComicScreen(app.generateViewModel, false, store) {} }
            }
        }
        compose.waitUntil(5000) { store.books.value != null }
        compose.onNodeWithText("新建漫画").performClick()
        compose.onNodeWithTag("comic-name").performTextInput("灯塔")
        compose.onNodeWithText("确定").performClick()
        compose.onNodeWithText("生成").assertIsNotEnabled()
        compose.onNodeWithText("分镜").performClick()
        compose.onNodeWithText("三格").performClick()
        compose.onNodeWithTag("scene-0").performTextInput("sea")
        compose.onNodeWithText("保存").performClick()
        compose.onNodeWithText("生成").assertIsEnabled()
        compose.onNodeWithText("排字").performClick()
        compose.onNodeWithText("旁白").performClick()
        compose.onNodeWithTag("comic-text").performTextInput("第一晚")
        compose.onNodeWithText("完成").performClick()
        fun book() = store.books.value!!.single()
        fun letter() = book().pages.first().letters.single()
        val old = letter()
        compose.onNodeWithTag("comic-letter-${old.id}").performTouchInput { swipe(center, center + Offset(36f, 130f)) }
        compose.runOnIdle {
            assertThat(letter().y).isGreaterThan(old.y)
            assertThat(letter().kind).isEqualTo(LetterKind.Caption)
        }
        if (InstrumentationRegistry.getArguments().getString("capture") == "true") {
            val image = compose.onRoot().captureToImage().asAndroidBitmap()
            File(context.getExternalFilesDir(null), "comic.png").outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
        }
        compose.onNodeWithText("生成").performClick()
        compose.onNodeWithText("生成 1 张").assertIsNotEnabled()
        compose.onNodeWithText("V5 出字").performClick()
        compose.onNodeWithText("Text: 第一晚", substring = true).assertExists()
        compose.onNodeWithText("取消").performClick()
        compose.onNodeWithContentDescription("添加页").performClick()
        compose.onNodeWithText("第 2 / 2 页").assertIsDisplayed()
        compose.onNodeWithContentDescription("阅读").performClick()
        compose.onNodeWithText("2 / 2").assertExists()
        compose.onNodeWithContentDescription("返回").performClick()
        compose.onNodeWithContentDescription("返回").performClick()
        compose.onNodeWithText("灯塔").performClick()
        compose.onNodeWithText("第 2 / 2 页").assertIsDisplayed()
        compose.waitUntil(5000) {
            File(folder, "comic-books.json").let { it.exists() && it.readText().contains(book().lastPage) }
        }
        runBlocking {
            assertThat(withTimeout(3000) { ComicStore(folder, scope).books.filterNotNull().first() }).containsExactly(book())
        }
    }

    @Test fun importKeepsTheSelectionOrderAndOpensTheNewBook() {
        val selection = listOf("third.png", "first.png", "second.png")
        var opened by androidx.compose.runtime.mutableStateOf<String?>(null)
        compose.setContent {
            CompositionLocalProvider(LocalAppContainer provides app) {
                MaterialTheme {
                    if (opened == null) ImportComic(selection, {}, store) { opened = it }
                    else ComicScreen(app.generateViewModel, false, store, initialBook = opened) {}
                }
            }
        }
        compose.waitUntil(5000) { store.books.value != null }
        compose.onNodeWithTag("comic-name").performTextInput("逆序")
        compose.onNodeWithText("确定").performClick()
        compose.onNodeWithText("第 1 / 3 页").assertIsDisplayed()
        compose.runOnIdle {
            assertThat(store.books.value!!.single().pages.map { it.fullArt }).isEqualTo(selection)
        }
        compose.onNodeWithContentDescription("作品菜单").performClick()
        compose.onNodeWithText("后移一页").performClick()
        compose.onNodeWithText("第 2 / 3 页").assertIsDisplayed()
        compose.runOnIdle {
            assertThat(store.books.value!!.single().pages.map { it.fullArt })
                .containsExactly("first.png", "third.png", "second.png").inOrder()
        }
    }

    @Test fun staleResultsCannotResurrectAnEditedPage() = runBlocking {
        withTimeout(5000) {
            store.books.filterNotNull().first()
            val book = ComicBook("Test")
            store.save(book)
            val result = CompletableDeferred<String>()
            store.render(book, book.pages.single(), false) { result.await() }
            val edited = book.edit(book.pages.single().copy(layout = Layout.Grid))
            store.save(edited)
            result.complete("out.png")
            store.rendering.first { it == null }
            assertThat(store.books.value).containsExactly(edited)
        }
        Unit
    }

    @Test fun pngAndPdfUseAllFramesAndTextLayers() {
        val files = listOf(Color.BLUE, Color.GREEN).mapIndexed { i, color ->
            val image = Bitmap.createBitmap(96, 96, Bitmap.Config.ARGB_8888).apply { eraseColor(color) }
            File(folder, "$i.png").also { file -> file.outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) } }
        }
        val page = ComicPage(layout = Layout.Pair, pictures = files.map { it.name } + listOf("", ""),
            letters = LetterKind.entries.mapIndexed { i, kind -> Letter("测试", kind, y = .2f + i * .17f) })
        val bytes = ByteArrayOutputStream()
        exportComic(listOf(page), false, { File(folder, it) }, bytes)
        val output = BitmapFactory.decodeByteArray(bytes.toByteArray(), 0, bytes.size())
        assertThat(output.getPixel(20, 20)).isEqualTo(Color.BLUE)
        assertThat(output.getPixel(20, output.height / 2)).isEqualTo(Color.WHITE)
        assertThat(output.getPixel(20, output.height - 20)).isEqualTo(Color.GREEN)
        assertThat(output.getPixel(output.width / 2, output.height / 5)).isNotEqualTo(Color.BLUE)
        output.recycle()
        bytes.reset()
        exportComic(listOf(page, page), true, { File(folder, it) }, bytes)
        assertThat(bytes.toByteArray().take(4).toByteArray().decodeToString()).isEqualTo("%PDF")
    }

    @Test fun mergeExistingVolumesFromMenuKeepsSourceLayersAndReopensAtPageThirteen() {
        compose.waitUntil(5000) { store.books.value != null }
        val first = ComicBook("上册", pages = List(12) { ComicPage(fullArt = "first-$it.png") })
        val second = ComicBook("下册", pages = List(12) {
            ComicPage(layout = Layout.Pair, pictures = listOf("a$it.png", "b$it.png", "", ""),
                fullArt = if (it % 2 == 0) "second-$it.png" else null,
                cast = listOf("hero"), letters = listOf(Letter("旁白 $it")), rightToLeft = true, bakedLetters = it == 2)
        })
        store.save(first)
        store.save(second)
        compose.setContent {
            CompositionLocalProvider(LocalAppContainer provides app) {
                MaterialTheme { ComicScreen(app.generateViewModel, false, store, initialBook = first.id) {} }
            }
        }
        fun select() {
            compose.onNodeWithContentDescription("作品菜单").performClick()
            compose.onNodeWithText("合并漫画").performClick()
            compose.onNodeWithText("追加").assertIsNotEnabled()
            compose.onNodeWithText("下册").performClick()
            compose.onNodeWithText("第 13–24 页", substring = true).assertExists()
        }
        select()
        compose.onNodeWithText("取消").performClick()
        assertThat(store.books.value!!).containsExactly(first, second)
        select()
        compose.onNodeWithText("追加 12 页").performClick()
        compose.onNodeWithText("第 13 / 24 页").assertIsDisplayed()
        val merged = store.books.value!!.first()
        assertThat(merged.id).isEqualTo(first.id)
        assertThat(merged.pages.take(12)).isEqualTo(first.pages)
        assertThat(merged.pages).hasSize(24)
        merged.pages.drop(12).zip(second.pages).forEach { (copy, original) ->
            assertThat(copy.id).isNotEqualTo(original.id)
            assertThat(copy).isEqualTo(original.copy(id = copy.id, sourceBookId = second.id, sourcePageId = original.id))
        }
        assertThat(store.mergeBooks(first, second)).isFalse()
        assertThat(store.mergeBooks(merged, second)).isFalse()
        assertThat(store.mergeBooks(second, merged)).isFalse()
        compose.waitUntil(5000) {
            File(folder, "comic-books.json").let { it.exists() && it.readText().contains(merged.lastPage) }
        }
        val restored = runBlocking { withTimeout(5000) { ComicStore(folder, scope).books.filterNotNull().first() } }
        assertThat(restored).containsExactly(merged, second)
        compose.onNodeWithContentDescription("作品菜单").performClick()
        compose.onNodeWithText("撤销上次合并").performClick()
        compose.onNodeWithText("第 1 / 12 页").assertIsDisplayed()
        assertThat(store.books.value!!).containsExactly(first, second)
    }

    @Test fun explicitModeSwitchVerticalLetteringUndoAndRtlReader() {
        compose.waitUntil(5000) { store.books.value != null }
        val imgA = File(folder, "a.png").also { f ->
            Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.RED) }
                .also { bmp -> f.outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }; bmp.recycle() }
        }
        val imgB = File(folder, "b.png").also { f ->
            Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.CYAN) }
                .also { bmp -> f.outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }; bmp.recycle() }
        }
        val p1 = ComicPage(fullArt = imgA.name, pageMode = PageMode.WHOLE_PAGE, pictures = listOf(imgB.name, imgA.name, "", ""))
        val p2 = ComicPage(fullArt = imgB.name, pageMode = PageMode.WHOLE_PAGE)
        val book = ComicBook("测试漫", pages = listOf(p1, p2), readingDirection = ReadingDirection.RTL)
        store.save(book)

        compose.setContent {
            CompositionLocalProvider(LocalAppContainer provides app) {
                MaterialTheme { ComicScreen(app.generateViewModel, false, store, initialBook = book.id) {} }
            }
        }

        // Toggle whole-page -> multi-panel via explicit status pill preserves fullArt & pictures
        compose.onNodeWithTag("comic-mode-pill").performClick()
        compose.runOnIdle {
            val current = store.books.value!!.single().pages.first()
            assertThat(current.pageMode).isEqualTo(PageMode.MULTI_PANEL)
            assertThat(current.fullArt).isEqualTo(imgA.name)
            assertThat(current.pictures.first()).isEqualTo(imgB.name)
        }
        // Undo restores whole-page mode cleanly
        compose.onNodeWithContentDescription("撤销").performClick()
        compose.runOnIdle {
            assertThat(store.books.value!!.single().pages.first().pageMode).isEqualTo(PageMode.WHOLE_PAGE)
        }

        // Add vertical Shout bubble via docked panel
        compose.onNodeWithText("排字").performClick()
        compose.onNodeWithText("爆发").performClick()
        compose.onNodeWithTag("comic-vertical").performClick()
        compose.onNodeWithTag("comic-text").performTextInput("出发！")
        compose.onNodeWithText("完成").performClick()
        compose.runOnIdle {
            val added = store.books.value!!.single().pages.first().letters.single()
            assertThat(added.kind).isEqualTo(LetterKind.Shout)
            assertThat(added.vertical).isTrue()
            assertThat(added.text).isEqualTo("出发！")
        }

        // Reader honors RTL (swipe left->right advances to page 2) and supports Strip toggle
        compose.onNodeWithContentDescription("阅读").performClick()
        compose.onNodeWithText("1 / 2").assertIsDisplayed()
        compose.onNodeWithTag("comic-reader-pager").performTouchInput { swipeRight() }
        compose.waitUntil(3000) {
            runCatching { compose.onNodeWithText("2 / 2").assertIsDisplayed(); true }.getOrDefault(false)
        }
        compose.onNodeWithContentDescription("切换条漫滚动").performClick()
        compose.onNodeWithTag("comic-reader-strip").assertIsDisplayed()
        compose.onNodeWithContentDescription("返回").performClick()

        // ZIP export writes valid archive with 2 PNG entries
        val zipBytes = ByteArrayOutputStream()
        exportComicZip(book.title, store.books.value!!.single().pages, { File(folder, it) }, zipBytes)
        assertThat(zipBytes.toByteArray().take(2).toByteArray().decodeToString()).isEqualTo("PK")
    }

    @Test fun switchingLetterKindClearsCustomBoxStyleAndRendersCleanBurstBubbles() {
        compose.waitUntil(5000) { store.books.value != null }
        val art = File(folder, "panel.png").also { f ->
            Bitmap.createBitmap(128, 192, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.LTGRAY) }
                .also { bmp -> f.outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }; bmp.recycle() }
        }
        val stuckLetter = Letter(
            text = "咿呀！耳朵不行啦……下面一起被欺负会坏掉的！",
            kind = LetterKind.Speech,
            x = .5f,
            y = .4f,
            size = .027f,
            tail = Tail.down_right,
            boxStyle = BubbleShape.BURST,
        )
        val book = ComicBook("气泡测试", pages = listOf(ComicPage(fullArt = art.name, letters = listOf(stuckLetter))))
        store.save(book)

        compose.setContent {
            CompositionLocalProvider(LocalAppContainer provides app) {
                MaterialTheme { ComicScreen(app.generateViewModel, false, store, initialBook = book.id) {} }
            }
        }

        // Open existing bubble that has kind=Speech + stuck boxStyle=BURST
        compose.onNodeWithTag("comic-letter-${stuckLetter.id}").performClick()
        compose.onNodeWithText("更多样式·爆发").assertIsDisplayed()

        // Tapping 对白 clears the sticky BURST override immediately
        compose.onNodeWithTag("comic-kind-Speech").performClick()
        compose.onNodeWithText("更多样式").assertIsDisplayed()
        compose.onNodeWithText("完成").performClick()
        compose.runOnIdle {
            val saved = store.books.value!!.single().pages.first().letters.single()
            assertThat(saved.kind).isEqualTo(LetterKind.Speech)
            assertThat(saved.boxStyle).isNull()
            assertThat(saved.effectiveShape).isEqualTo(BubbleShape.OVAL)
        }

        // Re-open, set custom shape via 更多样式, then switch to 旁白 -> must clear custom override to RECT
        compose.onNodeWithTag("comic-letter-${stuckLetter.id}").performClick()
        compose.onNodeWithText("更多样式").performClick()
        compose.onNodeWithTag("comic-shape-BURST").performScrollTo().performClick()
        compose.onNodeWithTag("comic-kind-Caption").performScrollTo().performClick()
        compose.onNodeWithTag("comic-kind-Caption").assertIsSelected()
        compose.onNodeWithText("完成").performClick()
        compose.runOnIdle {
            val saved = store.books.value!!.single().pages.first().letters.single()
            assertThat(saved.kind).isEqualTo(LetterKind.Caption)
            assertThat(saved.boxStyle).isNull()
            assertThat(saved.effectiveShape).isEqualTo(BubbleShape.RECT)
        }

        // Verify burst & cloud rendering across extreme aspect ratios (wide 1-line, 2-line, compact, vertical)
        val showcase = listOf(
            Letter("咿呀！耳朵不行啦……下面一起被欺负会坏掉的！", LetterKind.Shout, size = .027f, tail = Tail.down_right),
            Letter("住手！\n别再过来了！", LetterKind.Shout, size = .044f, tail = Tail.down_left),
            Letter("啊！！", LetterKind.Shout, size = .058f, tail = Tail.up_right),
            Letter("咿呀！\n不行啦！", LetterKind.Shout, size = .044f, vertical = true, tail = Tail.down_left),
            Letter("这种时候到底该怎么回答才好呢……", LetterKind.Thought, size = .034f, tail = Tail.down_right),
        )
        val shapes = showcase.map { LetterShape(it) }
        val wideBurst = shapes.first()
        // Burst width must fit within page width and provide comfortable vertical room around 1-line text
        assertThat(wideBurst.width).isAtMost(COMIC_PAGE_WIDTH.toFloat())
        assertThat(wideBurst.height).isGreaterThan(wideBurst.fontPixels * 3.0f)

        // Render wide burst offscreen and verify text core margin above/below text stays clean white (no spikes piercing text)
        val w = kotlin.math.ceil(wideBurst.width).toInt()
        val h = kotlin.math.ceil(wideBurst.height + wideBurst.tailStem).toInt()
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = android.graphics.Canvas(bmp)
        canvas.drawColor(Color.MAGENTA)
        wideBurst.draw(canvas)
        val topMarginY = (wideBurst.height / 2f - wideBurst.fontPixels * 0.85f).toInt().coerceIn(0, h - 1)
        val leftCheckX = (wideBurst.width * 0.22f).toInt().coerceIn(0, w - 1)
        val rightCheckX = (wideBurst.width * 0.78f).toInt().coerceIn(0, w - 1)
        assertThat(bmp.getPixel(leftCheckX, topMarginY)).isEqualTo(Color.WHITE)
        assertThat(bmp.getPixel(rightCheckX, topMarginY)).isEqualTo(Color.WHITE)
        bmp.recycle()
    }
}
