package net.pocketnai.ui.chat

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class ChatMarkdownTextTest {
    @Test fun `横线分隔符被正确识别而不会当成纯文本原样输出`() {
        assertThat(isStandaloneHorizontalRule("---")).isTrue()
        assertThat(isStandaloneHorizontalRule("  ---  ")).isTrue()
        assertThat(isStandaloneHorizontalRule("- - -")).isTrue()
        assertThat(isStandaloneHorizontalRule("***")).isTrue()
        assertThat(isStandaloneHorizontalRule("___")).isTrue()

        assertThat(isStandaloneHorizontalRule("--")).isFalse()
        assertThat(isStandaloneHorizontalRule("- 列表项")).isFalse()
        assertThat(isStandaloneHorizontalRule("标题\n---")).isFalse()
        assertThat(isStandaloneHorizontalRule("中文——破折号")).isFalse()

        assertThat(needsMarkdownFormatting("---")).isTrue()
        assertThat(needsMarkdownFormatting("标题\n---")).isTrue()
        assertThat(needsMarkdownFormatting("标题\n===")).isTrue()
        assertThat(needsMarkdownFormatting("- 列表项")).isTrue()
        assertThat(needsMarkdownFormatting("二、此时间线下的随便观「全员定位图」")).isFalse()
    }

    @Test fun `阅读器分页拆分超长表格时保留表头`() {
        val header = "| 角色 | 定位 | 关键特征 |\n| --- | --- | --- |"
        val rows = (1..60).joinToString("\n") { "| 角色$it | 核心定位描述$it | 外观与剧情关键词说明信息 $it |" }
        val table = "$header\n$rows"
        assertThat(table.length).isGreaterThan(1400)

        val pages = markdownReaderPages(table)
        assertThat(pages.size).isGreaterThan(1)
        pages.forEach { page ->
            assertThat(page).startsWith(header)
        }
    }
}
