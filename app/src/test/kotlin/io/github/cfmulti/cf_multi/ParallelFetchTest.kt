package io.github.cfmulti.cf_multi

import io.github.cfmulti.cf_multi.core.ParallelFetch
import io.github.cfmulti.cf_multi.core.ParallelSections
import io.github.cfmulti.cf_multi.core.ResourceSectionErrorKind
import io.github.cfmulti.cf_multi.core.SectionGate
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Intra-account parallel fetch (v0.7.7): per-account cap, global
 * cap, 429 stop-launching, deterministic merge order.
 */
class ParallelFetchTest {

    @Test
    fun perAccountCapBoundsInFlight() {
        val gate = SectionGate(maxInFlight = 4, global = Semaphore(100))
        val inFlight = AtomicInteger(0)
        val peak = AtomicInteger(0)
        val release = CountDownLatch(1)
        val tasks = (1..12).map {
            {
                gate.execute(
                    skipped = { -1 },
                    detectRateLimited = { false },
                ) {
                    val now = inFlight.incrementAndGet()
                    peak.updateAndGet { maxOf(it, now) }
                    release.await(5, TimeUnit.SECONDS)
                    inFlight.decrementAndGet()
                    it
                }
            }
        }
        val runner = Thread { ParallelSections.runAll(tasks, maxThreads = 12) }
        runner.start()
        // Wait until the cap is saturated, then let everything go.
        val deadline = System.currentTimeMillis() + 5_000
        while (inFlight.get() < 4 && System.currentTimeMillis() < deadline) {
            Thread.sleep(10)
        }
        assertEquals(4, inFlight.get())
        release.countDown()
        runner.join(5_000)
        assertEquals(4, peak.get())
    }

    @Test
    fun globalCapBoundsAcrossAccounts() {
        val global = Semaphore(3)
        val gates = listOf(
            SectionGate(maxInFlight = 4, global = global),
            SectionGate(maxInFlight = 4, global = global),
        )
        val inFlight = AtomicInteger(0)
        val peak = AtomicInteger(0)
        val tasks = (1..10).map { i ->
            {
                gates[i % 2].execute(
                    skipped = { -1 },
                    detectRateLimited = { false },
                ) {
                    val now = inFlight.incrementAndGet()
                    peak.updateAndGet { maxOf(it, now) }
                    Thread.sleep(30)
                    inFlight.decrementAndGet()
                    i
                }
            }
        }
        ParallelSections.runAll(tasks, maxThreads = 10)
        assertTrue("peak ${peak.get()} exceeds global cap", peak.get() <= 3)
    }

    @Test
    fun rateLimitStopsLaunchingNewSections() {
        val gate = SectionGate(maxInFlight = 1, global = Semaphore(100))
        val launched = AtomicInteger(0)
        fun task(i: Int): () -> String = {
            gate.execute(
                skipped = { "skipped-$i" },
                detectRateLimited = { it == "rate-limited" },
            ) {
                launched.incrementAndGet()
                if (i == 1) "rate-limited" else "ok-$i"
            }
        }
        // The 429 section runs first (deterministic), then the
        // rest are submitted: none may launch after the trip.
        assertEquals("rate-limited", task(1)())
        val results = ParallelSections.runAll(
            (2..6).map { task(it) }, maxThreads = 5,
        )
        assertEquals(1, launched.get())
        assertEquals((2..6).map { "skipped-$it" }, results)
        assertTrue(gate.rateLimited)
    }

    @Test
    fun mergeOrderIsDeclarationOrder() {
        val results = ParallelSections.runAll(
            (1..8).map { i ->
                {
                    Thread.sleep((8 - i) * 10L) // reverse completion
                    i
                }
            },
            maxThreads = 8,
        )
        assertEquals((1..8).toList(), results)
    }

    @Test
    fun skippedErrorIsRateLimited429() {
        val error = ParallelFetch.skippedAfterRateLimit()
        assertEquals(ResourceSectionErrorKind.RATE_LIMITED, error.kind)
        assertEquals(429, error.httpStatus)
        assertTrue(ParallelFetch.isRateLimit(error))
        assertFalse(ParallelFetch.isRateLimit(null))
        assertEquals(4, ParallelFetch.MAX_IN_FLIGHT_PER_ACCOUNT)
        assertEquals(8, ParallelFetch.MAX_IN_FLIGHT_GLOBAL)
    }
}
