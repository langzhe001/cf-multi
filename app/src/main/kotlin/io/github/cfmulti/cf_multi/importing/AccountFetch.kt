package io.github.cfmulti.cf_multi.importing

import io.github.cfmulti.cf_multi.core.ParallelSections
import io.github.cfmulti.cf_multi.core.ResourcesSnapshot
import io.github.cfmulti.cf_multi.core.SectionGate

/**
 * Combined one-account refresh: resources sections and GraphQL
 * usage sections fetch concurrently, sharing ONE [SectionGate] —
 * so the per-account in-flight cap (4) and the 429
 * stop-launching trip cover both together (not 4 + 4), and a 429
 * in either half stops launching new sections in the other.
 *
 * Used by the resources page (manual + auto refresh) and by
 * background prefetch, so every path gets the same parallel
 * engine. Either half may be skipped when only it is stale
 * (prefetch); a skipped half returns null and its cache is left
 * untouched. A half that throws is isolated to null + the
 * exception is NOT swallowed silently for the snapshot half when
 * it is the only half... see below: snapshot exceptions propagate
 * (the page surfaces them as before), usage exceptions degrade to
 * null (usage failure must not lose the snapshot, as before).
 */
object AccountFetch {

    data class Result(
        val snapshot: ResourcesSnapshot?,
        val usage: AccountUsage?,
        /** True when any launched section surfaced 429. */
        val rateLimited: Boolean,
    )

    fun fetch(
        api: ResourcesApi,
        usageApi: GraphqlUsageApi,
        token: String,
        localAccountId: String,
        cloudflareAccountId: String,
        needSnapshot: Boolean = true,
        needUsage: Boolean = true,
        gate: SectionGate = SectionGate(),
    ): Result {
        if (!needSnapshot && !needUsage) {
            return Result(null, null, gate.rateLimited)
        }
        if (needSnapshot && !needUsage) {
            val snapshot = api.fetchAll(
                token, localAccountId, cloudflareAccountId, gate = gate,
            )
            return Result(snapshot, null, gate.rateLimited)
        }
        if (!needSnapshot && needUsage) {
            val usage = runCatching {
                usageApi.fetchUsage(token, cloudflareAccountId, gate = gate)
            }.getOrNull()
            return Result(null, usage, gate.rateLimited)
        }
        // Both halves concurrently; each half's sections contend
        // for the same gate permits.
        var snapshot: ResourcesSnapshot? = null
        var snapshotError: Exception? = null
        var usage: AccountUsage? = null
        ParallelSections.runAll(
            listOf<() -> Unit>(
                {
                    try {
                        snapshot = api.fetchAll(
                            token, localAccountId, cloudflareAccountId,
                            gate = gate,
                        )
                    } catch (e: Exception) {
                        snapshotError = e
                    }
                },
                {
                    usage = runCatching {
                        usageApi.fetchUsage(
                            token, cloudflareAccountId, gate = gate,
                        )
                    }.getOrNull()
                },
            ),
            maxThreads = 2,
        )
        snapshotError?.let { throw it }
        return Result(snapshot, usage, gate.rateLimited)
    }
}
