package io.github.cfmulti.cf_multi.core

import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore

/**
 * Intra-account parallel section fetching (v0.7.7).
 *
 * Concurrency shape (lz spec): at most 2 accounts prefetch at once
 * ([PrefetchPlanner.MAX_CONCURRENCY], unchanged); WITHIN one account
 * the independent sections — resources GET sections and GraphQL
 * usage sections — fetch in parallel instead of one after another.
 *
 * Bounds, so parallelism cannot turn into a 429 storm:
 *  - [SectionGate] caps in-flight sections per account at
 *    [MAX_IN_FLIGHT_PER_ACCOUNT] (4). One gate instance is shared by
 *    the resources fetch and the usage fetch of the same account
 *    refresh, so the cap covers both together, not 4 + 4.
 *  - A process-wide semaphore caps total in-flight sections at
 *    [MAX_IN_FLIGHT_GLOBAL] (8 = 2 prefetch accounts x 4), so a
 *    manual refresh overlapping prefetch cannot exceed it either.
 *  - The first section that surfaces HTTP 429 (after the API
 *    layer's own bounded Retry-After retries) trips the gate:
 *    sections not yet launched are NOT launched — they return a
 *    RATE_LIMITED "skipped" error immediately. Sections already in
 *    flight finish normally. The caller still sees a rate-limited
 *    result, so the existing account backoff and
 *    degraded-never-overwrites-good-cache rules apply unchanged.
 *  - Pagination inside one section stays sequential (page N+1
 *    depends on page N's result_info), and DNS sections still wait
 *    for the zones section that names them.
 *
 * Merge is deterministic: [ParallelSections.runAll] returns results
 * in task-list order regardless of completion order, and each task
 * writes only its own result slot, so no shared mutable state is
 * touched by section threads. Per-section isolation is unchanged:
 * a section failure is that section's error value, never a throw
 * across sections.
 */
object ParallelFetch {
    /** In-flight section cap for one account (resources + usage). */
    const val MAX_IN_FLIGHT_PER_ACCOUNT: Int = 4

    /** Process-wide in-flight section cap across all accounts. */
    const val MAX_IN_FLIGHT_GLOBAL: Int = 8

    /** Shared global bound; fair so a manual refresh is not starved
     *  behind queued prefetch sections. */
    internal val globalSemaphore = Semaphore(MAX_IN_FLIGHT_GLOBAL, true)

    /** Error for a section that was never launched because an
     *  earlier section of the same account hit 429. Kind/status are
     *  RATE_LIMITED/429 on purpose: backoff + cache-protection logic
     *  keys off exactly that. */
    fun skippedAfterRateLimit(): ResourceSectionError = ResourceSectionError(
        ResourceSectionErrorKind.RATE_LIMITED,
        "同账号已有分段触发限流（HTTP 429），本分段未发起请求，稍后再刷新",
        429,
    )

    fun isRateLimit(error: ResourceSectionError?): Boolean =
        error != null &&
            (error.kind == ResourceSectionErrorKind.RATE_LIMITED ||
                error.httpStatus == 429)
}

/**
 * Per-account section gate: concurrency cap + 429 stop-launching.
 * Thread-safe; one instance per account refresh (prefetch job or
 * manual/auto refresh), shared by its resources + usage fetches.
 */
class SectionGate(
    maxInFlight: Int = ParallelFetch.MAX_IN_FLIGHT_PER_ACCOUNT,
    private val global: Semaphore = ParallelFetch.globalSemaphore,
) {
    private val local = Semaphore(maxInFlight.coerceAtLeast(1), true)

    /** True once any launched section surfaced 429. Volatile: read
     *  by every section thread before launching. */
    @Volatile
    var rateLimited: Boolean = false
        private set

    fun markRateLimited() {
        rateLimited = true
    }

    /**
     * Run one section under the caps. If the gate already tripped
     * (before or while waiting for a permit), [skipped] is returned
     * and [block] never runs — no request is launched. [detect]
     * inspects a completed result; a rate-limited result trips the
     * gate for sections not yet launched. Interrupt while waiting
     * (shutdown) also yields [skipped] and re-sets the interrupt
     * flag, so teardown stays prompt without launching requests.
     */
    fun <T> execute(
        skipped: () -> T,
        detectRateLimited: (T) -> Boolean,
        block: () -> T,
    ): T {
        if (rateLimited) return skipped()
        try {
            local.acquire()
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            return skipped()
        }
        try {
            global.acquire()
        } catch (_: InterruptedException) {
            local.release()
            Thread.currentThread().interrupt()
            return skipped()
        }
        try {
            // Re-check after acquiring: a sibling may have tripped
            // the gate while this section waited for a permit.
            if (rateLimited) return skipped()
            val result = block()
            if (detectRateLimited(result)) markRateLimited()
            return result
        } finally {
            global.release()
            local.release()
        }
    }
}

/** Run independent section tasks on a bounded daemon pool and
 *  return results in task order (deterministic merge). */
object ParallelSections {

    /**
     * At most [maxThreads] tasks run at once (the [SectionGate]
     * additionally caps actual in-flight requests; extra threads
     * here only wait on the gate). A task that throws propagates
     * after all tasks settle — section tasks are expected to return
     * error values, so a throw is a programming error, not a
     * section failure. Single-task lists run inline, no pool.
     */
    fun <T> runAll(
        tasks: List<() -> T>,
        maxThreads: Int = ParallelFetch.MAX_IN_FLIGHT_PER_ACCOUNT,
    ): List<T> {
        if (tasks.isEmpty()) return emptyList()
        if (tasks.size == 1) return listOf(tasks[0]())
        val pool = Executors.newFixedThreadPool(
            minOf(maxThreads.coerceAtLeast(1), tasks.size),
        ) { runnable ->
            Thread(runnable, "cf-section").apply { isDaemon = true }
        }
        try {
            val futures = tasks.map { task ->
                pool.submit(Callable { task() })
            }
            // Collect in task order: completion order never leaks
            // into the merged result.
            return futures.map { it.get() }
        } finally {
            pool.shutdown()
        }
    }
}
