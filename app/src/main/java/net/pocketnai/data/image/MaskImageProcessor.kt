package net.pocketnai.data.image

import android.content.Context
import android.graphics.Bitmap
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import net.pocketnai.core.AppError
import net.pocketnai.core.ErrorCode
import net.pocketnai.core.Hashing
import net.pocketnai.core.Outcome
import net.pocketnai.data.files.GenerationFileStore
import net.pocketnai.domain.image.ImageGeometry
import net.pocketnai.domain.image.PreparedReference
import net.pocketnai.domain.image.PixelSize
import net.pocketnai.domain.chat.ChatFailure
import net.pocketnai.domain.model.ReferenceImage
import net.pocketnai.domain.model.ReferenceRole
import net.pocketnai.domain.inpaint.MaskConvention
import net.pocketnai.domain.inpaint.MaskGeometry
import net.pocketnai.domain.inpaint.MaskPoint
import net.pocketnai.domain.inpaint.MaskStroke
import java.io.ByteArrayOutputStream
import java.io.IOException

/**
 * 把笔画渲染成提交给服务端的蒙版 PNG（局部重绘规划书 §5.2）。
 *
 * ## 硬边，没有抗锯齿；提交前对齐隐空间网格
 * 蒙版是"涂了 / 没涂"的二值语义。抗锯齿会在边界产生一圈半透明像素，
 * 而服务端怎么解释这些像素是未知的。因此画笔一律 `isAntiAlias = false`，
 * 落盘前再做一次 8×8 网格对齐（见 [snapInpaintMaskToLatentGrid]），匹配网页端的提交蒙版。
 * 这只负责请求精度；成图边缘还需要 [InpaintCompositor] 与原图柔化融合，
 * 不能把网格对齐当作消除所有边缘异常的保证。
 * 编辑器的实时预览保持平滑（差距最多半格 4px），网格对齐只作用于落盘的提交图。
 *
 * ## 扩张就是"半径加大"
 * 见 [MaskGeometry.effectiveRadius]：圆头笔刷的 Minkowski 和等价于形态学膨胀，
 * 所以扩张不需要真的对位图做卷积，改半径重画一遍即可 —— 这也是界面上能实时预览的原因。
 *
 * ## 约定可翻转
 * 涂抹区域画成白色还是留成透明，取决于 [MaskConvention]（探针确认前按白色实现）。
 */
class MaskImageProcessor(
    context: Context,
    private val fileStore: GenerationFileStore,
    private val convention: MaskConvention = MaskConvention.CURRENT,
) {

    private val appContext = context.applicationContext

    /** 渲染并落盘。返回的路径与尺寸可直接当作参考图入库。 */
    fun render(
        strokes: List<MaskStroke>,
        size: PixelSize,
        dilationPx: Float,
    ): Outcome<PreparedReference> = renderBitmap(size) { paintStrokes(it, strokes, dilationPx) }

    internal fun forChat(original: ReferenceImage, area: net.pocketnai.domain.chat.Area, width: Int, height: Int): List<ReferenceImage> {
        if (original.width != width || original.height != height || original.role != ReferenceRole.IMG2IMG)
            throw ChatFailure("底图与重绘画布尺寸不一致")
        if ((area.right - area.left) * width < 16 || (area.bottom - area.top) * height < 16)
            throw ChatFailure("局部重绘区域过小")
        val mask = (rectangle(PixelSize(width, height), area) as? Outcome.Success)?.value
            ?: throw ChatFailure("无法生成重绘蒙版")
        return listOf(original, ReferenceImage(id = mask.sha256, role = ReferenceRole.INPAINT_MASK,
            ordinal = 0, relativePath = mask.relativePath, width = width, height = height,
            byteSize = mask.byteSize, sha256 = mask.sha256, createdAt = System.currentTimeMillis()))
    }

    private fun rectangle(size: PixelSize, area: net.pocketnai.domain.chat.Area) = renderBitmap(size) { bitmap ->
        paintStrokes(bitmap, emptyList(), 0f)
        val paint = Paint()
        applyStyle(paint, false)
        Canvas(bitmap).drawRect(area.left * size.width, area.top * size.height,
            area.right * size.width, area.bottom * size.height, paint)
    }

    private fun renderBitmap(size: PixelSize, draw: (Bitmap) -> Unit): Outcome<PreparedReference> {
        if (size.width <= 0 || size.height <= 0) {
            return Outcome.Failure(AppError.of(ErrorCode.INVALID_PARAMS))
        }

        var bitmap: Bitmap? = null
        return try {
            bitmap = Bitmap.createBitmap(size.width, size.height, Bitmap.Config.ARGB_8888)
            draw(bitmap)
            // 提交前把蒙版对齐到隐空间网格（8×8 像素一格）。编辑器里的实时预览
            // 仍是平滑的；落盘的这份才是提交图，必须与服务端的下采样对齐。
            val output = snapInpaintMaskToLatentGrid(bitmap)
            if (output !== bitmap) {
                bitmap.recycle()
                bitmap = output
            }

            val bytes = ByteArrayOutputStream().use { buffer ->
                if (!output.compress(Bitmap.CompressFormat.PNG, 100, buffer)) {
                    return Outcome.Failure(AppError.of(ErrorCode.REFERENCE_DECODE_FAILED))
                }
                buffer.toByteArray()
            }
            if (!ImageGeometry.isWithinReferenceBudget(bytes.size.toLong())) {
                return Outcome.Failure(AppError.of(ErrorCode.REFERENCE_TOO_LARGE))
            }

            val sha256 = Hashing.sha256(bytes)
            fileStore.writeReference(sha256, bytes)
            Outcome.Success(
                PreparedReference(
                    relativePath = fileStore.referenceRelativePath(sha256),
                    width = size.width,
                    height = size.height,
                    byteSize = bytes.size.toLong(),
                    sha256 = sha256,
                ),
            )
        } catch (e: OutOfMemoryError) {
            Outcome.Failure(AppError.of(ErrorCode.REFERENCE_DECODE_FAILED, detail = "蒙版画布过大"))
        } catch (e: IOException) {
            Outcome.Failure(AppError.of(ErrorCode.STORAGE_FULL, detail = e.message.orEmpty()))
        } finally {
            bitmap?.recycle()
        }
    }

    private fun paintStrokes(bitmap: Bitmap, strokes: List<MaskStroke>, dilationPx: Float) {
        val canvas = Canvas(bitmap)

        // 背景：白色约定下背景是黑的；透明约定下背景是不透明的，涂抹处再用 CLEAR 擦成透明。
        val background = when (convention) {
            MaskConvention.PAINTED_IS_WHITE -> Color.BLACK
            MaskConvention.PAINTED_IS_TRANSPARENT -> Color.WHITE
        }
        canvas.drawColor(background)

        val paint = Paint().apply {
            isAntiAlias = false
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }

        strokes.forEach { stroke ->
            if (!stroke.isDrawable) return@forEach
            paint.strokeWidth = MaskGeometry.effectiveRadius(stroke, dilationPx) * 2f
            applyStyle(paint, stroke.isErase)

            val path = Path()
            val first = stroke.points.first()
            path.moveTo(first.x, first.y)
            if (stroke.points.size == 1) {
                // 单点：用一段极短的线配合圆头端点画出圆点。
                path.lineTo(first.x + 0.01f, first.y)
            } else {
                stroke.points.drop(1).forEach { point -> path.lineTo(point.x, point.y) }
            }
            canvas.drawPath(path, paint)
        }
    }

    /**
     * 画笔与橡皮各自"涂成什么"。
     *
     * 两种约定下正好互为镜像：白色约定里画笔给白色、橡皮给黑色；
     * 透明约定里画笔把像素擦成透明、橡皮再用不透明色补回来。
     */
    private fun applyStyle(paint: Paint, isErase: Boolean) {
        // 用 xfermode 而不是 Paint.blendMode：后者是 API 29+，本项目 minSdk 是 26。
        when (convention) {
            MaskConvention.PAINTED_IS_WHITE -> {
                paint.xfermode = null
                paint.color = if (isErase) Color.BLACK else Color.WHITE
            }

            MaskConvention.PAINTED_IS_TRANSPARENT -> {
                paint.color = Color.WHITE
                paint.xfermode = if (isErase) {
                    null
                } else {
                    PorterDuffXfermode(PorterDuff.Mode.CLEAR)
                }
            }
        }
    }

    /** 便于诊断：把笔画渲染成一张仅用于界面预览的位图（不落盘）。 */
    fun renderPreview(
        strokes: List<MaskStroke>,
        size: PixelSize,
        dilationPx: Float,
    ): Bitmap? = try {
        Bitmap.createBitmap(size.width, size.height, Bitmap.Config.ARGB_8888).also { bitmap ->
            paintStrokes(bitmap, strokes, dilationPx)
        }
    } catch (e: OutOfMemoryError) {
        null
    }

    companion object {
        /** 编辑器里笔刷半径的可选范围（位图像素）。 */
        val BRUSH_RANGE: ClosedFloatingPointRange<Float> = 4f..160f

        /** 蒙版扩张的可选范围（位图像素）。上限对应官方那句"涂太靠边会泄漏，把蒙版扩大一些"。 */
        val DILATION_RANGE: ClosedFloatingPointRange<Float> = 0f..24f

    }
}

/** 仅供界面显示：把位图坐标点四舍五入，避免累积浮点误差。 */
internal fun MaskPoint.rounded(): MaskPoint =
    MaskPoint(kotlin.math.round(x), kotlin.math.round(y))

/**
 * 把蒙版对齐到 8×8 隐空间网格：最近邻缩到 1/8 再最近邻放回。
 *
 * 2026-10-10 核对官方前端：编辑器使用 1/8 蒙版，提交时最近邻放回画布尺寸。
 * 此处保持同样的硬边网格；回图融合另用柔化蒙版，不改变提交的黑白值。
 *
 * 输入是硬边二值图（无抗锯齿），最近邻缩放保持二值，不需要再阈值化。
 * 编辑器可保留原图的任意尺寸，不能被 8 整除时先原样返回；提交缩放后再次对齐。
 */
internal fun snapInpaintMaskToLatentGrid(source: Bitmap): Bitmap {
    if (source.width % 8 != 0 || source.height % 8 != 0) {
        return source
    }
    val cells = Bitmap.createScaledBitmap(
        source,
        source.width / 8,
        source.height / 8,
        false,
    )
    val snapped = Bitmap.createScaledBitmap(cells, source.width, source.height, false)
    cells.recycle()
    return snapped
}
