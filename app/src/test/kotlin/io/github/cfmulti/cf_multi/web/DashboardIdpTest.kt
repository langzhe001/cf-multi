package io.github.cfmulti.cf_multi.web

import android.app.Activity
import android.content.Intent
import android.os.Looper
import io.github.cfmulti.cf_multi.core.Account
import io.github.cfmulti.cf_multi.core.LoginState
import io.github.cfmulti.cf_multi.ui.UiTestSupport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

/**
 * Robolectric path test for the third-party login guidance: an IdP
 * navigation (recognized by WebNavPolicy, intercepted in
 * ProfileWebView) reaches DashboardPage.handleThirdPartyLogin, which
 * must show the dialog with all three actions; 取消 stays put,
 * 打开浏览器 fires an ACTION_VIEW to the Cloudflare login page and
 * arms the return hint, 改用邮箱密码 returns to the login page in
 * the isolated WebView. The dialog fires at most once per open.
 */
@RunWith(RobolectricTestRunner::class)
class DashboardIdpTest {

    private lateinit var activity: Activity
    private lateinit var page: DashboardPage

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
        page = DashboardPage(
            activity = activity,
            accountStore = FakeStore(),
            onBack = {},
            onSwitchAccount = {},
        )
        activity.setContentView(page)
        UiTestSupport.layout(page)
    }

    // AlertDialog buttons dispatch through a Handler message; drain
    // the main looper so the click listener + dismiss actually run.
    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun dialogTexts(): List<String> =
        UiTestSupport.texts(UiTestSupport.dialogRoot())

    @Test
    fun `idp navigation shows dialog with three actions`() {
        assertEquals("Google", WebNavPolicy.thirdPartyLoginProvider(
            "https://accounts.google.com/signin"))
        assertTrue(page.handleThirdPartyLogin("Google"))
        val texts = dialogTexts()
        assertTrue(texts.any { it.contains("第三方登录") })
        assertTrue(texts.any { it.contains("disallowed_useragent") })
        assertTrue(texts.any { it.contains("Cookie 导入") })
        assertNotNull(UiTestSupport.findText(
            UiTestSupport.dialogRoot(), "打开浏览器"))
        assertNotNull(UiTestSupport.findText(
            UiTestSupport.dialogRoot(), "改用邮箱密码"))
        assertNotNull(UiTestSupport.findText(
            UiTestSupport.dialogRoot(), "取消"))
    }

    @Test
    fun `cancel stays on current page and dialog fires once per open`() {
        assertTrue(page.handleThirdPartyLogin("Google"))
        assertTrue(UiTestSupport.clickText(
            UiTestSupport.dialogRoot(), "取消"))
        idle()
        assertFalse(UiTestSupport.latestDialog()!!.isShowing)
        // No browser intent, address bar untouched (still dashboard).
        assertNull(shadowOf(activity).nextStartedActivity)
        assertNotNull(UiTestSupport.findText(
            page, WebNavPolicy.DEFAULT_DASHBOARD_URL))
        // Second IdP hop in the same open: suppressed, no new dialog.
        assertFalse(page.handleThirdPartyLogin("Google"))
        assertFalse(UiTestSupport.latestDialog()!!.isShowing)
    }

    @Test
    fun `open browser launches login page and resume hints cookie import`() {
        assertTrue(page.handleThirdPartyLogin("Google"))
        assertTrue(UiTestSupport.clickText(
            UiTestSupport.dialogRoot(), "打开浏览器"))
        idle()
        val intent = shadowOf(activity).nextStartedActivity
        assertNotNull(intent)
        intent!!
        assertEquals(Intent.ACTION_VIEW, intent.action)
        assertEquals(DashboardPage.LOGIN_URL, intent.data.toString())
        // Returning to the app shows the import steps exactly once.
        page.onHostResume()
        val texts = dialogTexts()
        assertTrue(texts.any { it.contains("导入 Cookie") })
        assertTrue(texts.any { it.contains("「导入」页") })
        assertTrue(UiTestSupport.clickText(
            UiTestSupport.dialogRoot(), "知道了"))
        idle()
        page.onHostResume()
        assertFalse(UiTestSupport.latestDialog()!!.isShowing)
    }

    @Test
    fun `email password returns to cloudflare login in webview`() {
        assertTrue(page.handleThirdPartyLogin("GitHub"))
        assertTrue(UiTestSupport.clickText(
            UiTestSupport.dialogRoot(), "改用邮箱密码"))
        idle()
        assertFalse(UiTestSupport.latestDialog()!!.isShowing)
        assertNull(shadowOf(activity).nextStartedActivity)
        assertNotNull(UiTestSupport.findText(
            page, DashboardPage.LOGIN_URL))
    }
}
