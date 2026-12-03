package net.pocketnai.domain.billing

import com.google.common.truth.Truth.assertThat
import net.pocketnai.domain.model.CharacterPrompt
import net.pocketnai.domain.model.GenerationParams
import net.pocketnai.domain.model.ImageModel
import net.pocketnai.domain.model.ImageSizePreset
import net.pocketnai.domain.model.ModelCatalog
import net.pocketnai.domain.model.ModelProfile
import org.junit.Test

/**
 * 费用计算器（余额规划 §12.4）。
 *
 * 2026-09-14 改版后，这里断言的**不再只是"分得清四种状态"，还有具体数字** ——
 * 计价式子与免费规则都从官方网页前端 bundle 反解出来了，样本值与官方客户端的
 * 中间结果逐条对得上（见 [NovelAiPaidAnlasFormulaTest]）。
 */
class AnlasCostCalculatorTest {

    private val policyVersion = NovelAiPaidAnlasFormula.VERSION
    private val calculator = AnlasCostCalculator()

    private val v45 = ModelCatalog.profileOf(ImageModel.V4_5_CURATED)
    private val v45Full = ModelCatalog.profileOf(ImageModel.V4_5_FULL)
    private val v5 = ModelCatalog.profileOf(ImageModel.V5_CURATED)

    private fun context(
        profile: ModelProfile = v45,
        tier: SubscriptionTier = SubscriptionTier.Opus,
        subscribed: Boolean = true,
        usage: V5UsageLimit? = V5UsageLimit(87, isNegative = false, timeUntilNextPercentSeconds = 3600),
        size: ImageSizePreset = profile.defaultSize,
        kind: GenerationKind = GenerationKind.TEXT_TO_IMAGE,
        hasBaseImage: Boolean = false,
        referenceImageCount: Int = 0,
        vibeCount: Int = 0,
        uncachedVibeCount: Int = 0,
        strengthMultiplier: Double = 1.0,
        steps: Int = 23,
        sampleCount: Int = 1,
        model: ImageModel? = null,
        characters: List<CharacterPrompt> = emptyList(),
    ): AnlasPricingContext {
        val base = GenerationParams.defaultsFor(profile)
        return AnlasPricingContext(
            params = base.copy(
                model = model ?: profile.model,
                size = size,
                steps = steps,
                sampleCount = sampleCount,
                characters = characters,
            ),
            subscriptionTier = tier,
            hasSubscription = subscribed,
            v5UsageLimit = usage,
            generationKind = kind,
            hasBaseImage = hasBaseImage,
            referenceImageCount = referenceImageCount,
            vibeCount = vibeCount,
            uncachedVibeCount = uncachedVibeCount,
            strengthMultiplier = strengthMultiplier,
            pricingPolicyVersion = policyVersion,
        )
    }

    private fun GenerationCostEstimate.total(): Long =
        (this as GenerationCostEstimate.EstimatedAnlas).batchTotal

    @Test
    fun `批量只免一张而不是整单免费`() {
        val estimate = calculator.estimate(context(sampleCount = 4)) as GenerationCostEstimate.EstimatedAnlas

        assertThat(estimate.freeImageCount).isEqualTo(1)
        // 4 张里免 1 张 → 3 × 17。
        assertThat(estimate.batchTotal).isEqualTo(3 * 17L)
    }

    @Test
    fun `V5 额度为负时不再免费而是按 Anlas 计`() {
        // 官方前端：usage.isNegative 时连那一张免费也取消。V5 单价是 V4.5 的 1.5 倍。
        val estimate = calculator.estimate(
            context(
                profile = v5,
                usage = V5UsageLimit(0, isNegative = true, timeUntilNextPercentSeconds = null),
            ),
        ) as GenerationCostEstimate.EstimatedAnlas

        assertThat(estimate.batchTotal).isEqualTo(26L)
        val full = ModelCatalog.profileOf(ImageModel.V5_FULL)
        val paid = context(profile = full, usage = V5UsageLimit(0, true, null), steps = 14)
        val medium = paid.copy(params = paid.params.copy(effort = net.pocketnai.domain.model.NovelAiEffort.MEDIUM))
        // Official Medium formula uses unrounded 23-step base / 1.75, then V5 multiplier.
        assertThat(calculator.estimate(medium).total()).isEqualTo(15L)
        assertThat(calculator.estimate(medium.copy(strengthMultiplier = 0.5)).total()).isEqualTo(8L)
        assertThat(calculator.estimate(medium.copy(params = medium.params.copy(size = ImageSizePreset(1536, 1024)))).total()).isEqualTo(22L)
    }

    @Test
    fun `Precise Reference 附加费按张数与张数相乘`() {
        // 官方前端：`5 × 张数 × n_samples`。
        val estimate = calculator.estimate(
            context(
                kind = GenerationKind.PRECISE_REFERENCE,
                referenceImageCount = 3,
                sampleCount = 2,
                // 两张一律超出免费范围，方便把"基础 + 附加费"一起断言。
                size = ImageSizePreset(1536, 1024),
            ),
        ) as GenerationCostEstimate.EstimatedAnlas

        // 基础：1536×1024 @23 步单张 26，两张 52；附加费 5×3×2 = 30。
        assertThat(estimate.batchTotal).isEqualTo(52L + 30L)
        assertThat(estimate.freeImageCount).isEqualTo(0)
    }

    private val now = 1_800_000_000L

    @Test
    fun `取消订阅到期前保留权益到期后残留额度不可用`() {
        // 官方说明：取消后权益保留到付费周期结束；expiresAt 还在未来就说明这点。
        val status = SubscriptionStatusResolver.resolve(
            rawTier = 3,
            accountType = 0,
            expiresAtEpochSeconds = now + 1,
            nowEpochSeconds = now,
        )

        assertThat(status.subscribed).isTrue()
        val balance = SubscriptionBalance(3, false, 0, now + 1, false, 0, 429,
            V5UsageLimit(99, false, 60), now * 1000)
        assertThat(balance.v5AllowanceFor(status)?.rawPercent).isEqualTo(99)
        val expired = SubscriptionStatusResolver.resolve(3, 0, now + 1, now + 1)
        assertThat(expired.subscribed).isFalse()
        assertThat(balance.v5AllowanceFor(expired)).isNull()
        assertThat(balance.v5UsageLimit!!.rawPercent).isEqualTo(99)
        assertThat(calculator.estimate(context(profile = v5, tier = expired.tier,
            subscribed = expired.subscribed, usage = balance.v5UsageLimit)).total()).isEqualTo(26L)
        val utc = java.time.ZoneOffset.UTC
        val activeExpiry = net.pocketnai.ui.billing.formatSubscriptionExpiry(now + 90_000L, now * 1000L, utc)
        assertThat(activeExpiry.pending).isTrue()
        assertThat(activeExpiry.summary).isEqualTo("剩余 1 天 1 小时")
        assertThat(activeExpiry.expiresAt).isEqualTo("2027-01-16 09:00")
        val endedExpiry = net.pocketnai.ui.billing.formatSubscriptionExpiry(now, now * 1000L, utc)
        assertThat(endedExpiry.pending).isFalse()
        assertThat(endedExpiry.summary).isEqualTo("已到期")
        assertThat(endedExpiry.expiresAt).isEqualTo("2027-01-15 08:00")
        val unknownExpiry = net.pocketnai.ui.billing.formatSubscriptionExpiry(0L, now * 1000L, utc)
        assertThat(unknownExpiry.pending).isFalse()
        assertThat(unknownExpiry.summary).isEqualTo("到期时间未知")
        assertThat(unknownExpiry.expiresAt).isNull()

        // 官方前端模块 185764 实测对照：19% -> ~329 张，timeUntilNextPercent=7854s -> 每日恢复 11% (~190 张)。
        val sample19 = V5UsageLimit(rawPercent = 19, isNegative = false, timeUntilNextPercentSeconds = 7854L)
        assertThat(sample19.estimatedRemainingImages).isEqualTo(329)
        assertThat(sample19.dailyRefillPercent).isWithin(1e-9).of(11.0)
        assertThat(sample19.estimatedDailyRefillImages).isEqualTo(190)

        val boosted = V5UsageLimit(rawPercent = 0, isNegative = true, timeUntilNextPercentSeconds = 6048L, purchasedPercent = 100)
        assertThat(boosted.available).isTrue()
        assertThat(boosted.estimatedRemainingImages).isEqualTo(1730)
        assertThat(boosted.dailyRefillPercent).isWithin(1e-9).of(14.3)
        assertThat(calculator.estimate(context(profile = v5, usage = boosted))).isInstanceOf(GenerationCostEstimate.UsesV5Allowance::class.java)

        val parsed = net.pocketnai.data.network.SubscriptionBalanceParser.parse(
            body = """{"tier":3,"active":true,"accountType":0,"expiresAt":1900000000,"trainingStepsLeft":{"fixedTrainingStepsLeft":1000,"purchasedTrainingSteps":2184},"usage":{"percent":19,"purchasedPercent":50,"isNegative":false,"timeUntilNextPercent":7854}}""",
            json = kotlinx.serialization.json.Json { ignoreUnknownKeys = true },
            fetchedAtMillis = 1234L,
        )
        val parsedUsage = (parsed as net.pocketnai.core.Outcome.Success).value.v5UsageLimit!!
        assertThat(parsedUsage.purchasedPercent).isEqualTo(50)
        assertThat(parsedUsage.totalEffectivePercent).isEqualTo(69)
        assertThat(parsedUsage.estimatedRemainingImages).isEqualTo(1194)
    }
}
