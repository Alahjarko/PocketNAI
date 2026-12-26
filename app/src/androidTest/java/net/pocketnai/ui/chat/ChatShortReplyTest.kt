package net.pocketnai.ui.chat

import androidx.activity.ComponentActivity
import android.graphics.Bitmap
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.clickable
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import androidx.navigation.compose.*
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.common.truth.Truth.assertThat
import net.pocketnai.domain.chat.ChatEntry
import net.pocketnai.domain.chat.ChatImage
import net.pocketnai.domain.chat.wireMessage
import net.pocketnai.ui.PocketNaiPageFrame
import net.pocketnai.ui.motion.*
import coil.compose.AsyncImage
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class ChatShortReplyTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    @Test fun comicEchoNeverAppearsInStreamOrSavedReply() {
        val snapshot = """漫画页历史快照（修改前重新读取）：[{"book_id":"abc","page":14,"review":"previous_preview","letters":[]}]"""
        var text by mutableStateOf("已读取。\n" + snapshot.take(45))
        var streaming by mutableStateOf(true)
        compose.mainClock.autoAdvance = false
        compose.setContent {
            MaterialTheme {
                ChatMessageBubble(ChatEntry("reply", wireMessage("assistant", text)),
                    { File(it) }, { _, _ -> }, streaming = streaming)
            }
        }
        compose.mainClock.advanceTimeBy(500)
        compose.onNodeWithText("已读取。", substring = true).assertExists()
        compose.onNodeWithText("漫画页历史快照", substring = true).assertDoesNotExist()
        compose.onNodeWithText("book_id", substring = true).assertDoesNotExist()
        compose.runOnIdle { text = "$snapshot\n第 14 页已校对。"; streaming = false }
        compose.mainClock.advanceTimeBy(500)
        compose.onNodeWithText("第 14 页已校对。", substring = true).assertExists()
        compose.onNodeWithText("previous_preview", substring = true).assertDoesNotExist()
    }

    @Test fun 聊天图文及键盘往返保持输入区稳定() {
        val text = (1..12).joinToString("\n\n") { "$it. 角色、服装、场景与光线的要点" }
        var replyText by mutableStateOf(text)
        var streaming by mutableStateOf(false)
        var jumpVisible by mutableStateOf(false)
        var agent by mutableStateOf<ChatAgentAcceptance?>(null)
        var agentSettings by mutableStateOf(false)
        var disconnectOpen by mutableStateOf(false)
        var disconnectAllowed by mutableStateOf(true)
        var disconnectCount = 0
        var agentFontScale by mutableFloatStateOf(1f)
        val file = File(compose.activity.cacheDir, "chat-motion-${UUID.randomUUID()}.png")
        Bitmap.createBitmap(400, 1000, Bitmap.Config.ARGB_8888).let { bitmap ->
            bitmap.eraseColor(android.graphics.Color.BLUE)
            file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }; bitmap.recycle()
        }
        var imeBottom by mutableIntStateOf(0)
        var systemIme by mutableStateOf(false)
        var openedImage = ""
        var openedOrder = emptyList<String>()
        var selectedImage = ""
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        fun shell(command: String) = instrumentation.uiAutomation.executeShellCommand(command).use { descriptor ->
            android.os.ParcelFileDescriptor.AutoCloseInputStream(descriptor).use { it.readBytes().toString(Charsets.UTF_8).trim() }
        }
        val previousIme = shell("settings get secure default_input_method")
        val helperIme = "net.pocketnai.test/net.pocketnai.ui.chat.ChatInsetTestIme"
        lateinit var motion: ImageMotionState
        lateinit var list: androidx.compose.foundation.lazy.LazyListState
        compose.mainClock.autoAdvance = false
        try {
            compose.runOnUiThread {
                // The generic test Activity must match MainActivity's manifest IME policy.
                compose.activity.window.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
            }
            compose.setContent {
                MaterialTheme {
                    if (disconnectOpen) net.pocketnai.ui.connect.AccountDisconnectConfirmation(
                        "断开连接？", "仅离线测试账号，不访问用户凭据", "确认断开",
                        onConfirm = { if (disconnectAllowed) { disconnectCount++; true } else false },
                        onDismiss = { disconnectOpen = false },
                    )
                    ImageMotionRoot {
                        if (agent != null) {
                            CompositionLocalProvider(androidx.compose.ui.platform.LocalDensity provides androidx.compose.ui.unit.Density(
                                androidx.compose.ui.platform.LocalDensity.current.density, agentFontScale)) {
                                if (agentSettings) ChatSettingsScreen(agent!!.viewModel) { agentSettings = false }
                                else ChatScreen(agent!!.viewModel, { agent!!.image }, { _, _ -> })
                            }
                            return@ImageMotionRoot
                        }
                        motion = LocalImageMotion.current!!
                        val nav = rememberNavController()
                        NavHost(nav, "chat", enterTransition = { imagePageEnter() }, exitTransition = { imagePageExit() }) {
                            composable("chat") {
                                ImageMotionRoute(this, "chat") {
                                    PocketNaiPageFrame(nav, "chat", true, false,
                                        keyboardInsets = if (systemIme) WindowInsets.ime else WindowInsets(bottom = imeBottom)) {
                                        ChatPageLayout(header = { Text("对话", Modifier.height(64.dp).padding(16.dp)) }, messages = {
                                            list = rememberLazyListState()
                                            LazyColumn(state = list, modifier = Modifier.fillMaxSize()) {
                                                item { ChatMessageBubble(ChatEntry("short", wireMessage("assistant", replyText)), { file }, { _, _ -> }, streaming = streaming) }
                                                item { ChatMessageBubble(ChatEntry("image", wireMessage("tool", ""), images = listOf(
                                                    ChatImage("first", file.path, 400, 1000),
                                                    ChatImage("removed", "${file.path}.missing", 400, 1000),
                                                    ChatImage("sample", file.path, 400, 1000),
                                                    ChatImage("last", file.path, 400, 1000))), { File(it) }, { id, order ->
                                                    openedImage = id; openedOrder = order
                                                    motion.open("chat", id); nav.navigate("detail")
                                                }) }
                                            }
                                        }, floating = {
                                            ChatJumpToLatest(jumpVisible) { jumpVisible = false }
                                        }, composer = {
                                            var input by remember { mutableStateOf(androidx.compose.ui.text.input.TextFieldValue("")) }
                                            ChatComposer(input, { input = it }, "绘伴", false, false, false, false, {}, {}, modifier = Modifier.testTag("composer"))
                                        })
                                    }
                                }
                            }
                            composable("detail") {
                                ImageMotionRoute(this, "chat") {
                                    var selected by remember { mutableStateOf(openedImage) }
                                    val pager = net.pocketnai.ui.detail.rememberDetailPager(openedImage, openedOrder,
                                        openedOrder, selected) { selected = it; selectedImage = it }
                                    Column {
                                        Text("返回", Modifier.clickable {
                                            motion.prepareReturn(openedOrder[pager.currentPage])
                                            motion.returnToSource(); nav.popBackStack()
                                        }.padding(24.dp))
                                        androidx.compose.foundation.pager.HorizontalPager(pager, key = { openedOrder[it] },
                                            modifier = Modifier.fillMaxSize().testTag("chat-detail-pager")) { page ->
                                            AsyncImage(sharedImageRequest(file), "大图-${openedOrder[page]}",
                                                modifier = Modifier.fillMaxWidth().aspectRatio(0.4f)
                                                    .then(if (page == pager.currentPage) Modifier.sharedImage(openedOrder[page]) else Modifier))
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
            compose.mainClock.advanceTimeBy(500)
            compose.mainClock.autoAdvance = true
            compose.runOnUiThread { disconnectOpen = true }
            compose.onNodeWithText("取消").performClick()
            compose.waitForIdle()
            compose.onNodeWithText("确认断开").assertDoesNotExist()
            assertThat(disconnectCount).isEqualTo(0)
            compose.runOnUiThread { disconnectOpen = true; disconnectAllowed = false }
            compose.onNodeWithText("确认断开").performClick()
            compose.onNodeWithText("确认断开").assertIsNotEnabled()
            assertThat(disconnectCount).isEqualTo(0)
            compose.onNodeWithText("取消").performClick()
            compose.waitForIdle()
            compose.onNodeWithText("确认断开").assertDoesNotExist()
            compose.runOnUiThread { disconnectOpen = true; disconnectAllowed = true }
            compose.onNodeWithText("确认断开").assertIsEnabled().performClick()
            compose.waitForIdle()
            assertThat(disconnectCount).isEqualTo(1)
            compose.mainClock.autoAdvance = false
            compose.waitUntil(5000) { compose.onAllNodesWithText("角色、服装、场景与光线的要点").fetchSemanticsNodes().size == 12 }
            compose.onAllNodesWithTag("chat-read-full").assertCountEquals(0)
            val baseline = compose.onNodeWithTag("composer").fetchSemanticsNode().boundsInRoot.bottom
            val viewport = compose.onNodeWithTag("chat-message-viewport").fetchSemanticsNode().boundsInRoot
            compose.runOnUiThread { jumpVisible = true }
            compose.mainClock.advanceTimeBy(200)
            compose.onNodeWithContentDescription("回到最新").assertIsDisplayed()
            assertThat(compose.onNodeWithTag("chat-message-viewport").fetchSemanticsNode().boundsInRoot).isEqualTo(viewport)
            assertThat(compose.onNodeWithTag("composer").fetchSemanticsNode().boundsInRoot.bottom).isEqualTo(baseline)
            compose.onNodeWithContentDescription("回到最新").performClick()
            compose.mainClock.advanceTimeBy(200)
            compose.onNodeWithTag("chat-follow-latest").assertDoesNotExist()
            val barHeight = compose.onNodeWithTag("bottom-navigation").fetchSemanticsNode().boundsInRoot.height
            val peak = barHeight.toInt() + 240
            // Insets advance frame by frame, including the final keyboard/bar handoff.
            val heights = (0..peak step 16).toList() + peak + (peak downTo 0 step 16).toList() + 0
            heights.forEach { height ->
                compose.runOnUiThread { imeBottom = height }
                compose.mainClock.advanceTimeBy(32)
                val bottom = compose.onNodeWithTag("composer").fetchSemanticsNode().boundsInRoot.bottom
                assertThat(bottom).isWithin(2f).of(baseline - (height - barHeight).coerceAtLeast(0f))
            }
            compose.runOnUiThread { streaming = true; replyText = "## 雨后计划\n\n这是**加粗" }
            compose.waitUntil(5000) {
                compose.mainClock.advanceTimeBy(32)
                compose.onAllNodesWithText("这是加粗").fetchSemanticsNodes().isNotEmpty()
            }
            compose.onAllNodesWithText("**", substring = true).assertCountEquals(0)
            compose.runOnUiThread { replyText += "文本**。\n\n---\n\n```kotlin\nval n = 2\n```" }
            compose.waitUntil(5000) {
                compose.mainClock.advanceTimeBy(32)
                compose.onAllNodesWithText("val n = 2", substring = true).fetchSemanticsNodes().isNotEmpty()
            }
            compose.runOnUiThread { streaming = false }
            compose.mainClock.advanceTimeBy(100)
            compose.onNodeWithText("这是加粗文本。").assertExists()
            compose.onAllNodesWithText("---").assertCountEquals(0)
            val boldLayouts = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
            compose.onNodeWithText("这是加粗文本。").performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.GetTextLayoutResult) { it(boldLayouts) }
            assertThat(boldLayouts.single().layoutInput.text.spanStyles.any { it.item.fontWeight == androidx.compose.ui.text.font.FontWeight.Bold }).isTrue()
            // Replay real Compose layout/draw work locally; no provider or user history is used.
            val durations = java.util.Collections.synchronizedList(mutableListOf<Double>())
            val metricsThread = android.os.HandlerThread("markdown-frame-metrics").also { it.start() }
            val listener = android.view.Window.OnFrameMetricsAvailableListener { _, metrics, _ ->
                durations.add(metrics.getMetric(android.view.FrameMetrics.TOTAL_DURATION) / 1_000_000.0)
            }
            compose.runOnUiThread { compose.activity.window.addOnFrameMetricsAvailableListener(listener, android.os.Handler(metricsThread.looper)); streaming = true }
            repeat(40) { index ->
                compose.runOnUiThread { replyText += "\n\n### 段落 $index\n\n这是**画面要点**：服装、场景和光线保持一致。".repeat(3) }
                compose.mainClock.advanceTimeBy(48)
                compose.waitForIdle()
                android.os.SystemClock.sleep(35)
            }
            compose.runOnUiThread { compose.activity.window.removeOnFrameMetricsAvailableListener(listener); streaming = false }
            metricsThread.quitSafely(); metricsThread.join()
            compose.mainClock.advanceTimeBy(100)
            val frames = synchronized(durations) { durations.sorted() }
            assertThat(frames.size).isGreaterThan(10)
            // ~4.5k chars assistant reply must render completely inline without premature truncation.
            compose.onAllNodesWithTag("chat-read-full").assertCountEquals(0)
            compose.onAllNodesWithTag("chat-expand-inline").assertCountEquals(0)
            compose.onAllNodesWithText("段落 39", substring = true).assertCountEquals(3)
            // Extreme >16k replies offer both in-place expansion and full-screen reading.
            val extremeReply = (1..340).joinToString("\n\n") {
                "第 $it 段：这是用于验证极端超长回复原地展开与全屏阅读的完整内容，确保长篇设定和文档都能稳定排版且不丢字。"
            }
            assertThat(extremeReply.length).isGreaterThan(net.pocketnai.domain.chat.ChatTextLayout.ASSISTANT_COLLAPSE_CHARS)
            compose.runOnUiThread { replyText = extremeReply }
            compose.mainClock.autoAdvance = true
            compose.waitUntil(5000) {
                compose.onAllNodesWithTag("chat-expand-inline").fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithTag("chat-read-full").assertExists()
            compose.onAllNodesWithText("第 340 段", substring = true).assertCountEquals(0)
            compose.onNodeWithTag("chat-expand-inline").performScrollTo().performClick()
            compose.waitUntil(5000) {
                compose.onAllNodesWithText("第 340 段", substring = true).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithText("收起部分内容").assertExists()
            compose.mainClock.autoAdvance = false
            // Return to the image case in this same local conversation, without changing user data.
            compose.runOnUiThread { replyText = text }
            compose.runOnIdle { kotlinx.coroutines.runBlocking { list.scrollToItem(1) } }
            compose.mainClock.advanceTimeBy(500)
            // ScrollTo awaits a frame while locating a child inside the tall multi-image item.
            compose.mainClock.autoAdvance = true
            compose.onNodeWithTag("chat-image-sample").performScrollTo()
            compose.mainClock.autoAdvance = false
            compose.mainClock.advanceTimeBy(500)
            compose.waitUntil(5000) {
                compose.mainClock.advanceTimeBy(32)
                val imageBounds = compose.onNodeWithTag("chat-image-sample").fetchSemanticsNode().boundsInRoot
                val visible = compose.onRoot().captureToImage().asAndroidBitmap()
                val pixel = visible.getPixel(imageBounds.center.x.toInt(), imageBounds.center.y.toInt())
                android.graphics.Color.blue(pixel) - android.graphics.Color.red(pixel) > 200
            }
            val returnIndex = list.firstVisibleItemIndex
            val returnOffset = list.firstVisibleItemScrollOffset
            compose.onNodeWithTag("chat-image-sample").performClick()
            compose.mainClock.advanceTimeBy(500)
            assertThat(openedOrder).containsExactly("first", "sample", "last").inOrder()
            assertThat(selectedImage).isEqualTo("sample")
            compose.onNodeWithTag("chat-detail-pager").performTouchInput { swipeLeft() }
            compose.mainClock.advanceTimeBy(800)
            assertThat(selectedImage).isEqualTo("last")
            compose.onNodeWithTag("chat-detail-pager").performTouchInput { swipeRight() }
            compose.mainClock.advanceTimeBy(800)
            assertThat(selectedImage).isEqualTo("sample")
            compose.onNodeWithTag("chat-detail-pager").performTouchInput { swipeRight() }
            compose.mainClock.advanceTimeBy(800)
            assertThat(selectedImage).isEqualTo("first")
            compose.onNodeWithTag("chat-detail-pager").performTouchInput { swipeLeft() }
            compose.mainClock.advanceTimeBy(800)
            compose.onNodeWithText("返回").performClick()
            compose.mainClock.advanceTimeBy(280)
            val region = compose.onNodeWithTag("chat-composer-region").fetchSemanticsNode().boundsInRoot
            val frame = compose.onRoot().captureToImage().asAndroidBitmap()
            val imageAboveComposer = (region.top.toInt() + 2 until region.bottom.toInt() - 2 step 4).any { y ->
                (region.left.toInt() + 2 until region.right.toInt() - 2 step 4).any { x ->
                    val pixel = frame.getPixel(x.coerceIn(0, frame.width - 1), y.coerceIn(0, frame.height - 1))
                    android.graphics.Color.blue(pixel) - android.graphics.Color.red(pixel) > 60
                }
            }
            assertThat(imageAboveComposer).isFalse()
            compose.mainClock.advanceTimeBy(400)
            assertThat(motion.returning).isNull()
            assertThat(list.firstVisibleItemIndex).isEqualTo(returnIndex)
            assertThat(list.firstVisibleItemScrollOffset).isEqualTo(returnOffset)
            compose.onNodeWithTag("composer").assertIsDisplayed()
            compose.onNodeWithTag("bottom-navigation").assertIsDisplayed()
            // A real Android IME window complements the deterministic animation-frame check.
            shell("ime enable $helperIme"); shell("ime set $helperIme")
            compose.runOnUiThread { systemIme = true }
            compose.mainClock.autoAdvance = true
            compose.onNodeWithTag("chat-input").performClick()
            compose.waitUntil(10_000) {
                val ime = compose.activity.window.decorView.rootWindowInsets?.getInsets(android.view.WindowInsets.Type.ime())?.bottom ?: 0
                // Insets can arrive before Compose's corresponding measure pass on Redroid.
                ime > 200 && compose.onNodeWithTag("composer").fetchSemanticsNode().boundsInWindow.bottom <=
                    compose.activity.window.decorView.height - ime
            }
            val keyboardTop = compose.activity.window.decorView.height -
                compose.activity.window.decorView.rootWindowInsets.getInsets(android.view.WindowInsets.Type.ime()).bottom
            assertThat(compose.onNodeWithTag("composer").fetchSemanticsNode().boundsInWindow.bottom).isAtMost(keyboardTop.toFloat())
            compose.runOnUiThread {
                fun editor(view: android.view.View): android.view.View? {
                    if (view.javaClass.simpleName == "AndroidComposeView") return view
                    if (view is android.view.ViewGroup) for (index in 0 until view.childCount) editor(view.getChildAt(index))?.let { return it }
                    return null
                }
                val connection = editor(compose.activity.window.decorView)!!.onCreateInputConnection(android.view.inputmethod.EditorInfo())!!
                connection.setComposingText("xiang", 1)
                connection.setComposingText("xiangyao", 1)
                connection.commitText("想要", 1)
                connection.setSelection(0, 0)
                connection.commitText("再", 1)
            }
            compose.onNodeWithTag("chat-input").assertTextEquals("再想要")
            compose.onNodeWithTag("chat-input").performTextClearance()
            shell("input keyevent 4")
            compose.waitUntil(10_000) {
                (compose.activity.window.decorView.rootWindowInsets?.getInsets(android.view.WindowInsets.Type.ime())?.bottom ?: 0) == 0
            }
            assertThat(compose.onNodeWithTag("composer").fetchSemanticsNode().boundsInRoot.bottom).isWithin(2f).of(baseline)
            net.pocketnai.data.chat.verifyLlmProviderPersistence(compose.activity)
            compose.runOnUiThread { agent = ChatAgentAcceptance(compose.activity, file) }
            val fixture = agent!!
            fun startAgentConversation(text: String) {
                val previous = fixture.viewModel.state.value.current?.id
                compose.runOnUiThread { fixture.viewModel.newConversation() }
                compose.waitUntil(5000) { fixture.viewModel.state.value.current?.id != previous && !fixture.viewModel.state.value.switchingConversation }
                compose.runOnUiThread { fixture.viewModel.send(text) }
            }
            compose.waitUntil(5000) { fixture.viewModel.state.value.current != null }
            fixture.seedHeldDraft()
            compose.runOnUiThread { fixture.viewModel.selectConversation(fixture.draftId) }
            compose.waitUntil(5000) { fixture.viewModel.state.value.current?.id == fixture.draftId && !fixture.viewModel.state.value.switchingConversation }
            compose.onNodeWithTag("chat-input").assertTextContains("保持构图")
            compose.onNodeWithTag("chat-input").performTextReplacement("保持构图，柔化光线")
            compose.runOnUiThread { fixture.viewModel.newConversation() }
            compose.waitUntil(5000) { fixture.viewModel.state.value.current?.id != fixture.draftId && !fixture.viewModel.state.value.switchingConversation }
            compose.onNodeWithTag("chat-input").performTextReplacement("另一个创作草稿")
            compose.runOnUiThread { fixture.viewModel.selectConversation(fixture.draftId) }
            compose.waitUntil(5000) { fixture.viewModel.state.value.current?.id == fixture.draftId && !fixture.viewModel.state.value.switchingConversation }
            compose.onNodeWithTag("chat-input").assertTextContains("保持构图，柔化光线")
            assertThat(fixture.viewModel.state.value.draftAttachments.single().id).isEqualTo("held")
            fixture.verifyHeldDraft("保持构图，柔化光线")
            compose.runOnUiThread { fixture.viewModel.newConversation() }
            compose.waitUntil(5000) { fixture.viewModel.state.value.current?.id != fixture.draftId && !fixture.viewModel.state.value.switchingConversation }
            compose.runOnUiThread { fixture.proposeOnly = true }
            compose.onNodeWithTag("chat-input").performTextReplacement("仅给出改词建议，不生成图片")
            compose.onNodeWithTag("chat-send").performClick()
            compose.waitUntil(10_000) { !fixture.viewModel.state.value.busy && fixture.viewModel.state.value.current?.entries?.any { it.promptEdit != null } == true }
            compose.waitUntil(5000) {
                (compose.activity.window.decorView.rootWindowInsets?.getInsets(android.view.WindowInsets.Type.ime())?.bottom ?: 0) == 0
            }
            compose.onNodeWithText("应用到生成面板").performScrollTo().performClick()
            assertThat(fixture.editedPrompt).isEqualTo("soft evening light")
            assertThat(fixture.generated).isEqualTo(0)
            compose.onNodeWithText("撤销应用").performScrollTo().performClick()
            assertThat(fixture.editedPrompt).isNull()
            compose.runOnUiThread { fixture.proposeOnly = false; fixture.proposeSkillMode = true; fixture.viewModel.newConversation() }
            compose.waitUntil(5000) { fixture.viewModel.state.value.current?.entries?.isEmpty() == true && !fixture.viewModel.state.value.switchingConversation }
            compose.onNodeWithTag("chat-input").performTextReplacement("把霓虹雨夜光影写成自定义技能")
            compose.onNodeWithTag("chat-send").performClick()
            compose.waitUntil(10_000) { !fixture.viewModel.state.value.busy && fixture.viewModel.state.value.current?.entries?.any { it.skillProposals.isNotEmpty() } == true }
            compose.waitUntil(5000) {
                (compose.activity.window.decorView.rootWindowInsets?.getInsets(android.view.WindowInsets.Type.ime())?.bottom ?: 0) == 0
            }
            assertThat(fixture.viewModel.state.value.skills.none { it.id == "neon-noir" }).isTrue()
            compose.onNodeWithTag("chat-skill-proposal-save-pin").performScrollTo().performClick()
            compose.waitUntil(5000) { fixture.viewModel.state.value.skills.any { it.id == "neon-noir" } && "neon-noir" in fixture.viewModel.state.value.pinnedSkillIds }
            assertThat(fixture.viewModel.skillBody("neon-noir")).contains("wet reflections")
            compose.onNodeWithTag("chat-skill-proposal-undo").performScrollTo().performClick()
            compose.waitUntil(5000) { fixture.viewModel.state.value.skills.none { it.id == "neon-noir" } && "neon-noir" !in fixture.viewModel.state.value.pinnedSkillIds }
            compose.runOnUiThread { fixture.proposeSkillMode = false; fixture.viewModel.newConversation() }
            compose.waitUntil(5000) { fixture.viewModel.state.value.current?.entries?.isEmpty() == true && !fixture.viewModel.state.value.switchingConversation }
            compose.onNodeWithContentDescription("历史对话").performClick()
            compose.onNodeWithTag("chat-new-conversation").assertIsDisplayed()
            compose.onNodeWithText("连接与人格").assertDoesNotExist()
            shell("input keyevent 4")
            compose.runOnUiThread { agentSettings = true }
            val originalProviderId = fixture.viewModel.providers.value.activeProviderId!!
            compose.onNodeWithText("添加提供商").performClick()
            compose.onNodeWithText("提供商名称").performTextInput("Offline second")
            compose.onNodeWithText("API Key").performTextInput("test-only-second-provider")
            compose.onNodeWithText("手动添加").performScrollTo().performClick()
            compose.onNodeWithText("模型 ID").performTextInput("offline-agent")
            compose.onNodeWithText("确定").assertIsDisplayed()
            compose.onNodeWithText("确定").performClick()
            compose.onNodeWithText("保存").assertIsDisplayed()
            compose.onNodeWithText("保存").performClick()
            assertThat(fixture.viewModel.providers.value.providers).hasSize(2)
            assertThat(fixture.viewModel.providers.value.activeProviderId).isEqualTo(originalProviderId)
            compose.onNodeWithContentDescription("返回设置").performClick()
            compose.onNodeWithTag("chat-model-picker").performClick()
            compose.onAllNodesWithText("offline-agent").onLast().performClick()
            assertThat(fixture.viewModel.providers.value.activeProviderId).isNotEqualTo(originalProviderId)
            assertThat(fixture.savedPermission()).isEqualTo(net.pocketnai.domain.chat.ChatToolPermission.SINGLE_IMAGE)
            compose.onNodeWithTag("chat-model-picker").performClick()
            compose.onAllNodesWithText("offline-agent").onFirst().performClick()
            assertThat(fixture.viewModel.providers.value.activeProviderId).isEqualTo(originalProviderId)
            compose.runOnUiThread { agentSettings = true }
            compose.onNodeWithText("联网搜索").performScrollTo().performClick()
            compose.onAllNodesWithText("DeepSeek", useUnmergedTree = true).onLast().performClick()
            compose.onNodeWithText("https://api.deepseek.com/v1").assertIsDisplayed()
            shell("input keyevent 4")
            compose.waitForIdle()
            compose.onNodeWithContentDescription("返回设置").performClick()
            compose.waitForIdle()
            compose.runOnUiThread { fixture.viewModel.send("请画三张风景分镜，先查资料") }
            compose.waitUntil(5000) { fixture.viewModel.state.value.pending != null }
            assertThat(fixture.generated).isEqualTo(0)
            assertThat(fixture.searches).isEqualTo(1)
            compose.onNodeWithTag("chat-confirm-image").performScrollTo().assertIsDisplayed()
            // Every row remains complete; its whole surface opens the correct parameters.
            for (index in 1..3) {
                compose.onNodeWithTag("chat-plan-image-$index").performScrollTo().assertIsDisplayed().performClick()
                compose.onNodeWithText("第 $index 张参数").assertIsDisplayed()
                compose.onNodeWithContentDescription("关闭全文").performClick()
            }
            compose.onNodeWithTag("chat-confirm-image").performScrollTo()
            val lastPlanRow = compose.onNodeWithTag("chat-plan-image-3").fetchSemanticsNode().boundsInRoot
            val confirm = compose.onNodeWithTag("chat-confirm-image").fetchSemanticsNode().boundsInRoot
            assertThat(lastPlanRow.bottom).isAtMost(confirm.top)
            assertThat(lastPlanRow.height).isGreaterThan(100f)
            compose.onNodeWithText("本次 3 张 · 合计预计 6 Anlas").assertIsDisplayed()
            compose.onNodeWithTag("chat-confirm-image").performClick()
            compose.waitUntil(15_000) { !fixture.viewModel.state.value.busy }
            assertThat(fixture.generated).isEqualTo(3)
            fixture.verifySaved(3)
            // A timeout on image two preserves image one and never sends image three.
            fixture.failOn = 5
            startAgentConversation("再规划三张分镜")
            compose.waitUntil(5000) { fixture.viewModel.state.value.pending != null }
            compose.onNodeWithTag("chat-confirm-image").performScrollTo().performClick()
            compose.waitUntil(15_000) { !fixture.viewModel.state.value.busy }
            assertThat(fixture.generated).isEqualTo(5)
            fixture.verifySaved(1)
            // Stopping while a request is in flight finishes that image, then stops the rest.
            fixture.failOn = -1; fixture.gate = kotlinx.coroutines.CompletableDeferred()
            startAgentConversation("准备下一组三张")
            compose.waitUntil(5000) { fixture.viewModel.state.value.pending != null }
            compose.onNodeWithTag("chat-confirm-image").performScrollTo().performClick()
            compose.waitUntil(5000) { fixture.viewModel.state.value.generating }
            compose.onNodeWithTag("chat-stop").assertIsEnabled().performClick()
            fixture.gate!!.complete(Unit)
            compose.waitUntil(10_000) { !fixture.viewModel.state.value.busy }
            assertThat(fixture.generated).isEqualTo(6)
            fixture.verifySaved(1)
            // The saved FULL mode is exercised through the real settings UI and ViewModel.
            compose.runOnUiThread { agentSettings = true }
            compose.onNodeWithText("人格与工具权限").performScrollTo().performClick()
            compose.onNodeWithText("全自动").performScrollTo().performClick()
            compose.onNodeWithText("保存").performClick()
            assertThat(fixture.savedPermission()).isEqualTo(net.pocketnai.domain.chat.ChatToolPermission.FULL)
            compose.onNodeWithContentDescription("返回设置").performClick()
            fixture.gate = null
            startAgentConversation("直接完成三张分镜")
            compose.waitUntil(15_000) {
                assertThat(fixture.viewModel.state.value.pending).isNull()
                !fixture.viewModel.state.value.busy
            }
            assertThat(fixture.generated).isEqualTo(9)
            fixture.verifySaved(3)
            compose.runOnUiThread {
                agentFontScale = 1.35f
                fixture.plannedCount = 12
                fixture.viewModel.saveConfig(fixture.viewModel.config.value.copy(toolPermission = net.pocketnai.domain.chat.ChatToolPermission.ASK), "")
            }
            startAgentConversation("规划十二张风景，先让我核对")
            compose.waitUntil(5000) { fixture.viewModel.state.value.pending != null }
            compose.onNodeWithTag("chat-plan-image-12").performScrollTo().assertIsDisplayed().performClick()
            compose.onNodeWithText("第 12 张参数").assertIsDisplayed()
            compose.onNodeWithContentDescription("关闭全文").performClick()
            compose.onNodeWithTag("chat-confirm-image").performScrollTo().assertIsDisplayed()
            assertThat(compose.onNodeWithTag("chat-plan-image-12").fetchSemanticsNode().boundsInRoot.bottom)
                .isAtMost(compose.onNodeWithTag("chat-confirm-image").fetchSemanticsNode().boundsInRoot.top)
            compose.runOnUiThread { fixture.viewModel.stop() }
            compose.waitUntil(5000) { !fixture.viewModel.state.value.busy }
            assertThat(fixture.generated).isEqualTo(9)
        } finally {
            val retiring = compose.runOnUiThread { agent.also { agent = null } }
            compose.waitForIdle()
            retiring?.close()
            shell("ime set $previousIme"); shell("ime disable $helperIme")
            file.delete()
        }
    }
}
