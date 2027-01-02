package io.github.cfmulti.cf_multi.ui

import android.app.Activity
import android.view.View
import android.widget.EditText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Every settings row from lib/pages/settings_page.dart, tapped for real.
 *  Not run locally (no Kotlin/Android toolchain); CI runs Robolectric. */
@RunWith(RobolectricTestRunner::class)
class UiSettingsTest {

    private lateinit var activity: Activity
    private lateinit var gateway: FakeSettingsGateway
    private lateinit var page: SettingsPage
    private var themeChanges = mutableListOf<Int>()
    private var clearCacheCalls = 0
    private var clearCacheError: Exception? = null
    private var wireClearCache = true

    @Before
    fun setUp() {
        activity = UiTestSupport.activity()
        gateway = FakeSettingsGateway()
        themeChanges = mutableListOf()
        clearCacheCalls = 0
        clearCacheError = null
        wireClearCache = true
        rebuild()
    }

    private fun rebuild() {
        page = SettingsPage(activity, gateway,
            paletteProvider = { CfTheme.palette(false) },
            onThemeModeChanged = { themeChanges.add(it) },
            onClearCache = if (wireClearCache) {
                {
                    clearCacheError?.let { throw it }
                    clearCacheCalls++
                }
            } else null,
            version = "0.2.0")
        activity.setContentView(page)
        UiTestSupport.layout(page)
    }

    private fun decor(): View = activity.window.decorView

    private fun dialogField(): EditText =
        UiTestSupport.walk(UiTestSupport.dialogRoot())
            .filterIsInstance<EditText>().single()

    @Test
    fun everyRowFromSettingsPageDartIsPresent() {
        val expected = listOf(
            "设置", "控制台", "控制台地址", "https://dash.cloudflare.com/",
            "User-Agent 覆盖", "使用 WebView 默认值",
            "外观", "主题", "跟随系统", "浅色", "深色",
            "存储", "清除网页缓存",
            "只清缓存，不影响各账号登录状态 · 共享静态缓存 0 B",
            "安全说明", "账号隔离与凭据说明",
            "关于", "CF Multi", "Cloudflare 多账号隔离控制台", "版本 0.2.0",
            "说明", "非 Cloudflare 官方应用，与 Cloudflare, Inc. 无关联",
        )
        expected.forEach {
            assertNotNull(it, UiTestSupport.findText(page, it))
        }
        // 安全说明默认收起：全文不在首屏，点开才出现（原文保留）。
        assertNull(UiTestSupport.findTextContaining(
            page, "每个账号的 Cookie 与网页存储互相隔离"))
        val toggle = UiTestSupport.findByTag(
            page, SettingsPage.TAG_SECURITY_TOGGLE)
        assertNotNull(toggle)
        assertTrue(toggle!!.performClick())
        UiTestSupport.layout(page)
        assertNotNull(UiTestSupport.findText(page,
            "每个账号的 Cookie 与网页存储互相隔离，切换账号不会串号。"))
        assertNotNull(UiTestSupport.findText(page,
            "列表里的邮箱提示仅用于识别账号，本应用不保存 Cloudflare 密码。"))
        assertNotNull(UiTestSupport.findTextContaining(page, "API Token 只在内存中"))
        assertNotNull(UiTestSupport.findTextContaining(page, "导入的 Cookie 等同于登录凭据"))
    }

    @Test
    fun templateAndMcpHaveOwnSections() {
        var templateOpens = 0
        var mcpOpens = 0
        val wired = SettingsPage(activity, gateway,
            paletteProvider = { CfTheme.palette(false) },
            onOpenTemplate = { templateOpens++ },
            onOpenMcp = { mcpOpens++ },
            version = "0.2.0")
        activity.setContentView(wired)
        UiTestSupport.layout(wired)
        // 各自独立的节标题 + 行，不再与主题/彼此混排。
        listOf("模板", "界面模板", "MCP 中继", "MCP 多账号中继")
            .forEach {
                assertNotNull(it, UiTestSupport.findText(wired, it))
            }
        assertTrue(UiTestSupport.clickText(wired, "界面模板"))
        assertEquals(1, templateOpens)
        assertTrue(UiTestSupport.clickText(wired, "MCP 多账号中继"))
        assertEquals(1, mcpOpens)
    }

    @Test
    fun dashboardUrlValidationAndSave() {
        assertTrue(UiTestSupport.clickText(page, "控制台地址"))
        val field = dialogField()
        assertEquals("https://dash.cloudflare.com/", field.text.toString())

        field.setText("https://evil.example.com/")
        assertTrue(UiTestSupport.clickText(
            UiTestSupport.dialogRoot(), "保存"))
        assertNotNull(UiTestSupport.findText(
            UiTestSupport.dialogRoot(),
            "只允许 https 的 cloudflare.com 域名地址"))
        assertTrue(UiTestSupport.latestDialog()!!.isShowing)
        assertEquals("https://dash.cloudflare.com/",
            gateway.settings().dashboardUrl)

        field.setText("   ")
        assertTrue(UiTestSupport.clickText(
            UiTestSupport.dialogRoot(), "保存"))
        assertNotNull(UiTestSupport.findText(
            UiTestSupport.dialogRoot(), "地址不能为空"))

        field.setText("https://dash.cloudflare.com/team")
        assertTrue(UiTestSupport.clickText(
            UiTestSupport.dialogRoot(), "保存"))
        assertEquals("https://dash.cloudflare.com/team",
            gateway.settings().dashboardUrl)
        assertNotNull(UiTestSupport.findText(
            page, "https://dash.cloudflare.com/team"))
    }

    @Test
    fun userAgentOverrideSaveAndClear() {
        assertTrue(UiTestSupport.clickText(page, "User-Agent 覆盖"))
        assertNotNull(UiTestSupport.findTextContaining(
            UiTestSupport.dialogRoot(), "修改后需重新打开账号页面生效"))
        dialogField().setText("  MyUA/1.0  ")
        assertTrue(UiTestSupport.clickText(
            UiTestSupport.dialogRoot(), "保存"))
        assertEquals("MyUA/1.0", gateway.settings().userAgentOverride)
        assertNotNull(UiTestSupport.findText(page, "MyUA/1.0"))

        // Empty is allowed: back to WebView default.
        assertTrue(UiTestSupport.clickText(page, "User-Agent 覆盖"))
        dialogField().setText("")
        assertTrue(UiTestSupport.clickText(
            UiTestSupport.dialogRoot(), "保存"))
        assertEquals("", gateway.settings().userAgentOverride)
        assertNotNull(UiTestSupport.findText(page, "使用 WebView 默认值"))
    }

    @Test
    fun themeSegmentedWritesSettingsStoreAndNotifies() {
        UiTestSupport.findByTag(page, "segment-2")?.performClick()
        assertEquals(2, gateway.settings().themeModeIndex)
        assertEquals(listOf(2), themeChanges)

        UiTestSupport.findByTag(page, "segment-1")?.performClick()
        assertEquals(1, gateway.settings().themeModeIndex)
        assertEquals(listOf(2, 1), themeChanges)

        UiTestSupport.findByTag(page, "segment-0")?.performClick()
        assertEquals(0, gateway.settings().themeModeIndex)
        assertEquals(listOf(2, 1, 0), themeChanges)
    }

    @Test
    fun themeSaveFailureSurfacesCopy() {
        gateway.failNext = IllegalStateException("disk full")
        UiTestSupport.findByTag(page, "segment-2")?.performClick()
        assertEquals(0, gateway.settings().themeModeIndex)
        assertTrue(themeChanges.isEmpty())
        assertNotNull(UiTestSupport.findTextContaining(decor(), "主题保存失败"))
    }

    @Test
    fun clearCacheCancelThenConfirm() {
        assertTrue(UiTestSupport.clickText(page, "清除网页缓存"))
        assertNotNull(UiTestSupport.findTextContaining(
            UiTestSupport.dialogRoot(),
            "共享的只是 JS/CSS/图片/字体等静态资源"))
        assertNotNull(UiTestSupport.findTextContaining(
            UiTestSupport.dialogRoot(), "不含 Cookie 等登录数据"))
        assertTrue(UiTestSupport.clickText(
            UiTestSupport.dialogRoot(), "取消"))
        assertEquals(0, clearCacheCalls)

        assertTrue(UiTestSupport.clickText(page, "清除网页缓存"))
        assertTrue(UiTestSupport.clickText(
            UiTestSupport.dialogRoot(), "清除"))
        assertEquals(1, clearCacheCalls)
        assertNotNull(UiTestSupport.findText(decor(), "网页缓存已清除"))
    }

    @Test
    fun clearCacheFailureAndUnwiredCopy() {
        clearCacheError = IllegalStateException("webview gone")
        assertTrue(UiTestSupport.clickText(page, "清除网页缓存"))
        assertTrue(UiTestSupport.clickText(
            UiTestSupport.dialogRoot(), "清除"))
        assertNotNull(UiTestSupport.findTextContaining(
            decor(), "缓存清理失败"))

        wireClearCache = false
        rebuild()
        assertTrue(UiTestSupport.clickText(page, "清除网页缓存"))
        assertTrue(UiTestSupport.clickText(
            UiTestSupport.dialogRoot(), "清除"))
        assertNotNull(UiTestSupport.findText(
            decor(), "缓存清理尚未接入原生层，未执行"))
    }

    @Test
    fun sensitiveNavSectionTogglePatternsAndSkeleton() {
        // Default ON, limitation copy visible, page-layer skeleton
        // disabled and honestly labelled.
        assertNotNull(UiTestSupport.findText(page, "敏感操作二次确认"))
        assertNotNull(UiTestSupport.findText(page, "敏感区域二次确认"))
        assertNotNull(UiTestSupport.findTextContaining(page,
            "页内点击切换（pushState）和页内按钮（如删除）不会触发拦截"))
        assertNotNull(UiTestSupport.findTextContaining(page,
            "评估中未启用：不会向控制台页面注入脚本，开关不可用"))
        assertTrue(gateway.settings().sensitiveNavConfirmEnabled)
        assertEquals(null, gateway.settings().sensitiveNavPatterns)

        // Toggle off persists through the gateway.
        val toggleRow = UiTestSupport.findByTag(
            page, SettingsPage.TAG_SENSITIVE_TOGGLE)
        assertNotNull(toggleRow)
        val toggle = UiTestSupport.walk(toggleRow!!)
            .filterIsInstance<CfSwitch>().single()
        assertTrue(toggle.isChecked)
        assertTrue(toggle.performClick())
        assertEquals(false,
            gateway.settings().sensitiveNavConfirmEnabled)
        UiTestSupport.layout(page)

        // Pattern list shows defaults; deleting one customizes.
        assertTrue(UiTestSupport.clickText(page, "敏感路径规则"))
        var dialog = UiTestSupport.dialogRoot()
        assertNotNull(UiTestSupport.findText(
            dialog, "/profile/api-tokens/**"))
        val delete = UiTestSupport.findByDescription(
            dialog, "删除规则 /profile/api-tokens/**")
        assertNotNull(delete)
        assertTrue(delete!!.performClick())
        dialog = UiTestSupport.dialogRoot()
        assertEquals(null, UiTestSupport.findText(
            dialog, "/profile/api-tokens/**"))
        assertTrue(gateway.settings().sensitiveNavPatterns != null)
        assertTrue(gateway.settings().effectiveSensitiveNavPatterns
            .none { it == "/profile/api-tokens/**" })

        // Reset restores defaults (null = never customized).
        assertTrue(UiTestSupport.clickText(dialog, "恢复默认"))
        dialog = UiTestSupport.dialogRoot()
        assertNotNull(UiTestSupport.findText(
            dialog, "/profile/api-tokens/**"))
        assertEquals(null, gateway.settings().sensitiveNavPatterns)
        assertTrue(UiTestSupport.clickText(dialog, "关闭"))

        // Page-layer row explains; its switch is disabled/off.
        val skeletonRow = UiTestSupport.findByTag(
            page, SettingsPage.TAG_SENSITIVE_PAGE_LAYER)
        assertNotNull(skeletonRow)
        val skeletonSwitch = UiTestSupport.walk(skeletonRow!!)
            .filterIsInstance<CfSwitch>().single()
        assertEquals(false, skeletonSwitch.isChecked)
        assertEquals(false, skeletonSwitch.isEnabled)
        assertTrue(UiTestSupport.clickText(
            page, "页面层注入确认（评估中）"))
        assertNotNull(UiTestSupport.findTextContaining(
            UiTestSupport.dialogRoot(), "评估中未启用"))
        assertTrue(UiTestSupport.clickText(
            UiTestSupport.dialogRoot(), "知道了"))
        assertEquals(false,
            gateway.settings().sensitivePageLayerInjectionEnabled)
    }

    @Test
    fun aboutDialogShowsLegalese() {
        assertTrue(UiTestSupport.clickText(page, "说明"))
        val dialog = UiTestSupport.dialogRoot()
        assertNotNull(UiTestSupport.findText(dialog, "CF Multi"))
        assertNotNull(UiTestSupport.findText(dialog, "0.2.0"))
        assertNotNull(UiTestSupport.findText(dialog,
            "非 Cloudflare 官方应用。Cloudflare 为 Cloudflare, Inc. 的商标。"))
        assertTrue(UiTestSupport.clickText(dialog, "关闭"))
    }
}
