package io.github.cfmulti.cf_multi.web

import android.app.Activity
import android.content.ComponentCallbacks2
import android.content.Context
import android.os.Looper
import android.view.View
import android.webkit.WebView
import android.widget.FrameLayout
import io.github.cfmulti.cf_multi.core.Account
import io.github.cfmulti.cf_multi.core.LoginState
import io.github.cfmulti.cf_multi.core.OpenMode
import io.github.cfmulti.cf_multi.ui.UiTestSupport
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

/**
 * Robolectric tests for the resident-page pool + dashboard switching:
 * switch reuses the same WebView instance with no reload, LRU recycle
 * beyond the cap (persisting last URL), removeAccount before
 * delete/clear, non-current callbacks snapshot-only, dirty rebuild,
 * detach/attach, trim, open-URL resolution and last-URL debounce.
 * The factory seam stands in for ProfileWebView.create (which needs
 * MULTI_PROFILE); it records the initial load exactly like the real
 * factory performs it.
 */
@RunWith(RobolectricTestRunner::class)
class DashboardPoolTest {

    private lateinit var activity: Activity
    private lateinit var host: FrameLayout

    private class FakeWebView(context: Context) : WebView(context) {
        val loads = mutableListOf<String>()
        var pauseCount = 0
        var resumeCount = 0
        var destroyed = false

        override fun loadUrl(url: String) {
            loads.add(url)
        }

        override fun onPause() {
            pauseCount++
            super.onPause()
        }

        override fun onResume() {
            resumeCount++
            super.onResume()
        }

        override fun destroy() {
            destroyed = true
            super.destroy()
        }
    }

    private class Harness(
        activity: Activity,
        host: FrameLayout,
        var cap: Int = 4,
    ) {
        val created = mutableMapOf<String, MutableList<FakeWebView>>()
        val callbacks = mutableMapOf<String, ProfileWebView.Callbacks>()
        val persisted = mutableListOf<Pair<String, String>>()
        val currentChanged = mutableListOf<String>()
        val loginStates = mutableListOf<Pair<String, LoginState>>()
        val idpEvents = mutableListOf<Pair<String, String>>()
        val dirtyRebuilt = mutableListOf<String>()

        val pool = WebViewPool(
            context = activity,
            host = host,
            capProvider = { cap },
            factory = { accountId, initialUrl, cb ->
                callbacks[accountId] = cb
                FakeWebView(activity).also { view ->
                    view.loadUrl(initialUrl) // ProfileWebView.create parity
                    created.getOrPut(accountId) { mutableListOf() }.add(view)
                }
            },
            destroyer = { it?.destroy() },
            onPersistLastUrl = { id, url -> persisted.add(id to url) },
            onCurrentChanged = { currentChanged.add(it.accountId) },
            onLoginState = { id, state -> loginStates.add(id to state) },
            onThirdPartyLogin = { id, provider -> idpEvents.add(id to provider) },
            onDirtyRebuilt = { dirtyRebuilt.add(it) },
            animatorScale = { 0f },
        )

        fun view(accountId: String): FakeWebView =
            created.getValue(accountId).last()
    }

    @Before
    fun setUp() {
        activity = UiTestSupport.activity()
        host = FrameLayout(activity)
        activity.setContentView(host)
    }

    private fun harness(cap: Int = 4) = Harness(activity, host, cap)

    @Test
    fun `switch reuses same instance with no reload`() {
        val h = harness()
        val a1 = h.pool.obtain("a", "https://dash.cloudflare.com/")!!
        h.pool.obtain("b", "https://dash.cloudflare.com/")
        val a2 = h.pool.obtain("a", "https://dash.cloudflare.com/")!!

        assertSame(a1, a2)
        assertSame(a1.webView, a2.webView)
        assertEquals(1, h.created.getValue("a").size)
        assertEquals(listOf("https://dash.cloudflare.com/"), h.view("a").loads)
        assertEquals(View.VISIBLE, h.view("a").visibility)
        assertEquals(View.GONE, h.view("b").visibility)
        assertTrue(h.view("b").pauseCount > 0)
        assertTrue(h.view("a").resumeCount > 0)
        assertFalse(h.view("a").destroyed)
        assertEquals("a", h.pool.currentId)
    }

    @Test
    fun `lru recycle beyond cap persists last url and destroys victim`() {
        val h = harness(cap = 3)
        h.pool.obtain("a", "https://dash.cloudflare.com/a")
        h.pool.obtain("b", "https://dash.cloudflare.com/b")
        h.pool.obtain("c", "https://dash.cloudflare.com/c")
        // Touch a: b becomes least recently used.
        h.pool.obtain("a", "https://dash.cloudflare.com/a")
        h.pool.obtain("d", "https://dash.cloudflare.com/d")

        assertEquals(setOf("a", "c", "d"), h.pool.residentIds())
        assertTrue(h.view("b").destroyed)
        assertFalse(h.view("a").destroyed)
        assertEquals(
            listOf("b" to "https://dash.cloudflare.com/b"), h.persisted)
        // Returning to the recycled account recreates it fresh.
        val b2 = h.pool.obtain("b", "https://dash.cloudflare.com/b")!!
        assertEquals(2, h.created.getValue("b").size)
        assertNotSame(h.created.getValue("b")[0], b2.webView)
    }

    @Test
    fun `cap is clamped to 2 to 8`() {
        val wide = harness(cap = 100)
        repeat(9) { wide.pool.obtain("acct-$it", "https://dash.cloudflare.com/") }
        assertEquals(8, wide.pool.size)

        val host2 = FrameLayout(activity)
        val narrow = Harness(activity, host2, cap = 1)
        repeat(3) { narrow.pool.obtain("acct-$it", "https://dash.cloudflare.com/") }
        assertEquals(2, narrow.pool.size)
    }

    @Test
    fun `removeAccount drops resident page without persisting`() {
        val h = harness()
        h.pool.obtain("a", "https://dash.cloudflare.com/a")
        h.pool.obtain("b", "https://dash.cloudflare.com/b")

        assertTrue(h.pool.removeAccount("b"))
        assertNull(h.pool.currentId)
        assertTrue(h.view("b").destroyed)
        assertFalse(h.pool.isResident("b"))
        assertTrue(h.persisted.none { it.first == "b" })
        assertFalse(h.pool.removeAccount("b"))
        assertFalse(h.pool.removeAccount("never-opened"))
        // The other resident page is untouched.
        assertFalse(h.view("a").destroyed)
    }

    @Test
    fun `non-current callbacks update snapshot only`() {
        val h = harness()
        h.pool.obtain("a", "https://dash.cloudflare.com/")
        h.pool.obtain("b", "https://dash.cloudflare.com/")
        h.currentChanged.clear()

        h.callbacks.getValue("a").onUrlChanged(
            "a", "https://dash.cloudflare.com/zones", true, false)
        h.callbacks.getValue("a").onTitleChanged("a", "Zones")
        h.callbacks.getValue("a").onProgress("a", 0.5)
        h.callbacks.getValue("a").onThirdPartyLogin("a", "Google")

        val a = h.pool.entry("a")!!
        assertEquals("https://dash.cloudflare.com/zones", a.currentUrl)
        assertEquals("Zones", a.title)
        assertTrue(a.canGoBack)
        assertEquals(0.5, a.progress, 0.001)
        // No UI refresh, no dialog for the background account.
        assertTrue(h.currentChanged.isEmpty())
        assertTrue(h.idpEvents.isEmpty())
        assertEquals("https://dash.cloudflare.com/",
            h.pool.entry("b")!!.currentUrl)

        // Login probe is persistence, not UI: forwarded even when
        // backgrounded. IdP for the current account is forwarded.
        h.callbacks.getValue("a").onLoginState("a", LoginState.EXPIRED)
        h.callbacks.getValue("b").onThirdPartyLogin("b", "GitHub")
        assertEquals(listOf("a" to LoginState.EXPIRED), h.loginStates)
        assertEquals(listOf("b" to "GitHub"), h.idpEvents)

        // Late callbacks for a removed entry are dropped entirely.
        h.pool.removeAccount("a")
        h.callbacks.getValue("a").onLoginState("a", LoginState.UNKNOWN)
        assertEquals(1, h.loginStates.size)
    }

    @Test
    fun `markDirty rebuilds on next switch keeping last url`() {
        val h = harness()
        h.pool.obtain("a", "https://dash.cloudflare.com/")
        h.callbacks.getValue("a").onUrlChanged(
            "a", "https://dash.cloudflare.com/zones", false, false)
        h.pool.obtain("b", "https://dash.cloudflare.com/")
        h.pool.markDirty("a")
        h.pool.markDirty("never-opened") // no-op, must not throw

        val rebuilt = h.pool.obtain("a", "https://dash.cloudflare.com/")!!
        assertEquals(2, h.created.getValue("a").size)
        assertTrue(h.created.getValue("a")[0].destroyed)
        assertEquals(
            listOf("https://dash.cloudflare.com/zones"), h.view("a").loads)
        assertEquals("https://dash.cloudflare.com/zones", rebuilt.currentUrl)
        assertEquals(listOf("a"), h.dirtyRebuilt)
    }

    @Test
    fun `detach keeps pool and attach resumes without reload`() {
        val h = harness()
        h.pool.obtain("a", "https://dash.cloudflare.com/")
        h.pool.obtain("b", "https://dash.cloudflare.com/")
        val pauses = h.view("b").pauseCount

        h.pool.detach()
        assertEquals(2, h.pool.size)
        assertTrue(h.view("b").pauseCount > pauses)
        assertFalse(h.view("a").destroyed)
        assertFalse(h.view("b").destroyed)

        h.pool.attach()
        assertEquals(View.VISIBLE, h.view("b").visibility)
        assertEquals(1, h.view("b").loads.size)
        assertEquals(1, h.view("a").loads.size)
    }

    @Test
    fun `trim memory sheds non-current pages only`() {
        val h = harness(cap = 4)
        listOf("a", "b", "c", "d").forEach {
            h.pool.obtain(it, "https://dash.cloudflare.com/$it")
        }
        h.pool.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN)
        assertEquals(setOf("d"), h.pool.residentIds())
        assertFalse(h.view("d").destroyed)
        assertTrue(h.view("a").destroyed)
        // Victims persist on recycle; the surviving current page is
        // flushed too (process-kill restore), so all four appear.
        assertEquals(
            setOf("a", "b", "c", "d"),
            h.persisted.map { it.first }.toSet())
    }

    @Test
    fun `last url persists debounced and login url is never stored`() {
        val h = harness()
        h.pool.obtain("a", "https://dash.cloudflare.com/")
        val cb = h.callbacks.getValue("a")
        cb.onUrlChanged("a", "https://dash.cloudflare.com/zones", false, false)
        shadowOf(Looper.getMainLooper())
            .idleFor(999, TimeUnit.MILLISECONDS)
        assertTrue(h.persisted.isEmpty())
        shadowOf(Looper.getMainLooper())
            .idleFor(2, TimeUnit.MILLISECONDS)
        assertEquals(
            listOf("a" to "https://dash.cloudflare.com/zones"), h.persisted)

        cb.onUrlChanged("a", DashboardPage.LOGIN_URL, false, false)
        shadowOf(Looper.getMainLooper())
            .idleFor(2_000, TimeUnit.MILLISECONDS)
        assertEquals(1, h.persisted.size)
        assertFalse(WebViewPool.isStorableLastUrl(DashboardPage.LOGIN_URL))
        assertFalse(WebViewPool.isStorableLastUrl(
            "https://dash.cloudflare.com/login?next=/"))
        assertFalse(WebViewPool.isStorableLastUrl("https://evil.example/"))
        assertTrue(WebViewPool.isStorableLastUrl(
            "https://dash.cloudflare.com/zones"))
    }

    @Test
    fun `resolveOpenUrl honours mode and whitelist`() {
        val home = "https://dash.cloudflare.com/"
        fun account(mode: OpenMode, last: String? = null,
                    custom: String? = null) = Account(
            id = "a", label = "主账号", note = null, openMode = mode,
            customOpenUrl = custom, lastUrl = last,
            createdAtMillis = 1, updatedAtMillis = 1,
        )
        assertEquals(home, WebViewPool.resolveOpenUrl(
            account(OpenMode.HOME, last = "https://dash.cloudflare.com/zones"),
            home))
        assertEquals("https://dash.cloudflare.com/zones",
            WebViewPool.resolveOpenUrl(
                account(OpenMode.LAST,
                    last = "https://dash.cloudflare.com/zones"), home))
        assertEquals(home, WebViewPool.resolveOpenUrl(
            account(OpenMode.LAST, last = DashboardPage.LOGIN_URL), home))
        assertEquals(home, WebViewPool.resolveOpenUrl(
            account(OpenMode.LAST, last = "https://evil.example/"), home))
        assertEquals(home, WebViewPool.resolveOpenUrl(
            account(OpenMode.LAST), home))
        assertEquals("https://dash.cloudflare.com/profile",
            WebViewPool.resolveOpenUrl(
                account(OpenMode.CUSTOM,
                    custom = "https://dash.cloudflare.com/profile"), home))
        assertEquals(home, WebViewPool.resolveOpenUrl(
            account(OpenMode.CUSTOM, custom = "http://dash.cloudflare.com/"),
            home))
        assertEquals(home, WebViewPool.resolveOpenUrl(
            account(OpenMode.CUSTOM,
                custom = "https://dash.cloudflare.com.evil.example/"), home))
    }

    @Test
    fun `dashboard switch reuses page and header uses displayName`() {
        val accounts = listOf(
            Account(id = "a", label = "主账号", note = "备注名",
                createdAtMillis = 1, updatedAtMillis = 1),
            Account(id = "b", label = "备用账号",
                createdAtMillis = 1, updatedAtMillis = 1),
        )
        var active: String? = "a"
        val store = object : DashboardAccountStore {
            override fun accounts(): List<Account> = accounts
            override fun byId(id: String): Account? =
                accounts.firstOrNull { it.id == id }
            override fun activeAccountId(): String? = active
            override fun setActive(id: String?) { active = id }
            override fun setLoginState(id: String, state: LoginState) {}
        }
        val created = mutableMapOf<String, MutableList<FakeWebView>>()
        val page = DashboardPage(
            activity = activity,
            accountStore = store,
            onBack = {},
            onSwitchAccount = {},
            webViewFactory = { accountId, initialUrl, _ ->
                FakeWebView(activity).also { view ->
                    view.loadUrl(initialUrl)
                    created.getOrPut(accountId) { mutableListOf() }.add(view)
                }
            },
            webViewDestroyer = { it?.destroy() },
        )
        activity.setContentView(page)
        UiTestSupport.layout(page)
        assertTrue(UiTestSupport.texts(page).contains("备注名"))

        page.openAccount("b")
        assertEquals(setOf("a", "b"), page.residentAccountIds())
        page.detach()
        page.openAccount("a")

        assertEquals(1, created.getValue("a").size)
        assertEquals(1, created.getValue("a")[0].loads.size)
        assertFalse(created.getValue("a")[0].destroyed)
        assertEquals(View.VISIBLE, created.getValue("a")[0].visibility)
        assertEquals(View.GONE, created.getValue("b")[0].visibility)
        assertEquals("a", active)
        page.destroy()
        assertTrue(created.getValue("a")[0].destroyed)
        assertTrue(created.getValue("b")[0].destroyed)
        assertTrue(page.residentAccountIds().isEmpty())
    }
}
