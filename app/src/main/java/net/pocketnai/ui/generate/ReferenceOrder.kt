package net.pocketnai.ui.generate

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.flow.collectLatest
import net.pocketnai.domain.model.ReferenceImage
import net.pocketnai.ui.motion.rememberPocketHaptics

internal class ReferenceViewport(val scroll: ScrollState) {
    var bounds: LayoutCoordinates? = null
}

internal val LocalReferenceViewport = compositionLocalOf<ReferenceViewport?> { null }

internal class ReferenceOrder {
    val centers = mutableStateMapOf<String, Float>()
    var active by mutableStateOf<String?>(null)
    var finger by mutableFloatStateOf(0f)
    var grab = 0f
}

@Composable
internal fun ReferenceOrderScope(
    references: List<ReferenceImage>,
    onMove: (String, String) -> Unit,
    horizontal: Boolean = false,
    viewport: ReferenceViewport? = LocalReferenceViewport.current,
    content: @Composable (ReferenceOrder) -> Unit,
) {
    val order = remember { ReferenceOrder() }
    val ids by rememberUpdatedState(references.map { it.id })
    val move by rememberUpdatedState(onMove)
    val haptics = rememberPocketHaptics()
    val density = androidx.compose.ui.platform.LocalDensity.current
    LaunchedEffect(order.active, viewport, horizontal) {
        val id = order.active ?: return@LaunchedEffect
        val edge = with(density) { 36.dp.toPx() }
        snapshotFlow { order.finger }.collectLatest { finger ->
            val bounds = viewport?.bounds?.takeIf { it.isAttached }?.boundsInRoot() ?: return@collectLatest
            val start = if (horizontal) bounds.left else bounds.top
            val end = if (horizontal) bounds.right else bounds.bottom
            val step = (finger - end + edge).coerceAtLeast(0f) + (finger - start - edge).coerceAtMost(0f)
            if (step != 0f) {
                while (viewport.scroll.scrollBy(step.coerceIn(-edge, edge) * .22f) != 0f) withFrameNanos { }
            }
        }
    }
    LaunchedEffect(order.active) {
        val id = order.active ?: return@LaunchedEffect
        snapshotFlow {
            val index = ids.indexOf(id)
            if (index < 0 || order.active != id) return@snapshotFlow null
            val current = order.centers[id] ?: return@snapshotFlow null
            val center = order.finger - order.grab
            val direction = if (center > current) 1 else -1
            val next = ids.getOrNull(index + direction) ?: return@snapshotFlow null
            val neighbor = order.centers[next] ?: return@snapshotFlow null
            next.takeIf { (neighbor - current) * direction > 0 &&
                (center - current) * direction >= (neighbor - current) * direction * .58f }
        }.collect { next ->
            if (next != null) { move(id, next); haptics.tick() }
        }
    }
    content(order)
}

@Composable
internal fun ReferenceOrder.handle(
    id: String, references: List<ReferenceImage>, move: (String, String) -> Unit, horizontal: Boolean = false,
): Modifier {
    if (references.size < 2) return Modifier
    val haptics = rememberPocketHaptics()
    val index = references.indexOfFirst { it.id == id }
    var center by remember(id) { mutableFloatStateOf(0f) }
    DisposableEffect(id) { onDispose { centers.remove(id); if (active == id) active = null } }
    return Modifier.testTag("reference-drag-$id").semantics {
        customActions = listOfNotNull(
            references.getOrNull(index - 1)?.let { CustomAccessibilityAction("前移") { move(id, it.id); true } },
            references.getOrNull(index + 1)?.let { CustomAccessibilityAction("后移") { move(id, it.id); true } },
        )
    }.onGloballyPositioned {
        val pos = it.positionInRoot()
        center = if (horizontal) pos.x + it.size.width / 2f else pos.y + it.size.height / 2f
        centers[id] = center
    }.pointerInput(id, horizontal) {
        detectDragGesturesAfterLongPress(
            onDragStart = {
                grab = if (horizontal) it.x - size.width / 2f else it.y - size.height / 2f
                finger = center + grab
                active = id
                haptics.tick()
            },
            onDragEnd = { active = null }, onDragCancel = { active = null },
        ) { change, delta ->
            change.consume()
            finger += if (horizontal) delta.x else delta.y
        }
    }.graphicsLayer {
        val held = active == id
        val shift = if (held) finger - grab - center else 0f
        translationX = if (horizontal) shift else 0f
        translationY = if (horizontal) 0f else shift
        scaleX = if (held) 1.08f else 1f
        scaleY = scaleX
        shadowElevation = if (held) 6.dp.toPx() else 0f
    }
}
