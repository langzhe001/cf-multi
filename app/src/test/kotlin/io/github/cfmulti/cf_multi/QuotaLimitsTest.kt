package io.github.cfmulti.cf_multi

import io.github.cfmulti.cf_multi.core.QuotaLimits
import io.github.cfmulti.cf_multi.core.QuotaStatus
import io.github.cfmulti.cf_multi.core.formatBytes
import io.github.cfmulti.cf_multi.core.formatCount
import io.github.cfmulti.cf_multi.core.formatCountFull
import io.github.cfmulti.cf_multi.core.meter
import io.github.cfmulti.cf_multi.core.trendFractions
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pure-logic tests for the verified free-tier reference limits,
 *  meter thresholds, compact/full/byte formatting, trend scaling. */
class QuotaLimitsTest {

    @Test
    fun verifiedReferenceConstants() {
        assertEquals(100_000L, QuotaLimits.WORKERS_DAILY)
        assertEquals(100_000L, QuotaLimits.KV_READ_DAILY)
        assertEquals(1_000L, QuotaLimits.KV_WRITE_DAILY)
        assertEquals(1_000L, QuotaLimits.KV_DELETE_DAILY)
        assertEquals(1_000L, QuotaLimits.KV_LIST_DAILY)
        assertEquals(1_000_000_000L, QuotaLimits.KV_STORAGE_BYTES)
        assertEquals(5_000_000L, QuotaLimits.D1_ROWS_READ_DAILY)
        assertEquals(100_000L, QuotaLimits.D1_ROWS_WRITTEN_DAILY)
        assertEquals(5_000_000_000L, QuotaLimits.D1_STORAGE_BYTES)
        assertEquals(10_000_000_000L, QuotaLimits.R2_STORAGE_BYTES)
        // Aliases/member delegates other slices compile against.
        assertEquals(QuotaLimits.WORKERS_DAILY, QuotaLimits.WORKERS_DAILY_REQUESTS)
        assertEquals(QuotaLimits.KV_READ_DAILY, QuotaLimits.KV_DAILY_READS)
        assertEquals(QuotaLimits.KV_WRITE_DAILY, QuotaLimits.KV_DAILY_WRITES)
        assertEquals(QuotaLimits.D1_ROWS_READ_DAILY, QuotaLimits.D1_DAILY_ROWS_READ)
        assertEquals(
            QuotaLimits.D1_ROWS_WRITTEN_DAILY,
            QuotaLimits.D1_DAILY_ROWS_WRITTEN,
        )
        assertEquals(meter(700, 1_000), QuotaLimits.meter(700, 1_000))
        assertEquals(0.7, QuotaLimits.meter(700, 1_000).fraction, 0.0)
        assertEquals("1.2M", QuotaLimits.formatCount(1_200_000))
        assertEquals("1 GB", QuotaLimits.formatBytes(1_000_000_000))
        assertEquals(
            listOf(0.5f, 1f), QuotaLimits.trendFractions(listOf(5L, 10L)),
        )
    }

    @Test
    fun meterThresholdsAndRemaining() {
        val empty = meter(0, QuotaLimits.WORKERS_DAILY)
        assertEquals(0.0, empty.percent, 0.0)
        assertEquals(100_000L, empty.remaining)
        assertEquals(QuotaStatus.NORMAL, empty.status)

        // Just under 70% stays NORMAL; exactly 70% turns NEAR.
        assertEquals(QuotaStatus.NORMAL, meter(699, 1_000).status)
        val near = meter(700, 1_000)
        assertEquals(70.0, near.percent, 0.0)
        assertEquals(QuotaStatus.NEAR, near.status)
        assertEquals(300L, near.remaining)

        // >90% is still NEAR (hotter UI colour is percent-derived).
        assertEquals(QuotaStatus.NEAR, meter(999, 1_000).status)

        // Exactly 100% and beyond are OVER; remaining floors at 0
        // while percent keeps reporting the true overshoot.
        val full = meter(1_000, 1_000)
        assertEquals(100.0, full.percent, 0.0)
        assertEquals(QuotaStatus.OVER, full.status)
        assertEquals(0L, full.remaining)
        val over = meter(1_500, 1_000)
        assertEquals(150.0, over.percent, 0.0)
        assertEquals(QuotaStatus.OVER, over.status)
        assertEquals(0L, over.remaining)
        assertEquals(1_500L, over.used)

        // Defensive edges never crash or produce NaN/Infinity.
        val negative = meter(-5, 1_000)
        assertEquals(0L, negative.used)
        assertEquals(QuotaStatus.NORMAL, negative.status)
        val noLimit = meter(10, 0)
        assertEquals(0.0, noLimit.percent, 0.0)
        assertEquals(0L, noLimit.remaining)
        assertEquals(QuotaStatus.NORMAL, noLimit.status)
    }

    @Test
    fun formatCountCompactAndFull() {
        assertEquals("0", formatCount(0))
        assertEquals("999", formatCount(999))
        assertEquals("1K", formatCount(1_000))
        assertEquals("1.2K", formatCount(1_200))
        assertEquals("100K", formatCount(100_000))
        assertEquals("999.9K", formatCount(999_900))
        // Would round to "1000K": promotes to the next unit.
        assertEquals("1M", formatCount(999_950))
        assertEquals("1.2M", formatCount(1_200_000))
        assertEquals("5M", formatCount(5_000_000))
        assertEquals("1B", formatCount(1_000_000_000))
        assertEquals("-1.2K", formatCount(-1_200))

        assertEquals("0", formatCountFull(0))
        assertEquals("999", formatCountFull(999))
        assertEquals("1,000", formatCountFull(1_000))
        assertEquals("100,000", formatCountFull(100_000))
        assertEquals("1,234,567", formatCountFull(1_234_567))
        assertEquals("5,000,000,000", formatCountFull(5_000_000_000))
        assertEquals("-1,234", formatCountFull(-1_234))
    }

    @Test
    fun formatBytesDecimalUnits() {
        assertEquals("0 B", formatBytes(0))
        assertEquals("999 B", formatBytes(999))
        assertEquals("1 KB", formatBytes(1_000))
        assertEquals("1.5 KB", formatBytes(1_500))
        assertEquals("1.5 MB", formatBytes(1_500_000))
        // GB = 1e9, matching the limit constants.
        assertEquals("1 GB", formatBytes(QuotaLimits.KV_STORAGE_BYTES))
        assertEquals("2.5 GB", formatBytes(2_500_000_000))
        assertEquals("10 GB", formatBytes(QuotaLimits.R2_STORAGE_BYTES))
        // Capped at GB per contract, never an invented unit.
        assertEquals("1500 GB", formatBytes(1_500_000_000_000))
        assertEquals("-1.5 MB", formatBytes(-1_500_000))
    }

    @Test
    fun trendFractionsNormalisedAndSafe() {
        assertTrue(trendFractions(emptyList()).isEmpty())
        assertEquals(
            listOf(0f, 0f, 0f), trendFractions(listOf(0L, 0L, 0L)),
        )
        val fractions = trendFractions(listOf(0L, 5L, 10L, 2L))
        assertEquals(4, fractions.size)
        assertEquals(0f, fractions[0], 0.0f)
        assertEquals(0.5f, fractions[1], 0.0f)
        assertEquals(1f, fractions[2], 0.0f)
        assertEquals(0.2f, fractions[3], 0.0001f)
        // Negatives clamp to 0; single point is the max.
        assertEquals(listOf(0f, 1f), trendFractions(listOf(-3L, 7L)))
        assertEquals(listOf(1f), trendFractions(listOf(42L)))
    }
}
