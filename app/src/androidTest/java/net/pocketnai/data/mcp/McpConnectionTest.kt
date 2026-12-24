package net.pocketnai.data.mcp

import net.pocketnai.domain.chat.ChatToolPermission
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import kotlinx.coroutines.runBlocking
import net.pocketnai.PocketNaiApplication
import net.pocketnai.ui.LocalAppContainer
import net.pocketnai.ui.settings.LocalMcpScreen
import org.junit.Rule
import org.junit.Test

class McpConnectionTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun openingIsExplicitAndForegroundServiceRepairsLostListener() {
        val app = compose.activity.application as PocketNaiApplication
        val manager = app.localMcpManager
        check(!manager.state.value.running && !manager.state.value.starting)
        compose.setContent {
            CompositionLocalProvider(LocalAppContainer provides app.container) {
                MaterialTheme { LocalMcpScreen(manager) {} }
            }
        }
        compose.onNodeWithText("未开启").assertIsDisplayed()
        compose.onNodeWithText("每次确认").assertIsSelected()
        compose.onNodeWithText("完全自动").performClick().assertIsSelected()
        check(!manager.state.value.running && manager.state.value.permission == ChatToolPermission.ASK)
        compose.onNodeWithText("每次确认").performClick()
        val toggle = compose.onNodeWithTag("local-mcp-toggle")
        try {
            toggle.performClick()
            compose.waitUntil(6_000) { manager.state.value.running }
            compose.onNodeWithText("已开启 · 等待本机助手连接").assertIsDisplayed()
            check(manager.state.value.permission == ChatToolPermission.ASK)
            val initial = checkNotNull(manager.server)
            initial.stop()
            // Do not trigger a check from the test. The foreground service must recover on its own.
            compose.waitUntil(16_000) { manager.server !== initial && manager.server?.isAlive == true }
            check(runBlocking { manager.server?.reachable() } == true)
            check(!manager.state.value.receivedRequest)
            toggle.performClick()
            compose.waitUntil(6_000) { !manager.state.value.stopping && manager.server == null }
            compose.onNodeWithText("未开启").assertIsDisplayed()
        } finally {
            compose.runOnUiThread { manager.stop() }
        }
    }
}
