package net.pocketnai.ui.generate

import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.ViewModelStore
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import net.pocketnai.ui.favorites.MaterialsScreen
import androidx.test.platform.app.InstrumentationRegistry
import com.google.common.truth.Truth.assertThat
import java.io.File
import java.util.UUID
import net.pocketnai.PocketNaiApplication
import net.pocketnai.data.openai.OpenAiImageSettings
import net.pocketnai.data.settings.*
import net.pocketnai.domain.model.CharacterPrompt
import net.pocketnai.domain.prompt.TagSuggestionSource
import net.pocketnai.testing.FakeBackgroundTasks
import net.pocketnai.ui.LocalAppContainer
import net.pocketnai.ui.PocketNaiPageFrame
import net.pocketnai.ui.Routes
import net.pocketnai.ui.home.GenerationSheetScaffold
import net.pocketnai.ui.openai.OpenAiImageSheet
import net.pocketnai.ui.openai.OpenAiImageViewModel
import net.pocketnai.ui.state.GenerationDraftStore
import net.pocketnai.ui.state.GenerationPreviewStore
import org.junit.After
import org.junit.Rule
import org.junit.Test

class GenerationPagesTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val base = InstrumentationRegistry.getInstrumentation().targetContext
    private val prefix = "pages-${UUID.randomUUID()}-"
    private val prefs = mutableSetOf<String>()
    private val isolated = object : ContextWrapper(base) {
        override fun getApplicationContext(): Context = this
        override fun getSharedPreferences(name: String, mode: Int): android.content.SharedPreferences {
            prefs.add(prefix + name)
            return super.getSharedPreferences(prefix + name, mode)
        }
    }
    private val states = ViewModelStore()
    private lateinit var nai: GenerateViewModel
    private var referenceSignal by mutableIntStateOf(0)

    @After fun cleanup() {
        compose.runOnIdle { states.clear() }
        prefs.forEach { base.deleteSharedPreferences(it) }
    }

    private fun open(openAi: Boolean = false, showMaterials: Boolean = false) {
        val container = (base.applicationContext as PocketNaiApplication).container
        lateinit var images: OpenAiImageViewModel
        compose.runOnUiThread {
            nai = GenerateViewModel(
                container.generationRepository, GenerationDraftStore(), GenerationPreviewStore(),
                GenerationDraftPreferences(isolated), TagSuggestionSource { _, _ -> emptyList() },
                container.referenceImageProcessor, container.imageMetadataInspector,
                container.accountBalanceRepository, SettingsStore(isolated), backgroundTasks = FakeBackgroundTasks(),
            )
            states.put("nai", nai)
            nai.onPromptChange("lighthouse, stars, golden light")
            if (openAi) {
                images = OpenAiImageViewModel(OpenAiImageSettings(isolated), container.openAiImageRepository,
                    container.referenceImageProcessor, nai, GenerationDraftStore(), backgroundTasks = FakeBackgroundTasks())
                states.put("oa", images)
            }
        }
        compose.setContent {
            CompositionLocalProvider(LocalAppContainer provides container) {
                MaterialTheme(colorScheme = androidx.compose.material3.lightColorScheme()) {
                    val nav = rememberNavController()
                    NavHost(nav, Routes.HOME) {
                        composable(Routes.MATERIALS) {
                            val library = remember { CharacterLibraryStore(isolated) }
                            PocketNaiPageFrame(nav, Routes.MATERIALS, true, false) {
                                MaterialsScreen(nai, false, onUse = {
                                    nai.requestExpandSheet()
                                    nav.popBackStack()
                                }, library = library)
                            }
                        }
                        composable(Routes.HOME) {
                            PocketNaiPageFrame(nav, Routes.HOME, true, false) {
                                val state by nai.state.collectAsState()
                                GenerationSheetScaffold(false, expandSignal = referenceSignal + state.expandSheetSignal, sheetContent = { expanded, drag ->
                                    if (openAi) OpenAiImageSheet(images, expanded, {}, drag)
                                    else GenerateSheet(nai, state.copy(referenceTabSignal = referenceSignal),
                                        expanded, true, null, {}, {}, headerDragModifier = drag)
                                }) { Text("画廊占位") }
                            }
                        }
                    }
                }
            }
        }
        compose.onNodeWithTag("bottom-navigation").assertIsDisplayed()
        if (showMaterials) {
            compose.onNodeWithText("素材").performClick()
            return
        }
        compose.onNodeWithContentDescription("展开生成设置").performClick()
        compose.onNodeWithTag("generation-Prompt").assertIsDisplayed()
        compose.onNodeWithTag("bottom-navigation").assertIsNotDisplayed()
    }

    private fun capture(name: String) {
        if (InstrumentationRegistry.getArguments().getString("drawerScreens") != "true") return
        val bitmap = compose.onRoot().captureToImage().asAndroidBitmap()
        File(base.getExternalFilesDir(null), "drawer-$name.png").outputStream().use {
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)
        }
        bitmap.recycle()
    }

    private fun visit(name: String) {
        compose.onNodeWithTag("open-$name").performScrollTo().performClick()
        compose.onNodeWithTag("generation-$name").assertIsDisplayed()
    }

    private fun back() {
        compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.waitForIdle()
    }

    @Test fun novelAiReturnsToPromptBeforeCollapsingAndHandlesReferenceOnce() {
        open()
        capture("prompt")
        if (base.resources.configuration.screenHeightDp >= 560 && base.resources.configuration.fontScale <= 1f) {
            compose.onNodeWithTag("open-Parameters").assertIsDisplayed()
        }
        visit("Parameters")
        capture("parameters")
        compose.onNodeWithText("生成").assertIsDisplayed()
        back()
        compose.onNodeWithTag("generation-Prompt").assertIsDisplayed()
        visit("Characters")
        capture("characters")
        compose.runOnIdle { nai.addSavedCharacter(SavedCharacter("守塔人", "yellow raincoat", "glasses")) }
        compose.onNodeWithText("角色 1").assertIsDisplayed()
        compose.onNodeWithContentDescription("返回生成设置").performClick()
        compose.onNodeWithText("lighthouse, stars, golden light").assertIsDisplayed()
        back()
        compose.onNodeWithContentDescription("展开生成设置").assertIsDisplayed()
        compose.onNodeWithTag("bottom-navigation").assertIsDisplayed()
        compose.runOnIdle { referenceSignal++ }
        compose.onNodeWithTag("generation-References").assertIsDisplayed()
        capture("references")
        back()
        back()
        compose.onNodeWithContentDescription("展开生成设置").performClick()
        compose.onNodeWithTag("generation-Prompt").assertIsDisplayed()
        compose.runOnIdle { assertThat(nai.state.value.params.characters.single().prompt).isEqualTo("yellow raincoat") }
    }

    @Test fun openAiDoesNotExposeNovelAiCharacters() {
        open(openAi = true)
        compose.onNodeWithTag("open-Characters").assertDoesNotExist()
        capture("openai")
        visit("References")
        compose.onNodeWithText("从历史选择").assertIsDisplayed()
        back()
        visit("Parameters")
        compose.onNodeWithText("模型").assertIsDisplayed()
    }

    @Test fun materialSelectionOpensTheDraftWithoutSubmitting() {
        val library = CharacterLibraryStore(isolated)
        library.save(SavedCharacter("守塔人", "yellow raincoat, red scarf", "glasses"))
        library.save(SavedCharacter("老渔夫", "navy knitted cap, white beard"))
        open(showMaterials = true)
        compose.onNodeWithText("老渔夫").assertIsDisplayed()
        capture("materials")
        compose.onNode(hasSetTextAction()).performTextReplacement("守塔")
        compose.onNodeWithText("老渔夫").assertDoesNotExist()
        compose.onNodeWithTag("apply-material").performClick()
        compose.onNodeWithTag("generation-Prompt").assertIsDisplayed()
        visit("Characters")
        compose.onNodeWithText("角色 1").assertIsDisplayed()
        compose.runOnIdle {
            val draft = nai.state.value
            assertThat(draft.params.characters.single().negativePrompt).isEqualTo("glasses")
            assertThat(draft.submissionRevision).isEqualTo(0)
        }
    }

    @Test fun libraryCopiesSurviveEditsAndRespectModelLimit() {
        val store = CharacterLibraryStore(isolated)
        val entry = SavedCharacter("守塔人", "raincoat", "glasses")
        store.save(entry)
        assertThat(CharacterLibraryStore(isolated).entries.value.single()).isEqualTo(entry)
        val first = entry.instantiate()
        assertThat(entry.instantiate().id).isNotEqualTo(first.id)
        store.save(entry.copy(prompt = "hat"))
        assertThat(store.entries.value.single().prompt).isEqualTo("hat")
        store.delete(entry)
        assertThat(CharacterLibraryStore(isolated).entries.value).isEmpty()
        assertThat(first.prompt).isEqualTo("raincoat")
        assertThat(first.negativePrompt).isEqualTo("glasses")
        open()
        compose.runOnIdle {
            val limit = CharacterPrompt.limitFor(nai.state.value.params.model)
            repeat(limit + 2) { nai.addSavedCharacter(entry) }
            assertThat(nai.state.value.params.characters.distinctBy { it.id }).hasSize(limit)
            assertThat(nai.state.value.params.characters).hasSize(limit)
        }
    }
}
