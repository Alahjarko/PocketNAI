package net.pocketnai.ui.chat

import androidx.compose.animation.Crossfade
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.filled.Reply
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.Extension
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import net.pocketnai.domain.chat.*
import kotlin.math.roundToInt

/**
 * #2 思考流式窥窗（Live Thinking Peek）+ 读秒胶囊：
 * - 流式思考阶段（尚未输出正文）自动展示紧凑的 2 行滚动思考摘录与实时秒表；
 * - 开始输出正文或完成后平滑收合为 `已思考 Xs`，点击可随时展开/收起完整思考全文。
 */
@Composable
internal fun ChatReasoningBlock(
    entryId: String,
    reasoning: String,
    streaming: Boolean,
    hasContentYet: Boolean,
    thinkingSeconds: Int?,
    turnStartedAtMs: Long,
    onRead: (String, String) -> Unit,
    onTickHaptic: () -> Unit,
) {
    var expanded by remember(entryId) { mutableStateOf(false) }
    val liveThinking = streaming && !hasContentYet
    var liveElapsedSec by remember(entryId, turnStartedAtMs) {
        val init = if (turnStartedAtMs > 0L) ((System.currentTimeMillis() - turnStartedAtMs) / 1000L).toInt().coerceAtLeast(1) else 1
        mutableIntStateOf(init)
    }
    LaunchedEffect(liveThinking, turnStartedAtMs) {
        while (liveThinking) {
            if (turnStartedAtMs > 0L) {
                liveElapsedSec = ((System.currentTimeMillis() - turnStartedAtMs) / 1000L).toInt().coerceAtLeast(1)
            } else {
                liveElapsedSec += 1
            }
            delay(500)
        }
    }

    val peekSnippet = remember(reasoning, liveThinking) {
        if (!liveThinking) "" else extractReasoningTailSnippet(reasoning)
    }

    Column(Modifier.fillMaxWidth(0.95f)) {
        Surface(
            onClick = {
                onTickHaptic()
                expanded = !expanded
            },
            shape = if (liveThinking && !expanded && peekSnippet.isNotEmpty()) RoundedCornerShape(16.dp) else CircleShape,
            color = MaterialTheme.colorScheme.surfaceContainerLow,
            border = if (liveThinking) {
                BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.24f))
            } else null,
            modifier = Modifier.testTag("chat-reasoning-pill"),
        ) {
            Column(
                modifier = Modifier.padding(
                    horizontal = 12.dp,
                    vertical = if (liveThinking && !expanded && peekSnippet.isNotEmpty()) 9.dp else 7.dp,
                ),
                verticalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Icon(
                        Icons.Default.AutoAwesome,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(15.dp),
                    )
                    val headerLabel = when {
                        expanded -> "收起思考过程"
                        liveThinking -> "思考中 · ${liveElapsedSec}s"
                        thinkingSeconds != null -> "已思考 ${thinkingSeconds}s"
                        else -> "思考过程"
                    }
                    Text(
                        text = headerLabel,
                        style = MaterialTheme.typography.labelLarge,
                        color = if (liveThinking) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    net.pocketnai.ui.common.ExpandingChevron(
                        expanded = expanded,
                        modifier = Modifier.size(18.dp),
                    )
                }

                AnimatedVisibility(
                    visible = liveThinking && !expanded && peekSnippet.isNotEmpty(),
                    enter = expandVertically(tween(180, easing = FastOutSlowInEasing)) + fadeIn(tween(140)),
                    exit = shrinkVertically(tween(180, easing = FastOutSlowInEasing)) + fadeOut(tween(120)),
                ) {
                    Crossfade(
                        targetState = peekSnippet,
                        animationSpec = tween(120),
                        label = "thinking-live-peek",
                    ) { snippet ->
                        Text(
                            text = snippet,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.85f),
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.fillMaxWidth().padding(top = 1.dp),
                        )
                    }
                }
            }
        }

        AnimatedVisibility(
            visible = expanded,
            enter = expandVertically(
                animationSpec = tween(240, easing = FastOutSlowInEasing),
                expandFrom = Alignment.Top,
                clip = true,
            ) + fadeIn(tween(180, delayMillis = 40)),
            exit = shrinkVertically(
                animationSpec = tween(200, easing = FastOutSlowInEasing),
                shrinkTowards = Alignment.Top,
                clip = true,
            ) + fadeOut(tween(150, easing = FastOutSlowInEasing)),
        ) {
            Box(Modifier.padding(top = 8.dp).graphicsLayer()) {
                Surface(
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    shape = RoundedCornerShape(16.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    BoundedChatTextDisplay(
                        text = reasoning,
                        title = "思考过程",
                        streaming = streaming,
                        onRead = onRead,
                        entryKey = "$entryId:reasoning",
                        small = true,
                    )
                }
            }
        }
    }
}

private fun extractReasoningTailSnippet(raw: String): String {
    val lines = raw.lineSequence()
        .map { line ->
            line.trim()
                .removePrefix("#").removePrefix("##").removePrefix("###")
                .removePrefix("- ").removePrefix("* ").removePrefix("> ")
                .replace("**", "").replace("`", "")
                .trim()
        }
        .filter { it.isNotEmpty() }
        .toList()
    if (lines.isEmpty()) return ""
    return lines.takeLast(2).joinToString("\n").takeLast(140)
}

/**
 * #2 连续工具动作时间轴节点（Connected Tool Step Node）。
 */
data class ToolStepDescriptor(
    val toolName: String,
    val label: String,
    val icon: ImageVector,
    val connectTop: Boolean,
    val connectBottom: Boolean,
)

internal fun describeToolStep(
    call: ToolCall?,
    entry: ChatEntry,
    connectTop: Boolean,
    connectBottom: Boolean,
): ToolStepDescriptor? {
    if (call == null && entry.notice.isNullOrBlank() && entry.sources.isEmpty()) return null
    val name = call?.name.orEmpty()
    val argObj = call?.arguments?.let { raw -> runCatching { Json.parseToJsonElement(raw) as? JsonObject }.getOrNull() }
    return when (name) {
        "load_skill" -> {
            val id = argObj?.string("skill_id").orEmpty()
            val label = entry.notice ?: "已加载创作技能 ${id.ifBlank { "" }}".trim()
            ToolStepDescriptor(name, label, Icons.Outlined.Extension, connectTop, connectBottom)
        }
        "list_lab_artists", "propose_artist_lab" -> ToolStepDescriptor(
            name, entry.notice ?: "抽卡实验室", Icons.Outlined.Extension, connectTop, connectBottom,
        )
        "propose_skill" -> ToolStepDescriptor(
            name,
            entry.notice ?: "已生成创作技能建议",
            Icons.Outlined.Extension,
            connectTop,
            connectBottom,
        )
        "get_capabilities" -> ToolStepDescriptor(
            name,
            entry.notice ?: "已读取当前能力与画板状态",
            Icons.Default.Tune,
            connectTop,
            connectBottom,
        )
        "web_search" -> {
            val q = argObj?.string("query")?.take(28).orEmpty()
            val base = if (q.isNotEmpty()) "联网检索「$q」" else "联网检索设定资料"
            val suffix = entry.notice?.let { " · $it" }.orEmpty()
            ToolStepDescriptor(name, base + suffix, Icons.Default.TravelExplore, connectTop, connectBottom)
        }
        "read_webpage" -> {
            val rawUrl = argObj?.string("url").orEmpty()
            val host = runCatching { java.net.URI(rawUrl).host }.getOrNull().orEmpty().removePrefix("www.")
            val base = if (host.isNotEmpty()) "读取网页「$host」" else "读取网页正文"
            val suffix = entry.notice?.let { " · $it" }.orEmpty()
            ToolStepDescriptor(name, base + suffix, Icons.Outlined.Description, connectTop, connectBottom)
        }
        "propose_prompt_edit" -> ToolStepDescriptor(
            name,
            entry.notice ?: "已生成提示词修改建议",
            Icons.Default.EditNote,
            connectTop,
            connectBottom,
        )
        "list_comics", "read_comic", "create_or_append_comic", "mutate_comic", "letter_comic_page", "inspect_image" -> ToolStepDescriptor(
            name, entry.notice ?: "漫画与画面协作", Icons.Default.EditNote, connectTop, connectBottom,
        )
        "generate_image", "generate_comic_pages", "resume_comic", "inpaint_image" -> ToolStepDescriptor(
            name,
            entry.notice ?: if (entry.images.isNotEmpty()) "已完成 ${entry.images.size} 张图片生成" else "已提交图片生成任务",
            Icons.Default.Brush,
            connectTop,
            connectBottom,
        )
        else -> ToolStepDescriptor(
            name,
            entry.notice ?: "工具步骤已完成",
            Icons.Default.CheckCircleOutline,
            connectTop,
            connectBottom,
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ChatToolStepNode(
    descriptor: ToolStepDescriptor,
    sources: List<ChatSearchSource>,
) {
    val uriHandler = LocalUriHandler.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(IntrinsicSize.Min),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier.width(22.dp).fillMaxHeight(),
        ) {
            Box(
                modifier = Modifier
                    .width(1.5.dp)
                    .height(6.dp)
                    .background(
                        if (descriptor.connectTop) MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f)
                        else androidx.compose.ui.graphics.Color.Transparent
                    ),
            )
            Box(
                modifier = Modifier
                    .size(22.dp)
                    .background(MaterialTheme.colorScheme.surfaceContainerHigh, CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = descriptor.icon,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(13.dp),
                )
            }
            Box(
                modifier = Modifier
                    .width(1.5.dp)
                    .weight(1f)
                    .defaultMinSize(minHeight = 6.dp)
                    .background(
                        if (descriptor.connectBottom || sources.isNotEmpty()) {
                            MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f)
                        } else {
                            androidx.compose.ui.graphics.Color.Transparent
                        }
                    ),
            )
        }

        Column(
            modifier = Modifier
                .weight(1f)
                .padding(vertical = 3.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                text = descriptor.label,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (sources.isNotEmpty()) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    sources.forEach { source ->
                        if (ChatSearchTool.safeUrl(source.url) != null) {
                            Surface(
                                onClick = { runCatching { uriHandler.openUri(source.url) } },
                                shape = CircleShape,
                                color = MaterialTheme.colorScheme.surfaceContainerLow,
                                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f)),
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                                ) {
                                    Icon(
                                        Icons.Default.Public,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.size(13.dp),
                                    )
                                    Text(
                                        text = source.title.ifBlank { source.url },
                                        style = MaterialTheme.typography.labelSmall,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.widthIn(max = 210.dp),
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * #3 气泡原地变形编辑卡（Inline Morph Edit）：不弹全屏抽屉遮挡上下文，看着参考图原地改词重发。
 */
@Composable
internal fun ChatInlineEditCard(
    entry: ChatEntry,
    busy: Boolean,
    onCancel: () -> Unit,
    onSaveOnly: (String) -> Unit,
    onSaveAndResend: (String) -> Unit,
) {
    val isUser = entry.role == "user"
    var text by remember(entry.id) { mutableStateOf(entry.content) }
    val focusRequester = remember { FocusRequester() }
    val canSave = !busy && (text.isNotBlank() || (isUser && entry.attachments.isNotEmpty()))

    LaunchedEffect(entry.id) {
        runCatching { focusRequester.requestFocus() }
    }

    Surface(
        shape = RoundedCornerShape(22.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.45f)),
        modifier = Modifier
            .fillMaxWidth(if (isUser) 0.94f else 0.98f)
            .testTag("chat-inline-editor"),
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            OutlinedTextField(
                value = text,
                onValueChange = { text = it.take(64 * 1024) },
                modifier = Modifier
                    .fillMaxWidth()
                    .focusRequester(focusRequester)
                    .testTag("chat-inline-edit-input"),
                minLines = 2,
                maxLines = 8,
                label = { Text(if (isUser) "原地编辑消息" else "原地编辑回复上下文") },
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextButton(onClick = onCancel) {
                    Text("取消")
                }
                if (isUser) {
                    TextButton(
                        enabled = canSave,
                        onClick = { onSaveOnly(text) },
                    ) {
                        Text("仅保存")
                    }
                    Spacer(Modifier.width(4.dp))
                    Button(
                        enabled = canSave,
                        onClick = { onSaveAndResend(text) },
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                    ) {
                        Icon(Icons.Default.Send, null, Modifier.size(15.dp))
                        Spacer(Modifier.width(5.dp))
                        Text("重发并对比")
                    }
                } else {
                    FilledTonalButton(
                        enabled = canSave,
                        onClick = { onSaveOnly(text) },
                    ) {
                        Text("保存修改")
                    }
                }
            }
        }
    }
}

/**
 * #3 同楼层多版本切换胶囊（`< 2 / 3 >`）。
 */
data class TurnSiblingUi(
    val userEntryId: String,
    val currentIndex: Int,
    val totalCount: Int,
)

@Composable
internal fun ChatSiblingSwitcher(
    sibling: TurnSiblingUi,
    busy: Boolean,
    onSwitch: (Int) -> Unit,
    onTickHaptic: () -> Unit,
) {
    Surface(
        shape = CircleShape,
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = Modifier
            .height(28.dp)
            .testTag("chat-sibling-switcher"),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(horizontal = 2.dp),
        ) {
            IconButton(
                onClick = {
                    onTickHaptic()
                    onSwitch(sibling.currentIndex - 1)
                },
                enabled = !busy && sibling.currentIndex > 0,
                modifier = Modifier.size(26.dp).testTag("chat-sibling-prev"),
            ) {
                Icon(
                    Icons.AutoMirrored.Filled.KeyboardArrowLeft,
                    contentDescription = "上一版本",
                    modifier = Modifier.size(16.dp),
                )
            }
            Text(
                text = "${sibling.currentIndex + 1} / ${sibling.totalCount}",
                style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 2.dp),
            )
            IconButton(
                onClick = {
                    onTickHaptic()
                    onSwitch(sibling.currentIndex + 1)
                },
                enabled = !busy && sibling.currentIndex < sibling.totalCount - 1,
                modifier = Modifier.size(26.dp).testTag("chat-sibling-next"),
            ) {
                Icon(
                    Icons.AutoMirrored.Filled.KeyboardArrowRight,
                    contentDescription = "下一版本",
                    modifier = Modifier.size(16.dp),
                )
            }
        }
    }
}

/**
 * #3 左滑气泡快捷引用（Swipe-to-Quote）：阻尼左拉松手即可将当前消息摘录带入输入框。
 */
@Composable
internal fun SwipeToQuoteBox(
    enabled: Boolean,
    onQuote: () -> Unit,
    content: @Composable () -> Unit,
) {
    if (!enabled) {
        content()
        return
    }
    var dragPx by remember { mutableFloatStateOf(0f) }
    val animatedPx by animateFloatAsState(
        targetValue = dragPx,
        animationSpec = spring(dampingRatio = Spring.DampingRatioMediumBouncy, stiffness = Spring.StiffnessMediumLow),
        label = "swipe-quote-offset",
    )
    val density = LocalDensity.current
    val triggerPx = with(density) { 54.dp.toPx() }
    val maxPullPx = with(density) { 72.dp.toPx() }

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .pointerInput(enabled) {
                detectHorizontalDragGestures(
                    onDragEnd = {
                        if (-dragPx >= triggerPx) onQuote()
                        dragPx = 0f
                    },
                    onDragCancel = { dragPx = 0f },
                    onHorizontalDrag = { change, dragAmount ->
                        val next = (dragPx + dragAmount * 0.62f).coerceIn(-maxPullPx, 0f)
                        if (next != dragPx) {
                            change.consume()
                            dragPx = next
                        }
                    },
                )
            },
    ) {
        if (animatedPx < -6f) {
            val progress = (-animatedPx / triggerPx).coerceIn(0f, 1f)
            Box(
                modifier = Modifier
                    .align(Alignment.CenterEnd)
                    .padding(end = 8.dp)
                    .size(30.dp)
                    .alpha(progress)
                    .clip(CircleShape)
                    .background(
                        if (progress >= 1f) MaterialTheme.colorScheme.primaryContainer
                        else MaterialTheme.colorScheme.surfaceContainerHigh
                    ),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    Icons.AutoMirrored.Filled.Reply,
                    contentDescription = "引用追问",
                    tint = if (progress >= 1f) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(16.dp),
                )
            }
        }
        Box(
            modifier = Modifier.offset { IntOffset(animatedPx.roundToInt(), 0) },
        ) {
            content()
        }
    }
}

/**
 * #5 空对话冷启动「上下文建议胶囊」：结合当前画板状态与内置创作技能提供一键起点。
 */
@Composable
internal fun ChatZeroStateStarters(
    assistantName: String,
    boardPrompt: String,
    hasDraftAttachments: Boolean,
    onSelectStarter: (promptText: String, skillIdToPin: String?, openGallery: Boolean) -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 28.dp, bottom = 16.dp, start = 4.dp, end = 4.dp)
            .testTag("chat-zero-starters"),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(44.dp)
                    .background(MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.8f), CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    Icons.Default.AutoAwesome,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onPrimaryContainer,
                    modifier = Modifier.size(22.dp),
                )
            }
            Text(
                text = "和 ${assistantName.ifBlank { "绘伴" }} 一起构思画面",
                style = MaterialTheme.typography.titleMedium,
            )
            Text(
                text = "点选下方灵感可直接挂载对应创作 Skill 并填入输入框",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        Column(
            modifier = Modifier.widthIn(max = 460.dp).fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (boardPrompt.isNotBlank()) {
                StarterSuggestionCard(
                    icon = Icons.Default.Tune,
                    title = "润色我当前画板里的提示词",
                    subtitle = "当前画板：${boardPrompt.replace('\n', ' ').trim()}",
                    skillBadge = "Tag 精修",
                    onClick = {
                        onSelectStarter(
                            "请读取我当前生成面板的提示词，保留原有画师风格，帮我优化构图景别、服饰细节与光影层次，并生成改词建议卡。",
                            "tag-craft",
                            false,
                        )
                    },
                )
            }
            StarterSuggestionCard(
                icon = Icons.Default.ImageSearch,
                title = if (hasDraftAttachments) "拆解已选参考图的构图与光影 Tag" else "从画廊选参考图反推 NovelAI Tag",
                subtitle = "按主体、服饰材质、镜头与光影分层拆解，联动改词卡",
                skillBadge = "Tag 精修",
                onClick = {
                    onSelectStarter(
                        "请帮我仔细拆解这张图的人物特征、服饰材质、构图景别与光影氛围，转化为规范的英文 NovelAI 提示词。",
                        "tag-craft",
                        !hasDraftAttachments,
                    )
                },
            )
            StarterSuggestionCard(
                icon = Icons.Default.Groups,
                title = "规划双人同框互动与防串色坐标",
                subtitle = "自动拆分基础环境与独立角色槽位，隔离发色瞳色",
                skillBadge = "多角色编排",
                onClick = {
                    onSelectStarter(
                        "帮我设计一张双人互动构图（拆分独立角色槽位与坐标防止串色），主题是：",
                        "multi-character",
                        false,
                    )
                },
            )
            StarterSuggestionCard(
                icon = Icons.Default.Dashboard,
                title = "用 V5 画一页漫画",
                subtitle = "在一张图里安排分格、人物动作和对白",
                skillBadge = "整页漫画",
                onClick = {
                    onSelectStarter(
                        "请帮我用 NovelAI V5 画一页四格漫画，从上往下阅读，故事是：",
                        "v5-comic-page",
                        false,
                    )
                },
            )
            StarterSuggestionCard(
                icon = Icons.Default.BurstMode,
                title = "角色设定考据与连续差分 / 分镜",
                subtitle = "核实官方外貌服饰锚点，规划一组连贯动作或表情分镜",
                skillBadge = "考据与分镜",
                onClick = {
                    onSelectStarter(
                        "请帮我核对角色官方外貌与代表服饰锚点，并规划 4 张连贯分镜：",
                        "character-storyboard",
                        false,
                    )
                },
            )
        }
    }
}

@Composable
private fun StarterSuggestionCard(
    icon: ImageVector,
    title: String,
    subtitle: String,
    skillBadge: String,
    onClick: () -> Unit,
) {
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f)),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(36.dp)
                    .background(MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.65f), CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSecondaryContainer,
                    modifier = Modifier.size(18.dp),
                )
            }
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Medium,
                        modifier = Modifier.weight(1f, fill = false),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Surface(
                        shape = CircleShape,
                        color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.7f),
                    ) {
                        Text(
                            text = skillBadge,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                            modifier = Modifier.padding(horizontal = 7.dp, vertical = 1.dp),
                        )
                    }
                }
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
internal fun BoundedChatTextDisplay(
    text: String,
    title: String,
    streaming: Boolean,
    onRead: (String, String) -> Unit,
    entryKey: String = title,
    small: Boolean = false,
    markdown: Boolean = true,
    collapseChars: Int = ChatTextLayout.ASSISTANT_COLLAPSE_CHARS,
    previewChars: Int = ChatTextLayout.ASSISTANT_PREVIEW_CHARS,
) {
    var expandedInline by rememberSaveable(entryKey) { mutableStateOf(false) }
    val long = remember(text, collapseChars) { ChatTextLayout.isLong(text, collapseChars) }
    val collapsed = long && !expandedInline
    val visible = remember(text, collapsed, collapseChars, previewChars, markdown) {
        if (collapsed) ChatTextLayout.preview(text, collapseChars, previewChars, closeCodeFence = markdown) else text
    }
    val isUserBubble = !markdown && !small
    Column(Modifier.padding(horizontal = if (markdown && !small) 0.dp else 18.dp, vertical = if (markdown && !small) 8.dp else 14.dp)) {
        if (markdown) ChatMarkdownText(visible, streaming, small)
        else SelectionContainer { Text(visible, style = MaterialTheme.typography.bodyLarge) }
        if (streaming && collapsed) {
            Text(
                "正在回复 · ${text.length} 字",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 6.dp),
            )
        }
        if (long) {
            val actionColor = if (isUserBubble) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.primary
            val secondaryColor = if (isUserBubble) {
                MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.8f)
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            }
            Row(
                modifier = Modifier.padding(top = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (!streaming) {
                    TextButton(
                        onClick = { expandedInline = !expandedInline },
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                        colors = ButtonDefaults.textButtonColors(contentColor = actionColor),
                        modifier = Modifier.testTag("chat-expand-inline"),
                    ) {
                        Text(if (expandedInline) "收起部分内容" else "展开全部（${text.length} 字）")
                    }
                }
                TextButton(
                    onClick = { onRead(if (streaming) "已收到内容" else title, text) },
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                    colors = ButtonDefaults.textButtonColors(contentColor = secondaryColor),
                    modifier = Modifier.testTag("chat-read-full"),
                ) {
                    Text(if (streaming) "查看已收到内容（${text.length} 字）" else "全屏阅读")
                }
            }
        }
    }
}
