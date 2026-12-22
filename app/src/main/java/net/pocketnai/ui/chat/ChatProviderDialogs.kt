package net.pocketnai.ui.chat

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import net.pocketnai.domain.chat.*
import net.pocketnai.ui.settings.*

/** Drafts and uncommitted keys stay local; leaving an editor cancels model discovery. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun LlmProviderEditor(viewModel: ChatViewModel, initial: LlmProvider, onDismiss: () -> Unit) {
    var provider by remember(initial.id) { mutableStateOf(initial) }
    var key by remember(initial.id) { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var loading by remember { mutableStateOf(false) }
    var discovered by remember { mutableStateOf<List<DiscoveredModel>?>(null) }
    var editingModel by remember { mutableStateOf<LlmModel?>(null) }
    var originalModelId by remember { mutableStateOf<String?>(null) }
    var discoveryJob by remember { mutableStateOf<Job?>(null) }
    val scope = rememberCoroutineScope()
    val state by viewModel.state.collectAsStateWithLifecycle()
    val credentialRevision by viewModel.credentialRevision.collectAsStateWithLifecycle()
    val hasKey = remember(initial.id, credentialRevision) { viewModel.hasProviderKey(initial.id) }
    SettingsEditorSheet(if (initial.name.isBlank()) "添加提供商" else "编辑提供商", Icons.Default.Dns,
        onDismiss, saveEnabled = !loading && !state.busy && provider.name.isNotBlank(), scrollContent = false,
        onClosing = { discoveryJob?.cancel() },
        onSave = {
            val saved = viewModel.saveProvider(provider, key)
            if (saved) key = "" else error = viewModel.state.value.error
            saved
        }) {
        LazyColumn(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            item(key = "connection-header") {
                SettingsSection("连接设置") {
                    net.pocketnai.ui.common.InfoButton("支持 OpenAI 兼容与 Gemini 原生接口（Google 官方填 https://generativelanguage.googleapis.com/v1beta 自动识别，无需追加 /openai）。每个提供商独立加密保存密钥；更换地址必须填写对应密钥。消息、人格和附件仅在发送时交给所选提供商。")
                }
            }
            item(key = "connection") {
                SettingsCard {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        OutlinedTextField(provider.name, { provider = provider.copy(name = it.take(60)) }, Modifier.fillMaxWidth(), label = { Text("提供商名称") }, singleLine = true, enabled = !loading)
                        OutlinedTextField(provider.baseUrl, { provider = provider.copy(baseUrl = it); discovered = null }, Modifier.fillMaxWidth(), label = { Text("API Base URL") }, singleLine = true, enabled = !loading,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri))
                        OutlinedTextField(key, { key = it; discovered = null }, Modifier.fillMaxWidth(), label = { Text(if (hasKey) "替换 API Key（留空保留）" else "API Key") },
                            singleLine = true, enabled = !loading, visualTransformation = PasswordVisualTransformation(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password))
                    }
                }
            }
            item(key = "models-header") {
                SettingsSection("模型 · ${provider.models.size}") {
                    TextButton(onClick = { originalModelId = null; editingModel = LlmModel(id = "") }, enabled = !loading) {
                        Icon(Icons.Default.Add, null, Modifier.size(18.dp)); Spacer(Modifier.width(4.dp)); Text("手动添加")
                    }
                }
            }
            items(provider.models, key = { "model:${it.id}" }) { model ->
                SettingsCard(Modifier.animateItem()) {
                    val previewCfg = LlmConfig(
                        baseUrl = provider.baseUrl,
                        model = model.id,
                        dialect = model.dialect,
                        thinking = model.thinking,
                        thinkingEffort = model.thinkingEffort,
                        contextTokens = model.contextTokens,
                    )
                    val effortSummary = effortDisplayLabel(previewCfg, previewCfg.effectiveThinkingEffort, compact = false)
                    val contextSummary = "上下文 ${KnownModelCatalog.formatTokensCompact(model.effectiveContextTokens)}"
                    val tokenSummary = if (model.maxTokens <= 0) "输出不限" else "输出 ${model.maxTokens}"
                    SettingsNavigationRow(
                        model.id.ifBlank { "未填写模型（点击补全）" },
                        "${dialectLabel(model.dialect)} · $contextSummary · 思考:$effortSummary · $tokenSummary",
                        Icons.Default.Memory,
                        { originalModelId = model.id; editingModel = model },
                        enabled = !loading,
                        trailing = {
                            IconButton(onClick = { provider = provider.copy(models = provider.models.filterNot { it.id == model.id }) }, enabled = !loading) {
                                Icon(Icons.Default.Close, "从列表移除 ${model.id}", Modifier.size(20.dp))
                            }
                        },
                    )
                }
            }
            item(key = "discover") {
                OutlinedButton(onClick = {
                    loading = true; error = null
                    val request = provider
                    discoveryJob = scope.launch {
                        try {
                            val found = viewModel.providerDiscoveredModels(request, key)
                            if (found.isEmpty()) error = "没有返回模型，可手动添加模型 ID" else discovered = found
                        } catch (e: CancellationException) { throw e }
                        catch (e: ChatFailure) { error = e.userMessage }
                        catch (_: Exception) { error = "获取模型列表失败，请检查地址与密钥" }
                        finally { loading = false }
                    }
                }, enabled = !loading, modifier = Modifier.fillMaxWidth()) {
                    if (loading) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                    else Icon(Icons.Default.CloudDownload, null, Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp)); Text(if (loading) "获取中…" else "获取模型列表")
                }
            }
            error?.let { message -> item(key = "error") { Text(message, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium) } }
        }
    }
    editingModel?.let { model ->
        LlmModelEditor(model, providerBaseUrl = provider.baseUrl, onDismiss = { editingModel = null }) { next ->
            if (provider.models.any { it.id == next.id && it.id != originalModelId }) false
            else {
                provider = provider.copy(models = if (originalModelId == null) provider.models + next else provider.models.map { if (it.id == originalModelId) next else it })
                true
            }
        }
    }
    discovered?.let { found ->
        var query by remember { mutableStateOf("") }
        var selected by remember { mutableStateOf(provider.models.map { it.id }.toSet()) }
        var batchContextOverride by remember { mutableStateOf<Int?>(null) }
        var perModelOverrides by remember { mutableStateOf<Map<String, Int>>(emptyMap()) }
        var customizingItem by remember { mutableStateOf<DiscoveredModel?>(null) }
        val filtered = remember(found, query) { found.filter { it.id.contains(query, true) } }

        fun resolvedSavedContext(item: DiscoveredModel): Int =
            perModelOverrides[item.id] ?: batchContextOverride ?: (item.reportedContextTokens ?: 0)

        fun resolvedDisplayContext(item: DiscoveredModel): Int =
            resolvedSavedContext(item).let { if (it > 0) it else item.suggestedContextTokens }

        SettingsEditorSheet("添加模型", Icons.Default.Memory, { discovered = null }, saveLabel = "添加所选", scrollContent = false,
            onSave = {
                // Discovery is additive: deselecting a fetched item never removes an existing model.
                val defaultDialect = if (provider.models.any { it.dialect == LlmDialect.GEMINI }) LlmDialect.GEMINI else LlmDialect.AUTO
                val added = found
                    .filter { it.id in selected && provider.models.none { model -> model.id == it.id } }
                    .map { item ->
                        LlmModel(
                            id = item.id,
                            dialect = defaultDialect,
                            contextTokens = resolvedSavedContext(item),
                        )
                    }
                provider = provider.copy(models = provider.models + added)
                true
            }) {
            OutlinedTextField(query, { query = it }, Modifier.fillMaxWidth(), label = { Text("搜索模型") }, singleLine = true,
                leadingIcon = { Icon(Icons.Default.Search, null) })
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    "导入上下文容量（接口未返回或与官方 100 万不一致时可一键覆盖，或点单个模型右侧修改）",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    FilterChip(
                        selected = batchContextOverride == null,
                        onClick = { batchContextOverride = null },
                        label = { Text("按拉取/自动识别") },
                    )
                    listOf("统一 1M" to 1_000_000, "统一 256K" to 262_144, "统一 128K" to 128_000).forEach { (label, value) ->
                        FilterChip(
                            selected = batchContextOverride == value,
                            onClick = { batchContextOverride = value },
                            label = { Text(label) },
                        )
                    }
                }
            }
            LazyColumn(Modifier.weight(1f)) {
                items(filtered, key = { it.id }) { item ->
                    val custom = perModelOverrides[item.id] ?: batchContextOverride
                    val subtitle = when {
                        custom != null && item.reportedContextTokens != null ->
                            "接口返回 ${KnownModelCatalog.formatTokensCompact(item.reportedContextTokens)} → 按 ${KnownModelCatalog.formatTokensCompact(custom)} 导入"
                        custom != null ->
                            "接口未返回 · 按 ${KnownModelCatalog.formatTokensCompact(custom)}（${"%,d".format(custom)}）导入"
                        item.reportedContextTokens != null ->
                            "接口返回上下文：${KnownModelCatalog.formatTokensCompact(item.reportedContextTokens)}（${"%,d".format(item.reportedContextTokens)} Tokens）"
                        else ->
                            "接口未返回上下文 · 默认按 ${KnownModelCatalog.formatTokensCompact(item.suggestedContextTokens)} 识别"
                    }
                    ListItem(
                        headlineContent = { Text(item.id) },
                        supportingContent = {
                            Text(
                                subtitle,
                                color = if (item.reportedContextTokens != null && custom == null) {
                                    MaterialTheme.colorScheme.primary
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                },
                            )
                        },
                        leadingContent = { Checkbox(item.id in selected, onCheckedChange = null) },
                        trailingContent = {
                            AssistChip(
                                onClick = { customizingItem = item },
                                label = { Text(KnownModelCatalog.formatTokensCompact(resolvedDisplayContext(item))) },
                            )
                        },
                        modifier = Modifier.settingsClickable {
                            selected = if (item.id in selected) selected - item.id else selected + item.id
                        },
                        colors = ListItemDefaults.colors(containerColor = androidx.compose.ui.graphics.Color.Transparent),
                    )
                }
            }
        }

        customizingItem?.let { item ->
            var customText by remember(item.id) {
                val existing = perModelOverrides[item.id] ?: item.reportedContextTokens ?: item.suggestedContextTokens
                mutableStateOf(existing.toString())
            }
            val parsed = customText.trim().toIntOrNull()
            val valid = parsed != null && parsed in KnownModelCatalog.MIN_CONTEXT_TOKENS..KnownModelCatalog.MAX_CONTEXT_TOKENS
            AlertDialog(
                onDismissRequest = { customizingItem = null },
                title = { Text("设置上下文容量") },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text(
                            buildString {
                                append("模型：${item.id}\n")
                                if (item.reportedContextTokens != null) {
                                    append("接口返回：${"%,d".format(item.reportedContextTokens)} Tokens")
                                } else {
                                    append("接口未返回上下文，服务端支持百万上下文时可填 1000000")
                                }
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            KnownModelCatalog.CONTEXT_PRESETS.forEach { (label, value) ->
                                FilterChip(
                                    selected = parsed == value,
                                    onClick = { customText = value.toString() },
                                    label = { Text(label) },
                                )
                            }
                        }
                        OutlinedTextField(
                            value = customText,
                            onValueChange = { customText = it.filter(Char::isDigit).take(8) },
                            modifier = Modifier.fillMaxWidth(),
                            label = { Text("上下文窗口 Tokens") },
                            isError = !valid,
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        )
                    }
                },
                confirmButton = {
                    TextButton(
                        enabled = valid,
                        onClick = {
                            if (parsed != null) {
                                perModelOverrides = perModelOverrides + (item.id to parsed)
                                selected = selected + item.id
                            }
                            customizingItem = null
                        },
                    ) { Text("确定") }
                },
                dismissButton = {
                    if (item.id in perModelOverrides) {
                        TextButton(onClick = {
                            perModelOverrides = perModelOverrides - item.id
                            customizingItem = null
                        }) { Text("恢复默认") }
                    }
                    TextButton(onClick = { customizingItem = null }) { Text("取消") }
                },
            )
        }
    }
}

private fun dialectLabel(dialect: LlmDialect): String = when (dialect) {
    LlmDialect.AUTO -> "自动"
    LlmDialect.KIMI -> "Kimi"
    LlmDialect.DEEPSEEK -> "DeepSeek"
    LlmDialect.GEMINI -> "Gemini 原生"
    LlmDialect.OPENAI_COMPATIBLE -> "OpenAI 兼容"
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun LlmModelEditor(
    initial: LlmModel,
    providerBaseUrl: String = "https://api.openai.com/v1",
    onDismiss: () -> Unit,
    onSave: (LlmModel) -> Boolean,
) {
    var model by remember { mutableStateOf(initial) }
    var contextInput by remember { mutableStateOf(if (initial.contextTokens > 0) initial.contextTokens.toString() else "") }
    var tokens by remember { mutableStateOf(if (initial.maxTokens > 0) initial.maxTokens.toString() else "") }
    var error by remember { mutableStateOf(false) }

    val parsedContext = if (contextInput.isBlank()) 0 else contextInput.toIntOrNull()
    val contextValid = parsedContext != null && KnownModelCatalog.isValidContextTokens(parsedContext)
    val parsedTokens = if (tokens.isBlank()) LlmConfig.AUTO_MAX_TOKENS else tokens.toIntOrNull()
    val tokensValid = parsedTokens != null && LlmConfig.isValidMaxTokens(parsedTokens)

    val previewConfig = remember(providerBaseUrl, model, parsedContext) {
        LlmConfig(
            baseUrl = providerBaseUrl,
            model = model.id,
            dialect = model.dialect,
            thinking = model.thinking,
            thinkingEffort = model.thinkingEffort,
            contextTokens = parsedContext ?: model.contextTokens,
        )
    }
    val supportedEfforts = remember(previewConfig.baseUrl, previewConfig.model, previewConfig.dialect) {
        KnownModelCatalog.supportedEfforts(previewConfig)
    }
    val selectedEffort = previewConfig.effectiveThinkingEffort.let { eff ->
        if (eff in supportedEfforts) eff else supportedEfforts.lastOrNull() ?: eff
    }
    val inferredContext = remember(model.id) { KnownModelCatalog.inferContextTokens(model.id) }

    SettingsEditorSheet("模型配置", Icons.Default.Memory, onDismiss, saveLabel = "确定",
        saveEnabled = model.id.isNotBlank() && contextValid && tokensValid,
        onSave = {
            val saved = onSave(
                model.copy(
                    id = model.id.trim(),
                    thinking = selectedEffort != ThinkingEffort.OFF,
                    thinkingEffort = model.thinkingEffort ?: if (selectedEffort != (if (model.thinking) ThinkingEffort.HIGH else ThinkingEffort.OFF)) selectedEffort else null,
                    contextTokens = parsedContext ?: 0,
                    maxTokens = parsedTokens ?: LlmConfig.AUTO_MAX_TOKENS,
                )
            )
            error = !saved
            saved
        }) {
        SettingsCard {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                OutlinedTextField(model.id, { model = model.copy(id = it); error = false }, Modifier.fillMaxWidth(), label = { Text("模型 ID") }, singleLine = true)

                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("思考协议", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        LlmDialect.entries.forEach { dialect ->
                            FilterChip(model.dialect == dialect, { model = model.copy(dialect = dialect) }, label = { Text(dialectLabel(dialect)) })
                        }
                    }
                }

                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("思考强度", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        supportedEfforts.forEach { effort ->
                            FilterChip(
                                selected = selectedEffort == effort,
                                onClick = {
                                    model = model.copy(
                                        thinking = effort != ThinkingEffort.OFF,
                                        thinkingEffort = effort,
                                    )
                                },
                                enabled = supportedEfforts.size > 1,
                                label = { Text(effortDisplayLabel(previewConfig, effort, compact = false)) },
                            )
                        }
                    }
                    Text(
                        KnownModelCatalog.protocolHint(previewConfig.copy(thinking = selectedEffort != ThinkingEffort.OFF, thinkingEffort = selectedEffort)),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("上下文窗口容量", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        FilterChip(
                            selected = contextInput.isBlank(),
                            onClick = { contextInput = "" },
                            label = { Text("默认 (${KnownModelCatalog.formatTokensCompact(inferredContext)})") },
                        )
                        KnownModelCatalog.CONTEXT_PRESETS.forEach { (label, value) ->
                            FilterChip(
                                selected = parsedContext == value,
                                onClick = { contextInput = value.toString() },
                                label = { Text(label) },
                            )
                        }
                    }
                    OutlinedTextField(
                        value = contextInput,
                        onValueChange = { contextInput = it.filter(Char::isDigit).take(8) },
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text("自定义上下文窗口 Tokens（留空按默认）") },
                        placeholder = { Text("服务端支持 100 万时可填 1000000") },
                        supportingText = { Text("范围 ${KnownModelCatalog.MIN_CONTEXT_TOKENS}–${KnownModelCatalog.MAX_CONTEXT_TOKENS}；用于显示实时上下文圆环进度") },
                        isError = !contextValid,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        singleLine = true,
                    )
                }

                OutlinedTextField(
                    value = tokens,
                    onValueChange = { tokens = it.filter(Char::isDigit).take(6) },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("最大输出 Tokens（留空不限制）") },
                    placeholder = { Text("默认跟随模型原生上限") },
                    supportingText = { Text("留空则不限制思考与输出长度；手动填写范围为 ${LlmConfig.MIN_CUSTOM_MAX_TOKENS}–${LlmConfig.MAX_CUSTOM_MAX_TOKENS}") },
                    isError = !tokensValid,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    singleLine = true,
                )
            }
        }
        if (error) Text("该模型 ID 已存在", color = MaterialTheme.colorScheme.error)
    }
}

@Composable
fun ChatModelPicker(viewModel: ChatViewModel, onDismiss: () -> Unit) {
    val catalog by viewModel.providers.collectAsStateWithLifecycle()
    val keyRevision by viewModel.credentialRevision.collectAsStateWithLifecycle()
    val state by viewModel.state.collectAsStateWithLifecycle()
    var query by remember { mutableStateOf("") }
    val readyProviders = remember(catalog.providers, keyRevision) { catalog.providers.filter { viewModel.hasProviderKey(it.id) }.map { it.id }.toSet() }
    SettingsEditorSheet("切换模型", Icons.Default.SwapHoriz, onDismiss, scrollContent = false) {
        val close = LocalSettingsSheetDismiss.current
        OutlinedTextField(query, { query = it }, Modifier.fillMaxWidth(), label = { Text("搜索提供商或模型") }, singleLine = true,
            leadingIcon = { Icon(Icons.Default.Search, null) })
        LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            catalog.providers.forEach { provider ->
                val models = provider.models.filter { provider.name.contains(query, true) || it.id.contains(query, true) }
                if (models.isNotEmpty()) {
                    item(key = "provider:${provider.id}") { SettingsSection(provider.name) }
                    items(models, key = { "${provider.id}:${it.id}" }) { model ->
                        val selected = catalog.activeProviderId == provider.id && catalog.activeModelId == model.id
                        val subtitle = if (provider.id !in readyProviders) {
                            "请在设置中添加密钥"
                        } else {
                            val previewCfg = LlmConfig(
                                baseUrl = provider.baseUrl,
                                model = model.id,
                                dialect = model.dialect,
                                thinking = model.thinking,
                                thinkingEffort = model.thinkingEffort,
                                contextTokens = model.contextTokens,
                            )
                            "上下文 ${KnownModelCatalog.formatTokensCompact(model.effectiveContextTokens)} · 思考:${effortDisplayLabel(previewCfg, previewCfg.effectiveThinkingEffort)}"
                        }
                        SettingsCard {
                            SettingsNavigationRow(model.id, subtitle,
                                Icons.Default.Memory, { if (viewModel.selectModel(provider.id, model.id)) close() },
                                enabled = provider.id in readyProviders && !state.busy, active = selected,
                                trailing = { RadioButton(selected, onClick = null) })
                        }
                    }
                }
            }
            if (catalog.providers.none { provider -> provider.models.any { provider.name.contains(query, true) || it.id.contains(query, true) } }) {
                item(key = "empty") { Text("没有匹配的模型", Modifier.padding(12.dp), color = MaterialTheme.colorScheme.onSurfaceVariant) }
            }
        }
    }
}
