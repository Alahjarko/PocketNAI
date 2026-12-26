package net.pocketnai.ui.comic

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.MenuBook
import androidx.compose.material.icons.automirrored.outlined.Redo
import androidx.compose.material.icons.automirrored.outlined.Undo
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.*
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import net.pocketnai.data.comic.ComicStore
import net.pocketnai.domain.comic.*
import net.pocketnai.ui.LocalAppContainer
import net.pocketnai.ui.generate.GenerateViewModel
import net.pocketnai.ui.generate.HistoryImagePickerDialog
import net.pocketnai.ui.motion.GenerationOrb
import net.pocketnai.ui.safety.LocalSfwDisplay

@Composable
internal fun ComicScreen(
    generate: GenerateViewModel,
    connected: Boolean,
    store: ComicStore = LocalAppContainer.current.comicStore,
    initialBook: String? = null,
    pendingBookId: String? = null,
    onPendingBookHandled: () -> Unit = {},
    onAskAssistant: ((ComicBook?) -> Unit)? = null,
    onEditorOpenChanged: (Boolean) -> Unit = {},
    back: (() -> Unit)? = null,
) {
    val books by store.books.collectAsStateWithLifecycle()
    val error by store.error.collectAsStateWithLifecycle()
    var selected by rememberSaveable { mutableStateOf(initialBook) }
    var creating by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(pendingBookId) {
        if (pendingBookId != null) {
            selected = pendingBookId
            onPendingBookHandled()
        }
    }
    val book = books?.find { it.id == selected }
    LaunchedEffect(book != null) {
        onEditorOpenChanged(book != null)
    }
    val notices = remember { SnackbarHostState() }
    LaunchedEffect(error) {
        error?.let { notices.showSnackbar(it); store.error.compareAndSet(it, null) }
    }
    BackHandler(book != null) { selected = null }
    Scaffold(
        snackbarHost = { SnackbarHost(notices) },
        contentWindowInsets = if (back == null) WindowInsets(0, 0, 0, 0) else ScaffoldDefaults.contentWindowInsets,
    ) { padding ->
        Box(Modifier.padding(padding).fillMaxSize()) {
            if (books == null) {
                if (error == null) CircularProgressIndicator(Modifier.align(Alignment.Center))
                else if (back != null) TextButton(back, Modifier.align(Alignment.Center)) { Text("返回画廊") }
                else Text("漫画暂时不可用", Modifier.align(Alignment.Center), color = MaterialTheme.colorScheme.onSurfaceVariant)
            } else if (book == null) {
                Column(Modifier.fillMaxSize().padding(horizontal = 12.dp)) {
                    ComicBar("漫画", back) {
                        if (onAskAssistant != null) {
                            OutlinedButton(
                                onClick = { onAskAssistant(null) },
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                                modifier = Modifier.padding(end = 6.dp),
                            ) {
                                Icon(Icons.Outlined.AutoAwesome, null, Modifier.size(16.dp))
                                Text("绘伴编排", Modifier.padding(start = 4.dp))
                            }
                        }
                        FilledTonalButton({ creating = true }) {
                            Icon(Icons.Outlined.Add, null, Modifier.size(18.dp))
                            Text("新建漫画")
                        }
                    }
                    if (books.isNullOrEmpty()) {
                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            Column(
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(14.dp),
                            ) {
                                OutlinedCard({ creating = true }, Modifier.width(186.dp).aspectRatio(.72f)) {
                                    Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally,
                                        verticalArrangement = Arrangement.Center) {
                                        Icon(Icons.AutoMirrored.Outlined.MenuBook, null, Modifier.size(52.dp))
                                        Text("创建第一本漫画", Modifier.padding(top = 12.dp))
                                    }
                                }
                                if (onAskAssistant != null) {
                                    FilledTonalButton(onClick = { onAskAssistant(null) }) {
                                        Icon(Icons.Outlined.AutoAwesome, null, Modifier.size(18.dp))
                                        Text("让绘伴帮我编排漫画", Modifier.padding(start = 6.dp))
                                    }
                                }
                            }
                        }
                    } else LazyVerticalGrid(GridCells.Adaptive(144.dp), contentPadding = PaddingValues(8.dp),
                        horizontalArrangement = Arrangement.spacedBy(14.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                        items(books.orEmpty(), key = { it.id }) { item ->
                            Column(Modifier.clip(MaterialTheme.shapes.medium).clickable { selected = item.id }) {
                                ComicPaper(item.pages.first(), Modifier.fillMaxWidth().clip(MaterialTheme.shapes.medium))
                                Text(item.title, Modifier.padding(top = 6.dp), maxLines = 1, overflow = TextOverflow.Ellipsis,
                                    style = MaterialTheme.typography.titleMedium)
                                Text(
                                    "${item.pages.size} 页" + if (item.readingDirection == ReadingDirection.RTL) " · 右向左" else "",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
            } else key(book.id) {
                Editor(book, generate, connected, store, onAskAssistant = onAskAssistant?.let { ask -> { ask(book) } }) { selected = null }
            }
        }
    }
    if (creating) BookName("", { creating = false }) { title ->
        val new = ComicBook(title)
        store.save(new)
        selected = new.id
        creating = false
    }
}

@Composable
private fun ComicBar(
    title: String,
    back: (() -> Unit)?,
    onTitleClick: (() -> Unit)? = null,
    actions: @Composable RowScope.() -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .padding(vertical = if (back == null) 8.dp else 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (back != null) {
            IconButton(back) { Icon(Icons.AutoMirrored.Outlined.ArrowBack, "返回") }
        } else {
            Spacer(Modifier.width(4.dp))
        }
        Text(
            title,
            Modifier.weight(1f).then(if (onTitleClick != null) Modifier.clickable { onTitleClick() } else Modifier),
            style = if (back == null) MaterialTheme.typography.headlineSmall else MaterialTheme.typography.titleLarge,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        actions()
    }
}

@Composable
internal fun ImportComic(
    paths: List<String>, close: () -> Unit, store: ComicStore = LocalAppContainer.current.comicStore, open: (String) -> Unit,
) {
    val books by store.books.collectAsStateWithLifecycle()
    val notice by store.error.collectAsStateWithLifecycle()
    if (books != null) {
        BookName("", close) { title ->
            val book = ComicBook(title, pages = paths.map { ComicPage(fullArt = it, pageMode = PageMode.WHOLE_PAGE) })
            store.save(book)
            open(book.id)
        }
    } else if (notice != null) {
        AlertDialog(close, text = { Text(notice.orEmpty()) }, confirmButton = { TextButton(close) { Text("关闭") } })
    }
}

@Composable
private fun BookName(initial: String, close: () -> Unit, save: (String) -> Unit) {
    var name by rememberSaveable { mutableStateOf(initial) }
    AlertDialog(close, title = { Text(if (initial.isEmpty()) "新建漫画" else "重命名") },
        text = { OutlinedTextField(name, { name = it }, Modifier.testTag("comic-name"), singleLine = true, label = { Text("作品名") }) },
        confirmButton = { TextButton({ save(name.trim()) }, enabled = name.isNotBlank()) { Text("确定") } },
        dismissButton = { TextButton(close) { Text("取消") } })
}

@Composable
private fun MergeComic(target: ComicBook, store: ComicStore, close: () -> Unit) {
    val books by store.books.collectAsStateWithLifecycle()
    val rendering by store.rendering.collectAsStateWithLifecycle()
    val candidates = books.orEmpty().filter(target::canAppend)
    var choice by rememberSaveable(target.id) { mutableStateOf<String?>(null) }
    val source = candidates.find { it.id == choice }
    AlertDialog(close, title = { Text("合并漫画") }, text = {
        Column {
            Text("追加到《${target.title}》末尾", maxLines = 2, overflow = TextOverflow.Ellipsis)
            LazyColumn(Modifier.padding(vertical = 12.dp).heightIn(max = 300.dp)) {
                items(candidates, key = { it.id }) { item ->
                    val selected = item.id == choice
                    Surface({ choice = item.id }, shape = MaterialTheme.shapes.medium,
                        color = if (selected) MaterialTheme.colorScheme.secondaryContainer else androidx.compose.ui.graphics.Color.Transparent,
                        enabled = item.pages.none { it.id == rendering }) {
                        Row(Modifier.fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
                            ComicPaper(item.pages.first(), Modifier.width(42.dp).clip(MaterialTheme.shapes.small))
                            Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                                Text(item.title, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                Text("${item.pages.size} 页", style = MaterialTheme.typography.bodySmall)
                            }
                            RadioButton(selected, onClick = null)
                        }
                    }
                }
            }
            val existing = if (target.blankCover() == null) target.pages.size else 0
            val range = source?.let { "第 ${existing + 1}–${existing + it.pages.size} 页 · " }.orEmpty()
            Text(range + "保留来源作品", style = MaterialTheme.typography.bodySmall)
        }
    }, confirmButton = {
        TextButton({
            if (source != null && !store.mergeBooks(target, source)) store.error.value = "作品已变更，请重新选择"
            close()
        }, enabled = source != null && source.pages.none { it.id == rendering } && target.pages.none { it.id == rendering }) {
            Text(if (source == null) "追加" else "追加 ${source.pages.size} 页")
        }
    }, dismissButton = { TextButton(close) { Text("取消") } })
}

private enum class Tool { BookSettings, Script, Cast, Render, Rename, Merge, Transfer, DeletePage, DeleteBook }

private val comicUiJson = Json { ignoreUnknownKeys = true; encodeDefaults = true }

private val NullableToolSaver = Saver<Tool?, String>(
    save = { it?.name.orEmpty() },
    restore = { name -> Tool.entries.firstOrNull { it.name == name } },
)

private val NullableLetterSaver = Saver<Letter?, String>(
    save = { letter -> letter?.let { comicUiJson.encodeToString(it) }.orEmpty() },
    restore = { raw -> raw.takeIf { it.isNotEmpty() }?.let { runCatching { comicUiJson.decodeFromString<Letter>(it) }.getOrNull() } },
)

@Composable
private fun Editor(
    book: ComicBook,
    generate: GenerateViewModel,
    connected: Boolean,
    store: ComicStore,
    onAskAssistant: (() -> Unit)? = null,
    back: () -> Unit,
) {
    val index = book.pages.indexOfFirst { it.id == book.lastPage }.coerceAtLeast(0)
    val page = book.pages[index]
    val rendering by store.rendering.collectAsStateWithLifecycle()
    val historyMap by store.historyState.collectAsStateWithLifecycle()
    val history = historyMap[book.id]
    val locked = rendering == page.id
    var reading by rememberSaveable { mutableStateOf(false) }
    var options by remember { mutableStateOf(false) }
    var tool by rememberSaveable(book.id, stateSaver = NullableToolSaver) { mutableStateOf<Tool?>(null) }
    var lettering by rememberSaveable(book.id, stateSaver = NullableLetterSaver) { mutableStateOf<Letter?>(null) }
    var letterPanelOpen by rememberSaveable(book.id) { mutableStateOf(false) }
    var showLetterLayers by rememberSaveable(book.id) { mutableStateOf(false) }
    var liveDraftLetter by remember { mutableStateOf<Letter?>(null) }
    var picking by rememberSaveable(book.id) { mutableStateOf<Int?>(null) }
    val pageStripState = androidx.compose.foundation.lazy.rememberLazyListState(initialFirstVisibleItemIndex = index)

    val close = { tool = null }
    fun change(value: ComicPage) = store.save(book.edit(value))
    fun select(value: ComicPage) {
        letterPanelOpen = false
        lettering = null
        liveDraftLetter = null
        store.selectPage(book.id, value.id)
    }
    fun add(value: ComicPage) {
        val pages = book.pages.toMutableList().apply { add(index + 1, value) }
        store.save(book.copy(pages = pages, lastPage = value.id))
    }

    if (reading) {
        ComicReader(book = book, initialIndex = index) { lastRead ->
            select(lastRead)
            reading = false
        }
        return
    }

    BackHandler(letterPanelOpen) {
        letterPanelOpen = false
        lettering = null
        liveDraftLetter = null
    }

    // Merge live-editing bubble onto canvas for real-time visual preview while editing
    val displayPage = remember(page, liveDraftLetter, letterPanelOpen, showLetterLayers) {
        val draft = liveDraftLetter
        if (!letterPanelOpen || showLetterLayers || draft == null || draft.text.isBlank()) page
        else if (page.letters.any { it.id == draft.id }) page.withLetter(draft)
        else page.copy(letters = page.letters + draft)
    }

    Column(Modifier.fillMaxSize()) {
        ComicBar(book.title, back, onTitleClick = { if (!locked) tool = Tool.BookSettings }) {
            IconButton(
                onClick = { store.undoEdit(book.id) },
                enabled = !locked && history?.canUndo == true,
            ) { Icon(Icons.AutoMirrored.Outlined.Undo, "撤销") }
            IconButton(
                onClick = { store.redoEdit(book.id) },
                enabled = !locked && history?.canRedo == true,
            ) { Icon(Icons.AutoMirrored.Outlined.Redo, "重做") }
            IconButton({ reading = true }) { Icon(Icons.AutoMirrored.Outlined.MenuBook, "阅读") }
            ExportMenu(book, page, store)
            Box {
                IconButton({ options = true }) { Icon(Icons.Outlined.MoreVert, "作品菜单") }
                DropdownMenu(options, { options = false }) {
                    fun choose(action: Tool) { options = false; tool = action }
                    if (onAskAssistant != null) {
                        DropdownMenuItem(
                            text = { Text("交给绘伴续写 / 排字") },
                            leadingIcon = { Icon(Icons.Outlined.AutoAwesome, null) },
                            onClick = {
                                options = false
                                onAskAssistant()
                            },
                        )
                        HorizontalDivider()
                    }
                    DropdownMenuItem({ Text("全书设定") }, { choose(Tool.BookSettings) }, enabled = !locked)
                    DropdownMenuItem({ Text("重命名") }, { choose(Tool.Rename) })
                    DropdownMenuItem({ Text("合并漫画") }, { choose(Tool.Merge) },
                        enabled = book.pages.none { it.id == rendering } && store.books.value.orEmpty().any(book::canAppend))
                    book.arrangement?.let { edit ->
                        if (edit.after == book.pages.map { it.id }) DropdownMenuItem({ Text("撤销上次${edit.action}") }, {
                            options = false
                            if (!store.undoArrangement(book)) store.error.value = "页面或来源作品已变更，无法安全撤销"
                        }, enabled = book.pages.none { it.id == rendering })
                    }
                    DropdownMenuItem({ Text("复制本页") }, {
                        options = false
                        add(page.copy(id = java.util.UUID.randomUUID().toString()))
                    })
                    DropdownMenuItem({ Text("移至其他漫画") }, { choose(Tool.Transfer) },
                        enabled = !locked && store.books.value.orEmpty().any { it.canInsert(book, listOf(page)) })
                    DropdownMenuItem({ Text("前移一页") }, {
                        options = false; store.reorder(book, index, index - 1)
                    }, enabled = index > 0)
                    DropdownMenuItem({ Text("后移一页") }, {
                        options = false; store.reorder(book, index, index + 1)
                    }, enabled = index < book.pages.lastIndex)
                    HorizontalDivider()
                    DropdownMenuItem({ Text("删除本页") }, { choose(Tool.DeletePage) },
                        enabled = book.pages.size > 1 && !locked)
                    DropdownMenuItem(
                        { Text("删除作品", color = MaterialTheme.colorScheme.error) },
                        { choose(Tool.DeleteBook) },
                        enabled = book.pages.none { it.id == rendering },
                    )
                }
            }
        }

        Box(
            Modifier
                .fillMaxWidth()
                .weight(if (letterPanelOpen) 0.36f else 1f)
                .background(MaterialTheme.colorScheme.surfaceContainer)
                .padding(horizontal = 12.dp, vertical = 8.dp),
            contentAlignment = Alignment.Center,
        ) {
            AnimatedContent(page.id, label = "comic-page") { id ->
                val current = if (id == page.id) displayPage else (book.pages.find { it.id == id } ?: page)
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    ComicPaper(
                        page = current,
                        modifier = Modifier.testTag("comic-paper"),
                        pick = if (locked) null else { i -> picking = i },
                        edit = if (locked) null else { value ->
                            lettering = value
                            showLetterLayers = false
                            letterPanelOpen = true
                        },
                        move = { moved ->
                            if (letterPanelOpen && !showLetterLayers && liveDraftLetter?.id == moved.id) {
                                lettering = moved
                                liveDraftLetter = moved
                            }
                            store.moveLetter(book.id, current.id, moved)
                        },
                    )
                }
            }
            if (locked) Surface(shape = MaterialTheme.shapes.extraLarge, tonalElevation = 6.dp) {
                GenerationOrb(Modifier.padding(18.dp).size(46.dp))
            }
        }

        if (letterPanelOpen) {
            Box(Modifier.fillMaxWidth().weight(0.64f)) {
                LetteringDockedPanel(
                    page = page,
                    editing = lettering,
                    showLayers = showLetterLayers,
                    onDraftChange = { liveDraftLetter = it },
                    onSelectLayer = { chosen ->
                        lettering = chosen
                        showLetterLayers = false
                    },
                    onNewLayer = {
                        lettering = Letter("", y = (.17f + page.letters.size * .16f) % .9f)
                        showLetterLayers = false
                    },
                    onToggleLayers = { showLetterLayers = it },
                    onDeleteLayer = { target ->
                        change(page.copy(letters = page.letters.filterNot { it.id == target.id }))
                        if (lettering?.id == target.id) {
                            lettering = null
                            liveDraftLetter = null
                            showLetterLayers = page.letters.size > 1
                            if (page.letters.size <= 1) letterPanelOpen = false
                        }
                    },
                    onCommit = { committed ->
                        val isExisting = page.letters.any { it.id == committed.id }
                        change(if (isExisting) page.withLetter(committed) else page.copy(letters = page.letters + committed))
                        lettering = null
                        liveDraftLetter = null
                        letterPanelOpen = false
                    },
                    onClose = {
                        lettering = null
                        liveDraftLetter = null
                        letterPanelOpen = false
                    },
                )
            }
        } else {
            Row(
                Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text("第 ${index + 1} / ${book.pages.size} 页", style = MaterialTheme.typography.labelLarge, modifier = Modifier.weight(1f))
                if (book.readingDirection == ReadingDirection.RTL) {
                    Surface(shape = RoundedCornerShape(6.dp), color = MaterialTheme.colorScheme.secondaryContainer) {
                        Text("右向左", style = MaterialTheme.typography.labelSmall, modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp))
                    }
                }
                // Explicit non-destructive mode switch pill — replaces hidden ⋮ -> 返回分格排版!
                Surface(
                    onClick = {
                        if (!locked) {
                            val nextMode = if (page.isWholePage) PageMode.MULTI_PANEL else PageMode.WHOLE_PAGE
                            change(page.switchPageMode(nextMode))
                        }
                    },
                    shape = RoundedCornerShape(50),
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    modifier = Modifier.testTag("comic-mode-pill"),
                ) {
                    Row(
                        Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text(
                            when {
                                !page.isWholePage -> "分格 · ${page.layout.title}"
                                page.bakedLetters -> "整页 · V5 出字"
                                else -> "整页 · ${page.layout.title}"
                            },
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.primary,
                        )
                        Icon(Icons.Outlined.SwapHoriz, "切换整页与分格模式", Modifier.size(14.dp), tint = MaterialTheme.colorScheme.primary)
                    }
                }
            }
            Row(Modifier.fillMaxWidth().padding(horizontal = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                PageStrip(book, index, store, Modifier.weight(1f), ::select, strip = pageStripState)
                IconButton({ add(book.newPage(after = page)) }) {
                    Icon(Icons.Outlined.Add, "添加页")
                }
            }
            Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                ToolButton(Icons.Outlined.Dashboard, "分镜", !locked) { tool = Tool.Script }
                ToolButton(Icons.Outlined.People, "角色", !locked) { tool = Tool.Cast }
                ToolButton(Icons.Outlined.ChatBubbleOutline, "排字", !locked) {
                    lettering = Letter("", y = (.17f + page.letters.size * .16f) % .9f)
                    showLetterLayers = false
                    letterPanelOpen = true
                }
                ToolButton(Icons.Outlined.PhotoLibrary, "画面", !locked) {
                    picking = if (page.isWholePage) -1 else (page.blankPanelIndices().firstOrNull() ?: 0)
                }
                Button(
                    onClick = { tool = Tool.Render },
                    enabled = !locked && page.hasScene && rendering == null,
                    contentPadding = PaddingValues(horizontal = 16.dp),
                ) { Text("生成") }
            }
        }
    }

    when (tool) {
        Tool.BookSettings -> BookSettingsSheet(book, close, store::save)
        Tool.Merge -> MergeComic(book, store, close)
        Tool.Transfer -> key(book.id) { TransferPage(book, index, store, close) }
        Tool.Script -> ScriptSheet(book, page, close, openBookSettings = { tool = Tool.BookSettings }, save = store::save)
        Tool.Cast -> CastSheet(page, close, ::change)
        Tool.Render -> RenderSheet(book, page, generate, connected, close)
        Tool.Rename -> BookName(book.title, close) { store.save(book.copy(title = it)); close() }
        Tool.DeleteBook, Tool.DeletePage -> {
            val whole = tool == Tool.DeleteBook
            AlertDialog(close, title = { Text(if (whole) "删除《${book.title}》？" else "删除第 ${index + 1} 页？") },
                confirmButton = { TextButton({
                    if (whole) { back(); store.delete(book.id) } else {
                        val rest = book.pages - page
                        store.save(book.copy(pages = rest, lastPage = rest[index.coerceAtMost(rest.lastIndex)].id))
                    }
                    close()
                }) { Text("删除", color = MaterialTheme.colorScheme.error) } },
                dismissButton = { TextButton(close) { Text("取消") } })
        }
        null -> Unit
    }

    picking?.let { i ->
        HistoryImagePickerDialog(onPick = { path ->
            change(
                if (i < 0 || page.isWholePage) page.withWholeImage(path, baked = false)
                else page.withPanelImage(i, path),
            )
            picking = null
        }, onDismiss = { picking = null })
    }
}

@Composable
private fun RowScope.ToolButton(icon: ImageVector, label: String, enabled: Boolean, click: () -> Unit) {
    TextButton(click, Modifier.weight(1f), enabled = enabled, contentPadding = PaddingValues(2.dp)) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Icon(icon, null, Modifier.size(22.dp))
            Text(label, style = MaterialTheme.typography.labelMedium)
        }
    }
}

@Composable
private fun ExportMenu(book: ComicBook, page: ComicPage, store: ComicStore) {
    val container = LocalAppContainer.current
    val files = container.fileStore
    val sfw = LocalSfwDisplay.current
    val context = LocalContext.current
    val resolver = context.contentResolver
    val scope = rememberCoroutineScope()
    var open by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }

    fun pageIssue(item: ComicPage): String? {
        if (item.paths.any { it.isBlank() }) return "尚未填图"
        if (item.paths.any { sfw.masks(files.resolve(it)) }) return "受 SFW 保护"
        return null
    }
    fun valid(item: ComicPage) = pageIssue(item) == null

    val currentIssue = pageIssue(page)
    val bookIssues = book.pages.mapIndexedNotNull { idx, item ->
        pageIssue(item)?.let { "第 ${idx + 1} 页$it" }
    }
    val bookIssueSummary = when {
        bookIssues.isEmpty() -> null
        bookIssues.size <= 2 -> bookIssues.joinToString("、")
        else -> "${bookIssues.take(2).joinToString("、")} 等 ${bookIssues.size} 页不可导出"
    }

    fun writeStream(uri: android.net.Uri?, kind: String) {
        if (uri == null) return
        val pages = if (kind == "png") listOf(page) else book.pages
        if (!pages.all(::valid)) return
        saving = true
        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    requireNotNull(resolver.openOutputStream(uri)).use { out ->
                        when (kind) {
                            "png" -> exportComic(pages, false, files::resolve, out)
                            "pdf" -> exportComic(pages, true, files::resolve, out)
                            "zip" -> exportComicZip(book.title, pages, files::resolve, out)
                        }
                    }
                }
                store.error.value = when (kind) {
                    "png" -> "已导出本页 PNG"
                    "pdf" -> "已导出整本 PDF"
                    else -> "已导出整本图片包 (ZIP)"
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                store.error.value = "导出失败，请检查画面文件和存储空间"
            } finally {
                saving = false
            }
        }
    }

    val png = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("image/png")) { writeStream(it, "png") }
    val pdf = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/pdf")) { writeStream(it, "pdf") }
    val zip = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { writeStream(it, "zip") }

    Box {
        IconButton({ open = true }, enabled = !saving) { Icon(Icons.Outlined.FileDownload, "导出") }
        DropdownMenu(open, { open = false }) {
            DropdownMenuItem(
                text = {
                    Column {
                        Text("本页 PNG")
                        if (currentIssue != null) Text("本页$currentIssue", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                    }
                },
                onClick = {
                    open = false
                    if (currentIssue != null) store.error.value = "本页$currentIssue，暂时无法导出"
                    else png.launch("${book.title}-${book.pages.indexOf(page) + 1}.png")
                },
            )
            DropdownMenuItem(
                text = {
                    Column {
                        Text("整本 PDF")
                        if (bookIssueSummary != null) Text(bookIssueSummary, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                    }
                },
                onClick = {
                    open = false
                    if (bookIssueSummary != null) store.error.value = "无法导出：$bookIssueSummary"
                    else pdf.launch("${book.title}.pdf")
                },
            )
            DropdownMenuItem(
                text = {
                    Column {
                        Text("整本图片包 (ZIP)")
                        if (bookIssueSummary != null) Text(bookIssueSummary, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                    }
                },
                onClick = {
                    open = false
                    if (bookIssueSummary != null) store.error.value = "无法导出：$bookIssueSummary"
                    else zip.launch("${book.title}.zip")
                },
            )
            DropdownMenuItem(
                text = {
                    Column {
                        Text("批量保存到相册")
                        if (bookIssueSummary != null) Text(bookIssueSummary, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                    }
                },
                onClick = {
                    open = false
                    if (bookIssueSummary != null) {
                        store.error.value = "无法保存：$bookIssueSummary"
                        return@DropdownMenuItem
                    }
                    saving = true
                    scope.launch {
                        try {
                            val (saved, fail) = exportComicToGallery(
                                bookTitle = book.title,
                                pages = book.pages,
                                resolve = files::resolve,
                                exporter = container.mediaStoreExporter,
                                cacheDir = context.cacheDir,
                            )
                            store.error.value = when {
                                fail == null -> "已保存全部 $saved 页到系统相册"
                                saved > 0 -> "已保存 $saved / ${book.pages.size} 页：$fail"
                                else -> fail
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } finally {
                            saving = false
                        }
                    }
                },
            )
        }
    }
}
