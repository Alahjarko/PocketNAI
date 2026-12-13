package net.pocketnai.ui.generate

import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.runTest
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
