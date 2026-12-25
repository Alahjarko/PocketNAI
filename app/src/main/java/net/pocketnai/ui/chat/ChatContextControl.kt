package net.pocketnai.ui.chat

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Psychology
import androidx.compose.material.icons.filled.SwapHoriz
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import net.pocketnai.domain.chat.*

internal fun effortDisplayLabel(config: LlmConfig, effort: ThinkingEffort, compact: Boolean = false): String {
    val supported = KnownModelCatalog.supportedEfforts(config)
    val isBinaryToggle = supported == listOf(ThinkingEffort.OFF, ThinkingEffort.HIGH)
    val isLockedOn = supported == listOf(ThinkingEffort.HIGH)
    return when {
        isLockedOn -> if (compact) "常驻" else "内建常驻"
        isBinaryToggle && effort == ThinkingEffort.HIGH -> if (compact) "开" else "开启"
        isBinaryToggle && effort == ThinkingEffort.OFF -> if (compact) "关" else "关闭"
        else -> if (compact) effort.shortLabel else effort.label
    }
}

internal fun activeDialectBadge(config: LlmConfig): String = when (ChatProtocol.dialect(config)) {
    LlmDialect.GEMINI -> "Gemini 原生"
    LlmDialect.DEEPSEEK -> "DeepSeek"
    LlmDialect.KIMI -> "Kimi"
    LlmDialect.OPENAI_COMPATIBLE, LlmDialect.AUTO ->
        when {
            OpenAiResponses.matches(config) -> "OpenAI Responses"
            ChatProtocol.isGoogle(config) -> "Gemini 兼容"
            else -> "OpenAI 兼容"
        }
}

/**
 * 聊天输入栏右侧的紧凑「思考强度胶囊 + 上下文圆环」。
 * 在 360dp 窄屏上与左侧「相册 / 画廊」及右侧发送键保持充足间距。
 */
@Composable
internal fun ChatComposerStatusControls(
    config: LlmConfig,
    status: ChatContextStatus,
    enabled: Boolean,
    onOpenSheet: () -> Unit,
) {
    val effort = config.effectiveThinkingEffort
    val thinkingActive = effort.isEnabled && !KnownModelCatalog.isKnownNonReasoningModel(config.model)
    Row(
        modifier = Modifier.padding(end = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Surface(
            onClick = onOpenSheet,
            enabled = enabled,
            shape = CircleShape,
            color = if (thinkingActive) {
                MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.75f)
            } else {
                MaterialTheme.colorScheme.surfaceContainerHigh
            },
            contentColor = if (thinkingActive) {
                MaterialTheme.colorScheme.onSecondaryContainer
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            },
            modifier = Modifier
                .height(34.dp)
                .testTag("chat-thinking-button"),
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 9.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Icon(
                    imageVector = Icons.Default.Psychology,
                    contentDescription = "调整思考强度",
                    modifier = Modifier.size(15.dp),
                )
                Text(
                    text = effortDisplayLabel(config, effort, compact = true),
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                )
            }
        }

        val ringColor = contextRingColor(status.fraction)
        val centerText = if (status.usedTokens > 0) {
            if (status.percentInt >= 100) "满" else "${status.percentInt}%"
        } else {
            KnownModelCatalog.formatTokensCompact(status.limitTokens)
        }
        Surface(
            onClick = onOpenSheet,
            enabled = enabled,
            shape = CircleShape,
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            modifier = Modifier
                .size(34.dp)
                .semantics {
                    contentDescription = "上下文状态：已用 ${KnownModelCatalog.formatTokensCompact(status.usedTokens)} / ${KnownModelCatalog.formatTokensCompact(status.limitTokens)} Tokens"
                }
                .testTag("chat-context-ring"),
        ) {
            Box(contentAlignment = Alignment.Center, modifier = Modifier.fillMaxSize()) {
                ContextUsageRingCanvas(
                    fraction = status.fraction,
                    activeColor = ringColor,
                    trackColor = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f),
                    size = 30.dp,
                    strokeWidth = 2.6.dp,
                )
                Text(
                    text = centerText,
                    fontSize = if (centerText.length >= 4) 8.sp else 9.sp,
                    lineHeight = 10.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = if (status.fraction >= 0.9f) ringColor else MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                )
            }
        }
    }
}

@Composable
private fun contextRingColor(fraction: Float): Color = when {
    fraction >= 0.90f -> MaterialTheme.colorScheme.error
    fraction >= 0.72f -> MaterialTheme.colorScheme.tertiary
    else -> MaterialTheme.colorScheme.primary
}

@Composable
internal fun ContextUsageRingCanvas(
    fraction: Float,
    activeColor: Color,
    trackColor: Color,
    size: Dp,
    strokeWidth: Dp,
) {
    val animated by animateFloatAsState(
        targetValue = fraction.coerceIn(0f, 1f),
        animationSpec = tween(durationMillis = 280, easing = FastOutSlowInEasing),
        label = "context-ring-progress",
    )
    Canvas(modifier = Modifier.size(size)) {
        val strokePx = strokeWidth.toPx()
        val inset = strokePx / 2f
        val arcSize = Size(
            width = (this.size.width - strokePx).coerceAtLeast(1f),
            height = (this.size.height - strokePx).coerceAtLeast(1f),
        )
        drawArc(
            color = trackColor,
            startAngle = -90f,
            sweepAngle = 360f,
            useCenter = false,
            topLeft = Offset(inset, inset),
            size = arcSize,
            style = Stroke(width = strokePx, cap = StrokeCap.Round),
        )
        if (animated > 0.002f) {
            drawArc(
                color = activeColor,
                startAngle = -90f,
                sweepAngle = (animated * 360f).coerceAtLeast(6f),
                useCenter = false,
                topLeft = Offset(inset, inset),
                size = arcSize,
                style = Stroke(width = strokePx, cap = StrokeCap.Round),
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
internal fun ChatContextAndThinkingSheet(
    config: LlmConfig,
    status: ChatContextStatus,
    busy: Boolean,
    hasModel: Boolean,
    onSelectEffort: (ThinkingEffort) -> Unit,
    onUpdateContextTokens: (Int) -> Unit,
    onOpenModelPicker: () -> Unit,
    onDismiss: () -> Unit,
    onOpenSettings: (() -> Unit)? = null,
) {
    val inferredDefault = remember(config.model) { KnownModelCatalog.inferContextTokens(config.model) }
    var customInput by remember(config.model, config.contextTokens) {
        mutableStateOf(if (config.contextTokens > 0) config.contextTokens.toString() else "")
    }
    val parsedCustom = customInput.trim().let { raw ->
        if (raw.isEmpty()) 0 else raw.toIntOrNull()
    }
    val customValid = parsedCustom != null && KnownModelCatalog.isValidContextTokens(parsedCustom)
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .navigationBarsPadding()
                .padding(horizontal = 20.dp)
                .padding(bottom = 20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(Modifier.weight(1f)) {
                    Text("上下文与思考设置", style = MaterialTheme.typography.titleLarge)
                    if (hasModel) {
                        Text(
                            "${config.model} · ${activeDialectBadge(config)}",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                        )
                    }
                }
                TextButton(onClick = { onDismiss(); onOpenModelPicker() }, enabled = !busy) {
                    Icon(Icons.Default.SwapHoriz, null, Modifier.size(18.dp))
                    Spacer(Modifier.width(4.dp))
                    Text(if (hasModel) "切换模型" else "选择模型")
                }
            }

            if (!hasModel) {
                Surface(
                    shape = RoundedCornerShape(20.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        Modifier.padding(18.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text("尚未选择对话模型", style = MaterialTheme.typography.titleSmall)
                        Text(
                            "请先配置提供商并导入模型；导入时可查看接口返回的上下文容量，也可随时手动改为 100 万（1M）等规格。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        if (onOpenSettings != null) {
                            FilledTonalButton(
                                onClick = {
                                    onDismiss()
                                    onOpenSettings()
                                },
                                enabled = !busy,
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text("前往连接与人格")
                            }
                        }
                    }
                }
            } else {
                // 1. 思考强度调节（高频操作置顶，一点即改）
                Surface(
                    shape = RoundedCornerShape(20.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        val supported = remember(config.baseUrl, config.model, config.dialect) {
                            KnownModelCatalog.supportedEfforts(config)
                        }
                        val currentEffort = config.effectiveThinkingEffort.let { eff ->
                            if (eff in supported) eff else supported.lastOrNull() ?: eff
                        }
                        Text(
                            "思考强度",
                            style = MaterialTheme.typography.titleSmall,
                        )
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            supported.forEach { effort ->
                                FilterChip(
                                    selected = currentEffort == effort,
                                    onClick = { onSelectEffort(effort) },
                                    enabled = !busy && supported.size > 1,
                                    label = { Text(effortDisplayLabel(config, effort, compact = false)) },
                                )
                            }
                        }
                        Text(
                            text = KnownModelCatalog.protocolHint(config),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }

                // 2. 上下文状态与窗口大小自定义
                Surface(
                    shape = RoundedCornerShape(20.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(14.dp),
                        ) {
                            val ringColor = contextRingColor(status.fraction)
                            Box(contentAlignment = Alignment.Center, modifier = Modifier.size(54.dp)) {
                                ContextUsageRingCanvas(
                                    fraction = status.fraction,
                                    activeColor = ringColor,
                                    trackColor = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f),
                                    size = 54.dp,
                                    strokeWidth = 4.8.dp,
                                )
                                Text(
                                    text = "${status.percentInt}%",
                                    style = MaterialTheme.typography.labelLarge,
                                    fontWeight = FontWeight.Bold,
                                    color = if (status.fraction >= 0.9f) ringColor else MaterialTheme.colorScheme.onSurface,
                                )
                            }
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(
                                    text = "已用 ${KnownModelCatalog.formatTokensCompact(status.usedTokens)} / ${KnownModelCatalog.formatTokensCompact(status.limitTokens)} Tokens",
                                    style = MaterialTheme.typography.titleMedium,
                                )
                                Text(
                                    text = buildString {
                                        append(if (status.fromServerUsage) "服务端实测校准" else "本地实时估算")
                                        append(" · 窗口上限 ")
                                        append("%,d".format(status.limitTokens))
                                    },
                                    style = MaterialTheme.typography.labelSmall,
                                    color = if (status.fromServerUsage) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                Text(
                                    text = buildString {
                                        append("历史与工具 ")
                                        append(KnownModelCatalog.formatTokensCompact(status.historyTokens))
                                        append(" · 系统人格 ")
                                        append(KnownModelCatalog.formatTokensCompact(status.systemTokens))
                                        if (status.draftTokens > 0) {
                                            append(" · 待发草稿 ")
                                            append(KnownModelCatalog.formatTokensCompact(status.draftTokens))
                                        }
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }

                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f))

                        Text(
                            "模型上下文窗口（服务端支持时可手动改为 1M / 100 万）",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.primary,
                        )
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            FilterChip(
                                selected = config.contextTokens == 0,
                                onClick = {
                                    customInput = ""
                                    onUpdateContextTokens(0)
                                },
                                enabled = !busy,
                                label = { Text("默认 (${KnownModelCatalog.formatTokensCompact(inferredDefault)})") },
                            )
                            KnownModelCatalog.CONTEXT_PRESETS.forEach { (label, value) ->
                                FilterChip(
                                    selected = config.contextTokens == value,
                                    onClick = {
                                        customInput = value.toString()
                                        onUpdateContextTokens(value)
                                    },
                                    enabled = !busy,
                                    label = { Text(label) },
                                )
                            }
                        }
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            OutlinedTextField(
                                value = customInput,
                                onValueChange = { customInput = it.filter(Char::isDigit).take(8) },
                                modifier = Modifier.weight(1f),
                                label = { Text("自定义上下文 Tokens（留空按默认）") },
                                placeholder = { Text("例如 1000000") },
                                isError = !customValid,
                                singleLine = true,
                                enabled = !busy,
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            )
                            FilledTonalButton(
                                onClick = { parsedCustom?.let(onUpdateContextTokens) },
                                enabled = !busy && customValid && parsedCustom != config.contextTokens,
                            ) {
                                Text("应用")
                            }
                        }
                    }
                }
            }
        }
    }
}
