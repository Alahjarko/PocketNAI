package net.pocketnai.ui.chat

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.clickable
import androidx.compose.foundation.Canvas
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.Stroke
import net.pocketnai.domain.chat.Area
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import net.pocketnai.domain.chat.ChatImagePlan
import net.pocketnai.domain.model.ReferenceImage
import net.pocketnai.domain.model.ReferenceRole
import net.pocketnai.domain.model.shortDisplayName
import net.pocketnai.ui.common.InfoButton
import java.io.File
import kotlin.math.roundToInt

@Composable
internal fun ChatImagePlanCard(
    plan: ChatImagePlan,
    onConfirm: () -> Unit,
    onCancel: () -> Unit,
    onRead: (String, String) -> Unit,
    resolveImage: ((String) -> File)? = null,
    comicTitle: String? = null,
    region: Area? = null,
    reviewModel: String? = null,
    onConfirmReview: (() -> Unit)? = null,
) {
    Surface(shape = RoundedCornerShape(22.dp), color = MaterialTheme.colorScheme.surfaceContainerHigh) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            comicTitle?.let { Text(it, style = MaterialTheme.typography.titleMedium) }
            if (plan.changed) Text("费用已变化", style = MaterialTheme.typography.titleSmall)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(plan.summary, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
                InfoButton("确认后按顺序生成。可停止后续图片；当前图片会完成保存。失败不重试，费用以服务端为准。")
            }
            if (plan.completed > 0) Text("已完成 ${plan.completed} 张", style = MaterialTheme.typography.labelMedium)
            var section by remember(plan) { mutableIntStateOf(0) }
            val paginate = comicTitle != null && plan.items.size > 6
            val start = section * 6
            if (paginate) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically) {
                    TextButton({ section-- }, enabled = section > 0) { Text("上一组") }
                    Text("第 ${plan.completed + start + 1}–${plan.completed + minOf(start + 6, plan.items.size)} 张")
                    TextButton({ section++ }, enabled = start + 6 < plan.items.size) { Text("下一组") }
                }
            }
            Column {
                val visible = if (paginate) plan.items.drop(start).take(6) else plan.items
                visible.forEachIndexed { index, item ->
                    val p = item.params
                    val openAi = item.openAi
                    val refs = item.references
                    val ordinal = plan.completed + start + index + 1
                    if (index > 0) HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    Row(Modifier.fillMaxWidth().testTag("chat-plan-image-$ordinal")
                        .clickable(role = Role.Button, onClickLabel = "查看第 $ordinal 张完整参数") { onRead("第 $ordinal 张参数", buildString {
                        if (openAi != null) {
                            appendLine("服务：OpenAI（${openAi.modelLabel}）")
                            appendLine("尺寸：${openAi.size}　质量：${openAi.quality}　格式：${openAi.outputFormat.uppercase()}")
                            if (openAi.supportsComplexity) appendLine("复杂度：${openAi.complexityLabel}")
                            if (refs.isNotEmpty()) appendLine("参考图：${refs.size} 张")
                            appendLine("报价：${item.quote.label}\n\n图片描述\n${openAi.prompt}")
                        } else {
                            appendLine("模型：${p.model.displayName}　画布：${p.size.label}")
                            if (p.model == net.pocketnai.domain.model.ImageModel.V5_FULL) appendLine("Effort：${p.effort.label}")
                            appendLine("步数：${p.steps}　CFG：${p.guidance}　采样器：${p.sampler}")
                            appendLine("Seed：${if (p.seedMode == net.pocketnai.domain.model.SeedMode.RANDOM) "随机" else p.baseSeed.toString()}")
                            if (refs.isNotEmpty()) {
                                appendLine("参考图：${refs.joinToString("、") { referenceSummaryLabel(it, isOpenAi = false) }}")
                            }
                            appendLine("报价：${item.quote.label}\n\n正向提示词\n${p.prompt}\n\n逆向提示词\n${p.negativePrompt}")
                            p.characters.forEachIndexed { i, role -> appendLine("\n角色 ${i + 1}\n${role.prompt}\n逆向：${role.negativePrompt}\n位置：${if (p.useCharacterCoordinates) "${role.centerX}, ${role.centerY}" else "AI 安排"}") }
                        }
                    }) }.padding(vertical = 12.dp), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text(ordinal.toString(), style = MaterialTheme.typography.titleMedium)
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(openAi?.prompt ?: p.prompt, maxLines = 2, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                                style = MaterialTheme.typography.bodyMedium)
                            val subtitle = if (openAi != null) {
                                "${openAi.modelLabel} · ${openAi.size} · ${openAi.quality} · ${item.quote.label}"
                            } else {
                                "${p.model.shortDisplayName} · ${p.size.label} · ${item.quote.label}"
                            }
                            Text(subtitle,
                                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            if (refs.isNotEmpty()) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    if (resolveImage != null) {
                                        refs.take(3).forEach { ref ->
                                            net.pocketnai.ui.safety.SfwAsyncImage(
                                                file = resolveImage(ref.relativePath),
                                                contentDescription = "参考图",
                                                contentScale = ContentScale.Crop,
                                                modifier = Modifier
                                                    .size(28.dp)
                                                    .clip(RoundedCornerShape(7.dp)),
                                            )
                                        }
                                    }
                                    val badge = if (openAi != null) {
                                        "参考图 ×${refs.size}"
                                    } else {
                                        refs.groupBy { it.role }.entries.joinToString(" · ") { (role, group) ->
                                            when (role) {
                                                ReferenceRole.DIRECTOR -> "精确参考 ×${group.size}"
                                                ReferenceRole.VIBE -> "Vibe ×${group.size}"
                                                else -> referenceSummaryLabel(group.first(), false)
                                            }
                                        }
                                    }
                                    Text(
                                        text = badge,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.primary,
                                    )
                                }
                            }
                        }
                        Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, Modifier.size(20.dp))
                    }
                }
            }
            val base = plan.items.singleOrNull()?.references?.firstOrNull { it.role == ReferenceRole.IMG2IMG }
            if (region != null && base != null && resolveImage != null) {
                Text("局部重绘", style = MaterialTheme.typography.titleSmall)
                MaskPreview(base, region, resolveImage(base.relativePath))
            }
            var inspect by remember(plan) { mutableStateOf(false) }
            if (reviewModel != null && onConfirmReview != null) {
                val what = when {
                    region != null -> "重绘前后对比"
                    plan.items.size > 4 -> "前 4 张校样"
                    else -> "生成结果"
                }
                Row(Modifier.fillMaxWidth().clickable(role = Role.Checkbox) { inspect = !inspect },
                    verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = inspect, onCheckedChange = { inspect = it }, modifier = Modifier.testTag("review-result"))
                    Text("发送$what 给 $reviewModel 复核", style = MaterialTheme.typography.bodyMedium)
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = if (inspect && onConfirmReview != null) onConfirmReview else onConfirm, modifier = Modifier.testTag("chat-confirm-image")) { Text("确认生成 ${plan.items.size} 张") }
                TextButton(onClick = onCancel) { Text("取消") }
            }
        }
    }
}

private fun referenceSummaryLabel(ref: ReferenceImage, isOpenAi: Boolean): String {
    if (isOpenAi) return "参考图"
    return when (ref.role) {
        ReferenceRole.IMG2IMG -> {
            val pct = ((ref.strength ?: 0.7) * 100).roundToInt()
            "图生图 $pct%"
        }
        ReferenceRole.DIRECTOR -> "${ref.directorKind?.apiValue} ×${ref.strength} · 保真 ${ref.secondaryStrength} · 信息 ${ref.informationExtracted}"
        ReferenceRole.VIBE -> "Vibe ×${ref.strength} · 信息 ${ref.informationExtracted}"
        ReferenceRole.INPAINT_MASK -> "蒙版"
    }
}

@Composable
internal fun MaskPreview(base: net.pocketnai.domain.model.ReferenceImage, region: Area, file: File) {
    Column(Modifier.fillMaxWidth()) {
        val tint = MaterialTheme.colorScheme.primary
        Box(Modifier.align(Alignment.CenterHorizontally).heightIn(max = 176.dp)
            .aspectRatio(base.width.toFloat() / base.height, matchHeightConstraintsFirst = true)) {
            net.pocketnai.ui.safety.SfwAsyncImage(file = file,
                contentDescription = "重绘范围", modifier = Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
            Canvas(Modifier.fillMaxSize()) {
                val start = Offset(region.left * size.width, region.top * size.height)
                val rect = Size((region.right - region.left) * size.width, (region.bottom - region.top) * size.height)
                drawRect(tint.copy(alpha = .32f), start, rect)
                drawRect(tint, start, rect, style = Stroke(2.dp.toPx()))
            }
        }
    }
}
