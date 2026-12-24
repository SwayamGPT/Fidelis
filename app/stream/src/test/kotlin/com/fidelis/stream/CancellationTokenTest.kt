package com.fidelis.stream

import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * C1: cancellation is thread-safe and idempotent. Regression: cancel() used to snapshot its callbacks with
 * toList(), which reads size then get(0); a read unregistering at that moment made it throw
 * ArrayIndexOutOfBoundsException on the engine thread (seen on CI after seeks and after Retry).
 */
class CancellationTokenTest {
    @Test fun cancel_racing_registration_and_closing_never_throws_and_runs_each_callback_at_most_once() {
        repeat(2000) { round ->
            val t = CancellationToken.root()
            val runs = AtomicInteger(); val errors = AtomicInteger()
            val start = CountDownLatch(1)
            val closers = (0 until 3).map {
                Thread {
                    start.await()
                    repeat(20) { val h = t.onCancel { runs.incrementAndGet() }; if (it % 2 == 0) h.close() }
                }
            }
            val canceller = Thread { start.await(); try { t.cancel(); t.cancel() } catch (e: Throwable) { errors.incrementAndGet() } }
            (closers + canceller).forEach { it.start() }
            start.countDown()
            (closers + canceller).forEach { it.join() }
            assertEquals(0, errors.get(), "round $round: cancel threw")
            assertTrue(runs.get() <= 60, "round $round: a callback ran twice (${runs.get()})")
        }
    }

    @Test fun a_callback_registered_after_cancel_runs_once_at_once() {
        val t = CancellationToken.root(); t.cancel()
        val n = AtomicInteger()
        t.onCancel { n.incrementAndGet() }; t.cancel()
        assertEquals(1, n.get())
    }
}
