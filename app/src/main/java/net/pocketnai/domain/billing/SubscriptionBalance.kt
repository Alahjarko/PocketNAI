package net.pocketnai.domain.billing

/**
 * 账户余额（规划 §5.1）。
 *
 * 来源是只读接口 `GET /user/subscription`。字段名沿用服务端的历史命名，
 * 但领域模型一律用 [subscriptionAnlas] / [purchasedAnlas] ——
 * 界面上不要出现"Training Steps"这种历史遗留说法。
 *
 * ⚠️ 余额是**服务端事实**，可以准确展示；它不是账单，也不参与"能不能生成"的判断
 * （额度不足的权威结论始终是服务端返回 402）。
 */
data class SubscriptionBalance(
    /** 服务端原始的 tier 整数。语义由 [SubscriptionTierResolver] 解释，不要在这里判断。 */
    val rawTier: Int?,
    /**
     * 服务端原样返回的 `active`。
     *
     * ⚠️ **它不参与任何计费判断**：官方前端的订阅判据用的是
     * `accountType` 与 `expiresAt`（见 [SubscriptionStatusResolver]）。保留这个字段只为诊断展示。
     */
    val active: Boolean?,
    /** 账户类型。官方把它当作"内部账号＝有订阅"的判据之一。 */
    val accountType: Int?,
    val expiresAtEpochSeconds: Long?,
    val isGracePeriod: Boolean?,
    /** 订阅 Anlas。消费时先扣这一池。 */
    val subscriptionAnlas: Long,
    /** 购买 Anlas。订阅池用尽后才扣。 */
    val purchasedAnlas: Long,
    /** V5 Opus 的独立使用额度。账户没有这项时为空（合法情况，不是错误）。 */
    val v5UsageLimit: V5UsageLimit?,
    val fetchedAtMillis: Long,
) {
    /** 总余额。用饱和加法，避免异常大的值把结果绕成负数。 */
    val totalAnlas: Long
        get() = if (Long.MAX_VALUE - subscriptionAnlas < purchasedAnlas) {
            Long.MAX_VALUE
        } else {
            subscriptionAnlas + purchasedAnlas
        }

    /** Usage can survive subscription expiry in the API response; only current Opus benefits expose it. */
    fun v5AllowanceFor(status: SubscriptionStatus): V5UsageLimit? = v5UsageLimit.takeIf { status.isOpus }
}

/**
 * V5 的独立使用额度（规划 §2.3）。
 *
 * **它不是 Anlas，绝不能与余额相加或换算。** 界面称它为"V5 免费额度"。
 */
data class V5UsageLimit(
    /** 保留服务端原值：OpenAPI 允许超过 100。 */
    val rawPercent: Int,
    /** 为真时当前不可用（官方定义）。 */
    val isNegative: Boolean,
    val timeUntilNextPercentSeconds: Long?,
    /** 额外购买的 Usage Boost 额度百分比（官方 `purchasedPercent`，缺失时为 0）。 */
    val purchasedPercent: Int = 0,
) {
    /** 官方前端模块 `185764` `k(usage, false)`：有效基础剩余百分比。 */
    val basePercent: Int
        get() = if (isNegative) 0 else rawPercent.coerceAtLeast(0)

    /** 官方前端模块 `185764` `y(usage)`：额外加成百分比。 */
    val extraPercent: Int
        get() = purchasedPercent.coerceAtLeast(0)

    /** 总可用额度百分比（基础额度 + Extra Usage）。 */
    val totalEffectivePercent: Int
        get() = basePercent + extraPercent

    val available: Boolean get() = (!isNegative && rawPercent > 0) || extraPercent > 0

    /** 只供进度条渲染使用，不改变 [rawPercent]。 */
    val progressFraction: Float
        get() = totalEffectivePercent.coerceIn(0, 100) / 100f

    /**
     * 官方前端模块 `185764` `z(percent)`：`Math.round(17.3 * percent)`。
     * 对非负数等价于 `floor(17.3 * percent + 0.5)`（如 `19% -> 329`，`100% -> 1730`）。
     */
    val estimatedRemainingImages: Int
        get() = estimateImages(totalEffectivePercent.toDouble())

    /**
     * 官方前端模块 `185764` `Q(usage)`：
     * `timeUntilNextPercent <= 0 ? 0 : Math.round((86400 / timeUntilNextPercent) * 10) / 10`。
     */
    val dailyRefillPercent: Double
        get() {
            val seconds = timeUntilNextPercentSeconds ?: return 0.0
            if (seconds <= 0L) return 0.0
            return kotlin.math.floor((86_400.0 / seconds) * 10.0 + 0.5) / 10.0
        }

    /** 每日预计恢复张数：官方前端对 `dailyRefillPercent` 调用同一个 `z(J)`（如 `11% -> 190`）。 */
    val estimatedDailyRefillImages: Int
        get() = estimateImages(dailyRefillPercent)

    companion object {
        /** 官方前端每 1% V5 Opus 额度折算的基准张数系数。 */
        const val IMAGES_PER_PERCENT: Double = 17.3

        fun estimateImages(percent: Double): Int {
            if (!percent.isFinite() || percent <= 0.0) return 0
            return kotlin.math.floor(IMAGES_PER_PERCENT * percent + 0.5).toInt()
        }
    }
}
