package net.pocketnai.ui.billing

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import net.pocketnai.data.repo.BalanceState
import net.pocketnai.domain.billing.SubscriptionStatus
import net.pocketnai.domain.billing.SubscriptionTier
import net.pocketnai.ui.motion.WavyQuotaBar

/** 设置账户卡和生成面板共用同一份真实权益与余额展示。 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun AccountUsageContent(
    state: BalanceState,
    status: SubscriptionStatus,
    onRefresh: () -> Unit,
    modifier: Modifier = Modifier,
    connected: Boolean = true,
) {
    val balance = state.knownBalance
    val allowance = balance?.v5AllowanceFor(status)
    val expiry = if (connected && balance != null) rememberSubscriptionExpiry(balance.expiresAtEpochSeconds) else null
    val digits = TextStyle(fontFeatureSettings = "tnum")
    val canRefresh = connected && state !is BalanceState.Loading

    Column(modifier, verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.Top,
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text(
                        text = "会员等级",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        text = when {
                            !connected -> "未连接"
                            balance == null -> "未读取"
                            status.tier is SubscriptionTier.Unknown && !status.subscribed -> "等级未知"
                            !status.subscribed -> "无有效订阅"
                            status.tier == SubscriptionTier.Opus -> "Opus"
                            status.tier == SubscriptionTier.Scroll -> "Scroll"
                            status.tier == SubscriptionTier.Tablet -> "Tablet"
                            else -> "会员"
                        },
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
                Column(
                    Modifier.weight(1f),
                    horizontalAlignment = Alignment.End,
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        Text(
                            text = "剩余 Anlas",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Box(
                            modifier = Modifier
                                .offset(x = 4.dp)
                                .size(24.dp)
                                .clip(CircleShape)
                                .clickable(
                                    enabled = canRefresh,
                                    role = Role.Button,
                                    onClick = onRefresh,
                                )
                                .semantics { contentDescription = "刷新账户用量" },
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.Refresh,
                                contentDescription = null,
                                modifier = Modifier.size(15.dp),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = if (canRefresh) 0.9f else 0.38f),
                            )
                        }
                    }
                    Text(
                        text = balance?.totalAnlas?.let(::formatAnlas) ?: "—",
                        style = MaterialTheme.typography.titleLarge.merge(digits),
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    if (balance != null) {
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.End),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            Text(
                                text = "订阅 ${formatAnlas(balance.subscriptionAnlas)}",
                                style = MaterialTheme.typography.labelSmall.merge(digits),
                                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.8f),
                            )
                            Text(
                                text = "·",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f),
                            )
                            Text(
                                text = "购买 ${formatAnlas(balance.purchasedAnlas)}",
                                style = MaterialTheme.typography.labelSmall.merge(digits),
                                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.8f),
                            )
                        }
                    }
                }
            }
            if (expiry != null) {
                FlowRow(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        text = expiry.expiresAt?.let { "到期 $it" } ?: "订阅到期",
                        style = MaterialTheme.typography.labelSmall.merge(digits),
                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.82f),
                        modifier = Modifier.padding(end = 8.dp),
                    )
                    Text(
                        text = expiry.summary,
                        style = MaterialTheme.typography.labelSmall.merge(digits),
                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.82f),
                    )
                }
            }
        }

        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.42f))

        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(5.dp)) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.Bottom,
            ) {
                Text("V5 限额", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                when {
                    state is BalanceState.Loading && balance == null ->
                        Text("读取中", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    allowance == null ->
                        Text("未提供", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    !allowance.available ->
                        Text("暂不可用", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    else -> {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(5.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            val pctText = if (allowance.extraPercent > 0) {
                                "${allowance.basePercent}% +${allowance.extraPercent}%"
                            } else {
                                "${allowance.basePercent}%"
                            }
                            Text(
                                text = pctText,
                                style = MaterialTheme.typography.labelMedium.merge(digits),
                                fontWeight = FontWeight.Medium,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                            Text(
                                text = "~${formatAnlas(allowance.estimatedRemainingImages.toLong())}",
                                style = MaterialTheme.typography.labelSmall.merge(digits),
                                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.78f),
                            )
                        }
                    }
                }
            }
            WavyQuotaBar(allowance?.let { if (!it.available) 0f else it.progressFraction }, Modifier.fillMaxWidth())
            if (allowance != null) {
                val refillHint = when {
                    allowance.basePercent >= 100 -> "达 100% 时暂停自然恢复"
                    allowance.dailyRefillPercent > 0.0 -> {
                        val rateText = formatRefillPercent(allowance.dailyRefillPercent)
                        "每日恢复 ${rateText}%（~${formatAnlas(allowance.estimatedDailyRefillImages.toLong())}）"
                    }
                    else -> null
                }
                if (refillHint != null) {
                    Text(
                        text = refillHint,
                        style = MaterialTheme.typography.labelSmall.merge(digits),
                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.75f),
                    )
                }
            }
        }

        if (state is BalanceState.RefreshFailed || (state is BalanceState.Available && state.stale)) {
            Text(
                text = if (balance != null) "显示上次读数" else "暂时无法读取，点击刷新重试",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

private fun formatRefillPercent(rate: Double): String {
    val asLong = rate.toLong()
    return if (rate == asLong.toDouble()) asLong.toString() else rate.toString()
}
