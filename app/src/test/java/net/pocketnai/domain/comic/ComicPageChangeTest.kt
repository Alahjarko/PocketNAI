package net.pocketnai.domain.comic

import com.google.common.truth.Truth.assertThat
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import net.pocketnai.domain.chat.withArtwork
import org.junit.Test

class ComicPageChangeTest {
    private val page = ComicPage(fullArt = "art", letters = listOf(Letter("早安")), cast = listOf("A"))
    private val pair = ComicPage(layout = Layout.Pair, pictures = listOf("a", "b", "", ""), rightToLeft = true)
    private val book = ComicBook("测试", pages = listOf(page, pair), lastPage = page.id)
    private fun roundTrip(b: ComicBook) = Json.decodeFromString<ComicBook>(Json.encodeToString(b))

    @Test fun artworkOnlyPreservesEverythingExceptTheRequestedImage() {
        assertThat(page.withArtwork("new", null)).isEqualTo(page.copy(fullArt = "new"))
        assertThat(pair.withArtwork("new", 2)).isEqualTo(pair.copy(pictures = listOf("a", "new", "", "")))
        for (panel in listOf(null, 0, 3)) assertThat(runCatching { pair.withArtwork("new", panel) }.isFailure).isTrue()
        assertThat(runCatching { page.withArtwork("new", 1) }.isFailure).isTrue()
        assertThat(runCatching { page.copy(bakedLetters = true).withArtwork("new", null) }.isFailure).isTrue()
    }

    @Test fun replacementSurvivesReloadAndUndoCannotOverwriteLaterLettering() {
        val updated = pair.copy(id = page.id)
        val changed = roundTrip(book.changePage(1, updated))
        assertThat(changed.pages).containsExactly(updated, pair).inOrder()
        val undo = changed.arrangement!!
        assertThat(undo.restore(changed, emptyList())).isEqualTo(book)
        assertThat(undo.restore(changed.edit(updated.copy(letters = listOf(Letter("后改")))), emptyList())).isNull()
        assertThat(runCatching { book.changePage(1, pair) }.isFailure).isTrue()
    }

    @Test fun deleteRestoresOriginalIncludingSelectionWithoutRollingBackOtherPages() {
        val deleted = roundTrip(book.changePage(1, null))
        assertThat(deleted.lastPage).isEqualTo(pair.id)
        assertThat(runCatching { deleted.changePage(1, null) }.isFailure).isTrue()
        val revised = pair.copy(letters = listOf(Letter("后改")))
        val restored = deleted.arrangement!!.restore(deleted.edit(revised), emptyList())
        assertThat(restored).isEqualTo(book.edit(revised))
        assertThat(deleted.arrangement!!.restore(deleted.copy(pages = listOf(page)), emptyList())).isNull()
    }
}
