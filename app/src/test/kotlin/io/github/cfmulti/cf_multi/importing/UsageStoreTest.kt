package io.github.cfmulti.cf_multi.importing

import io.github.cfmulti.cf_multi.core.InMemoryKvStore
import io.github.cfmulti.cf_multi.core.ResourceSectionError
import io.github.cfmulti.cf_multi.core.ResourceSectionErrorKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** usage.v1 cache: roundtrip, save guard, corrupt = absent. */
class UsageStoreTest {

    private fun usage(
        fetchedAt: Long = 1_700_000_000_000L,
        error: ResourceSectionError? = null,
    ) = AccountUsage(
        cloudflareAccountId = "cf1",
        fetchedAtMillis = fetchedAt,
        sections = listOf(
            UsageSection(
                label = "Workers 请求量",
                periodLabel = "今日",
                source = "workersInvocationsAdaptive",
                lines = listOf(
                    UsageLine("请求", 42L),
                    UsageLine("无接口行", null, "note"),
                ),
                error = error,
                truncated = true,
                key = "workers",
                window = UsageWindow.TODAY,
            ),
            UsageSection(
                label = "KV 存储（最新）",
                periodLabel = "近30天内最新",
                source = "kvStorageAdaptiveGroups",
                lines = listOf(UsageLine("键数量", 7L)),
                key = "kv_storage",
                window = null,
            ),
        ),
        hourlyWorkers = listOf(HourlyPoint(1_000L, 5L), HourlyPoint(2_000L, 0L)),
        hourlyTruncated = true,
    )

    @Test
    fun roundtripPreservesSectionsWindowsAndHourly() {
        val store = UsageStore(InMemoryKvStore())
        store.save("a", usage())
        val loaded = store.load("a")!!
        assertEquals("cf1", loaded.cloudflareAccountId)
        assertEquals(1_700_000_000_000L, loaded.fetchedAtMillis)
        assertEquals(2, loaded.sections.size)
        assertEquals(42L, loaded.sections[0].lines[0].value)
        assertNull(loaded.sections[0].lines[1].value)
        assertEquals(UsageWindow.TODAY, loaded.sections[0].window)
        assertNull(loaded.sections[1].window)
        assertTrue(loaded.sections[0].truncated)
        assertEquals(2, loaded.hourlyWorkers.size)
        assertEquals(5L, loaded.hourlyWorkers[0].requests)
        assertTrue(loaded.hourlyTruncated)
        assertNull(store.load("missing"))
    }

    @Test
    fun deleteRemovesOnlyThatAccount() {
        val store = UsageStore(InMemoryKvStore())
        store.save("a", usage())
        store.save("b", usage())
        store.delete("a")
        assertNull(store.load("a"))
        assertEquals("cf1", store.load("b")!!.cloudflareAccountId)
    }

    @Test
    fun corruptCacheReadsAbsent() {
        val kv = InMemoryKvStore()
        kv.write(UsageStore.USAGE_KEY, "{not json")
        assertNull(UsageStore(kv).load("a"))
    }

    @Test
    fun degradedNeverOverwritesGoodCache() {
        val rateLimited = usage(
            error = ResourceSectionError(
                ResourceSectionErrorKind.RATE_LIMITED, "429", 429,
            ),
        )
        assertTrue(UsageCachePolicy.isRateLimited(rateLimited))
        assertFalse(UsageCachePolicy.shouldSave(rateLimited, hasExisting = true))
        // No cache yet: even degraded is saved (errors visible).
        assertTrue(UsageCachePolicy.shouldSave(rateLimited, hasExisting = false))
        // Healthy always saves.
        assertTrue(UsageCachePolicy.shouldSave(usage(), hasExisting = true))
        // Entirely failed (every section errored, no hourly).
        val allFailed = AccountUsage(
            "cf1", 1L,
            listOf(
                UsageSection(
                    "x", "y", "z",
                    error = ResourceSectionError(
                        ResourceSectionErrorKind.NETWORK, "offline",
                    ),
                ),
            ),
        )
        assertFalse(UsageCachePolicy.hasUsableData(allFailed))
        assertFalse(UsageCachePolicy.shouldSave(allFailed, hasExisting = true))
    }
}
