package net.pocketnai.ui.generate

import kotlinx.coroutines.flow.Flow
import net.pocketnai.data.openai.OpenAiImageRepository
import net.pocketnai.data.repo.GenerationEvent
import net.pocketnai.data.repo.GenerationRepository
import net.pocketnai.domain.model.GenerationRequest
import net.pocketnai.domain.model.SerialGenerationGate
import net.pocketnai.domain.openai.OpenAiImageDraft

/** Own the single collection of each billable flow. Approval and error presentation stay with the caller. */
internal class GenerationCoordinator(
    private val novelAi: (NovelTask) -> Flow<GenerationEvent>,
    private val gate: SerialGenerationGate = SerialGenerationGate(),
) {
    constructor(repository: GenerationRepository) : this({ task ->
        repository.generate(task.request, task.promptTemplate, task.account, task.beforeSend,
            task.templatesResolved, task.queued)
    })

    class NovelTask(
        val request: GenerationRequest,
        val promptTemplate: String,
        val account: String? = null,
        val queued: GenerationRepository.QueuedGeneration? = null,
        val templatesResolved: Boolean = false,
        val beforeSend: suspend (String) -> Unit,
        val consume: suspend (GenerationEvent) -> Unit,
    )

    val epoch get() = gate.epoch
    fun stopPending() = gate.stopPending()
    fun createTicket(): SerialGenerationGate.Ticket = gate.createTicket()
    fun cancelQueued(ticket: SerialGenerationGate.Ticket): Boolean = gate.cancel(ticket)
    fun cancelAllPending(): Int = gate.cancelAllPending()

    // Prepare inside the gate: a stopped queued task must never reach its provider.
    suspend fun runNovelAi(
        epoch: Long = gate.epoch,
        ticket: SerialGenerationGate.Ticket? = null,
        prepare: suspend () -> NovelTask,
    ) {
        gate.run(epoch, ticket) {
            val task = prepare()
            novelAi(task).collect(task.consume)
        }
    }

    // OpenAI supports concurrent home submissions. It must not inherit NovelAI's cooldown.
    suspend fun runOpenAi(
        repository: OpenAiImageRepository,
        draft: OpenAiImageDraft,
        beforeSend: suspend () -> Unit,
        consume: suspend (GenerationEvent) -> Unit,
    ) {
        repository.generate(draft, beforeSend).collect(consume)
    }
}
