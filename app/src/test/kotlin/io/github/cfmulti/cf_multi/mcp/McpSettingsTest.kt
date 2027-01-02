package io.github.cfmulti.cf_multi.mcp

import android.app.Activity
import android.view.View
import android.widget.EditText
import io.github.cfmulti.cf_multi.core.InMemoryKvStore
import io.github.cfmulti.cf_multi.core.MiniJson
import io.github.cfmulti.cf_multi.ui.CfSwitch
import io.github.cfmulti.cf_multi.ui.CfTheme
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

/**
 * MCP relay settings page + its pure logic. Storage runs over
 * [InMemoryKvStore] here; on device the same `mcp.v1` payload sits
 * inside EncryptedFileKvStore (coordinator wiring), so the relay key
 * is ciphertext at rest even though this fake holds it verbatim.
 */
@RunWith(RobolectricTestRunner::class)
class McpSettingsTest {

    private class FakeAuditLog(
        var seed: List<McpAuditEntryUi> = emptyList(),
    ) : McpAuditLogGateway {
        val pruneCalls = mutableListOf<Int>()
        override fun entries(): List<McpAuditEntryUi> = seed
        override fun prune(retentionDays: Int) {
            pruneCalls.add(retentionDays)
        }
    }

    private class FakeFingerprint(var result: Boolean) :
        McpFingerprintConfirm {
        var calls = 0
        override fun confirm(activity: Activity, title: String,
                             subtitle: String,
                             onResult: (Boolean) -> Unit) {
            calls++
            onResult(result)
        }
    }

    private lateinit var activity: Activity
    private lateinit var kv: InMemoryKvStore
    private lateinit var store: McpSettingsStore
    private lateinit var page: McpSettingsPage
    private var auditLog: FakeAuditLog? = null
    private var fingerprint: FakeFingerprint? = FakeFingerprint(true)
    private var enabledChanges = mutableListOf<Boolean>()
    private var pastedKeys = mutableListOf<String>()
    private var retentionChanges = mutableListOf<Int>()
    private var exported = mutableListOf<String>()

    private val localKey = "cd".repeat(32)
    private val mainKey = "ab".repeat(32)

    @Before
    fun setUp() {
        activity = UiTestSupport.activity()
        kv = InMemoryKvStore()
        auditLog = null
        fingerprint = FakeFingerprint(true)
        enabledChanges = mutableListOf()
        pastedKeys = mutableListOf()
        retentionChanges = mutableListOf()
        exported = mutableListOf()
        rebuild()
    }

    private fun rebuild() {
        store = McpSettingsStore(kv)
        page = McpSettingsPage(
            activity, store,
            paletteProvider = { CfTheme.palette(false) },
            pairingProvider = {
                McpPairingInfoUi(localPublicKey = localKey)
            },
            auditLog = auditLog,
            fingerprintConfirm = fingerprint,
            onEnabledChanged = { enabledChanges.add(it) },
            onMainPublicKeyPasted = { pastedKeys.add(it) },
            onAuditRetentionChanged = { retentionChanges.add(it) },
            onExportAuditLog = { exported.add(it) },
        )
        activity.setContentView(page)
        UiTestSupport.layout(page)
    }

    private fun decor(): View = activity.window.decorView

    private fun dialogField(): EditText =
        UiTestSupport.walk(UiTestSupport.dialogRoot())
            .filterIsInstance<EditText>().single()

    private fun saveDialog() {
        assertTrue(UiTestSupport.clickText(
            UiTestSupport.dialogRoot(), "保存"))
    }

    private fun enabledSwitch(): CfSwitch =
        UiTestSupport.findByTag(page, McpSettingsPage.TAG_ENABLED_SWITCH)
            as CfSwitch

    @Test
    fun defaultOffAndEverySectionPresent() {
        val expected = listOf(
            "MCP 中继", "启用 MCP 中继", "连接状态", "已关闭",
            "中继地址", "中继密钥", "端到端配对", "本机公钥", "本机指纹",
            "主号公钥", "主号指纹", "未配对", "高危操作清单", "添加规则",
            "审计日志", "保留时长", "30 天，过期自动清理", "导出审计日志",
            "安全说明", "中继与加密说明",
        )
        expected.forEach {
            assertNotNull(it, UiTestSupport.findText(page, it))
        }
        // Local fingerprint is computed from the provider's public key.
        assertNotNull(UiTestSupport.findText(page,
            McpKeyFingerprint.ofEncodedKey(localKey)!!))
        assertFalse(enabledSwitch().isChecked)
        assertFalse(store.settings.enabled)
        // Loading defaults must not persist anything.
        assertNull(kv.read(McpSettingsStore.MCP_KEY))
        // 安全说明默认收起，点开才展开全文。
        assertNull(UiTestSupport.findTextContaining(
            page, "请求与结果端到端加密"))
        val toggle = UiTestSupport.findByTag(
            page, McpSettingsPage.TAG_SECURITY_TOGGLE)
        assertNotNull(toggle)
        assertTrue(toggle!!.performClick())
        UiTestSupport.layout(page)
        assertNotNull(UiTestSupport.findTextContaining(
            page, "请求与结果端到端加密"))
        assertNotNull(UiTestSupport.findTextContaining(
            page, "各账号 Token 只在本机使用"))
    }

    @Test
    fun enableBlockedUntilConfigured() {
        assertTrue(enabledSwitch().performClick())
        assertFalse(store.settings.enabled)
        assertFalse(enabledSwitch().isChecked)
        assertTrue(enabledChanges.isEmpty())
        assertNotNull(UiTestSupport.findTextContaining(decor(), "还缺少"))
        assertNotNull(UiTestSupport.findTextContaining(decor(), "中继地址"))
    }

    @Test
    fun relayUrlValidationAndPersist() {
        assertTrue(UiTestSupport.clickText(page, "中继地址"))
        dialogField().setText("http://relay.example.com/mcp")
        saveDialog()
        assertNotNull(UiTestSupport.findText(
            UiTestSupport.dialogRoot(),
            "只允许 https / wss 地址，且不能带账号密码"))
        assertTrue(UiTestSupport.latestDialog()!!.isShowing)
        assertEquals("", store.settings.relayUrl)

        dialogField().setText("https://user:pass@relay.example.com/")
        saveDialog()
        assertEquals("", store.settings.relayUrl)

        dialogField().setText("wss://relay.example.com/mcp")
        saveDialog()
        assertEquals("wss://relay.example.com/mcp",
            store.settings.relayUrl)
        assertNotNull(UiTestSupport.findText(
            page, "wss://relay.example.com/mcp"))
        val raw = kv.read(McpSettingsStore.MCP_KEY)!!
        assertTrue(raw.contains("wss://relay.example.com/mcp"))
    }

    @Test
    fun relayKeyMaskedPersistedAndKeptOnEmptyEdit() {
        assertTrue(UiTestSupport.clickText(page, "中继密钥"))
        dialogField().setText("short")
        saveDialog()
        assertNotNull(UiTestSupport.findText(
            UiTestSupport.dialogRoot(), "密钥至少 8 位且不能包含空格"))

        dialogField().setText("relay-secret-123")
        saveDialog()
        assertEquals("relay-secret-123", store.settings.relayKey)
        // Masked everywhere on the page; only the KV payload holds it.
        assertTrue(UiTestSupport.texts(page)
            .none { it.contains("relay-secret-123") })
        assertNotNull(UiTestSupport.findText(
            page, "已设置（加密保存，不显示明文）"))
        assertTrue(kv.read(McpSettingsStore.MCP_KEY)!!
            .contains("relay-secret-123"))

        // Reopening shows an empty field; saving empty keeps the key.
        assertTrue(UiTestSupport.clickText(page, "中继密钥"))
        assertEquals("", dialogField().text.toString())
        saveDialog()
        assertEquals("relay-secret-123", store.settings.relayKey)
    }

    @Test
    fun pasteMainPublicKeyShowsFingerprintThenEnable() {
        kv.write(McpSettingsStore.MCP_KEY, MiniJson.stringify(
            McpSettings(
                relayUrl = "https://relay.example.com/mcp",
                relayKey = "relay-secret-123",
            ).toJson()))
        rebuild()

        assertTrue(UiTestSupport.clickText(page, "主号公钥"))
        dialogField().setText("not a key!!")
        saveDialog()
        assertNotNull(UiTestSupport.findText(
            UiTestSupport.dialogRoot(),
            "公钥格式不正确（应为 base64 或 hex）"))
        assertEquals("", store.settings.mainPublicKey)

        // Whitespace-wrapped paste is normalized.
        dialogField().setText(mainKey.chunked(16).joinToString("\n"))
        saveDialog()
        assertEquals(mainKey, store.settings.mainPublicKey)
        assertEquals(listOf(mainKey), pastedKeys)
        assertNotNull(UiTestSupport.findText(page,
            McpKeyFingerprint.ofEncodedKey(mainKey)!!))

        assertTrue(enabledSwitch().performClick())
        assertTrue(store.settings.enabled)
        assertTrue(enabledSwitch().isChecked)
        assertEquals(listOf(true), enabledChanges)
        // No live relay wired in the test: derived state is 未连接.
        val chip = UiTestSupport.findByTag(
            page, McpSettingsPage.TAG_CONNECTION_STATE)!!
        assertTrue(UiTestSupport.texts(chip).contains("未连接"))
    }

    @Test
    fun highRiskListAddDeleteAndMatcher() {
        // Built-in floor + defaults + glob semantics.
        val patterns = McpSettings.DEFAULT_HIGH_RISK_PATTERNS
        assertTrue(McpHighRiskMatcher.isHighRisk(
            emptyList(), "execute", "DELETE", "/anything"))
        assertTrue(McpHighRiskMatcher.isHighRisk(
            patterns, "execute", "POST", "/zones/z1/purge_cache"))
        assertTrue(McpHighRiskMatcher.isHighRisk(
            patterns, "execute", "put",
            "/zones/z1/dns_records/r1?x=1"))
        assertFalse(McpHighRiskMatcher.isHighRisk(
            patterns, "execute", "GET", "/zones/z1/dns_records"))
        assertFalse(McpHighRiskMatcher.isHighRisk(
            patterns, "search", "", ""))
        assertTrue(McpHighRiskMatcher.isHighRisk(
            patterns, "execute", "", ""))
        assertTrue(McpHighRiskMatcher.matches(
            "/accounts/*/tokens", "GET", "/accounts/a1/tokens"))

        assertTrue(UiTestSupport.clickText(page, "添加规则"))
        dialogField().setText("POST  /zones/*/firewall/rules")
        saveDialog()
        assertTrue(store.settings.highRiskPatterns
            .contains("POST /zones/*/firewall/rules"))
        assertNotNull(UiTestSupport.findText(
            page, "POST /zones/*/firewall/rules"))

        // Duplicate (case-insensitive) is refused inline.
        assertTrue(UiTestSupport.clickText(page, "添加规则"))
        dialogField().setText("post /zones/*/firewall/rules")
        saveDialog()
        assertNotNull(UiTestSupport.findText(
            UiTestSupport.dialogRoot(), "该规则已存在"))
        assertTrue(UiTestSupport.clickText(
            UiTestSupport.dialogRoot(), "取消"))

        val delete = UiTestSupport.findByDescription(
            page, "删除规则 POST /zones/*/firewall/rules")!!
        assertTrue(delete.performClick())
        assertTrue(UiTestSupport.clickText(
            UiTestSupport.dialogRoot(), "删除"))
        assertFalse(store.settings.highRiskPatterns
            .contains("POST /zones/*/firewall/rules"))
    }

    @Test
    fun auditViewExportAndRetention() {
        auditLog = FakeAuditLog(listOf(
            McpAuditEntryUi(1_798_765_432_000L, "账号A", "execute",
                "删除 DNS 记录", "已执行", highRisk = true),
            McpAuditEntryUi(1_798_765_000_000L, "账号A", "search",
                "查询 Zone 列表", "已执行"),
        ))
        rebuild()
        assertNotNull(UiTestSupport.findText(page, "高危"))
        assertNotNull(UiTestSupport.findTextContaining(
            page, "删除 DNS 记录"))
        assertNotNull(UiTestSupport.findText(page, "共 2 条，导出为文本文件"))

        assertTrue(UiTestSupport.clickText(page, "导出审计日志"))
        assertEquals(1, exported.size)
        assertTrue(exported[0].contains("# CF Multi MCP 审计日志"))
        assertTrue(exported[0].contains("删除 DNS 记录"))
        assertTrue(exported[0].contains("\t是\t已执行\t"))

        assertTrue(UiTestSupport.clickText(page, "保留时长"))
        assertTrue(UiTestSupport.clickText(
            UiTestSupport.dialogRoot(), "90 天"))
        assertEquals(90, store.settings.auditRetentionDays)
        assertEquals(listOf(90), auditLog!!.pruneCalls)
        assertEquals(listOf(90), retentionChanges)
        assertNotNull(UiTestSupport.findText(
            page, "90 天，过期自动清理"))
    }

    @Test
    fun writeConfirmNormalApproveAndReject() {
        val decisions = mutableListOf<Boolean>()
        val request = McpWriteRequestUi(
            id = "r1", accountLabel = "账号A", tool = "execute",
            method = "POST", path = "/zones/z1/settings/development_mode",
            summary = "开启开发模式")
        page.showWriteConfirm(request) { decisions.add(it) }
        assertNotNull(UiTestSupport.findText(
            UiTestSupport.dialogRoot(), "确认写入操作"))
        assertNotNull(UiTestSupport.findTextContaining(
            UiTestSupport.dialogRoot(), "开启开发模式"))
        assertTrue(UiTestSupport.clickText(
            UiTestSupport.dialogRoot(), "确认执行"))
        assertEquals(listOf(true), decisions)

        page.showWriteConfirm(request) { decisions.add(it) }
        assertTrue(UiTestSupport.clickText(
            UiTestSupport.dialogRoot(), "取消"))
        assertEquals(listOf(true, false), decisions)
        assertEquals(0, fingerprint!!.calls)
    }

    @Test
    fun writeConfirmHighRiskRequiresFingerprint() {
        val decisions = mutableListOf<Boolean>()
        val request = McpWriteRequestUi(
            id = "r2", accountLabel = "账号A", tool = "execute",
            method = "DELETE", path = "/zones/z1",
            summary = "删除整个 Zone")
        page.showWriteConfirm(request) { decisions.add(it) }
        assertNotNull(UiTestSupport.findText(
            UiTestSupport.dialogRoot(), "高危操作确认"))
        assertNotNull(UiTestSupport.findTextContaining(
            UiTestSupport.dialogRoot(), "需要指纹确认"))
        // No plain confirm path for high-risk.
        assertNull(UiTestSupport.findText(
            UiTestSupport.dialogRoot(), "确认执行"))
        assertTrue(UiTestSupport.clickText(
            UiTestSupport.dialogRoot(), "指纹确认后执行"))
        assertEquals(1, fingerprint!!.calls)
        assertEquals(listOf(true), decisions)

        fingerprint!!.result = false
        page.showWriteConfirm(request) { decisions.add(it) }
        assertTrue(UiTestSupport.clickText(
            UiTestSupport.dialogRoot(), "指纹确认后执行"))
        assertEquals(listOf(true, false), decisions)
        assertNotNull(UiTestSupport.findTextContaining(
            decor(), "指纹验证未通过"))
    }

    @Test
    fun writeConfirmHighRiskWithoutGateFailsClosed() {
        fingerprint = null
        rebuild()
        val decisions = mutableListOf<Boolean>()
        page.showWriteConfirm(McpWriteRequestUi(
            id = "r3", accountLabel = "账号A", tool = "execute",
            method = "DELETE", path = "/zones/z1",
            summary = "删除整个 Zone")) { decisions.add(it) }
        assertNotNull(UiTestSupport.findTextContaining(
            UiTestSupport.dialogRoot(), "指纹确认尚未接入"))
        assertNull(UiTestSupport.findText(
            UiTestSupport.dialogRoot(), "指纹确认后执行"))
        assertTrue(UiTestSupport.clickText(
            UiTestSupport.dialogRoot(), "取消"))
        assertEquals(listOf(false), decisions)
    }

    @Test
    fun corruptSettingsShownAndNeverOverwritten() {
        kv.write(McpSettingsStore.MCP_KEY, "{broken")
        rebuild()
        assertNotNull(UiTestSupport.findTextContaining(
            page, "MCP 设置读取失败"))
        assertEquals("{broken", kv.read(McpSettingsStore.MCP_KEY))
        val decisions = mutableListOf<Boolean>()
        page.showWriteConfirm(McpWriteRequestUi(
            id = "r4", accountLabel = "账号A", tool = "execute",
            method = "GET", path = "/zones", summary = "x")) {
            decisions.add(it)
        }
        assertEquals(listOf(false), decisions)
        assertEquals("{broken", kv.read(McpSettingsStore.MCP_KEY))
    }

    @Test
    fun storeRoundTripValidationAndFingerprint() {
        val settings = McpSettings(
            enabled = true,
            relayUrl = "https://relay.example.com/mcp",
            relayKey = "relay-secret-123",
            mainPublicKey = mainKey,
            highRiskPatterns = listOf("DELETE /zones/*"),
            auditRetentionDays = 90,
        )
        store.update(settings)
        val reloaded = McpSettingsStore(kv).apply { load() }
        assertEquals(settings, reloaded.settings)

        assertTrue(McpSettingsValidation
            .isValidRelayUrl("https://relay.example.com"))
        assertTrue(McpSettingsValidation
            .isValidRelayUrl("wss://relay.example.com/mcp"))
        assertFalse(McpSettingsValidation
            .isValidRelayUrl("http://relay.example.com"))
        assertFalse(McpSettingsValidation
            .isValidRelayUrl("https://relay.example.com/a b"))
        assertFalse(McpSettingsValidation.isValidRelayKey("has space123"))
        assertNull(McpSettingsValidation.normalizePublicKey("abcd"))
        assertEquals(mainKey, McpSettingsValidation
            .normalizePublicKey(" ${mainKey.chunked(8)
                .joinToString(" ")} "))

        // Same raw key, hex vs base64 encodings, same fingerprint.
        val hex = "00".repeat(32)
        val base64 = "A".repeat(43) + "="
        assertEquals(McpKeyFingerprint.ofEncodedKey(hex),
            McpKeyFingerprint.ofEncodedKey(base64))
        assertTrue(McpKeyFingerprint.ofEncodedKey(hex)!!
            .matches(Regex("([0-9A-F]{4} )*[0-9A-F]{4}")))
        assertNull(McpKeyFingerprint.ofEncodedKey("!!!"))

        // Export sanitizes tabs/newlines out of fields.
        val text = McpAuditExport.format(listOf(
            McpAuditEntryUi(0L, "a\tb", "execute", "x\ny", "已拒绝")))
        assertTrue(text.contains("a b"))
        assertTrue(text.contains("x y"))
        assertFalse(text.contains("x\ny"))
    }
}
