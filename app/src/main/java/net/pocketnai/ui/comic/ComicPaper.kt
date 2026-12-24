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
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import net.pocketnai.domain.comic.*
import net.pocketnai.ui.LocalAppContainer
import net.pocketnai.ui.safety.SfwAsyncImage
import java.io.File
import java.io.OutputStream
import kotlin.math.*

private const val WIDTH = 1664
private const val HEIGHT = 2432

// The editor, thumbnails, reader, PNG and PDF all use the same page coordinates.
internal class LetterShape(private val letter: Letter) {
    private val font = WIDTH * letter.size
    val fontPixels get() = paint.textSize.roundToInt()
    private val pad = font * .44f
    private val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.BLACK
        textSize = font
        isFakeBoldText = letter.kind == LetterKind.Sound
    }
    private val layout: StaticLayout
    val width: Float
    val height: Float
    init {
        val text = letter.text
        val desired = text.lines().maxOf { paint.measureText(it) }.coerceIn(font * 1.6f, WIDTH * .78f)
        fun typeset() = StaticLayout.Builder.obtain(text, 0, text.length, paint, ceil(desired).toInt())
            .setAlignment(android.text.Layout.Alignment.ALIGN_CENTER).setIncludePad(false).build()
        var block = typeset()
        while (block.height + pad * 3 > HEIGHT && paint.textSize > 10f) {
            paint.textSize *= .9f
            block = typeset()
        }
        layout = block
        width = desired + pad * 2
        height = layout.height + pad * 2
    }
    fun left(x: Float) = (x * WIDTH - width / 2).coerceIn(0f, WIDTH - width)
    private val stem = if (letter.kind == LetterKind.Speech || letter.kind == LetterKind.Thought) pad + 2f else 0f
    private val above = if (letter.tail.up) stem else 0f
    fun top(y: Float) = (y * HEIGHT - height / 2).coerceIn(above, max(above, HEIGHT - height - stem + above))
    fun placed(x: Float, y: Float) = letter.copy(x = (left(x) + width / 2) / WIDTH, y = (top(y) + height / 2) / HEIGHT)
    fun bounds(x: Float, y: Float): net.pocketnai.domain.chat.Area {
        val l = left(x)
        val t = top(y) - above
        return net.pocketnai.domain.chat.Area(l / WIDTH, t / HEIGHT, min(1f, (l + width) / WIDTH),
            min(1f, (t + height + stem) / HEIGHT))
    }
    fun draw(canvas: Canvas) {
        val ink = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeWidth = 4f }
        val r = if (letter.kind == LetterKind.Caption) 0f else min(width, height) * .39f
        if (letter.kind != LetterKind.Sound) {
            val shape = Path().apply {
                addRoundRect(2f, 2f, width - 2, height - 2, r, r, Path.Direction.CW)
                if (letter.kind == LetterKind.Speech) {
                    op(Path().apply {
                        moveTo(width * .46f, height - pad / 2)
                        lineTo(width * .65f, height + pad * .85f)
                        lineTo(width * .60f, height - pad / 2)
                        close()
                    }, Path.Op.UNION)
                }
                if (letter.kind == LetterKind.Thought) {
                    addCircle(width * .62f, height + pad * .42f, pad * .24f, Path.Direction.CW)
                    addCircle(width * .72f, height + pad * .86f, pad * .12f, Path.Direction.CW)
                }
            }
            canvas.save()
            canvas.scale(if (letter.tail.left) -1f else 1f, if (letter.tail.up) -1f else 1f, width / 2, height / 2)
            ink.color = Color.WHITE
            canvas.drawPath(shape, ink)
            ink.color = Color.BLACK
            ink.style = Paint.Style.STROKE
            canvas.drawPath(shape, ink)
            canvas.restore()
        }
        canvas.save()
        canvas.translate(pad, pad)
        if (letter.kind == LetterKind.Sound) {
            paint.style = Paint.Style.STROKE
            paint.color = Color.WHITE
            paint.strokeWidth = font * .14f
            layout.draw(canvas)
            paint.style = Paint.Style.FILL
            paint.color = Color.BLACK
        }
        layout.draw(canvas)
        canvas.restore()
    }
}

@Composable
internal fun LetterPreview(shape: LetterShape) {
    BoxWithConstraints(Modifier.fillMaxWidth().clip(MaterialTheme.shapes.medium)
        .background(MaterialTheme.colorScheme.surfaceContainerHighest).testTag("comic-letter-preview")) {
        val scale = constraints.maxWidth.toFloat() / WIDTH
        val height = with(androidx.compose.ui.platform.LocalDensity.current) {
            ((shape.height + 2 * shape.fontPixels) * scale).toDp().coerceAtLeast(64.dp)
        }
        Box(Modifier.fillMaxWidth().height(height).drawBehind {
            val canvas = drawContext.canvas.nativeCanvas
            canvas.save()
            canvas.translate((size.width - shape.width * scale) / 2, (size.height - shape.height * scale) / 2)
            canvas.scale(scale, scale)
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
    BoxWithConstraints(modifier.aspectRatio(WIDTH.toFloat() / HEIGHT).background(androidx.compose.ui.graphics.Color.White)) {
        val scale = constraints.maxWidth.toFloat() / WIDTH
        page.frames.forEachIndexed { i, frame ->
            val path = page.paths[i]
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
            val shape = remember(letter.text, letter.kind, letter.size, letter.tail) { LetterShape(letter) }
            var position by remember(letter) { mutableStateOf(androidx.compose.ui.geometry.Offset(letter.x, letter.y)) }
            val latest by rememberUpdatedState(move)
            val interaction = if (edit == null) Modifier else Modifier.testTag("comic-letter-${letter.id}")
                .clickable { edit(letter) }.pointerInput(letter, scale) {
                    detectDragGestures(
                        onDragCancel = { position = androidx.compose.ui.geometry.Offset(letter.x, letter.y) },
                        onDragEnd = { latest?.invoke(letter.copy(x = position.x, y = position.y)) },
                    ) { change, amount ->
                        change.consume()
                        position = androidx.compose.ui.geometry.Offset(
                            (position.x + amount.x / (WIDTH * scale)).coerceIn(0f, 1f),
                            (position.y + amount.y / (HEIGHT * scale)).coerceIn(0f, 1f))
                    }
                }
            val density = androidx.compose.ui.platform.LocalDensity.current
            Box(Modifier.offset { IntOffset((scale * shape.left(position.x)).roundToInt(), (scale * shape.top(position.y)).roundToInt()) }
                .size(with(density) { (shape.width * scale).toDp() }, with(density) { (shape.height * scale).toDp() })
                .drawBehind {
                    val canvas = drawContext.canvas.nativeCanvas
                    canvas.save()
                    canvas.scale(scale, scale)
                    shape.draw(canvas)
                    canvas.restore()
                }.then(interaction))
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
