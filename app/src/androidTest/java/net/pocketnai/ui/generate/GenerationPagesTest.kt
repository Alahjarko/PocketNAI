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
import net.pocketnai.domain.model.GenerationDraft
import net.pocketnai.domain.model.ImageModel
import net.pocketnai.domain.image.PreparedReference
import net.pocketnai.domain.model.DirectorReferenceKind
import net.pocketnai.domain.model.ReferenceRole
import net.pocketnai.domain.model.AvatarCrop
import net.pocketnai.domain.image.ReferenceSource
import net.pocketnai.core.Outcome
import androidx.compose.ui.semantics.SemanticsActions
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

    private lateinit var images: OpenAiImageViewModel

    private fun open(openAi: Boolean = false, showMaterials: Boolean = false) {
        val container = (base.applicationContext as PocketNaiApplication).container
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
        var navHost: androidx.navigation.NavHostController? = null
        compose.setContent {
            CompositionLocalProvider(LocalAppContainer provides container) {
                MaterialTheme(colorScheme = androidx.compose.material3.lightColorScheme()) {
                    val nav = rememberNavController()
                    SideEffect { navHost = nav }
                    val library = remember { CharacterLibraryStore(isolated) }
                    NavHost(nav, Routes.HOME) {
                        composable(Routes.MATERIALS) {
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
                                        expanded, true, null, {}, {}, headerDragModifier = drag, characterLibrary = library)
                                }) { Text("画廊占位") }
                            }
                        }
                    }
                }
            }
        }
        compose.onNodeWithTag("bottom-navigation").assertIsDisplayed()
        compose.onNodeWithText("漫画").assertIsDisplayed()
        compose.onNodeWithText("素材").assertDoesNotExist()
        if (showMaterials) {
            compose.runOnUiThread { checkNotNull(navHost).navigate(Routes.MATERIALS) }
            compose.waitForIdle()
            return
        }
        compose.onNodeWithContentDescription("展开生成设置").performClick()
        compose.onNodeWithTag("generation-Prompt").assertIsDisplayed()
        compose.onNodeWithTag("bottom-navigation").assertIsNotDisplayed()
    }

    private fun capture(name: String, target: SemanticsNodeInteraction = compose.onRoot()) {
        if (InstrumentationRegistry.getArguments().getString("drawerScreens") != "true") return
        val bitmap = target.captureToImage().asAndroidBitmap()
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

    @Test fun preciseDragPreservesCharacterBindings() {
        open()
        val refs = compose.runOnIdle {
            nai.onModelSelected(ImageModel.V5_FULL)
            repeat(2) { i ->
                val role = SavedCharacter("灯塔$i", "keeper $i", photo = CharacterPhoto(
                    PreparedReference("references/$i.png", 600, 900, 100L, "test-$i")))
                assertThat(nai.addSavedCharacter(role)).isNull()
            }
            nai.state.value.directorReferences
        }
        visit("References")
        val thumb = compose.onNodeWithTag("reference-drag-${refs[0].id}")
        thumb.performScrollTo().assertIsDisplayed()
        compose.mainClock.autoAdvance = false
        try {
            thumb.performTouchInput { down(center); advanceEventTime(750); moveBy(androidx.compose.ui.geometry.Offset(0f, 1f)) }
            compose.mainClock.advanceTimeBy(750)
            thumb.performTouchInput { moveBy(androidx.compose.ui.geometry.Offset(0f, height * 4.5f)) }
            compose.mainClock.advanceTimeBy(500)
            thumb.performTouchInput { up() }
        } finally { compose.mainClock.autoAdvance = true }
        compose.runOnIdle {
            assertThat(nai.state.value.activeReferences.map { it.ownerCharacterId })
                .isEqualTo(refs.reversed().map { it.ownerCharacterId })
        }
        compose.onNodeWithTag("generation-References").assertIsDisplayed()
    }

    @Test fun openAiDragReordersActualDraftAndDoesNotDismissSheet() {
        open(openAi = true)
        val refs = (0..4).map { i ->
            net.pocketnai.domain.model.ReferenceImage("drag$i", ReferenceRole.IMG2IMG, i, "fixture$i.png",
                60, 60, 12, "image$i", 1)
        }
        compose.runOnIdle { images.restore(images.state.value.draft.params, refs) }
        visit("References")
        val thumb = compose.onNodeWithTag("reference-drag-drag0")
        compose.mainClock.autoAdvance = false
        try {
            thumb.performTouchInput { down(center); advanceEventTime(750); moveBy(androidx.compose.ui.geometry.Offset(1f, 0f)) }
            compose.mainClock.advanceTimeBy(750)
            thumb.performTouchInput { moveBy(androidx.compose.ui.geometry.Offset(width.toFloat(), 0f)) }
            compose.mainClock.advanceTimeBy(200)
            thumb.performTouchInput { up() }
        } finally { compose.mainClock.autoAdvance = true }
        compose.runOnIdle {
            assertThat(images.state.value.draft.references.map { it.id })
                .containsExactly("drag1", "drag0", "drag2", "drag3", "drag4").inOrder()
        }
        compose.onNodeWithTag("generation-References").assertIsDisplayed()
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

    private fun fixturePhoto(asset: String): CharacterPhoto = kotlinx.coroutines.runBlocking {
        val container = (base.applicationContext as PocketNaiApplication).container
        val input = File(base.cacheDir, "$prefix.webp")
        try {
            base.assets.open("artist-lab/previews/$asset.webp").use { source ->
                input.outputStream().use { source.copyTo(it) }
            }
            val result = container.referenceImageProcessor.import(
                ReferenceSource.PickedUri(android.net.Uri.fromFile(input).toString()), null,
            )
            CharacterPhoto((result as Outcome.Success).value)
        } finally { input.delete() }
    }

    @Test fun portraitEditorKeepsTheWholeReferenceAndBindsItToTheRole() {
        val store = CharacterLibraryStore(isolated)
        val photo = fixturePhoto("06f779af7edf7fd0-0")
        val entry = SavedCharacter("月见", "long hair, white ribbon", "glasses", photo = photo)
        store.save(entry)
        store.save(SavedCharacter("风铃", "silver hair, blue ribbon",
            photo = fixturePhoto("062f563e29926b94-0").copy(crop = AvatarCrop(.53f, .2f, 2.7f), precise = false)))
        open(showMaterials = true)
        compose.onNodeWithContentDescription("编辑月见").performClick()
        compose.onNodeWithText("调整头像").performScrollTo().performClick()
        compose.onNodeWithTag("avatar-zoom").performSemanticsAction(SemanticsActions.SetProgress) { it(2.4f) }
        compose.onNodeWithTag("avatar-viewport").performTouchInput {
            swipe(center, center.copy(x = center.x * .68f, y = center.y * 1.27f))
        }
        capture("crop", compose.onNode(hasAnyDescendant(hasTestTag("avatar-viewport")) and isDialog()))
        compose.onNodeWithText("使用头像").performClick()
        capture("photo-editor", compose.onNode(isDialog()))
        compose.onNodeWithText("保存").performClick()
        val saved = CharacterLibraryStore(isolated)
        val edited = saved.entries.value.single { it.id == entry.id }
        val portrait = requireNotNull(edited.photo)
        assertThat(portrait.image).isEqualTo(photo.image)
        assertThat(portrait.crop.zoom).isWithin(.01f).of(2.4f)
        assertThat(portrait.crop.x).isGreaterThan(.5f)
        assertThat(portrait.crop.y).isLessThan(.5f)
        assertThat(saved.liveReferencePaths()).contains(photo.image.relativePath)
        capture("portraits")
        compose.onNodeWithText("带 Precise 添加").performClick()
        compose.waitUntil(5_000) { nai.state.value.directorReferences.isNotEmpty() }
        compose.onNodeWithTag("generation-Prompt").assertIsDisplayed()
        visit("Characters")
        capture("role-library")
        back()
        visit("References")
        compose.onNodeWithText("Precise (1)").assertIsSelected()
        capture("role-reference")
        compose.runOnIdle {
            val state = nai.state.value
            val ref = state.activeReferences.single()
            assertThat(state.referenceSource).isNull()
            assertThat(state.vibeReferences).isEmpty()
            assertThat(ref.role).isEqualTo(ReferenceRole.DIRECTOR)
            assertThat(ref.directorKind).isEqualTo(DirectorReferenceKind.CHARACTER)
            assertThat(ref.ownerCharacterId).isEqualTo(state.params.characters.single().id)
            assertThat(ref.sha256).isEqualTo(photo.image.sha256)
            assertThat(ref.relativePath).isEqualTo(photo.image.relativePath)
            assertThat(ref.width).isEqualTo(photo.image.width)
            assertThat(ref.height).isEqualTo(photo.image.height)
            assertThat(state.submissionRevision).isEqualTo(0)
            val draft = GenerationDraft(state.params, state.promptTemplate, state.negativeTemplate, state.allReferences)
            val decoded = requireNotNull(GenerationDraftCodec.decode(GenerationDraftCodec.encode(draft)))
            assertThat(decoded.references.single().ownerCharacterId).isEqualTo(decoded.params.characters.single().id)
            assertThat(nai.addSavedCharacter(edited)).isNotNull()
            assertThat(nai.state.value.params.characters).hasSize(1)
            saved.delete(edited)
            assertThat(saved.liveReferencePaths()).doesNotContain(photo.image.relativePath)
            assertThat(nai.state.value.directorReferences.single()).isEqualTo(ref)
            nai.removeCharacter(0)
            assertThat(nai.state.value.directorReferences).isEmpty()
            assertThat(nai.addSavedCharacter(saved.entries.value.single())).isNull()
            assertThat(nai.state.value.params.characters).hasSize(1)
            assertThat(nai.state.value.directorReferences).isEmpty()
        }
    }

    @Test fun attachedPreciseDoesNotReplaceVibeAndMissingPhotoNeedsExplicitFallback() {
        val photo = fixturePhoto("062f563e29926b94-0")
        val entry = SavedCharacter("风铃", "silver hair", photo = photo)
        CharacterLibraryStore(isolated).save(entry.copy(photo = photo.copy(
            image = photo.image.copy(relativePath = "references/$prefix-missing.png"))))
        open(showMaterials = true)
        compose.onNodeWithText("带 Precise 添加").performClick()
        compose.waitUntil(5_000) { compose.onAllNodesWithText("仅添加提示词").fetchSemanticsNodes().isNotEmpty() }
        compose.runOnIdle { assertThat(nai.state.value.params.characters).isEmpty() }
        compose.onNodeWithText("仅添加提示词").performClick()
        compose.onNodeWithTag("generation-Prompt").assertIsDisplayed()
        compose.runOnIdle {
            assertThat(nai.state.value.params.characters).hasSize(1)
            assertThat(nai.state.value.directorReferences).isEmpty()
            nai.onVibeReferencePicked(ReferenceSource.LocalPath(photo.image.relativePath))
        }
        compose.waitUntil(5_000) { !nai.state.value.referenceBusy }
        compose.runOnIdle {
            val vibe = nai.state.value.vibeReferences.single()
            assertThat(nai.addSavedCharacter(entry)).contains("Vibe")
            assertThat(nai.state.value.vibeReferences.single()).isEqualTo(vibe)
            assertThat(nai.state.value.params.characters).hasSize(1)
        }
    }

    @Test fun preciseAloneCanSaveAndGenerateAndTracksTheSwitch() {
        val picture = fixturePhoto("062f563e29926b94-0")
        val store = CharacterLibraryStore(isolated)
        val role = SavedCharacter("风铃", photo = picture)
        store.save(role)
        assertThat(CharacterLibraryStore(isolated).entries.value.single()).isEqualTo(role)
        open(showMaterials = true)
        compose.runOnIdle { nai.onPromptChange("") }
        compose.onNodeWithContentDescription("编辑风铃").performClick()
        compose.onNodeWithText("保存").assertIsEnabled()
        compose.onNodeWithTag("role-precise").performScrollTo().performClick()
        compose.onNodeWithText("保存").assertIsNotEnabled()
        compose.onNodeWithTag("role-precise").performClick()
        compose.onNodeWithText("保存").assertIsEnabled().performClick()
        compose.onNodeWithText("带 Precise 添加").performClick()
        compose.waitUntil(5_000) { nai.state.value.directorReferences.isNotEmpty() }
        compose.onNodeWithText("生成").assertIsEnabled()
        compose.runOnIdle {
            val state = nai.state.value
            assertThat(state.params.characters.single().isBlank).isTrue()
            assertThat(state.canGenerate).isTrue()
            assertThat(state.activeReferences.single().sha256).isEqualTo(picture.image.sha256)
            assertThat(state.canAddSavedCharacter(role)).isFalse()
            assertThat(state.submissionRevision).isEqualTo(0)
        }
        visit("Characters")
        compose.onNodeWithContentDescription("保存角色到角色库").assertIsEnabled().performClick()
        compose.onNodeWithText("保存").assertIsNotEnabled()
        compose.onNodeWithTag("role-name").performScrollTo().performTextInput("second")
        compose.onNodeWithText("保存").assertIsEnabled().performClick()
        compose.waitForIdle()
        val duplicate = CharacterLibraryStore(isolated).entries.value.single { it.name == "second" }
        assertThat(duplicate.prompt).isEmpty()
        assertThat(duplicate.negativePrompt).isEmpty()
        assertThat(duplicate.photo?.image).isEqualTo(picture.image)
        compose.runOnIdle {
            nai.onDirectorReferenceRemoved(nai.state.value.directorReferences.single().id)
            assertThat(nai.state.value.canGenerate).isFalse()
            assertThat(nai.state.value.canAddSavedCharacter(role)).isTrue()
        }
    }

    @Test fun textOnlyRoleNeedsNoNegativeAndImageOnlyCannotFallBackToEmptyText() {
        val store = CharacterLibraryStore(isolated)
        val photo = fixturePhoto("062f563e29926b94-0")
        val role = SavedCharacter("月见", "white ribbon")
        store.save(role)
        store.save(SavedCharacter("无内容", "  ", photo = photo.copy(precise = false)))
        store.save(SavedCharacter(" ", photo = photo))
        assertThat(CharacterLibraryStore(isolated).entries.value).containsExactly(role)
        store.save(SavedCharacter("风铃", photo = photo.copy(image = photo.image.copy(
            relativePath = "references/$prefix-missing.png"))))
        open(showMaterials = true)
        compose.onNodeWithContentDescription("编辑月见").performClick()
        compose.onNodeWithText("保存").assertIsEnabled().performClick()
        compose.onNodeWithText("带 Precise 添加").performClick()
        compose.waitUntil(5_000) { compose.onAllNodesWithText("编辑角色").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("仅添加提示词").assertDoesNotExist()
        compose.onNodeWithText("保存").assertIsNotEnabled()
        compose.onNodeWithText("取消").performClick()
        compose.runOnIdle {
            assertThat(nai.state.value.params.characters).isEmpty()
            nai.onPromptChange("")
            assertThat(nai.addSavedCharacter(role)).isNull()
            assertThat(nai.state.value.params.characters.single().negativePrompt).isEmpty()
            assertThat(nai.state.value.canGenerate).isTrue()
        }
    }

    @Test fun currentPreciseCanBecomeOnlyAnAvatarWithoutAlteringTheDraft() {
        val photo = fixturePhoto("062f563e29926b94-0")
        val entry = SavedCharacter("风铃", "blue ribbons")
        CharacterLibraryStore(isolated).save(entry)
        open(showMaterials = true)
        compose.runOnIdle { nai.addSavedCharacter(entry.copy(photo = photo)) }
        compose.onNodeWithContentDescription("编辑风铃").performClick()
        compose.onNodeWithContentDescription("选用参考图 1").performClick()
        compose.onNodeWithText("使用头像").performClick()
        compose.onNodeWithTag("role-precise").performScrollTo().performClick()
        compose.onNodeWithTag("role-precise").assertIsOff()
        compose.onNodeWithText("保存").performClick()
        compose.waitForIdle()
        val updated = CharacterLibraryStore(isolated).entries.value.single()
        assertThat(updated.photo).isEqualTo(photo.copy(precise = false))
        compose.runOnIdle {
            assertThat(nai.state.value.directorReferences.single().sha256).isEqualTo(photo.image.sha256)
            assertThat(nai.state.value.params.characters).hasSize(1)
        }
    }

    @Test fun v5RoleAndPreciseLimitsAreIndependentAndRemoveReindexesOnlyLinkedReferences() {
        open()
        compose.runOnIdle {
            nai.onModelSelected(ImageModel.V5_FULL)
            val slots = nai.state.value.remainingDirectorSlots
            assertThat(slots).isGreaterThan(1)
            assertThat(slots).isLessThan(CharacterPrompt.limitFor(ImageModel.V5_FULL))
            fun role(n: Int) = SavedCharacter("角色 $n", "person $n", photo = CharacterPhoto(
                PreparedReference("references/$n.png", 600, 900, 100L, "test-$n")))
            repeat(slots) { assertThat(nai.addSavedCharacter(role(it))).isNull() }
            val before = nai.state.value
            assertThat(before.activeReferences).hasSize(slots)
            assertThat(nai.addSavedCharacter(role(slots))).contains("Precise")
            assertThat(nai.state.value).isEqualTo(before)
            nai.removeCharacter(1)
            val remaining = nai.state.value
            assertThat(remaining.directorReferences.map { it.ordinal }).isEqualTo((0 until slots - 1).toList())
            assertThat(remaining.directorReferences.map { it.ownerCharacterId })
                .isEqualTo(remaining.params.characters.map { it.id })
            assertThat(nai.addSavedCharacter(role(slots))).isNull()
            val first = nai.state.value.directorReferences.first()
            nai.onDirectorReferenceRemoved(first.id)
            assertThat(nai.state.value.params.characters).hasSize(slots)
            nai.removeCharacter(0)
            assertThat(nai.state.value.directorReferences).hasSize(slots - 1)
            assertThat(nai.state.value.submissionRevision).isEqualTo(0)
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
