package net.pocketnai.ui.settings

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.os.Build
import android.os.PersistableBundle
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.MenuBook
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.outlined.PhotoLibrary
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch
import net.pocketnai.data.mcp.*
import net.pocketnai.domain.agent.ComicAccessLevel
import net.pocketnai.domain.chat.ChatToolPermission
import net.pocketnai.ui.common.MotionButton
import net.pocketnai.ui.common.MotionOutlinedButton

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LocalMcpScreen(
    manager: LocalMcpManager,
    onBack: () -> Unit,
    onOpenGallery: (() -> Unit)? = null,
    onOpenComics: (() -> Unit)? = null,
) {
    val state by manager.state.collectAsStateWithLifecycle()
    val shelf by manager.comics.state.collectAsStateWithLifecycle()
    val currentJobs = remember(state.jobs) { state.jobs.filter { it.live } }
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    var showSetup by rememberSaveable { mutableStateOf(false) }
    var reset by remember { mutableStateOf(false) }
    var picking by remember { mutableStateOf(false) }
    var copied by remember { mutableStateOf<String?>(null) }

    if (picking) {
        val remaining = (16 - state.references.size).coerceAtLeast(1)
        val alreadySelectedIds = remember(state.references) {
            state.references.values.map { it.imageId }.toSet()
        }
        net.pocketnai.ui.generate.HistoryImagePickerDialog(
            onPick = { picking = false },
            onDismiss = { picking = false },
            maxSelection = remaining,
            alreadySelectedIds = alreadySelectedIds,
            onPickItems = { items ->
                manager.shareReferences(items)
                picking = false
            },
        )
    }

    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { manager.checkListener() }
    LaunchedEffect(copied) {
        if (copied != null) {
            kotlinx.coroutines.delay(1600)
            copied = null
        }
    }

    fun copy(label: String, text: String, secret: Boolean = false) {
        val clip = ClipData.newPlainText(label, text)
        if (secret && Build.VERSION.SDK_INT >= 33) {
            clip.description.extras = PersistableBundle().apply {
                putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
            }
        }
        context.getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)
        copied = label
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("本机助手连接") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, "返回")
                    }
                },
            )
        },
    ) { padding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .testTag("local-mcp-page"),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            // 1. 主连接与统一三层权限（启动前 & 运行中常驻可见、即时切换）
            item(key = "connection-controls") {
                SettingsCard {
                    ListItem(
                        headlineContent = { Text("本机 MCP", fontWeight = FontWeight.Medium) },
                        supportingContent = {
                            Text(
                                when {
                                    state.starting -> "正在开启连接"
                                    state.recovering -> "正在恢复本机连接"
                                    state.running && state.listedTools > 0 -> "已返回统一工具清单 · ${state.listedTools} 项"
                                    state.running && state.receivedRequest -> "已连接 · 等待客户端请求工具清单"
                                    state.running -> "已开启 · 等待本机助手连接"
                                    state.active > 0 -> "连接已关闭 · 已提交的任务继续保存"
                                    state.stopping -> "正在结束连接"
                                    else -> "未开启 · 可先预配置下方权限、漫画与参考图"
                                },
                            )
                        },
                        leadingContent = { SettingsIcon(Icons.Default.Hub, state.running) },
                        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                    )

                    // 层 1 · 计费生图授权（运行中也常驻可见且可实时切换）
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 4.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text("计费生图授权", style = MaterialTheme.typography.labelLarge)
                        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                            ChatToolPermission.entries.forEachIndexed { index, choice ->
                                SegmentedButton(
                                    selected = state.permission == choice,
                                    onClick = { manager.setPermission(choice) },
                                    enabled = !state.starting && (!state.stopping || state.active > 0),
                                    shape = SegmentedButtonDefaults.itemShape(index, ChatToolPermission.entries.size),
                                    modifier = Modifier.testTag("mcp-perm-${choice.name.lowercase()}"),
                                ) {
                                    Text(
                                        when (choice) {
                                            ChatToolPermission.ASK -> "每次确认"
                                            ChatToolPermission.SINGLE_IMAGE -> "仅单图自动"
                                            ChatToolPermission.FULL -> "全自动"
                                        },
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }
                        Text(
                            when (state.permission) {
                                ChatToolPermission.ASK -> "所有生图、漫画生成与局部重绘均需在应用内确认"
                                ChatToolPermission.SINGLE_IMAGE -> "单张普通生图自动执行并计费；批量、漫画与局部重绘需确认"
                                ChatToolPermission.FULL -> "单图、批量与漫画自动生成并计费；局部重绘仍需确认"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = if (state.permission == ChatToolPermission.ASK) {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            } else {
                                MaterialTheme.colorScheme.primary
                            },
                        )
                    }

                    HorizontalDivider(
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f),
                    )

                    // 层 3 · 看图审图开关（与绘伴完全一致）
                    ListItem(
                        headlineContent = { Text("允许看图审图") },
                        supportingContent = {
                            Text(
                                if (state.visionReviewEnabled) {
                                    "助手可查看漫画校样和已放行的参考图画面"
                                } else {
                                    "已关闭：仅返回文字与结构元数据，不发送画面像素"
                                },
                            )
                        },
                        trailingContent = {
                            Switch(
                                checked = state.visionReviewEnabled,
                                onCheckedChange = manager::setVisionReviewEnabled,
                                modifier = Modifier.testTag("mcp-vision-switch"),
                            )
                        },
                        modifier = Modifier.clickable {
                            manager.setVisionReviewEnabled(!state.visionReviewEnabled)
                        },
                        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                    )

                    HorizontalDivider(
                        modifier = Modifier.padding(horizontal = 16.dp),
                        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f),
                    )

                    // 锁屏保持运行开关（默认关闭；关闭时锁屏停服但保留草稿）
                    ListItem(
                        headlineContent = { Text("锁屏保持运行") },
                        supportingContent = {
                            Text(
                                if (state.keepRunningOnScreenOff) {
                                    "锁屏期间通过前台服务继续监听，20 分钟无请求自动关闭"
                                } else {
                                    "默认关闭：锁屏后暂停监听，保留参考图、漫画共享与授权草稿"
                                },
                            )
                        },
                        trailingContent = {
                            Switch(
                                checked = state.keepRunningOnScreenOff,
                                onCheckedChange = manager::setKeepRunningOnScreenOff,
                                modifier = Modifier.testTag("mcp-keep-screen-off-switch"),
                            )
                        },
                        modifier = Modifier.clickable {
                            manager.setKeepRunningOnScreenOff(!state.keepRunningOnScreenOff)
                        },
                        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                    )

                    MotionButton(
                        onClick = { if (state.running) manager.stop() else manager.start() },
                        enabled = !state.starting && (!state.stopping || state.active > 0),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 12.dp)
                            .testTag("local-mcp-toggle"),
                    ) {
                        Icon(if (state.running) Icons.Default.Stop else Icons.Default.PlayArrow, null)
                        Spacer(Modifier.width(8.dp))
                        Text(
                            when {
                                state.running -> "停止连接"
                                state.starting -> "正在开启"
                                else -> "开启本机 MCP"
                            },
                        )
                    }

                    if (onOpenGallery != null || onOpenComics != null) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(start = 16.dp, end = 16.dp, bottom = 14.dp),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            if (onOpenGallery != null) {
                                FilledTonalButton(
                                    onClick = onOpenGallery,
                                    modifier = Modifier.weight(1f),
                                ) {
                                    Icon(Icons.Outlined.PhotoLibrary, null, Modifier.size(18.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text("前往画廊")
                                }
                            }
                            if (onOpenComics != null) {
                                FilledTonalButton(
                                    onClick = onOpenComics,
                                    modifier = Modifier.weight(1f),
                                ) {
                                    Icon(Icons.AutoMirrored.Outlined.MenuBook, null, Modifier.size(18.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text("前往漫画")
                                }
                            }
                        }
                    }
                }
            }

            state.message?.let { message ->
                item(key = "status-message") {
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.65f),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = message,
                            color = MaterialTheme.colorScheme.onSecondaryContainer,
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                        )
                    }
                }
            }

            // 2. 当前待处理任务（有任务时优先浮在上方方便确认）
            if (currentJobs.isNotEmpty()) {
                item(key = "current-jobs-header") { SettingsSection("当前任务") }
                items(currentJobs, key = { it.id }) { job ->
                    SettingsCard {
                        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Text(job.description, style = MaterialTheme.typography.titleSmall)
                            Text(job.quote, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary)
                            Text(job.message, style = MaterialTheme.typography.bodySmall)
                            if (job.state == McpImageJob.PENDING) {
                                job.region?.let { region ->
                                    manager.maskBase(job.id)?.let { base ->
                                        net.pocketnai.ui.chat.MaskPreview(
                                            base,
                                            region,
                                            net.pocketnai.ui.LocalAppContainer.current.fileStore.resolve(base.relativePath),
                                        )
                                    }
                                }
                                MotionButton(
                                    onClick = { manager.approve(job.id) },
                                    enabled = state.running && state.active == 0,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .testTag("mcp-approve-${job.id}"),
                                ) { Text("确认生成 ${job.imageCount} 张") }
                                TextButton(
                                    onClick = { manager.reject(job.id) },
                                    modifier = Modifier.fillMaxWidth(),
                                ) { Text("取消此任务") }
                            }
                            if (job.state == McpImageJob.QUEUED) {
                                TextButton(onClick = { manager.reject(job.id) }) { Text("取消排队") }
                            }
                            if (job.state == McpImageJob.RUNNING && job.imageCount > 1) {
                                TextButton(onClick = { manager.reject(job.id) }) { Text("停止后续图片") }
                            }
                            var expanded by rememberSaveable(job.id) { mutableStateOf(false) }
                            TextButton(onClick = { expanded = !expanded }) {
                                Text(
                                    when {
                                        expanded -> "收起提示词"
                                        job.characterDetails.isNotBlank() -> "查看提示词与角色"
                                        else -> "查看提示词"
                                    },
                                )
                            }
                            net.pocketnai.ui.common.AnimatedDisclosure(expanded) {
                                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Text(job.prompt, style = MaterialTheme.typography.bodyMedium)
                                    if (job.negative.isNotBlank()) {
                                        Text("排除词：${job.negative}", style = MaterialTheme.typography.bodySmall)
                                    }
                                    if (job.characterDetails.isNotBlank()) {
                                        Text(job.characterDetails, style = MaterialTheme.typography.bodyMedium)
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // 3. 层 2 · 共享漫画（启动前即可预配置，运行中即时生效）
            item(key = "shared-comic") {
                SharedComicCard(manager = manager, shelf = shelf, running = state.running, lastSwap = state.lastSwap)
            }

            // 4. 本次参考图（支持画廊多选，最多 16 张，启动前即可预配置）
            item(key = "reference-images") {
                SettingsCard {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                "本次参考图 · ${state.references.size}/16",
                                modifier = Modifier.weight(1f),
                                style = MaterialTheme.typography.titleSmall,
                            )
                            if (state.references.isNotEmpty()) {
                                TextButton(onClick = manager::clearReferences) { Text("清空") }
                            }
                            TextButton(
                                onClick = { picking = true },
                                enabled = state.references.size < 16,
                                modifier = Modifier.testTag("mcp-pick-refs"),
                            ) {
                                Icon(Icons.Default.Add, null, Modifier.size(18.dp))
                                Spacer(Modifier.width(4.dp))
                                Text("从画廊多选")
                            }
                        }
                        if (state.references.isEmpty()) {
                            Text(
                                "可在开启前预先从画廊多选参考图（最多 16 张），助手将按选择顺序引用。",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        } else {
                            val container = net.pocketnai.ui.LocalAppContainer.current
                            LazyRow(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                items(state.references.entries.toList().withIndex().toList(), key = { it.value.key }) { (idx, entry) ->
                                    val (ref, item) = entry
                                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                        Box(Modifier.size(80.dp)) {
                                            Surface(shape = MaterialTheme.shapes.medium) {
                                                net.pocketnai.ui.safety.SfwAsyncImage(
                                                    container.fileStore.resolve(item.relativePath),
                                                    null,
                                                    Modifier.fillMaxSize(),
                                                    contentScale = ContentScale.Crop,
                                                    sensitive = item.sensitivePrompt,
                                                )
                                            }
                                            Surface(
                                                modifier = Modifier
                                                    .align(Alignment.TopStart)
                                                    .padding(4.dp),
                                                shape = RoundedCornerShape(6.dp),
                                                color = MaterialTheme.colorScheme.scrim.copy(alpha = 0.65f),
                                            ) {
                                                Text(
                                                    "#${idx + 1}",
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = Color.White,
                                                    modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp),
                                                )
                                            }
                                            Surface(
                                                onClick = { manager.removeReference(ref) },
                                                modifier = Modifier
                                                    .align(Alignment.TopEnd)
                                                    .padding(2.dp),
                                                shape = RoundedCornerShape(8.dp),
                                                color = MaterialTheme.colorScheme.surface.copy(alpha = 0.9f),
                                            ) {
                                                Icon(Icons.Default.Close, "移除参考图", Modifier.padding(3.dp).size(14.dp))
                                            }
                                        }
                                        FilterChip(
                                            selected = state.visionReviewEnabled && ref in state.viewable,
                                            enabled = state.visionReviewEnabled,
                                            onClick = { manager.allowView(ref, ref !in state.viewable) },
                                            label = { Text("允许审图") },
                                        )
                                    }
                                }
                            }
                            Text(
                                if (state.visionReviewEnabled) {
                                    "按选择顺序传入参考图；开启「允许审图」后助手可查看该图画面。暂停连接时草稿保留。"
                                } else {
                                    "当前已关闭「允许看图审图」，参考图仅作生图输入、不向助手暴露画面。"
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }

            // 5. 客户端连接配置（不孤立折行 /mcp）
            item(key = "client-configuration") {
                SettingsCard {
                    if (state.running) {
                        ListItem(
                            headlineContent = { Text("客户端连接信息") },
                            supportingContent = {
                                Text(
                                    LocalMcpManager.URL,
                                    maxLines = 1,
                                    softWrap = false,
                                    overflow = TextOverflow.Ellipsis,
                                    style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                                )
                            },
                            leadingContent = { SettingsIcon(Icons.Default.Link, true) },
                            trailingContent = {
                                IconButton(onClick = { showSetup = !showSetup }) {
                                    Icon(
                                        if (showSetup) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                                        if (showSetup) "收起连接设置" else "展开连接设置",
                                    )
                                }
                            },
                            modifier = Modifier.clickable { showSetup = !showSetup },
                            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                        )
                    } else {
                        SettingsSection("连接到 RikkaHub / 本机客户端")
                    }
                    net.pocketnai.ui.common.AnimatedDisclosure(!state.running || showSetup) {
                        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Text("添加 Streamable HTTP 类型的本机 MCP 服务", style = MaterialTheme.typography.bodyMedium)
                            Surface(
                                shape = RoundedCornerShape(10.dp),
                                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 12.dp, vertical = 10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Text(
                                        text = LocalMcpManager.URL,
                                        modifier = Modifier.weight(1f),
                                        maxLines = 1,
                                        softWrap = false,
                                        overflow = TextOverflow.Ellipsis,
                                        style = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
                                    )
                                    IconButton(
                                        onClick = { copy("服务地址", LocalMcpManager.URL) },
                                        modifier = Modifier.size(32.dp),
                                    ) {
                                        Icon(Icons.Default.ContentCopy, "复制服务地址", Modifier.size(18.dp))
                                    }
                                }
                            }
                            MotionOutlinedButton(
                                onClick = { copy("服务地址", LocalMcpManager.URL) },
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Icon(Icons.Default.ContentCopy, null)
                                Spacer(Modifier.width(8.dp))
                                Text(if (copied == "服务地址") "已复制地址" else "复制服务地址")
                            }
                            Text("请求头：Authorization（已包含 Bearer 前缀）", style = MaterialTheme.typography.bodyMedium)
                            MotionOutlinedButton(
                                onClick = {
                                    scope.launch {
                                        runCatching { copy("认证值", "Bearer ${manager.connectionToken()}", true) }
                                    }
                                },
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Icon(Icons.Default.Key, null)
                                Spacer(Modifier.width(8.dp))
                                Text(if (copied == "认证值") "已复制认证值" else "复制认证值")
                            }
                            Text(
                                "配置一次即可复用。与内置绘伴共享统一的 10 项核心创作与漫画工具（另含 3 项异步轮询接口）。",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Surface(
                                shape = RoundedCornerShape(10.dp),
                                color = MaterialTheme.colorScheme.surfaceContainerLow,
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Column(
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                                    verticalArrangement = Arrangement.spacedBy(4.dp),
                                ) {
                                    Text("漫画与多图指引（无 12 页总上限）", style = MaterialTheme.typography.labelMedium)
                                    Text(
                                        "• 新建或续画漫画：用 generate_comic_pages，单次支持 1–100 页（不受 12 张上限限制）。\n" +
                                            "• 修改/重画现有漫画：单次 generate_image 支持 1 张或 2–12 张，超过 12 页可换新 request_id 连续提交多批，或直接用 generate_comic_pages（1–100 页）生成替换图。\n" +
                                            "• 批量换底图：先 list_comics 取最新 book_revision，再用 mutate_comic（action=replace_art, replacements）一次最多替换 64 页并保留全部气泡文字。",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                            MotionOutlinedButton(
                                onClick = { copy("助手使用指引", MCP_ASSISTANT_GUIDE) },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("mcp-copy-guide"),
                            ) {
                                Icon(Icons.Default.ContentCopy, null)
                                Spacer(Modifier.width(8.dp))
                                Text(if (copied == "助手使用指引") "已复制助手使用指引" else "复制助手使用指引（可贴入客户端系统提示）")
                            }
                            TextButton(onClick = { reset = true }) { Text("重置连接令牌") }
                        }
                    }
                }
            }
        }
    }

    if (reset) {
        AlertDialog(
            onDismissRequest = { reset = false },
            title = { Text("重置连接令牌？") },
            text = { Text("当前连接将停止，参考图与共享列表会清空，客户端需要重新填入新认证值。已发送的生图任务继续尽力保存。") },
            confirmButton = {
                TextButton(onClick = { reset = false; manager.resetConnection() }) {
                    Text("重置", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = { TextButton(onClick = { reset = false }) { Text("取消") } },
        )
    }
}

private const val MCP_ASSISTANT_GUIDE = """PocketNAI 本机 MCP 创作与改稿指引：
1. 开始前先调用 get_capabilities（及涉及漫画时调用 list_comics）获取可用模型、参考图、共享书目与最新 book_revision。
2. 漫画新建与续画没有 12 页上限：使用 generate_comic_pages，单次任务支持 1–100 页（可一次提交全部新增页，也可分批续画），请勿拆成 generate_image。
3. 普通生图与重画：generate_image 单次支持 1 张（prompt）或 2–12 张（images）；若需重画超过 12 页，可更换新的 request_id 连续提交多批 generate_image，或直接用 generate_comic_pages（1–100 页）生成替换图，不受 12 张总上限限制。
4. 修改现有漫画底图：收集新图 ref_id 后调用 mutate_comic（action=replace_art, book_id, book_revision, replacements），单次最多批量替换 64 页并保留全部原有气泡和对白；调整页序或插页/合并用 move / insert / merge，改字用 read_comic 取单页 revision 后调 letter_comic_page。
5. 每次付费任务使用唯一 request_id，通过 get_image_task 轮询进度，超时切勿换新 request_id 重复提交；最终回复中原样保留 get_image_result 返回的 Markdown 图片链接。"""

@Composable
private fun SharedComicCard(
    manager: LocalMcpManager,
    shelf: McpShelf,
    running: Boolean,
    lastSwap: String?,
) {
    val container = net.pocketnai.ui.LocalAppContainer.current
    val books by container.comicStore.books.collectAsStateWithLifecycle()
    val library = books.orEmpty()
    val configuredCount = shelf.configuredCount
    val currentBook = library.find { it.id == shelf.effectiveCurrent }
    var selecting by remember { mutableStateOf(false) }

    SettingsCard {
        ListItem(
            headlineContent = {
                Text(
                    if (configuredCount > 0) "漫画访问权限 · 已共享 $configuredCount 本"
                    else "漫画访问权限 · 暂未共享",
                )
            },
            supportingContent = {
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    if (library.isEmpty()) {
                        Text("还没有本地漫画作品；助手也可通过统一工具创建新漫画。")
                    } else if (configuredCount == 0) {
                        Text("点击「管理共享」为指定作品设置只读或可编辑权限（启动前即可配置）。")
                    } else {
                        currentBook?.let { Text("默认作品 · ${it.title}", maxLines = 1, overflow = TextOverflow.Ellipsis) }
                        if (!running) {
                            Text("开启连接后将自动按此配置生效", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                        } else if (lastSwap != null) {
                            Text(lastSwap, style = MaterialTheme.typography.labelSmall)
                        }
                    }
                }
            },
            trailingContent = {
                if (library.isNotEmpty() || configuredCount > 0) {
                    TextButton(
                        onClick = { selecting = true },
                        modifier = Modifier.testTag("mcp-manage-comics"),
                    ) { Text("管理共享") }
                }
            },
            modifier = Modifier.clickable(enabled = library.isNotEmpty() || configuredCount > 0) { selecting = true },
            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        )
    }

    if (!selecting) return
    val close = { selecting = false }
    AlertDialog(
        onDismissRequest = close,
        title = { Text("漫画访问权限") },
        text = {
            if (library.isEmpty()) {
                Text("暂无可共享的本地漫画作品。")
            } else {
                LazyColumn(Modifier.heightIn(max = 440.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    items(library, key = { it.id }) { book ->
                        val level = shelf.accessOf(book.id)
                        val isDefault = shelf.effectiveCurrent == book.id && level != ComicAccessLevel.NONE
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text(book.title, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    Text("${book.pages.size} 页", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                                if (level != ComicAccessLevel.NONE) {
                                    TextButton(
                                        onClick = { manager.selectDefaultComic(book.id) },
                                        enabled = !isDefault,
                                    ) { Text(if (isDefault) "默认" else "设为默认") }
                                }
                            }
                            ComicAccessSelector(
                                level = level,
                                onSelect = { next -> manager.setComicAccess(book, next) },
                            )
                            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = close) { Text("完成") } },
        dismissButton = {
            if (configuredCount > 0) {
                TextButton(onClick = manager::clearSharedComics) { Text("全部取消共享") }
            }
        },
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ComicAccessSelector(
    level: ComicAccessLevel,
    onSelect: (ComicAccessLevel) -> Unit,
    modifier: Modifier = Modifier,
) {
    SingleChoiceSegmentedButtonRow(modifier.fillMaxWidth()) {
        ComicAccessLevel.entries.forEachIndexed { index, option ->
            SegmentedButton(
                selected = level == option,
                onClick = { onSelect(option) },
                shape = SegmentedButtonDefaults.itemShape(index, ComicAccessLevel.entries.size),
            ) {
                Text(option.label, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}
