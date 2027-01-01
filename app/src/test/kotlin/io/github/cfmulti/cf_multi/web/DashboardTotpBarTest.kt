package io.github.cfmulti.cf_multi.web

import android.app.Activity
import android.content.Context
import android.view.View
import android.webkit.ValueCallback
import android.webkit.WebView
import io.github.cfmulti.cf_multi.core.Account
import io.github.cfmulti.cf_multi.core.LoginState
import io.github.cfmulti.cf_multi.ui.UiTestSupport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Robolectric path test for the TOTP code-step fill bar: confident
 * detection (strong probe on the exact host) shows the fill action,
 * uncertain detection shows the manual-copy hint with no fill button,
 * off-host pages are never probed, and dismiss suppresses the bar for
 * that page. The factory seam stands in for ProfileWebView; the fake
 * WebView answers the probe script with a canned result.
 */
@RunWith(RobolectricTestRunner::class)
class DashboardTotpBarTest {

    private lateinit var activity: Activity
    private lateinit var page: DashboardPage
    private lateinit var callbacks: ProfileWebView.Callbacks
    private var probeResult = "\"strong\""
    private val evaluatedScripts = mutableListOf<String>()
    private val fillRequests = mutableListOf<Pair<String, String>>()

    private class FakeWebView(
        context: Context,
        private val onEvaluate: (String, ValueCallback<String>?) -> Unit,
    ) : WebView(context) {
        override fun loadUrl(url: String) {}
        override fun evaluateJavascript(
            script: String,
            resultCallback: ValueCallback<String>?,
        ) {
            onEvaluate(script, resultCallback)
        }
    }

    private class FakeStore : DashboardAccountStore {
        private val account = Account(
            id = "acct-1", label = "主账号",
            createdAtMillis = 1, updatedAtMillis = 1,
        )
        override fun accounts(): List<Account> = listOf(account)
        override fun byId(id: String): Account? =
            account.takeIf { it.id == id }
        override fun activeAccountId(): String = account.id
        override fun setActive(id: String?) {}
        override fun setLoginState(id: String, state: LoginState) {}
    }

    @Before
    fun setUp() {
        activity = UiTestSupport.activity()
        probeResult = "\"strong\""
        evaluatedScripts.clear()
        fillRequests.clear()
        page = DashboardPage(
            activity = activity,
            accountStore = FakeStore(),
            onBack = {},
            onSwitchAccount = {},
            webViewFactory = { _, _, cb ->
                callbacks = cb
                FakeWebView(activity) { script, result ->
                    evaluatedScripts.add(script)
                    result?.onReceiveValue(
                        if (script.contains("cf-totp-probe")) probeResult
                        else "1")
                }
            },
            webViewDestroyer = {},
            hasVaultTotp = { true },
            onFillTotp = { account, _, url ->
                fillRequests.add(account.id to url)
            },
        )
        activity.setContentView(page)
        UiTestSupport.layout(page)
    }

    private fun navigate(url: String) {
        callbacks.onUrlChanged("acct-1", url, true, false)
        callbacks.onProgress("acct-1", 1.0)
        UiTestSupport.layout(page)
    }

    private fun bar(): View = UiTestSupport.findByTag(
        page, DashboardPage.TAG_TOTP_BAR)!!

    @Test
    fun confidentCodeStepShowsFillBarAndFillFires() {
        navigate("https://dash.cloudflare.com/login/two-factor")
        assertEquals(View.VISIBLE, bar().visibility)
        val fill = UiTestSupport.findByTag(page, DashboardPage.TAG_TOTP_FILL)!!
        assertEquals(View.VISIBLE, fill.visibility)
        assertTrue(UiTestSupport.texts(page).any {
            it.contains("检测到验证码步骤")
        })
        fill.performClick()
        assertEquals(
            listOf("acct-1" to
                "https://dash.cloudflare.com/login/two-factor"),
            fillRequests)
    }

    @Test
    fun uncertainCodeStepShowsManualCopyHintOnly() {
        probeResult = "\"weak\""
        navigate("https://dash.cloudflare.com/login")
        assertEquals(View.VISIBLE, bar().visibility)
        assertEquals(View.GONE,
            UiTestSupport.findByTag(page, DashboardPage.TAG_TOTP_FILL)
                ?.visibility)
        assertTrue(UiTestSupport.texts(page).any {
            it.contains("手动复制验证码")
        })
        assertTrue(fillRequests.isEmpty())
    }

    @Test
    fun noCodeStepHidesBar() {
        probeResult = "\"none\""
        navigate("https://dash.cloudflare.com/login")
        assertEquals(View.GONE, bar().visibility)
    }

    @Test
    fun offHostPageIsNeverProbed() {
        evaluatedScripts.clear()
        navigate("https://dash.cloudflare.com.evil.example/login")
        assertEquals(View.GONE, bar().visibility)
        assertTrue(evaluatedScripts.none { it.contains("cf-totp-probe") })
    }

    @Test
    fun dismissSuppressesBarForThatPage() {
        navigate("https://dash.cloudflare.com/login/two-factor")
        assertEquals(View.VISIBLE, bar().visibility)
        UiTestSupport.findByTag(page, DashboardPage.TAG_TOTP_DISMISS)
            ?.performClick()
        assertEquals(View.GONE, bar().visibility)
        // A later probe result for the same page does not reshow it.
        page.probeTotpStep(manual = true)
        assertEquals(View.GONE, bar().visibility)
    }
}
