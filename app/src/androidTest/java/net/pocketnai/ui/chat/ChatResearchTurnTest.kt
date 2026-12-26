package net.pocketnai.ui.chat

import androidx.test.platform.app.InstrumentationRegistry
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.*
import net.pocketnai.domain.chat.*
import org.junit.Test
import java.io.File

/** Exercise the real ViewModel and Room archive with the existing search-only fixture. */
class ChatResearchTurnTest {
    @Test fun mixedCallsKeepTheirPositionsAndOnlyDiscoverUrlsForTheCurrentTurn() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val fixture = ChatAgentAcceptance(context, File(context.cacheDir, "unused"))
        val vm = fixture.viewModel
        val url = "https://example.org/character"
        fun read(id: String, link: String = url) = ToolCall(id, "read_webpage", """{"url":"$link"}""")
        fun search(id: String, query: String) = ToolCall(id, "web_search", """{"query":"$query"}""")
        fun send(calls: List<ToolCall>): List<ChatEntry> {
            var sent = false
            fixture.onReply = { _, tools ->
                check(tools.any { it.jsonObject["function"]?.jsonObject?.string("name") == "read_webpage" })
                if (sent) wireMessage("assistant", "完成") else buildJsonObject {
                    sent = true
                    put("role", "assistant")
                    put("tool_calls", buildJsonArray {
                        calls.forEach { call ->
                            add(buildJsonObject {
                                put("id", call.id)
                                put("type", "function")
                                put("function", buildJsonObject {
                                    put("name", call.name)
                                    put("arguments", call.arguments)
                                })
                            })
                        }
                    })
                }
            }
            instrumentation.runOnMainSync { vm.send("核对角色资料") }
            runBlocking { withTimeout(10_000) { vm.state.first { !it.busy } } }
            assertThat(vm.state.value.error).isNull()
            val entries = fixture.savedChat().entries.takeLastWhile { it.role != "user" }.filter { it.role == "tool" }
            assertThat(entries.map { it.wire.string("tool_call_id") }).containsExactlyElementsIn(calls.map { it.id }).inOrder()
            return entries
        }

        try {
            runBlocking { withTimeout(10_000) { vm.state.first { it.current != null } } }
            val first = send(listOf(
                read("before"), search("lookup", "Costume"), search("duplicate", "costume"),
                read("modified", "$url#guess"), read("exact"), read("again"),
            ))
            assertThat(first[0].notice).contains("仅允许读取本轮")
            assertThat(first[1].sources.single().url).isEqualTo(url)
            assertThat(first[2].notice).contains("重复检索")
            assertThat(first[3].notice).contains("仅允许读取本轮")
            assertThat(first[4].notice).isEqualTo("当前环境不支持读取网页正文")
            assertThat(first[5].notice).contains("重复读取")
            assertThat(first.flatMap { it.sources }).hasSize(1)
            assertThat(fixture.searches).isEqualTo(1)

            instrumentation.runOnMainSync {
                check(vm.saveSearchConfig(vm.searchConfig.value.copy(maxSearchesPerTurn = 6), ""))
            }
            val second = send(listOf(read("last-turn")) + (1..7).map { search("s$it", "keyword $it") })
            assertThat(second.first().notice).contains("仅允许读取本轮")
            assertThat(second.last().notice).contains("达到上限")
            assertThat(fixture.searches).isEqualTo(7)
        } finally {
            fixture.close()
        }
    }
}
