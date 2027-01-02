package io.github.cfmulti.cf_multi

import io.github.cfmulti.cf_multi.core.QuotaHealth
import io.github.cfmulti.cf_multi.core.QuotaLimits
import io.github.cfmulti.cf_multi.core.QuotaSummary
import io.github.cfmulti.cf_multi.core.QuotaSummaryLogic
import io.github.cfmulti.cf_multi.core.ResourceSectionError
import io.github.cfmulti.cf_multi.core.ResourceSectionErrorKind
import io.github.cfmulti.cf_multi.importing.AccountUsage
import io.github.cfmulti.cf_multi.importing.UsageLine
import io.github.cfmulti.cf_multi.importing.UsageSection
import io.github.cfmulti.cf_multi.importing.UsageWindow
import io.github.cfmulti.cf_multi.importing.buildQuotaSummary
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Quota summary pure logic (health bands, remaining, worst,
 * sort-by-usage) and the usage->summary builder (today-only,
 * error/absent honesty, KV zero rule, R2 byte sum).
 */
class QuotaSummaryTest {

    // ---- pure logic ---------------------------------------------------

    @Test
    fun healthBoundaries() {
        assertEquals(QuotaHealth.GREEN, QuotaSummaryLogic.healthFor(0.0))
        assertEquals(QuotaHealth.GREEN, QuotaSummaryLogic.healthFor(69.9))
        assertEquals(QuotaHealth.YELLOW, QuotaSummaryLogic.healthFor(70.0))
        assertEquals(QuotaHealth.YELLOW, QuotaSummaryLogic.healthFor(90.0))
        assertEquals(QuotaHealth.RED, QuotaSummaryLogic.healthFor(90.1))
        assertEquals(QuotaHealth.RED, QuotaSummaryLogic.healthFor(150.0))
    }

    @Test
    fun metricPercentRemainingAndRemainingPercent() {
        val third = QuotaSummaryLogic.metric("X", 1, 3)!!
        assertEquals(100.0 / 3, third.percent, 1e-9)
        assertEquals(2L, third.remaining)
        assertEquals(67, third.remainingPercent) // round(66.66..)
        assertEquals(QuotaHealth.GREEN, third.health)
        assertEquals(false, third.bytes)

        val nearFull = QuotaSummaryLogic.metric("X", 994, 1_000)!!
        assertEquals(1, nearFull.remainingPercent) // round(0.6)
        val fuller = QuotaSummaryLogic.metric("X", 996, 1_000)!!
        assertEquals(0, fuller.remainingPercent) // round(0.4)
        assertEquals(4L, fuller.remaining)

        // Over the limit: remaining floors at 0, percent tells truth.
        val over = QuotaSummaryLogic.metric("X", 1_500, 1_000, bytes = true)!!
        assertEquals(150.0, over.percent, 0.0)
        assertEquals(0L, over.remaining)
        assertEquals(0, over.remainingPercent)
        assertEquals(QuotaHealth.RED, over.health)
        assertTrue(over.bytes)

        val empty = QuotaSummaryLogic.metric("X", 0, 1_000)!!
        assertEquals(0.0, empty.percent, 0.0)
        assertEquals(100, empty.remainingPercent)

        // No honest metric: non-positive limit / negative used.
        assertNull(QuotaSummaryLogic.metric("X", 10, 0))
        assertNull(QuotaSummaryLogic.metric("X", 10, -5))
        assertNull(QuotaSummaryLogic.metric("X", -1, 1_000))
    }

    @Test
    fun summarizeWorstAndEmpty() {
        assertNull(QuotaSummaryLogic.summarize(123L, null, emptyList()))
        val workers = QuotaSummaryLogic.metric("Workers", 50, 100)
        val hot = QuotaSummaryLogic.metric("KV 写", 95, 100)!!
        val summary = QuotaSummaryLogic.summarize(123L, workers, listOf(hot))!!
        assertEquals(123L, summary.fetchedAtMillis)
        assertEquals(workers, summary.workers)
        assertEquals(listOf(hot), summary.dots)
        assertEquals(95.0, summary.worstPercent!!, 0.0)
        assertEquals(QuotaHealth.RED, summary.health)
        // Dots-only summary is real data too.
        val dotsOnly = QuotaSummaryLogic.summarize(9L, null, listOf(hot))!!
        assertNull(dotsOnly.workers)
        assertEquals(95.0, dotsOnly.worstPercent!!, 0.0)
    }

    @Test
    fun sortByUsageStableNoDataLast() {
        fun summary(worst: Double?): QuotaSummary = QuotaSummary(
            fetchedAtMillis = 0L, workers = null, dots = emptyList(),
            worstPercent = worst,
            health = worst?.let { QuotaSummaryLogic.healthFor(it) },
        )
        val ids = listOf("a", "b", "c", "d", "e", "f")
        val summaries = mapOf<String, QuotaSummary?>(
            "a" to summary(50.0),
            "b" to null, // fetched, no data
            "c" to summary(90.0),
            // "d" missing from the map entirely
            "e" to summary(50.0), // tie with a: original order wins
            "f" to summary(null), // summary without a worst percent
        )
        assertEquals(
            listOf("c", "a", "e", "b", "d", "f"),
            QuotaSummaryLogic.sortByUsage(ids, summaries),
        )
        assertEquals(
            emptyList<String>(),
            QuotaSummaryLogic.sortByUsage(emptyList(), summaries),
        )
        // All no-data: order untouched.
        assertEquals(ids, QuotaSummaryLogic.sortByUsage(ids, emptyMap()))
    }

    // ---- builder --------------------------------------------------------

    private fun section(
        key: String,
        window: UsageWindow?,
        vararg lines: Pair<String, Long?>,
        error: Boolean = false,
    ): UsageSection = UsageSection(
        label = key,
        periodLabel = "",
        source = "test",
        lines = lines.map { (label, value) -> UsageLine(label, value) },
        error = if (error) {
            ResourceSectionError(ResourceSectionErrorKind.HTTP, "boom", 500)
        } else {
            null
        },
        key = key,
        window = window,
    )

    private fun usage(vararg sections: UsageSection): AccountUsage =
        AccountUsage(
            cloudflareAccountId = "cf1",
            fetchedAtMillis = 1_700_000_000_000L,
            sections = sections.toList(),
        )

    @Test
    fun builderFullTodaySummary() {
        val summary = buildQuotaSummary(
            usage(
                // 子请求/错误 listed first: must not be picked as 请求.
                section(
                    "workers", UsageWindow.TODAY,
                    "子请求" to 999_999L, "错误" to 888L, "请求" to 80_000L,
                ),
                section(
                    "kv_ops", UsageWindow.TODAY,
                    "总操作数" to 600L, "read" to 50_000L, "write" to 500L,
                ),
                section(
                    "d1_rows", UsageWindow.TODAY,
                    "行读 rowsRead" to 1_000_000L,
                    "行写 rowsWritten" to 10_000L,
                    "读查询" to 7L, "写查询" to 3L,
                ),
                section(
                    "r2_storage", null,
                    "对象数" to 42L,
                    "payloadSize（字节）" to 2_000_000_000L,
                    "metadataSize（字节）" to 500_000_000L,
                ),
            ),
        )!!
        assertEquals(1_700_000_000_000L, summary.fetchedAtMillis)
        val workers = summary.workers!!
        assertEquals("Workers", workers.name)
        assertEquals(80_000L, workers.used)
        assertEquals(QuotaLimits.WORKERS_DAILY, workers.limit)
        assertEquals(80.0, workers.percent, 1e-9)
        assertEquals(QuotaHealth.YELLOW, workers.health)
        assertEquals(
            listOf("KV 读", "KV 写", "D1 行读", "D1 行写", "R2 存储"),
            summary.dots.map { it.name },
        )
        assertEquals(
            listOf(
                QuotaLimits.KV_READ_DAILY, QuotaLimits.KV_WRITE_DAILY,
                QuotaLimits.D1_ROWS_READ_DAILY,
                QuotaLimits.D1_ROWS_WRITTEN_DAILY,
                QuotaLimits.R2_STORAGE_BYTES,
            ),
            summary.dots.map { it.limit },
        )
        val r2 = summary.dots.last()
        assertEquals(2_500_000_000L, r2.used) // payload + metadata
        assertTrue(r2.bytes)
        assertEquals(80.0, summary.worstPercent!!, 1e-9)
        assertEquals(QuotaHealth.YELLOW, summary.health)
    }

    @Test
    fun builderTodayOnlyAndErrorSectionsAbsent() {
        // Only 近7天/近30天 ops data: daily limits must not be
        // compared against multi-day totals -> no summary at all.
        assertNull(
            buildQuotaSummary(
                usage(
                    section("workers", UsageWindow.D7, "请求" to 500_000L),
                    section(
                        "kv_ops", UsageWindow.D30,
                        "read" to 900_000L, "write" to 9_000L,
                    ),
                    section(
                        "d1_rows", UsageWindow.D7,
                        "行读 rowsRead" to 9_000_000L,
                    ),
                ),
            ),
        )
        // Errored today sections contribute nothing; R2 snapshot
        // (window null) still counts on its own.
        val summary = buildQuotaSummary(
            usage(
                section(
                    "workers", UsageWindow.TODAY,
                    "请求" to 99_000L, error = true,
                ),
                section(
                    "kv_ops", UsageWindow.TODAY,
                    "read" to 99_000L, error = true,
                ),
                section(
                    "r2_storage", null,
                    "payloadSize（字节）" to 1_000_000_000L,
                ),
            ),
        )!!
        assertNull(summary.workers)
        assertEquals(listOf("R2 存储"), summary.dots.map { it.name })
        // Metadata absent = 0; used is payload alone.
        assertEquals(1_000_000_000L, summary.dots[0].used)
    }

    @Test
    fun builderAbsentDataNeverInvented() {
        assertNull(buildQuotaSummary(null))
        assertNull(buildQuotaSummary(usage()))
        // Workers section without a 请求 line (only 错误/子请求).
        assertNull(
            buildQuotaSummary(
                usage(
                    section(
                        "workers", UsageWindow.TODAY,
                        "错误" to 5L, "子请求" to 50L,
                    ),
                ),
            ),
        )
        // Null line values are unknown, not zero (KV excepted below
        // only for an absent line, not a null-valued one).
        assertNull(
            buildQuotaSummary(
                usage(
                    section("workers", UsageWindow.TODAY, "请求" to null),
                    section(
                        "d1_rows", UsageWindow.TODAY,
                        "行读 rowsRead" to null,
                    ),
                    section(
                        "r2_storage", null,
                        "metadataSize（字节）" to 10L, // payload required
                    ),
                ),
            ),
        )
        // D1 absent line = metric absent (no zero rule for D1).
        val d1 = buildQuotaSummary(
            usage(
                section(
                    "d1_rows", UsageWindow.TODAY,
                    "行写 rowsWritten" to 1_000L,
                ),
            ),
        )!!
        assertEquals(listOf("D1 行写"), d1.dots.map { it.name })
    }

    @Test
    fun builderKvZeroRuleAndExactActionMatch() {
        // Successful KV section, only write recorded: read is a real 0.
        val summary = buildQuotaSummary(
            usage(
                section(
                    "kv_ops", UsageWindow.TODAY,
                    "总操作数" to 300L, "write" to 300L,
                ),
            ),
        )!!
        assertEquals(listOf("KV 读", "KV 写"), summary.dots.map { it.name })
        assertEquals(0L, summary.dots[0].used)
        assertEquals(0.0, summary.dots[0].percent, 0.0)
        assertEquals(300L, summary.dots[1].used)

        // Exact label match (case-insensitive): "Read" counts,
        // "readRequests" does not (absent -> real 0).
        val exact = buildQuotaSummary(
            usage(
                section(
                    "kv_ops", UsageWindow.TODAY,
                    "readRequests" to 777L, "Read" to 123L, "WRITE" to 4L,
                ),
            ),
        )!!
        assertEquals(123L, exact.dots[0].used)
        assertEquals(4L, exact.dots[1].used)
        val noExact = buildQuotaSummary(
            usage(
                section(
                    "kv_ops", UsageWindow.TODAY,
                    "readRequests" to 777L,
                ),
            ),
        )!!
        assertEquals(0L, noExact.dots[0].used)
        assertEquals(0L, noExact.dots[1].used)

        // Present-but-null KV line is unknown: that dot is absent,
        // the other action still follows the zero rule.
        val nullLine = buildQuotaSummary(
            usage(
                section("kv_ops", UsageWindow.TODAY, "read" to null),
            ),
        )!!
        assertEquals(listOf("KV 写"), nullLine.dots.map { it.name })
        assertEquals(0L, nullLine.dots[0].used)
    }

    @Test
    fun builderNegativeValuesAbsent() {
        // Negative workers/KV/D1/R2 values are corrupt: absent,
        // never clamped into a metric. KV negative read drops only
        // that dot; the write zero rule still applies.
        val summary = buildQuotaSummary(
            usage(
                section("workers", UsageWindow.TODAY, "请求" to -5L),
                section("kv_ops", UsageWindow.TODAY, "read" to -1L),
                section(
                    "d1_rows", UsageWindow.TODAY,
                    "行读 rowsRead" to -10L,
                    "行写 rowsWritten" to 2_000L,
                ),
                section(
                    "r2_storage", null,
                    "payloadSize（字节）" to 100L,
                    "metadataSize（字节）" to -1L,
                ),
            ),
        )!!
        assertNull(summary.workers)
        assertEquals(
            listOf("KV 写", "D1 行写"),
            summary.dots.map { it.name },
        )
        // Negative payload alone: no R2 dot.
        assertNull(
            buildQuotaSummary(
                usage(
                    section(
                        "r2_storage", null,
                        "payloadSize（字节）" to -100L,
                    ),
                ),
            ),
        )
    }
}
