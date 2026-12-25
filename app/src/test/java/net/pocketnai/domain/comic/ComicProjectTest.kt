package net.pocketnai.domain.comic

import com.google.common.truth.Truth.assertThat
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import net.pocketnai.domain.chat.*
import org.junit.Test

class ComicProjectTest {
    private fun volume(id: String) = ComicBook("同名", id, pages = List(12) {
        ComicPage(fullArt = "$id-$it", letters = listOf(Letter("line $it")))
    })
    private val upper = volume("a")
    private val lower = volume("b")
    private val books = listOf(upper, lower)
    private fun edit(args: String, shelf: List<ComicBook> = books, paused: Set<String> = emptySet(),
                     picked: List<String> = emptyList()) = ComicProjectTools.plan(
        Json.parseToJsonElement(args).jsonObject, shelf, shelf.first(), paused, picked).updated

    @Test fun mergeUsesFirstAppearanceEvenAfterReviewingUpperVolumeAndUndoSurvivesReload() {
        val chat = ChatConversation("id", updatedAt = 0, entries = listOf("a","b","a").map {
            ChatEntry(it, wireMessage("assistant", "检查"), comicBookId = it)
        })
        val linked = ComicProjectTools.linked(chat, listOf(lower, volume("private"), upper))
        assertThat(linked).containsExactly(upper, lower).inOrder()
        val merged = edit("""{"action":"merge"}""", linked)
        assertThat(merged.id).isEqualTo("a")
        assertThat(merged.pages.map { it.fullArt }).isEqualTo(books.flatMap { it.pages }.map { it.fullArt })
        assertThat(merged.pages.takeLast(12).map { it.letters }).isEqualTo(lower.pages.map { it.letters })
        val reopened = Json.decodeFromString<ComicBook>(Json.encodeToString(merged))
        assertThat(edit("""{"action":"undo"}""", listOf(reopened, lower))).isEqualTo(upper)
        val reverse = edit("""{"action":"merge"}""", picked = listOf("b","a"))
        assertThat(reverse.id).isEqualTo("b")
        assertThat(reverse.pages.size).isEqualTo(24)
    }

    @Test fun copyIntoAnEmptyBookUsesPageOneAndUndoRetainsTheBlankPageId() {
        val blank = ComicBook("空白")
        val copied = blank.insertCopies(upper, 2..3, 0)
        assertThat(copied.pages.map { it.letters }).isEqualTo(upper.pages.subList(1, 3).map { it.letters })
        assertThat(copied.arrangement!!.restore(copied, listOf(copied, upper))).isEqualTo(blank)
        val started = blank.edit(blank.pages.single().copy(composition = "夜色"))
        assertThat(started.insertCopies(upper, 1..1, 1).pages.first()).isEqualTo(started.pages.single())
    }

    @Test fun insertRangeAndMoveUseFinalOneBasedPageAndKeepOriginalLayers() {
        val inserted = edit("""{"action":"insert","book_id":"a","source_book_id":"b","source_revision":"${lower.orderRevision()}","first_page":2,"last_page":3,"to_page":2}""")
        assertThat(inserted.pages.take(4).map { it.fullArt }).containsExactly("a-0","b-1","b-2","a-1").inOrder()
        assertThat(inserted.arrangement!!.restore(inserted, listOf(inserted, lower))).isEqualTo(upper)
        val extra = edit("""{"action":"insert","book_id":"a","source_book_id":"b","source_revision":"${lower.orderRevision()}","first_page":4,"to_page":4}""", listOf(inserted,lower))
        assertThat(extra.pages[3].fullArt).isEqualTo("b-3")
        assertThat(extra.canInsert(lower, lower.pages.subList(2,4))).isFalse()
        val moved = edit("""{"action":"move","first_page":2,"last_page":4,"to_page":10}""")
        assertThat(moved.pages.takeLast(3)).isEqualTo(upper.pages.subList(1,4))
        val edited = moved.edit(moved.pages.last().copy(fullArt = "replacement"))
        val restored = edit("""{"action":"undo"}""", listOf(edited,lower))
        assertThat(restored.pages[3].fullArt).isEqualTo("replacement")
        assertThat(restored.pages.map { it.id }).isEqualTo(upper.pages.map { it.id })
    }

    @Test fun neverDiscardChangesOrMergeUnknownPausedOrRepeatedBooks() {
        val merged = upper.appendCopy(lower)
        val history = merged.arrangement!!
        val changed = merged.edit(merged.pages.last().copy(letters = listOf(Letter("edited"))))
        assertThat(history.restore(changed, listOf(changed,lower))).isNull()
        assertThat(history.restore(merged, listOf(merged))).isNull()
        assertThat(history.restore(merged.copy(pages = merged.pages.reversed()), books)).isNull()
        fun rejected(action: () -> Unit) {
            assertThat(runCatching(action).exceptionOrNull()).isInstanceOf(ChatFailure::class.java)
        }
        rejected { edit("""{"action":"merge"}""", listOf(merged,lower)) }
        rejected { edit("""{"action":"merge"}""", paused = setOf("b")) }
        rejected { edit("""{"action":"merge","book_id":"a","source_book_id":"private"}""") }
        rejected { edit("""{"action":"merge","book_id":"a","source_book_id":"a"}""") }
        rejected { edit("""{"action":"move","first_page":0,"to_page":2}""") }
        rejected { edit("""{"action":"move","first_page":4,"last_page":5,"to_page":12}""") }
        rejected { edit("""{"action":"merge","to_page":4}""") }
        rejected { edit("""{"action":"merge"}""", picked = listOf("a")) }
    }
}
