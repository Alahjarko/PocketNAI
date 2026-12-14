package net.pocketnai.data.settings

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import net.pocketnai.domain.model.CharacterPrompt
import java.util.UUID
import net.pocketnai.domain.image.PreparedReference
import net.pocketnai.domain.model.AvatarCrop

@Serializable
data class CharacterPhoto(
    val image: PreparedReference,
    val crop: AvatarCrop = AvatarCrop(),
    val precise: Boolean = true,
    val sensitive: Boolean = false,
)

/** A reusable identity. Layout and instance IDs belong to the destination canvas. */
@Serializable
data class SavedCharacter(
    val name: String,
    val prompt: String = "",
    val negativePrompt: String = "",
    val id: String = UUID.randomUUID().toString(),
    val photo: CharacterPhoto? = null,
) {
    val canSave: Boolean get() = name.isNotBlank() && (prompt.isNotBlank() || photo?.precise == true)

    fun instantiate() = CharacterPrompt(prompt = prompt, negativePrompt = negativePrompt)
}

class CharacterLibraryStore(private val prefs: SharedPreferences) {
    constructor(context: Context) : this(context.getSharedPreferences("character_library", Context.MODE_PRIVATE))

    private val records = MutableStateFlow(
        prefs.all.mapNotNull { (key, value) ->
            if (value !is String) return@mapNotNull null
            runCatching { Json.decodeFromString<SavedCharacter>(value) }.getOrNull()?.takeIf { it.id == key }
        }.sortedBy { it.name },
    )
    val entries = records.asStateFlow()

    fun liveReferencePaths(): Set<String> = entries.value.mapNotNull { it.photo?.image?.relativePath }.toSet()

    fun save(item: SavedCharacter) {
        if (!item.canSave) return
        val record = item.copy(name = item.name.trim())
        prefs.edit().putString(record.id, Json.encodeToString(record)).apply()
        records.value = (records.value.filterNot { it.id == record.id } + record).sortedBy { it.name }
    }

    fun delete(item: SavedCharacter) {
        prefs.edit().remove(item.id).apply()
        records.value = records.value.filterNot { it.id == item.id }
    }
}
