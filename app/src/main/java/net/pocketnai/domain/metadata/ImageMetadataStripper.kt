package net.pocketnai.domain.metadata

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * 导出/分享副本专用的无损元数据与隐写检测剥离器（纯 Kotlin，可直接在 JVM 单元测试验证）。
 *
 * - PNG：保留图像像素、调色板、色彩空间与物理像素密度块，移除全部 `tEXt` / `zTXt` / `iTXt` / `eXIf` / `tIME` / `caBX` 等元数据块；
 *   同时提供 NovelAI `stealth_pngcomp` / `stealth_pnginfo` / `stealth_rgbcomp` / `stealth_rgbinfo` 像素最低有效位（LSB）隐写检测与擦除。
 * - JPEG：无损移除 `COM`、`APP1`（EXIF/XMP）、`APP11`（C2PA/JUMBF）、`APP13`（IPTC）等元数据段，保留 `APP0`（JFIF）、`APP2`（ICC 色彩配置）与 `APP14`（Adobe 色彩变换）及原始压缩扫描流。
 * - WebP：无损移除 RIFF 容器中的 `EXIF`、`XMP `、`C2PA`、`JUMB` 块，并同步清除 `VP8X` 标志位与更新文件总长，不破坏透明通道或动图帧。
 * - GIF：无损移除 `Comment Extension` 与 XMP `Application Extension`，保留 `NETSCAPE2.0` 循环动图扩展。
 * - SVG：移除 `<metadata>`、`<desc>`、`<title>` 与 XML 注释。
 */
object ImageMetadataStripper {

    private val PNG_SIGNATURE = byteArrayOf(
        0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
    )

    /** 仅允许保留在清洁导出 PNG 中的图像结构、色彩与动图块类型。 */
    private val SAFE_PNG_CHUNKS = setOf(
        "IHDR", "PLTE", "tRNS",
        "acTL", "fcTL", "fdAT",
        "cHRM", "gAMA", "iCCP", "sBIT", "sRGB", "cICP", "mDCv", "cLLI",
        "pHYs", "bKGD",
        "IDAT", "IEND",
    )

    private val STEALTH_MAGICS = listOf(
        "stealth_pnginfo",
        "stealth_pngcomp",
        "stealth_rgbinfo",
        "stealth_rgbcomp",
    )

    enum class StealthKind { NONE, ALPHA, RGB }

    /** 按文件头自动分派对应格式的无损块级元数据剥离。 */
    fun stripContainerMetadata(bytes: ByteArray, extensionHint: String = ""): ByteArray {
        if (bytes.isEmpty()) return bytes
        return when {
            isPng(bytes) -> stripPngChunks(bytes)
            isJpeg(bytes) -> stripJpegSegments(bytes)
            isWebp(bytes) -> stripWebpChunks(bytes)
            isGif(bytes) -> stripGifBlocks(bytes)
            extensionHint.equals("svg", ignoreCase = true) || looksLikeSvg(bytes) -> stripSvgMetadata(bytes)
            else -> bytes
        }
    }

    fun isPng(bytes: ByteArray): Boolean =
        bytes.size >= 8 && bytes.copyOfRange(0, 8).contentEquals(PNG_SIGNATURE)

    fun isJpeg(bytes: ByteArray): Boolean =
        bytes.size >= 4 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte()

    fun isWebp(bytes: ByteArray): Boolean =
        bytes.size >= 12 &&
            bytes[0] == 'R'.code.toByte() && bytes[1] == 'I'.code.toByte() &&
            bytes[2] == 'F'.code.toByte() && bytes[3] == 'F'.code.toByte() &&
            bytes[8] == 'W'.code.toByte() && bytes[9] == 'E'.code.toByte() &&
            bytes[10] == 'B'.code.toByte() && bytes[11] == 'P'.code.toByte()

    fun isGif(bytes: ByteArray): Boolean {
        if (bytes.size < 6) return false
        val header = String(bytes, 0, 6, Charsets.US_ASCII)
        return header == "GIF89a" || header == "GIF87a"
    }

    private fun looksLikeSvg(bytes: ByteArray): Boolean {
        val head = String(bytes, 0, minOf(bytes.size, 512), Charsets.UTF_8).trimStart('\uFEFF', ' ', '\t', '\r', '\n')
        return head.startsWith("<svg", ignoreCase = true) || (head.startsWith("<?xml", ignoreCase = true) && "<svg" in head.lowercase())
    }

    /** 无损移除 PNG 中所有文本与元数据块，像素压缩流（IDAT）逐字节原样保留。 */
    fun stripPngChunks(png: ByteArray): ByteArray {
        if (!isPng(png)) return png
        val out = ByteArrayOutputStream(png.size)
        out.write(PNG_SIGNATURE)
        var offset = 8
        var sawIend = false
        while (offset + 12 <= png.size) {
            val length = readUInt32BE(png, offset)
            if (length < 0 || length > png.size.toLong()) return png
            val totalChunkBytes = 4L + 4L + length + 4L
            if (offset.toLong() + totalChunkBytes > png.size.toLong()) return png
            val type = String(png, offset + 4, 4, Charsets.US_ASCII)
            if (type in SAFE_PNG_CHUNKS) {
                out.write(png, offset, totalChunkBytes.toInt())
            }
            offset += totalChunkBytes.toInt()
            if (type == "IEND") {
                sawIend = true
                break
            }
        }
        return if (sawIend) out.toByteArray() else png
    }

    /**
     * 检测 ARGB_8888 像素矩阵中是否带有 NovelAI / WebUI 的 LSB 隐写头（列优先或行优先）。
     * 仅扫描前 120 个像素，耗时微秒级。
     */
    fun detectStealthWatermark(pixels: IntArray, width: Int, height: Int): StealthKind {
        if (width <= 0 || height <= 0 || pixels.size < width * height) return StealthKind.NONE
        val total = width * height
        if (total >= 120) {
            val colAlpha = extractAlphaMagic(pixels, width, height, columnMajor = true)
            if (colAlpha in STEALTH_MAGICS) return StealthKind.ALPHA
            val rowAlpha = extractAlphaMagic(pixels, width, height, columnMajor = false)
            if (rowAlpha in STEALTH_MAGICS) return StealthKind.ALPHA
        }
        if (total >= 40) {
            val colRgb = extractRgbMagic(pixels, width, height, columnMajor = true)
            if (colRgb in STEALTH_MAGICS) return StealthKind.RGB
            val rowRgb = extractRgbMagic(pixels, width, height, columnMajor = false)
            if (rowRgb in STEALTH_MAGICS) return StealthKind.RGB
        }
        return StealthKind.NONE
    }

    /**
     * 原地擦除 ARGB_8888 像素中的 LSB 隐写数据：
     * - Alpha 隐写：`alpha == 0` 保持全透明 `0` 不变，其余像素将最低位统一置 `1`（例如 NovelAI 为写隐写把 `255` 改成的 `254` 恢复为完全不透明 `255`）；
     * - RGB 隐写：擦除前 512 个像素（列优先与行优先头部及长度段）的 RGB 最低位，彻底破坏隐写魔数与长度头。
     */
    fun scrubStealthPixelsInPlace(pixels: IntArray, width: Int, height: Int, kind: StealthKind) {
        when (kind) {
            StealthKind.NONE -> return
            StealthKind.ALPHA -> {
                for (i in pixels.indices) {
                    val c = pixels[i]
                    val a = c ushr 24
                    if (a != 0 && (a and 1) == 0) {
                        pixels[i] = (c and 0x00FFFFFF) or ((a or 1) shl 24)
                    }
                }
            }
            StealthKind.RGB -> {
                val count = minOf(512, width * height)
                // 同时覆盖列优先与行优先的前段像素，彻底抹除 15 字节魔数与 4 字节位长头
                for (step in 0 until count) {
                    val colX = step / height
                    val colY = step % height
                    if (colX < width) {
                        val idx = colY * width + colX
                        pixels[idx] = pixels[idx] and 0xFFFEFEFE.toInt()
                    }
                    pixels[step] = pixels[step] and 0xFFFEFEFE.toInt()
                }
            }
        }
    }

    private fun extractAlphaMagic(pixels: IntArray, width: Int, height: Int, columnMajor: Boolean): String {
        val bytes = ByteArray(15)
        for (bitIdx in 0 until 120) {
            val pxIndex = if (columnMajor) {
                val x = bitIdx / height
                val y = bitIdx % height
                y * width + x
            } else {
                bitIdx
            }
            val bit = (pixels[pxIndex] ushr 24) and 1
            bytes[bitIdx / 8] = ((bytes[bitIdx / 8].toInt() shl 1) or bit).toByte()
        }
        return String(bytes, Charsets.ISO_8859_1)
    }

    private fun extractRgbMagic(pixels: IntArray, width: Int, height: Int, columnMajor: Boolean): String {
        val bytes = ByteArray(15)
        var bitIdx = 0
        for (step in 0 until 40) {
            val pxIndex = if (columnMajor) {
                val x = step / height
                val y = step % height
                y * width + x
            } else {
                step
            }
            val c = pixels[pxIndex]
            val rBit = (c ushr 16) and 1
            val gBit = (c ushr 8) and 1
            val bBit = c and 1
            for (bit in intArrayOf(rBit, gBit, bBit)) {
                bytes[bitIdx / 8] = ((bytes[bitIdx / 8].toInt() shl 1) or bit).toByte()
                bitIdx++
            }
        }
        return String(bytes, Charsets.ISO_8859_1)
    }

    /** 无损剥离 JPEG EXIF / XMP / C2PA / IPTC / COM 段。 */
    fun stripJpegSegments(jpeg: ByteArray): ByteArray {
        if (!isJpeg(jpeg)) return jpeg
        val out = ByteArrayOutputStream(jpeg.size)
        out.write(0xFF)
        out.write(0xD8)
        var pos = 2
        while (pos < jpeg.size) {
            if ((jpeg[pos].toInt() and 0xFF) != 0xFF) return jpeg
            while (pos < jpeg.size && (jpeg[pos].toInt() and 0xFF) == 0xFF) pos++
            if (pos >= jpeg.size) break
            val marker = jpeg[pos].toInt() and 0xFF
            pos++
            if (marker == 0xD9) {
                out.write(0xFF); out.write(0xD9)
                return out.toByteArray()
            }
            if (marker == 0x01 || marker in 0xD0..0xD8) {
                out.write(0xFF); out.write(marker)
                continue
            }
            if (pos + 2 > jpeg.size) return jpeg
            val segLen = ((jpeg[pos].toInt() and 0xFF) shl 8) or (jpeg[pos + 1].toInt() and 0xFF)
            if (segLen < 2 || pos + segLen > jpeg.size) return jpeg
            if (marker == 0xDA) {
                // SOS 扫描段直到文件末尾全部为压缩图像熵编码数据
                out.write(0xFF); out.write(0xDA)
                out.write(jpeg, pos, jpeg.size - pos)
                return out.toByteArray()
            }
            val keep = when (marker) {
                0xFE -> false // COM 注释
                0xE0 -> true  // APP0 JFIF
                0xE2 -> isIccProfileApp2(jpeg, pos + 2, segLen - 2) // 保留 ICC 色彩配置
                0xEE -> true  // APP14 Adobe 色彩空间标记
                in 0xE1..0xEF -> false // 移除 APP1(EXIF/XMP)、APP11(C2PA)、APP13(IPTC) 等
                else -> true
            }
            if (keep) {
                out.write(0xFF)
                out.write(marker)
                out.write(jpeg, pos, segLen)
            }
            pos += segLen
        }
        return jpeg
    }

    private fun isIccProfileApp2(bytes: ByteArray, start: Int, len: Int): Boolean {
        val sig = "ICC_PROFILE\u0000".toByteArray(Charsets.US_ASCII)
        if (len < sig.size || start + sig.size > bytes.size) return false
        for (i in sig.indices) if (bytes[start + i] != sig[i]) return false
        return true
    }

    /** 无损剥离 WebP RIFF 容器中的 EXIF / XMP / C2PA 块并修正 VP8X 头部标志。 */
    fun stripWebpChunks(webp: ByteArray): ByteArray {
        if (!isWebp(webp)) return webp
        val body = ByteArrayOutputStream(webp.size)
        var pos = 12
        while (pos + 8 <= webp.size) {
            val fourCc = String(webp, pos, 4, Charsets.US_ASCII)
            val chunkSize = ByteBuffer.wrap(webp, pos + 4, 4).order(ByteOrder.LITTLE_ENDIAN).int.toLong() and 0xFFFFFFFFL
            val padded = chunkSize + (chunkSize and 1L)
            if (pos.toLong() + 8L + padded > webp.size.toLong()) return webp
            val drop = fourCc == "EXIF" || fourCc == "XMP " || fourCc == "C2PA" || fourCc == "JUMB"
            if (!drop) {
                if (fourCc == "VP8X" && chunkSize >= 10L) {
                    val headerChunk = webp.copyOfRange(pos, pos + 8 + padded.toInt())
                    // Bit 3 (0x08) = EXIF present, Bit 2 (0x04) = XMP present
                    headerChunk[8] = (headerChunk[8].toInt() and 0x0C.inv()).toByte()
                    body.write(headerChunk)
                } else {
                    body.write(webp, pos, 8 + padded.toInt())
                }
            }
            pos += (8L + padded).toInt()
        }
        val bodyBytes = body.toByteArray()
        val out = ByteArrayOutputStream(12 + bodyBytes.size)
        out.write("RIFF".toByteArray(Charsets.US_ASCII))
        val riffPayloadSize = 4 + bodyBytes.size
        out.write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(riffPayloadSize).array())
        out.write("WEBP".toByteArray(Charsets.US_ASCII))
        out.write(bodyBytes)
        return out.toByteArray()
    }

    /** 无损剥离 GIF 注释扩展（0xFE）与 XMP 扩展，保留动图帧与循环次数。 */
    fun stripGifBlocks(gif: ByteArray): ByteArray {
        if (!isGif(gif) || gif.size < 13) return gif
        val out = ByteArrayOutputStream(gif.size)
        val packed = gif[10].toInt() and 0xFF
        val gctSize = if ((packed and 0x80) != 0) 3 * (1 shl ((packed and 0x07) + 1)) else 0
        val headerEnd = 13 + gctSize
        if (headerEnd > gif.size) return gif
        out.write(gif, 0, headerEnd)
        var pos = headerEnd

        fun skipSubBlocks(from: Int): Int? {
            var p = from
            while (p < gif.size) {
                val len = gif[p].toInt() and 0xFF
                p++
                if (len == 0) return p
                if (p + len > gif.size) return null
                p += len
            }
            return null
        }

        while (pos < gif.size) {
            when (val introducer = gif[pos].toInt() and 0xFF) {
                0x3B -> {
                    out.write(0x3B)
                    return out.toByteArray()
                }
                0x2C -> {
                    if (pos + 10 > gif.size) return gif
                    val imgPacked = gif[pos + 9].toInt() and 0xFF
                    val lctSize = if ((imgPacked and 0x80) != 0) 3 * (1 shl ((imgPacked and 0x07) + 1)) else 0
                    val lzwStart = pos + 10 + lctSize
                    if (lzwStart + 1 > gif.size) return gif
                    val blockEnd = skipSubBlocks(lzwStart + 1) ?: return gif
                    out.write(gif, pos, blockEnd - pos)
                    pos = blockEnd
                }
                0x21 -> {
                    if (pos + 2 > gif.size) return gif
                    val label = gif[pos + 1].toInt() and 0xFF
                    val end = skipSubBlocks(pos + 2) ?: return gif
                    val isComment = label == 0xFE
                    val isXmpApp = label == 0xFF && pos + 14 <= gif.size &&
                        (gif[pos + 2].toInt() and 0xFF) == 11 &&
                        String(gif, pos + 3, 11, Charsets.US_ASCII) == "XMP DataXMP"
                    if (!isComment && !isXmpApp) {
                        out.write(gif, pos, end - pos)
                    }
                    pos = end
                }
                else -> return gif
            }
        }
        return gif
    }

    /** 移除 SVG 中的注释与描述性元数据节点。 */
    fun stripSvgMetadata(svgBytes: ByteArray): ByteArray {
        val text = runCatching { String(svgBytes, Charsets.UTF_8) }.getOrNull() ?: return svgBytes
        val cleaned = text
            .replace(Regex("<!--[\\s\\S]*?-->"), "")
            .replace(Regex("<metadata\\b[^>]*>[\\s\\S]*?</metadata>", RegexOption.IGNORE_CASE), "")
            .replace(Regex("<desc\\b[^>]*>[\\s\\S]*?</desc>", RegexOption.IGNORE_CASE), "")
            .replace(Regex("<title\\b[^>]*>[\\s\\S]*?</title>", RegexOption.IGNORE_CASE), "")
        return cleaned.toByteArray(Charsets.UTF_8)
    }

    /**
     * 当开启「导出图片不包含元数据」时，将文件名中的提示词前缀替换为中性前缀 `PocketNAI`，
     * 防止通过导出文件名泄露画师串或提示词内容。
     */
    fun neutralExportFileName(requestedDisplayName: String, extension: String): String {
        val ext = extension.trimStart('.').ifBlank { "png" }
        val withoutExt = requestedDisplayName.substringBeforeLast('.', requestedDisplayName)
        val suffixMatch = Regex("_(\\d{8}-\\d{6}_\\d{2,})$").find(withoutExt)
        return if (suffixMatch != null) {
            "PocketNAI_${suffixMatch.groupValues[1]}.$ext"
        } else {
            "PocketNAI_${System.currentTimeMillis()}.$ext"
        }
    }

    private fun readUInt32BE(bytes: ByteArray, offset: Int): Long =
        ((bytes[offset].toLong() and 0xFF) shl 24) or
            ((bytes[offset + 1].toLong() and 0xFF) shl 16) or
            ((bytes[offset + 2].toLong() and 0xFF) shl 8) or
            (bytes[offset + 3].toLong() and 0xFF)
}
