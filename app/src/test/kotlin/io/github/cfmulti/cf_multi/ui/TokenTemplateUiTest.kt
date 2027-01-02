package io.github.cfmulti.cf_multi.ui

import android.content.Context
import android.webkit.WebView
import io.github.cfmulti.cf_multi.core.Account
import io.github.cfmulti.cf_multi.core.InMemoryKvStore
import io.github.cfmulti.cf_multi.core.LoginState
import io.github.cfmulti.cf_multi.core.ResourcesStore
import io.github.cfmulti.cf_multi.importing.TokenTemplate
import io.github.cfmulti.cf_multi.web.DashboardAccountStore
import io.github.cfmulti.cf_multi.web.DashboardPage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Robolectric path: resources 「一键创建只读 Token」 button hands the
 * host this account + the verified template URL, and
 * [DashboardPage.openAccountUrl] loads it in that account's own
 * (fake) isolated WebView only, refusing off-allowlist URLs.
 */
@RunWith(RobolectricTestRunner::class)
class TokenTemplateUiTest {

    private class FakeWebView(context: Context) : WebView(context) {
        val loads = mutableListOf<String>()
        override fun loadUrl(url: String) { loads.add(url) }
    }

    private fun account(id: String, cfId: String?) = Account(
        id = id, label = id, cloudflareAccountId = cfId,
        createdAtMillis = 1, updatedAtMillis = 1,
    )

    @Test
    fun buttonOpensTemplateForThisAccount() {
        val activity = UiTestSupport.activity()
        val acct = account("a", "0123456789abcdef0123456789abcdef")
        var opened: Pair<Account, String>? = null
        val page = ResourcesPage(
            activity = activity, account = acct,
            store = ResourcesStore(InMemoryKvStore()),
            paletteProvider = { CfTheme.palette(false) },
            onCreateToken = { a, url -> opened = a to url },
        )
        activity.setContentView(page)
        UiTestSupport.layout(page)
        assertTrue(UiTestSupport.clickText(page, "一键创建只读 Token"))
        assertEquals(acct, opened?.first)
        assertEquals(
            TokenTemplate.url("0123456789abcdef0123456789abcdef"),
            opened?.second,
        )
        assertTrue(UiTestSupport.texts(page).any {
            it.contains("复制 Token，回到本页粘贴")
        })
        page.destroy()
    }

    @Test
    fun openAccountUrlLoadsInThatAccountsWebViewOnly() {
        val activity = UiTestSupport.activity()
        val accounts = listOf(
            account("a", "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"),
            account("b", "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"),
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
        val page = DashboardPage(
            activity = activity, accountStore = store,
            onBack = {}, onSwitchAccount = {},
            webViewFactory = { accountId, initialUrl, _ ->
                FakeWebView(activity).also {
                    it.loadUrl(initialUrl)
                    created[accountId] = it
                }
            },
            webViewDestroyer = { it?.destroy() },
        )
        activity.setContentView(page)
        UiTestSupport.layout(page)

        val url = TokenTemplate.url("bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb")
        assertTrue(page.openAccountUrl("b", url))
        // /profile/api-tokens is a sensitive path: the second
        // confirmation shows first and nothing loads until the user
        // confirms (URL-layer gate, default on).
        assertFalse(created.getValue("b").loads.contains(url))
        assertTrue(UiTestSupport.clickText(
            UiTestSupport.dialogRoot(), "继续进入"))
        assertEquals(url, created.getValue("b").loads.last())
        assertFalse(created.getValue("a").loads.contains(url))
        assertEquals("b", active)

        // Off-allowlist URLs are refused, never loaded anywhere.
        assertFalse(page.openAccountUrl(
            "b", "https://dash.cloudflare.com.evil.example/profile"))
        assertFalse(page.openAccountUrl("missing", url))
        page.destroy()
    }
}
