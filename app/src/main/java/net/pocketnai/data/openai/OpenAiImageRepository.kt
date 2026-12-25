package net.pocketnai.data.openai

import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import net.pocketnai.core.AppError
import net.pocketnai.core.ErrorCode
import net.pocketnai.core.Hashing
import net.pocketnai.data.files.GenerationFileStore
import net.pocketnai.data.local.GenerationDao
import net.pocketnai.data.local.Mappers
import net.pocketnai.data.network.ZipImageExtractor
import net.pocketnai.data.repo.GenerationEvent
import net.pocketnai.domain.model.*
import net.pocketnai.domain.openai.*
import java.io.File
import java.util.UUID

/** Provider-specific request path; shared generations/images preserve all existing gallery behavior. */
class OpenAiImageRepository(
    private val api: OpenAiImagesTransport,
    private val dao: GenerationDao,
    private val files: GenerationFileStore,
    private val key: () -> String?,
    private val sfwEnabled: () -> Boolean = { false },
    private val gifEnabled: () -> Boolean = { false },
) {
    // Bound simultaneous large responses; every submission still gets its own occupied slot first.
    private val concurrentRequests = Semaphore(3)

    fun generate(draft: OpenAiImageDraft, beforeSend: suspend () -> Unit = {}) = flow<GenerationEvent> {
        val id = UUID.randomUUID().toString()
        val params = draft.params
        if (params.outputFormat == "gif" && !gifEnabled()) {
            emit(GenerationEvent.FatalError(id, AppError.of(ErrorCode.INVALID_PARAMS, detail = "请先在设置中开启实验性 GIF 制作")))
            return@flow
        }
        if (net.pocketnai.domain.safety.SfwPolicy.blocks(sfwEnabled(), params.prompt)) {
            emit(GenerationEvent.FatalError(id, AppError.of(ErrorCode.INVALID_PARAMS,
                detail = net.pocketnai.domain.safety.SfwPolicy.BLOCK_MESSAGE)))
            return@flow
        }
        params.validate(draft.references.size)?.let {
            emit(GenerationEvent.FatalError(id, AppError.of(ErrorCode.INVALID_PARAMS, detail = it)))
            return@flow
        }
        val secret = key()?.takeIf(String::isNotBlank)
        if (secret == null) {
            emit(GenerationEvent.FatalError(id, AppError.of(ErrorCode.TOKEN_INVALID, detail = "请先在设置中保存 OpenAI API 密钥")))
            return@flow
        }
        if (draft.references.size > 16 || draft.references.any { !files.exists(it.relativePath) }) {
            emit(GenerationEvent.FatalError(id, AppError.of(ErrorCode.REFERENCE_MISSING, detail = "参考图已不存在，或超过16张")))
            return@flow
        }
        if (draft.references.sumOf { files.resolve(it.relativePath).length() } > 24L * 1024 * 1024) {
            emit(GenerationEvent.FatalError(id, AppError.of(ErrorCode.REFERENCE_TOO_LARGE,
                detail = "参考图总大小需小于24 MiB，请减少张数或降低分辨率")))
            return@flow
        }
        if (draft.references.any { files.resolve(it.relativePath).length() > 14L * 1024 * 1024 }) {
            emit(GenerationEvent.FatalError(id, AppError.of(ErrorCode.REFERENCE_TOO_LARGE, detail = "单张参考图需小于14 MiB")))
            return@flow
        }
        if (!files.hasSpaceFor(32L * 1024 * 1024 * params.count)) {
            emit(GenerationEvent.FatalError(id, AppError.of(ErrorCode.STORAGE_FULL)))
            return@flow
        }
        val now = System.currentTimeMillis()
        val (width, height) = params.dimensions
        // Legacy columns remain populated for backwards-compatible table layout; OpenAI snapshot is authoritative.
        val legacy = GenerationParams.defaultsFor(ModelCatalog.defaultProfile()).copy(
            prompt = params.prompt, negativePrompt = "", characters = emptyList(),
            size = ImageSizePreset(width, height), sampleCount = params.count,
            qualityTags = QualityTagsOption.NONE,
        )
        val generation = Generation(id, now, now, GenerationStatus.QUEUED,
            params.prompt.trim().take(60), params.prompt, legacy, 1,
            mode = if (draft.references.isEmpty()) GenerationMode.TXT2IMG else GenerationMode.IMG2IMG,
            openAi = OpenAiImageSnapshot(params, pricing = OpenAiImagePricing.officialRates,
                estimate = OpenAiImagePricing.estimate(params, draft.references.size)))
        dao.upsertGeneration(Mappers.toEntity(generation))
        dao.insertReferences(draft.references.mapIndexed { index, ref ->
            Mappers.toEntity(ref.copy(role = ReferenceRole.IMG2IMG, ordinal = index), id)
        })
        emit(GenerationEvent.Started(id))
        concurrentRequests.withPermit {
            val saved = mutableListOf<GeneratedImage>()
            var inputsReady = false
            var requestStartedNanos: Long? = null
            var durationRecorded = false
            suspend fun recordDuration() {
                val started = requestStartedNanos ?: return
                if (!durationRecorded) {
                    dao.updateGenerationDuration(id, ((System.nanoTime() - started) / 1_000_000).coerceAtLeast(0))
                    durationRecorded = true
                }
            }
            try {
                dao.updateStatus(id, GenerationStatus.GENERATING.name, System.currentTimeMillis(), null, null, null)
                val inputs = draft.references.map { ref ->
                    "data:image/png;base64," + Base64.encodeToString(files.resolve(ref.relativePath).readBytes(), Base64.NO_WRAP)
                }
                if (net.pocketnai.domain.safety.SfwPolicy.blocks(sfwEnabled(), params.prompt)) {
                    val error = AppError.of(ErrorCode.INVALID_PARAMS, detail = net.pocketnai.domain.safety.SfwPolicy.BLOCK_MESSAGE)
                    dao.updateStatus(id, GenerationStatus.FAILED.name, System.currentTimeMillis(), error.code.name, error.detail, null)
                    emit(GenerationEvent.FatalError(id, error))
                    return@flow
                }
                inputsReady = true
                beforeSend()
                requestStartedNanos = System.nanoTime()
                val response = api.generate(secret, params, inputs)
                val snapshot = response.snapshot.copy(params = params, pricing = generation.openAi!!.pricing,
                    estimate = generation.openAi.estimate, returnedImageCount = response.data.size)
                dao.updateOpenAiSnapshot(id, OpenAiImageCodec.encode(snapshot), System.currentTimeMillis())
                response.data.forEachIndexed { index, raw ->
                    val image = runCatching {
                        require(raw.length <= 48 * 1024 * 1024)
                        val bytes = Base64.decode(raw, Base64.DEFAULT)
                        val info = net.pocketnai.data.image.GeneratedMedia.inspect(bytes, params.outputFormat)
                        val extension = info.extension
                        val temp = File(files.newIncomingDir(id), "${index + 1}.$extension")
                        temp.writeBytes(bytes)
                        val extracted = ZipImageExtractor.ExtractedImage(index + 1, temp, bytes.size.toLong(),
                            Hashing.sha256(bytes), info.width, info.height)
                        val committed = files.commitImages(id, listOf(extracted), extension).single()
                        GeneratedImage(UUID.randomUUID().toString(), id, index + 1, null,
                            "generations/$id/${(index + 1).toString().padStart(4, '0')}.$extension",
                            committed.width, committed.height, committed.byteSize, committed.sha256,
                            createdAt = System.currentTimeMillis())
                    }.getOrNull()
                    if (image != null) {
                        dao.upsertImages(listOf(Mappers.toImageEntity(image)))
                        saved += image
                    }
                }
                if (saved.isEmpty()) throw OpenAiImageFailure(true, "OpenAI 已返回结果，但图片无法保存或解码，可能已计费，未重试")
                val status = if (saved.size == params.count) GenerationStatus.SUCCEEDED else GenerationStatus.PARTIAL
                recordDuration()
                dao.updateStatus(id, status.name, System.currentTimeMillis(), null, null, null)
                saved.forEach { emit(GenerationEvent.Final(id, it)) }
                if (saved.size < params.count) emit(GenerationEvent.ItemError(id, null,
                    AppError.of(ErrorCode.TIMEOUT_UNCERTAIN, detail = "仅保存了 ${saved.size}/${params.count} 张，已保留可用图片，缺失图片不会补发")))
                emit(GenerationEvent.Completed(id, status))
            } catch (e: CancellationException) {
                throw e
            } catch (e: OpenAiImageFailure) {
                val error = AppError.of(e.code, detail = e.message)
                dao.updateStatus(id, if (saved.isEmpty()) GenerationStatus.FAILED.name else GenerationStatus.PARTIAL.name,
                    System.currentTimeMillis(), error.code.name, error.detail, null)
                emit(GenerationEvent.FatalError(id, error))
            } catch (failure: Exception) {
                val error = if (failure is net.pocketnai.domain.task.BackgroundTaskUnavailable)
                    AppError.of(ErrorCode.UNKNOWN, detail = net.pocketnai.domain.task.BackgroundTaskUnavailable.MESSAGE)
                    else if (requestStartedNanos != null) AppError.of(ErrorCode.TIMEOUT_UNCERTAIN, detail = "图片处理未完成，请先核对画廊；本次请求不会重试")
                    else if (inputsReady) {
                        // Preserve the caller's typed pre-send rejection (e.g. a revoked MCP approval).
                        dao.updateStatus(id, GenerationStatus.FAILED.name, System.currentTimeMillis(),
                            ErrorCode.INVALID_PARAMS.name, "发送前检查未通过，未发送图片请求", null)
                        throw failure
                    }
                    else AppError.of(ErrorCode.REFERENCE_MISSING, detail = "参考图无法读取，图片请求未发送")
                dao.updateStatus(id, if (saved.isEmpty()) GenerationStatus.FAILED.name else GenerationStatus.PARTIAL.name,
                    System.currentTimeMillis(), error.code.name, error.detail, null)
                emit(GenerationEvent.FatalError(id, error))
            } finally {
                kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) {
                    recordDuration()
                    files.clearIncoming(id)
                }
            }
        }
    }.flowOn(Dispatchers.IO)
}
