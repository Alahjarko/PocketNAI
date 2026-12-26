package net.pocketnai.domain.chat

import com.google.common.truth.Truth.assertThat
import net.pocketnai.ui.chat.decodeMarkdownBytes
import org.junit.Test
import java.nio.charset.Charset

class ChatSkillImportTest {
    @Test fun `解析带 YAML frontmatter 与 BOM 的外部 SKILL md`() {
        val raw = "\uFEFF---\r\nname: \"赛博雨夜光影\"\r\ndescription: >\r\n  当用户需要赛博朋克雨夜、霓虹反射\r\n  或冷暖对比光效时自动调用\r\n---\r\n\r\n# 赛博雨夜精修指南\r\n\r\n1. 先固定角色基础标签。\r\n2. 补充 wet reflections 与 neon rim lighting。\r\n"
        val parsed = ChatSkillTool.parseImportedMarkdown(raw, "SKILL.md")
        assertThat(parsed.name).isEqualTo("赛博雨夜光影")
        assertThat(parsed.description).isEqualTo("当用户需要赛博朋克雨夜、霓虹反射 或冷暖对比光效时自动调用")
        assertThat(parsed.body).startsWith("# 赛博雨夜精修指南")
        assertThat(parsed.body).doesNotContain("description:")
    }

    @Test fun `无 frontmatter 时从标题、正文首段与文件名自动补全`() {
        val withHeading = "# 水彩手绘质感\n\n营造通透边缘与纸纹留白的插画提示词规范。\n\n- 使用 watercolor medium"
        val p1 = ChatSkillTool.parseImportedMarkdown(withHeading, "SKILL.md")
        assertThat(p1.name).isEqualTo("水彩手绘质感")
        assertThat(p1.description).isEqualTo("营造通透边缘与纸纹留白的插画提示词规范。")
        assertThat(p1.body).isEqualTo(withHeading)

        val plainNote = "优先保留角色发色与瞳色锚点，避免多余背景词干扰。"
        val p2 = ChatSkillTool.parseImportedMarkdown(plainNote, "oc-character-lock.md")
        assertThat(p2.name).isEqualTo("oc-character-lock")
        assertThat(p2.description).isEqualTo(plainNote)
        assertThat(p2.body).isEqualTo(plainNote)
    }

    @Test fun `字节解码兼容 UTF-8、UTF-16、GB18030 并拒绝二进制文件`() {
        val sample = "# 技能标题\n中文正文内容"
        assertThat(decodeMarkdownBytes(sample.toByteArray(Charsets.UTF_8))).isEqualTo(sample)

        val utf16Le = byteArrayOf(0xFF.toByte(), 0xFE.toByte()) + sample.toByteArray(Charsets.UTF_16LE)
        assertThat(decodeMarkdownBytes(utf16Le)).isEqualTo(sample)

        val utf16Be = byteArrayOf(0xFE.toByte(), 0xFF.toByte()) + sample.toByteArray(Charsets.UTF_16BE)
        assertThat(decodeMarkdownBytes(utf16Be)).isEqualTo(sample)

        val gbBytes = sample.toByteArray(Charset.forName("GB18030"))
        assertThat(decodeMarkdownBytes(gbBytes)).isEqualTo(sample)

        val pngHeader = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0x00, 0x00, 0x00, 0x0D)
        assertThat(decodeMarkdownBytes(pngHeader)).isNull()
    }
}
