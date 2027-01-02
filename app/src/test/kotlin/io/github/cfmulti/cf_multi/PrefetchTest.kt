package io.github.cfmulti.cf_multi

import io.github.cfmulti.cf_multi.core.Account
import io.github.cfmulti.cf_multi.core.PrefetchCandidate
import io.github.cfmulti.cf_multi.core.PrefetchEngine
import io.github.cfmulti.cf_multi.core.PrefetchPlanner
import io.github.cfmulti.cf_multi.core.PrefetchSkipReason
import io.github.cfmulti.cf_multi.core.PrefetchState
import io.github.cfmulti.cf_multi.core.ResourceSection
import io.github.cfmulti.cf_multi.core.ResourceSectionError
import io.github.cfmulti.cf_multi.core.ResourceSectionErrorKind
import io.github.cfmulti.cf_multi.core.ResourceUser
import io.github.cfmulti.cf_multi.core.ResourceWorkerScript
import io.github.cfmulti.cf_multi.core.ResourcesSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure-logic + fake-scheduler tests for slice A prefetch: staleness,
 * eligibility/dedupe/backoff planning, stagger, relative-time text,
 * 429 / no-usable-data save guards, and engine behaviour (isolation,
 * runtime re-checks, shutdown) without Android or network.
 */
class PrefetchTest {

    private val now = 1_700_000_000_000L
    private val minute = 60_000L

    private fun candidate(
        id: String,
        cfId: String? = "cf-$id",
        token: Boolean = true,
        fetchedAt: Long? = null,
    ) = PrefetchCandidate(id, cfId, token, fetchedAt)

    private fun snapshot(
        id: String = "a",
        user: ResourceUser? = ResourceUser(id = "u1"),
        workers: ResourceSection<ResourceWorkerScript> = ResourceSection(),
        dnsError: ResourceSectionError? = null,
    ) = ResourcesSnapshot(
        localAccountId = id,
        cloudflareAccountId = "cf-$id",
        fetchedAtMillis = now,
        user = user,
        workers = workers,
        dnsByZone = if (dnsError == null) {
            emptyMap()
        } else {
            mapOf("z1" to ResourceSection(error = dnsError))
        },
    )

    private fun error(kind: ResourceSectionErrorKind, status: Int? = null) =
        ResourceSectionError(kind, "x", status)

    // ---- planner constants / staleness / stagger --------------------

    @Test
    fun constants() {
        assertEquals(10 * minute, PrefetchPlanner.STALE_AFTER_MILLIS)
        assertEquals(2, PrefetchPlanner.MAX_CONCURRENCY)
        assertEquals(30 * minute, PrefetchPlanner.RATE_LIMIT_BACKOFF_MILLIS)
    }

    @Test
    fun stalenessBoundaries() {
        assertTrue(PrefetchPlanner.isStale(null, now))
        assertFalse(PrefetchPlanner.isStale(now, now))
        assertFalse(PrefetchPlanner.isStale(now - 10 * minute + 1, now))
        // Exactly at the threshold counts as stale.
        assertTrue(PrefetchPlanner.isStale(now - 10 * minute, now))
        assertTrue(PrefetchPlanner.isStale(now - 11 * minute, now))
        // Future timestamp (clock skew) is fresh, never negative-stale.
        assertFalse(PrefetchPlanner.isStale(now + minute, now))
    }

    @Test
    fun staggerDelaysAndCap() {
        assertEquals(0L, PrefetchPlanner.staggerDelayMillis(0))
        assertEquals(750L, PrefetchPlanner.staggerDelayMillis(1))
        assertEquals(1_500L, PrefetchPlanner.staggerDelayMillis(2))
        assertEquals(0L, PrefetchPlanner.staggerDelayMillis(-3))
        assertEquals(
            PrefetchPlanner.MAX_STAGGER_MILLIS,
            PrefetchPlanner.staggerDelayMillis(1_000),
        )
    }

    // ---- relative time ----------------------------------------------

    @Test
    fun relativeTimeTextBuckets() {
        assertEquals("未拉取", PrefetchPlanner.relativeTimeText(null, now))
        assertEquals("刚刚", PrefetchPlanner.relativeTimeText(now, now))
        assertEquals("刚刚", PrefetchPlanner.relativeTimeText(now - 59_999, now))
        assertEquals("刚刚", PrefetchPlanner.relativeTimeText(now + minute, now))
        assertEquals("1分钟前", PrefetchPlanner.relativeTimeText(now - minute, now))
        assertEquals(
            "59分钟前", PrefetchPlanner.relativeTimeText(now - 59 * minute, now),
        )
        assertEquals(
            "1小时前", PrefetchPlanner.relativeTimeText(now - 60 * minute, now),
        )
        assertEquals(
            "23小时前",
            PrefetchPlanner.relativeTimeText(now - 23 * 60 * minute, now),
        )
        assertEquals(
            "1天前", PrefetchPlanner.relativeTimeText(now - 24 * 60 * minute, now),
        )
        assertEquals(
            "3天前", PrefetchPlanner.relativeTimeText(now - 3 * 24 * 60 * minute, now),
        )
    }

    // ---- planning ----------------------------------------------------

    @Test
    fun planEligibilityAndSkipReasons() {
        val plan = PrefetchPlanner.plan(
            listOf(
                candidate("fresh", fetchedAt = now - minute),
                candidate("stale", fetchedAt = now - 11 * minute),
                candidate("never"),
                candidate("notoken", token = false),
                candidate("nocf", cfId = null),
                candidate("blankcf", cfId = "  "),
                candidate("stale"), // duplicate id
                candidate("flying", fetchedAt = now - 11 * minute),
                candidate("backed", fetchedAt = now - 11 * minute),
            ),
            nowMillis = now,
            inFlight = setOf("flying"),
            backoffUntilByAccount = mapOf("backed" to now + minute),
        )
        // Job order follows candidate order; stagger index counts jobs
        // only, not skipped candidates.
        assertEquals(listOf("stale", "never"), plan.jobs.map { it.accountId })
        assertEquals(listOf(0, 1), plan.jobs.map { it.index })
        assertEquals(listOf(0L, 750L), plan.jobs.map { it.delayMillis })
        assertEquals("cf-stale", plan.jobs[0].cloudflareAccountId)
        assertEquals(
            listOf(
                "fresh" to PrefetchSkipReason.FRESH,
                "notoken" to PrefetchSkipReason.NO_SAVED_TOKEN,
                "nocf" to PrefetchSkipReason.NO_CF_ACCOUNT_ID,
                "blankcf" to PrefetchSkipReason.NO_CF_ACCOUNT_ID,
                "stale" to PrefetchSkipReason.DUPLICATE,
                "flying" to PrefetchSkipReason.IN_FLIGHT,
                "backed" to PrefetchSkipReason.RATE_LIMIT_BACKOFF,
            ),
            plan.skipped.map { it.accountId to it.reason },
        )
    }

    @Test
    fun planBackoffExpiryAndCfIdTrim() {
        // Backoff deadline reached exactly = eligible again.
        val plan = PrefetchPlanner.plan(
            listOf(candidate("a", cfId = " cf-a ")),
            nowMillis = now,
            backoffUntilByAccount = mapOf("a" to now),
        )
        assertEquals(1, plan.jobs.size)
        assertEquals("cf-a", plan.jobs[0].cloudflareAccountId)
        assertTrue(PrefetchPlanner.isBackedOff(now + 1, now))
        assertFalse(PrefetchPlanner.isBackedOff(now, now))
        assertFalse(PrefetchPlanner.isBackedOff(null, now))
        assertEquals(
            now + 30 * minute,
            PrefetchPlanner.backoffUntilAfterRateLimit(now),
        )
    }

    @Test
    fun planEmpty() {
        val plan = PrefetchPlanner.plan(emptyList(), now)
        assertTrue(plan.jobs.isEmpty())
        assertTrue(plan.skipped.isEmpty())
    }

    // ---- 429 / usable-data / save guard ------------------------------

    @Test
    fun rateLimitDetection() {
        assertFalse(PrefetchPlanner.isRateLimited(snapshot()))
        assertTrue(
            PrefetchPlanner.isRateLimited(
                snapshot(
                    workers = ResourceSection(
                        error = error(ResourceSectionErrorKind.RATE_LIMITED, 429),
                    ),
                ),
            ),
        )
        // Raw 429 status counts even if kind was mapped elsewhere.
        assertTrue(
            PrefetchPlanner.hasRateLimit(
                listOf(error(ResourceSectionErrorKind.HTTP, 429)),
            ),
        )
        // DNS sub-section errors are included.
        assertTrue(
            PrefetchPlanner.isRateLimited(
                snapshot(
                    dnsError = error(ResourceSectionErrorKind.RATE_LIMITED, 429),
                ),
            ),
        )
        assertFalse(
            PrefetchPlanner.hasRateLimit(
                listOf(null, error(ResourceSectionErrorKind.PERMISSION, 403)),
            ),
        )
    }

    @Test
    fun usableDataAndShouldSave() {
        val good = snapshot()
        assertTrue(PrefetchPlanner.hasUsableData(good))
        assertTrue(PrefetchPlanner.shouldSave(good, hasExistingSnapshot = true))
        assertTrue(PrefetchPlanner.shouldSave(good, hasExistingSnapshot = false))

        // Everything failed (offline): no user, every section errored.
        val dead = ResourcesSnapshot(
            localAccountId = "a",
            cloudflareAccountId = "cf-a",
            fetchedAtMillis = now,
            userError = error(ResourceSectionErrorKind.NETWORK),
            accounts = ResourceSection(
                error = error(ResourceSectionErrorKind.NETWORK),
            ),
            zones = ResourceSection(
                error = error(ResourceSectionErrorKind.NETWORK),
            ),
            workers = ResourceSection(
                error = error(ResourceSectionErrorKind.NETWORK),
            ),
            kvNamespaces = ResourceSection(
                error = error(ResourceSectionErrorKind.NETWORK),
            ),
            d1Databases = ResourceSection(
                error = error(ResourceSectionErrorKind.NETWORK),
            ),
            r2Buckets = ResourceSection(
                error = error(ResourceSectionErrorKind.NETWORK),
            ),
        )
        assertFalse(PrefetchPlanner.hasUsableData(dead))
        // Never clobber an existing cache with a dead fetch...
        assertFalse(PrefetchPlanner.shouldSave(dead, hasExistingSnapshot = true))
        // ...but with no cache it is saved, errors and all.
        assertTrue(PrefetchPlanner.shouldSave(dead, hasExistingSnapshot = false))

        // Partial data but rate-limited: backoff territory, keep cache.
        val limited = snapshot(
            workers = ResourceSection(
                error = error(ResourceSectionErrorKind.RATE_LIMITED, 429),
            ),
        )
        assertTrue(PrefetchPlanner.hasUsableData(limited))
        assertFalse(PrefetchPlanner.shouldSave(limited, hasExistingSnapshot = true))
        assertTrue(PrefetchPlanner.shouldSave(limited, hasExistingSnapshot = false))

        // A section that succeeded with zero items is real data.
        val emptyButOk = snapshot(user = null)
        assertTrue(PrefetchPlanner.hasUsableData(emptyButOk))
    }

    // ---- state --------------------------------------------------------

    @Test
    fun stateDedupeAndBackoff() {
        val state = PrefetchState()
        assertTrue(state.tryAcquire("a"))
        assertFalse(state.tryAcquire("a"))
        assertEquals(setOf("a"), state.inFlightSnapshot())
        state.release("a")
        assertTrue(state.tryAcquire("a"))
        assertNull(state.backoffUntil("a"))
        state.markRateLimited("a", now)
        assertEquals(now + 30 * minute, state.backoffUntil("a"))
        assertEquals(mapOf("a" to now + 30 * minute), state.backoffSnapshot())
    }

    // ---- engine (fake scheduler, synchronous drain) -------------------

    /** Captures scheduled tasks; drain() runs them FIFO, including
     *  tasks scheduled while draining. Cancel removes the task. */
    private class FakeScheduler {
        val delays = mutableListOf<Long>()
        private val queue = ArrayDeque<Runnable>()
        val schedule: (Long, Runnable) -> () -> Unit = { delay, task ->
            delays += delay
            queue.addLast(task)
            ({ queue.remove(task) })
        }

        fun runNext(): Boolean {
            val task = queue.removeFirstOrNull() ?: return false
            task.run()
            return true
        }

        fun drain() {
            while (runNext()) {
                // keep draining tasks scheduled by tasks
            }
        }

        val pending: Int get() = queue.size
    }

    private fun account(id: String, cfId: String? = "cf-$id") = Account(
        id = id,
        label = id,
        cloudflareAccountId = cfId,
        createdAtMillis = 0L,
        updatedAtMillis = 0L,
    )

    @Test
    fun engineFetchesOnlyEligibleAndSaves() {
        val scheduler = FakeScheduler()
        val fetched = mutableListOf<Triple<String, String, String>>()
        val saved = mutableListOf<ResourcesSnapshot>()
        val fetchedAt = mapOf(
            "stale" to now - 11 * minute,
            "fresh" to now - minute,
            "notoken" to null,
        )
        val engine = PrefetchEngine(
            accounts = {
                listOf(account("stale"), account("fresh"), account("notoken"))
            },
            hasSavedToken = { it != "notoken" },
            loadToken = { "tok-$it" },
            snapshotFetchedAt = { fetchedAt[it] },
            saveSnapshot = { saved += it },
            fetchSnapshot = { token, localId, cfId, _ ->
                fetched += Triple(token, localId, cfId)
                snapshot(localId)
            },
            clock = { now },
            schedule = scheduler.schedule,
        )
        engine.start()
        scheduler.drain()
        assertEquals(
            listOf(Triple("tok-stale", "stale", "cf-stale")), fetched,
        )
        assertEquals(listOf("stale"), saved.map { it.localAccountId })
        // Planning task (0) then the single job at stagger index 0.
        assertEquals(listOf(0L, 0L), scheduler.delays)
        assertEquals(1, engine.lastPlan?.jobs?.size)
        assertTrue(engine.state.inFlightSnapshot().isEmpty())
    }

    @Test
    fun engineStaggersJobsByIndex() {
        val scheduler = FakeScheduler()
        val engine = PrefetchEngine(
            accounts = { listOf(account("a"), account("b"), account("c")) },
            hasSavedToken = { true },
            loadToken = { "tok" },
            snapshotFetchedAt = { null },
            saveSnapshot = {},
            fetchSnapshot = { _, localId, _, _ -> snapshot(localId) },
            clock = { now },
            schedule = scheduler.schedule,
        )
        engine.start()
        scheduler.drain()
        assertEquals(listOf(0L, 0L, 750L, 1_500L), scheduler.delays)
    }

    @Test
    fun engineRateLimitBacksOffAndKeepsExistingCache() {
        val scheduler = FakeScheduler()
        var fetchCount = 0
        val saved = mutableListOf<ResourcesSnapshot>()
        val engine = PrefetchEngine(
            accounts = { listOf(account("a")) },
            hasSavedToken = { true },
            loadToken = { "tok" },
            // Existing (stale) cache present.
            snapshotFetchedAt = { now - 11 * minute },
            saveSnapshot = { saved += it },
            fetchSnapshot = { _, localId, _, _ ->
                fetchCount++
                snapshot(
                    localId,
                    workers = ResourceSection(
                        error = error(ResourceSectionErrorKind.RATE_LIMITED, 429),
                    ),
                )
            },
            clock = { now },
            schedule = scheduler.schedule,
        )
        engine.start()
        scheduler.drain()
        assertEquals(1, fetchCount)
        assertTrue(saved.isEmpty()) // degraded fetch kept off the cache
        assertEquals(now + 30 * minute, engine.state.backoffUntil("a"))

        // Reopen inside the backoff window: planner skips, no refetch.
        engine.start()
        scheduler.drain()
        assertEquals(1, fetchCount)
        assertEquals(
            PrefetchSkipReason.RATE_LIMIT_BACKOFF,
            engine.lastPlan?.skipped?.single()?.reason,
        )
    }

    @Test
    fun engineRechecksFreshnessAndTokenAtRunTime() {
        val scheduler = FakeScheduler()
        var fetchedAt: Long? = now - 11 * minute
        var token: String? = "tok"
        var fetchCount = 0
        val engine = PrefetchEngine(
            accounts = { listOf(account("a")) },
            hasSavedToken = { true },
            loadToken = { token },
            snapshotFetchedAt = { fetchedAt },
            saveSnapshot = {},
            fetchSnapshot = { _, localId, _, _ ->
                fetchCount++
                snapshot(localId)
            },
            clock = { now },
            schedule = scheduler.schedule,
        )
        // Manual refresh lands while the job waits: job must skip.
        engine.start()
        scheduler.runNext() // planning only; job queued
        fetchedAt = now
        scheduler.drain()
        assertEquals(0, fetchCount)

        // Token deleted while queued: job must skip, not crash.
        fetchedAt = now - 11 * minute
        engine.start()
        scheduler.runNext()
        token = null
        scheduler.drain()
        assertEquals(0, fetchCount)
        assertTrue(engine.state.inFlightSnapshot().isEmpty())
    }

    @Test
    fun engineIsolatesPerAccountFailure() {
        val scheduler = FakeScheduler()
        val saved = mutableListOf<String>()
        val engine = PrefetchEngine(
            accounts = { listOf(account("bad"), account("good")) },
            hasSavedToken = { true },
            loadToken = { "tok" },
            snapshotFetchedAt = { null },
            saveSnapshot = { saved += it.localAccountId },
            fetchSnapshot = { _, localId, _, _ ->
                if (localId == "bad") throw RuntimeException("boom")
                snapshot(localId)
            },
            clock = { now },
            schedule = scheduler.schedule,
        )
        engine.start()
        scheduler.drain()
        assertEquals(listOf("good"), saved)
        assertTrue(engine.state.inFlightSnapshot().isEmpty())
    }

    @Test
    fun engineShutdownCancelsQueuedAndSuppressesSave() {
        val scheduler = FakeScheduler()
        var fetchCount = 0
        val engine = PrefetchEngine(
            accounts = { listOf(account("a"), account("b")) },
            hasSavedToken = { true },
            loadToken = { "tok" },
            snapshotFetchedAt = { null },
            saveSnapshot = {},
            fetchSnapshot = { _, localId, _, _ ->
                fetchCount++
                snapshot(localId)
            },
            clock = { now },
            schedule = scheduler.schedule,
        )
        engine.start()
        scheduler.runNext() // planning; both jobs queued
        assertEquals(2, scheduler.pending)
        engine.shutdown()
        assertEquals(0, scheduler.pending)
        scheduler.drain()
        assertEquals(0, fetchCount)
        // Start after shutdown is a no-op.
        engine.start()
        assertEquals(0, scheduler.pending)
        engine.shutdown() // idempotent
    }

    @Test
    fun engineShutdownDuringFetchSuppressesSave() {
        val scheduler = FakeScheduler()
        val saved = mutableListOf<ResourcesSnapshot>()
        lateinit var engine: PrefetchEngine
        engine = PrefetchEngine(
            accounts = { listOf(account("a")) },
            hasSavedToken = { true },
            loadToken = { "tok" },
            snapshotFetchedAt = { null },
            saveSnapshot = { saved += it },
            fetchSnapshot = { _, localId, _, _ ->
                engine.shutdown() // activity destroyed mid-fetch
                snapshot(localId)
            },
            clock = { now },
            schedule = scheduler.schedule,
        )
        engine.start()
        scheduler.drain()
        assertTrue(saved.isEmpty())
    }

    // ---- force refresh (group refresh, slice C) ----------------------

    @Test
    fun planForceBypassesFreshOnly() {
        val plan = PrefetchPlanner.plan(
            listOf(
                // Both halves fresh (usageTracked): FRESH without force.
                PrefetchCandidate(
                    "fresh", "cf-fresh", true, now - minute,
                    usageFetchedAtMillis = now - minute,
                ),
                candidate("fresh-notoken", token = false, fetchedAt = now),
                candidate("fresh-nocf", cfId = null, fetchedAt = now),
                candidate("fresh-flying", fetchedAt = now),
                candidate("fresh-backed", fetchedAt = now),
                candidate("fresh"), // duplicate of the forced id
                PrefetchCandidate(
                    "other-fresh", "cf-other-fresh", true, now - minute,
                    usageFetchedAtMillis = now - minute,
                ),
            ),
            nowMillis = now,
            inFlight = setOf("fresh-flying"),
            backoffUntilByAccount = mapOf("fresh-backed" to now + minute),
            usageTracked = true,
            forceIds = setOf(
                "fresh", "fresh-notoken", "fresh-nocf",
                "fresh-flying", "fresh-backed",
            ),
        )
        // Only the forced fresh account is planned, marked force;
        // every other rule still skips, and unforced fresh stays FRESH.
        assertEquals(listOf("fresh"), plan.jobs.map { it.accountId })
        assertTrue(plan.jobs.single().force)
        assertEquals(
            listOf(
                "fresh-notoken" to PrefetchSkipReason.NO_SAVED_TOKEN,
                "fresh-nocf" to PrefetchSkipReason.NO_CF_ACCOUNT_ID,
                "fresh-flying" to PrefetchSkipReason.IN_FLIGHT,
                "fresh-backed" to PrefetchSkipReason.RATE_LIMIT_BACKOFF,
                "fresh" to PrefetchSkipReason.DUPLICATE,
                "other-fresh" to PrefetchSkipReason.FRESH,
            ),
            plan.skipped.map { it.accountId to it.reason },
        )
        // Unforced jobs are never marked force.
        val plain = PrefetchPlanner.plan(
            listOf(candidate("stale", fetchedAt = now - 11 * minute)), now,
        )
        assertFalse(plain.jobs.single().force)
    }

    @Test
    fun engineRefreshAccountsForcesFreshAndOnlyNamedIds() {
        val scheduler = FakeScheduler()
        val fetched = mutableListOf<String>()
        var usageFetches = 0
        val finished = mutableListOf<String>()
        val engine = PrefetchEngine(
            accounts = {
                listOf(account("a"), account("b"), account("c"))
            },
            hasSavedToken = { true },
            loadToken = { "tok" },
            // All caches fresh: plain start() would plan nothing.
            snapshotFetchedAt = { now - minute },
            saveSnapshot = {},
            fetchSnapshot = { _, localId, _, _ ->
                fetched += localId
                snapshot(localId)
            },
            usageFetchedAt = { now - minute },
            prefetchUsage = { _, _, _, _ -> usageFetches++; false },
            onJobFinished = { finished += it },
            clock = { now },
            schedule = scheduler.schedule,
        )
        engine.refreshAccounts(setOf("b", "a", "missing"))
        scheduler.drain()
        // Account-list order, only named ids, both halves forced.
        assertEquals(listOf("a", "b"), fetched)
        assertEquals(2, usageFetches)
        assertEquals(listOf("a", "b"), finished)
        assertTrue(engine.state.inFlightSnapshot().isEmpty())

        // Empty set / after shutdown: no-op.
        engine.refreshAccounts(emptySet())
        assertEquals(0, scheduler.pending)
        engine.shutdown()
        engine.refreshAccounts(setOf("a"))
        assertEquals(0, scheduler.pending)
    }

    @Test
    fun engineRefreshAccountsStillSkipsBackoffInflightAndNoToken() {
        val scheduler = FakeScheduler()
        var fetchCount = 0
        val engine = PrefetchEngine(
            accounts = {
                listOf(account("backed"), account("flying"), account("notoken"))
            },
            hasSavedToken = { it != "notoken" },
            loadToken = { "tok" },
            snapshotFetchedAt = { now - minute },
            saveSnapshot = {},
            fetchSnapshot = { _, localId, _, _ ->
                fetchCount++
                snapshot(localId)
            },
            clock = { now },
            schedule = scheduler.schedule,
        )
        engine.state.markRateLimited("backed", now)
        assertTrue(engine.state.tryAcquire("flying"))
        engine.refreshAccounts(setOf("backed", "flying", "notoken"))
        scheduler.drain()
        assertEquals(0, fetchCount)
        assertEquals(
            listOf(
                "backed" to PrefetchSkipReason.RATE_LIMIT_BACKOFF,
                "flying" to PrefetchSkipReason.IN_FLIGHT,
                "notoken" to PrefetchSkipReason.NO_SAVED_TOKEN,
            ),
            engine.lastPlan?.skipped?.map { it.accountId to it.reason },
        )
        engine.state.release("flying")
    }

    @Test
    fun engineOnJobFinishedFiresOnFailureAndIsOptional() {
        val scheduler = FakeScheduler()
        val finished = mutableListOf<String>()
        val engine = PrefetchEngine(
            accounts = { listOf(account("bad")) },
            hasSavedToken = { true },
            loadToken = { "tok" },
            snapshotFetchedAt = { null },
            saveSnapshot = {},
            fetchSnapshot = { _, _, _, _ -> throw RuntimeException("boom") },
            onJobFinished = { finished += it },
            clock = { now },
            schedule = scheduler.schedule,
        )
        engine.start()
        scheduler.drain()
        assertEquals(listOf("bad"), finished)
        // A throwing callback cannot break the engine.
        val scheduler2 = FakeScheduler()
        val engine2 = PrefetchEngine(
            accounts = { listOf(account("a")) },
            hasSavedToken = { true },
            loadToken = { "tok" },
            snapshotFetchedAt = { null },
            saveSnapshot = {},
            fetchSnapshot = { _, localId, _, _ -> snapshot(localId) },
            onJobFinished = { throw RuntimeException("ui boom") },
            clock = { now },
            schedule = scheduler2.schedule,
        )
        engine2.start()
        scheduler2.drain()
        assertTrue(engine2.state.inFlightSnapshot().isEmpty())
    }

    @Test
    fun engineUsageRateLimitMarksBackoff() {
        val scheduler = FakeScheduler()
        val saved = mutableListOf<String>()
        val engine = PrefetchEngine(
            accounts = { listOf(account("a")) },
            hasSavedToken = { true },
            loadToken = { "tok" },
            snapshotFetchedAt = { null },
            saveSnapshot = { saved += it.localAccountId },
            fetchSnapshot = { _, localId, _, _ -> snapshot(localId) },
            prefetchUsage = { _, _, _, _ -> true },
            clock = { now },
            schedule = scheduler.schedule,
        )
        engine.start()
        scheduler.drain()
        // Snapshot still saved; usage 429 only adds backoff.
        assertEquals(listOf("a"), saved)
        assertEquals(now + 30 * minute, engine.state.backoffUntil("a"))
    }
}
