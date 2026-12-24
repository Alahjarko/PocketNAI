package net.pocketnai.ui.settings

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.os.Build
import android.os.PersistableBundle
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.clickable
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch
import net.pocketnai.data.mcp.*
import net.pocketnai.domain.chat.ChatToolPermission
import net.pocketnai.ui.common.MotionButton
import net.pocketnai.ui.common.MotionOutlinedButton

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LocalMcpScreen(manager: LocalMcpManager, onBack: () -> Unit) {
    val state by manager.state.collectAsStateWithLifecycle()
    val currentJobs = remember(state.jobs) {
        state.jobs.filter { it.live }
    }
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    var showSetup by rememberSaveable { mutableStateOf(false) }
    var permission by remember { mutableStateOf(ChatToolPermission.ASK) }
    var reset by remember { mutableStateOf(false) }
    var picking by remember(state.running) { mutableStateOf(false) }
    if (picking && state.running) net.pocketnai.ui.generate.HistoryImagePickerDialog(
        onPick = { picking = false }, onDismiss = { picking = false },
        onPickItem = { item -> manager.shareReference(item); picking = false },
    )
    var copied by remember { mutableStateOf<String?>(null) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { manager.checkListener() }
    LaunchedEffect(state.running, state.starting) { if (!state.running && !state.starting) permission = ChatToolPermission.ASK }
    LaunchedEffect(copied) { if (copied != null) { kotlinx.coroutines.delay(1600); copied = null } }
    fun copy(label: String, text: String, secret: Boolean = false) {
        val clip = ClipData.newPlainText(label, text)
        if (secret && Build.VERSION.SDK_INT >= 33) clip.description.extras = PersistableBundle().apply {
            putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
        }
        context.getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)
        copied = label
    }
    Scaffold(topBar = { TopAppBar(title = { Text("本机助手连接") }, navigationIcon = {
        IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "返回") }
    }) }) { padding ->
        LazyColumn(Modifier.fillMaxSize().padding(padding).testTag("local-mcp-page"),
            contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            item(key = "connection-controls") {
                SettingsCard {
                    ListItem(headlineContent = { Text("本机 MCP", fontWeight = FontWeight.Medium) },
                        supportingContent = { Text(when {
                            state.starting -> "正在开启连接"
                            state.recovering -> "正在恢复本机连接"
                            state.running && state.receivedRequest -> "已开启 · 已收到本机请求"
                            state.running -> "已开启 · 等待本机助手连接"
                            state.active > 0 -> "连接已关闭 · 已提交的任务继续保存"
                            state.stopping -> "正在结束连接"
                            else -> "未开启"
                        }) }, leadingContent = { SettingsIcon(Icons.Default.Hub, state.running) },
                        colors = ListItemDefaults.colors(containerColor = androidx.compose.ui.graphics.Color.Transparent))
                    if (!state.running && !state.starting) {
                        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
                            Text("本次生图授权", style = MaterialTheme.typography.labelLarge)
                            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                                ChatToolPermission.entries.forEachIndexed { index, choice ->
                                    SegmentedButton(
                                        selected = permission == choice, onClick = { permission = choice },
                                        enabled = !state.stopping || state.active > 0,
                                        shape = SegmentedButtonDefaults.itemShape(index, ChatToolPermission.entries.size),
                                    ) { Text(when (choice) {
                                        ChatToolPermission.ASK -> "每次确认"
                                        ChatToolPermission.SINGLE_IMAGE -> "仅单图"
                                        ChatToolPermission.FULL -> "完全自动"
                                    }) }
                                }
                            }
                        }
                    }
                    val selected = if (state.running || state.starting) state.permission else permission
                    if (selected != ChatToolPermission.ASK) Text(
                        if (selected == ChatToolPermission.FULL) "单图、批量和漫画自动生成并计费，局部重绘需确认"
                        else "普通单图自动生成并计费",
                        Modifier.padding(horizontal = 16.dp), style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary)
                    MotionButton(onClick = { if (state.running) manager.stop() else manager.start(permission) },
                        enabled = !state.starting && (!state.stopping || state.active > 0),
                        modifier = Modifier.fillMaxWidth().padding(16.dp).testTag("local-mcp-toggle")) {
                        Icon(if (state.running) Icons.Default.Stop else Icons.Default.PlayArrow, null)
                        Spacer(Modifier.width(8.dp)); Text(when {
                            state.running -> "停止连接"
                            state.starting -> "正在开启"
                            else -> "开启本机 MCP"
                        })
                    }
                }
            }
            state.message?.let { message -> item { Text(message, color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.bodyMedium) } }
            item(key = "client-configuration") {
                SettingsCard {
                    if (state.running) ListItem(
                        headlineContent = { Text("连接设置") },
                        supportingContent = { Text(LocalMcpManager.URL) },
                        leadingContent = { SettingsIcon(Icons.Default.Link, true) },
                        trailingContent = {
                            IconButton(onClick = { showSetup = !showSetup }) {
                                Icon(if (showSetup) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                                    if (showSetup) "收起连接设置" else "展开连接设置")
                            }
                        },
                        modifier = Modifier.clickable { showSetup = !showSetup },
                        colors = ListItemDefaults.colors(containerColor = androidx.compose.ui.graphics.Color.Transparent))
                    else SettingsSection("连接到 RikkaHub")
                    net.pocketnai.ui.common.AnimatedDisclosure(!state.running || showSetup) {
                        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Text("添加 Streamable HTTP 类型的 MCP 服务", style = MaterialTheme.typography.bodyMedium)
                            if (!state.running) Text(LocalMcpManager.URL, style = MaterialTheme.typography.bodyMedium)
                            MotionOutlinedButton(onClick = { copy("服务地址", LocalMcpManager.URL) }, modifier = Modifier.fillMaxWidth()) {
                                Icon(Icons.Default.ContentCopy, null); Spacer(Modifier.width(8.dp)); Text(if (copied == "服务地址") "已复制地址" else "复制地址")
                            }
                            Text("请求头：Authorization（认证值已包含 Bearer）", style = MaterialTheme.typography.bodyMedium)
                            MotionOutlinedButton(onClick = { scope.launch { runCatching {
                                copy("认证值", "Bearer ${manager.connectionToken()}", true)
                            } } }, modifier = Modifier.fillMaxWidth()) {
                                Icon(Icons.Default.Key, null); Spacer(Modifier.width(8.dp)); Text(if (copied == "认证值") "已复制认证值" else "复制认证值")
                            }
                            Text("配置一次即可。服务在锁屏或闲置后关闭，下次使用重新开启。", style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                            TextButton(onClick = { reset = true }) { Text("重置连接令牌") }
                        }
                    }
                }
            }
            if (currentJobs.isNotEmpty()) item(key = "current-jobs-header") { SettingsSection("当前任务") }
            items(currentJobs, key = { it.id }) { job ->
                SettingsCard {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text(job.description, style = MaterialTheme.typography.titleSmall)
                        Text(job.quote, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary)
                        Text(job.message, style = MaterialTheme.typography.bodySmall)
                        if (job.state == McpImageJob.PENDING) {
                            job.region?.let { region ->
                                manager.maskBase(job.id)?.let { base ->
                                    net.pocketnai.ui.chat.MaskPreview(base, region,
                                        net.pocketnai.ui.LocalAppContainer.current.fileStore.resolve(base.relativePath))
                                }
                            }
                            MotionButton(onClick = { manager.approve(job.id) }, enabled = state.running && state.active == 0,
                                modifier = Modifier.fillMaxWidth().testTag("mcp-approve-${job.id}")) { Text("确认生成 ${job.imageCount} 张") }
                            TextButton(onClick = { manager.reject(job.id) }, modifier = Modifier.fillMaxWidth()) { Text("取消此任务") }
                        }
                        if (job.state == McpImageJob.QUEUED) {
                            TextButton(onClick = { manager.reject(job.id) }) { Text("取消排队") }
                        }
                        if (job.state == McpImageJob.RUNNING && job.imageCount > 1) {
                            TextButton(onClick = { manager.reject(job.id) }) { Text("停止后续图片") }
                        }
                        var expanded by rememberSaveable(job.id) { mutableStateOf(false) }
                        TextButton(onClick = { expanded = !expanded }) {
                            Text(if (expanded) "收起提示词" else if (job.characterDetails.isNotBlank()) "查看提示词与角色" else "查看提示词")
                        }
                        net.pocketnai.ui.common.AnimatedDisclosure(expanded) {
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text(job.prompt, style = MaterialTheme.typography.bodyMedium)
                                if (job.negative.isNotBlank()) Text("排除词：${job.negative}", style = MaterialTheme.typography.bodySmall)
                                if (job.characterDetails.isNotBlank()) Text(job.characterDetails, style = MaterialTheme.typography.bodyMedium)
                            }
                        }

                    }
                }
            }
            if (state.running) item(key = "shared-comic") { SharedComicCard(manager, state) }
            if (state.running) item(key = "reference-images") {
                SettingsCard {
                    Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("本次参考图 · ${state.references.size}/16", Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
                            TextButton(onClick = { picking = true }, enabled = state.references.size < 16) {
                                Icon(Icons.Default.Add, null)
                                Text("从画廊选")
                            }
                        }
                        if (state.references.isNotEmpty()) {
                            val container = net.pocketnai.ui.LocalAppContainer.current
                            LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                items(state.references.entries.toList(), key = { it.key }) { (ref, item) ->
                                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                        Surface(onClick = { manager.removeReference(ref) }, shape = MaterialTheme.shapes.medium) {
                                            Box(Modifier.size(80.dp)) {
                                                net.pocketnai.ui.safety.SfwAsyncImage(
                                                    container.fileStore.resolve(item.relativePath), null, Modifier.fillMaxSize(),
                                                    contentScale = androidx.compose.ui.layout.ContentScale.Crop, sensitive = item.sensitivePrompt,
                                                )
                                                Surface(Modifier.align(Alignment.TopEnd), shape = MaterialTheme.shapes.small) {
                                                    Icon(Icons.Default.Close, "移除参考图", Modifier.padding(4.dp).size(16.dp))
                                                }
                                            }
                                        }
                                        FilterChip(selected = ref in state.viewable, onClick = {
                                            manager.allowView(ref, ref !in state.viewable)
                                        }, label = { Text("允许审图") })
                                    }
                                }
                            }
                            Text("助手可按选择顺序引用，断开后清空。", style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }

        }
    }
    if (reset) AlertDialog(onDismissRequest = { reset = false }, title = { Text("重置连接令牌？") },
        text = { Text("当前连接将停止，客户端需要重新配置认证值。已发送的任务继续尽力保存。") },
        confirmButton = { TextButton(onClick = { reset = false; manager.resetConnection() }) { Text("重置") } },
        dismissButton = { TextButton(onClick = { reset = false }) { Text("取消") } })
}

@Composable
private fun SharedComicCard(manager: LocalMcpManager, state: LocalMcpManager.State) {
    val container = net.pocketnai.ui.LocalAppContainer.current
    val books by container.comicStore.books.collectAsStateWithLifecycle()
    if (books.orEmpty().isEmpty() && state.comicId == null) return
    val book = books?.find { it.id == state.comicId }
    var selecting by remember { mutableStateOf(false) }
    SettingsCard {
        Column(Modifier.fillMaxWidth().padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("漫画创作", Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
                TextButton(onClick = { selecting = true }) { Text(if (book == null) "选择漫画" else "更换") }
                if (state.comicId != null) IconButton(onClick = { manager.shareComic(null) }) {
                    Icon(Icons.Default.Close, "结束共享")
                }
            }
            if (book != null) {
                Text("${book.title} · ${book.pages.size} 页")
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("允许追加页面", Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                    Switch(state.appending, { enabled ->
                        manager.shareComic(McpComicSession(book.id, state.lettering, manager.newComicAgent(), enabled))
                    })
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("允许修改文字图层", Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                    Switch(state.lettering, { enabled ->
                        manager.shareComic(McpComicSession(book.id, enabled, manager.newComicAgent(), state.appending))
                    })
                }
            }
        }
    }
    if (selecting) AlertDialog(onDismissRequest = { selecting = false },
        title = { Text("与本次连接共享校样和分镜") },
        text = {
            LazyColumn(Modifier.heightIn(max = 360.dp)) {
                items(books.orEmpty(), key = { it.id }) { choice ->
                    TextButton(onClick = {
                        manager.shareComic(McpComicSession(choice.id, false, manager.newComicAgent()))
                        selecting = false
                    }, modifier = Modifier.fillMaxWidth()) {
                        Text("${choice.title} · ${choice.pages.size} 页")
                    }
                }
            }
        },
        confirmButton = { TextButton({ selecting = false }) { Text("取消") } })
}
