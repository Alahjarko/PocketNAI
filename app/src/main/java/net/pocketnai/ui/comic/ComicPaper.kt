package net.pocketnai.ui.comic

import android.graphics.*
import android.graphics.pdf.PdfDocument
import android.text.StaticLayout
import android.text.TextPaint
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AddPhotoAlternate
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import net.pocketnai.core.Outcome
import net.pocketnai.data.export.MediaStoreExporter
import net.pocketnai.domain.comic.*
import net.pocketnai.ui.LocalAppContainer
import net.pocketnai.ui.safety.SfwAsyncImage
import java.io.File
import java.io.OutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.math.*

internal const val COMIC_PAGE_WIDTH = 1664
internal const val COMIC_PAGE_HEIGHT = 2432

private const val WIDTH = COMIC_PAGE_WIDTH
private const val HEIGHT = COMIC_PAGE_HEIGHT
private val ROTATE_IN_VERTICAL = setOf(
    '(', ')', '（', '）', '[', ']', '【', '】', '「', '」', '『', '』',
    '《', '》', '〈', '〉', '—', '–', '-', '…', '⋯', '～', '~', '：', ':', '；', ';',
)
private val CORNER_PUNCTUATION = setOf('。', '、', '，', '．', '.', ',')

private data class ContourPoint(val x: Float, val y: Float, val nx: Float, val ny: Float)

/** Samples [count] points evenly by arc length around a superellipse (|x/rx|^p + |y/ry|^p = 1), with outward normals. */
private fun sampleSuperellipseByArcLength(
    cx: Float,
    cy: Float,
    rx: Float,
    ry: Float,
    power: Float,
    count: Int,
): Pair<List<ContourPoint>, Float> {
    val dense = 240
    val invP = 2.0 / power
    val xs = FloatArray(dense + 1)
    val ys = FloatArray(dense + 1)
    val arc = FloatArray(dense + 1)
    for (i in 0..dense) {
        val t = 2.0 * PI * i / dense
        val ct = cos(t)
        val st = sin(t)
        xs[i] = cx + rx * (sign(ct) * abs(ct).pow(invP)).toFloat()
        ys[i] = cy + ry * (sign(st) * abs(st).pow(invP)).toFloat()
        if (i > 0) {
            arc[i] = arc[i - 1] + hypot(xs[i] - xs[i - 1], ys[i] - ys[i - 1])
        }
    }
    val total = arc[dense].coerceAtLeast(1f)
    val out = ArrayList<ContourPoint>(count)
    var cursor = 0
    for (k in 0 until count) {
        val target = total * k / count
        while (cursor < dense - 1 && arc[cursor + 1] < target) cursor++
        val segLen = (arc[cursor + 1] - arc[cursor]).coerceAtLeast(1e-4f)
        val frac = ((target - arc[cursor]) / segLen).coerceIn(0f, 1f)
        val px = xs[cursor] + (xs[cursor + 1] - xs[cursor]) * frac
        val py = ys[cursor] + (ys[cursor + 1] - ys[cursor]) * frac
        val prev = (cursor - 1 + dense) % dense
        val next = (cursor + 1) % dense
        val tx = xs[next] - xs[prev]
        val ty = ys[next] - ys[prev]
        val tLen = hypot(tx, ty).coerceAtLeast(1e-4f)
        // Screen coords (+X right, +Y down) sweep clockwise as t increases; outward normal is (+ty, -tx) / tLen.
        out += ContourPoint(px, py, ty / tLen, -tx / tLen)
    }
    return out to total
}

private fun approxEllipsePerimeter(rx: Float, ry: Float): Float {
    val a = max(rx, ry)
    val b = min(rx, ry)
    return (PI * (3.0 * (a + b) - sqrt(((3.0 * a + b) * (a + 3.0 * b)).toDouble()))).toFloat()
}

// The editor, thumbnails, reader, PNG, ZIP and PDF all use the same page coordinates.
internal class LetterShape(private val letter: Letter) {
    private val font = WIDTH * letter.size
    val fontPixels get() = paint.textSize.roundToInt()
    private val pad = font * .44f
    private val shape = letter.effectiveShape
    private val textColorInt = letter.textColor?.toInt() ?: Color.BLACK
    private val fillColorInt = letter.fillColor?.toInt() ?: Color.WHITE
    private val strokeColorInt = letter.strokeColor?.toInt()
        ?: if (shape == BubbleShape.NONE) Color.WHITE else Color.BLACK
    private val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = textColorInt
        textSize = font
        isFakeBoldText = letter.kind == LetterKind.Sound || letter.kind == LetterKind.Shout || shape == BubbleShape.BURST
    }
    private val horizontalLayout: StaticLayout?
    private val verticalColumns: List<List<String>>
    private val verticalStep: Float
    private val verticalColWidth: Float
    private val contentW: Float
    private val contentH: Float
    private val burstInnerRx: Float
    private val burstInnerRy: Float
    private val burstBaseSpike: Float
    private val burstMaxSpike: Float
    val width: Float
    val height: Float

    init {
        val text = letter.text
        if (letter.vertical) {
            horizontalLayout = null
            val rawCols = text.lines().ifEmpty { listOf("") }.map { line ->
                if (line.isEmpty()) listOf(" ") else splitGlyphs(line)
            }
            var step = paint.textSize * 1.08f
            var colW = paint.textSize * 1.18f
            val maxW = if (shape == BubbleShape.BURST) WIDTH * .68f else WIDTH * .84f
            val maxH = if (shape == BubbleShape.BURST) HEIGHT * .84f else HEIGHT.toFloat()
            fun maxRows() = rawCols.maxOf { it.size }.coerceAtLeast(1)
            while ((maxRows() * step + pad * 3 > maxH || rawCols.size * colW + pad * 3 > maxW) && paint.textSize > 10f) {
                paint.textSize *= .9f
                step = paint.textSize * 1.08f
                colW = paint.textSize * 1.18f
            }
            verticalColumns = rawCols
            verticalStep = step
            verticalColWidth = colW
            contentW = max(rawCols.size * colW, paint.textSize * 1.4f)
            contentH = max(maxRows() * step, paint.textSize * 1.6f)
        } else {
            verticalColumns = emptyList()
            verticalStep = 0f
            verticalColWidth = 0f
            val maxTextW = if (shape == BubbleShape.BURST) WIDTH * .66f else WIDTH * .78f
            val maxTextH = if (shape == BubbleShape.BURST) HEIGHT * .82f else HEIGHT.toFloat()
            var desired = text.lines().maxOf { paint.measureText(it) }.coerceIn(paint.textSize * 1.6f, maxTextW)
            fun typeset(w: Float) = StaticLayout.Builder.obtain(text, 0, text.length, paint, ceil(w).toInt())
                .setAlignment(android.text.Layout.Alignment.ALIGN_CENTER).setIncludePad(false).build()
            var block = typeset(desired)
            while (block.height + pad * 3 > maxTextH && paint.textSize > 10f) {
                paint.textSize *= .9f
                desired = text.lines().maxOf { paint.measureText(it) }.coerceIn(paint.textSize * 1.6f, maxTextW)
                block = typeset(desired)
            }
            horizontalLayout = block
            contentW = desired
            contentH = block.height.toFloat()
        }
        val effectiveFont = paint.textSize
        when (shape) {
            BubbleShape.BURST -> {
                val hw = contentW / 2f
                val hh = contentH / 2f
                // Organic superellipse (p=2.35) clears all 4 text corners while avoiding boxy flat sides.
                burstInnerRx = hw * 1.15f + effectiveFont * 0.64f
                burstInnerRy = max(hh * 1.24f + effectiveFont * 0.60f, burstInnerRx * 0.15f)
                burstBaseSpike = (effectiveFont * 0.72f)
                    .coerceAtLeast(min(burstInnerRx, burstInnerRy) * 0.28f)
                    .coerceAtMost(effectiveFont * 0.94f)
                burstMaxSpike = burstBaseSpike * 1.34f
                width = (burstInnerRx + burstMaxSpike + 8f) * 2f
                height = (burstInnerRy + burstMaxSpike + 8f) * 2f
            }
            BubbleShape.CLOUD -> {
                burstInnerRx = 0f
                burstInnerRy = 0f
                burstBaseSpike = 0f
                burstMaxSpike = 0f
                val cloudPadX = effectiveFont * 0.86f
                val cloudPadY = effectiveFont * 0.68f
                width = contentW + cloudPadX * 2f
                height = contentH + cloudPadY * 2f
            }
            else -> {
                burstInnerRx = 0f
                burstInnerRy = 0f
                burstBaseSpike = 0f
                burstMaxSpike = 0f
                width = contentW + pad * 2f
                height = contentH + pad * 2f
            }
        }
    }

    private fun splitGlyphs(line: String): List<String> {
        val out = ArrayList<String>(line.length)
        var i = 0
        while (i < line.length) {
            val cp = line.codePointAt(i)
            val count = Character.charCount(cp)
            out += line.substring(i, i + count)
            i += count
        }
        return out
    }

    private val stem = when {
        !letter.supportsTail -> 0f
        shape == BubbleShape.BURST -> paint.textSize * 0.85f + 6f
        shape == BubbleShape.CLOUD -> paint.textSize * 0.88f + 4f
        else -> pad + 2f
    }
    private val above = if (letter.supportsTail && letter.tail.up) stem else 0f
    internal val tailStem: Float get() = stem
    internal val tailAbove: Float get() = above

    fun left(x: Float) = (x * WIDTH - width / 2).coerceIn(0f, max(0f, WIDTH - width))
    fun top(y: Float) = (y * HEIGHT - height / 2).coerceIn(above, max(above, HEIGHT - height - stem + above))
    fun placed(x: Float, y: Float) = letter.copy(x = (left(x) + width / 2) / WIDTH, y = (top(y) + height / 2) / HEIGHT)

    fun bounds(x: Float, y: Float): net.pocketnai.domain.chat.Area {
        val l = left(x)
        val t = top(y) - above
        val r = l + width
        val b = t + height + stem
        if (abs(letter.rotationDeg) < .1f) {
            val nl = (l / WIDTH).coerceIn(0f, .998f)
            val nt = (t / HEIGHT).coerceIn(0f, .998f)
            val nr = (r / WIDTH).coerceIn(nl + .001f, 1f)
            val nb = (b / HEIGHT).coerceIn(nt + .001f, 1f)
            return net.pocketnai.domain.chat.Area(nl, nt, nr, nb)
        }
        val cx = l + width / 2f
        val cy = top(y) + height / 2f
        val rad = Math.toRadians(letter.rotationDeg.toDouble())
        val cos = cos(rad).toFloat()
        val sin = sin(rad).toFloat()
        val corners = listOf(l to t, r to t, l to b, r to b).map { (px, py) ->
            val dx = px - cx
            val dy = py - cy
            (cx + dx * cos - dy * sin) to (cy + dx * sin + dy * cos)
        }
        val minX = corners.minOf { it.first }.coerceIn(0f, WIDTH.toFloat())
        val maxX = corners.maxOf { it.first }.coerceIn(minX + 1f, WIDTH.toFloat())
        val minY = corners.minOf { it.second }.coerceIn(0f, HEIGHT.toFloat())
        val maxY = corners.maxOf { it.second }.coerceIn(minY + 1f, HEIGHT.toFloat())
        val nl = (minX / WIDTH).coerceIn(0f, .998f)
        val nt = (minY / HEIGHT).coerceIn(0f, .998f)
        return net.pocketnai.domain.chat.Area(
            nl,
            nt,
            (maxX / WIDTH).coerceIn(nl + .001f, 1f),
            (maxY / HEIGHT).coerceIn(nt + .001f, 1f),
        )
    }

    fun draw(canvas: Canvas) {
        canvas.save()
        if (abs(letter.rotationDeg) >= .1f) {
            canvas.rotate(letter.rotationDeg, width / 2f, height / 2f)
        }
        drawBubbleBackground(canvas)
        drawTextBody(canvas)
        canvas.restore()
    }

    private fun drawBubbleBackground(canvas: Canvas) {
        if (shape == BubbleShape.NONE) return
        val ink = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            strokeWidth = if (shape == BubbleShape.BURST) 5.0f else 4.5f
            strokeJoin = if (shape == BubbleShape.BURST) Paint.Join.MITER else Paint.Join.ROUND
            strokeMiter = 8f
        }
        val path = when (shape) {
            BubbleShape.RECT -> Path().apply {
                addRect(2f, 2f, width - 2f, height - 2f, Path.Direction.CW)
            }
            BubbleShape.OVAL -> Path().apply {
                val r = min(width, height) * .39f
                addRoundRect(2f, 2f, width - 2f, height - 2f, r, r, Path.Direction.CW)
                addSpeechTail(this)
            }
            BubbleShape.CLOUD -> buildCloudPath()
            BubbleShape.BURST -> buildBurstPath()
            BubbleShape.NONE -> Path()
        }
        canvas.save()
        if (letter.supportsTail) {
            canvas.scale(if (letter.tail.left) -1f else 1f, if (letter.tail.up) -1f else 1f, width / 2f, height / 2f)
        }
        ink.style = Paint.Style.FILL
        ink.color = fillColorInt
        canvas.drawPath(path, ink)
        ink.style = Paint.Style.STROKE
        ink.color = strokeColorInt
        canvas.drawPath(path, ink)
        canvas.restore()
    }

    private fun buildCloudPath(): Path {
        val cx = width / 2f
        val cy = height / 2f
        val effectiveFont = paint.textSize
        val puffR = (effectiveFont * 0.40f).coerceIn(14f, min(width, height) * 0.25f)
        val ringRx = (width / 2f - puffR * 0.92f - 4f).coerceAtLeast(10f)
        val ringRy = (height / 2f - puffR * 0.92f - 4f).coerceAtLeast(10f)
        val perimeter = approxEllipsePerimeter(ringRx, ringRy)
        val puffCount = (perimeter / (puffR * 1.28f)).roundToInt().coerceIn(12, 34)
        val (points, _) = sampleSuperellipseByArcLength(cx, cy, ringRx, ringRy, power = 2.6f, count = puffCount)
        return Path().apply {
            val innerR = min(ringRx, ringRy) * 0.65f
            addRoundRect(
                cx - ringRx,
                cy - ringRy,
                cx + ringRx,
                cy + ringRy,
                innerR,
                innerR,
                Path.Direction.CW,
            )
            val scales = floatArrayOf(1.06f, 0.92f, 1.12f, 0.96f)
            points.forEachIndexed { idx, pt ->
                val r = puffR * scales[idx % scales.size]
                op(Path().apply { addCircle(pt.x, pt.y, r, Path.Direction.CW) }, Path.Op.UNION)
            }
            addCircle(width * .62f, height + effectiveFont * .30f, (effectiveFont * .15f).coerceAtLeast(6f), Path.Direction.CW)
            addCircle(width * .70f, height + effectiveFont * .68f, (effectiveFont * .085f).coerceAtLeast(3.5f), Path.Direction.CW)
        }
    }

    private fun buildBurstPath(): Path {
        val cx = width / 2f
        val cy = height / 2f
        val effectiveFont = paint.textSize
        val perimeter = approxEllipsePerimeter(burstInnerRx, burstInnerRy)
        val spikeCount = (perimeter / (effectiveFont * 1.55f)).roundToInt().coerceIn(16, 28)
        val (samples, _) = sampleSuperellipseByArcLength(
            cx = cx,
            cy = cy,
            rx = burstInnerRx,
            ry = burstInnerRy,
            power = 2.35f,
            count = spikeCount * 2,
        )
        // Pick the bottom-right spike closest to the natural speech tail anchor so the tail flows out seamlessly.
        val tailAnchorX = cx + burstInnerRx * 0.34f
        val tailAnchorY = cy + burstInnerRy * 0.96f
        val tailIndex = (0 until spikeCount).minBy { i ->
            val p = samples[i * 2]
            val dx = p.x - tailAnchorX
            val dy = p.y - tailAnchorY
            dx * dx + dy * dy
        }
        val rhythm = floatArrayOf(1.26f, 0.72f, 1.10f, 0.78f, 1.32f, 0.68f, 1.14f, 0.76f)
        val tipX = FloatArray(spikeCount)
        val tipY = FloatArray(spikeCount)
        for (i in 0 until spikeCount) {
            val anchor = samples[i * 2]
            if (i == tailIndex) {
                tipX[i] = (anchor.x + effectiveFont * 0.62f).coerceAtMost(width - 4f)
                tipY[i] = height + stem * 0.84f
            } else {
                // Blend outward contour normal with radial direction for energetic comic corner fanning.
                val radX = anchor.x - cx
                val radY = anchor.y - cy
                val radLen = hypot(radX, radY).coerceAtLeast(1e-4f)
                var dirX = anchor.nx * 0.72f + (radX / radLen) * 0.28f
                var dirY = anchor.ny * 0.72f + (radY / radLen) * 0.28f
                val dLen = hypot(dirX, dirY).coerceAtLeast(1e-4f)
                dirX /= dLen
                dirY /= dLen
                // Slightly tame extreme end-cap tips on ultra-wide bubbles so top/bottom & side spikes feel balanced.
                val aspectBias = if (burstInnerRx > burstInnerRy * 2.4f) {
                    1f - 0.18f * abs(anchor.nx)
                } else 1f
                val len = (burstBaseSpike * rhythm[i % rhythm.size] * aspectBias).coerceAtMost(burstMaxSpike)
                tipX[i] = anchor.x + dirX * len
                tipY[i] = anchor.y + dirY * len
            }
        }
        return Path().apply {
            moveTo(tipX[0], tipY[0])
            for (i in 0 until spikeCount) {
                val next = (i + 1) % spikeCount
                val valley = samples[i * 2 + 1]
                // Pull quadratic control point deeper for punchy concave manga starburst curves while keeping curve midpoint outside safe core.
                val pull = if (i == tailIndex || next == tailIndex) burstBaseSpike * 0.46f else burstBaseSpike * 0.42f
                val ctrlX = valley.x - valley.nx * pull
                val ctrlY = valley.y - valley.ny * pull
                quadTo(ctrlX, ctrlY, tipX[next], tipY[next])
            }
            close()
        }
    }

    private fun addSpeechTail(target: Path) {
        val tailPath = Path().apply {
            moveTo(width * .46f, height - pad / 2)
            lineTo(width * .65f, height + pad * .85f)
            lineTo(width * .60f, height - pad / 2)
            close()
        }
        target.op(tailPath, Path.Op.UNION)
    }

    private fun drawTextBody(canvas: Canvas) {
        if (letter.vertical) {
            drawVerticalText(canvas)
        } else {
            val block = horizontalLayout ?: return
            canvas.save()
            canvas.translate((width - block.width) / 2f, (height - block.height) / 2f)
            if (shape == BubbleShape.NONE) {
                paint.style = Paint.Style.STROKE
                paint.color = strokeColorInt
                paint.strokeWidth = paint.textSize * .14f
                block.draw(canvas)
                paint.style = Paint.Style.FILL
                paint.color = textColorInt
            } else {
                paint.style = Paint.Style.FILL
                paint.color = textColorInt
            }
            block.draw(canvas)
            canvas.restore()
        }
    }

    private fun drawVerticalText(canvas: Canvas) {
        val totalW = verticalColumns.size * verticalColWidth
        val startRightX = (width + totalW) / 2f - verticalColWidth / 2f
        val fm = paint.fontMetrics
        val baselineOffset = -(fm.ascent + fm.descent) / 2f

        fun drawPass(strokePass: Boolean) {
            if (strokePass) {
                paint.style = Paint.Style.STROKE
                paint.color = strokeColorInt
                paint.strokeWidth = paint.textSize * .14f
            } else {
                paint.style = Paint.Style.FILL
                paint.color = textColorInt
            }
            paint.textAlign = Paint.Align.CENTER
            verticalColumns.forEachIndexed { colIndex, glyphs ->
                val cx = startRightX - colIndex * verticalColWidth
                val colHeight = glyphs.size * verticalStep
                val topY = (height - colHeight) / 2f
                glyphs.forEachIndexed { rowIndex, glyph ->
                    if (glyph.isBlank()) return@forEachIndexed
                    val cy = topY + (rowIndex + .5f) * verticalStep
                    val ch = glyph.first()
                    when {
                        ch in ROTATE_IN_VERTICAL -> {
                            canvas.save()
                            canvas.rotate(90f, cx, cy)
                            canvas.drawText(glyph, cx, cy + baselineOffset, paint)
                            canvas.restore()
                        }
                        ch in CORNER_PUNCTUATION -> {
                            canvas.drawText(glyph, cx + verticalColWidth * .24f, cy - verticalStep * .22f + baselineOffset, paint)
                        }
                        else -> {
                            canvas.drawText(glyph, cx, cy + baselineOffset, paint)
                        }
                    }
                }
            }
        }

        if (shape == BubbleShape.NONE) drawPass(strokePass = true)
        drawPass(strokePass = false)
        paint.textAlign = Paint.Align.LEFT
    }
}

@Composable
internal fun LetterPreview(shape: LetterShape) {
    BoxWithConstraints(Modifier.fillMaxWidth().clip(MaterialTheme.shapes.medium)
        .background(MaterialTheme.colorScheme.surfaceContainerHighest).testTag("comic-letter-preview")) {
        val scale = constraints.maxWidth.toFloat() / WIDTH
        val totalH = shape.height + shape.tailStem
        val height = with(LocalDensity.current) {
            ((totalH + 1.4f * shape.fontPixels) * scale).toDp().coerceIn(64.dp, 124.dp)
        }
        Box(Modifier.fillMaxWidth().height(height).drawBehind {
            val canvas = drawContext.canvas.nativeCanvas
            canvas.save()
            val fit = min(scale, min(size.width * .88f / max(shape.width, 1f), size.height * .82f / max(totalH, 1f)))
            canvas.translate(
                (size.width - shape.width * fit) / 2f,
                (size.height - totalH * fit) / 2f + shape.tailAbove * fit,
            )
            canvas.scale(fit, fit)
            shape.draw(canvas)
            canvas.restore()
        })
    }
}

@Composable
internal fun ComicPaper(
    page: ComicPage, modifier: Modifier = Modifier, pick: ((Int) -> Unit)? = null,
    edit: ((Letter) -> Unit)? = null, move: ((Letter) -> Unit)? = null,
) {
    val files = LocalAppContainer.current.fileStore
    val density = LocalDensity.current
    BoxWithConstraints(modifier.aspectRatio(WIDTH.toFloat() / HEIGHT).background(androidx.compose.ui.graphics.Color.White)) {
        val scale = constraints.maxWidth.toFloat() / WIDTH
        page.frames.forEachIndexed { i, frame ->
            val path = page.paths.getOrElse(i) { "" }
            var missing by remember(path) { mutableStateOf(false) }
            val slot = Modifier.offset(maxWidth * frame.left, maxHeight * frame.top)
                .size(maxWidth * frame.width, maxHeight * frame.height)
                .background(if (path.isBlank() || missing) MaterialTheme.colorScheme.surfaceContainerHigh
                    else androidx.compose.ui.graphics.Color.White)
            Box(if (pick == null) slot else slot.testTag("comic-panel-$i").clickable { pick(i) },
                contentAlignment = Alignment.Center) {
                if (path.isNotBlank()) {
                    SfwAsyncImage(files.resolve(path), "画面 ${i + 1}", Modifier.fillMaxSize(),
                        contentScale = if (page.frames.size == 1) ContentScale.Fit else ContentScale.Crop,
                        onError = { missing = true }, onSuccess = { missing = false })
                }
                if ((path.isBlank() || missing) && pick != null)
                    Icon(Icons.Outlined.AddPhotoAlternate, "选择画面 ${i + 1}", tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        page.overlays.forEach { letter -> key(letter.id) {
            val shape = remember(
                letter.text, letter.kind, letter.size, letter.tail,
                letter.vertical, letter.boxStyle, letter.rotationDeg,
                letter.textColor, letter.fillColor, letter.strokeColor,
            ) { LetterShape(letter) }
            var position by remember(letter) { mutableStateOf(androidx.compose.ui.geometry.Offset(letter.x, letter.y)) }
            val latest by rememberUpdatedState(move)
            val renderedW = with(density) { (shape.width * scale).toDp() }
            val renderedH = with(density) { (shape.height * scale).toDp() }
            val hitW = if (edit == null) renderedW else maxOf(renderedW, 44.dp)
            val hitH = if (edit == null) renderedH else maxOf(renderedH, 44.dp)
            val extraLeftPx = with(density) { ((hitW - renderedW) / 2).toPx() }
            val extraTopPx = with(density) { ((hitH - renderedH) / 2).toPx() }

            fun dragModifier(): Modifier = Modifier
                .clickable { edit?.invoke(letter) }
                .pointerInput(letter, scale) {
                    detectDragGestures(
                        onDragCancel = { position = androidx.compose.ui.geometry.Offset(letter.x, letter.y) },
                        onDragEnd = { latest?.invoke(letter.copy(x = position.x, y = position.y)) },
                    ) { change, amount ->
                        change.consume()
                        position = androidx.compose.ui.geometry.Offset(
                            (position.x + amount.x / (WIDTH * scale)).coerceIn(0f, 1f),
                            (position.y + amount.y / (HEIGHT * scale)).coerceIn(0f, 1f),
                        )
                    }
                }

            val visualModifier = Modifier
                .size(renderedW, renderedH)
                .drawBehind {
                    val canvas = drawContext.canvas.nativeCanvas
                    canvas.save()
                    canvas.scale(scale, scale)
                    shape.draw(canvas)
                    canvas.restore()
                }

            // Outer 44dp min hit target prevents short bubbles from falling through to panel image picking,
            // while inner visual Box retains exact rendered bounds for semantics & resize checks.
            Box(
                modifier = Modifier
                    .offset {
                        IntOffset(
                            (scale * shape.left(position.x) - extraLeftPx).roundToInt(),
                            (scale * shape.top(position.y) - extraTopPx).roundToInt(),
                        )
                    }
                    .size(hitW, hitH)
                    .then(if (edit == null) Modifier else dragModifier()),
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    if (edit == null) visualModifier
                    else visualModifier.testTag("comic-letter-${letter.id}").then(dragModifier()),
                )
            }
        } }
    }
}

internal fun renderPage(page: ComicPage, resolve: (String) -> File): Bitmap {
    val out = Bitmap.createBitmap(WIDTH, HEIGHT, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(out)
    canvas.drawColor(Color.WHITE)
    try {
        page.frames.forEachIndexed { i, frame ->
            val path = resolve(page.paths[i]).path
            val dest = RectF(frame.left * WIDTH, frame.top * HEIGHT, (frame.left + frame.width) * WIDTH,
                (frame.top + frame.height) * HEIGHT)
            val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(path, options)
            options.inJustDecodeBounds = false
            while (options.outWidth / options.inSampleSize.coerceAtLeast(1) > WIDTH * 2 ||
                options.outHeight / options.inSampleSize.coerceAtLeast(1) > HEIGHT * 2)
                options.inSampleSize = options.inSampleSize.coerceAtLeast(1) * 2
            val bitmap = requireNotNull(BitmapFactory.decodeFile(path, options)) { "画面文件已失效" }
            val sx = dest.width() / bitmap.width
            val sy = dest.height() / bitmap.height
            val scale = if (page.frames.size == 1) min(sx, sy) else max(sx, sy)
            canvas.save()
            canvas.clipRect(dest)
            canvas.translate(dest.centerX(), dest.centerY())
            canvas.scale(scale, scale)
            canvas.drawBitmap(bitmap, -bitmap.width / 2f, -bitmap.height / 2f, Paint(Paint.FILTER_BITMAP_FLAG))
            canvas.restore()
            bitmap.recycle()
        }
        page.overlays.forEach {
            val shape = LetterShape(it)
            canvas.save()
            canvas.translate(shape.left(it.x), shape.top(it.y))
            shape.draw(canvas)
            canvas.restore()
        }
        return out
    } catch (failure: Throwable) {
        out.recycle()
        throw failure
    }
}

internal fun exportComic(pages: List<ComicPage>, pdf: Boolean, resolve: (String) -> File, output: OutputStream) {
    if (!pdf) {
        val image = renderPage(pages.single(), resolve)
        try { check(image.compress(Bitmap.CompressFormat.PNG, 100, output)) } finally { image.recycle() }
        return
    }
    val document = PdfDocument()
    try {
        pages.forEachIndexed { index, page ->
            val image = renderPage(page, resolve)
            val sheet = document.startPage(PdfDocument.PageInfo.Builder(WIDTH, HEIGHT, index + 1).create())
            try { sheet.canvas.drawBitmap(image, 0f, 0f, null) }
            finally { document.finishPage(sheet); image.recycle() }
        }
        document.writeTo(output)
    } finally { document.close() }
}

internal fun exportComicZip(
    bookTitle: String, pages: List<ComicPage>, resolve: (String) -> File, output: OutputStream,
) {
    val safe = bookTitle.replace(Regex("[\\\\/:*?\"<>|]"), "_").ifBlank { "comic" }
    ZipOutputStream(output).use { zip ->
        pages.forEachIndexed { index, page ->
            val image = renderPage(page, resolve)
            try {
                val entryName = "${safe}-${(index + 1).toString().padStart(2, '0')}.png"
                zip.putNextEntry(ZipEntry(entryName))
                check(image.compress(Bitmap.CompressFormat.PNG, 100, zip))
                zip.closeEntry()
            } finally {
                image.recycle()
            }
        }
    }
}

internal suspend fun exportComicToGallery(
    bookTitle: String,
    pages: List<ComicPage>,
    resolve: (String) -> File,
    exporter: MediaStoreExporter,
    cacheDir: File,
): Pair<Int, String?> = withContext(Dispatchers.IO) {
    val safe = bookTitle.replace(Regex("[\\\\/:*?\"<>|]"), "_").ifBlank { "comic" }
    var saved = 0
    var firstError: String? = null
    pages.forEachIndexed { index, page ->
        val tmp = File(cacheDir, "comic-export-${System.nanoTime()}-${index + 1}.png")
        try {
            val bitmap = renderPage(page, resolve)
            try {
                tmp.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            } finally {
                bitmap.recycle()
            }
            val displayName = "${safe}-${(index + 1).toString().padStart(2, '0')}.png"
            when (val outcome = exporter.export(tmp, displayName)) {
                is Outcome.Success -> saved++
                is Outcome.Failure -> if (firstError == null) {
                    firstError = outcome.error.detail?.takeIf { it.isNotBlank() } ?: "保存到相册失败"
                }
            }
        } catch (e: Exception) {
            if (firstError == null) firstError = e.message ?: "渲染导出失败"
        } finally {
            tmp.delete()
        }
    }
    saved to firstError
}
