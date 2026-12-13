package net.pocketnai.ui.generate

import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.runTest
import net.pocketnai.domain.model.*
import org.junit.Assert.*
import org.junit.Test

class GenerationPricingTest {
    private val params = GenerationParams.defaultsFor(ModelCatalog.profileOf(ImageModel.V4_5_FULL))
    private val initial = GenerateViewModel.UiState(params)

    @Test fun typingOnlyProducesOnePricingInput() = runTest {
        val changes = (0..1000).asFlow().map {
            initial.copy(params = params.copy(prompt = "tag $it", negativePrompt = "$it"),
                textRevision = it, completedImages = it)
        }
        assertEquals(1001, changes.count())
        assertEquals(1, changes.distinctUntilChanged { a, b -> a.sameQuoteInputs(b) }.count())
    }

    @Test fun allBilledParameterChangesInvalidateQuote() {
        listOf(params.copy(steps = params.steps + 1), params.copy(sampleCount = params.sampleCount + 1),
            params.copy(model = ImageModel.V5_FULL), params.copy(effort = NovelAiEffort.MEDIUM),
            params.copy(size = ImageSizePreset(768, 768))).forEach {
            assertFalse(initial.sameQuoteInputs(initial.copy(params = it)))
        }
    }
}
