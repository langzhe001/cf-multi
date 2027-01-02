package io.github.cfmulti.cf_multi.core

import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToLong

/**
 * Verified free-tier reference limits + pure meter/formatting logic
 * for the resources page (v0.7.0 slice A).
 *
 * Source record: docs/quota-limits.md (Cloudflare official limits
 * pages, checked 2027-01-02 per the resources-page structure §10).
 * These are REFERENCE values only: a paid plan, a different reset
 * boundary, or a usage window that does not match the limit period
 * (e.g. 近7天/近30天 usage vs a daily limit) makes the comparison
 * indicative, never a billing statement. R2 operation class limits
 * (Class A/B) were NOT verified, so no constants for them exist here
 * on purpose — do not invent them.
 *
 * Pure Kotlin, Android-free, no I/O: unit-tested directly and safe
 * to call from any thread.
 */
object QuotaLimits {
    /** Workers Free: requests per day. */
    const val WORKERS_DAILY: Long = 100_000L

    /** KV Free: read operations per day. */
    const val KV_READ_DAILY: Long = 100_000L

    /** KV Free: write operations per day. */
    const val KV_WRITE_DAILY: Long = 1_000L

    /** KV Free: delete operations per day. */
    const val KV_DELETE_DAILY: Long = 1_000L

    /** KV Free: list operations per day. */
    const val KV_LIST_DAILY: Long = 1_000L

    /** KV Free: stored data, 1 GB with GB = 1e9 bytes. */
    const val KV_STORAGE_BYTES: Long = 1_000_000_000L

    /** D1 Free: rows read per day. */
    const val D1_ROWS_READ_DAILY: Long = 5_000_000L

    /** D1 Free: rows written per day. */
    const val D1_ROWS_WRITTEN_DAILY: Long = 100_000L

    /** D1 Free: total storage, 5 GB with GB = 1e9 bytes. */
    const val D1_STORAGE_BYTES: Long = 5_000_000_000L

    /** R2 Free: storage, 10 GB-month with GB = 1e9 bytes. A snapshot
     *  byte count compared against this is a reference only (the
     *  limit is time-averaged GB-month, not an instantaneous cap). */
    const val R2_STORAGE_BYTES: Long = 10_000_000_000L

    // ---- aliases + member delegates ----------------------------------
    // Same values/functions under the alternate names other slices
    // were written against, so integration needs no reconciliation.
    // The canonical names above and the top-level functions below
    // remain the contract; these must never diverge.

    const val WORKERS_DAILY_REQUESTS: Long = WORKERS_DAILY
    const val KV_DAILY_READS: Long = KV_READ_DAILY
    const val KV_DAILY_WRITES: Long = KV_WRITE_DAILY
    const val KV_DAILY_DELETES: Long = KV_DELETE_DAILY
    const val KV_DAILY_LISTS: Long = KV_LIST_DAILY
    const val D1_DAILY_ROWS_READ: Long = D1_ROWS_READ_DAILY
    const val D1_DAILY_ROWS_WRITTEN: Long = D1_ROWS_WRITTEN_DAILY

    fun meter(used: Long, limit: Long): Meter =
        io.github.cfmulti.cf_multi.core.meter(used, limit)

    fun formatCount(value: Long): String =
        io.github.cfmulti.cf_multi.core.formatCount(value)

    fun formatCountFull(value: Long): String =
        io.github.cfmulti.cf_multi.core.formatCountFull(value)

    fun formatBytes(bytes: Long): String =
        io.github.cfmulti.cf_multi.core.formatBytes(bytes)

    fun trendFractions(values: List<Long>): List<Float> =
        io.github.cfmulti.cf_multi.core.trendFractions(values)
}

/** Meter state. NEAR covers everything from 70% up to (not
 *  including) 100% — including >90%; if the UI wants a hotter colour
 *  above 90% it derives that from [Meter.percent] itself. */
enum class QuotaStatus { NORMAL, NEAR, OVER }

/** One used-vs-limit reading. [percent] may exceed 100. */
data class Meter(
    val used: Long,
    val limit: Long,
    val percent: Double,
    val remaining: Long,
    val status: QuotaStatus,
) {
    /** [percent] as a 0..1+ fraction for bar widths; may exceed 1
     *  when over the limit (UI clamps for drawing if it wants). */
    val fraction: Double get() = percent / 100.0
}

/**
 * Build a [Meter]: percent = used * 100.0 / limit,
 * remaining = max(0, limit - used), status OVER at percent >= 100,
 * NEAR at percent >= 70, else NORMAL.
 *
 * Defensive edges (never crash the UI): negative [used] clamps to 0;
 * a non-positive [limit] yields percent 0.0 / remaining 0 / NORMAL
 * rather than dividing by zero — callers pass the verified
 * constants above, so this only guards programming mistakes.
 */
fun meter(used: Long, limit: Long): Meter {
    val effectiveUsed = used.coerceAtLeast(0L)
    if (limit <= 0L) {
        return Meter(effectiveUsed, limit, 0.0, 0L, QuotaStatus.NORMAL)
    }
    val percent = effectiveUsed * 100.0 / limit
    val status = when {
        percent >= 100.0 -> QuotaStatus.OVER
        percent >= 70.0 -> QuotaStatus.NEAR
        else -> QuotaStatus.NORMAL
    }
    return Meter(
        used = effectiveUsed,
        limit = limit,
        percent = percent,
        remaining = (limit - effectiveUsed).coerceAtLeast(0L),
        status = status,
    )
}

/**
 * Compact count: 999 -> "999", 1_000 -> "1K", 1_200 -> "1.2K",
 * 100_000 -> "100K", 1_200_000 -> "1.2M", 5_000_000 -> "5M".
 * One decimal, trailing ".0" trimmed; a value that would round up
 * to "1000K" promotes to the next unit ("1M"). Locale-independent.
 */
fun formatCount(value: Long): String {
    val sign = if (value < 0) "-" else ""
    var scaled = abs(value).toDouble()
    if (scaled < 1000.0) return sign + abs(value).toString()
    val units = arrayOf("K", "M", "B", "T")
    var unit = -1
    while (scaled >= 1000.0 && unit < units.lastIndex) {
        scaled /= 1000.0
        unit++
    }
    // 999_950 -> 999.95K would print "1000K"; promote instead.
    if (scaled >= 999.95 && unit < units.lastIndex) {
        scaled /= 1000.0
        unit++
    }
    return sign + trimOneDecimal(scaled) + units[unit]
}

/** Full grouped count: 1_234_567 -> "1,234,567". Locale-independent
 *  (always comma grouping, matching the compact form's digits). */
fun formatCountFull(value: Long): String {
    val digits = abs(value).toString()
    val grouped = StringBuilder()
    for ((index, ch) in digits.withIndex()) {
        if (index > 0 && (digits.length - index) % 3 == 0) grouped.append(',')
        grouped.append(ch)
    }
    return (if (value < 0) "-" else "") + grouped.toString()
}

/** Alias of [formatCountFull] for call sites that think "grouped". */
fun formatCountGrouped(value: Long): String = formatCountFull(value)

/**
 * Byte size with decimal units (GB = 1e9, matching the limit
 * constants): 999 -> "999 B", 1_000 -> "1 KB", 1_500_000 ->
 * "1.5 MB", 1_000_000_000 -> "1 GB", 2_500_000_000 -> "2.5 GB".
 * One decimal, trailing ".0" trimmed, capped at GB per contract
 * (larger values print as e.g. "1500 GB", never an invented unit).
 */
fun formatBytes(bytes: Long): String {
    val sign = if (bytes < 0) "-" else ""
    var scaled = abs(bytes).toDouble()
    if (scaled < 1000.0) return sign + abs(bytes).toString() + " B"
    val units = arrayOf("KB", "MB", "GB")
    var unit = -1
    while (scaled >= 1000.0 && unit < units.lastIndex) {
        scaled /= 1000.0
        unit++
    }
    if (scaled >= 999.95 && unit < units.lastIndex) {
        scaled /= 1000.0
        unit++
    }
    return sign + trimOneDecimal(scaled) + " " + units[unit]
}

/** "1.20" -> "1.2", "100.0" -> "100"; input is already scaled. */
private fun trimOneDecimal(scaled: Double): String {
    val rounded = (scaled * 10.0).roundToLong() / 10.0
    val text = String.format(Locale.US, "%.1f", rounded)
    return text.removeSuffix(".0")
}

/**
 * Normalise a series to bar fractions in [0, 1] with the maximum
 * exactly 1f, for the hourly trend bars. Callers map their points
 * first (e.g. `hourlyWorkers.map { it.requests }`) so this core
 * file stays free of importing-layer types. Empty input -> empty
 * list; all-zero (or all-negative, clamped to 0) -> zeros of the
 * same size, never NaN from dividing by a zero maximum.
 */
fun trendFractions(values: List<Long>): List<Float> {
    if (values.isEmpty()) return emptyList()
    val clamped = values.map { it.coerceAtLeast(0L) }
    val max = clamped.max()
    if (max <= 0L) return List(clamped.size) { 0f }
    return clamped.map { it.toFloat() / max.toFloat() }
}
