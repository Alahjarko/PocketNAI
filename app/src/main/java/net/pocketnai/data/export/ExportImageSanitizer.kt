package net.pocketnai.data.export

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import net.pocketnai.domain.metadata.ImageMetadataStripper
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.OutputStream

/**
 * 负责在导出到相册或通过系统分享发出前，对输出字节流执行完整的元数据与隐写擦除。
 * 应用私有历史目录中的原文件绝不修改。
 */
object ExportImageSanitizer {

    fun writeClean(source: File, output: OutputStream) {
        val cleanBytes = sanitizeBytes(source.readBytes(), source.extension)
        output.write(cleanBytes)
    }

    fun sanitizeBytes(raw: ByteArray, extensionHint: String = ""): ByteArray {
        if (ImageMetadataStripper.isPng(raw)) {
            scrubStealthPngIfNeeded(raw)?.let { return it }
            return ImageMetadataStripper.stripPngChunks(raw)
        }
        return ImageMetadataStripper.stripContainerMetadata(raw, extensionHint)
    }

    private fun scrubStealthPngIfNeeded(png: ByteArray): ByteArray? {
        // APNG（含 acTL 动图块）不走单帧 Bitmap 解码，直接由 stripPngChunks 剥离文本块并保留动图帧
        if (containsApngChunk(png)) return null
        var bitmap: Bitmap? = null
        return try {
            val options = BitmapFactory.Options().apply {
                inPreferredConfig = Bitmap.Config.ARGB_8888
                inMutable = true
            }
            bitmap = BitmapFactory.decodeByteArray(png, 0, png.size, options) ?: return null
            val w = bitmap.width
            val h = bitmap.height
            if (w <= 0 || h <= 0) return null
            // 先只读取头部小块像素（列优先前 120 个像素最多占前几列）快速判断是否存在隐写，避免对普通 PNG 分配整图数组
            val probeCols = minOf(w, (120 / h) + 2)
            val probeRows = h
            val fullPixelsNeeded = w * h <= 4096 || probeCols == w
            if (!fullPixelsNeeded) {
                val headCol = IntArray(probeCols * probeRows)
                bitmap.getPixels(headCol, 0, probeCols, 0, 0, probeCols, probeRows)
                val headRowCount = minOf(w * h, 120)
                val headRowRows = (headRowCount + w - 1) / w
                val headRow = IntArray(w * headRowRows)
                bitmap.getPixels(headRow, 0, w, 0, 0, w, headRowRows)
                val colKind = ImageMetadataStripper.detectStealthWatermark(headCol, probeCols, probeRows)
                val rowKind = ImageMetadataStripper.detectStealthWatermark(headRow, w, headRowRows)
                if (colKind == ImageMetadataStripper.StealthKind.NONE && rowKind == ImageMetadataStripper.StealthKind.NONE) {
                    return null
                }
            }
            val pixels = IntArray(w * h)
            bitmap.getPixels(pixels, 0, w, 0, 0, w, h)
            val kind = ImageMetadataStripper.detectStealthWatermark(pixels, w, h)
            if (kind == ImageMetadataStripper.StealthKind.NONE) return null
            ImageMetadataStripper.scrubStealthPixelsInPlace(pixels, w, h, kind)
            bitmap.setPixels(pixels, 0, w, 0, 0, w, h)
            val out = ByteArrayOutputStream(png.size)
            if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)) return null
            ImageMetadataStripper.stripPngChunks(out.toByteArray())
        } catch (_: OutOfMemoryError) {
            null
        } catch (_: Exception) {
            null
        } finally {
            bitmap?.recycle()
        }
    }

    private fun containsApngChunk(png: ByteArray): Boolean {
        var offset = 8
        while (offset + 12 <= png.size) {
            val length = ((png[offset].toLong() and 0xFF) shl 24) or
                ((png[offset + 1].toLong() and 0xFF) shl 16) or
                ((png[offset + 2].toLong() and 0xFF) shl 8) or
                (png[offset + 3].toLong() and 0xFF)
            if (length < 0 || offset.toLong() + 12L + length > png.size.toLong()) return false
            val type = String(png, offset + 4, 4, Charsets.US_ASCII)
            if (type == "acTL") return true
            if (type == "IDAT" || type == "IEND") return false
            offset += (12L + length).toInt()
        }
        return false
    }
}
