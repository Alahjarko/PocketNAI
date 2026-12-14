package net.pocketnai.data.network

import com.google.common.truth.Truth.assertThat
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import net.pocketnai.domain.model.CharacterPosition
import net.pocketnai.domain.model.CharacterPrompt
import net.pocketnai.domain.model.GenerationParams
import net.pocketnai.domain.model.ImageModel
import net.pocketnai.domain.model.DirectorReferenceKind
import net.pocketnai.domain.model.GenerationMode
import net.pocketnai.domain.model.GenerationRequest
import net.pocketnai.domain.model.ReferenceImage
import net.pocketnai.domain.model.ReferenceRole
import net.pocketnai.domain.model.ModelCatalog
import net.pocketnai.domain.model.QualityTagsOption
import net.pocketnai.domain.model.ImageOrientation
import net.pocketnai.domain.model.ResolutionTier
import net.pocketnai.domain.model.NovelAiEffort
import org.junit.Test

/**
 * 请求体构造的结构化断言。
 *
 * 规划书 3.3 要求 V4.5 / V5 必须带正确的 `v4_prompt` 结构，这是最容易出错、
 * 又只有在真实请求时才会暴露的部分，因此在这里逐字段钉死。
 */
class NovelAiRequestBuilderTest {

    private val v5 = ModelCatalog.profileOf(ImageModel.V5_FULL)

    @Test fun preciseRoleKeepsEmptyCaptionsAlignedWithoutInventingText() {
        for (model in listOf(ImageModel.V4_5_FULL, ImageModel.V5_FULL)) {
            val profile = ModelCatalog.profileOf(model)
            val role = CharacterPrompt()
            val ref = ReferenceImage("ref", ReferenceRole.DIRECTOR, 0, "role.png", 640, 960, 32,
                "hash", 0, ownerCharacterId = role.id, directorKind = DirectorReferenceKind.CHARACTER)
            val params = GenerationParams.defaultsFor(profile).copy(prompt = "", negativePrompt = "",
                characters = listOf(role, CharacterPrompt(), CharacterPrompt(prompt = "blue hat")))
            val request = GenerationRequest(params, GenerationMode.PRECISE_REFERENCE, listOf(ref))
            val payload = NovelAiRequestBuilder.build(profile, request, mapOf(ReferenceRole.DIRECTOR to listOf("image")))
                .getValue("parameters").jsonObject
            fun captions(key: String) = payload.getValue(key).jsonObject.getValue("caption").jsonObject
                .getValue("char_captions").jsonArray.map { it.jsonObject.getValue("char_caption").jsonPrimitive.content }
            assertThat(captions("v4_prompt")).containsExactly("", "blue hat").inOrder()
            assertThat(captions("v4_negative_prompt")).containsExactly("", "").inOrder()
            assertThat(payload.getValue("director_reference_images").jsonArray.single().jsonPrimitive.content)
                .isEqualTo("image")
        }
    }

    @Test
    fun `V5漫画文字提取保留角色坐标与独立负向`() {
        val char1 = CharacterPrompt(
            prompt = "1girl, blonde hair, says 「左边」",
            negativePrompt = "bad eyes",
            position = CharacterPosition.FAR_LEFT,
        )
        val char2 = CharacterPrompt(
            prompt = "1boy, black hair, says ‘右边’",
            negativePrompt = "extra arms",
            position = CharacterPosition.FAR_RIGHT,
        )
        val original = "The bottom of the screen reads \"这是一段测试文本\", speech bubble in the comic says “这是一个对话框”"
        val params = GenerationParams.defaultsFor(v5).copy(
            prompt = original,
            negativePrompt = "lowres",
            // Opposite input order verifies that text follows coordinates, not array order.
            characters = listOf(char2, char1),
            qualityTags = QualityTagsOption.STANDARD,
            useCharacterCoordinates = true,
            size = v5.sizeFor(ResolutionTier.WALLPAPER, ImageOrientation.PORTRAIT)!!,
        )

        val payload = NovelAiRequestBuilder.build(v5, params)
        val parameters = payload["parameters"]!!.jsonObject
        assertThat(parameters["width"]!!.jsonPrimitive.content).isEqualTo("1088")
        assertThat(parameters["height"]!!.jsonPrimitive.content).isEqualTo("1920")
        val v4Prompt = parameters["v4_prompt"]!!.jsonObject
        val v4Negative = parameters["v4_negative_prompt"]!!.jsonObject
        val expected = original + ", very aesthetic, masterpiece, no text, teXt: 这是一个对话框\n\n这是一段测试文本\n\n左边\n\n右边"
        assertThat(payload["input"]!!.jsonPrimitive.content).isEqualTo(expected)
        assertThat(v4Prompt["caption"]!!.jsonObject["base_caption"]!!.jsonPrimitive.content).isEqualTo(expected)
        assertThat(params.prompt).isEqualTo(original)

        assertThat(v4Prompt["use_coords"]!!.jsonPrimitive.boolean).isTrue()
        assertThat(v4Prompt["use_order"]!!.jsonPrimitive.boolean).isTrue()

        val charCaptions = v4Prompt["caption"]!!.jsonObject["char_captions"]!!.jsonArray
        assertThat(charCaptions).hasSize(2)

        val firstChar = charCaptions[0].jsonObject
        assertThat(firstChar["char_caption"]!!.jsonPrimitive.content).isEqualTo(char2.prompt)
        val firstCenter = firstChar["centers"]!!.jsonArray[0].jsonObject
        assertThat(firstCenter["x"]!!.jsonPrimitive.double).isEqualTo(0.85)
        assertThat(firstCenter["y"]!!.jsonPrimitive.double).isEqualTo(0.5)

        val secondChar = charCaptions[1].jsonObject
        assertThat(secondChar["char_caption"]!!.jsonPrimitive.content).isEqualTo(char1.prompt)
        val secondCenter = secondChar["centers"]!!.jsonArray[0].jsonObject
        assertThat(secondCenter["x"]!!.jsonPrimitive.double).isEqualTo(0.15)
        assertThat(secondCenter["y"]!!.jsonPrimitive.double).isEqualTo(0.5)

        // 负向提示词
        val negCharCaptions = v4Negative["caption"]!!.jsonObject["char_captions"]!!.jsonArray
        assertThat(negCharCaptions).hasSize(2)
        assertThat(negCharCaptions[0].jsonObject["char_caption"]!!.jsonPrimitive.content).isEqualTo("extra arms")
        assertThat(negCharCaptions[1].jsonObject["char_caption"]!!.jsonPrimitive.content).isEqualTo("bad eyes")
        assertThat(v4Negative["legacy_uc"]!!.jsonPrimitive.boolean).isFalse()
        val negative = "nsfw, lowres, artistic error, film grain, scan artifacts, worst quality, bad quality, jpeg artifacts, very displeasing, chromatic aberration, dithering, halftone, screentone, multiple views, logo, too many watermarks, negative space, blank page, lowres"
        assertThat(parameters["negative_prompt"]!!.jsonPrimitive.content).isEqualTo(negative)
        assertThat(v4Negative["caption"]!!.jsonObject["base_caption"]!!.jsonPrimitive.content).isEqualTo(negative)
        assertThat(parameters.containsKey("ucPreset")).isFalse()
        assertThat(parameters["tag_hint_uc_preset"]!!.jsonPrimitive.content).isEqualTo("2")
        val automatic = NovelAiRequestBuilder.build(v5, params.copy(useCharacterCoordinates = false,
            characters = params.characters + CharacterPrompt(negativePrompt = "unused")))["parameters"]!!.jsonObject["v4_prompt"]!!.jsonObject
        assertThat(automatic["use_coords"]!!.jsonPrimitive.boolean).isFalse()
        assertThat(automatic["caption"]!!.jsonObject["char_captions"]!!.jsonArray).hasSize(2)

        // Medium selects a distinct distilled model with fixed sampling and Heavy UC.
        val mediumDraft = params.copy(effort = NovelAiEffort.MEDIUM, steps = 40,
            cfgRescale = 0.7, negativePrompt = "CUSTOM_BASE_UC", undesiredContentPresetIndex = 3)
        val medium = NovelAiRequestBuilder.build(v5, mediumDraft)
        val fixed = medium["parameters"]!!.jsonObject
        assertThat(payload["model"]!!.jsonPrimitive.content).isEqualTo("nai-diffusion-5-full")
        assertThat(medium["model"]!!.jsonPrimitive.content).isEqualTo("nai-diffusion-5-full-medium")
        assertThat(fixed["steps"]!!.jsonPrimitive.content).isEqualTo("14")
        assertThat(fixed["sampler"]!!.jsonPrimitive.content).isEqualTo("k_euler_ancestral")
        assertThat(fixed["noise_schedule"]!!.jsonPrimitive.content).isEqualTo("karras")
        assertThat(fixed.containsKey("cfg_rescale")).isFalse()
        assertThat(fixed.containsKey("effort")).isFalse()
        assertThat(fixed["negative_prompt"]!!.jsonPrimitive.content).isEqualTo(negative.removeSuffix(", lowres"))
        val fixedCharacters = fixed["v4_negative_prompt"]!!.jsonObject["caption"]!!.jsonObject["char_captions"]!!.jsonArray
        assertThat(fixedCharacters.map { it.jsonObject["char_caption"]!!.jsonPrimitive.content }).containsExactly("", "")
        val frozen = net.pocketnai.domain.prompt.PromptTemplates.prepare(mediumDraft, emptyList(), kotlin.random.Random(4))
        assertThat(frozen.params.negativePrompt).isEmpty()
        assertThat(frozen.params.characters.map { it.negativePrompt }).containsExactly("", "")
        assertThat(mediumDraft.negativePrompt).isEqualTo("CUSTOM_BASE_UC")
        assertThat(mediumDraft.characters).isEqualTo(params.characters)
        val curated = ModelCatalog.profileOf(ImageModel.V5_CURATED)
        assertThat(curated.normalize(mediumDraft.copy(model = curated.model)).effort).isEqualTo(NovelAiEffort.HIGH)

        // V5 Precise Reference: 97 buckets, 6 base_captions, 0..5 strength, fixed fidelity=1 (wire 0.0), and V4.5 normalization.
        assertThat(net.pocketnai.domain.image.ImageGeometry.DIRECTOR_BUCKETS).hasSize(97)
        net.pocketnai.domain.image.ImageGeometry.DIRECTOR_BUCKETS.forEach { bucket ->
            assertThat(bucket.width % 64).isEqualTo(0)
            assertThat(bucket.height % 64).isEqualTo(0)
            assertThat(bucket.totalPixels).isAtMost(1_048_576L)
        }
        assertThat(net.pocketnai.domain.image.ImageGeometry.directorBucket(net.pocketnai.domain.image.PixelSize(500, 800)))
            .isEqualTo(net.pocketnai.domain.image.PixelSize(768, 1280))
        assertThat(net.pocketnai.domain.image.ImageGeometry.directorBucket(net.pocketnai.domain.image.PixelSize(1920, 1080)))
            .isEqualTo(net.pocketnai.domain.image.PixelSize(1344, 768))
        val exactBucket = net.pocketnai.domain.image.ImageGeometry.placementFor(
            net.pocketnai.domain.image.ImageTransform.DirectorBucket,
            net.pocketnai.domain.image.PixelSize(1024, 1024),
        )
        assertThat(exactBucket.canvas).isEqualTo(net.pocketnai.domain.image.PixelSize(1024, 1024))
        assertThat(exactBucket.destination).isEqualTo(net.pocketnai.domain.image.PixelRegion(0, 0, 1024, 1024))

        fun directorRef(
            idx: Int,
            kind: net.pocketnai.domain.model.DirectorReferenceKind,
            strength: Double,
            fidelity: Double? = 0.35,
            info: Double? = 0.6,
        ) = net.pocketnai.domain.model.ReferenceImage(
            id = "d-$idx",
            role = net.pocketnai.domain.model.ReferenceRole.DIRECTOR,
            ordinal = idx,
            relativePath = "references/d-$idx.png",
            width = 832,
            height = 1216,
            byteSize = 100L,
            sha256 = "sha-$idx",
            createdAt = 0L,
            strength = strength,
            secondaryStrength = fidelity,
            informationExtracted = info,
            directorKind = kind,
        )
        val v5Directors = listOf(
            directorRef(0, net.pocketnai.domain.model.DirectorReferenceKind.CHARACTER_MAIN_OUTFIT, 2.5),
            directorRef(1, net.pocketnai.domain.model.DirectorReferenceKind.OUTFIT, 5.0),
            directorRef(2, net.pocketnai.domain.model.DirectorReferenceKind.CHARACTER_AND_STYLE_ANY_OUTFIT, 6.2),
            directorRef(3, net.pocketnai.domain.model.DirectorReferenceKind.CHARACTER.withPreferSameOutfit(false), 0.4),
        )
        val v5DirectorReq = net.pocketnai.domain.model.GenerationRequest(
            params = params,
            mode = net.pocketnai.domain.model.GenerationMode.PRECISE_REFERENCE,
            references = v5Directors,
        ).withActiveReferences(v5)
        val v5DirectorPayload = NovelAiRequestBuilder.build(
            profile = v5,
            request = v5DirectorReq,
            upstreamImages = mapOf(net.pocketnai.domain.model.ReferenceRole.DIRECTOR to listOf("B0", "B1", "B2", "B3")),
        )["parameters"]!!.jsonObject
        assertThat(
            v5DirectorPayload["director_reference_descriptions"]!!.jsonArray.map {
                it.jsonObject["caption"]!!.jsonObject["base_caption"]!!.jsonPrimitive.content
            },
        ).containsExactly("character_mainoutfit", "costume", "character&style_anyoutfit", "character").inOrder()
        assertThat(v5DirectorPayload["director_reference_strength_values"]!!.jsonArray.map { it.jsonPrimitive.double })
            .containsExactly(2.5, 5.0, 5.0, 0.4).inOrder()
        assertThat(v5DirectorPayload["director_reference_secondary_strength_values"]!!.jsonArray.map { it.jsonPrimitive.double })
            .containsExactly(0.0, 0.0, 0.0, 0.0)
        assertThat(v5DirectorPayload["director_reference_information_extracted"]!!.jsonArray.map { it.jsonPrimitive.double })
            .containsExactly(1.0, 1.0, 1.0, 1.0)

        val v45 = ModelCatalog.profileOf(ImageModel.V4_5_FULL)
        val v45Normalized = v5DirectorReq.copy(params = params.copy(model = v45.model)).withActiveReferences(v45)
        assertThat(v45Normalized.references.map { it.ordinal to it.directorKind }).containsExactly(
            0 to net.pocketnai.domain.model.DirectorReferenceKind.CHARACTER,
            1 to net.pocketnai.domain.model.DirectorReferenceKind.CHARACTER_AND_STYLE,
            2 to net.pocketnai.domain.model.DirectorReferenceKind.CHARACTER,
        ).inOrder()
    }
}
