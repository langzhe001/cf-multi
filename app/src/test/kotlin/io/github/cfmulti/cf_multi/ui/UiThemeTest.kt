package io.github.cfmulti.cf_multi.ui

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.view.View
import android.webkit.WebView
import android.widget.TextView
import io.github.cfmulti.cf_multi.MainActivity
import io.github.cfmulti.cf_multi.R
import io.github.cfmulti.cf_multi.core.Account
import io.github.cfmulti.cf_multi.core.LoginState
import io.github.cfmulti.cf_multi.web.DashboardAccountStore
import io.github.cfmulti.cf_multi.web.DashboardPage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner

/** Tokens exact from lib/theme.dart + widget tap paths. Not run locally
 *  (no Kotlin/Android toolchain on this host); CI runs Robolectric. */
@RunWith(RobolectricTestRunner::class)
class UiThemeTest {

    @Test
    fun tokensMatchThemeDart() {
        assertEquals(0xFFEBF1FE.toInt(), CfTheme.MIST_TOP)
        assertEquals(0xFFF6F7FC.toInt(), CfTheme.MIST_BOTTOM)
        assertEquals(0xFF1E232E.toInt(), CfTheme.INK)
        assertEquals(0xFF1D222C.toInt(), CfTheme.NIGHT_TOP)
        assertEquals(0xFF1B1C23.toInt(), CfTheme.NIGHT_BOTTOM)
        assertEquals(0xFFE6E9F0.toInt(), CfTheme.PAPER)
        assertEquals(0xFF4B67B4.toInt(), CfTheme.ACCENT)
        assertEquals(0xFF97B1F0.toInt(), CfTheme.ACCENT_DARK)
        assertEquals(0xFFDEE8FF.toInt(), CfTheme.ACCENT_CONTAINER)
        assertEquals(8, CfTheme.IDENTITY.size)
        assertEquals(8, CfTheme.ON_IDENTITY.size)
        assertEquals(0xFFDAECFF.toInt(), CfTheme.IDENTITY[0])
        assertEquals(0xFF173F65.toInt(), CfTheme.ON_IDENTITY[0])
        assertEquals(8, CfTheme.AVATAR_CHOICES.size)
        assertEquals(0xFF4B67B4.toInt(), CfTheme.AVATAR_CHOICES[0])
        assertEquals(20f, CfTheme.RADIUS_LG)
        assertEquals(28f, CfTheme.RADIUS_XL)
        assertEquals(16, CfTheme.GUTTER)
    }

    @Test
    fun palettesResolveLightAndDark() {
        val light = CfTheme.palette(dark = false)
        assertEquals(CfTheme.ACCENT, light.primary)
        assertEquals(Color.WHITE, light.onPrimary)
        assertEquals(0xB3, Color.alpha(light.cardFill)) // white 70% glass
        val dark = CfTheme.palette(dark = true)
        assertEquals(CfTheme.ACCENT_DARK, dark.primary)
        assertEquals(CfTheme.PAPER, dark.onSurface)
        assertEquals(0x0F, Color.alpha(dark.cardFill)) // white 6% glass
    }

    @Test
    fun navFillOpaqueAndFollowsTheme() {
        val light = CfTheme.palette(dark = false)
        val dark = CfTheme.palette(dark = true)
        // Alpha FF both themes: scrolled text must not show through.
        assertEquals(0xFF, Color.alpha(light.navFill))
        assertEquals(0xFF, Color.alpha(dark.navFill))
        assertEquals(CfTheme.MIST_LOWEST, light.navFill)
        assertEquals(CfTheme.NIGHT_CONTAINER, dark.navFill)
        // Dark capsule is a dark base, selected pill stays readable.
        assertTrue(Color.red(dark.navFill) < 0x60)
        assertTrue(Color.red(dark.primaryContainer) < 0x60)
        assertTrue(Color.red(dark.onPrimaryContainer) > 0xC0)
        assertTrue(Color.red(light.navFill) > 0xE0)
        assertEquals(120, CfTheme.BOTTOM_BAR_CLEARANCE_DP)
    }

    @Test
    fun identityDiscsResolvePerTheme() {
        val light = CfTheme.palette(dark = false)
        val dark = CfTheme.palette(dark = true)
        for (tint in 0 until 8) {
            val (lBg, lFg) = CfTheme.identity(light, tint)
            val (dBg, dFg) = CfTheme.identity(dark, tint)
            assertEquals(CfTheme.IDENTITY[tint], lBg)
            assertEquals(CfTheme.ON_IDENTITY[tint], lFg)
            assertEquals(CfTheme.IDENTITY_DARK[tint], dBg)
            assertEquals(CfTheme.ON_IDENTITY_DARK[tint], dFg)
            // Dark container is deep, glyph is lifted.
            assertTrue(Color.red(dBg) < 0x70)
            assertTrue(Color.red(dFg) > 0x90)
        }
        // Tint wraps like the old mod indexing.
        assertEquals(CfTheme.identity(light, 0),
            CfTheme.identity(light, 8))
    }

    @Test
    fun loginChipsCarryExactLabels() {
        val activity = UiTestSupport.activity()
        val p = CfTheme.palette(false)
        val expected = mapOf(
            LoginState.UNKNOWN to "未检测",
            LoginState.LOGIN_PENDING to "未检测",
            LoginState.ERROR to "未检测",
            LoginState.LOGGED_OUT to "未登录",
            LoginState.LOGGED_IN to "已登录",
            LoginState.EXPIRED to "失效需重登",
        )
        expected.forEach { (state, label) ->
            val chip = CfWidgets.loginChip(activity, p, state)
            assertNotNull("chip for $state",
                UiTestSupport.findText(chip, label))
        }
    }

    @Test
    fun switchTogglesOnTap() {
        val activity = UiTestSupport.activity()
        var value: Boolean? = null
        val switch = CfSwitch(activity, CfTheme.palette(false),
            checked = false) { value = it }
        activity.setContentView(switch)
        assertFalse(switch.isChecked)
        assertTrue(switch.performClick())
        assertTrue(switch.isChecked)
        assertEquals(true, value)
        assertTrue(switch.performClick())
        assertFalse(switch.isChecked)
        assertEquals(false, value)
    }

    @Test
    fun segmentedSelectsOnTap() {
        val activity = UiTestSupport.activity()
        var selected = 0
        val control = CfWidgets.segmented(activity, CfTheme.palette(false),
            listOf(
                Triple(0, R.drawable.ic_phone, "跟随系统"),
                Triple(1, R.drawable.ic_light_mode, "浅色"),
                Triple(2, R.drawable.ic_dark_mode, "深色"),
            ), selected = 0) { selected = it }
        activity.setContentView(control)
        val dark = UiTestSupport.findByTag(control, "segment-2")
        assertNotNull(dark)
        assertTrue(dark!!.performClick())
        assertEquals(2, selected)
    }

    @Test
    fun dashboardUrlAllowlist() {
        assertTrue(isAllowedDashboardUrl("https://dash.cloudflare.com/"))
        assertTrue(isAllowedDashboardUrl("https://cloudflare.com/"))
        assertTrue(isAllowedDashboardUrl("https://a.b.cloudflare.com/x"))
        assertFalse(isAllowedDashboardUrl("http://dash.cloudflare.com/"))
        assertFalse(isAllowedDashboardUrl("https://evilcloudflare.com/"))
        assertFalse(isAllowedDashboardUrl("https://cloudflare.com.evil.com/"))
        assertFalse(isAllowedDashboardUrl("https://user@dash.cloudflare.com/"))
        assertFalse(isAllowedDashboardUrl(""))
        assertFalse(isAllowedDashboardUrl("dash.cloudflare.com"))
    }

    @Test
    fun groupedCardSectionAndRowBuild() {
        val activity = UiTestSupport.activity()
        val p = CfTheme.palette(false)
        val card = CfTheme.card(activity, p)
        card.addView(CfWidgets.row(activity, p, R.drawable.ic_cloud,
            tint = 0, title = "CF Multi", subtitle = "说明") {})
        card.addView(CfTheme.divider(activity, p))
        val section = CfTheme.sectionTitle(activity, p, "关于")
        assertNotNull(UiTestSupport.findText(card, "CF Multi"))
        assertNotNull(UiTestSupport.findText(section, "关于"))
        val header = CfTheme.pageHeader(activity, p, "账号")
        assertNotNull(UiTestSupport.findText(header, "账号"))
    }

    // ---- theme-switch exit regression ----------------------------------
    // Bug: light<->dark and follow-system<->specific exited the app;
    // re-entering showed the new theme (the setting was persisted
    // before the callback). Root cause: applyTheme unconditionally
    // rebuilt the shell and buildShell re-added the retained
    // vaultPage while it was still a child of the old pageHost
    // (IllegalStateException: child already has a parent), and it
    // destroyed the resident dashboard pool / dropped import+tools.

    @Test
    fun themeDecisionResolvesModesAndNoOpsSamePalette() {
        // 0 follow system, 1 light, 2 dark, other = follow system.
        assertFalse(CfTheme.resolveDark(0, systemNight = false))
        assertTrue(CfTheme.resolveDark(0, systemNight = true))
        assertFalse(CfTheme.resolveDark(1, systemNight = true))
        assertTrue(CfTheme.resolveDark(2, systemNight = false))
        assertTrue(CfTheme.resolveDark(99, systemNight = true))
        assertFalse(CfTheme.resolveDark(-1, systemNight = false))
        // Same effective palette: never rebuild (follow<->specific).
        assertEquals(CfTheme.ThemeAction.NO_OP,
            CfTheme.themeAction(appliedDark = false, newDark = false))
        assertEquals(CfTheme.ThemeAction.NO_OP,
            CfTheme.themeAction(appliedDark = true, newDark = true))
        // Real flip, and first build, rebuild the shell.
        assertEquals(CfTheme.ThemeAction.REBUILD_SHELL,
            CfTheme.themeAction(appliedDark = false, newDark = true))
        assertEquals(CfTheme.ThemeAction.REBUILD_SHELL,
            CfTheme.themeAction(appliedDark = true, newDark = false))
        assertEquals(CfTheme.ThemeAction.REBUILD_SHELL,
            CfTheme.themeAction(appliedDark = null, newDark = false))
    }

    @Test
    fun themeSwitchAfterVaultImportDashboardKeepsPagesAndStays() {
        val accounts = FakeAccountGateway()
        accounts.seed("主账号")
        val settings = FakeSettingsGateway()
        var dashboardCreates = 0
        var importCreates = 0
        var vaultCreates = 0
        MainActivity.dependenciesOverride = { activity ->
            MainActivity.Dependencies(
                accountGateway = accounts,
                settingsGateway = settings,
                multiProfileSupported = { true },
                deleteProfile = {},
                clearCache = {},
                dashboardFactory = { accountId ->
                    dashboardCreates++
                    TextView(activity).apply {
                        text = "控制台 $accountId"
                        tag = "fake-dashboard"
                    }
                },
                importFactory = {
                    importCreates++
                    TextView(activity).apply {
                        text = "导入页"; tag = "fake-import"
                    }
                },
                vaultFactory = {
                    vaultCreates++
                    TextView(activity).apply {
                        text = "密码库页"; tag = "fake-vault"
                    }
                },
                version = "0.7.14",
            )
        }
        try {
            val activity = Robolectric
                .buildActivity(MainActivity::class.java).setup().get()
            fun decor(): View = activity.window.decorView
            fun barFill(): Int {
                val bar = UiTestSupport.findByTag(decor(),
                    MainActivity.TAG_BOTTOM_BAR)!!
                return (bar.background as GradientDrawable)
                    .color!!.defaultColor
            }
            UiTestSupport.layout(decor())
            // Visit every retained page first: vault (the crash
            // trigger), import, and the dashboard.
            UiTestSupport.findByTag(decor(), "nav-vault")
                ?.performClick()
            UiTestSupport.layout(decor())
            val vault = UiTestSupport.findByTag(decor(), "fake-vault")
            assertNotNull(vault)
            UiTestSupport.findByTag(decor(), "nav-import")
                ?.performClick()
            UiTestSupport.findByTag(decor(), "nav-accounts")
                ?.performClick()
            UiTestSupport.layout(decor())
            assertTrue(UiTestSupport.clickText(decor(), "主账号"))
            UiTestSupport.layout(decor())
            val dashboard =
                UiTestSupport.findByTag(decor(), "fake-dashboard")
            assertNotNull(dashboard)
            @Suppress("DEPRECATION")
            activity.onBackPressed()
            UiTestSupport.findByTag(decor(), "nav-settings")
                ?.performClick()
            UiTestSupport.layout(decor())
            assertEquals(CfTheme.palette(false).navFill, barFill())

            // follow-system(light) -> light: no effective flip.
            UiTestSupport.findByTag(decor(), "segment-1")
                ?.performClick()
            UiTestSupport.layout(decor())
            assertFalse(activity.isFinishing)
            assertEquals(1, settings.settings().themeModeIndex)
            assertEquals(CfTheme.palette(false).navFill, barFill())

            // light -> dark -> follow-system(light): real flips,
            // instant, same retained pages, no re-creation.
            UiTestSupport.findByTag(decor(), "segment-2")
                ?.performClick()
            UiTestSupport.layout(decor())
            assertFalse(activity.isFinishing)
            assertEquals(2, settings.settings().themeModeIndex)
            assertEquals(CfTheme.palette(true).navFill, barFill())
            assertNotNull(UiTestSupport.findText(decor(), "控制台地址"))
            assertSame(vault,
                UiTestSupport.findByTag(decor(), "fake-vault"))
            assertSame(dashboard,
                UiTestSupport.findByTag(decor(), "fake-dashboard"))
            assertEquals(1, vaultCreates)
            assertEquals(1, importCreates)
            assertEquals(1, dashboardCreates)

            UiTestSupport.findByTag(decor(), "segment-0")
                ?.performClick()
            UiTestSupport.layout(decor())
            assertFalse(activity.isFinishing)
            assertEquals(0, settings.settings().themeModeIndex)
            assertEquals(CfTheme.palette(false).navFill, barFill())
            assertSame(vault,
                UiTestSupport.findByTag(decor(), "fake-vault"))
            assertEquals(1, dashboardCreates)
            // Retained pages are still reachable after the flips.
            UiTestSupport.findByTag(decor(), "nav-vault")
                ?.performClick()
            UiTestSupport.layout(decor())
            assertEquals(View.VISIBLE,
                UiTestSupport.findByTag(decor(), "fake-vault")
                    ?.visibility)
        } finally {
            MainActivity.dependenciesOverride = null
        }
    }

    private class ThemeFakeWebView(context: Context) : WebView(context) {
        val loads = mutableListOf<String>()
        var destroyed = false
        override fun loadUrl(url: String) { loads.add(url) }
        override fun destroy() {
            destroyed = true
            super.destroy()
        }
    }

    @Test
    fun dashboardApplyPaletteKeepsResidentWebViewAlive() {
        val activity = UiTestSupport.activity()
        val account = Account(id = "a", label = "主账号",
            createdAtMillis = 1, updatedAtMillis = 1)
        val store = object : DashboardAccountStore {
            override fun accounts(): List<Account> = listOf(account)
            override fun byId(id: String): Account? = account
            override fun activeAccountId(): String? = "a"
            override fun setActive(id: String?) {}
            override fun setLoginState(id: String,
                                       state: LoginState) {}
        }
        val created = mutableListOf<ThemeFakeWebView>()
        val page = DashboardPage(
            activity = activity,
            accountStore = store,
            onBack = {},
            onSwitchAccount = {},
            dark = false,
            webViewFactory = { _, initialUrl, _ ->
                ThemeFakeWebView(activity).also {
                    it.loadUrl(initialUrl)
                    created.add(it)
                }
            },
            webViewDestroyer = { it?.destroy() },
        )
        activity.setContentView(page)
        UiTestSupport.layout(page)
        assertEquals(1, created.size)
        val webView = created.single()
        assertEquals(1, webView.loads.size)
        assertFalse(page.paletteDark)

        // Light -> dark -> light: chrome recolours, pool untouched.
        page.applyPalette(CfTheme.palette(true))
        assertTrue(page.paletteDark)
        assertEquals(1, created.size)
        assertFalse(webView.destroyed)
        assertEquals(1, webView.loads.size)
        assertEquals(setOf("a"), page.residentAccountIds())
        assertEquals(CfTheme.palette(true).surface,
            (page.background as ColorDrawable).color)
        assertEquals(CfTheme.palette(true).onSurface,
            UiTestSupport.findText(page, "主账号")?.currentTextColor)
        assertEquals(View.VISIBLE, webView.visibility)

        page.applyPalette(CfTheme.palette(false))
        assertFalse(page.paletteDark)
        assertEquals(1, created.size)
        assertFalse(webView.destroyed)
        assertEquals(1, webView.loads.size)
        assertEquals(CfTheme.palette(false).surface,
            (page.background as ColorDrawable).color)
        page.destroy()
        assertTrue(webView.destroyed)
    }
}
