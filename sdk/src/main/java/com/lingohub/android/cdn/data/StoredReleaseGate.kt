package com.lingohub.android.cdn.data

import com.lingohub.android.cdn.utils.LingoHubLogger
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Holds lookups back while the release stored on the device is read after the app start, so that the first
 * screen already shows it. Open until the first [close], and never closed longer than [maxWaitMs], however
 * many lookups wait one after the other: they usually run on the main thread.
 */
internal class StoredReleaseGate(
    private val maxWaitMs: Long = MAX_WAIT_MS,
    private val nanoTime: () -> Long = System::nanoTime,
) {
    private class Closed(val opened: CountDownLatch, val deadlineNanos: Long)

    // Null while the gate is open, which is all a lookup ever sees after the start.
    @Volatile
    private var closed: Closed? = null

    fun close() {
        closed = Closed(CountDownLatch(1), nanoTime() + TimeUnit.MILLISECONDS.toNanos(maxWaitMs))
    }

    fun open() {
        val gate = closed
        closed = null
        gate?.opened?.countDown()
    }

    /** Returns once the gate is open, after the maximum wait, or when the thread is interrupted. */
    fun await() {
        val gate = closed ?: return
        try {
            val remainingNanos = gate.deadlineNanos - nanoTime()
            if (gate.opened.await(remainingNanos, TimeUnit.NANOSECONDS)) return
        } catch (e: InterruptedException) {
            // The lookup is not the place to handle it: the caller finds the thread interrupted
            Thread.currentThread().interrupt()
            return
        }
        if (closed === gate) {
            LingoHubLogger.logger.onInfo("the stored release is still being read, serving the strings packaged in the app until then")
            closed = null
        }
    }

    private companion object {
        // Far above what reading a release takes, and below the 5 seconds after which Android reports
        // an app that doesn't respond.
        private const val MAX_WAIT_MS = 2_000L
    }
}
