package net.pocketnai.data.mcp

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.runBlocking
import net.pocketnai.PocketNaiApplication
import net.pocketnai.domain.agent.ComicAccessLevel
import net.pocketnai.domain.chat.ChatToolPermission
import net.pocketnai.ui.LocalAppContainer
import net.pocketnai.ui.settings.ComicAccessSelector
import net.pocketnai.ui.settings.LocalMcpScreen
import org.junit.Rule
import org.junit.Test

class McpConnectionTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun unifiedThreeTierComicAccessSelectorWorksOnNarrowScreens() {
        val level = mutableStateOf(ComicAccessLevel.NONE)
        compose.setContent {
            MaterialTheme {
                Box(Modifier.width(260.dp)) { ComicAccessSelector(level = level.value, onSelect = { level.value = it }) }
            }
        }
        compose.onNodeWithText("不共享").assertIsSelected()
        compose.onNodeWithText("只读").assertIsDisplayed().performClick().assertIsSelected()
        check(level.value == ComicAccessLevel.READ)
        compose.onNodeWithText("可编辑").assertIsDisplayed().performClick().assertIsSelected()
        check(level.value == ComicAccessLevel.EDIT)
        compose.onNodeWithText("不共享").performClick().assertIsSelected()
        check(level.value == ComicAccessLevel.NONE)
    }

    @Test fun preStartLivePermissionsSwitchesAndForegroundServiceRepair() {
        val app = compose.activity.application as PocketNaiApplication
        val manager = app.localMcpManager
        check(!manager.state.value.running && !manager.state.value.starting)
        val initialVision = manager.state.value.visionReviewEnabled
        val initialKeep = manager.state.value.keepRunningOnScreenOff
        val initialPerm = manager.state.value.permission
        compose.runOnUiThread {
            manager.setPermission(ChatToolPermission.ASK)
            manager.setVisionReviewEnabled(true)
            manager.setKeepRunningOnScreenOff(false)
        }
        compose.setContent {
            CompositionLocalProvider(LocalAppContainer provides app.container) {
                MaterialTheme { LocalMcpScreen(manager, onBack = {}) }
            }
        }
        compose.onNodeWithText("未开启", substring = true).assertIsDisplayed()
        compose.onNodeWithTag("mcp-perm-ask").assertIsSelected()
        compose.onNodeWithTag("mcp-perm-full").performClick().assertIsSelected()
        check(!manager.state.value.running && manager.state.value.permission == ChatToolPermission.FULL)
        compose.onNodeWithTag("mcp-perm-ask").performClick().assertIsSelected()

        // Pre-start toggles persist and reflect immediately
        compose.onNodeWithTag("mcp-vision-switch").performClick()
        check(!manager.state.value.visionReviewEnabled)
        compose.onNodeWithTag("mcp-vision-switch").performClick()
        check(manager.state.value.visionReviewEnabled)

        compose.onNodeWithTag("mcp-keep-screen-off-switch").performClick()
        check(manager.state.value.keepRunningOnScreenOff)
        compose.onNodeWithTag("mcp-keep-screen-off-switch").performClick()
        check(!manager.state.value.keepRunningOnScreenOff)
        compose.onNodeWithTag("local-mcp-page").performScrollToNode(hasTestTag("mcp-copy-guide"))
        compose.onNodeWithTag("mcp-copy-guide").performScrollTo().assertIsDisplayed().performClick()
        compose.onNodeWithText("已复制助手使用指引").assertIsDisplayed()

        compose.onNodeWithTag("local-mcp-page").performScrollToNode(hasTestTag("local-mcp-toggle"))
        val toggle = compose.onNodeWithTag("local-mcp-toggle")
        try {
            toggle.performScrollTo().performClick()
            compose.waitUntil(6_000) { manager.state.value.running }
            compose.onNodeWithText("已开启 · 等待本机助手连接").assertIsDisplayed()
            check(manager.state.value.permission == ChatToolPermission.ASK)

            // Live permission switching while running works without restarting
            compose.onNodeWithTag("mcp-perm-single_image").performScrollTo().performClick().assertIsSelected()
            check(manager.state.value.running && manager.state.value.permission == ChatToolPermission.SINGLE_IMAGE)
            compose.onNodeWithTag("mcp-perm-ask").performClick().assertIsSelected()
            check(manager.state.value.permission == ChatToolPermission.ASK)

            val initial = checkNotNull(manager.server)
            initial.stop()
            // Do not trigger a check from the test. The foreground service must recover on its own.
            compose.waitUntil(16_000) { manager.server !== initial && manager.server?.isAlive == true }
            check(runBlocking { manager.server?.reachable() } == true)
            check(!manager.state.value.receivedRequest)

            toggle.performScrollTo().performClick()
            compose.waitUntil(6_000) { !manager.state.value.stopping && manager.server == null }
            compose.onNodeWithText("未开启", substring = true).assertIsDisplayed()
        } finally {
            compose.runOnUiThread {
                manager.stop()
                manager.setPermission(initialPerm)
                manager.setVisionReviewEnabled(initialVision)
                manager.setKeepRunningOnScreenOff(initialKeep)
            }
        }
    }
}
