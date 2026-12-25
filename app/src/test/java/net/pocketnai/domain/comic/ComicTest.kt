package net.pocketnai.domain.comic

import com.google.common.truth.Truth.assertThat
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import net.pocketnai.data.network.NovelAiRequestBuilder
import net.pocketnai.data.settings.CharacterPhoto
import net.pocketnai.data.settings.SavedCharacter
import net.pocketnai.domain.chat.ImageChatTools
import net.pocketnai.domain.chat.ToolCall
import net.pocketnai.domain.image.PreparedReference
import net.pocketnai.domain.model.*
import net.pocketnai.ui.generate.buildComicRequest
import org.junit.Test
import java.io.File

class ComicTest {
    private val scene = ComicPage(layout = Layout.Grid, rightToLeft = true,
        scenes = listOf("a pier", "ocean", "a boat", "a bird"),
        letters = listOf(
            Letter("回家吧。", speaker = "keeper", x = .2f, y = .13f),
            Letter("哗！", LetterKind.Sound, x = .9f, y = .72f),
            Letter("傍晚", LetterKind.Caption, x = .78f, y = .2f),
        ))

    @Test fun orderedCaptionsSurviveToolAndBothWireFields() {
        val text = scene.prompt("ink", true)
        assertThat(text).contains("rectangular narration box without a tail")
        assertThat(text).contains("pointing to keeper")
        assertThat(text).contains("chinese text")
        assertThat(text).endsWith("Text: 傍晚\n\n回家吧。\n\n哗！")
        assertThat(scene.copy(rightToLeft = false).prompt("", true)).endsWith("Text: 回家吧。\n\n傍晚\n\n哗！")
        assertWire(text)
    }

    @Test fun actualSkillExampleCanBeSentUnchanged() {
        val skill = File("src/main/assets/chat/skills/v5-comic-page.md").readText()
        val prompt = skill.substringAfter("```text\n").substringBefore("\n```")
        assertThat(prompt).endsWith("Text: 停电的第三晚。\n\n帮帮忙？\n\n咔哒！")
        assertWire(prompt)
    }

    private fun assertWire(prompt: String) {
        for (model in listOf(ImageModel.V5_FULL, ImageModel.V5_CURATED)) {
            val profile = ModelCatalog.profileOf(model)
            val call = ToolCall("page", "generate_image", buildJsonObject {
                put("prompt", prompt)
                put("negative_prompt", "blurry")
            }.toString())
            val params = ImageChatTools.parse(call, GenerationParams.defaultsFor(profile))
            assertThat(params.qualityTags).isEqualTo(QualityTagsOption.NONE)
            val payload = NovelAiRequestBuilder.build(profile, params)
            assertThat(payload.getValue("input").jsonPrimitive.content).isEqualTo(prompt)
            val caption = payload.getValue("parameters").jsonObject.getValue("v4_prompt").jsonObject
                .getValue("caption").jsonObject.getValue("base_caption").jsonPrimitive.content
            assertThat(caption).isEqualTo(prompt)
        }
    }

    @Test fun silentArtAndLocalLayersStaySeparate() {
        assertThat(scene.prompt("", false)).doesNotContain("回家")
        assertThat(scene.prompt("", false)).doesNotContain("Text:")
        assertThat(scene.copy(letters = emptyList()).prompt("", true)).doesNotContain("Text:")
        val baked = scene.withWholeImage("page.png", baked = true)
        assertThat(baked.overlays).isEqualTo(scene.letters)
        val edited = baked.withLetter(baked.overlays.first().copy(text = "出发吧"))
        assertThat(edited.overlays.first().text).isEqualTo("出发吧")
        assertThat(edited.bakedLetters).isTrue()
        assertThat(edited.fullArt).isEqualTo("page.png")
        assertThat(scene.withWholeImage("page.png").overlays).isEqualTo(scene.letters)
        assertThat(scene.copy(layout = Layout.Single).paths).hasSize(1)
        assertThat(runCatching { scene.prompt("Text: extra", true) }.isFailure).isTrue()
    }

    @Test fun comicRequestsUseOneImageAndTheSelectedNovelAiProfileAndCastLimit() {
        for (model in ImageModel.entries) {
            val profile = ModelCatalog.profileOf(model)
            val params = GenerationParams.defaultsFor(profile).copy(
                prompt = scene.panelPrompt("ink", 0), sampleCount = 4, qualityTags = QualityTagsOption.NONE,
            )
            val limit = if (model.family == GenerationFamily.V5) 32 else 6
            val cast = List(limit) { SavedCharacter("role $it", prompt = "character $it") }
            fun build(input: GenerationParams) = buildComicRequest(input, cast) { _, _, _ -> error("no photos") }
            val request = build(params)
            assertThat(request.params.size).isEqualTo(profile.defaultSize)
            assertThat(request.params.sampler).isEqualTo(profile.defaultSampler)
            val payload = NovelAiRequestBuilder.build(profile, request, sourceImageBase64 = null)
            assertThat(payload.getValue("model").jsonPrimitive.content).isEqualTo(model.apiModelId)
            assertThat(payload.getValue("input").jsonPrimitive.content).isEqualTo(params.prompt)
            val fields = payload.getValue("parameters").jsonObject
            assertThat(fields.getValue("n_samples").jsonPrimitive.int).isEqualTo(1)
            assertThat(fields.getValue("v4_prompt").jsonObject.getValue("caption").jsonObject
                .getValue("char_captions").jsonArray).hasSize(limit)
            val extra = params.copy(characters = listOf(CharacterPrompt(prompt = "extra")))
            assertThat(runCatching { build(extra) }.exceptionOrNull()).isInstanceOf(IllegalArgumentException::class.java)
        }
    }

    @Test fun comicPhotoRolesStayLinkedAndRespectPreciseReferenceCapacity() {
        for (model in ImageModel.entries) {
            val profile = ModelCatalog.profileOf(model)
            val params = GenerationParams.defaultsFor(profile).copy(prompt = "lighthouse")
            val roles = List(profile.maxDirectorReferences + 1) { index ->
                SavedCharacter("role $index", photo = CharacterPhoto(
                    PreparedReference("$index.png", 48, 64, 100, "hash$index"), sensitive = index == 0))
            }
            fun build(cast: List<SavedCharacter>) = buildComicRequest(params, cast) { draft, image, kind ->
                ReferenceImage(image.sha256, ReferenceRole.DIRECTOR, draft.directorReferences.size, image.relativePath,
                    image.width, image.height, image.byteSize, image.sha256, 0L, directorKind = kind)
            }
            val request = build(roles.dropLast(1))
            assertThat(request.mode).isEqualTo(GenerationMode.PRECISE_REFERENCE)
            assertThat(request.references.map { it.ownerCharacterId }).isEqualTo(request.params.characters.map { it.id })
            assertThat(request.references.first().sensitiveSource).isTrue()
            assertThat(runCatching { build(roles) }.exceptionOrNull()).isInstanceOf(IllegalArgumentException::class.java)
            assertThat(runCatching { build(listOf(roles.first(), roles.first())) }.isFailure).isTrue()
        }
    }

    @Test fun savedBookPreservesPageIdentityAndInactiveFrames() {
        val book = ComicBook("灯塔", pages = listOf(scene, ComicPage()), lastPage = scene.id)
        val moved = book.move(scene, 1)
        assertThat(moved.pages.last()).isEqualTo(scene)
        assertThat(moved.move(scene, 1)).isEqualTo(moved)
        val json = Json { encodeDefaults = true }
        assertThat(json.decodeFromString<ComicBook>(json.encodeToString(moved))).isEqualTo(moved)
    }

    @Test fun reorderMovesTheEntireReferenceAndReindexesTheRequest() {
        for (role in listOf(ReferenceRole.IMG2IMG, ReferenceRole.VIBE, ReferenceRole.DIRECTOR)) {
            val refs = (0..3).map { i ->
                ReferenceImage("r$i", role, i, "$i.png", 40, 30, 1, "hash$i", 1,
                    strength = .2 * i, sourceImageId = "source$i", ownerCharacterId = "role$i")
            }
            val reordered = refs.moveReference("r0", "r2")
            assertThat(reordered.map { it.id }).containsExactly("r1", "r2", "r0", "r3").inOrder()
            assertThat(reordered.map { it.ordinal }).isEqualTo((0..3).toList())
            assertThat(reordered[2]).isEqualTo(refs.first().copy(ordinal = 2))
            assertThat(reordered.moveReference("r0", "r1")).isEqualTo(refs)
            assertThat(refs.moveReference("missing", "r1")).isSameInstanceAs(refs)
        }
    }
}
