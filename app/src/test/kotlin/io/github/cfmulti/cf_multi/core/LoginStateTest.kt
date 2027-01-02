package io.github.cfmulti.cf_multi.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Phase 2 slice A: login-expired landing classification, badge-set
 * transitions, and the UiStateStore `loginExpiredAccountIds` tail
 * key (old-payload compat, prune, rollback). Pure JVM: LoginExpiry
 * has no Android imports and the store runs on InMemoryKvStore.
 */
class LoginStateTest {

    private fun landing(url: String?) = LoginExpiry.classify(url)

    // ------------------------------------------------------------------
    // classify: LOGIN whitelist
    // ------------------------------------------------------------------

    @Test
    fun loginLandingWhitelist() {
        assertEquals(
            LoginExpiry.DashboardLanding.LOGIN,
            landing(LoginExpiry.LOGIN_URL),
        )
        assertEquals(
            LoginExpiry.DashboardLanding.LOGIN,
            landing("https://dash.cloudflare.com/login/"),
        )
        assertEquals(
            LoginExpiry.DashboardLanding.LOGIN,
            landing("https://dash.cloudflare.com/login/sso"),
        )
        assertEquals(
            LoginExpiry.DashboardLanding.LOGIN,
            landing("https://dash.cloudflare.com/login?redirect_uri=%2F"),
        )
        assertEquals(
            LoginExpiry.DashboardLanding.LOGIN,
            landing("https://DASH.Cloudflare.COM/login"),
        )
        assertEquals(
            LoginExpiry.DashboardLanding.LOGIN,
            landing("https://dash.cloudflare.com:443/login"),
        )
        // Dot segments normalize before judging the first segment.
        assertEquals(
            LoginExpiry.DashboardLanding.LOGIN,
            landing("https://dash.cloudflare.com/foo/../login"),
        )
    }

    @Test
    fun loginLookalikesAreNotLogin() {
        // Prefix / nested-segment shapes the older probes accept are
        // not whitelisted here; they are ordinary dashboard paths.
        assertEquals(
            LoginExpiry.DashboardLanding.DASHBOARD,
            landing("https://dash.cloudflare.com/loginxyz"),
        )
        assertEquals(
            LoginExpiry.DashboardLanding.DASHBOARD,
            landing("https://dash.cloudflare.com/acct/login"),
        )
        // Exact host only: lookalikes, subdomains, userinfo, ports.
        assertEquals(
            LoginExpiry.DashboardLanding.OTHER,
            landing("https://dash.cloudflare.com.evil.example/login"),
        )
        assertEquals(
            LoginExpiry.DashboardLanding.OTHER,
            landing("https://evil-dash.cloudflare.com/login"),
        )
        assertEquals(
            LoginExpiry.DashboardLanding.OTHER,
            landing("https://dash.cloudflare.com@evil.example/login"),
        )
        assertEquals(
            LoginExpiry.DashboardLanding.OTHER,
            landing("https://dash.cloudflare.com:8443/login"),
        )
        assertEquals(
            LoginExpiry.DashboardLanding.OTHER,
            landing("http://dash.cloudflare.com/login"),
        )
    }

    // ------------------------------------------------------------------
    // classify: DASHBOARD vs OTHER
    // ------------------------------------------------------------------

    @Test
    fun dashboardLandingClears() {
        assertEquals(
            LoginExpiry.DashboardLanding.DASHBOARD,
            landing("https://dash.cloudflare.com/"),
        )
        assertEquals(
            LoginExpiry.DashboardLanding.DASHBOARD,
            landing("https://dash.cloudflare.com"),
        )
        assertEquals(
            LoginExpiry.DashboardLanding.DASHBOARD,
            landing("https://dash.cloudflare.com/acct123/workers"),
        )
    }

    @Test
    fun ssoAndOffHostIntermediatesAreOther() {
        // SSO round trips must neither badge nor clear mid-login.
        for (url in listOf(
            "https://accounts.google.com/o/oauth2/v2/auth",
            "https://tenant.okta.com/login/login.htm",
            "https://team.cloudflareaccess.com/cdn-cgi/access/login",
            "https://www.cloudflare.com/",
            "https://api.cloudflare.com/client/v4/user",
            "about:blank",
            "",
            "not a url",
        )) {
            assertEquals(url, LoginExpiry.DashboardLanding.OTHER, landing(url))
        }
        assertEquals(LoginExpiry.DashboardLanding.OTHER, landing(null))
    }

    @Test
    fun authAdjacentDashPathsAreOther() {
        // Not proof of a live session: neither badge nor clear.
        for (path in listOf(
            "/sign-up", "/signup", "/forgot-password",
            "/reset-password", "/logout", "/two-factor", "/verify",
            "/cdn-cgi/access/login", "/oauth/authorize",
        )) {
            assertEquals(
                path,
                LoginExpiry.DashboardLanding.OTHER,
                landing("https://dash.cloudflare.com$path"),
            )
        }
    }

    // ------------------------------------------------------------------
    // transitions: per-account isolation
    // ------------------------------------------------------------------

    @Test
    fun transitionsBadgeClearAndIsolate() {
        var expired = emptySet<String>()
        expired = LoginExpiry.applyNavigation(
            expired, "a1", "https://dash.cloudflare.com/login")
        assertEquals(setOf("a1"), expired)

        // Another account's SSO hop / dashboard landing cannot touch a1.
        expired = LoginExpiry.applyNavigation(
            expired, "a2", "https://accounts.google.com/")
        assertEquals(setOf("a1"), expired)
        expired = LoginExpiry.applyNavigation(
            expired, "a2", "https://dash.cloudflare.com/")
        assertEquals(setOf("a1"), expired)

        // a2 badges independently; a1's success clears only a1.
        expired = LoginExpiry.applyNavigation(
            expired, "a2", "https://dash.cloudflare.com/login")
        assertEquals(setOf("a1", "a2"), expired)
        expired = LoginExpiry.applyNavigation(
            expired, "a1", "https://dash.cloudflare.com/acct/workers")
        assertEquals(setOf("a2"), expired)

        // Repeat landings are no-ops returning the same set instance.
        assertSame(
            expired,
            LoginExpiry.applyNavigation(
                expired, "a2", "https://dash.cloudflare.com/login"),
        )
        assertSame(
            expired,
            LoginExpiry.applyNavigation(expired, "a1", null),
        )
        // Blank ids never badge.
        assertSame(
            expired,
            LoginExpiry.applyLanding(
                expired, "  ", LoginExpiry.DashboardLanding.LOGIN),
        )
    }

    @Test
    fun normalizeExpiredIdsIsTolerant() {
        assertEquals(emptySet<String>(), LoginExpiry.normalizeExpiredIds(null))
        assertEquals(
            setOf("a1", "a2"),
            LoginExpiry.normalizeExpiredIds(
                listOf(" a1 ", "", "a1", 42L, null, "a2"),
            ),
        )
        val many = LoginExpiry.normalizeExpiredIds(
            (1..LoginExpiry.MAX_EXPIRED_IDS + 50).map { "id$it" },
        )
        assertEquals(LoginExpiry.MAX_EXPIRED_IDS, many.size)
        assertTrue("id1" in many)
    }

    @Test
    fun badgeVisibleUnionsPersistedSetAndCoreExpired() {
        assertTrue(LoginExpiry.badgeVisible(setOf("a1"), "a1", false))
        assertTrue(LoginExpiry.badgeVisible(emptySet(), "a1", true))
        assertFalse(LoginExpiry.badgeVisible(setOf("a2"), "a1", false))
        assertFalse(LoginExpiry.badgeVisible(emptySet(), "a1", false))
    }

    // ------------------------------------------------------------------
    // UiStateStore tail key
    // ------------------------------------------------------------------

    @Test
    fun uiStateStoreOldPayloadLoadsUnbadged() {
        val kv = InMemoryKvStore()
        // Pre-slice payload: no tail key at all.
        kv.write(
            "ui-state.v1",
            """{"version":1,"activeAccountId":"a1","sortByUsage":true,""" +
                """"collapsedGroups":["主力"]}""",
        )
        val store = UiStateStore(kv)
        store.load { true }
        assertEquals(emptySet<String>(), store.loginExpiredAccountIds)
        assertEquals("a1", store.activeAccountId)
        assertTrue(store.sortByUsage)
        assertEquals(setOf("主力"), store.collapsedGroups)

        // Wrong-typed tail key degrades the same way.
        kv.write(
            "ui-state.v1",
            """{"version":1,"activeAccountId":null,""" +
                """"loginExpiredAccountIds":"a1"}""",
        )
        val corrupt = UiStateStore(kv)
        corrupt.load { true }
        assertEquals(emptySet<String>(), corrupt.loginExpiredAccountIds)
    }

    @Test
    fun uiStateStorePersistsBadgeAsTailKeyAndPrunesDeadIds() {
        val kv = InMemoryKvStore()
        val store = UiStateStore(kv)
        store.load { true }
        store.setActive("a1")
        store.setSortByUsage(true)
        assertTrue(store.setLoginExpired("a2", true))
        assertTrue(store.setLoginExpired("a1", true))
        // Repeat landing: no change reported, nothing rewritten.
        assertFalse(store.setLoginExpired("a1", true))

        val raw = kv.read("ui-state.v1")!!
        // Tail key appended after every UiState key, ids sorted.
        assertTrue(
            raw,
            raw.indexOf("\"collapsedGroups\"") <
                raw.indexOf("\"loginExpiredAccountIds\""),
        )
        assertTrue(raw, raw.contains("\"loginExpiredAccountIds\":[\"a1\",\"a2\"]"))

        // Reload: badge survives, other fields preserved, dead id pruned.
        val reloaded = UiStateStore(kv)
        reloaded.load { id -> id == "a1" }
        assertEquals(setOf("a1"), reloaded.loginExpiredAccountIds)
        assertEquals("a1", reloaded.activeAccountId)
        assertTrue(reloaded.sortByUsage)

        // Clearing persists; unrelated mutations keep the badge.
        assertTrue(reloaded.setLoginExpired("a1", false))
        assertFalse(reloaded.setLoginExpired("a1", false))
        reloaded.setCollapsedGroups(setOf("备用"))
        val again = UiStateStore(kv)
        again.load { true }
        assertEquals(emptySet<String>(), again.loginExpiredAccountIds)
        assertEquals(setOf("备用"), again.collapsedGroups)
        assertEquals("a1", again.activeAccountId)
    }

    @Test
    fun uiStateStoreBadgeRollsBackOnPersistFailure() {
        val backing = InMemoryKvStore()
        var failWrites = false
        val kv = object : KvStore {
            override fun read(key: String): String? = backing.read(key)
            override fun write(key: String, value: String) {
                if (failWrites) throw IllegalStateException("disk full")
                backing.write(key, value)
            }
            override fun delete(key: String) = backing.delete(key)
        }
        val store = UiStateStore(kv)
        store.load { true }
        store.setLoginExpired("a1", true)

        failWrites = true
        try {
            store.setLoginExpired("a2", true)
            fail("expected persist failure to propagate")
        } catch (expected: IllegalStateException) {
            // expected
        }
        assertEquals(setOf("a1"), store.loginExpiredAccountIds)
        // A failed unrelated mutation also leaves the badge intact.
        try {
            store.setActive("a9")
            fail("expected persist failure to propagate")
        } catch (expected: IllegalStateException) {
            // expected
        }
        assertEquals(setOf("a1"), store.loginExpiredAccountIds)
    }
}
