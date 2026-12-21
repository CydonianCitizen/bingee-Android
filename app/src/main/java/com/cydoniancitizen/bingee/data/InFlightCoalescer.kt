package com.cydoniancitizen.bingee.data

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Coalesces concurrent work by key while keeping owner cancellation isolated from live joiners. */
internal class InFlightCoalescer<K, V> {
    private val lock = Mutex()
    private val inFlight = mutableMapOf<K, CompletableDeferred<V>>()

    suspend fun run(key: K, block: suspend () -> V): V {
        while (true) {
            val mine = CompletableDeferred<V>()
            val existing = lock.withLock {
                inFlight[key]?.also { return@withLock it }
                inFlight[key] = mine
                null
            }
            if (existing != null) {
                try {
                    return existing.await()
                } catch (_: CancellationException) {
                    currentCoroutineContext().ensureActive()
                    continue
                }
            }
            return try {
                val result = block()
                removeIfMine(key, mine)
                mine.complete(result)
                result
            } catch (cancelled: CancellationException) {
                removeIfMine(key, mine)
                mine.cancel(cancelled)
                throw cancelled
            } catch (failure: Throwable) {
                removeIfMine(key, mine)
                mine.completeExceptionally(failure)
                throw failure
            }
        }
    }

    private suspend fun removeIfMine(key: K, mine: CompletableDeferred<V>) {
        withContext(NonCancellable) {
            lock.withLock {
                if (inFlight[key] === mine) inFlight.remove(key)
            }
        }
    }
}
