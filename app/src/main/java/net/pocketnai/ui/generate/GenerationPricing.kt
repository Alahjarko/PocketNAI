package net.pocketnai.ui.generate

import net.pocketnai.ui.generate.GenerateViewModel.UiState

// Compare inputs before resolving references or touching the Vibe cache.
internal fun UiState.sameQuoteInputs(other: UiState): Boolean =
    params.model == other.params.model && params.size == other.params.size &&
        params.steps == other.params.steps && params.sampleCount == other.params.sampleCount &&
        params.effort == other.params.effort && referenceSource == other.referenceSource &&
        directorReferences == other.directorReferences && vibeReferences == other.vibeReferences &&
        inpaintReferences == other.inpaintReferences
