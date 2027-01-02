package io.github.cfmulti.cf_multi.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Global search pure logic: cache-only indexing over accounts +
 * snapshots, normalization, ranking, dedupe, caps, stale labels,
 * and the honest no-cache outcome. No network exists to mock —
 * the index only ever sees what the caller already cached.
 */
class GlobalSearchTest {

    private val now = 1_800_000_000_000L

    private fun account(
        id: String,
        label: String = "label-$id",
        note: String? = null,
        email: String? = null,
        group: String? = null,
        cfId: String? = null,
        tags: List<String> = emptyList(),
    ): Account = Account(
        id = id,
        label = label,
        email = email,
        cloudflareAccountId = cfId,
        tags = tags,
        createdAtMillis = 1L,
        updatedAtMillis = 1L,
        note = note,
        group = group,
    )

    private fun snapshot(
        accountId: String,
        fetchedAt: Long = now - 5 * 60_000L,
        zones: List<ResourceZone> = emptyList(),
        dns: Map<String, List<ResourceDnsRecord>> = emptyMap(),
        workers: List<ResourceWorkerScript> = emptyList(),
        kv: List<ResourceKvNamespace> = emptyList(),
        d1: List<ResourceD1Database> = emptyList(),
        r2: List<ResourceR2Bucket> = emptyList(),
    ): ResourcesSnapshot = ResourcesSnapshot(
        localAccountId = accountId,
        cloudflareAccountId = "cf-$accountId",
        fetchedAtMillis = fetchedAt,
        zones = ResourceSection(zones),
        dnsByZone = dns.mapValues { ResourceSection(it.value) },
        workers = ResourceSection(workers),
        kvNamespaces = ResourceSection(kv),
        d1Databases = ResourceSection(d1),
        r2Buckets = ResourceSection(r2),
    )

    private fun search(
        accounts: List<Account>,
        snapshots: Map<String, ResourcesSnapshot?>,
        query: String,
        limit: Int = GlobalSearchLogic.MAX_RESULTS,
    ): GlobalSearchOutcome =
        GlobalSearchLogic.search(accounts, snapshots, query, now, limit)

    // ---- normalization ------------------------------------------------

    @Test
    fun normalizeTrimsCollapsesAndLowercases() {
        assertEquals("prod api", GlobalSearchLogic.normalizeQuery(
            "  Prod\t API\n"))
        assertEquals("a b", GlobalSearchLogic.normalizeQuery("a\u00A0b"))
        assertEquals("", GlobalSearchLogic.normalizeQuery("   "))
        assertEquals("", GlobalSearchLogic.normalizeQuery(""))
    }

    @Test
    fun normalizeStripsControlsAndBidiFormatChars() {
        // ZWSP / RLO / BOM / NUL must not spoof or split a match.
        assertEquals("prod", GlobalSearchLogic.normalizeQuery(
            "pr\u200Bod\u202E\uFEFF"))
        assertEquals("ab", GlobalSearchLogic.normalizeQuery("a\u0000b"))
    }

    @Test
    fun normalizeCapsQueryLengthSurrogateSafe() {
        val long = "x".repeat(200)
        assertEquals(
            GlobalSearchLogic.MAX_QUERY_LENGTH,
            GlobalSearchLogic.normalizeQuery(long).length,
        )
        // Cap landing inside a surrogate pair drops the half pair.
        val emoji = "x".repeat(63) + "😀" + "y".repeat(10)
        val capped = GlobalSearchLogic.normalizeQuery(emoji)
        assertEquals(63, capped.length)
        assertFalse(capped.last().isHighSurrogate())
    }

    // ---- account search -------------------------------------------------

    @Test
    fun accountMatchesNoteLabelEmailGroupCfIdAndTag() {
        val acct = account(
            "a1", label = "main-label", note = "生产账号",
            email = "alice@example.com", group = "客户A",
            cfId = "cfacct123", tags = listOf("vip"),
        )
        for (q in listOf("生产", "main-label", "alice@", "客户a",
            "cfacct", "vip")) {
            val outcome = search(listOf(acct), emptyMap(), q)
            assertEquals("query=$q", 1, outcome.results.size)
            val hit = outcome.results.single()
            assertEquals(GlobalSearchKind.ACCOUNT, hit.kind)
            assertEquals("生产账号", hit.name) // note-first display
            assertEquals("生产账号", hit.accountDisplay)
            assertEquals(GlobalSearchSection.ACCOUNT, hit.section)
            assertEquals("account", hit.section.key)
            assertNull(hit.fetchedAtMillis)
            assertFalse(hit.stale)
            assertNull(hit.staleLabel(now))
        }
        val detail = search(listOf(acct), emptyMap(), "生产")
            .results.single().detail
        assertEquals("main-label · alice@example.com · 分组 客户A", detail)
    }

    @Test
    fun blankQuerySearchesNothingButReportsCache() {
        val acct = account("a1")
        val outcome = search(
            listOf(acct),
            mapOf("a1" to snapshot("a1",
                workers = listOf(ResourceWorkerScript("w1")))),
            "   ",
        )
        assertEquals("", outcome.query)
        assertTrue(outcome.results.isEmpty())
        assertEquals(0, outcome.totalMatches)
        assertTrue(outcome.hasCache)
        assertEquals(1, outcome.cachedAccountCount)
        assertEquals(1, outcome.accountCount)
        assertEquals(1, outcome.indexedResourceCount)
    }

    // ---- resource search ------------------------------------------------

    @Test
    fun allResourceKindsFoundWithSectionAndLabels() {
        val acct = account("a1", note = "主号")
        val snap = snapshot(
            "a1",
            zones = listOf(ResourceZone(
                "z1", "example.com", status = "active",
                planName = "Free")),
            dns = mapOf("z1" to listOf(ResourceDnsRecord(
                "r1", "A", "api.example.com", "192.0.2.1"))),
            workers = listOf(ResourceWorkerScript("api-worker")),
            kv = listOf(ResourceKvNamespace("kv123456789", "api-cache")),
            d1 = listOf(ResourceD1Database("d1uuid-1", "api-db",
                fileSize = 42L)),
            r2 = listOf(ResourceR2Bucket("api-assets",
                location = "APAC")),
        )
        val outcome = search(listOf(acct), mapOf("a1" to snap), "api")
        val byKind = outcome.results.associateBy { it.kind }
        assertEquals(
            setOf(GlobalSearchKind.DNS, GlobalSearchKind.WORKER,
                GlobalSearchKind.KV, GlobalSearchKind.D1,
                GlobalSearchKind.R2),
            byKind.keys,
        )
        // Zone matches on its own name, not via its DNS records.
        val zone = search(listOf(acct), mapOf("a1" to snap), "example")
            .results.first { it.kind == GlobalSearchKind.ZONE }
        assertEquals("zones", zone.section.key)
        assertEquals("z1", zone.zoneId)
        assertEquals("active · Free", zone.detail)
        assertEquals("主号", zone.accountDisplay)

        val dns = byKind.getValue(GlobalSearchKind.DNS)
        assertEquals("zones", dns.section.key)
        assertEquals("z1", dns.zoneId)
        assertEquals("A · 192.0.2.1 · example.com", dns.detail)
        assertEquals("workers",
            byKind.getValue(GlobalSearchKind.WORKER).section.key)
        assertEquals("kv", byKind.getValue(GlobalSearchKind.KV).section.key)
        assertEquals("ID kv123456",
            byKind.getValue(GlobalSearchKind.KV).detail)
        assertEquals("d1", byKind.getValue(GlobalSearchKind.D1).section.key)
        assertTrue(byKind.getValue(GlobalSearchKind.D1).detail!!
            .contains("file_size 42"))
        assertEquals("r2", byKind.getValue(GlobalSearchKind.R2).section.key)
        assertEquals("APAC", byKind.getValue(GlobalSearchKind.R2).detail)
        // Every resource result carries its cache time + stale flag.
        assertTrue(outcome.results.all {
            it.fetchedAtMillis == now - 5 * 60_000L && !it.stale
        })
        assertEquals("5分钟前",
            outcome.results.first().staleLabel(now))
        assertEquals(6, outcome.indexedResourceCount)
    }

    @Test
    fun secondaryFieldsSearchable() {
        val acct = account("a1")
        val snap = snapshot(
            "a1",
            dns = mapOf("z9" to listOf(ResourceDnsRecord(
                "r1", "TXT", "verify.example.com", "token-abc"))),
            kv = listOf(ResourceKvNamespace("deadbeefcafe", "cache")),
            d1 = listOf(ResourceD1Database("uuid-777", "db")),
            r2 = listOf(ResourceR2Bucket("assets", location = "WNAM")),
        )
        val snaps = mapOf("a1" to snap)
        assertEquals(GlobalSearchKind.DNS,
            search(listOf(acct), snaps, "token-abc")
                .results.single().kind)
        assertEquals(GlobalSearchKind.KV,
            search(listOf(acct), snaps, "deadbeef")
                .results.single().kind)
        assertEquals(GlobalSearchKind.D1,
            search(listOf(acct), snaps, "uuid-777")
                .results.single().kind)
        assertEquals(GlobalSearchKind.R2,
            search(listOf(acct), snaps, "wnam")
                .results.single().kind)
    }

    @Test
    fun emptyTitleFallsBackToIdAsPrimaryName() {
        val acct = account("a1")
        val snap = snapshot("a1",
            kv = listOf(ResourceKvNamespace("nsid123", "")))
        val hit = search(listOf(acct), mapOf("a1" to snap), "nsid123")
            .results.single()
        assertEquals("nsid123", hit.name)
        assertEquals(0, hit.score) // exact primary, not tertiary id
    }

    @Test
    fun groupedByKindInFixedOrder() {
        val acct = account("a1", note = "api 账号")
        val snap = snapshot(
            "a1",
            workers = listOf(ResourceWorkerScript("api-w")),
            r2 = listOf(ResourceR2Bucket("api-b")),
            zones = listOf(ResourceZone("z1", "api.example.com")),
        )
        val outcome = search(listOf(acct), mapOf("a1" to snap), "api")
        assertEquals(
            listOf(GlobalSearchKind.ACCOUNT, GlobalSearchKind.ZONE,
                GlobalSearchKind.WORKER, GlobalSearchKind.R2),
            outcome.grouped().map { it.kind },
        )
    }

    // ---- ranking --------------------------------------------------------

    @Test
    fun rankingExactPrefixBoundarySubstring() {
        val acct = account("a1")
        val snap = snapshot("a1", workers = listOf(
            ResourceWorkerScript("xapi"),      // substring
            ResourceWorkerScript("prod-api"),  // boundary
            ResourceWorkerScript("apiary"),    // prefix
            ResourceWorkerScript("api"),       // exact
        ))
        val names = search(listOf(acct), mapOf("a1" to snap), "API")
            .results.map { it.name }
        assertEquals(listOf("api", "apiary", "prod-api", "xapi"), names)
    }

    @Test
    fun primaryNameBeatsSecondaryExact() {
        // Worker name substring (primary) outranks an account whose
        // email matches exactly (secondary field class).
        val acct = account("a1", email = "api")
        val snap = snapshot("a1",
            workers = listOf(ResourceWorkerScript("xapi")))
        val kinds = search(listOf(acct), mapOf("a1" to snap), "api")
            .results.map { it.kind }
        assertEquals(
            listOf(GlobalSearchKind.WORKER, GlobalSearchKind.ACCOUNT),
            kinds,
        )
    }

    @Test
    fun multiTokenAndAcrossFields() {
        val acct = account("a1", note = "prod", email = "alice@x.com")
        val snap = snapshot("a1", workers = listOf(
            ResourceWorkerScript("api-prod"),
            ResourceWorkerScript("api-dev"),
        ))
        val snaps = mapOf("a1" to snap)
        // Both tokens inside one name (any order).
        assertEquals(listOf("api-prod"),
            search(listOf(acct), snaps, "prod api")
                .results.filter { it.kind == GlobalSearchKind.WORKER }
                .map { it.name })
        // Tokens spread across account fields still match the account.
        val spread = search(listOf(acct), snaps, "prod alice")
        assertEquals(listOf(GlobalSearchKind.ACCOUNT),
            spread.results.map { it.kind })
        // A token matching nothing kills the entry (AND, not OR).
        assertTrue(search(listOf(acct), snaps, "prod nosuchtoken")
            .results.isEmpty())
    }

    @Test
    fun tieBreakIsDeterministic() {
        val b = account("b", note = "same")
        val a = account("a", note = "same")
        val first = search(listOf(b, a), emptyMap(), "same")
            .results.map { it.accountId }
        val second = search(listOf(a, b), emptyMap(), "same")
            .results.map { it.accountId }
        assertEquals(first, second)
        assertEquals(listOf("a", "b"), first)
    }

    // ---- dedupe ---------------------------------------------------------

    @Test
    fun dedupesAccountsWorkersZonesAndDns() {
        val acct = account("a1")
        val snap = snapshot(
            "a1",
            zones = listOf(
                ResourceZone("z1", "example.com"),
                ResourceZone("z1", "example.com"),
            ),
            dns = mapOf("z1" to listOf(
                ResourceDnsRecord("r1", "A", "www.example.com", "192.0.2.1"),
                // Same record re-listed under a new id: one result.
                ResourceDnsRecord("r2", "A", "www.example.com", "192.0.2.1"),
                // Distinct type/content: a real second record.
                ResourceDnsRecord("r3", "AAAA", "www.example.com", "::1"),
            )),
            workers = listOf(
                ResourceWorkerScript("dup-worker"),
                ResourceWorkerScript("dup-worker"),
            ),
            kv = listOf(
                // Same title, distinct namespaces: both kept.
                ResourceKvNamespace("kv111111", "cache"),
                ResourceKvNamespace("kv222222", "cache"),
            ),
        )
        val outcome = search(
            listOf(acct, acct), mapOf("a1" to snap), "example")
        assertEquals(1, outcome.results.count {
            it.kind == GlobalSearchKind.ZONE })
        assertEquals(2, outcome.results.count {
            it.kind == GlobalSearchKind.DNS })
        assertEquals(1, search(listOf(acct, acct),
            mapOf("a1" to snap), "dup-worker").results.size)
        assertEquals(2, search(listOf(acct),
            mapOf("a1" to snap), "cache").results.size)
        assertEquals(1, outcome.accountCount)
    }

    // ---- caps -----------------------------------------------------------

    @Test
    fun resultCapReportsTotalAndTruncation() {
        val acct = account("a1")
        val snap = snapshot("a1", workers = (1..150).map {
            ResourceWorkerScript("api-worker-$it")
        })
        val outcome = search(listOf(acct), mapOf("a1" to snap), "api")
        assertEquals(GlobalSearchLogic.MAX_RESULTS, outcome.results.size)
        assertEquals(150, outcome.totalMatches)
        assertTrue(outcome.truncated)
        // Caller limit is honoured but never above the hard cap.
        assertEquals(5, search(listOf(acct), mapOf("a1" to snap),
            "api", limit = 5).results.size)
        assertEquals(GlobalSearchLogic.MAX_RESULTS,
            search(listOf(acct), mapOf("a1" to snap),
                "api", limit = 10_000).results.size)
    }

    // ---- stale labels ---------------------------------------------------

    @Test
    fun staleLabelWordingAndBoundaries() {
        assertEquals("刚刚",
            GlobalSearchLogic.staleLabel(now - 30_000L, now))
        assertEquals("5分钟前",
            GlobalSearchLogic.staleLabel(now - 5 * 60_000L, now))
        // Exactly at the stale threshold: not yet stale.
        assertEquals("1小时前", GlobalSearchLogic.staleLabel(
            now - ResourcesSnapshot.STALE_AFTER_MILLIS, now))
        assertFalse(GlobalSearchLogic.isStale(
            now - ResourcesSnapshot.STALE_AFTER_MILLIS, now))
        assertTrue(GlobalSearchLogic.isStale(
            now - ResourcesSnapshot.STALE_AFTER_MILLIS - 1, now))
        assertEquals("2小时前 · 已过期",
            GlobalSearchLogic.staleLabel(now - 2 * 3_600_000L, now))
        assertEquals("3天前 · 已过期",
            GlobalSearchLogic.staleLabel(now - 3 * 86_400_000L, now))
        // Unknown fetch time and clock skew stay honest.
        assertEquals("缓存时间未知 · 已过期",
            GlobalSearchLogic.staleLabel(0L, now))
        assertTrue(GlobalSearchLogic.isStale(0L, now))
        assertEquals("刚刚",
            GlobalSearchLogic.staleLabel(now + 60_000L, now))
    }

    @Test
    fun staleSnapshotResultsFlagged() {
        val acct = account("a1")
        val snap = snapshot("a1", fetchedAt = now - 2 * 3_600_000L,
            workers = listOf(ResourceWorkerScript("old-worker")))
        val hit = search(listOf(acct), mapOf("a1" to snap), "old")
            .results.single()
        assertTrue(hit.stale)
        assertEquals("2小时前 · 已过期", hit.staleLabel(now))
    }

    // ---- no-cache honesty -----------------------------------------------

    @Test
    fun noCacheSearchesAccountsOnlyAndSaysSo() {
        val a1 = account("a1", note = "api 账号")
        val a2 = account("a2", note = "other")
        val outcome = search(listOf(a1, a2), emptyMap(), "api")
        assertFalse(outcome.hasCache)
        assertEquals(0, outcome.cachedAccountCount)
        assertEquals(2, outcome.accountCount)
        assertEquals(0, outcome.indexedResourceCount)
        assertEquals(listOf(GlobalSearchKind.ACCOUNT),
            outcome.results.map { it.kind })
        // Null snapshot entry = no cache, same as absent.
        assertFalse(search(listOf(a1), mapOf("a1" to null), "api")
            .hasCache)
    }

    @Test
    fun foreignOrUnknownSnapshotsNeverAttributed() {
        val acct = account("a1")
        // Snapshot whose localAccountId disagrees with its map key.
        val foreign = snapshot("someone-else",
            workers = listOf(ResourceWorkerScript("api-worker")))
        val outcome = search(listOf(acct), mapOf("a1" to foreign), "api")
        assertFalse(outcome.hasCache)
        assertTrue(outcome.results.isEmpty())
        // Snapshot for an account that no longer exists: ignored.
        val ghost = search(
            listOf(acct),
            mapOf("deleted" to snapshot("deleted",
                workers = listOf(ResourceWorkerScript("api-worker")))),
            "api",
        )
        assertFalse(ghost.hasCache)
        assertTrue(ghost.results.isEmpty())
    }

    @Test
    fun partialCacheCounts() {
        val a1 = account("a1")
        val a2 = account("a2")
        val outcome = search(
            listOf(a1, a2),
            mapOf("a1" to snapshot("a1",
                workers = listOf(ResourceWorkerScript("w")))),
            "w",
        )
        assertTrue(outcome.hasCache)
        assertEquals(1, outcome.cachedAccountCount)
        assertEquals(2, outcome.accountCount)
    }

    @Test
    fun indexReusableAcrossQueries() {
        val acct = account("a1", note = "主号")
        val index = GlobalSearchIndex(
            listOf(acct),
            mapOf("a1" to snapshot("a1",
                workers = listOf(ResourceWorkerScript("api-w")))),
        )
        assertEquals(1, index.search("api", now).results.size)
        assertEquals(1, index.search("主号", now).results.size)
        assertTrue(index.search("zzz", now).results.isEmpty())
        assertTrue(index.hasCache)
        assertEquals(1, index.indexedResourceCount)
    }
}
