package io.github.cfmulti.cf_multi.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure JVM tests for recent-visits sanitizing + store (Phase 2
 * slice C). No Robolectric: RecentVisits.kt has no Android imports
 * and the store runs on InMemoryKvStore.
 */
class RecentVisitsTest {

    private val cfId = "0123456789abcdef0123456789abcdef"
    private val zoneId = "fedcba9876543210fedcba9876543210"

    // ---- sanitizePath: host whitelist ------------------------------

    @Test
    fun `only dash host https is recorded`() {
        assertEquals(
            "/{account}/workers/overview",
            RecentVisitPolicy.sanitizePath(
                "https://dash.cloudflare.com/$cfId/workers/overview"),
        )
        assertEquals(
            "/{account}/workers/overview",
            RecentVisitPolicy.sanitizePath(
                "https://DASH.Cloudflare.COM/$cfId/workers/overview"),
        )
        // Other Cloudflare hosts are not the dashboard.
        assertNull(RecentVisitPolicy.sanitizePath(
            "https://www.cloudflare.com/$cfId/workers"))
        assertNull(RecentVisitPolicy.sanitizePath(
            "https://api.cloudflare.com/client/v4/user"))
        assertNull(RecentVisitPolicy.sanitizePath(
            "https://dash.cloudflare.com.evil.com/$cfId/workers"))
        assertNull(RecentVisitPolicy.sanitizePath(
            "https://evildash.cloudflare.com/$cfId/workers"))
        assertNull(RecentVisitPolicy.sanitizePath(
            "http://dash.cloudflare.com/$cfId/workers"))
        assertNull(RecentVisitPolicy.sanitizePath(
            "https://dash.cloudflare.com@evil.com/$cfId/workers"))
        assertNull(RecentVisitPolicy.sanitizePath(
            "https://user:pass@dash.cloudflare.com/$cfId/workers"))
        assertNull(RecentVisitPolicy.sanitizePath(
            "https://dash.cloudflare.com:8443/$cfId/workers"))
        assertNull(RecentVisitPolicy.sanitizePath("about:blank"))
        assertNull(RecentVisitPolicy.sanitizePath(""))
        assertNull(RecentVisitPolicy.sanitizePath(null))
        assertNull(RecentVisitPolicy.sanitizePath("not a url"))
    }

    @Test
    fun `query and fragment are stripped never stored`() {
        assertEquals(
            "/{account}/example.com/dns/records",
            RecentVisitPolicy.sanitizePath(
                "https://dash.cloudflare.com/$cfId/example.com" +
                    "/dns/records?token=supersecret&x=1#frag"),
        )
    }

    @Test
    fun `root and bare account home are not recorded`() {
        assertNull(RecentVisitPolicy.sanitizePath(
            "https://dash.cloudflare.com/"))
        assertNull(RecentVisitPolicy.sanitizePath(
            "https://dash.cloudflare.com"))
        assertNull(RecentVisitPolicy.sanitizePath(
            "https://dash.cloudflare.com/$cfId"))
        assertNull(RecentVisitPolicy.sanitizePath(
            "https://dash.cloudflare.com/$cfId/"))
    }

    // ---- sanitizePath: sensitive segments --------------------------

    @Test
    fun `sensitive segments drop the whole path`() {
        val sensitive = listOf(
            "https://dash.cloudflare.com/login",
            "https://dash.cloudflare.com/login/two-factor",
            "https://dash.cloudflare.com/profile/api-tokens",
            "https://dash.cloudflare.com/$cfId/members",
            "https://dash.cloudflare.com/$cfId/billing/subscriptions",
            "https://dash.cloudflare.com/$cfId/manage-account/members",
            "https://dash.cloudflare.com/profile",
            "https://dash.cloudflare.com/$cfId/workers/secrets",
            "https://dash.cloudflare.com/$cfId/audit-log",
            "https://dash.cloudflare.com/oauth/authorize",
            // Case-insensitive.
            "https://dash.cloudflare.com/$cfId/Members",
            // Sensitive deep in the path still drops everything.
            "https://dash.cloudflare.com/$cfId/workers/overview/billing",
        )
        for (url in sensitive) {
            assertNull(url, RecentVisitPolicy.sanitizePath(url))
        }
    }

    @Test
    fun `ordinary product sections are kept`() {
        assertEquals(
            "/{account}/example.com/security/firewall",
            RecentVisitPolicy.sanitizePath(
                "https://dash.cloudflare.com/$cfId/example.com" +
                    "/security/firewall"),
        )
        assertEquals(
            "/{account}/workers/services/view/my-worker/production",
            RecentVisitPolicy.sanitizePath(
                "https://dash.cloudflare.com/$cfId/workers/services" +
                    "/view/my-worker/production"),
        )
    }

    // ---- sanitizePath: token-like segments -------------------------

    @Test
    fun `account id segment becomes placeholder never stored`() {
        val path = RecentVisitPolicy.sanitizePath(
            "https://dash.cloudflare.com/$cfId/workers/overview")
        assertEquals("/{account}/workers/overview", path)
        assertFalse(path!!.contains(cfId))
    }

    @Test
    fun `deep token-like segment truncates the path`() {
        assertEquals(
            "/{account}/workers/kv/namespaces",
            RecentVisitPolicy.sanitizePath(
                "https://dash.cloudflare.com/$cfId/workers/kv" +
                    "/namespaces/$zoneId"),
        )
        // UUID deeper in the path truncates the same way.
        assertEquals(
            "/{account}/d1/databases",
            RecentVisitPolicy.sanitizePath(
                "https://dash.cloudflare.com/$cfId/d1/databases" +
                    "/123e4567-e89b-12d3-a456-426614174000"),
        )
        // Long base64-ish segment truncates.
        assertEquals(
            "/{account}/workers/overview",
            RecentVisitPolicy.sanitizePath(
                "https://dash.cloudflare.com/$cfId/workers/overview" +
                    "/Ab3dEf7hIjKlMnOpQrStUvWx"),
        )
        // Truncation down to the bare placeholder records nothing.
        assertNull(RecentVisitPolicy.sanitizePath(
            "https://dash.cloudflare.com/$cfId/$zoneId"))
    }

    @Test
    fun `token-like detection spares slugs and domains`() {
        assertTrue(RecentVisitPolicy.isTokenLikeSegment(cfId))
        assertTrue(RecentVisitPolicy.isTokenLikeSegment(
            "123e4567-e89b-12d3-a456-426614174000"))
        assertTrue(RecentVisitPolicy.isTokenLikeSegment(
            "Ab3dEf7hIjKlMnOpQrStUvWx"))
        assertTrue(RecentVisitPolicy.isTokenLikeSegment("123456789012"))
        assertFalse(RecentVisitPolicy.isTokenLikeSegment("my-worker-2"))
        assertFalse(RecentVisitPolicy.isTokenLikeSegment("workers"))
        assertFalse(RecentVisitPolicy.isTokenLikeSegment("example.com"))
        assertFalse(RecentVisitPolicy.isTokenLikeSegment("ssl-tls"))
        assertFalse(RecentVisitPolicy.isTokenLikeSegment("2027"))
    }

    @Test
    fun `encoded dot-segment and email paths are dropped`() {
        assertNull(RecentVisitPolicy.sanitizePath(
            "https://dash.cloudflare.com/$cfId/workers/%2e%2e/login"))
        assertNull(RecentVisitPolicy.sanitizePath(
            "https://dash.cloudflare.com/$cfId/../profile"))
        assertNull(RecentVisitPolicy.sanitizePath(
            "https://dash.cloudflare.com/$cfId/user@example.com/dns"))
    }

    // ---- openUrl / labels ------------------------------------------

    @Test
    fun `openUrl substitutes placeholder and revalidates`() {
        assertEquals(
            "https://dash.cloudflare.com/$cfId/workers/overview",
            RecentVisitPolicy.openUrl(
                "/{account}/workers/overview", cfId),
        )
        assertEquals(
            "https://dash.cloudflare.com/workers/overview",
            RecentVisitPolicy.openUrl("/workers/overview", null),
        )
        // Unresolvable placeholder: never open the literal.
        assertNull(RecentVisitPolicy.openUrl(
            "/{account}/workers/overview", null))
        assertNull(RecentVisitPolicy.openUrl(
            "/{account}/workers/overview", "bad/id"))
        // Tampered stored paths are refused.
        assertNull(RecentVisitPolicy.openUrl(
            "/{account}/members", cfId))
        assertNull(RecentVisitPolicy.openUrl(
            "/{account}/workers?token=x", cfId))
        assertNull(RecentVisitPolicy.openUrl(
            "https://evil.com/workers", cfId))
        assertNull(RecentVisitPolicy.openUrl("/{account}", cfId))
        assertNull(RecentVisitPolicy.openUrl(null, cfId))
    }

    @Test
    fun `labels are derived from the sanitized path`() {
        assertEquals("example.com · DNS 记录",
            RecentVisitPolicy.labelFor(
                "/{account}/example.com/dns/records"))
        assertEquals("Workers · 概览",
            RecentVisitPolicy.labelFor("/{account}/workers/overview"))
        assertEquals("my-worker · 生产环境",
            RecentVisitPolicy.labelFor(
                "/{account}/workers/services/view/my-worker/production"))
        assertEquals("控制台页面",
            RecentVisitPolicy.labelFor("/{account}"))
    }

    @Test
    fun `relative time labels`() {
        val now = 1_000_000_000_000L
        assertEquals("刚刚",
            RecentVisitPolicy.relativeTimeLabel(now, now - 5_000))
        assertEquals("5分钟前",
            RecentVisitPolicy.relativeTimeLabel(now, now - 5 * 60_000))
        assertEquals("3小时前",
            RecentVisitPolicy.relativeTimeLabel(
                now, now - 3 * 3_600_000L))
        assertEquals("2天前",
            RecentVisitPolicy.relativeTimeLabel(
                now, now - 2 * 86_400_000L))
        assertEquals("较早",
            RecentVisitPolicy.relativeTimeLabel(
                now, now - 90 * 86_400_000L))
    }

    // ---- store ------------------------------------------------------

    @Test
    fun `record dedupes move-to-front with fresh timestamp`() {
        val store = RecentVisitsStore(InMemoryKvStore())
        assertTrue(store.record("a1",
            "https://dash.cloudflare.com/$cfId/workers/overview", 1000))
        assertTrue(store.record("a1",
            "https://dash.cloudflare.com/$cfId/pages/overview", 2000))
        assertTrue(store.record("a1",
            "https://dash.cloudflare.com/$cfId/workers/overview", 3000))
        val entries = store.entries()
        assertEquals(2, entries.size)
        assertEquals("/{account}/workers/overview", entries[0].path)
        assertEquals(3000L, entries[0].visitedAtMillis)
        assertEquals("/{account}/pages/overview", entries[1].path)
    }

    @Test
    fun `same path under different accounts stays separate`() {
        val store = RecentVisitsStore(InMemoryKvStore())
        val url = "https://dash.cloudflare.com/$cfId/workers/overview"
        assertTrue(store.record("a1", url, 1000))
        assertTrue(store.record("a2", url, 2000))
        assertEquals(2, store.entries().size)
        assertEquals(1, store.entriesForAccount("a1").size)
        assertEquals("a2", store.entries()[0].accountId)
    }

    @Test
    fun `cap is 50 total across accounts`() {
        val store = RecentVisitsStore(InMemoryKvStore())
        for (i in 0 until 60) {
            val account = if (i % 2 == 0) "a1" else "a2"
            assertTrue(store.record(account,
                "https://dash.cloudflare.com/$cfId/workers" +
                    "/script-$i/overview", 1000L + i))
        }
        val entries = store.entries()
        assertEquals(RecentVisitsStore.MAX_ENTRIES, entries.size)
        // Newest survives, oldest evicted.
        assertTrue(entries[0].path.contains("script-59"))
        assertFalse(entries.any { it.path.contains("script-0/") })
    }

    @Test
    fun `filtered urls and blank account record nothing`() {
        val kv = InMemoryKvStore()
        val store = RecentVisitsStore(kv)
        assertFalse(store.record("a1",
            "https://dash.cloudflare.com/login", 1000))
        assertFalse(store.record("a1",
            "https://evil.com/$cfId/workers", 1000))
        assertFalse(store.record("",
            "https://dash.cloudflare.com/$cfId/workers/overview", 1000))
        assertFalse(store.record("a1", null, 1000))
        assertTrue(store.entries().isEmpty())
        // No write happened at all.
        assertNull(kv.read(RecentVisitsStore.RECENTS_KEY))
    }

    @Test
    fun `disable stops recording and clears existing`() {
        val store = RecentVisitsStore(InMemoryKvStore())
        assertTrue(store.isEnabled()) // default on
        assertTrue(store.record("a1",
            "https://dash.cloudflare.com/$cfId/workers/overview", 1000))
        store.setEnabled(false)
        assertFalse(store.isEnabled())
        assertTrue(store.entries().isEmpty())
        assertFalse(store.record("a1",
            "https://dash.cloudflare.com/$cfId/pages/overview", 2000))
        assertTrue(store.entries().isEmpty())
        // Re-enable starts empty and records again.
        store.setEnabled(true)
        assertTrue(store.isEnabled())
        assertTrue(store.entries().isEmpty())
        assertTrue(store.record("a1",
            "https://dash.cloudflare.com/$cfId/pages/overview", 3000))
        assertEquals(1, store.entries().size)
    }

    @Test
    fun `clearAll keeps the enabled flag`() {
        val store = RecentVisitsStore(InMemoryKvStore())
        store.record("a1",
            "https://dash.cloudflare.com/$cfId/workers/overview", 1000)
        store.clearAll()
        assertTrue(store.entries().isEmpty())
        assertTrue(store.isEnabled())
        store.setEnabled(false)
        store.clearAll()
        assertFalse(store.isEnabled())
    }

    @Test
    fun `deleteForAccount removes only that account`() {
        val store = RecentVisitsStore(InMemoryKvStore())
        store.record("a1",
            "https://dash.cloudflare.com/$cfId/workers/overview", 1000)
        store.record("a2",
            "https://dash.cloudflare.com/$cfId/pages/overview", 2000)
        store.record("a1",
            "https://dash.cloudflare.com/$cfId/d1/overview", 3000)
        assertEquals(2, store.deleteForAccount("a1"))
        assertEquals(1, store.entries().size)
        assertEquals("a2", store.entries()[0].accountId)
        assertEquals(0, store.deleteForAccount("missing"))
    }

    @Test
    fun `persisted payload never contains ids or query secrets`() {
        val kv = InMemoryKvStore()
        val store = RecentVisitsStore(kv)
        store.record("a1",
            "https://dash.cloudflare.com/$cfId/example.com/dns" +
                "/records?token=supersecret", 1000)
        val raw = kv.read(RecentVisitsStore.RECENTS_KEY)!!
        assertFalse(raw.contains(cfId))
        assertFalse(raw.contains("supersecret"))
        assertFalse(raw.contains("token="))
        assertTrue(raw.contains("/{account}/example.com/dns/records"))
    }

    @Test
    fun `corrupt payload fails closed until toggled on`() {
        val kv = InMemoryKvStore()
        kv.write(RecentVisitsStore.RECENTS_KEY, "{not json")
        val store = RecentVisitsStore(kv)
        assertFalse(store.isEnabled())
        assertTrue(store.entries().isEmpty())
        assertFalse(store.record("a1",
            "https://dash.cloudflare.com/$cfId/workers/overview", 1000))
        store.setEnabled(true)
        assertTrue(store.record("a1",
            "https://dash.cloudflare.com/$cfId/workers/overview", 1000))
    }

    @Test
    fun `tampered stored entries are dropped on read`() {
        val kv = InMemoryKvStore()
        kv.write(RecentVisitsStore.RECENTS_KEY, MiniJson.stringify(
            linkedMapOf<String, Any?>(
                "v" to 1L,
                "enabled" to true,
                "entries" to listOf(
                    linkedMapOf<String, Any?>(
                        "a" to "a1", "p" to "/{account}/members",
                        "t" to 3000L),
                    linkedMapOf<String, Any?>(
                        "a" to "a1",
                        "p" to "/{account}/workers/$zoneId",
                        "t" to 2000L),
                    linkedMapOf<String, Any?>(
                        "a" to "a1",
                        "p" to "/{account}/workers/overview",
                        "t" to 1000L),
                ),
            )))
        val entries = RecentVisitsStore(kv).entries()
        assertEquals(1, entries.size)
        assertEquals("/{account}/workers/overview", entries[0].path)
    }

    @Test
    fun `state survives a fresh store instance`() {
        val kv = InMemoryKvStore()
        RecentVisitsStore(kv).record("a1",
            "https://dash.cloudflare.com/$cfId/workers/overview", 1000)
        val reopened = RecentVisitsStore(kv)
        assertTrue(reopened.isEnabled())
        assertEquals(1, reopened.entries().size)
        assertEquals("Workers · 概览", reopened.entries()[0].label)
    }
}
