package net.pocketnai.domain.model

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SerialGenerationGateTest {
    @Test fun cancelMiddleWakesOnlyThatWaiterWhileFirstStillRuns() = runTest {
        val gate = SerialGenerationGate({ testScheduler.currentTime })
        val release = CompletableDeferred<Unit>()
        val started = mutableListOf<Int>()
        val running = gate.createTicket()
        val middle = gate.createTicket()
        val first = async { gate.run(ticket = running) { started += 1; release.await() } }
        val second = async { runCatching { gate.run(ticket = middle) { started += 2 } } }
        val third = async { gate.run { started += 3 } }
        runCurrent()

        assertFalse(gate.cancel(running))
        assertTrue(gate.cancel(middle))
        assertFalse(gate.cancel(middle))
        runCurrent()
        assertTrue(second.isCompleted)
        assertTrue(second.await().exceptionOrNull() is SerialGenerationGate.Canceled)
        assertFalse(first.isCompleted)
        assertFalse(third.isCompleted)
        assertEquals(listOf(1), started)
        assertEquals(0L, testScheduler.currentTime)

        release.complete(Unit)
        first.await()
        third.await()
        assertEquals(1_000L, testScheduler.currentTime)
        assertEquals(listOf(1, 3), started)
        assertFalse(gate.cancel(running))
    }

    @Test fun cancelAllLeavesRunningTaskAndEpochIntact() = runTest {
        val gate = SerialGenerationGate({ testScheduler.currentTime })
        val epoch = gate.epoch
        val release = CompletableDeferred<Unit>()
        val first = async { gate.run { release.await(); "done" } }
        val queued = List(4) { async { runCatching { gate.run { error("sent") } } } }
        runCurrent()
        assertEquals(4, gate.cancelAllPending())
        assertEquals(0, gate.cancelAllPending())
        runCurrent()
        assertTrue(queued.all { it.isCompleted })
        queued.forEach { assertTrue(it.await().exceptionOrNull() is SerialGenerationGate.Canceled) }
        assertFalse(first.isCompleted)
        assertEquals(epoch, gate.epoch)
        release.complete(Unit)
        assertEquals("done", first.await())
        assertEquals("new", gate.run(epoch) { "new" })
    }

    @Test fun cancellationDuringCooldownHandsOffOnlyUnelapsedTime() = runTest {
        val waits = mutableListOf<Long>()
        val gate = SerialGenerationGate({ testScheduler.currentTime }) { waits += it; delay(it) }
        gate.run { }
        val ticket = gate.createTicket()
        val cooling = async { runCatching { gate.run(ticket = ticket) { error("sent") } } }
        val third = async { gate.run { testScheduler.currentTime } }
        advanceTimeBy(250)
        assertTrue(gate.cancel(ticket))
        runCurrent()
        assertTrue(cooling.isCompleted)
        assertTrue(cooling.await().exceptionOrNull() is SerialGenerationGate.Canceled)
        assertEquals(listOf(1_000L, 750L), waits)
        assertFalse(third.isCompleted)
        assertEquals(1_000L, third.await())
    }

    @Test fun cancelBeforeRegistrationOrWhileAwaitingLocalWrite() = runTest {
        val gate = SerialGenerationGate({ testScheduler.currentTime })
        val early = gate.createTicket()
        assertTrue(gate.cancel(early))
        assertTrue(runCatching { gate.run(ticket = early) { error("sent") } }
            .exceptionOrNull() is SerialGenerationGate.Canceled)
        val write = CompletableDeferred<Unit>()
        val ticket = gate.createTicket().also { it.preparation = write }
        val waiting = async { runCatching { gate.run(ticket = ticket) { error("sent") } } }
        val next = async { gate.run { "next" } }
        runCurrent()
        assertFalse(next.isCompleted)
        assertTrue(gate.cancel(ticket))
        runCurrent()
        assertTrue(waiting.isCompleted)
        assertTrue(waiting.await().exceptionOrNull() is SerialGenerationGate.Canceled)
        assertTrue(write.isActive)
        assertTrue(next.isCompleted)
        assertEquals("next", next.await())
        assertEquals(0L, testScheduler.currentTime)
        write.complete(Unit)
    }

    @Test fun stopWakesQueuedAndCoolingWaitersAndRevokesOldApprovals() = runTest {
        val gate = SerialGenerationGate({ testScheduler.currentTime })
        val release = CompletableDeferred<Unit>()
        val running = async { gate.run { release.await() } }
        val waiting = async { runCatching { gate.run { error("sent") } } }
        runCurrent()
        val epoch = gate.epoch
        gate.stopPending()
        runCurrent()
        assertFalse(running.isCompleted)
        assertTrue(waiting.isCompleted)
        assertTrue(waiting.await().exceptionOrNull() is SerialGenerationGate.Stopped)
        assertTrue(runCatching { gate.run(epoch) { error("sent") } }.exceptionOrNull() is SerialGenerationGate.Stopped)
        release.complete(Unit)
        running.await()
        val cooling = async { runCatching { gate.run { error("sent") } } }
        advanceTimeBy(200)
        gate.stopPending()
        runCurrent()
        assertTrue(cooling.isCompleted)
        assertTrue(cooling.await().exceptionOrNull() is SerialGenerationGate.Stopped)
        assertEquals(1_000L, gate.run { testScheduler.currentTime })
    }

    @Test fun callerCancellationDoesNotStrandQueueOrResetCooldown() = runTest {
        val gate = SerialGenerationGate({ testScheduler.currentTime })
        gate.run { }
        val cooling = async { gate.run { error("sent") } }
        val next = async { gate.run { testScheduler.currentTime } }
        advanceTimeBy(250)
        cooling.cancelAndJoin()
        assertEquals(1_000L, next.await())
        assertEquals(0, gate.cancelAllPending())
    }
}
