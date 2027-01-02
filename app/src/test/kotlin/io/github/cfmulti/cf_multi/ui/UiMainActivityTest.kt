package io.github.cfmulti.cf_multi.ui

import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.View
import android.graphics.Insets
import android.view.ViewGroup
import android.view.WindowInsets
import android.widget.FrameLayout
import android.widget.ScrollView
import android.widget.TextView
import io.github.cfmulti.cf_multi.MainActivity
import io.github.cfmulti.cf_multi.core.Account
import io.github.cfmulti.cf_multi.core.CryptoUnavailableException
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner

/** Real MainActivity pumped with injected fakes (Keystore/WebView
 *  profiles are unavailable under Robolectric; production wiring is the
 *  same shell over the real shards). Not run locally; CI runs it. */
@RunWith(RobolectricTestRunner::class)
class UiMainActivityTest {

    private lateinit var accounts: FakeAccountGateway
    private lateinit var settings: FakeSettingsGateway
    private var multiProfile = true
    private var dashboardCreates = 0
    private var importCreates = 0
    private val deletedProfiles = mutableListOf<String>()
    /** Fake core store behind Dependencies.coreAccountById. */
    private val coreAccounts = mutableMapOf<String, Account>()
    private var overlayKind: String? = null
    private var overlayAccount: Account? = null

    @Before
    fun setUp() {
        accounts = FakeAccountGateway()
        settings = FakeSettingsGateway()
        multiProfile = true
        dashboardCreates = 0
        importCreates = 0
        deletedProfiles.clear()
        coreAccounts.clear()
        overlayKind = null
        overlayAccount = null
        MainActivity.dependenciesOverride = { activity ->
            MainActivity.Dependencies(
                accountGateway = accounts,
                settingsGateway = settings,
                multiProfileSupported = { multiProfile },
                deleteProfile = { deletedProfiles.add(it) },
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
                        text = "导入页"
                        tag = "fake-import"
                    }
                },
                overlayFactory = { kind, account ->
                    overlayKind = kind
                    overlayAccount = account
                    TextView(activity).apply {
                        text = "overlay $kind"; tag = "fake-overlay"
                    }
                },
                version = "0.2.0",
                coreAccountById = { coreAccounts[it] },
            )
        }
    }

    @After
    fun tearDown() {
        MainActivity.dependenciesOverride = null
    }

    private fun launch(): MainActivity {
        val activity = Robolectric.buildActivity(MainActivity::class.java)
            .setup().get()
        UiTestSupport.layout(activity.window.decorView)
        return activity
    }

    private fun decor(activity: MainActivity): View =
        activity.window.decorView

    @Test
    fun bottomBarSwitchesTabsAndKeepsPagesAlive() {
        accounts.seed("主账号")
        val activity = launch()
        val root = decor(activity)
        assertNotNull(UiTestSupport.findByTag(root, MainActivity.TAG_BOTTOM_BAR))
        assertNotNull(UiTestSupport.findText(root, "主账号"))
        assertNull(UiTestSupport.findByTag(root, "fake-import"))

        UiTestSupport.findByTag(root, "nav-import")?.performClick()
        UiTestSupport.layout(root)
        val import = UiTestSupport.findByTag(root, "fake-import")
        assertNotNull(import)
        assertEquals(View.VISIBLE, import!!.visibility)
        assertEquals(1, importCreates)

        UiTestSupport.findByTag(root, "nav-settings")?.performClick()
        UiTestSupport.layout(root)
        assertNotNull(UiTestSupport.findText(root, "控制台地址"))
        assertEquals(View.GONE, import.visibility)

        UiTestSupport.findByTag(root, "nav-accounts")?.performClick()
        UiTestSupport.layout(root)
        assertNotNull(UiTestSupport.findText(root, "主账号"))
        // Import page was kept alive, not recreated.
        UiTestSupport.findByTag(root, "nav-import")?.performClick()
        assertEquals(1, importCreates)
    }

    @Test
    fun openAccountShowsDashboardHidesBarBackReturns() {
        val a = accounts.seed("主账号")
        val activity = launch()
        val root = decor(activity)
        assertTrue(UiTestSupport.clickText(root, "主账号"))
        UiTestSupport.layout(root)
        val dashboard = UiTestSupport.findByTag(root, "fake-dashboard")
        assertNotNull(dashboard)
        assertEquals(View.VISIBLE, dashboard!!.visibility)
        assertEquals(a.id, accounts.activeAccountId())
        assertEquals(View.GONE,
            UiTestSupport.findByTag(root, MainActivity.TAG_BOTTOM_BAR)
                ?.visibility)

        @Suppress("DEPRECATION")
        activity.onBackPressed()
        UiTestSupport.layout(root)
        // Resident pool: dashboard page stays in tree, hidden, so
        // returning does not reload it.
        assertEquals(View.GONE,
            UiTestSupport.findByTag(root, "fake-dashboard")?.visibility)
        assertEquals(View.VISIBLE,
            UiTestSupport.findByTag(root, MainActivity.TAG_BOTTOM_BAR)
                ?.visibility)
        assertNotNull(UiTestSupport.findText(root, "主账号"))
    }

    @Test
    fun overlayHidesBottomBarBackRestoresIt() {
        accounts.seed("主账号")
        val activity = launch()
        val root = decor(activity)
        val account = io.github.cfmulti.cf_multi.core.Account(
            id = "a1", label = "主账号",
            createdAtMillis = 1L, updatedAtMillis = 1L)
        // showOverlay is private; drive it reflectively (same path
        // resources/fingerprint/MCP entries use).
        val m = MainActivity::class.java.getDeclaredMethod(
            "showOverlay", String::class.java,
            io.github.cfmulti.cf_multi.core.Account::class.java)
        m.isAccessible = true
        m.invoke(activity, "mcp", account)
        UiTestSupport.layout(root)
        assertNotNull(UiTestSupport.findByTag(root, "fake-overlay"))
        assertEquals(View.GONE,
            UiTestSupport.findByTag(root, MainActivity.TAG_BOTTOM_BAR)
                ?.visibility)
        @Suppress("DEPRECATION")
        activity.onBackPressed()
        UiTestSupport.layout(root)
        assertNull(UiTestSupport.findByTag(root, "fake-overlay"))
        assertEquals(View.VISIBLE,
            UiTestSupport.findByTag(root, MainActivity.TAG_BOTTOM_BAR)
                ?.visibility)
        // Tab switch still works after overlay close.
        UiTestSupport.findByTag(root, "nav-settings")?.performClick()
        assertNotNull(UiTestSupport.findText(root, "控制台地址"))
    }

    @Test
    fun accountCardResourcesOpensOverlayWithLiveCoreAccount() {
        // List projection carries a stale Cloudflare account id; the
        // core store has the saved one. The overlay must get the
        // live-read core record, not the projection.
        val a = accounts.seed("主账号",
            cfAccountId = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa")
        coreAccounts[a.id] = Account(id = a.id, label = "主账号",
            cloudflareAccountId = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb",
            createdAtMillis = 1L, updatedAtMillis = 2L)
        val activity = launch()
        val root = decor(activity)
        val button = UiTestSupport.findByDescription(root, "资源与额度")
        assertNotNull(button)
        assertTrue(button!!.performClick())
        UiTestSupport.layout(root)
        assertEquals("resources", overlayKind)
        assertEquals(a.id, overlayAccount?.id)
        assertEquals("bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb",
            overlayAccount?.cloudflareAccountId)
        assertNotNull(UiTestSupport.findByTag(root, "fake-overlay"))

        // Core record gone (deleted under the tap): fall back to the
        // passed list item instead of dropping the entry.
        @Suppress("DEPRECATION")
        activity.onBackPressed()
        UiTestSupport.layout(root)
        coreAccounts.remove(a.id)
        overlayKind = null
        overlayAccount = null
        assertTrue(UiTestSupport.findByDescription(root, "资源与额度")!!
            .performClick())
        UiTestSupport.layout(root)
        assertEquals("resources", overlayKind)
        assertEquals(a.id, overlayAccount?.id)
        assertEquals("主账号", overlayAccount?.label)
        assertEquals("aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
            overlayAccount?.cloudflareAccountId)
    }

    @Test
    fun unsupportedMultiProfileBlocksDashboardFailClosed() {
        accounts.seed("主账号")
        multiProfile = false
        val activity = launch()
        val root = decor(activity)
        assertTrue(UiTestSupport.clickText(root, "主账号"))
        assertEquals(0, dashboardCreates)
        val dialog = UiTestSupport.dialogRoot()
        assertNotNull(UiTestSupport.findText(dialog, "设备 WebView 不支持账号隔离"))
        assertNotNull(UiTestSupport.findTextContaining(dialog, "已阻止打开控制台"))
        assertTrue(UiTestSupport.clickText(dialog, "知道了"))
        assertNotNull(UiTestSupport.findText(root, "主账号"))
    }

    @Test
    fun themeChangeRebuildsShellOnSettingsPage() {
        accounts.seed("主账号")
        val activity = launch()
        val root = decor(activity)
        UiTestSupport.findByTag(root, "nav-settings")?.performClick()
        UiTestSupport.layout(root)
        UiTestSupport.findByTag(root, "segment-2")?.performClick()
        UiTestSupport.layout(decor(activity))
        assertEquals(2, settings.settings().themeModeIndex)
        // Still on settings after the re-palette rebuild.
        assertNotNull(UiTestSupport.findText(decor(activity), "控制台地址"))
        UiTestSupport.findByTag(decor(activity), "nav-accounts")
            ?.performClick()
        UiTestSupport.layout(decor(activity))
        assertNotNull(UiTestSupport.findText(decor(activity), "主账号"))
    }

    private fun barFill(activity: MainActivity): Int {
        val bar = UiTestSupport.findByTag(decor(activity),
            MainActivity.TAG_BOTTOM_BAR)!!
        val bg = bar.background as GradientDrawable
        return bg.color!!.defaultColor
    }

    @Test
    fun bottomBarOpaqueAndFollowsInAppTheme() {
        accounts.seed("主账号")
        val activity = launch()
        // Light default: opaque light base.
        assertEquals(CfTheme.palette(false).navFill, barFill(activity))
        assertEquals(0xFF, Color.alpha(barFill(activity)))
        UiTestSupport.findByTag(decor(activity), "nav-settings")
            ?.performClick()
        UiTestSupport.layout(decor(activity))
        UiTestSupport.findByTag(decor(activity), "segment-2")
            ?.performClick()
        UiTestSupport.layout(decor(activity))
        // Dark: opaque dark base, not the light-grey capsule.
        assertEquals(CfTheme.palette(true).navFill, barFill(activity))
        assertEquals(0xFF, Color.alpha(barFill(activity)))
        assertTrue(Color.red(barFill(activity)) < 0x60)
        UiTestSupport.findByTag(decor(activity), "segment-1")
            ?.performClick()
        UiTestSupport.layout(decor(activity))
        assertEquals(CfTheme.palette(false).navFill, barFill(activity))
    }

    @Test
    fun systemNightToggleRebuildsShellInstantly() {
        accounts.seed("主账号")
        val activity = launch()
        assertEquals(CfTheme.palette(false).navFill, barFill(activity))
        // uiMode is in configChanges: the toggle arrives as
        // onConfigurationChanged, not a recreate. Follow-system
        // mode must re-palette the whole shell incl. the bar.
        val night = Configuration(activity.resources.configuration)
        night.uiMode = (night.uiMode and
            Configuration.UI_MODE_NIGHT_MASK.inv()) or
            Configuration.UI_MODE_NIGHT_YES
        activity.resources.updateConfiguration(night,
            activity.resources.displayMetrics)
        activity.onConfigurationChanged(night)
        UiTestSupport.layout(decor(activity))
        assertEquals(CfTheme.palette(true).navFill, barFill(activity))
        assertNotNull(UiTestSupport.findText(decor(activity), "主账号"))
    }

    @Test
    fun fatalStartupPageAndRetry() {
        MainActivity.dependenciesOverride = {
            throw CryptoUnavailableException(
                "原生加密（Android Keystore）不可用，无法安全读取/保存账号数据。" +
                    "已停止启动，不会用明文或内存模式假装保存。")
        }
        val activity = launch()
        var root = decor(activity)
        assertNotNull(UiTestSupport.findText(root, "无法安全启动"))
        assertNotNull(UiTestSupport.findTextContaining(root, "不会用明文或内存模式假装保存"))
        assertNull(UiTestSupport.findByTag(root, MainActivity.TAG_BOTTOM_BAR))

        // Retry with working wiring (setUp's override shape).
        setUp()
        accounts.seed("主账号")
        assertTrue(UiTestSupport.clickText(root, "重试"))
        root = decor(activity)
        UiTestSupport.layout(root)
        assertNotNull(UiTestSupport.findByTag(root, MainActivity.TAG_BOTTOM_BAR))
        assertNotNull(UiTestSupport.findText(root, "主账号"))
    }

    @Test
    fun bottomBarIconLabelCenteredAndContentClearsBar() {
        val activity = launch()
        val root = decor(activity)
        // Each tab: icon above label, both horizontally centered as a
        // group (v0.2.14 device bug: label hugged the left edge).
        for (tag in listOf("nav-accounts", "nav-import", "nav-settings")) {
            val item = UiTestSupport.findByTag(root, tag) as ViewGroup
            assertEquals(2, item.childCount)
            val icon = item.getChildAt(0)
            val label = item.getChildAt(1)
            val iconCenter = icon.left + icon.width / 2
            val labelCenter = label.left + label.width / 2
            assertTrue("$tag icon/label centers $iconCenter/$labelCenter",
                kotlin.math.abs(iconCenter - labelCenter) <= 2)
            assertTrue("$tag label below icon", label.top >= icon.bottom)
            assertTrue("$tag group centered in item",
                kotlin.math.abs(labelCenter - item.width / 2) <= 2)
        }
        // Settings content bottom padding clears the floating bar.
        UiTestSupport.findByTag(root, "nav-settings")?.performClick()
        UiTestSupport.layout(root)
        val bar = UiTestSupport.findByTag(root, MainActivity.TAG_BOTTOM_BAR)!!
        val barClearance = bar.height +
            (bar.layoutParams as FrameLayout.LayoutParams).bottomMargin
        val scroll = UiTestSupport.walk(root)
            .filterIsInstance<ScrollView>()
            .first { it.visibility == View.VISIBLE }
        val body = scroll.getChildAt(0)
        assertTrue("settings bottom padding ${body.paddingBottom} " +
            ">= bar clearance $barClearance",
            body.paddingBottom >= barClearance)
    }

    @Test
    fun statusBarInsetPushesPagesAndDashboardBelowTopBar() {
        accounts.seed("主账号")
        val activity = launch()
        val root = decor(activity)
        val statusH = 80
        val insets = WindowInsets.Builder()
            .setInsets(WindowInsets.Type.systemBars(),
                Insets.of(0, statusH, 0, 48))
            .build()
        root.dispatchApplyWindowInsets(insets)
        UiTestSupport.layout(root)
        // Accounts page title sits below the status bar.
        val title = UiTestSupport.findText(root, "账号")!!
        val loc = IntArray(2); title.getLocationOnScreen(loc)
        assertTrue("title top ${loc[1]} >= $statusH", loc[1] >= statusH)
        // Dashboard top bar likewise.
        assertTrue(UiTestSupport.clickText(root, "主账号"))
        UiTestSupport.layout(root)
        val dash = UiTestSupport.findByTag(root, "fake-dashboard")!!
        dash.getLocationOnScreen(loc)
        assertTrue("dashboard top ${loc[1]} >= $statusH", loc[1] >= statusH)
    }

    @Test
    fun backWalksTabsDashboardThenExitsOnlyAtAccountsRoot() {
        accounts.seed("主账号")
        val activity = launch()
        val root = decor(activity)
        // Settings tab -> back to accounts, not exit.
        UiTestSupport.findByTag(root, "nav-settings")?.performClick()
        UiTestSupport.layout(root)
        assertTrue(activity.handleBackPress())
        assertTrue(!activity.isFinishing)
        assertNotNull(UiTestSupport.findText(root, "主账号"))
        // Import tab -> back to accounts.
        UiTestSupport.findByTag(root, "nav-import")?.performClick()
        UiTestSupport.layout(root)
        assertTrue(activity.handleBackPress())
        assertTrue(!activity.isFinishing)
        // Dashboard (no WebView history) -> back to accounts.
        assertTrue(UiTestSupport.clickText(root, "主账号"))
        UiTestSupport.layout(root)
        assertNotNull(UiTestSupport.findByTag(root, "fake-dashboard"))
        assertTrue(activity.handleBackPress())
        assertTrue(!activity.isFinishing)
        assertNotNull(UiTestSupport.findText(root, "主账号"))
        // Accounts root: not consumed, caller exits.
        assertTrue(!activity.handleBackPress())
    }

    @Test
    fun dialogBackDismissesDialogFirst() {
        val activity = launch()
        val dialog = CfDialogs.show(activity, CfTheme.palette(false),
            "CF Multi", TextView(activity).apply { text = "关于" },
            listOf(CfDialogs.Action("关闭", primary = true) { it.dismiss() }))
        assertTrue(dialog.isShowing)
        @Suppress("DEPRECATION")
        dialog.onBackPressed()
        assertTrue(!dialog.isShowing)
        assertTrue(!activity.isFinishing)
    }
}
