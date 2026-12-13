package net.pocketnai.ui.generate

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Person
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import net.pocketnai.core.Outcome
import net.pocketnai.data.settings.CharacterPhoto
import net.pocketnai.domain.image.PreparedReference
import net.pocketnai.domain.image.ReferenceSource
import net.pocketnai.domain.model.AvatarCrop
import net.pocketnai.domain.model.ReferenceImage
import net.pocketnai.ui.LocalAppContainer
import net.pocketnai.ui.safety.SfwAsyncImage
import kotlin.math.roundToInt

internal fun ReferenceImage.asCharacterPhoto() = CharacterPhoto(
    PreparedReference(relativePath, width, height, byteSize, sha256, sourceImageId),
    sensitive = sensitiveSource,
)

/** Same viewport for the editor and thumbnails. Never crop or rewrite the stored reference. */
@Composable
internal fun CharacterAvatar(photo: CharacterPhoto?, modifier: Modifier, label: String? = null, editing: Boolean = false) {
    val shape = if (editing) RoundedCornerShape(18.dp) else CircleShape
    Box(modifier.clip(shape).background(MaterialTheme.colorScheme.secondaryContainer), contentAlignment = Alignment.Center) {
        if (photo == null) {
            Icon(Icons.Outlined.Person, null, tint = MaterialTheme.colorScheme.onSecondaryContainer)
        } else {
            val image = photo.image
            val shortest = minOf(image.width, image.height).coerceAtLeast(1)
            val crop = photo.crop
            SfwAsyncImage(
                file = LocalAppContainer.current.fileStore.resolve(image.relativePath),
                contentDescription = label, sensitive = photo.sensitive, contentScale = ContentScale.FillBounds,
                modifier = Modifier.layout { measurable, constraints ->
                    val edge = constraints.maxWidth
                    // Decode enough detail for the crop. Keep the decode size stable while pinching.
                    val target = (edge * if (editing) 2f else crop.zoom).roundToInt()
                        .coerceAtMost(shortest).coerceAtLeast(1)
                    val w = (target.toFloat() * image.width / shortest).roundToInt().coerceIn(1, 8192)
                    val h = (target.toFloat() * image.height / shortest).roundToInt().coerceIn(1, 8192)
                    val child = measurable.measure(Constraints.fixed(w, h))
                    layout(edge, edge) {
                        child.placeWithLayer(0, 0) {
                            transformOrigin = TransformOrigin(0f, 0f)
                            scaleX = edge * crop.zoom * image.width / shortest / w
                            scaleY = edge * crop.zoom * image.height / shortest / h
                            translationX = edge / 2f - crop.x * w * scaleX
                            translationY = edge / 2f - crop.y * h * scaleY
                        }
                    }
                },
            )
        }
    }
}

@Composable
private fun PortraitCropDialog(source: CharacterPhoto, onConfirm: (CharacterPhoto) -> Unit, dismiss: () -> Unit) {
    var crop by remember(source) { mutableStateOf(source.crop) }
    val image = source.image
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text("选取角色头像") },
        text = {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                CharacterAvatar(source.copy(crop = crop), Modifier.weight(1f, fill = false).aspectRatio(1f)
                    .clip(RoundedCornerShape(18.dp)).testTag("avatar-viewport")
                    .pointerInput(image) {
                        detectTransformGestures { center, pan, zoom, _ ->
                            val edge = size.width.toFloat().coerceAtLeast(1f)
                            crop = crop.move(image.width, image.height, pan.x / edge, pan.y / edge, zoom,
                                center.x / edge - .5f, center.y / edge - .5f)
                        }
                    }.drawWithContent {
                        drawContent()
                        val box = Rect(0f, 0f, size.width, size.height)
                        drawPath(Path().apply {
                            fillType = PathFillType.EvenOdd
                            addRect(box)
                            addOval(box)
                        }, Color.Black.copy(alpha = .56f))
                        drawCircle(Color.White, radius = size.width / 2 - 1.dp.toPx(), style = Stroke(2.dp.toPx()))
                    }, "头像取景框", editing = true)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Slider(crop.zoom, { crop = crop.move(image.width, image.height, scale = it / crop.zoom) },
                        valueRange = 1f..AvatarCrop.MAX_ZOOM, modifier = Modifier.weight(1f).testTag("avatar-zoom"))
                    TextButton(onClick = { crop = AvatarCrop() }) { Text("重置") }
                }
                Text("拖动、双指缩放。头像取圆内部分，Precise 使用完整图片。", style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = { TextButton(onClick = { onConfirm(source.copy(crop = crop)) }) { Text("使用头像") } },
        dismissButton = { TextButton(onClick = dismiss) { Text("取消") } },
    )
}

@Composable
internal fun CharacterPhotoPicker(
    photo: CharacterPhoto?, directors: List<ReferenceImage>, onChange: (CharacterPhoto?) -> Unit,
    busy: Boolean, onBusy: (Boolean) -> Unit,
) {
    val container = LocalAppContainer.current
    val scope = rememberCoroutineScope()
    var history by remember { mutableStateOf(false) }
    var cropping by remember { mutableStateOf<CharacterPhoto?>(null) }
    var failed by remember { mutableStateOf(false) }

    fun pick(source: ReferenceSource, sensitive: Boolean = false) {
        if (busy) return
        failed = false
        onBusy(true)
        scope.launch(Dispatchers.Main.immediate) {
            try {
                when (val result = container.referenceImageProcessor.import(source, null)) {
                    is Outcome.Success -> cropping = CharacterPhoto(result.value, sensitive = sensitive,
                        precise = photo?.precise ?: true)
                    is Outcome.Failure -> failed = true
                }
            } finally { onBusy(false) }
        }
    }
    val gallery = rememberLauncherForActivityResult(PickVisualMedia()) { uri ->
        if (uri != null) pick(ReferenceSource.PickedUri(uri.toString()))
    }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        CharacterAvatar(photo, Modifier.size(68.dp).clip(CircleShape).clickable(enabled = photo != null && !busy) {
            cropping = photo
        }, "调整角色头像")
        Column(Modifier.weight(1f)) {
            if (photo == null) Text("角色图片", style = MaterialTheme.typography.titleSmall)
            else TextButton(onClick = { cropping = photo }, enabled = !busy) { Text("调整头像") }
            Row {
                TextButton(onClick = { history = true }, enabled = !busy) { Text("画廊") }
                TextButton(onClick = { gallery.launch(PickVisualMediaRequest(PickVisualMedia.ImageOnly)) }, enabled = !busy) { Text("相册") }
            }
        }
        if (photo != null) IconButton(onClick = { onChange(null) }, enabled = !busy) {
            Icon(Icons.Outlined.Close, "移除图片")
        }
    }
    if (directors.isNotEmpty()) {
        Text("从当前 Precise 选择", style = MaterialTheme.typography.labelMedium)
        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            items(directors, key = { it.id }) { ref ->
                SfwAsyncImage(container.fileStore.resolve(ref.relativePath), "选用参考图 ${ref.ordinal + 1}",
                    Modifier.size(56.dp).clip(RoundedCornerShape(12.dp)).clickable(enabled = !busy) {
                        cropping = ref.asCharacterPhoto()
                    }, sensitive = ref.sensitiveSource, contentScale = ContentScale.Crop)
            }
        }
    }
    if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
    if (failed) Text("无法读取这张图，请重新选择", color = MaterialTheme.colorScheme.error)
    if (photo != null) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("用作 Precise 角色参考", style = MaterialTheme.typography.labelLarge)
                Text(if (photo.precise) "随角色添加，可能产生额外费用" else "仅用作头像",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Switch(photo.precise, { onChange(photo.copy(precise = it)) }, enabled = !busy, modifier = Modifier.testTag("role-precise"))
        }
    }
    if (history) HistoryImagePickerDialog(
        onDismiss = { history = false },
        onPick = { history = false; pick(ReferenceSource.LocalPath(it)) },
        onPickItem = { history = false; pick(ReferenceSource.LocalPath(it.relativePath), it.sensitivePrompt) },
    )
    cropping?.let { selected ->
        PortraitCropDialog(selected, onConfirm = { onChange(it); cropping = null }, dismiss = { cropping = null })
    }
}
