package io.github.cfmulti.cf_multi.ui

import android.app.Activity
import android.view.View
import android.widget.EditText
import io.github.cfmulti.cf_multi.core.Account
import io.github.cfmulti.cf_multi.core.InMemoryKvStore
import io.github.cfmulti.cf_multi.core.ResourcesStore
import io.github.cfmulti.cf_multi.ui.template.BUILTIN_TEMPLATE_ID
import io.github.cfmulti.cf_multi.ui.template.RawResponse
import io.github.cfmulti.cf_multi.ui.template.TemplateCandidate
import io.github.cfmulti.cf_multi.ui.template.TemplateFetchResult
import io.github.cfmulti.cf_multi.ui.template.TemplateFetcher
import io.github.cfmulti.cf_multi.ui.template.TemplateManager
import io.github.cfmulti.cf_multi.ui.template.TemplateSettingsPage
import io.github.cfmulti.cf_multi.ui.template.TemplateStore
import io.github.cfmulti.cf_multi.ui.template.TemplateTransport
import io.github.cfmulti.cf_multi.ui.template.TemplateWebViewFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.shadows.ShadowLooper

/**
 * Host-wiring coverage for the template system: settings overlay
 * (status / paste / fetch / preview report / hash-bound enable /
 * rollback, redacted errors, host-only source), the resources-page
 * template card above the always-present built-in dashboard with
 * 使用内置 escape hatch, the settings 外观 row, and the isolated
 * WebView hard settings. Fetch uses a fake transport — no network.
 */
@RunWith(RobolectricTestRunner::class)
class TemplateHostTest {

    private fun manager(): TemplateManager =
        TemplateManager(TemplateStore(InMemoryKvStore()))

    private fun candidate(html: String): TemplateCandidate {
        val result = TemplateFetcher.validateBody(
            html.toByteArray(Charsets.UTF_8), null,
        )
        assertTrue(result is TemplateFetchResult.Ok)
        return (result as TemplateFetchResult.Ok).candidate
    }

    private fun waitFor(what: String, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 5_000
        while (System.currentTimeMillis() < deadline) {
            ShadowLooper.idleMainLooper()
            if (condition()) return
            Thread.sleep(20)
        }
        fail("timed out waiting for: $what")
    }

    private fun texts(root: View): String =
        UiTestSupport.texts(root).joinToString("\n")

    private fun settingsPage(
        activity: Activity,
        manager: TemplateManager,
        transport: TemplateTransport? = null,
    ): TemplateSettingsPage {
        val page = TemplateSettingsPage(
            activity = activity,
            manager = manager,
            paletteProvider = { CfTheme.palette(false) },
            transportFactory = {
                transport ?: TemplateTransport {
                    RawResponse(404, "text/html", null, ByteArray(0))
                }
            },
            onBack = {},
        )
        activity.setContentView(page)
        UiTestSupport.layout(page)
        return page
    }

    private fun setInput(page: View, description: String, value: String) {
        val input = UiTestSupport.findByDescription(page, description)
            as? EditText
        assertNotNull("input $description", input)
        input!!.setText(value)
    }

    @Test
    fun pastePreviewReportEnableAndRollback() {
        val activity = UiTestSupport.activity()
        val manager = manager()
        val page = settingsPage(activity, manager)
        try {
            assertTrue(texts(page).contains("内置模板使用中"))
            assertTrue(texts(page).contains("界面模板"))

            setInput(
                page, "粘贴模板 HTML",
                "<script>alert(1)</script>" +
                    "<div>{{note}} {{token}}</div>",
            )
            assertTrue(UiTestSupport.clickText(page, "导入并预览"))
            waitFor("preview report") {
                texts(page).contains("净化报告")
            }
            UiTestSupport.layout(page)
            val shown = texts(page)
            // Script stripped + unknown {{token}} reported, preview
            // WebView present, nothing enabled yet.
            assertTrue(shown.contains("script"))
            assertTrue(shown.contains("token"))
            assertTrue(shown.contains("本地粘贴"))
            assertNotNull(
                UiTestSupport.findByTag(
                    page, TemplateSettingsPage.TAG_PREVIEW_WEBVIEW,
                ),
            )
            assertEquals(
                BUILTIN_TEMPLATE_ID, manager.state().enabledId,
            )

            assertTrue(UiTestSupport.clickText(page, "启用此模板"))
            ShadowLooper.idleMainLooper()
            UiTestSupport.layout(page)
            assertTrue(texts(page).contains("自定义模板已启用"))
            assertTrue(
                manager.state().enabledId != BUILTIN_TEMPLATE_ID,
            )
            assertNotNull(manager.state().custom)

            assertTrue(UiTestSupport.clickText(page, "使用内置模板"))
            ShadowLooper.idleMainLooper()
            UiTestSupport.layout(page)
            assertTrue(texts(page).contains("内置模板使用中"))
            assertEquals(
                BUILTIN_TEMPLATE_ID, manager.state().enabledId,
            )
            // Custom template kept stored, disabled.
            assertNotNull(manager.state().custom)
        } finally {
            page.destroy()
        }
    }

    @Test
    fun fetchShowsHostOnlyAndPinMismatchIsRedacted() {
        val activity = UiTestSupport.activity()
        val manager = manager()
        val html = "<div>{{note}}</div>"
        val transport = TemplateTransport {
            RawResponse(
                200, "text/html", null,
                html.toByteArray(Charsets.UTF_8),
            )
        }
        val page = settingsPage(activity, manager, transport)
        try {
            setInput(
                page, "模板地址",
                "https://themes.example.com/t.html?token=secret123",
            )
            setInput(page, "SHA-256 固定值", "0".repeat(64))
            assertTrue(UiTestSupport.clickText(page, "拉取并预览"))
            waitFor("pin mismatch error") {
                texts(page).contains("SHA-256 与固定值不一致")
            }
            assertFalse(
                "url query never shown",
                texts(page).contains("secret123"),
            )
            assertEquals(
                BUILTIN_TEMPLATE_ID, manager.state().enabledId,
            )
            assertNull(manager.stagedCandidate())

            // Correct pin: preview stages, source shows host only.
            val sha = TemplateFetcher.sha256Hex(
                html.toByteArray(Charsets.UTF_8),
            )
            setInput(page, "SHA-256 固定值", sha)
            assertTrue(UiTestSupport.clickText(page, "拉取并预览"))
            waitFor("fetch preview") {
                texts(page).contains("themes.example.com")
            }
            UiTestSupport.layout(page)
            val shown = texts(page)
            assertTrue(shown.contains("已固定哈希"))
            assertTrue(shown.contains(sha.take(12)))
            assertFalse(shown.contains("secret123"))
            assertFalse(shown.contains("/t.html"))
            assertEquals(
                BUILTIN_TEMPLATE_ID, manager.state().enabledId,
            )

            assertTrue(UiTestSupport.clickText(page, "启用此模板"))
            ShadowLooper.idleMainLooper()
            assertTrue(
                manager.state().enabledId != BUILTIN_TEMPLATE_ID,
            )
        } finally {
            page.destroy()
        }
    }

    @Test
    fun discardStagedLeavesEnabledUntouched() {
        val activity = UiTestSupport.activity()
        val manager = manager()
        val page = settingsPage(activity, manager)
        try {
            setInput(page, "粘贴模板 HTML", "<div>{{note}}</div>")
            assertTrue(UiTestSupport.clickText(page, "导入并预览"))
            waitFor("preview") { texts(page).contains("启用此模板") }
            assertTrue(UiTestSupport.clickText(page, "丢弃此模板"))
            ShadowLooper.idleMainLooper()
            UiTestSupport.layout(page)
            assertNull(manager.stagedCandidate())
            assertFalse(texts(page).contains("启用此模板"))
            assertEquals(
                BUILTIN_TEMPLATE_ID, manager.state().enabledId,
            )
        } finally {
            page.destroy()
        }
    }

    @Test
    fun resourcesCardAboveDashboardWithBuiltinEscape() {
        val activity = UiTestSupport.activity()
        val manager = manager()
        manager.stage(candidate("<div>{{note}} {{email}}</div>"))
        assertTrue(manager.enableStaged())

        val acct = Account(
            id = "a", label = "label-a", note = "主账号备注",
            email = "a@example.com",
            cloudflareAccountId = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
            createdAtMillis = 1, updatedAtMillis = 1,
        )
        val page = ResourcesPage(
            activity = activity, account = acct,
            store = ResourcesStore(InMemoryKvStore()),
            paletteProvider = { CfTheme.palette(false) },
            accountsProvider = { listOf(acct) },
            accountProvider = { acct },
            templateManager = manager,
        )
        activity.setContentView(page)
        UiTestSupport.layout(page)
        try {
            val shown = texts(page)
            assertTrue(shown.contains("主题模板"))
            assertTrue(shown.contains("使用内置"))
            // Built-in dashboard always present below the card.
            assertTrue(shown.contains("额度与用量"))
            assertNotNull(
                UiTestSupport.findByTag(
                    page, ResourcesPage.TAG_TEMPLATE_WEBVIEW,
                ),
            )

            assertTrue(UiTestSupport.clickText(page, "使用内置"))
            ShadowLooper.idleMainLooper()
            UiTestSupport.layout(page)
            assertFalse(texts(page).contains("主题模板"))
            assertTrue(texts(page).contains("额度与用量"))
            assertEquals(
                BUILTIN_TEMPLATE_ID, manager.state().enabledId,
            )
        } finally {
            page.destroy()
        }
    }

    @Test
    fun resourcesWithoutManagerHasNoTemplateCard() {
        val activity = UiTestSupport.activity()
        val acct = Account(
            id = "a", label = "label-a",
            createdAtMillis = 1, updatedAtMillis = 1,
        )
        val page = ResourcesPage(
            activity = activity, account = acct,
            store = ResourcesStore(InMemoryKvStore()),
            paletteProvider = { CfTheme.palette(false) },
        )
        activity.setContentView(page)
        UiTestSupport.layout(page)
        try {
            assertFalse(texts(page).contains("主题模板"))
            assertTrue(texts(page).contains("额度与用量"))
            assertNull(
                UiTestSupport.findByTag(
                    page, ResourcesPage.TAG_TEMPLATE_WEBVIEW,
                ),
            )
        } finally {
            page.destroy()
        }
    }

    @Test
    fun settingsAppearanceRowOpensTemplate() {
        val activity = UiTestSupport.activity()
        var opened = false
        val page = SettingsPage(
            activity = activity,
            gateway = FakeSettingsGateway(),
            paletteProvider = { CfTheme.palette(false) },
            onOpenTemplate = { opened = true },
            templateSummaryProvider = { "自定义模板已启用 · custom-x" },
        )
        activity.setContentView(page)
        UiTestSupport.layout(page)
        assertTrue(texts(page).contains("外观"))
        assertTrue(texts(page).contains("界面模板"))
        assertTrue(texts(page).contains("自定义模板已启用 · custom-x"))
        assertTrue(UiTestSupport.clickText(page, "界面模板"))
        assertTrue(opened)
    }

    @Test
    fun webViewHardSettingsAndDataImageGate() {
        val activity = UiTestSupport.activity()
        val webView = TemplateWebViewFactory.create(activity)
        try {
            val s = webView.settings
            assertFalse(s.javaScriptEnabled)
            assertFalse(s.allowFileAccess)
            assertFalse(s.allowContentAccess)
            assertFalse(s.domStorageEnabled)
            assertTrue(s.blockNetworkLoads)
            assertTrue(s.blockNetworkImage)
        } finally {
            TemplateWebViewFactory.destroy(webView)
        }
        assertTrue(
            TemplateWebViewFactory.isAllowedDataImage(
                "data:image/png;base64,iVBORw0KGgo=",
            ),
        )
        assertFalse(
            TemplateWebViewFactory.isAllowedDataImage(
                "data:image/svg+xml;base64,PHN2Zz4=",
            ),
        )
        assertFalse(
            TemplateWebViewFactory.isAllowedDataImage(
                "https://example.com/x.png",
            ),
        )
        assertFalse(
            TemplateWebViewFactory.isAllowedDataImage(
                "data:text/html;base64,PHNjcmlwdD4=",
            ),
        )
    }

    @Test
    fun redactionAndSourceHostUnits() {
        assertEquals(
            "themes.example.com",
            TemplateSettingsPage.sourceHost(
                "https://user@themes.example.com:8443/t.html?q=1",
            ),
        )
        assertEquals(
            "本地粘贴", TemplateSettingsPage.sourceHost(null),
        )
        val http = TemplateSettingsPage.redactFetchError("HTTP 404")
        assertTrue(http.contains("404"))
        val generic = TemplateSettingsPage.redactFetchError(
            "fetch failed: UnknownHostException themes.example.com?q=1",
        )
        assertFalse(generic.contains("themes.example.com"))
        assertFalse(generic.contains("q=1"))
        val ct = TemplateSettingsPage.redactFetchError(
            "content-type text/html; x=secret not allowed",
        )
        assertFalse(ct.contains("secret"))
    }
}
