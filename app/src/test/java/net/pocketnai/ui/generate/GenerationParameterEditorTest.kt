package net.pocketnai.ui.generate

import kotlinx.coroutines.flow.MutableStateFlow
import net.pocketnai.domain.model.*
import org.junit.Assert.*
import org.junit.Test

class GenerationParameterEditorTest {
    private val params = GenerationParams.defaultsFor(ModelCatalog.profileOf(ImageModel.V4_5_FULL))
    private val state = MutableStateFlow(GenerateViewModel.UiState(params, promptTemplate = "sky"))
    private val editor = GenerationParameterEditor(state, { false }, { error("unexpected conflict") }, { it })

    @Test fun invalidResolutionPreservesLastCanvasAndSeedClamps() {
        editor.onCustomResolutionEnabled()
        val canvas = state.value.params.size
        editor.onCustomWidthChange(0)
        assertNotNull(state.value.customResolutionError)
        assertEquals(canvas, state.value.params.size)
        editor.onSeedChange("9999999999")
        assertEquals(GenerationParams.MAX_SEED, state.value.params.baseSeed)
        assertEquals("sky", state.value.promptTemplate)
    }

    @Test fun movingACharacterEnablesCoordinatesWithoutReordering() {
        editor.addCharacter()
        editor.addCharacter()
        val ids = state.value.params.characters.map { it.id }
        editor.updateCharacter(1, state.value.params.characters[1].copy(centerX = 0.1))
        assertTrue(state.value.params.useCharacterCoordinates)
        assertEquals(ids, state.value.params.characters.map { it.id })
        editor.removeCharacter(4)
        assertEquals(ids, state.value.params.characters.map { it.id })
    }
}
