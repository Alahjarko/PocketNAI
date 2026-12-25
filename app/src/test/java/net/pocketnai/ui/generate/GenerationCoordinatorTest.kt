package net.pocketnai.ui.generate

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import net.pocketnai.data.repo.GenerationEvent
import net.pocketnai.domain.model.*
import org.junit.Assert.*
import org.junit.Test

class GenerationCoordinatorTest {
    private val request = GenerationRequest(GenerationParams.defaultsFor(ModelCatalog.profileOf(ImageModel.V4_5_FULL)))

    @Test fun revokedQueueDoesNotEvenPrepare() = runTest {
        val runner = GenerationCoordinator({ error("provider called") })
        val epoch = runner.epoch
        runner.stopPending()
        val failure = runCatching { runner.runNovelAi(epoch) { error("prepared revoked request") } }
        assertTrue(failure.exceptionOrNull() is SerialGenerationGate.Stopped)
    }

    @Test fun cancelBeforeSendNeverPreparesOrStopsAnotherSubmission() = runTest {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val sent = mutableListOf<String>()
        val runner = GenerationCoordinator({ task ->
            flow {
                task.beforeSend(task.promptTemplate)
                sent += task.promptTemplate
                entered.complete(Unit)
                release.await()
                emit(GenerationEvent.Started(task.promptTemplate))
            }
        })
        val active = runner.createTicket()
        val pending = runner.createTicket()
        val epoch = runner.epoch
        val first = async {
            runner.runNovelAi(epoch, active) {
                GenerationCoordinator.NovelTask(request, "first", beforeSend = {}) {}
            }
        }
        entered.await()
        val waiting = async {
            runCatching {
                withContext(NonCancellable) {
                    runner.runNovelAi(epoch, pending) { error("canceled task prepared") }
                }
            }
        }
        testScheduler.runCurrent()
        assertFalse(runner.cancelQueued(active))
        assertTrue(runner.cancelQueued(pending))
        testScheduler.runCurrent()
        assertTrue(waiting.isCompleted)
        assertTrue(waiting.await().exceptionOrNull() is SerialGenerationGate.Canceled)
        assertEquals(epoch, runner.epoch)
        assertFalse(first.isCompleted)
        release.complete(Unit)
        first.await()
        runner.runNovelAi(epoch) { GenerationCoordinator.NovelTask(request, "next", beforeSend = {}) {} }
        assertEquals(listOf("first", "next"), sent)
    }

    @Test fun guardAndConsumerFailuresNeverReplay() = runTest {
        for (refuse in listOf(true, false)) {
            val events = mutableListOf<String>()
            val runner = GenerationCoordinator({ task ->
                flow {
                    events += "collect"
                    task.beforeSend("job")
                    events += "send"
                    emit(GenerationEvent.Started("job"))
                }
            })
            val failure = runCatching {
                runner.runNovelAi {
                    GenerationCoordinator.NovelTask(request, "", beforeSend = {
                        events += "check"
                        check(!refuse)
                    }) { error("interrupted") }
                }
            }
            assertTrue(failure.isFailure)
            assertEquals(if (refuse) listOf("collect", "check") else listOf("collect", "check", "send"), events)
        }
    }
}
