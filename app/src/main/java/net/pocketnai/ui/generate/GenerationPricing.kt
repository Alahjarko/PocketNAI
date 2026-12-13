package net.pocketnai.ui.generate

import net.pocketnai.ui.generate.GenerateViewModel.UiState
import net.pocketnai.data.repo.BalanceState
import net.pocketnai.domain.billing.AnlasPricingContext
import net.pocketnai.domain.billing.GenerationKind
import net.pocketnai.domain.billing.SubscriptionStatusResolver
import net.pocketnai.domain.model.*

// Compare inputs before resolving references or touching the Vibe cache.
internal fun UiState.sameQuoteInputs(other: UiState): Boolean =
    params.model == other.params.model && params.size == other.params.size &&
        params.steps == other.params.steps && params.sampleCount == other.params.sampleCount &&
        params.effort == other.params.effort && referenceSource == other.referenceSource &&
        directorReferences == other.directorReferences && vibeReferences == other.vibeReferences &&
        inpaintReferences == other.inpaintReferences

internal class GenerationPricing(
    private val clock: () -> Long,
    private val policyVersion: String,
    private val isEncoded: (ReferenceImage, ImageModel) -> Boolean,
) {
    fun context(
        state: UiState,
        balance: BalanceState,
        override: net.pocketnai.domain.billing.SubscriptionOverride,
    ): AnlasPricingContext {
        val known = balance.knownBalance
        val status = SubscriptionStatusResolver.resolve(
            rawTier = known?.rawTier,
            accountType = known?.accountType,
            expiresAtEpochSeconds = known?.expiresAtEpochSeconds,
            nowEpochSeconds = clock() / 1000L,
            override = override,
        )
        val active = state.activeReferences
        val vibes = active.filter { it.role == ReferenceRole.VIBE }
        val uncachedVibes = vibes.count { !isEncoded(it, state.params.model) }
        return AnlasPricingContext(
            params = state.params,
            subscriptionTier = status.tier,
            hasSubscription = status.subscribed,
            v5UsageLimit = known?.v5UsageLimit,
            generationKind = when {
                vibes.isNotEmpty() -> GenerationKind.VIBE_TRANSFER
                else -> when (state.mode) {
                    GenerationMode.TXT2IMG -> GenerationKind.TEXT_TO_IMAGE
                    GenerationMode.IMG2IMG -> GenerationKind.IMAGE_TO_IMAGE
                    GenerationMode.PRECISE_REFERENCE -> GenerationKind.PRECISE_REFERENCE
                    GenerationMode.INPAINT -> GenerationKind.INPAINT
                    GenerationMode.UPSCALE -> GenerationKind.TEXT_TO_IMAGE
                }
            },
            hasBaseImage = state.referenceSource != null,
            // 只有 Precise Reference 的参考图按张收费；图生图的起点图不额外收费。
            referenceImageCount = active.count { it.role == ReferenceRole.DIRECTOR },
            vibeCount = vibes.size,
            uncachedVibeCount = uncachedVibes,
            // 官方式子把 Strength 当作基础费用的乘数；图生图/重绘用的是请求里真正发出去的那个值：
            // 图生图是顶层 strength（默认 0.7），重绘是 inpaintImg2ImgStrength（默认 1.0）。
            strengthMultiplier = if (state.referenceSource != null) {
                state.referenceSource?.strength ?: when (state.mode) {
                    GenerationMode.INPAINT -> state.profile.defaultInpaintStrength
                    else -> state.profile.defaultImg2ImgStrength
                }
            } else {
                1.0
            },
            pricingPolicyVersion = policyVersion,
        )
    }
}
