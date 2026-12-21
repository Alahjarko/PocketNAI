package net.pocketnai.ui.generate

import androidx.compose.ui.layout.onGloballyPositioned
import androidx.activity.compose.PredictiveBackHandler
import androidx.compose.animation.*
import androidx.compose.animation.core.SeekableTransitionState
import androidx.compose.animation.core.rememberTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import net.pocketnai.ui.home.LocalSheetProgress
import net.pocketnai.ui.home.collapseSheetOnTopPullDown
import net.pocketnai.ui.motion.rememberPocketHaptics
import kotlin.math.roundToInt

internal enum class GenerationPage(val title: String) {
    Prompt("生成设置"), Characters("角色库"), References("参考图"), Parameters("生成参数"),
}

@Composable
internal fun GenerationLinks(
    open: (GenerationPage) -> Unit,
    references: String,
    parameters: String,
    characters: String? = null,
) {
    val haptics = rememberPocketHaptics()
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        for (page in listOfNotNull(
            GenerationPage.Characters.takeIf { characters != null },
            GenerationPage.References,
            GenerationPage.Parameters,
        )) {
            val top = if (page == GenerationPage.Characters || characters == null && page == GenerationPage.References) 20.dp else 5.dp
            val bottom = if (page == GenerationPage.Parameters) 20.dp else 5.dp
            Surface(
                onClick = { haptics.tick(); open(page) },
                shape = RoundedCornerShape(top, top, bottom, bottom),
                color = MaterialTheme.colorScheme.surface,
                modifier = Modifier.fillMaxWidth().testTag("open-${page.name}"),
            ) {
                Row(
                    Modifier.heightIn(min = 52.dp).padding(horizontal = 14.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Icon(when (page) {
                        GenerationPage.Characters -> Icons.Outlined.Person
                        GenerationPage.References -> Icons.Outlined.PhotoLibrary
                        else -> Icons.Outlined.Tune
                    }, null, tint = MaterialTheme.colorScheme.primary)
                    Text(page.title, style = MaterialTheme.typography.titleSmall)
                    Text(
                        when (page) {
                            GenerationPage.Characters -> characters.orEmpty()
                            GenerationPage.References -> references
                            else -> parameters
                        },
                        modifier = Modifier.weight(1f),
                        textAlign = androidx.compose.ui.text.style.TextAlign.End,
                        style = MaterialTheme.typography.bodySmall,
                        maxLines = 2, overflow = TextOverflow.Ellipsis,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, Modifier.size(20.dp))
                }
            }
        }
    }
}

/** The peek row doubles as the pinned action bar. Only placement reads the drag fraction. */
@Composable
internal fun GenerationPages(
    expanded: Boolean,
    referenceSignal: Int = 0,
    referenceInfo: String? = null,
    actions: @Composable () -> Unit,
    content: @Composable ColumnScope.(GenerationPage, (GenerationPage) -> Unit) -> Unit,
) {
    val visual = LocalSheetProgress.current
    val focus = LocalFocusManager.current
    val saved = rememberSaveableStateHolder()
    var page by rememberSaveable { mutableStateOf(GenerationPage.Prompt) }
    var lastSignal by rememberSaveable { mutableIntStateOf(0) }
    val animation = remember { SeekableTransitionState(page) }
    val transition = rememberTransition(animation, label = "Generation page")
    val open: (GenerationPage) -> Unit = { target ->
        focus.clearFocus()
        page = target
    }
    val closed by remember(visual) { derivedStateOf { visual() == 0f } }
    LaunchedEffect(expanded, closed, referenceSignal) {
        if (expanded && lastSignal != referenceSignal) {
            lastSignal = referenceSignal
            if (referenceSignal != 0) open(GenerationPage.References)
        } else if (!expanded && closed) {
            page = GenerationPage.Prompt
        }
    }
    LaunchedEffect(page) { animation.animateTo(page) }
    PredictiveBackHandler(enabled = expanded && page != GenerationPage.Prompt) { events ->
        try {
            events.collect { animation.seekTo(it.progress.coerceIn(0f, 1f), GenerationPage.Prompt) }
            open(GenerationPage.Prompt)
        } catch (cancel: CancellationException) {
            withContext(NonCancellable) { animation.animateTo(page) }
            throw cancel
        }
    }

    Layout(
        modifier = Modifier.fillMaxSize().then(if (expanded) Modifier.imePadding() else Modifier).clipToBounds(),
        content = {
            Surface(color = MaterialTheme.colorScheme.surfaceContainerLow) {
                Column {
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = .5f))
                    actions()
                }
            }
            transition.AnimatedContent(
                transitionSpec = {
                    val direction = if (targetState == GenerationPage.Prompt) -1 else 1
                    (slideInHorizontally(tween(240)) { direction * it / 3 } + fadeIn(tween(180))) togetherWith
                        (slideOutHorizontally(tween(210)) { -direction * it / 4 } + fadeOut(tween(130)))
                },
            ) { current ->
                saved.SaveableStateProvider(current.name) {
                    val scroll = rememberScrollState()
                    val viewport = remember(scroll) { ReferenceViewport(scroll) }
                    Column(Modifier.fillMaxSize().testTag("generation-${current.name}")) {
                        if (current != GenerationPage.Prompt) {
                            Row(Modifier.fillMaxWidth().padding(horizontal = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                                IconButton(onClick = { open(GenerationPage.Prompt) }) {
                                    Icon(Icons.AutoMirrored.Filled.ArrowBack, "返回生成设置")
                                }
                                Text(current.title, style = MaterialTheme.typography.titleMedium)
                                if (current == GenerationPage.References && referenceInfo != null) {
                                    net.pocketnai.ui.common.InfoButton(referenceInfo, Modifier.padding(start = 8.dp))
                                }
                            }
                        }
                        Column(
                            Modifier.fillMaxSize().onGloballyPositioned { viewport.bounds = it }.collapseSheetOnTopPullDown(scroll)
                                .verticalScroll(scroll, enabled = expanded)
                                .padding(horizontal = 16.dp, vertical = 8.dp),
                            verticalArrangement = Arrangement.spacedBy(if (current == GenerationPage.Prompt) 6.dp else 12.dp),
                        ) { CompositionLocalProvider(LocalReferenceViewport provides viewport) { content(current, open) } }
                    }
                }
            }
        },
    ) { children, constraints ->
        val footer = children.first().measure(constraints.copy(minHeight = 0))
        val room = (constraints.maxHeight - footer.height).coerceAtLeast(0)
        val body = children.last().measure(constraints.copy(minHeight = room, maxHeight = room))
        layout(constraints.maxWidth, constraints.maxHeight) {
            val y = (room * visual()).roundToInt()
            if (y > 0) body.place(0, 0)
            footer.place(0, y, zIndex = 1f)
        }
    }
}
