package net.pocketnai.domain.metadata

import com.google.common.truth.Truth.assertThat
import org.junit.Test
import java.io.ByteArrayInputStream

/**
 * PNG 文本块读取器。
 *
 * 重点不是"能读出来"，而是**读不出来的时候不炸、不乱吃内存**：
 * 图片是外部输入，长度字段全都不可信。
 */
class PngTextChunksTest {

    private fun read(bytes: ByteArray): PngTextChunks.Result =
        PngTextChunks.read(ByteArrayInputStream(bytes))

    @Test
    fun `解压炸弹被限额挡住`() {
        // 声明一个 1 MiB 上限之上的压缩块：解压内容超过 MAX_CHUNK_BYTES 时正文会被跳过，
        // 因此结果是"读到了但没有这条文本块"，而不是耗尽内存。
        val bomb = "a".repeat(PngTextChunks.MAX_CHUNK_BYTES + 1)
        val png = PngFixture.png(compressedTexts = listOf("Comment" to bomb))

        val result = read(png) as PngTextChunks.Result.Read
        assertThat(result.value("Comment")).isNull()
    }

    @Test fun `压缩Latin1提示词读取后传入元数据解析仍保留空格`() {
        val prompt = "girl,\u00a0\u00a0café"
        val png = PngFixture.png(
            texts = listOf("Software" to "NovelAI"),
            compressedTexts = listOf("Comment" to PngFixture.commentJson(prompt = prompt)),
            textCharset = Charsets.ISO_8859_1,
        )
        val result = read(png) as PngTextChunks.Result.Read
        val parsed = NovelAiMetadataParser.parse(result.chunks, kotlinx.serialization.json.Json { ignoreUnknownKeys = true })
        assertThat(parsed?.prompt).isEqualTo(prompt)

        // 导出无元数据模式：无损块级剥离、LSB 隐写擦除与中性文件名校验
        val richPng = PngFixture.png(
            texts = listOf("Software" to "NovelAI", "Description" to "artist:secret, 1girl"),
            compressedTexts = listOf("Comment" to PngFixture.commentJson(prompt = "artist:secret, 1girl")),
            internationalTexts = listOf("pocketnai_output" to "output=832x1216"),
        )
        val strippedPng = ImageMetadataStripper.stripPngChunks(richPng)
        val strippedRead = read(strippedPng) as PngTextChunks.Result.Read
        assertThat(strippedRead.chunks).isEmpty()
        assertThat(NovelAiMetadataParser.parse(strippedRead.chunks, kotlinx.serialization.json.Json { ignoreUnknownKeys = true })).isNull()

        // NovelAI Alpha LSB (stealth_pngcomp) 与 RGB LSB (stealth_rgbcomp) 检测和擦除
        val w = 16
        val h = 16
        val alphaPixels = IntArray(w * h) { 0xFF336699.toInt() }
        val magicAlpha = "stealth_pngcomp".toByteArray(Charsets.US_ASCII)
        for (bitIdx in 0 until 120) {
            val bit = (magicAlpha[bitIdx / 8].toInt() ushr (7 - (bitIdx % 8))) and 1
            val x = bitIdx / h
            val y = bitIdx % h
            val a = if (bit == 1) 0xFF else 0xFE
            alphaPixels[y * w + x] = (a shl 24) or 0x336699
        }
        alphaPixels[w * h - 1] = 0x00000000 // 保留全透明像素不变
        assertThat(ImageMetadataStripper.detectStealthWatermark(alphaPixels, w, h))
            .isEqualTo(ImageMetadataStripper.StealthKind.ALPHA)
        ImageMetadataStripper.scrubStealthPixelsInPlace(alphaPixels, w, h, ImageMetadataStripper.StealthKind.ALPHA)
        assertThat(ImageMetadataStripper.detectStealthWatermark(alphaPixels, w, h))
            .isEqualTo(ImageMetadataStripper.StealthKind.NONE)
        assertThat(alphaPixels[w * h - 1] ushr 24).isEqualTo(0)

        val rgbPixels = IntArray(w * h) { 0xFF4488CC.toInt() }
        val magicRgb = "stealth_rgbcomp".toByteArray(Charsets.US_ASCII)
        for (step in 0 until 40) {
            val baseBit = step * 3
            fun bitAt(k: Int) = (magicRgb[k / 8].toInt() ushr (7 - (k % 8))) and 1
            val r = (0x44 and 0xFE) or bitAt(baseBit)
            val g = (0x88 and 0xFE) or bitAt(baseBit + 1)
            val b = (0xCC and 0xFE) or bitAt(baseBit + 2)
            val x = step / h
            val y = step % h
            rgbPixels[y * w + x] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }
        assertThat(ImageMetadataStripper.detectStealthWatermark(rgbPixels, w, h))
            .isEqualTo(ImageMetadataStripper.StealthKind.RGB)
        ImageMetadataStripper.scrubStealthPixelsInPlace(rgbPixels, w, h, ImageMetadataStripper.StealthKind.RGB)
        assertThat(ImageMetadataStripper.detectStealthWatermark(rgbPixels, w, h))
            .isEqualTo(ImageMetadataStripper.StealthKind.NONE)

        // JPEG EXIF/COM 与 WebP EXIF/XMP 无损剥离
        fun jpegSegment(marker: Int, body: ByteArray): ByteArray {
            val len = body.size + 2
            return byteArrayOf(0xFF.toByte(), marker.toByte(), (len ushr 8).toByte(), len.toByte()) + body
        }
        val fakeJpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte()) +
            jpegSegment(0xE0, "JFIF\u0000".toByteArray()) +
            jpegSegment(0xE1, "Exif\u0000\u0000secret-exif-prompt".toByteArray()) +
            jpegSegment(0xFE, "artist:secret-comment".toByteArray()) +
            jpegSegment(0xDA, byteArrayOf(1, 2, 3)) +
            byteArrayOf(0x11, 0x22, 0xFF.toByte(), 0xD9.toByte())
        val cleanJpeg = ImageMetadataStripper.stripJpegSegments(fakeJpeg)
        assertThat(String(cleanJpeg, Charsets.ISO_8859_1)).contains("JFIF")
        assertThat(String(cleanJpeg, Charsets.ISO_8859_1)).doesNotContain("secret")
        assertThat(cleanJpeg.takeLast(2)).containsExactly(0xFF.toByte(), 0xD9.toByte()).inOrder()

        fun riffChunk(fourCc: String, payload: ByteArray): ByteArray {
            val pad = if (payload.size % 2 == 1) byteArrayOf(0) else byteArrayOf()
            val sz = java.nio.ByteBuffer.allocate(4).order(java.nio.ByteOrder.LITTLE_ENDIAN).putInt(payload.size).array()
            return fourCc.toByteArray(Charsets.US_ASCII) + sz + payload + pad
        }
        val vp8x = ByteArray(10).also { it[0] = 0x0C } // EXIF + XMP flags set
        val vp8Data = byteArrayOf(1, 2, 3, 4)
        val exifData = "secret-webp-exif".toByteArray()
        val webpBody = riffChunk("VP8X", vp8x) + riffChunk("VP8 ", vp8Data) + riffChunk("EXIF", exifData)
        val rawWebp = "RIFF".toByteArray() +
            java.nio.ByteBuffer.allocate(4).order(java.nio.ByteOrder.LITTLE_ENDIAN).putInt(4 + webpBody.size).array() +
            "WEBP".toByteArray() + webpBody
        val cleanWebp = ImageMetadataStripper.stripWebpChunks(rawWebp)
        assertThat(String(cleanWebp, Charsets.ISO_8859_1)).doesNotContain("secret-webp-exif")
        assertThat(cleanWebp[20].toInt() and 0x0C).isEqualTo(0)

        assertThat(ImageMetadataStripper.neutralExportFileName("artist-foo-1girl_20261204-232015_01.png", "png"))
            .isEqualTo("PocketNAI_20261204-232015_01.png")
    }
}
