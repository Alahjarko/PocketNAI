package net.pocketnai.domain.model

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.job

/** FIFO across explicit submissions; the cooldown starts after the whole preceding task finishes. */
class SerialGenerationGate(
    private val clockMillis: () -> Long = { System.nanoTime() / 1_000_000 },
    private val wait: suspend (Long) -> Unit = { delay(it) },
) {
    class Stopped : IllegalStateException("前一任务未完成，排队任务未发送，请核对后手动提交")
    class Canceled : IllegalStateException("排队任务已取消，未发送请求")

    class Ticket internal constructor() {
        internal val ready = CompletableDeferred<Unit>()
        internal var waiting: Job? = null
        // Local persistence may run concurrently. Join it without canceling its database write.
        internal var preparation: Job? = null
        @Volatile internal var failure: IllegalStateException? = null
    }

    private val lock = Any()
    // Includes tickets issued before their owner gets a chance to call run().
    private val pending = mutableSetOf<Ticket>()
    private val queue = ArrayDeque<Ticket>()
    private var running = false
    private var finishedAt: Long? = null
    @Volatile var epoch: Long = 0
        private set

    fun createTicket(): Ticket = synchronized(lock) { Ticket().also { pending.add(it) } }

    fun cancel(ticket: Ticket): Boolean {
        val next = synchronized(lock) {
            if (!pending.remove(ticket)) return false
            ticket.failure = Canceled()
            val head = queue.firstOrNull() === ticket
            queue.remove(ticket)
            if (head && !running) queue.firstOrNull() else null
        }
        ticket.wakeCanceled()
        next?.ready?.complete(Unit)
        return true
    }

    fun cancelAllPending(): Int = abortPending(stop = false)

    fun stopPending() {
        abortPending(stop = true)
    }

    private fun abortPending(stop: Boolean): Int {
        val canceled = synchronized(lock) {
            if (stop) epoch++
            val tickets = pending.toList()
            for (ticket in tickets) ticket.failure = if (stop) Stopped() else Canceled()
            pending.clear()
            queue.clear()
            tickets
        }
        // Resume outside the lock: a Main.immediate continuation may submit another task.
        canceled.forEach { it.wakeCanceled() }
        return canceled.size
    }

    private fun Ticket.wakeCanceled() {
        ready.completeExceptionally(checkNotNull(failure))
        waiting?.cancel()
    }

    suspend fun <T> run(approvedEpoch: Long = epoch, block: suspend () -> T): T =
        run(approvedEpoch, null, block)

    suspend fun <T> run(approvedEpoch: Long = epoch, ticket: Ticket?, block: suspend () -> T): T {
        val entry = ticket ?: createTicket()
        val first = synchronized(lock) {
            entry.failure?.let { throw it }
            check(entry in pending && entry !in queue) { "Invalid or reused generation ticket" }
            if (approvedEpoch != epoch) {
                pending.remove(entry)
                throw Stopped()
            }
            queue.addLast(entry)
            !running && queue.size == 1
        }
        var started = false
        try {
            if (first) entry.ready.complete(Unit)
            awaitTurn(entry)
            // Claim the slot atomically with respect to cancel/stop. Only the waiting scope
            // is cancellable by the gate, never the caller or the billable block.
            synchronized(lock) {
                entry.failure?.let { throw it }
                pending.remove(entry)
                check(queue.removeFirst() === entry)
                running = true
                started = true
            }
            return block()
        } finally {
            val next = synchronized(lock) {
                if (started) {
                    finishedAt = clockMillis()
                    running = false
                } else {
                    // The caller itself may have been canceled while queued.
                    pending.remove(entry)
                    queue.remove(entry)
                }
                if (!running) queue.firstOrNull() else null
            }
            next?.ready?.complete(Unit)
        }
    }

    private suspend fun awaitTurn(entry: Ticket) {
        try {
            coroutineScope {
                synchronized(lock) {
                    entry.failure?.let { throw it }
                    entry.waiting = coroutineContext.job
                }
                entry.ready.await()
                val previous = synchronized(lock) { finishedAt }
                if (previous != null) {
                    val remaining = 1_000L - (clockMillis() - previous)
                    if (remaining > 0) wait(remaining)
                }
                entry.preparation?.join()
            }
        } catch (e: CancellationException) {
            throw entry.failure ?: e
        }
    }
}
