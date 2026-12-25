package net.pocketnai.ui.gallery

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.RadioButtonUnchecked
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import net.pocketnai.ui.motion.GenerationImageReveal
import net.pocketnai.core.ErrorCode
import net.pocketnai.ui.motion.sharedImage
import net.pocketnai.ui.motion.LocalImageMotion
import net.pocketnai.ui.motion.ImageOriginPreview
import net.pocketnai.ui.state.GenerationPreviewStore
import java.io.File
import net.pocketnai.ui.safety.SfwAsyncImage
import net.pocketnai.domain.safety.SfwPolicy

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun GalleryMotionCard(
    slot: GalleryMotionSlot,
    imageFile: File?,
    preview: GenerationPreviewStore.Preview?,
    isSelectionMode: Boolean,
    isSelected: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    onRevealed: () -> Unit,
    onDismissFailure: () -> Unit,
    modifier: Modifier = Modifier,
    dateLabel: String? = null,
    onCancelQueued: (() -> Unit)? = null,
) {
    val item = slot.image
    val sensitive = item?.sensitivePrompt ?: slot.generation?.let(SfwPolicy::isSensitive) ?: false
    val imageMotion = LocalImageMotion.current
    // The keyed outer card survives the transition from a task to its decoded image.
    var decoded by remember(imageFile) { mutableStateOf(false) }
    var decodeFailed by remember(imageFile) { mutableStateOf(false) }
    val failed = slot.failed || decodeFailed
    // 仅在多选模式下组合缩放弹簧，日常浏览（isSelectionMode == false）保持零额外状态与图层分配。
    val selectionScaleModifier = if (isSelectionMode && item != null) {
        val selectionScale by animateFloatAsState(
            targetValue = if (isSelected) 0.945f else 1f,
            animationSpec = spring(
                dampingRatio = Spring.DampingRatioNoBouncy,
                stiffness = 750f,
            ),
            label = "gallery-card-select",
        )
        Modifier.graphicsLayer {
            scaleX = selectionScale
            scaleY = selectionScale
        }
    } else {
        Modifier
    }
    Card(
        border = if (isSelectionMode && isSelected) BorderStroke(2.5.dp, MaterialTheme.colorScheme.primary) else null,
        modifier = modifier.fillMaxWidth().aspectRatio(slot.aspectRatio)
            .then(selectionScaleModifier)
            .then(if (item != null) Modifier.combinedClickable(
                onClick = {
                    if (!isSelectionMode && imageFile != null) {
                        imageMotion?.preview = ImageOriginPreview(item.imageId, imageFile, item.aspectRatio, item.title, sensitive)
                    }
                    onClick()
                },
                onLongClick = if (isSelectionMode) null else onLongClick,
            ) else Modifier),
    ) {
        Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surfaceVariant)) {
            GenerationImageReveal(
                ready = decoded, failed = failed, animate = slot.reveal,
                startedAt = slot.generation?.createdAt ?: slot.createdAt,
                onRevealed = onRevealed, modifier = Modifier.fillMaxSize(),
                queued = slot.generation?.status == net.pocketnai.domain.model.GenerationStatus.QUEUED,
            ) { revealAlpha ->
                if (preview != null && item == null && !failed) SfwAsyncImage(
                    file = File(preview.path), contentDescription = null, contentScale = ContentScale.Crop, sensitive = sensitive,
                    modifier = Modifier.fillMaxSize().graphicsLayer { alpha = 0.25f },
                )
                if (item != null) SfwAsyncImage(
                    file = imageFile, contentDescription = item.title, contentScale = ContentScale.Crop, sensitive = sensitive,
                    // Historical thumbnails are already opaque; a cache hit must not trigger
                    // a second composition of the entire card just to set an unused flag.
                    onSuccess = {
                        if (decodeFailed) decodeFailed = false
                        if (slot.reveal) decoded = true
                    },
                    onError = { decodeFailed = true },
                    modifier = Modifier.fillMaxSize().sharedImage(item.imageId, sensitive).then(
                        if (slot.reveal) Modifier.graphicsLayer {
                            alpha = revealAlpha.value
                            scaleX = 0.97f + 0.03f * alpha
                            scaleY = scaleX
                        } else Modifier,
                    ),
                )
            }
            if (failed) Column(Modifier.align(Alignment.Center).padding(12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Text(if (decodeFailed) "图片暂时无法读取" else if (slot.generation?.errorCode == ErrorCode.TIMEOUT_UNCERTAIN)
                    "结果待确认" else "未完成", style = MaterialTheme.typography.labelMedium)
                if (item == null) TextButton(onClick = onDismissFailure) { Text("收起") }
            }
            if (!failed && item == null &&
                slot.generation?.status == net.pocketnai.domain.model.GenerationStatus.QUEUED &&
                onCancelQueued != null
            ) {
                FilledTonalButton(
                    onClick = onCancelQueued,
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .padding(bottom = 12.dp),
                ) {
                    Text("取消排队", style = MaterialTheme.typography.labelMedium)
                }
            }
            if (dateLabel != null) Text(dateLabel, color = Color.White, style = MaterialTheme.typography.labelSmall,
                modifier = Modifier.align(Alignment.TopStart).padding(6.dp)
                    .background(Color.Black.copy(alpha = 0.55f), RoundedCornerShape(6.dp))
                    .padding(horizontal = 6.dp, vertical = 3.dp))
            if (imageFile?.extension.equals("gif", ignoreCase = true)) Text("GIF",
                color = Color.White, style = MaterialTheme.typography.labelSmall,
                modifier = Modifier.align(Alignment.BottomEnd).padding(6.dp)
                    .background(Color.Black.copy(alpha = 0.55f), RoundedCornerShape(4.dp))
                    .padding(horizontal = 5.dp, vertical = 2.dp)
                    .semantics { contentDescription = "查看动图" })
            if (item?.favorite == true) GalleryFavoriteBadge(isSelectionMode)
            if (item != null && isSelectionMode) Box(
                Modifier
                    .align(Alignment.TopEnd)
                    .padding(6.dp)
                    .background(
                        if (isSelected) MaterialTheme.colorScheme.surface else Color.Black.copy(alpha = 0.38f),
                        CircleShape,
                    )
                    .padding(2.dp),
            ) {
                AnimatedContent(
                    targetState = isSelected,
                    label = "gallery-select-badge",
                    transitionSpec = {
                        (fadeIn(tween(100)) + scaleIn(
                            spring(dampingRatio = 0.65f, stiffness = Spring.StiffnessMedium),
                            initialScale = 0.7f,
                        )) togetherWith (fadeOut(tween(80)) + scaleOut(tween(80), targetScale = 0.8f))
                    },
                ) { selected ->
                    Icon(
                        if (selected) Icons.Default.CheckCircle else Icons.Default.RadioButtonUnchecked,
                        null,
                        tint = if (selected) MaterialTheme.colorScheme.primary else Color.White,
                        modifier = Modifier.size(21.dp),
                    )
                }
            }
        }
    }
}

/**
 * 收藏角标在多选切换时从右上移到左下（给选择圈让位）：仅在模式切换那一刻于新位置淡入，
 * 日常浏览与滚动入屏直接绘制，不创建动画对象或协程。
 */
@Composable
private fun BoxScope.GalleryFavoriteBadge(isSelectionMode: Boolean) {
    val lastMode = remember { booleanArrayOf(isSelectionMode) }
    var fading by remember { mutableStateOf(false) }
    if (lastMode[0] != isSelectionMode) {
        lastMode[0] = isSelectionMode
        fading = true
    }
    val base = Modifier.align(if (isSelectionMode) Alignment.BottomStart else Alignment.TopEnd).padding(6.dp)
    if (fading) key(isSelectionMode) {
        val alpha = remember { Animatable(0f) }
        LaunchedEffect(Unit) {
            alpha.animateTo(1f, tween(180))
            fading = false
        }
        FavoriteBadgeBody(base.graphicsLayer { this.alpha = alpha.value })
    } else FavoriteBadgeBody(base)
}

@Composable
private fun FavoriteBadgeBody(modifier: Modifier) {
    Box(modifier.background(Color.Black.copy(alpha = 0.35f), CircleShape).padding(4.dp)) {
        Icon(Icons.Default.Favorite, "收藏", tint = Color.White, modifier = Modifier.size(12.dp))
    }
}
