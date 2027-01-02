package io.github.cfmulti.cf_multi.core

import kotlin.math.roundToInt

/**
 * Compact per-account quota summary for the account list: one
 * headline Workers metric plus small "dot" metrics (KV/D1/R2),
 * built from cached usage by the importing layer
 * (`buildQuotaSummary`). Pure Kotlin, Android-free, no I/O.
 *
 * Honesty rules: a metric exists only when a real value was
 * observed against a positive reference limit ([QuotaLimits]);
 * absent data stays absent (null / missing dot), never a
 * fabricated zero — the one exception is a KV action with no line
 * in a successful section, which the builder records as a real 0
 * (see QuotaSummaryBuilder).
 */

/** Health band of a usage percent: <70 green, 70..90 yellow, >90 red. */
enum class QuotaHealth { GREEN, YELLOW, RED }

/**
 * One used-vs-limit reading. [percent] may exceed 100 (over the
 * reference limit); [bytes] marks byte-denominated metrics (R2
 * storage) so the UI formats them as sizes, not counts.
 */
data class QuotaMetric(
    val name: String,
    val used: Long,
    val limit: Long,
    val percent: Double,
    val health: QuotaHealth,
    val bytes: Boolean = false,
) {
    /** Headroom left, floored at 0 when over the limit. */
    val remaining: Long get() = (limit - used).coerceAtLeast(0L)

    /** Remaining share as a whole percent, clamped to 0..100. */
    val remainingPercent: Int
        get() = (100.0 - percent).roundToInt().coerceIn(0, 100)
}

/**
 * Summary of one account's cached usage. [workers] is the headline
 * metric (null when today's Workers section is absent/errored);
 * [dots] are the secondary metrics in builder order. [worstPercent]
 * / [health] cover workers + dots together and are null only when
 * there is no metric at all (the builder then returns no summary).
 */
data class QuotaSummary(
    val fetchedAtMillis: Long,
    val workers: QuotaMetric?,
    val dots: List<QuotaMetric>,
    val worstPercent: Double?,
    val health: QuotaHealth?,
)

object QuotaSummaryLogic {

    /** <70 GREEN, 70..90 inclusive YELLOW, >90 RED. */
    fun healthFor(percent: Double): QuotaHealth = when {
        percent > 90.0 -> QuotaHealth.RED
        percent >= 70.0 -> QuotaHealth.YELLOW
        else -> QuotaHealth.GREEN
    }

    /**
     * Build a metric, or null when there is nothing honest to show:
     * a non-positive [limit] (no verified reference) or a negative
     * [used] (corrupt/absent value) yields no metric, never a
     * clamped invention.
     */
    fun metric(
        name: String,
        used: Long,
        limit: Long,
        bytes: Boolean = false,
    ): QuotaMetric? {
        if (limit <= 0L || used < 0L) return null
        val percent = used * 100.0 / limit
        return QuotaMetric(
            name = name,
            used = used,
            limit = limit,
            percent = percent,
            health = healthFor(percent),
            bytes = bytes,
        )
    }

    /**
     * Combine headline + dots; null when both are absent (no data
     * worth a summary row). Worst percent is the max across all
     * metrics present.
     */
    fun summarize(
        fetchedAtMillis: Long,
        workers: QuotaMetric?,
        dots: List<QuotaMetric>,
    ): QuotaSummary? {
        if (workers == null && dots.isEmpty()) return null
        val worst = (listOfNotNull(workers) + dots).maxOf { it.percent }
        return QuotaSummary(
            fetchedAtMillis = fetchedAtMillis,
            workers = workers,
            dots = dots,
            worstPercent = worst,
            health = healthFor(worst),
        )
    }

    /**
     * Sort account [ids] by worst usage percent, descending.
     * Accounts with no summary (missing key, null value, or null
     * worstPercent) go last; ties — including among no-data
     * accounts — keep the original order (stable).
     */
    fun sortByUsage(
        ids: List<String>,
        summaries: Map<String, QuotaSummary?>,
    ): List<String> =
        ids.withIndex()
            .sortedWith { a, b ->
                val pa = summaries[a.value]?.worstPercent
                val pb = summaries[b.value]?.worstPercent
                when {
                    pa == null && pb == null -> a.index - b.index
                    pa == null -> 1 // no data last
                    pb == null -> -1
                    pa != pb -> pb.compareTo(pa) // worst first
                    else -> a.index - b.index // stable on ties
                }
            }
            .map { it.value }
}
