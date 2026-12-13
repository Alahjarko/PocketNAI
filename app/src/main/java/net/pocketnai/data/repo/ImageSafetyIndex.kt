package net.pocketnai.data.repo

import net.pocketnai.data.local.ImageSafetyRow
import net.pocketnai.domain.metadata.HistoryCharacters
import net.pocketnai.domain.safety.SfwPolicy

// One index per active SFW collector. Match exact input, never just an id or hash.
internal class ImageSafetyIndex {
    private data class Key(val prompt: String, val characters: String?)
    private var previous = emptyMap<Key, Boolean>()

    fun classify(rows: List<ImageSafetyRow>): List<Pair<ImageSafetyRow, Boolean>> {
        val next = HashMap<Key, Boolean>()
        val result = rows.map { row ->
            val key = Key(row.prompt, row.charactersJson)
            row to next.getOrPut(key) {
                previous[key] ?: (SfwPolicy.containsSensitivePrompt(key.prompt) ||
                    HistoryCharacters.decode(key.characters).any { SfwPolicy.containsSensitivePrompt(it.prompt) })
            }
        }
        previous = next
        return result
    }
}
