package net.pocketnai.domain.chat

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class ChatTextLayoutTest {
    @Test fun `常规及长篇助手回复默认不截断`() {
        val mediumLong = "这是一段较为详细的角色分析与剧情梳理。".repeat(220) // ~3960 字
        assertThat(mediumLong.length).isGreaterThan(3800)
        assertThat(ChatTextLayout.isLong(mediumLong)).isFalse()
        assertThat(ChatTextLayout.preview(mediumLong)).isEqualTo(mediumLong)

        val deepReply = (1..120).joinToString("\n\n") { "第 $it 节：角色关系、镜头调度与台词要点详细说明，确保完整输出不被打断。" }
        assertThat(deepReply.length).isGreaterThan(4500)
        assertThat(deepReply.length).isLessThan(ChatTextLayout.ASSISTANT_COLLAPSE_CHARS)
        assertThat(ChatTextLayout.isLong(deepReply)).isFalse()
        assertThat(ChatTextLayout.preview(deepReply)).isEqualTo(deepReply)
    }

    @Test fun `极端超长回复在段落边界安全截断并闭合未关闭代码块`() {
        val prefix = "前文铺垫段落。\n\n".repeat(1000) // ~9000 字（低于 floor，强制落入超长代码块内）
        val codeBlock = "```kotlin\n" + (1..360).joinToString("\n") { "val item$it = \"line-$it\"" } + "\n```"
        val huge = prefix + codeBlock
        assertThat(ChatTextLayout.isLong(huge)).isTrue()

        val mdPreview = ChatTextLayout.preview(huge, closeCodeFence = true)
        assertThat(mdPreview.length).isLessThan(huge.length)
        assertThat(mdPreview.endsWith("```")).isTrue()

        val plainPreview = ChatTextLayout.preview(huge, closeCodeFence = false)
        assertThat(plainPreview.endsWith("```")).isFalse()
    }

    @Test fun `用户消息气泡采用独立阈值避免长粘贴撑爆列表`() {
        val normalUserPrompt = "帮我梳理一下主角的成长弧光。".repeat(200) // ~2800 字
        assertThat(ChatTextLayout.isLong(normalUserPrompt, ChatTextLayout.USER_COLLAPSE_CHARS)).isFalse()

        val pastedChapter = (1..160).joinToString("\n\n") { "第 $it 段：这是用户直接粘贴进对话框的小说原文与设定参考。" }
        assertThat(ChatTextLayout.isLong(pastedChapter, ChatTextLayout.USER_COLLAPSE_CHARS)).isTrue()
        val userPreview = ChatTextLayout.preview(
            pastedChapter,
            collapseChars = ChatTextLayout.USER_COLLAPSE_CHARS,
            previewChars = ChatTextLayout.USER_PREVIEW_CHARS,
            closeCodeFence = false,
        )
        assertThat(userPreview.length).isAtMost(ChatTextLayout.USER_PREVIEW_CHARS)
        assertThat(userPreview.length).isGreaterThan(1500)
    }
}
