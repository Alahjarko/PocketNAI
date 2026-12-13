package net.pocketnai.data.repo

import net.pocketnai.data.local.ImageSafetyRow
import net.pocketnai.domain.metadata.HistoryCharacters
import net.pocketnai.domain.model.CharacterPrompt
import org.junit.Assert.*
import org.junit.Test

class ImageSafetyIndexTest {
    @Test fun exactContentChangesAndIdReuseInvalidateSafety() {
        val index = ImageSafetyIndex()
        val safe = ImageSafetyRow("a", "i", "sky", null)
        val hidden = safe.copy(charactersJson = HistoryCharacters.encode(listOf(CharacterPrompt(prompt = "nsfw"))))
        fun flags(vararg rows: ImageSafetyRow) = index.classify(rows.toList()).map { it.second }
        assertEquals(listOf(false, false), flags(safe, safe.copy(imageId = "j")))
        assertEquals(listOf(true, false), flags(hidden, safe))
        assertEquals(listOf(true), flags(safe.copy(prompt = "nsfw")))
        assertTrue(flags().isEmpty())
        assertEquals(listOf(false), flags(safe))
    }
}
