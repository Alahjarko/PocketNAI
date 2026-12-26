package net.pocketnai.ui.chat

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import net.pocketnai.domain.chat.ChatSearchProvider
import net.pocketnai.domain.chat.ChatSearchTool
import net.pocketnai.ui.settings.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.TravelExplore

@Composable
internal fun ChatSearchSettingsDialog(viewModel: ChatViewModel, onDismiss: () -> Unit) {
    val stored by viewModel.searchConfig.collectAsStateWithLifecycle()
    val state by viewModel.state.collectAsStateWithLifecycle()
    var config by remember { mutableStateOf(stored) }
    var key by remember { mutableStateOf("") }
    var hasKey by remember { mutableStateOf(viewModel.hasSearchKey()) }
    var removing by remember { mutableStateOf<net.pocketnai.domain.chat.ChatSearchConfig?>(null) }
    val boundKey = hasKey && config.provider == stored.provider && config.baseUrl.trim().trimEnd('/') == stored.baseUrl.trim().trimEnd('/')
    SettingsEditorSheet("联网搜索", Icons.Default.TravelExplore, onDismiss, saveEnabled = !state.busy,
        onSave = {
            val saved = viewModel.saveSearchConfig(config, key)
            if (saved) key = ""
            saved
        }) {
        SettingsCard {
            Row(Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("启用联网搜索", Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
                net.pocketnai.ui.common.InfoButton("开启后，绘伴可按需联网检索（每次最多 10 条结果，单条消息可在下方选 6 / 12 / 20 次）并免费直连读取本轮搜到的词条网页正文（最多 6 页，不消耗搜索次数）。检索词发送至搜索服务，摘要与正文片段发送至当前 LLM；搜索密钥独立加密保存。\n\nTavily 免费版每月 1,000 点，每次 basic 检索固定 1 点（10 条结果不加价）。DeepSeek 使用其平台 API Key，中文资料全面，按搜索服务规则计费，不会自动使用聊天密钥。")
                Switch(config.enabled, { config = config.copy(enabled = it) }, modifier = Modifier.semantics { contentDescription = "启用联网搜索" })
            }
        }
        SettingsSection("搜索服务")
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ChatSearchProvider.entries.forEach { provider ->
                FilterChip(config.provider == provider, onClick = {
                    config = config.copy(provider = provider, baseUrl = provider.defaultUrl); key = ""
                }, label = { Text(provider.label) })
            }
        }
        SettingsCard {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(config.baseUrl, { config = config.copy(baseUrl = it) }, Modifier.fillMaxWidth(), label = { Text("搜索 API Base URL") }, singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri))
                OutlinedTextField(key, { key = it }, Modifier.fillMaxWidth(), label = { Text(if (boundKey) "替换搜索 API Key（留空保留）" else "${config.provider.label} API Key") }, singleLine = true,
                    visualTransformation = PasswordVisualTransformation(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password))
            }
        }
        SettingsSection("单条消息最多搜索次数")
        SettingsCard {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ChatSearchTool.SEARCH_LIMIT_PRESETS.forEach { limit ->
                        val selected = config.effectiveMaxSearches == limit
                        FilterChip(
                            selected = selected,
                            onClick = { config = config.copy(maxSearchesPerTurn = limit) },
                            label = {
                                Text(if (limit == ChatSearchTool.DEFAULT_MAX_SEARCHES) "${limit} 次（推荐）" else "${limit} 次")
                            },
                        )
                    }
                }
                Text(
                    "每次最多返回 10 条结果并支持并发多语种检索；读取已搜到的 Wiki/词条正文不扣搜索次数。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        if (config.provider == ChatSearchProvider.TAVILY) {
            SettingsCard {
                Row(Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text("防爬网页允许 Tavily Extract 兜底", style = MaterialTheme.typography.titleSmall)
                        Text(
                            if (config.allowTavilyExtractFallback) {
                                "已开启：仅在直连被 403/反爬拦截时改用 Tavily 提取（约每 5 页消耗 1 点数）"
                            } else {
                                "默认关闭：仅使用免费本地直连读页（0 点数，不额外消耗 Tavily 免费额度）"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(
                        checked = config.allowTavilyExtractFallback,
                        onCheckedChange = { config = config.copy(allowTavilyExtractFallback = it) },
                        modifier = Modifier.padding(start = 12.dp).semantics { contentDescription = "防爬网页允许 Tavily Extract 兜底" },
                    )
                }
            }
        }
        if (hasKey) TextButton(onClick = { removing = stored }, enabled = !state.busy) { Text("移除搜索密钥") }
        state.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
    }
    removing?.let { target ->
        net.pocketnai.ui.connect.AccountDisconnectConfirmation(
            title = "移除搜索密钥？",
            message = "将移除已保存的 ${target.provider.label} 搜索密钥。重新使用搜索需要再次填写；对话与图片历史不受影响。",
            confirmLabel = "确认移除",
            enabled = !state.busy,
            onConfirm = {
                if (viewModel.searchConfig.value != target) false
                else if (viewModel.clearSearchKey()) { hasKey = false; config = config.copy(enabled = false); true }
                else false
            },
            onDismiss = { removing = null },
        )
    }
}
