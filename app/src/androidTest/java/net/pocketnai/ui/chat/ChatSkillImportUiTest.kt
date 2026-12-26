package net.pocketnai.ui.chat

import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.core.app.ActivityOptionsCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.google.common.truth.Truth.assertThat
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class ChatSkillImportUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun externalMarkdownSkillImportWorksAndRejectsBinaryFiles() {
        val dir = File(compose.activity.cacheDir, "skill-import-test-${UUID.randomUUID()}").apply { mkdirs() }
        val dummyImg = File(dir, "dummy.png").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val validMd = File(dir, "external-cinematic.md").apply {
            writeText(
                """
                ---
                name: 电影感逆光
                description: 需要强烈轮廓光与空气透视时调用
                ---

                # 电影感逆光指南

                1. 先锁定主体站位与光源方向。
                2. 加入 rim lighting 与 volumetric light。
                """.trimIndent(),
                Charsets.UTF_8,
            )
        }
        val binaryFile = File(dir, "broken.png").apply {
            writeBytes(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0x00, 0x00, 0x00, 0x0D))
        }

        val fixture = ChatAgentAcceptance(compose.activity, dummyImg)
        val launchedMimeInputs = mutableListOf<List<String>>()
        var nextUri: Uri? = Uri.fromFile(validMd)

        val fakeOwner = object : ActivityResultRegistryOwner {
            override val activityResultRegistry = object : ActivityResultRegistry() {
                override fun <I, O> onLaunch(
                    requestCode: Int,
                    contract: ActivityResultContract<I, O>,
                    input: I,
                    options: ActivityOptionsCompat?,
                ) {
                    if (input is Array<*>) {
                        launchedMimeInputs += input.filterIsInstance<String>()
                    }
                    @Suppress("UNCHECKED_CAST")
                    dispatchResult(requestCode, nextUri as O)
                }
            }
        }

        var showEditor by mutableStateOf(true)
        var showSheet by mutableStateOf(false)
        try {
            compose.setContent {
                CompositionLocalProvider(LocalActivityResultRegistryOwner provides fakeOwner) {
                    MaterialTheme {
                        if (showEditor) {
                            ChatSkillEditorSheet(
                                viewModel = fixture.viewModel,
                                initial = SkillDraft(),
                                onDismiss = { showEditor = false },
                            )
                        }
                        if (showSheet) {
                            ChatSkillsSheet(
                                viewModel = fixture.viewModel,
                                onDismiss = { showSheet = false },
                            )
                        }
                    }
                }
            }

            // 1. Inside editor: tap 导入 .md -> must use */* MIME, auto-fill name/desc/body, and enable 保存技能
            compose.onNodeWithTag("chat-skill-import").performScrollTo().performClick()
            compose.waitUntil(5000) {
                compose.onAllNodesWithTag("chat-skill-import-status").fetchSemanticsNodes().isNotEmpty()
            }
            assertThat(launchedMimeInputs.last()).contains("*/*")
            compose.onNodeWithTag("chat-skill-name").assertTextContains("电影感逆光")
            compose.onNodeWithTag("chat-skill-desc").assertTextContains("需要强烈轮廓光与空气透视时调用")
            compose.onNodeWithTag("chat-skill-body").assertTextContains("rim lighting", substring = true)

            // 2. Binary file selected by mistake must fail cleanly with readable error instead of corrupting text
            nextUri = Uri.fromFile(binaryFile)
            compose.onNodeWithTag("chat-skill-import").performScrollTo().performClick()
            compose.waitUntil(5000) {
                compose.onAllNodesWithTag("chat-skill-import-error").fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithTag("chat-skill-import-error").assertTextContains("不是可读的 Markdown", substring = true)

            // 3. Valid save persists the imported skill
            compose.onNodeWithText("保存技能").assertIsEnabled().performClick()
            compose.waitUntil(5000) {
                fixture.viewModel.state.value.skills.any { it.name == "电影感逆光" }
            }
            val saved = fixture.viewModel.state.value.skills.first { it.name == "电影感逆光" }
            assertThat(saved.description).isEqualTo("需要强烈轮廓光与空气透视时调用")
            assertThat(fixture.viewModel.skillBody(saved.id)).contains("volumetric light")

            // 4. Direct quick-import button from ChatSkillsSheet opens pre-filled editor ready to save
            val quickMd = File(dir, "rainy_alley_notes.md").apply {
                writeText("直接写提示词要点：雨夜反光、湿润石板路与冷暖对比。", Charsets.UTF_8)
            }
            nextUri = Uri.fromFile(quickMd)
            compose.runOnUiThread { showSheet = true }
            compose.waitUntil(5000) {
                compose.onAllNodesWithTag("chat-skills-quick-import").fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithTag("chat-skills-quick-import").performClick()
            compose.waitUntil(5000) {
                compose.onAllNodesWithTag("chat-skill-name").fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithTag("chat-skill-name").assertTextContains("rainy_alley_notes")
            compose.onNodeWithTag("chat-skill-desc").assertTextContains("直接写提示词要点", substring = true)
            compose.onNodeWithText("保存技能").assertIsEnabled().performClick()
            compose.waitUntil(5000) {
                fixture.viewModel.state.value.skills.any { it.name == "rainy_alley_notes" }
            }
            // Cleanup custom test skills from shared app filesDir
            fixture.viewModel.state.value.skills
                .filter { !it.builtIn && it.name in setOf("电影感逆光", "rainy_alley_notes") }
                .forEach { fixture.viewModel.resetOrDeleteSkill(it.id) }
        } finally {
            dir.deleteRecursively()
        }
    }
}
