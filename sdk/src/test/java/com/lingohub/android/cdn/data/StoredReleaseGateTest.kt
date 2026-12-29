package com.lingohub.android.cdn.data

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.system.measureTimeMillis

@Timeout(20, unit = TimeUnit.SECONDS)
class StoredReleaseGateTest {

    @Test
    fun `lookups before configure() don't wait`() {
        assertTrue(waitingTimeMs(StoredReleaseGate(maxWaitMs = 10_000)) < 1_000)
    }

    @Test
    fun `a lookup waits until the release is read`() {
        val gate = StoredReleaseGate(maxWaitMs = 10_000)
        gate.close()
        val returned = CountDownLatch(1)
        val lookup = thread {
            gate.await()
            returned.countDown()
        }

        assertFalse(returned.await(200, TimeUnit.MILLISECONDS), "The lookup must wait")
        gate.open()
        lookup.join()
        assertTrue(waitingTimeMs(gate) < 1_000)
    }

    @Test
    fun `all lookups together wait no longer than the maximum`() {
        val gate = StoredReleaseGate(maxWaitMs = 300)
        gate.close()

        val waitingTimeMs = measureTimeMillis { repeat(100) { gate.await() } }

        assertTrue(waitingTimeMs in 250..2_000, "waited $waitingTimeMs ms")
    }

    @Test
    fun `the maximum counts from configure(), not from the first lookup`() {
        var nowNanos = 0L
        val gate = StoredReleaseGate(maxWaitMs = 10_000, nanoTime = { nowNanos })
        gate.close()
        nowNanos = TimeUnit.MILLISECONDS.toNanos(10_001)

        assertTrue(waitingTimeMs(gate) < 1_000)
    }

    @Test
    fun `an interrupted thread doesn't wait and stays interrupted`() {
        val gate = StoredReleaseGate(maxWaitMs = 10_000)
        gate.close()

        Thread.currentThread().interrupt()
        val waitingTimeMs = waitingTimeMs(gate)

        assertTrue(Thread.interrupted(), "The interruption belongs to the app")
        assertTrue(waitingTimeMs < 1_000)
    }

    @Test
    fun `lookups on every thread of the IO dispatcher don't keep the release from being read`() =
        lookupsDoNotStarveTheRead(Dispatchers.IO)

    @Test
    fun `lookups on every thread of the default dispatcher don't keep the release from being read`() =
        lookupsDoNotStarveTheRead(Dispatchers.Default)

    private fun lookupsDoNotStarveTheRead(dispatcher: CoroutineDispatcher) = runBlocking {
        val gate = StoredReleaseGate(maxWaitMs = 10_000)
        gate.close()
        val waiting = AtomicInteger()
        val threads = if (dispatcher === Dispatchers.IO) IO_THREADS else Runtime.getRuntime().availableProcessors()
        val lookups = List(200) {
            async(dispatcher) {
                waiting.incrementAndGet()
                gate.await()
            }
        }
        while (waiting.get() < threads) Thread.sleep(5)

        val waitingTimeMs = measureTimeMillis {
            CoroutineScope(diskDispatcher).launch { gate.open() }
            lookups.awaitAll()
        }

        assertEquals(200, waiting.get())
        assertTrue(waitingTimeMs < 5_000, "waited $waitingTimeMs ms")
    }

    private fun waitingTimeMs(gate: StoredReleaseGate) = measureTimeMillis { gate.await() }

    private companion object {
        // What Dispatchers.IO is limited to on up to 64 processors.
        const val IO_THREADS = 64
    }
}
