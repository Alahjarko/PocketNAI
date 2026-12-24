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
}
