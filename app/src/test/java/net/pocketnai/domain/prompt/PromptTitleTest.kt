package net.pocketnai.domain.prompt

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class PromptTitleTest {
    @Test fun displayTitlePreservesFullPromptUpTo160CharsWithoutMidWord48CharCut() {
        val prompt = "masterpiece, best quality, 1girl, comic page, speech bubble, dramatic lighting, rain on window"
        val legacySaved = "masterpiece, best quality, 1girl, comic page, sp"
        val display = PromptTitle.displayTitle(prompt, legacySaved)
        assertThat(display).contains("speech bubble")
        assertThat(display.endsWith("sp")).isFalse()
    }

    @Test fun titleFromPromptAvoidsMidWordTruncationOnEnglishTags() {
        val prompt = "color manga page, four panels, crisp ink, text, speech bubble, night sky"
        val title = PromptTitle.titleFromPrompt(prompt)
        assertThat(title).isNotNull()
        assertThat(title).doesNotContain("speech bub")
        assertThat(title!!.length).isAtMost(PromptTitle.MAX_TITLE_CHARS)
    }

    @Test fun displayTitleFallsBackCleanlyWhenPromptEmpty() {
        assertThat(PromptTitle.displayTitle("", "  旧标题， ")).isEqualTo("旧标题")
        assertThat(PromptTitle.displayTitle("   ", "")).isEqualTo("生成图片")
    }
}
