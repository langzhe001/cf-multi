package io.github.cfmulti.cf_multi.web

import android.content.Context
import android.graphics.Bitmap
import android.webkit.WebBackForwardList
import android.webkit.WebHistoryItem
import android.webkit.WebView
import io.github.cfmulti.cf_multi.core.Account
import io.github.cfmulti.cf_multi.core.LoginState
import io.github.cfmulti.cf_multi.core.SensitiveNavConfig
import io.github.cfmulti.cf_multi.ui.UiTestSupport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Robolectric tests for the sensitive-operation second confirmation
 * dialog wiring in [DashboardPage]: cancel aborts and stays,
 * confirm proceeds exactly once, no permanent whitelist, history
 * back/forward is gated, and a disabled config loads directly.
 * The factory seam stands in for ProfileWebView.create; the
 * intercepted-navigation callback is invoked exactly as
 * ProfileWebView would invoke it from shouldOverrideUrlLoading.
 */
@RunWith(RobolectricTestRunner::class)
class DashboardSensitiveNavTest {

    private class FakeItem(private val itemUrl: String) :
        WebHistoryItem() {
        override fun getUrl(): String = itemUrl
        override fun getOriginalUrl(): String = itemUrl
        override fun getTitle(): String = ""
        override fun getFavicon(): Bitmap? = null
        override fun clone(): WebHistoryItem = FakeItem(itemUrl)
    }

    private class FakeHistory(
        private val urls: List<String>,
        private val index: Int,
    ) : WebBackForwardList() {
        override fun getCurrentItem(): WebHistoryItem? =
            urls.getOrNull(index)?.let { FakeItem(it) }
        override fun getItemAtIndex(i: Int): WebHistoryItem? =
            urls.getOrNull(i)?.let { FakeItem(it) }
        override fun getSize(): Int = urls.size
        override fun getCurrentIndex(): Int = index
        override fun clone(): WebBackForwardList = FakeHistory(urls, index)
    }

    private class FakeWebView(context: Context) : WebView(context) {
        val loads = mutableListOf<String>()
        var historyUrls: List<String> = emptyList()
        var historyIndex: Int = -1
        var backCount = 0
        var forwardCount = 0

        override fun loadUrl(url: String) { loads.add(url) }
        override fun copyBackForwardList(): WebBackForwardList =
            FakeHistory(historyUrls, historyIndex)
        override fun canGoBack(): Boolean = historyIndex > 0
        override fun canGoForward(): Boolean =
            historyIndex in 0 until historyUrls.size - 1
        override fun goBack() { backCount++ }
        override fun goForward() { forwardCount++ }
    }

    private class Harness(
        var config: SensitiveNavConfig = SensitiveNavConfig(),
    ) {
        val activity = UiTestSupport.activity()
        val accounts = listOf(
            Account(
                id = "a", label = "a",
                createdAtMillis = 1, updatedAtMillis = 1,
            ),
        )
        var active: String? = "a"
        val store = object : DashboardAccountStore {
            override fun accounts() = accounts
            override fun byId(id: String) =
                accounts.firstOrNull { it.id == id }
            override fun activeAccountId() = active
            override fun setActive(id: String?) { active = id }
            override fun setLoginState(id: String, state: LoginState) {}
        }
        val created = mutableMapOf<String, FakeWebView>()
        val callbacks = mutableMapOf<String, ProfileWebView.Callbacks>()
        val page = DashboardPage(
            activity = activity, accountStore = store,
            onBack = {}, onSwitchAccount = {},
            webViewFactory = { accountId, initialUrl, cb ->
                callbacks[accountId] = cb
                FakeWebView(activity).also {
                    it.loadUrl(initialUrl)
                    created[accountId] = it
                }
            },
            webViewDestroyer = { it?.destroy() },
            sensitiveConfigProvider = { config },
        )

        init {
            activity.setContentView(page)
            UiTestSupport.layout(page)
        }

        fun view(): FakeWebView = created.getValue("a")
    }

    private fun clickDialog(label: String) {
        assertTrue(label, UiTestSupport.clickText(
            UiTestSupport.dialogRoot(), label))
    }

    @Test
    fun interceptedNavigationCancelStaysConfirmProceedsOnce() {
        val h = Harness()
        val url = "https://dash.cloudflare.com/profile/api-tokens"
        var proceeds = 0
        val cb = h.callbacks.getValue("a")

        // Cancel: proceed never runs, current page untouched.
        cb.onSensitiveNavigation("a", url, "/profile/api-tokens/**") {
            proceeds++
        }
        assertTrue(UiTestSupport.texts(UiTestSupport.dialogRoot())
            .any { it.contains("命中规则：/profile/api-tokens/**") })
        assertTrue(UiTestSupport.texts(UiTestSupport.dialogRoot())
            .any { it.contains("页内切换和页内按钮不会触发本确认") })
        clickDialog("取消")
        assertEquals(0, proceeds)

        // Confirm: proceed runs exactly once.
        cb.onSensitiveNavigation("a", url, "/profile/api-tokens/**") {
            proceeds++
        }
        clickDialog("继续进入")
        assertEquals(1, proceeds)

        // No permanent whitelist: the same navigation prompts again.
        cb.onSensitiveNavigation("a", url, "/profile/api-tokens/**") {
            proceeds++
        }
        clickDialog("取消")
        assertEquals(1, proceeds)
        h.page.destroy()
    }

    @Test
    fun openAccountUrlSensitivePromptsBeforeLoading() {
        val h = Harness()
        val url = "https://dash.cloudflare.com/acct123/billing"
        assertTrue(h.page.openAccountUrl("a", url))
        assertFalse(h.view().loads.contains(url))
        clickDialog("取消")
        assertFalse(h.view().loads.contains(url))

        assertTrue(h.page.openAccountUrl("a", url))
        clickDialog("继续进入")
        assertEquals(url, h.view().loads.last())
        h.page.destroy()
    }

    @Test
    fun disabledConfigLoadsDirectlyWithoutDialog() {
        val h = Harness(SensitiveNavConfig(enabled = false))
        val url = "https://dash.cloudflare.com/profile/api-tokens"
        assertTrue(h.page.openAccountUrl("a", url))
        assertEquals(url, h.view().loads.last())
        h.page.destroy()
    }

    @Test
    fun historyBackAndForwardToSensitivePagePrompt() {
        val h = Harness()
        val sensitive = "https://dash.cloudflare.com/acct123/members"
        val home = "https://dash.cloudflare.com/acct123/home"
        // Current = home, back target = sensitive members page.
        h.view().historyUrls = listOf(sensitive, home)
        h.view().historyIndex = 1
        assertTrue(h.page.handleSystemBack())
        assertEquals(0, h.view().backCount)
        clickDialog("取消")
        assertEquals(0, h.view().backCount)

        assertTrue(h.page.handleSystemBack())
        clickDialog("继续进入")
        assertEquals(1, h.view().backCount)

        // Forward target sensitive: same gate via the forward button.
        h.view().historyUrls = listOf(home, sensitive)
        h.view().historyIndex = 0
        h.callbacks.getValue("a").onUrlChanged(
            "a", home, canGoBack = false, canGoForward = true)
        val forward = UiTestSupport.findByDescription(h.page, "前进")
        assertTrue(forward!!.performClick())
        assertEquals(0, h.view().forwardCount)
        clickDialog("继续进入")
        assertEquals(1, h.view().forwardCount)
        h.page.destroy()
    }

    @Test
    fun historyToOrdinaryPageDoesNotPrompt() {
        val h = Harness()
        h.view().historyUrls = listOf(
            "https://dash.cloudflare.com/acct123/home",
            "https://dash.cloudflare.com/acct123/workers/overview",
        )
        h.view().historyIndex = 1
        assertTrue(h.page.handleSystemBack())
        assertEquals(1, h.view().backCount)
        h.page.destroy()
    }
}
