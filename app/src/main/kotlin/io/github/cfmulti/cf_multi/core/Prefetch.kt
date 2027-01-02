package io.github.cfmulti.cf_multi.core

import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * Background resources prefetch (slice A): on app open, quietly refresh
 * the persisted resources snapshot of every account that (a) has an
 * opt-in saved API token and (b) whose snapshot is missing or older
 * than [PrefetchPlanner.STALE_AFTER_MILLIS], so the resources page /
 * account list can show fresh data plus a relative "x分钟前" stamp
 * without the user opening each account and tapping refresh.
 *
 * Token / fingerprint semantics — read before changing:
 *  - Prefetch uses ONLY the opt-in stored-token path
 *    ([ResourcesStore.hasSavedToken] / [ResourcesStore.loadToken],
 *    `tokens.v1`), exactly the same ungated path the resources page's
 *    manual refresh already uses (`refreshWithSavedToken` loads the
 *    saved token with no fingerprint/biometric prompt; the vault and
 *    its unlock gate are a separate store and are NEVER touched here).
 *    So prefetch introduces no new credential exposure: it exercises,
 *    in the background, a read the user already authorised by opting
 *    in to "加密保存 Token 以便刷新" and that manual refresh performs
 *    without a prompt today. If manual refresh ever becomes
 *    fingerprint-gated, prefetch must be revisited at the same time —
 *    it must not become a silent bypass of a gate added later.
 *  - Accounts without a saved token are never prefetched (one-shot
 *    tokens stay memory-only; there is nothing to load).
 *  - The token value is held only in a local variable for the fetch
 *    call; it is never logged, persisted anywhere new, or put in any
 *    state object / toString.
 *
 * GraphQL usage: since v0.7.7 usage has a persisted encrypted
 * cache (`usage.v1`, importing/UsageStore.kt), so prefetch fetches
 * it too — resources sections and usage sections in parallel under
 * one shared [SectionGate] (per-account cap 4, global cap 8, first
 * 429 stops launching new sections; core/ParallelFetch.kt). Only
 * the stale half is fetched: a fresh snapshot with stale usage
 * fetches usage only, and vice versa. The usage seam returns
 * whether usage was rate-limited; persisting (with the
 * degraded-never-overwrites-good-cache guard) is the wiring's job,
 * mirroring [PrefetchPlanner.shouldSave] for the snapshot.
 *
 * Failure posture (background work must never make things worse):
 *  - Per-account isolation: one account throwing never stops others,
 *    and nothing surfaces to the UI.
 *  - A fetch whose sections are rate-limited (HTTP 429 after the API
 *    layer's own bounded retries) puts the account into a 30-minute
 *    backoff and does not overwrite an existing snapshot with the
 *    degraded one.
 *  - A fetch with no usable data at all (e.g. offline: every section
 *    errored, no user) likewise never overwrites an existing snapshot;
 *    the old cache + its honest timestamp stays.
 *  - [PrefetchEngine.shutdown] (activity destroy) cancels queued jobs
 *    and suppresses the save of any fetch still in flight.
 *
 * This file lives in `core` and therefore imports nothing from
 * `importing`/`ui` (core has no cross-package imports): the engine
 * takes injected seams and MainActivity wires the real
 * ResourcesApi/ResourcesStore. All decision logic is the pure
 * [PrefetchPlanner], unit-tested without Android or network.
 */

/** One account as the planner sees it. No secrets: [hasSavedToken] is
 *  a boolean probe, the token itself is loaded only inside the job. */
data class PrefetchCandidate(
    val accountId: String,
    /** Cloudflare account id; null/blank = account-scoped sections
     *  cannot be fetched (the page refuses manual refresh the same
     *  way), so the account is skipped rather than half-fetched. */
    val cloudflareAccountId: String?,
    val hasSavedToken: Boolean,
    /** [ResourcesSnapshot.fetchedAtMillis] of the cached snapshot,
     *  or null when there is none. */
    val snapshotFetchedAtMillis: Long?,
    /** Fetch time of the cached GraphQL usage (`usage.v1`), or
     *  null when there is none. Only consulted when the planner is
     *  told usage is tracked (production wiring fetches it). */
    val usageFetchedAtMillis: Long? = null,
)

enum class PrefetchSkipReason {
    /** Same account id appeared twice in the candidate list. */
    DUPLICATE,
    /** No opt-in saved token; one-shot tokens are never prefetched. */
    NO_SAVED_TOKEN,
    /** No Cloudflare account id filled in yet. */
    NO_CF_ACCOUNT_ID,
    /** A prefetch for this account is already queued/running. */
    IN_FLIGHT,
    /** Inside the post-429 backoff window for this account. */
    RATE_LIMIT_BACKOFF,
    /** Snapshot is younger than the stale threshold. */
    FRESH,
}

data class PrefetchJob(
    val accountId: String,
    val cloudflareAccountId: String,
    /** Position among planned jobs (0-based); drives the stagger. */
    val index: Int,
    /** Delay before this job starts, spreading the burst. */
    val delayMillis: Long,
    /** User-intent refresh (group refresh): bypasses the FRESH
     *  staleness skip at plan time and the run-time stale re-check,
     *  for both the snapshot and usage halves. Token / CF-id /
     *  in-flight / 429-backoff rules still apply unchanged. */
    val force: Boolean = false,
)

data class PrefetchSkipped(
    val accountId: String,
    val reason: PrefetchSkipReason,
)

data class PrefetchPlan(
    val jobs: List<PrefetchJob>,
    val skipped: List<PrefetchSkipped>,
)

/** Pure prefetch decisions: staleness, eligibility, dedupe, stagger,
 *  429 backoff, relative-time text. No I/O, no clock reads — `now` is
 *  always passed in, so every rule is deterministically testable. */
object PrefetchPlanner {

    /** Snapshot older than this (or absent) is worth a background
     *  refresh. Deliberately much shorter than the UI's 1-hour
     *  "过期" mark ([ResourcesSnapshot.STALE_AFTER_MILLIS]): prefetch
     *  freshness and stale-labelling are different concerns. */
    const val STALE_AFTER_MILLIS: Long = 10 * 60 * 1000L

    /** At most this many account fetches run at once. */
    const val MAX_CONCURRENCY: Int = 2

    /** Extra start delay per planned-job index (job 0 starts at once,
     *  job 1 after this, job 2 after twice this, ...), so opening the
     *  app with many accounts does not fire every fetch in one burst
     *  even though two may run concurrently. */
    const val STAGGER_MILLIS_PER_INDEX: Long = 750L

    /** Stagger cap: the last of many accounts still starts promptly;
     *  the concurrency cap, not the stagger, bounds the load. */
    const val MAX_STAGGER_MILLIS: Long = 15_000L

    /** After a rate-limited (429) fetch, skip this account for this
     *  long — longer than the stale threshold, so a quick app reopen
     *  does not immediately re-hit a throttling API. The API layer
     *  already retried with Retry-After before surfacing the 429. */
    const val RATE_LIMIT_BACKOFF_MILLIS: Long = 30 * 60 * 1000L

    /** Missing snapshot is always stale; exactly at the threshold
     *  counts as stale; a future timestamp (clock skew) is fresh. */
    fun isStale(snapshotFetchedAtMillis: Long?, nowMillis: Long): Boolean =
        snapshotFetchedAtMillis == null ||
            nowMillis - snapshotFetchedAtMillis >= STALE_AFTER_MILLIS

    fun staggerDelayMillis(index: Int): Long =
        (index.coerceAtLeast(0) * STAGGER_MILLIS_PER_INDEX)
            .coerceAtMost(MAX_STAGGER_MILLIS)

    fun backoffUntilAfterRateLimit(nowMillis: Long): Long =
        nowMillis + RATE_LIMIT_BACKOFF_MILLIS

    fun isBackedOff(backoffUntilMillis: Long?, nowMillis: Long): Boolean =
        backoffUntilMillis != null && nowMillis < backoffUntilMillis

    /**
     * Decide who gets prefetched. Eligibility, in check order per
     * candidate: not a duplicate id, has a saved token, has a
     * Cloudflare account id, not already in flight, not in 429
     * backoff, snapshot stale. Input order is preserved for jobs
     * (account-list order), and each job's stagger follows its job
     * index, not its candidate index.
     *
     * [forceIds] (user-intent group refresh) bypasses ONLY the
     * FRESH check: duplicate / no-token / no-CF-id / in-flight /
     * backoff skips still win, in the same order.
     */
    fun plan(
        candidates: List<PrefetchCandidate>,
        nowMillis: Long,
        inFlight: Set<String> = emptySet(),
        backoffUntilByAccount: Map<String, Long> = emptyMap(),
        /** True when usage is prefetched too: an account is then
         *  eligible when EITHER cache is stale, fresh only when
         *  both are fresh. */
        usageTracked: Boolean = false,
        forceIds: Set<String> = emptySet(),
    ): PrefetchPlan {
        val jobs = mutableListOf<PrefetchJob>()
        val skipped = mutableListOf<PrefetchSkipped>()
        val seen = mutableSetOf<String>()
        for (candidate in candidates) {
            val id = candidate.accountId
            val cfId = candidate.cloudflareAccountId?.trim()?.ifEmpty { null }
            val reason = when {
                !seen.add(id) -> PrefetchSkipReason.DUPLICATE
                !candidate.hasSavedToken -> PrefetchSkipReason.NO_SAVED_TOKEN
                cfId == null -> PrefetchSkipReason.NO_CF_ACCOUNT_ID
                id in inFlight -> PrefetchSkipReason.IN_FLIGHT
                isBackedOff(backoffUntilByAccount[id], nowMillis) ->
                    PrefetchSkipReason.RATE_LIMIT_BACKOFF
                id !in forceIds &&
                    !isStale(candidate.snapshotFetchedAtMillis, nowMillis) &&
                    (!usageTracked ||
                        !isStale(candidate.usageFetchedAtMillis, nowMillis)) ->
                    PrefetchSkipReason.FRESH
                else -> null
            }
            if (reason != null || cfId == null) {
                skipped += PrefetchSkipped(
                    id, reason ?: PrefetchSkipReason.NO_CF_ACCOUNT_ID,
                )
            } else {
                val index = jobs.size
                jobs += PrefetchJob(
                    id, cfId, index, staggerDelayMillis(index),
                    force = id in forceIds,
                )
            }
        }
        return PrefetchPlan(jobs, skipped)
    }

    /** True when any section error is a rate limit (kind or raw 429).
     *  For GraphQL usage sections, pass their errors the same way. */
    fun hasRateLimit(errors: Iterable<ResourceSectionError?>): Boolean =
        errors.any {
            it != null && (it.kind == ResourceSectionErrorKind.RATE_LIMITED ||
                it.httpStatus == 429)
        }

    /** Every section error of a snapshot, user error included. */
    fun sectionErrors(snapshot: ResourcesSnapshot): List<ResourceSectionError?> =
        listOf(
            snapshot.userError,
            snapshot.accounts.error,
            snapshot.zones.error,
            snapshot.workers.error,
            snapshot.kvNamespaces.error,
            snapshot.d1Databases.error,
            snapshot.r2Buckets.error,
        ) + snapshot.dnsByZone.values.map { it.error }

    fun isRateLimited(snapshot: ResourcesSnapshot): Boolean =
        hasRateLimit(sectionErrors(snapshot))

    /**
     * True when the snapshot carries anything worth showing: a user,
     * or at least one section that succeeded (even with zero items —
     * "account genuinely has no Workers" is real data). False only
     * when everything failed, e.g. offline; such a snapshot must not
     * replace an existing cache.
     */
    fun hasUsableData(snapshot: ResourcesSnapshot): Boolean {
        if (snapshot.user != null) return true
        val sections: List<ResourceSection<*>> = listOf(
            snapshot.accounts, snapshot.zones, snapshot.workers,
            snapshot.kvNamespaces, snapshot.d1Databases, snapshot.r2Buckets,
        ) + snapshot.dnsByZone.values
        return sections.any { it.error == null }
    }

    /**
     * Whether a freshly fetched snapshot may replace the cached one:
     * never replace an existing cache with a rate-limited or entirely
     * failed fetch; with no existing cache, even a partial/degraded
     * snapshot is saved (it is all the page would have, errors and
     * all, exactly as a manual refresh would leave it).
     */
    fun shouldSave(fresh: ResourcesSnapshot, hasExistingSnapshot: Boolean): Boolean =
        !hasExistingSnapshot ||
            (hasUsableData(fresh) && !isRateLimited(fresh))

    /**
     * Relative fetch-time label for UI rows: 刚刚 / x分钟前 / x小时前 /
     * x天前. Future timestamps (clock skew) read 刚刚; null (never
     * fetched) reads 未拉取 so callers need no special case.
     */
    fun relativeTimeText(fetchedAtMillis: Long?, nowMillis: Long): String {
        if (fetchedAtMillis == null) return "未拉取"
        val elapsed = nowMillis - fetchedAtMillis
        if (elapsed < 60_000L) return "刚刚"
        val minutes = elapsed / 60_000L
        if (minutes < 60L) return "${minutes}分钟前"
        val hours = minutes / 60L
        if (hours < 24L) return "${hours}小时前"
        return "${hours / 24L}天前"
    }
}

/**
 * Thread-safe runtime state shared across planning rounds: which
 * accounts are queued/running (dedupe) and each account's 429
 * backoff deadline. In-memory only — a process restart forgets
 * backoff, which is acceptable because the stale threshold still
 * bounds refetch frequency and the API layer retries 429 itself.
 */
class PrefetchState {
    private val inFlight = mutableSetOf<String>()
    private val backoffUntil = mutableMapOf<String, Long>()

    /** Atomically claim [accountId]; false = already in flight. */
    @Synchronized
    fun tryAcquire(accountId: String): Boolean = inFlight.add(accountId)

    @Synchronized
    fun release(accountId: String) {
        inFlight.remove(accountId)
    }

    @Synchronized
    fun inFlightSnapshot(): Set<String> = inFlight.toSet()

    @Synchronized
    fun markRateLimited(accountId: String, nowMillis: Long) {
        backoffUntil[accountId] =
            PrefetchPlanner.backoffUntilAfterRateLimit(nowMillis)
    }

    @Synchronized
    fun backoffSnapshot(): Map<String, Long> = backoffUntil.toMap()

    @Synchronized
    fun backoffUntil(accountId: String): Long? = backoffUntil[accountId]
}

/**
 * Background executor around [PrefetchPlanner]. Planning (account
 * list + token probes + snapshot timestamps — all encrypted-KV reads)
 * and every fetch run off the caller's thread on a 2-thread scheduled
 * pool: at most [PrefetchPlanner.MAX_CONCURRENCY] fetches at once,
 * queued jobs wait out their stagger without occupying a thread.
 *
 * Seams are injected so `core` stays free of `importing` types and
 * tests can drive the engine synchronously; production wiring is in
 * MainActivity (ResourcesApi.fetchAll + ResourcesStore). [start] is
 * idempotent while running; after [shutdown] it is a no-op (one
 * engine per activity instance).
 */
class PrefetchEngine(
    private val accounts: () -> List<Account>,
    private val hasSavedToken: (String) -> Boolean,
    private val loadToken: (String) -> String?,
    private val snapshotFetchedAt: (String) -> Long?,
    private val saveSnapshot: (ResourcesSnapshot) -> Unit,
    /** Blocking fetch of one account's snapshot (ResourcesApi.fetchAll
     *  in production, sections parallel under [SectionGate]).
     *  Called on a pool thread, never the UI thread. */
    private val fetchSnapshot: (
        token: String, localAccountId: String,
        cloudflareAccountId: String, gate: SectionGate,
    ) -> ResourcesSnapshot,
    /** Fetch time of the cached usage, or null. Consulted only
     *  when [prefetchUsage] is wired. */
    private val usageFetchedAt: (String) -> Long? = { null },
    /**
     * GraphQL-usage fetch + persist (usage.v1 in production);
     * returns true when usage was rate-limited. Runs concurrently
     * with the snapshot fetch under the same gate. Its failure
     * never loses the saved snapshot.
     */
    private val prefetchUsage: ((
        token: String, localAccountId: String,
        cloudflareAccountId: String, gate: SectionGate,
    ) -> Boolean)? = null,
    /** Invoked (on a pool thread, any outcome) after a job
     *  finishes and its in-flight claim is released, so the host
     *  can refresh list UI from the updated caches. Suppressed
     *  after [shutdown]. Exceptions from the callback are
     *  swallowed — it must never break the engine. Default null:
     *  existing wiring/tests unchanged. */
    private val onJobFinished: ((String) -> Unit)? = null,
    private val clock: () -> Long = { System.currentTimeMillis() },
    /** Schedule [task] after [delayMillis]; returns a cancel handle.
     *  Default: the shared 2-thread scheduled pool below. */
    private val schedule: (delayMillis: Long, task: Runnable) -> () -> Unit =
        defaultScheduler(),
    /** Tears down whatever [schedule] created; called by [shutdown]. */
    private val onShutdown: () -> Unit = {},
) {
    val state = PrefetchState()

    @Volatile
    private var started = false

    @Volatile
    private var shutDown = false

    private val cancelHandles = mutableListOf<() -> Unit>()

    /** Last plan computed, for diagnostics/tests; null before start. */
    @Volatile
    var lastPlan: PrefetchPlan? = null
        private set

    /**
     * Plan and queue prefetch jobs. Returns immediately; the planning
     * reads themselves are queued as the first background task so the
     * caller (UI thread, ~1.5s after first frame) never blocks on KV
     * decryption. Safe to call more than once: accounts already in
     * flight are deduped by the planner/state, so a second call only
     * picks up accounts that became eligible since.
     */
    fun start() {
        if (shutDown) return
        synchronized(cancelHandles) {
            if (shutDown) return
            started = true
            cancelHandles += schedule(0L) { planAndQueue() }
        }
    }

    /**
     * User-intent refresh of exactly [ids] (group refresh): same
     * planning/queue/backoff/dedupe path as [start], but only
     * those accounts are candidates and their FRESH skip is
     * bypassed ([PrefetchJob.force]). No-token / no-CF-id /
     * in-flight / 429-backoff accounts are still skipped by the
     * planner. Unknown ids simply plan nothing. No-op after
     * [shutdown] or for an empty set. Returns immediately;
     * completion is observable via `onJobFinished`.
     */
    fun refreshAccounts(ids: Set<String>) {
        if (shutDown || ids.isEmpty()) return
        val only = ids.toSet()
        synchronized(cancelHandles) {
            if (shutDown) return
            started = true
            cancelHandles += schedule(0L) {
                planAndQueue(onlyIds = only, forceIds = only)
            }
        }
    }

    /** Cancel queued jobs, interrupt the pool, and suppress saves
     *  from fetches still in flight. Idempotent. */
    fun shutdown() {
        val handles: List<() -> Unit>
        synchronized(cancelHandles) {
            if (shutDown) return
            shutDown = true
            handles = cancelHandles.toList()
            cancelHandles.clear()
        }
        handles.forEach { runCatching { it() } }
        runCatching { onShutdown() }
    }

    private fun planAndQueue(
        onlyIds: Set<String>? = null,
        forceIds: Set<String> = emptySet(),
    ) {
        if (shutDown) return
        val now = clock()
        val candidates = try {
            accounts()
                .filter { onlyIds == null || it.id in onlyIds }
                .map { account ->
                    PrefetchCandidate(
                        accountId = account.id,
                        cloudflareAccountId = account.cloudflareAccountId,
                        hasSavedToken = runCatching {
                            hasSavedToken(account.id)
                        }.getOrDefault(false),
                        snapshotFetchedAtMillis = runCatching {
                            snapshotFetchedAt(account.id)
                        }.getOrNull(),
                        usageFetchedAtMillis = runCatching {
                            usageFetchedAt(account.id)
                        }.getOrNull(),
                    )
                }
        } catch (_: Exception) {
            return // background best-effort; never surface to the UI
        }
        val plan = PrefetchPlanner.plan(
            candidates, now,
            inFlight = state.inFlightSnapshot(),
            backoffUntilByAccount = state.backoffSnapshot(),
            usageTracked = prefetchUsage != null,
            forceIds = forceIds,
        )
        lastPlan = plan
        for (job in plan.jobs) {
            if (shutDown) return
            // Claim before queueing so a concurrent start() dedupes
            // against queued (not just running) jobs too.
            if (!state.tryAcquire(job.accountId)) continue
            val handle = try {
                schedule(job.delayMillis) { runJob(job) }
            } catch (_: Exception) {
                state.release(job.accountId)
                continue
            }
            synchronized(cancelHandles) {
                if (shutDown) {
                    runCatching { handle() }
                    state.release(job.accountId)
                } else {
                    cancelHandles += handle
                }
            }
        }
    }

    private fun runJob(job: PrefetchJob) {
        try {
            if (shutDown) return
            // Re-check at run time: during the stagger/queue wait the
            // user may have refreshed manually, deleted the token, or
            // a 429 backoff may have landed from another path.
            if (PrefetchPlanner.isBackedOff(
                    state.backoffUntil(job.accountId), clock(),
                )
            ) return
            val existingFetchedAt = runCatching {
                snapshotFetchedAt(job.accountId)
            }.getOrNull()
            // Forced (user-intent) jobs fetch both halves even when
            // fresh; the backoff re-check above and the token load
            // below still gate them.
            val needSnapshot = job.force ||
                PrefetchPlanner.isStale(existingFetchedAt, clock())
            val usage = prefetchUsage
            val needUsage = usage != null && (job.force ||
                PrefetchPlanner.isStale(
                    runCatching { usageFetchedAt(job.accountId) }
                        .getOrNull(),
                    clock(),
                ))
            if (!needSnapshot && !needUsage) return
            // Stored-token path only (see header): same ungated
            // loadToken manual refresh uses; never the vault.
            val token = runCatching { loadToken(job.accountId) }
                .getOrNull() ?: return
            // Resources + usage halves concurrently under ONE gate:
            // per-account cap and 429 stop cover both together.
            // Only the stale half runs; the fresh half's cache is
            // left untouched.
            val gate = SectionGate()
            var fresh: ResourcesSnapshot? = null
            var usageLimited = false
            val halves = mutableListOf<() -> Unit>()
            if (needSnapshot) {
                halves += {
                    fresh = fetchSnapshot(
                        token, job.accountId,
                        job.cloudflareAccountId, gate,
                    )
                }
            }
            if (needUsage) {
                halves += {
                    // Isolated: usage failure cannot lose the
                    // snapshot saved below.
                    usageLimited = runCatching {
                        usage!!(
                            token, job.accountId,
                            job.cloudflareAccountId, gate,
                        )
                    }.getOrDefault(false)
                }
            }
            ParallelSections.runAll(halves, maxThreads = 2)
            val fetched = fresh
            if ((fetched != null &&
                    PrefetchPlanner.isRateLimited(fetched)) ||
                usageLimited || gate.rateLimited
            ) {
                state.markRateLimited(job.accountId, clock())
            }
            if (fetched != null && !shutDown &&
                PrefetchPlanner.shouldSave(
                    fetched,
                    hasExistingSnapshot = existingFetchedAt != null,
                )
            ) {
                runCatching { saveSnapshot(fetched) }
            }
        } catch (_: Exception) {
            // Per-account isolation: swallow (never log — exception
            // text must not get a chance to carry the token), other
            // accounts' jobs are unaffected.
        } finally {
            state.release(job.accountId)
            if (!shutDown) {
                runCatching { onJobFinished?.invoke(job.accountId) }
            }
        }
    }

    companion object {
        /**
         * Production scheduler: [PrefetchPlanner.MAX_CONCURRENCY]
         * daemon threads, so queued stagger waits hold no thread and
         * the pool never keeps the process alive. Pair with
         * [shutdownPool] as the engine's `onShutdown` — see
         * [createDefault] for the ready-made combination.
         */
        fun defaultScheduler(
            pool: ScheduledExecutorService = newPool(),
        ): (Long, Runnable) -> () -> Unit = { delayMillis, task ->
            val future = pool.schedule(task, delayMillis, TimeUnit.MILLISECONDS)
            ({ future.cancel(false) })
        }

        fun newPool(): ScheduledExecutorService =
            Executors.newScheduledThreadPool(PrefetchPlanner.MAX_CONCURRENCY) { runnable ->
                Thread(runnable, "cf-prefetch").apply { isDaemon = true }
            }

        /** Engine on a fresh 2-thread pool that [shutdown] tears down. */
        fun createDefault(
            accounts: () -> List<Account>,
            hasSavedToken: (String) -> Boolean,
            loadToken: (String) -> String?,
            snapshotFetchedAt: (String) -> Long?,
            saveSnapshot: (ResourcesSnapshot) -> Unit,
            fetchSnapshot: (
                token: String, localAccountId: String,
                cloudflareAccountId: String, gate: SectionGate,
            ) -> ResourcesSnapshot,
            usageFetchedAt: (String) -> Long? = { null },
            prefetchUsage: ((
                token: String, localAccountId: String,
                cloudflareAccountId: String, gate: SectionGate,
            ) -> Boolean)? = null,
            onJobFinished: ((String) -> Unit)? = null,
        ): PrefetchEngine {
            val pool = newPool()
            return PrefetchEngine(
                accounts = accounts,
                hasSavedToken = hasSavedToken,
                loadToken = loadToken,
                snapshotFetchedAt = snapshotFetchedAt,
                saveSnapshot = saveSnapshot,
                fetchSnapshot = fetchSnapshot,
                usageFetchedAt = usageFetchedAt,
                prefetchUsage = prefetchUsage,
                onJobFinished = onJobFinished,
                schedule = defaultScheduler(pool),
                onShutdown = { pool.shutdownNow() },
            )
        }
    }
}
