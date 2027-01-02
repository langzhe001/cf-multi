package io.github.cfmulti.cf_multi.mcp

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import io.github.cfmulti.cf_multi.R
import io.github.cfmulti.cf_multi.core.Base64Codec
import io.github.cfmulti.cf_multi.core.EncryptedFileKvStore
import io.github.cfmulti.cf_multi.core.KvStore
import io.github.cfmulti.cf_multi.core.MiniJson
import io.github.cfmulti.cf_multi.ui.CfDialogs
import io.github.cfmulti.cf_multi.ui.CfSnack
import io.github.cfmulti.cf_multi.ui.CfSwitch
import io.github.cfmulti.cf_multi.ui.CfTheme
import io.github.cfmulti.cf_multi.ui.CfWidgets
import io.github.cfmulti.cf_multi.ui.ScrollPreserve
import java.net.URI
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * MCP relay settings UI (docs/mcp-relay-protocol.md): relay address/key,
 * default-off enable toggle, connection state, E2E pairing keys, the
 * high-risk operation list, audit-log view/export/retention, and the
 * write-confirmation dialog (red + fingerprint for high-risk).
 *
 * This file is UI + settings persistence only. It deliberately does NOT
 * implement the relay client, the E2E crypto, or the official-Cloudflare
 * -MCP call: those slices plug in through the small seams below
 * ([McpConnectionStateUi] provider, pairing provider,
 * [McpAuditLogGateway], [McpFingerprintConfirm]) and the coordinator
 * wires the page into MainActivity / SettingsPage.
 *
 * Coordinator wiring sketch:
 * ```
 * val store = McpSettingsStore(EncryptedFileKvStore(context))
 * val page = McpSettingsPage(
 *     activity, store,
 *     paletteProvider = { palette() },
 *     connectionStateProvider = { relayClient.stateUi() },
 *     pairingProvider = { pairing.infoUi() },
 *     auditLog = auditLogGateway,
 *     fingerprintConfirm = fingerprintGate, // adapt VaultUnlockGate
 *     onEnabledChanged = { on -> if (on) relayClient.start() else relayClient.stop() },
 *     onConfigChanged = { relayClient.restartIfEnabled() },
 *     onMainPublicKeyPasted = { key -> pairing.pinMainPublicKey(key) },
 *     onAuditRetentionChanged = { days -> auditLog.prune(days) },
 *     onExportAuditLog = { text -> saveViaSaf(text) },
 *     onBack = { show(Page.SETTINGS) },
 * )
 * // Inbound write request from the relay slice:
 * page.showWriteConfirm(request) { approved -> relayClient.respond(approved) }
 * ```
 *
 * Secrets: the relay key is persisted only inside the encrypted KV
 * payload under [McpSettingsStore.MCP_KEY] (`mcp.v1`, same
 * [EncryptedFileKvStore] envelope as accounts/settings/vault). It is
 * never rendered back (the row shows only 已设置）, never copied, and
 * never put in snackbars, dialogs, or exception text. Public keys and
 * fingerprints are public material and may be shown/copied verbatim.
 */

/** Relay connection state as displayed; the relay slice owns the truth. */
enum class McpConnectionStateUi {
    /** Toggle off (the default). Nothing connects, nothing listens. */
    DISABLED,

    /** Toggle on (or about to be) but address/key/pairing incomplete. */
    NOT_CONFIGURED,

    /** Configured and enabled, currently not connected to the relay. */
    DISCONNECTED,

    CONNECTING,
    CONNECTED,

    /** Last connect/relay attempt failed; see audit log for detail. */
    ERROR,
}

/**
 * Pairing material for display. [localPublicKey]/[localFingerprint] are
 * this phone's E2E identity (generated and held by the crypto slice,
 * never by this page); [mainFingerprint] is the crypto slice's
 * fingerprint of the pinned main-side key when it has one — otherwise
 * the page computes it from the pasted key via [McpKeyFingerprint].
 */
data class McpPairingInfoUi(
    val localPublicKey: String = "",
    val localFingerprint: String = "",
    val mainFingerprint: String = "",
)

/** One audit-log row for display/export. Summaries must be secret-free. */
data class McpAuditEntryUi(
    val timestampMillis: Long,
    val accountLabel: String,
    val tool: String,
    val summary: String,
    /** e.g. 已执行 / 已拒绝 / 失败 / 待确认. */
    val outcome: String,
    val highRisk: Boolean = false,
)

/**
 * Audit-log seam: the audit slice owns storage; this page only views,
 * exports, and asks for retention pruning. [entries] newest first.
 */
interface McpAuditLogGateway {
    fun entries(): List<McpAuditEntryUi>

    /** Full export text, or null to let the page format [entries]. */
    fun exportText(): String? = null

    /** Drop entries older than [retentionDays]; called on change. */
    fun prune(retentionDays: Int) {}
}

/**
 * Fingerprint / device-credential gate for high-risk writes. The
 * coordinator adapts the existing vault unlock gate (biometric /
 * device credential) onto this; [onResult] must be called exactly
 * once, on the main thread, with false on any failure/cancel.
 */
interface McpFingerprintConfirm {
    fun confirm(activity: Activity, title: String, subtitle: String,
                onResult: (Boolean) -> Unit)
}

/**
 * A write operation awaiting the user's decision.
 *
 * [highRisk] null = classify here from [method]/[path] against the
 * user's high-risk list ([McpHighRiskMatcher]); an explicit value from
 * the relay/crypto slice wins, except that the built-in DELETE floor
 * still applies. [summary] is shown verbatim — callers must keep it
 * secret-free (no tokens, no request bodies with credentials).
 */
data class McpWriteRequestUi(
    val id: String,
    val accountLabel: String,
    val tool: String,
    val method: String = "",
    val path: String = "",
    val summary: String,
    val highRisk: Boolean? = null,
)

/**
 * Persisted MCP relay settings (payload inside the encrypted `mcp.v1`
 * KV value). Default OFF, unconfigured: a fresh install can never
 * connect to anything until the user fills in address + key, pastes
 * the main-side public key, and flips the toggle.
 */
data class McpSettings(
    val enabled: Boolean = false,
    val relayUrl: String = "",
    /** Relay auth key (bearer to the relay Worker). Secret. */
    val relayKey: String = "",
    /** Pinned main-side E2E public key, as pasted (base64 or hex). */
    val mainPublicKey: String = "",
    val highRiskPatterns: List<String> = DEFAULT_HIGH_RISK_PATTERNS,
    val auditRetentionDays: Int = DEFAULT_AUDIT_RETENTION_DAYS,
) {
    /** Chinese names of the pieces still missing before enabling. */
    fun missingForEnable(): List<String> = buildList {
        if (relayUrl.isBlank()) add("中继地址")
        if (relayKey.isBlank()) add("中继密钥")
        if (mainPublicKey.isBlank()) add("主号公钥")
    }

    val isConfigured: Boolean get() = missingForEnable().isEmpty()

    fun toJson(): Map<String, Any?> = linkedMapOf(
        "version" to 1L,
        "enabled" to enabled,
        "relayUrl" to relayUrl,
        "relayKey" to relayKey,
        "mainPublicKey" to mainPublicKey,
        "highRiskPatterns" to highRiskPatterns,
        "auditRetentionDays" to auditRetentionDays.toLong(),
    )

    companion object {
        const val DEFAULT_AUDIT_RETENTION_DAYS = 30
        val AUDIT_RETENTION_CHOICES = listOf(7, 30, 90, 180)

        /**
         * Default high-risk additions on top of the built-in floor
         * (every DELETE is always high-risk, see [McpHighRiskMatcher]).
         * Format: `METHOD /path/glob`, `*` matches any characters.
         */
        val DEFAULT_HIGH_RISK_PATTERNS = listOf(
            "POST /zones/*/purge_cache",
            "PUT /zones/*/dns_records/*",
            "PATCH /zones/*/dns_records/*",
            "POST /accounts/*/tokens",
            "PUT /accounts/*/tokens/*",
            "PUT /accounts/*/workers/scripts/*",
            "PUT /zones/*/workers/routes/*",
            "POST /accounts/*/storage/kv/namespaces/*/values/*",
            "POST /accounts/*/d1/database/*/query",
            "PUT /accounts/*/r2/buckets/*",
        )

        /** Tolerant reader: unknown keys ignored, bad types fall back. */
        fun fromJson(json: Map<String, Any?>): McpSettings {
            fun str(key: String, maxLen: Int): String =
                (json[key] as? String)?.take(maxLen) ?: ""
            val patterns = (json["highRiskPatterns"] as? List<*>)
                ?.filterIsInstance<String>()
                ?.map { it.trim() }
                ?.filter { it.isNotEmpty() && it.length <= 200 }
                ?.distinctBy { it.lowercase() }
                ?.take(100)
            val retention = (json["auditRetentionDays"] as? Number)
                ?.toInt()?.takeIf { it in AUDIT_RETENTION_CHOICES }
                ?: DEFAULT_AUDIT_RETENTION_DAYS
            return McpSettings(
                enabled = json["enabled"] as? Boolean ?: false,
                relayUrl = str("relayUrl", 512),
                relayKey = str("relayKey", 512),
                mainPublicKey = str("mainPublicKey", 2048),
                highRiskPatterns = patterns ?: DEFAULT_HIGH_RISK_PATTERNS,
                auditRetentionDays = retention,
            )
        }
    }
}

/**
 * Settings persisted in the encrypted KV under key `mcp.v1` — a
 * dedicated key, physically separate from accounts/settings/vault, so
 * relay config (including the relay key) inherits the same
 * Keystore-envelope, fail-closed storage with no plaintext fallback.
 *
 * Write order matches [io.github.cfmulti.cf_multi.core.SettingsStore]:
 * persist first, only then swap the in-memory value and notify, so the
 * UI never shows a value that was not actually stored.
 */
class McpSettingsStore(private val kv: KvStore) {

    constructor(context: Context) : this(EncryptedFileKvStore(context))

    @Volatile
    var settings: McpSettings = McpSettings()
        private set

    /** Invoked after a committed update, never on a no-op. */
    var onChanged: (() -> Unit)? = null

    @Synchronized
    fun load() {
        val raw = kv.read(MCP_KEY)
        if (raw == null) {
            settings = McpSettings()
            return
        }
        val decoded = try {
            MiniJson.parse(raw)
        } catch (e: IllegalArgumentException) {
            // Never echo the payload: it contains the relay key.
            throw IllegalArgumentException(
                "stored MCP settings payload is malformed")
        }
        @Suppress("UNCHECKED_CAST")
        val map = decoded as? Map<String, Any?>
            ?: throw IllegalArgumentException(
                "stored MCP settings payload is malformed")
        settings = McpSettings.fromJson(map)
    }

    @Synchronized
    fun update(newSettings: McpSettings) {
        if (newSettings == settings) return
        kv.write(MCP_KEY, MiniJson.stringify(newSettings.toJson()))
        settings = newSettings
        onChanged?.invoke()
    }

    companion object {
        const val MCP_KEY = "mcp.v1"
    }
}

/** Input validation shared by the page and its tests. */
object McpSettingsValidation {

    /**
     * Relay address: `https://` (long-poll) or `wss://` (socket) only,
     * a real host, no userinfo (credentials belong in the key field,
     * not the URL), no whitespace. Plain http/ws would expose the
     * relay key and traffic metadata, so they are refused outright.
     */
    fun isValidRelayUrl(url: String): Boolean {
        val trimmed = url.trim()
        if (trimmed.isEmpty() || trimmed.any { it.isWhitespace() }) {
            return false
        }
        val uri = try {
            URI(trimmed)
        } catch (e: Exception) {
            return false
        }
        if (uri.scheme?.lowercase() !in setOf("https", "wss")) return false
        if (uri.userInfo != null) return false
        val host = uri.host ?: return false
        return host.isNotBlank()
    }

    /** Relay key: at least 8 chars, no whitespace (pasted bearer). */
    fun isValidRelayKey(key: String): Boolean =
        key.length in 8..512 && key.none { it.isWhitespace() }

    /**
     * Normalize a pasted public key: strip all whitespace (paste often
     * line-wraps), then require base64/base64url/hex charset and a
     * plausible length (raw X25519/Ed25519 is 44 base64 / 64 hex
     * chars; SPKI forms are longer). Returns null when implausible —
     * the crypto slice still does the authoritative parse on pin.
     */
    fun normalizePublicKey(raw: String): String? {
        val compact = raw.filterNot { it.isWhitespace() }
        if (compact.length !in 40..2048) return null
        val ok = compact.all {
            it.isLetterOrDigit() || it in "+/=_-"
        }
        return if (ok) compact else null
    }
}

/**
 * High-risk classification for write operations.
 *
 * Pattern format: `METHOD /path/glob` (method case-insensitive), or a
 * bare `/path/glob` matching any method. `*` matches any run of
 * characters (including `/`), `?` one character. Paths are compared
 * with a leading `/` and without any query string.
 *
 * Built-in floor, not removable from the UI: every DELETE is
 * high-risk, and an `execute` tool call with no declared method/path
 * is high-risk (undeclared code-mode writes fail closed). Read tools
 * (`docs`/`search`/`whoami` on the official Cloudflare MCP) with no
 * declared write are not.
 */
object McpHighRiskMatcher {

    private val READ_TOOLS = setOf("docs", "search", "whoami")

    fun isHighRisk(patterns: List<String>, tool: String,
                   method: String, path: String): Boolean {
        val verb = method.trim().uppercase()
        if (verb == "DELETE") return true
        if (verb.isEmpty() && path.isBlank()) {
            return tool.trim().lowercase() !in READ_TOOLS
        }
        return patterns.any { matches(it, verb, path) }
    }

    fun matches(pattern: String, method: String, path: String): Boolean {
        val trimmed = pattern.trim()
        if (trimmed.isEmpty()) return false
        val space = trimmed.indexOf(' ')
        val (patternMethod, patternPath) = if (space > 0 &&
            !trimmed.startsWith("/")) {
            trimmed.substring(0, space).uppercase() to
                trimmed.substring(space + 1).trim()
        } else {
            "" to trimmed
        }
        if (patternMethod.isNotEmpty() && patternMethod != "*" &&
            patternMethod != method.trim().uppercase()) {
            return false
        }
        return globMatches(normalizePath(patternPath), normalizePath(path))
    }

    private fun normalizePath(path: String): String {
        val noQuery = path.trim().substringBefore('?')
        return if (noQuery.startsWith("/")) noQuery else "/$noQuery"
    }

    private fun globMatches(glob: String, value: String): Boolean {
        val regex = StringBuilder()
        for (c in glob) {
            when (c) {
                '*' -> regex.append(".*")
                '?' -> regex.append('.')
                else -> regex.append(Regex.escape(c.toString()))
            }
        }
        return Regex(regex.toString(), RegexOption.IGNORE_CASE)
            .matches(value)
    }
}

/**
 * Pairing fingerprint: SHA-256 of the raw public-key bytes, uppercase
 * hex in 4-char groups (docs/mcp-relay-protocol.md). Both sides must
 * show the identical string before the user trusts the pairing.
 */
object McpKeyFingerprint {

    fun ofRawKey(raw: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(raw)
        val hex = digest.joinToString("") { "%02X".format(it) }
        return hex.chunked(4).joinToString(" ")
    }

    /**
     * Fingerprint of an encoded key as pasted (hex or standard
     * base64), or null when it decodes as neither — the page then
     * shows the crypto slice's fingerprint instead of guessing.
     */
    fun ofEncodedKey(encoded: String): String? {
        val compact = encoded.filterNot { it.isWhitespace() }
        if (compact.isEmpty()) return null
        val raw = decodeHex(compact) ?: try {
            Base64Codec.decode(compact)
        } catch (e: IllegalArgumentException) {
            null
        } ?: return null
        if (raw.isEmpty()) return null
        return ofRawKey(raw)
    }

    private fun decodeHex(text: String): ByteArray? {
        if (text.length < 64 || text.length % 2 != 0) return null
        if (!text.all { it in '0'..'9' || it in 'a'..'f' ||
                it in 'A'..'F' }) return null
        return ByteArray(text.length / 2) { i ->
            text.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
    }
}

/** Plain-text audit export (tab-separated, fields sanitized). */
object McpAuditExport {

    fun format(entries: List<McpAuditEntryUi>): String {
        val time = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
        val out = StringBuilder()
        out.appendLine("# CF Multi MCP 审计日志")
        out.appendLine("# 导出时间\t${time.format(Date())}")
        out.appendLine("# 时间\t账号\t工具\t高危\t结果\t摘要")
        for (entry in entries) {
            out.appendLine(listOf(
                time.format(Date(entry.timestampMillis)),
                clean(entry.accountLabel),
                clean(entry.tool),
                if (entry.highRisk) "是" else "否",
                clean(entry.outcome),
                clean(entry.summary),
            ).joinToString("\t"))
        }
        return out.toString()
    }

    private fun clean(value: String): String =
        value.replace(Regex("[\\t\\r\\n]+"), " ").trim()
}

/**
 * Write-confirmation dialog. Normal writes get a plain confirm;
 * high-risk writes get a red banner + red confirm button and must
 * additionally pass [McpFingerprintConfirm]. Fail-closed rules:
 * high-risk with no fingerprint gate wired cannot be approved at all
 * (cancel-only dialog), fingerprint failure/cancel rejects, and
 * dismissing the dialog any other way (back, outside tap) rejects.
 * [onDecision] fires exactly once.
 */
object McpWriteConfirmDialog {

    fun show(activity: Activity, palette: CfTheme.Palette,
             highRiskPatterns: List<String>,
             request: McpWriteRequestUi,
             fingerprintConfirm: McpFingerprintConfirm?,
             onDecision: (Boolean) -> Unit) {
        val classified = McpHighRiskMatcher.isHighRisk(
            highRiskPatterns, request.tool, request.method, request.path)
        // An explicit flag may raise the level, never lower the floor.
        val highRisk = (request.highRisk ?: classified) || classified
        val p = palette

        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            if (highRisk) {
                addView(LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    background = CfTheme.rounded(p.errorContainer,
                        CfTheme.RADIUS_MD, activity)
                    setPadding(CfTheme.dp(activity, 14),
                        CfTheme.dp(activity, 12),
                        CfTheme.dp(activity, 14),
                        CfTheme.dp(activity, 12))
                    addView(CfWidgets.icon(activity, R.drawable.ic_warning,
                        p.onErrorContainer, 20))
                    addView(View(activity), LinearLayout.LayoutParams(
                        CfTheme.dp(activity, 10), 1))
                    addView(CfTheme.text(activity,
                        if (fingerprintConfirm == null) {
                            "高危操作：指纹确认尚未接入，本次请求将被拒绝。"
                        } else {
                            "高危操作：需要指纹确认后才会执行。"
                        },
                        14f, semibold = true, color = p.onErrorContainer),
                        LinearLayout.LayoutParams(0,
                            ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                })
                addView(View(activity), LinearLayout.LayoutParams(
                    1, CfTheme.dp(activity, 14)))
            }
            detailRow(activity, p, "账号", request.accountLabel)
                .also { addView(it) }
            detailRow(activity, p, "工具", request.tool).also { addView(it) }
            val operation = listOf(request.method.trim().uppercase(),
                request.path.trim()).filter { it.isNotEmpty() }
                .joinToString(" ")
            if (operation.isNotEmpty()) {
                detailRow(activity, p, "操作", operation)
                    .also { addView(it) }
            }
            detailRow(activity, p, "说明", request.summary.take(500))
                .also { addView(it) }
        }

        var decided = false
        var confirming = false
        fun decide(approved: Boolean) {
            if (decided) return
            decided = true
            onDecision(approved)
        }

        val actions = mutableListOf(
            CfDialogs.Action("取消") { dialog ->
                decide(false)
                dialog.dismiss()
            },
        )
        if (!highRisk) {
            actions.add(CfDialogs.Action("确认执行", primary = true) { dialog ->
                decide(true)
                dialog.dismiss()
            })
        } else if (fingerprintConfirm != null) {
            actions.add(CfDialogs.Action("指纹确认后执行",
                primary = true, danger = true) { dialog ->
                if (confirming) return@Action
                confirming = true
                fingerprintConfirm.confirm(activity, "高危操作确认",
                    "验证指纹后执行：${request.summary.take(120)}") { ok ->
                    if (ok) {
                        decide(true)
                    } else {
                        decide(false)
                        CfSnack.show(activity, p, "指纹验证未通过，已拒绝")
                    }
                    dialog.dismiss()
                }
            })
        }
        val dialog = CfDialogs.show(activity, p,
            if (highRisk) "高危操作确认" else "确认写入操作",
            content, actions)
        dialog.setOnDismissListener { decide(false) }
    }

    private fun detailRow(activity: Activity, p: CfTheme.Palette,
                          label: String, value: String): LinearLayout =
        LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, CfTheme.dp(activity, 4), 0,
                CfTheme.dp(activity, 4))
            addView(CfTheme.text(activity, label, 13f,
                color = p.onSurfaceVariant).apply {
                minWidth = CfTheme.dp(activity, 48)
            })
            addView(CfTheme.text(activity, value.ifBlank { "—" }, 14f,
                color = p.onSurface),
                LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }
}

/**
 * MCP relay settings page in the existing DSH geometry (16 gutter,
 * group cards, 32dp icon discs — same as SettingsPage/VaultPage).
 * Constructed by the coordinator; see the file header for wiring.
 * Call [refresh] when connection state / pairing / audit data changes
 * underneath the page.
 */
class McpSettingsPage(
    private val activity: Activity,
    private val store: McpSettingsStore,
    private val paletteProvider: () -> CfTheme.Palette,
    /** Live relay state; null = derive from settings (off/unconfigured). */
    private val connectionStateProvider:
        (() -> McpConnectionStateUi)? = null,
    private val pairingProvider: () -> McpPairingInfoUi =
        { McpPairingInfoUi() },
    private val auditLog: McpAuditLogGateway? = null,
    private val fingerprintConfirm: McpFingerprintConfirm? = null,
    /** Toggle committed: coordinator starts/stops the relay client. */
    private val onEnabledChanged: (Boolean) -> Unit = {},
    /** Any committed config change: coordinator reconnects if enabled. */
    private val onConfigChanged: () -> Unit = {},
    /** Main-side key pasted+saved: crypto slice pins/validates it. */
    private val onMainPublicKeyPasted: (String) -> Unit = {},
    private val onAuditRetentionChanged: (Int) -> Unit = {},
    /** Export text to save via SAF; null = not wired yet. */
    private val onExportAuditLog: ((String) -> Unit)? = null,
    private val onBack: (() -> Unit)? = null,
) : FrameLayout(activity) {

    private val palette: CfTheme.Palette get() = paletteProvider()
    private var loadError: String? = null

    /** 安全说明默认收起，点开才展开全文（不占首屏高度）。 */
    private var securityExpanded: Boolean = false

    init {
        reload()
    }

    /** Re-read the store, then rebuild. Load failure never overwrites. */
    fun reload() {
        loadError = try {
            store.load()
            null
        } catch (e: Exception) {
            // Static, secret-free copy only (payload holds the relay key).
            "MCP 设置读取失败（${e.javaClass.simpleName}），" +
                "已停止显示且未覆盖原有数据。"
        }
        refresh()
    }

    fun refresh() {
        // Fold/scroll: rebuild creates a fresh ScrollView at 0;
        // carry the old position over, restored pre-draw.
        val savedScrollY = ScrollPreserve.capture(this)
        removeAllViews()
        val p = palette
        val backdrop = CfWidgets.backdrop(activity, p)
        addView(backdrop, LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT))
        val column = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        backdrop.addView(column, LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT))
        column.addView(header(p))

        val body = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, 0, CfTheme.dp(activity, CfTheme.BOTTOM_BAR_CLEARANCE_DP))
        }
        column.addView(ScrollView(activity).apply {
            addView(body, LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT))
        }, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        val error = loadError
        if (error != null) {
            body.addView(CfTheme.sectionTitle(activity, p, "MCP 中继"))
            body.addView(group(listOf(
                noteBlock(p, error),
                CfWidgets.row(activity, p, R.drawable.ic_refresh, tint = 2,
                    title = "重新读取") { reload() },
            )))
            ScrollPreserve.restoreIn(this, savedScrollY)
            return
        }

        val settings = store.settings
        relaySection(body, p, settings)
        pairingSection(body, p, settings)
        highRiskSection(body, p, settings)
        auditSection(body, p, settings)
        securitySection(body, p)
        ScrollPreserve.restoreIn(this, savedScrollY)
    }

    /**
     * Show the write-confirmation dialog for an inbound request,
     * classified against the current high-risk list. When settings
     * failed to load, the request is rejected without a dialog.
     */
    fun showWriteConfirm(request: McpWriteRequestUi,
                         onDecision: (Boolean) -> Unit) {
        if (loadError != null) {
            CfSnack.show(activity, palette, "MCP 设置不可用，已拒绝该请求")
            onDecision(false)
            return
        }
        McpWriteConfirmDialog.show(activity, palette,
            store.settings.highRiskPatterns, request,
            fingerprintConfirm, onDecision)
    }

    // ---- sections ----------------------------------------------------

    private fun relaySection(body: LinearLayout, p: CfTheme.Palette,
                             settings: McpSettings) {
        body.addView(CfTheme.sectionTitle(activity, p, "MCP 中继",
            subtitle = "默认关闭。开启后主号可经中继请求本机执行 " +
                "Cloudflare 操作，写入需在本机确认。"))
        val state = connectionState(settings)
        val rows = mutableListOf<View>(
            CfWidgets.row(activity, p, R.drawable.ic_swap_horiz, tint = 0,
                title = "启用 MCP 中继",
                subtitle = if (settings.enabled) {
                    "已开启，等待或接收主号请求"
                } else {
                    "关闭时不连接中继、不接收任何请求"
                },
                trailing = CfSwitch(activity, p, settings.enabled) { on ->
                    setRelayEnabled(on)
                }.apply { tag = TAG_ENABLED_SWITCH }),
            CfWidgets.row(activity, p, R.drawable.ic_cloud, tint = 3,
                title = "连接状态",
                subtitle = stateSubtitle(state),
                trailing = stateChip(p, state)),
            CfWidgets.row(activity, p, R.drawable.ic_devices, tint = 7,
                title = "中继地址",
                subtitle = settings.relayUrl.ifEmpty { "未设置" }) {
                editRelayUrl()
            },
            CfWidgets.row(activity, p, R.drawable.ic_key, tint = 5,
                title = "中继密钥",
                subtitle = if (settings.relayKey.isEmpty()) {
                    "未设置"
                } else {
                    "已设置（加密保存，不显示明文）"
                }) {
                editRelayKey()
            },
        )
        if (settings.relayKey.isNotEmpty()) {
            rows.add(CfWidgets.row(activity, p, R.drawable.ic_delete,
                tint = 0, title = "清除中继密钥",
                subtitle = "清除后将同时关闭 MCP 中继",
                danger = true) {
                confirmDialog("清除中继密钥",
                    "清除后中继将断开并关闭，重新启用需再次填写密钥。确定清除？",
                    "清除", danger = true) {
                    val wasEnabled = store.settings.enabled
                    if (save(store.settings.copy(
                            relayKey = "", enabled = false))) {
                        if (wasEnabled) onEnabledChanged(false)
                        onConfigChanged()
                        CfSnack.show(activity, palette, "中继密钥已清除")
                    }
                    refresh()
                }
            })
        }
        body.addView(group(rows))
    }

    private fun pairingSection(body: LinearLayout, p: CfTheme.Palette,
                               settings: McpSettings) {
        body.addView(CfTheme.sectionTitle(activity, p, "端到端配对",
            subtitle = "中继只能转发密文。粘贴主号公钥后，请与主号" +
                "逐字核对指纹再启用。"))
        val pairing = runCatching { pairingProvider() }
            .getOrDefault(McpPairingInfoUi())
        val localFingerprint = pairing.localFingerprint.ifEmpty {
            McpKeyFingerprint.ofEncodedKey(pairing.localPublicKey) ?: ""
        }
        val mainFingerprint = pairing.mainFingerprint.ifEmpty {
            McpKeyFingerprint.ofEncodedKey(settings.mainPublicKey) ?: ""
        }
        body.addView(group(listOf(
            CfWidgets.row(activity, p, R.drawable.ic_person, tint = 1,
                title = "本机公钥",
                subtitle = pairing.localPublicKey.ifEmpty {
                    "尚未生成（配对层未接入）"
                }) {
                if (pairing.localPublicKey.isEmpty()) {
                    CfSnack.show(activity, palette, "本机公钥尚未生成")
                } else {
                    showPublicKey("本机公钥", pairing.localPublicKey,
                        localFingerprint)
                }
            },
            CfWidgets.row(activity, p, R.drawable.ic_lock, tint = 2,
                title = "本机指纹",
                subtitle = localFingerprint.ifEmpty { "—" }) {
                copyText("本机指纹", localFingerprint)
            },
            CfWidgets.row(activity, p, R.drawable.ic_people, tint = 4,
                title = "主号公钥",
                subtitle = settings.mainPublicKey.ifEmpty {
                    "未粘贴，点击粘贴主号公钥"
                }) {
                editMainPublicKey()
            },
            CfWidgets.row(activity, p, R.drawable.ic_check_circle, tint = 6,
                title = "主号指纹",
                subtitle = when {
                    mainFingerprint.isNotEmpty() -> mainFingerprint
                    settings.mainPublicKey.isEmpty() -> "未配对"
                    else -> "无法计算（等待配对层确认格式）"
                }) {
                copyText("主号指纹", mainFingerprint)
            },
        )))
    }

    private fun highRiskSection(body: LinearLayout, p: CfTheme.Palette,
                                settings: McpSettings) {
        body.addView(CfTheme.sectionTitle(activity, p, "高危操作清单",
            subtitle = "命中清单的写入显示红色确认并要求指纹。" +
                "所有 DELETE 永远高危，不可移除。"))
        val rows = mutableListOf<View>()
        if (settings.highRiskPatterns.isEmpty()) {
            rows.add(noteBlock(p, "清单为空：除 DELETE 与未声明的 " +
                "execute 外，其余写入只做普通确认。"))
        }
        settings.highRiskPatterns.forEach { pattern ->
            rows.add(CfWidgets.row(activity, p, R.drawable.ic_warning,
                tint = 5, title = pattern,
                trailing = CfWidgets.iconButton(activity, p,
                    R.drawable.ic_delete, "删除规则 $pattern",
                    tint = p.error) {
                    confirmDialog("删除高危规则",
                        "删除后该操作将只做普通确认（DELETE 除外）：\n$pattern",
                        "删除", danger = true) {
                        if (save(store.settings.copy(
                                highRiskPatterns =
                                    store.settings.highRiskPatterns
                                        .filterNot { it == pattern }))) {
                            onConfigChanged()
                        }
                        refresh()
                    }
                }) {
                editHighRiskPattern(pattern)
            })
        }
        rows.add(CfWidgets.row(activity, p, R.drawable.ic_add, tint = 0,
            title = "添加规则",
            subtitle = "格式：METHOD /路径/*，例如 DELETE /zones/*") {
            editHighRiskPattern(null)
        })
        body.addView(group(rows))
    }

    private fun auditSection(body: LinearLayout, p: CfTheme.Palette,
                             settings: McpSettings) {
        body.addView(CfTheme.sectionTitle(activity, p, "审计日志",
            subtitle = "每次请求、确认与结果都记录在本机，可导出核对。"))
        val entries = runCatching { auditLog?.entries() ?: emptyList() }
            .getOrDefault(emptyList())
        val rows = mutableListOf<View>(
            CfWidgets.row(activity, p, R.drawable.ic_schedule, tint = 2,
                title = "保留时长",
                subtitle = "${settings.auditRetentionDays} 天，过期自动清理") {
                editRetention()
            },
            CfWidgets.row(activity, p, R.drawable.ic_download, tint = 3,
                title = "导出审计日志",
                subtitle = if (entries.isEmpty()) {
                    "暂无记录"
                } else {
                    "共 ${entries.size} 条，导出为文本文件"
                }) {
                exportAuditLog(entries)
            },
        )
        if (entries.isEmpty()) {
            rows.add(noteBlock(p, if (auditLog == null) {
                "审计日志尚未接入。"
            } else {
                "暂无审计记录。"
            }))
        } else {
            entries.take(MAX_AUDIT_ROWS).forEach { entry ->
                rows.add(auditRow(p, entry))
            }
            if (entries.size > MAX_AUDIT_ROWS) {
                rows.add(noteBlock(p, "仅显示最近 $MAX_AUDIT_ROWS 条，" +
                    "完整记录请导出查看。"))
            }
        }
        body.addView(group(rows))
    }

    /**
     * 安全说明, collapsed by default: one tappable header row; the
     * full notes render only after a tap (verbatim, one tap away).
     */
    private fun securitySection(body: LinearLayout, p: CfTheme.Palette) {
        body.addView(CfTheme.sectionTitle(activity, p, "安全说明"))
        val notes = listOf(
            R.drawable.ic_lock to
                "请求与结果端到端加密，中继只能看到密文与连接元数据，" +
                "拿不到 Cloudflare Token。",
            R.drawable.ic_key to
                "各账号 Token 只在本机使用，不经中继发送给主号；" +
                "中继密钥只用于连接中继，与端到端加密无关。",
            R.drawable.ic_warning to
                "写入操作必须在本机确认；高危操作为红色确认并要求指纹，" +
                "拒绝或超时即不执行。",
            R.drawable.ic_visibility_off to
                "默认关闭。不需要时请关闭开关，关闭后不接收任何请求。",
        )
        val block = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        // In-place fold (Slice C): notes are built into
        // contentHost on expand and removed on collapse, so
        // collapsed text stays out of the tree exactly as
        // before, but the page/ScrollView is never rebuilt
        // and scroll position cannot jump to the top.
        var subtitleView: TextView? = null
        var chevronView: View? = null
        val contentHost = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        fun renderNotes() {
            contentHost.removeAllViews()
            if (securityExpanded) {
                contentHost.addView(CfTheme.divider(activity, p))
                contentHost.addView(LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(CfTheme.dp(activity, 16), CfTheme.dp(activity, 14),
                        CfTheme.dp(activity, 16), CfTheme.dp(activity, 14))
                    notes.forEachIndexed { index, (iconRes, text) ->
                        if (index > 0) {
                            addView(View(activity), LinearLayout.LayoutParams(
                                1, CfTheme.dp(activity, 12)))
                        }
                        addView(LinearLayout(activity).apply {
                            orientation = LinearLayout.HORIZONTAL
                            addView(CfWidgets.icon(activity, iconRes,
                                p.onSurfaceVariant, 18))
                            addView(View(activity), LinearLayout.LayoutParams(
                                CfTheme.dp(activity, 12), 1))
                            addView(CfTheme.text(activity, text, 14f,
                                color = p.onSurface),
                                LinearLayout.LayoutParams(0,
                                    ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                        })
                    }
                })
            }
        }
        block.addView(LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(CfTheme.dp(activity, 16), CfTheme.dp(activity, 12),
                CfTheme.dp(activity, 16), CfTheme.dp(activity, 12))
            minimumHeight = CfTheme.dp(activity, 64)
            isClickable = true
            isFocusable = true
            tag = TAG_SECURITY_TOGGLE
            contentDescription =
                if (securityExpanded) "收起安全说明" else "展开安全说明"
            setOnClickListener {
                ScrollPreserve.toggleInPlace(it) {
                    securityExpanded = !securityExpanded
                    it.contentDescription = if (securityExpanded) "收起安全说明" else "展开安全说明"
                    subtitleView?.text =
                        if (securityExpanded) "点按收起"
                        else "共 ${notes.size} 条 · 点开查看"
                    chevronView?.rotation =
                        if (securityExpanded) 180f else 0f
                    renderNotes()
                }
            }
            addView(CfWidgets.iconDisc(activity, p,
                R.drawable.ic_lock, tint = 6))
            addView(View(activity), LinearLayout.LayoutParams(
                CfTheme.dp(activity, CfTheme.ICON_TEXT_GAP), 1))
            addView(LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                addView(CfTheme.text(activity, "中继与加密说明", 15f,
                    color = p.onSurface))
                addView(CfTheme.text(activity,
                    if (securityExpanded) {
                        "点按收起"
                    } else {
                        "共 ${notes.size} 条 · 点开查看"
                    }, 13f, color = p.onSurfaceVariant).apply {
                    subtitleView = this
                    setPadding(0, CfTheme.dp(activity, 2), 0, 0)
                })
            }, LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(CfWidgets.icon(activity, R.drawable.ic_expand_more,
                p.onSurfaceVariant, 20).apply {
                chevronView = this
                rotation = if (securityExpanded) 180f else 0f
            })
        })
        block.addView(contentHost)
        renderNotes()
        body.addView(group(listOf(block)))
    }

    // ---- actions -----------------------------------------------------

    private fun setRelayEnabled(on: Boolean) {
        val settings = store.settings
        if (on && !settings.isConfigured) {
            CfSnack.show(activity, palette,
                "还缺少：${settings.missingForEnable().joinToString("、")}")
            refresh()
            return
        }
        if (save(settings.copy(enabled = on))) {
            onEnabledChanged(on)
            onConfigChanged()
            CfSnack.show(activity, palette,
                if (on) "MCP 中继已开启" else "MCP 中继已关闭")
        }
        refresh()
    }

    private fun editRelayUrl() {
        editText(title = "中继地址",
            initial = store.settings.relayUrl,
            hint = "https://relay.example.com/ 或 wss://…",
            helper = "只允许 https / wss。中继只转发端到端密文，" +
                "但地址本身请使用你信任的部署。",
            inputType = InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_VARIATION_URI,
            allowEmpty = true,
        ) { value ->
            val url = value.trim()
            if (url.isNotEmpty() &&
                !McpSettingsValidation.isValidRelayUrl(url)) {
                return@editText "只允许 https / wss 地址，且不能带账号密码"
            }
            val next = store.settings.copy(
                relayUrl = url,
                enabled = store.settings.enabled && url.isNotEmpty())
            if (!save(next)) return@editText "保存失败，请重试"
            onConfigChanged()
            refresh()
            null
        }
    }

    private fun editRelayKey() {
        val alreadySet = store.settings.relayKey.isNotEmpty()
        editText(title = "中继密钥",
            initial = "",
            hint = if (alreadySet) "已设置，输入新密钥替换" else "粘贴中继密钥",
            helper = "加密保存在本机，不显示明文。" +
                if (alreadySet) "留空保持不变。" else "",
            inputType = InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_VARIATION_PASSWORD,
            allowEmpty = true,
        ) { value ->
            val key = value.trim()
            if (key.isEmpty()) {
                if (alreadySet) return@editText null // keep existing
                return@editText "密钥不能为空"
            }
            if (!McpSettingsValidation.isValidRelayKey(key)) {
                return@editText "密钥至少 8 位且不能包含空格"
            }
            if (!save(store.settings.copy(relayKey = key))) {
                return@editText "保存失败，请重试"
            }
            onConfigChanged()
            refresh()
            CfSnack.show(activity, palette, "中继密钥已保存")
            null
        }
    }

    private fun editMainPublicKey() {
        editText(title = "主号公钥",
            initial = store.settings.mainPublicKey,
            hint = "粘贴主号公钥（base64 或 hex）",
            helper = "保存后请核对下方主号指纹与主号显示一致，" +
                "不一致说明粘贴错或被替换，不要启用。",
            singleLine = false,
            allowEmpty = true,
        ) { value ->
            if (value.isBlank()) {
                val wasEnabled = store.settings.enabled
                if (!save(store.settings.copy(
                        mainPublicKey = "", enabled = false))) {
                    return@editText "保存失败，请重试"
                }
                if (wasEnabled) onEnabledChanged(false)
                onConfigChanged()
                refresh()
                return@editText null
            }
            val normalized = McpSettingsValidation
                .normalizePublicKey(value)
                ?: return@editText "公钥格式不正确（应为 base64 或 hex）"
            if (!save(store.settings.copy(mainPublicKey = normalized))) {
                return@editText "保存失败，请重试"
            }
            onMainPublicKeyPasted(normalized)
            onConfigChanged()
            refresh()
            CfSnack.show(activity, palette, "主号公钥已保存，请核对指纹")
            null
        }
    }

    private fun editHighRiskPattern(existing: String?) {
        editText(title = if (existing == null) "添加高危规则" else "编辑高危规则",
            initial = existing ?: "",
            hint = "例如 PUT /zones/*/dns_records/*",
            helper = "格式 METHOD /路径，* 匹配任意字符；" +
                "只写路径则匹配所有方法。DELETE 永远高危，无需添加。",
        ) { value ->
            val pattern = value.trim().replace(Regex("\\s+"), " ")
            if (pattern.length > 200) return@editText "规则过长"
            val current = store.settings.highRiskPatterns
            if (current.any { it.equals(pattern, ignoreCase = true) &&
                    it != existing }) {
                return@editText "该规则已存在"
            }
            val next = if (existing == null) {
                current + pattern
            } else {
                current.map { if (it == existing) pattern else it }
            }
            if (!save(store.settings.copy(highRiskPatterns = next))) {
                return@editText "保存失败，请重试"
            }
            onConfigChanged()
            refresh()
            null
        }
    }

    private fun editRetention() {
        val p = palette
        val current = store.settings.auditRetentionDays
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        lateinit var dialog: android.app.Dialog
        McpSettings.AUDIT_RETENTION_CHOICES.forEach { days ->
            content.addView(CfWidgets.row(activity, p,
                if (days == current) R.drawable.ic_check_circle
                else R.drawable.ic_schedule,
                tint = 2, title = "$days 天",
                subtitle = if (days == current) "当前" else null) {
                dialog.dismiss()
                if (days == current) return@row
                if (save(store.settings.copy(
                        auditRetentionDays = days))) {
                    runCatching { auditLog?.prune(days) }
                    onAuditRetentionChanged(days)
                    CfSnack.show(activity, palette,
                        "审计日志保留 $days 天")
                }
                refresh()
            })
        }
        dialog = CfDialogs.show(activity, p, "审计日志保留时长", content,
            listOf(CfDialogs.Action("取消") { it.dismiss() }))
    }

    private fun exportAuditLog(entries: List<McpAuditEntryUi>) {
        val log = auditLog
        when {
            log == null ->
                CfSnack.show(activity, palette, "审计日志尚未接入，未导出")
            entries.isEmpty() ->
                CfSnack.show(activity, palette, "暂无审计日志")
            onExportAuditLog == null ->
                CfSnack.show(activity, palette, "导出尚未接入，未执行")
            else -> {
                val text = runCatching { log.exportText() }
                    .getOrNull() ?: McpAuditExport.format(entries)
                try {
                    onExportAuditLog.invoke(text)
                } catch (e: Exception) {
                    CfSnack.show(activity, palette,
                        "导出失败（${e.javaClass.simpleName}）")
                }
            }
        }
    }

    // ---- helpers -----------------------------------------------------

    /** Persist-first save; false (and a snack) on failure. */
    private fun save(next: McpSettings): Boolean = try {
        store.update(next)
        true
    } catch (e: Exception) {
        // Generic copy: exception text must never carry the relay key.
        CfSnack.show(activity, palette,
            "保存失败（${e.javaClass.simpleName}），未更改")
        false
    }

    private fun connectionState(settings: McpSettings):
        McpConnectionStateUi {
        connectionStateProvider?.let { provider ->
            return runCatching { provider() }
                .getOrDefault(McpConnectionStateUi.ERROR)
        }
        return when {
            !settings.enabled -> McpConnectionStateUi.DISABLED
            !settings.isConfigured -> McpConnectionStateUi.NOT_CONFIGURED
            else -> McpConnectionStateUi.DISCONNECTED
        }
    }

    private fun stateSubtitle(state: McpConnectionStateUi): String =
        when (state) {
            McpConnectionStateUi.DISABLED -> "已关闭，不接收请求"
            McpConnectionStateUi.NOT_CONFIGURED ->
                "配置不完整：" +
                    store.settings.missingForEnable()
                        .joinToString("、").ifEmpty { "等待配对" }
            McpConnectionStateUi.DISCONNECTED -> "未连接到中继"
            McpConnectionStateUi.CONNECTING -> "正在连接中继…"
            McpConnectionStateUi.CONNECTED -> "已连接中继，等待主号请求"
            McpConnectionStateUi.ERROR -> "连接异常，详见审计日志"
        }

    private fun stateChip(p: CfTheme.Palette,
                          state: McpConnectionStateUi): View {
        val (label, bg, fg) = when (state) {
            McpConnectionStateUi.CONNECTED -> Triple("已连接",
                p.successContainer, p.onSuccessContainer)
            McpConnectionStateUi.CONNECTING -> Triple("连接中",
                p.warningContainer, p.onWarningContainer)
            McpConnectionStateUi.ERROR -> Triple("异常",
                p.errorContainer, p.onErrorContainer)
            McpConnectionStateUi.NOT_CONFIGURED -> Triple("未配置",
                p.warningContainer, p.onWarningContainer)
            McpConnectionStateUi.DISCONNECTED -> Triple("未连接",
                p.secondaryContainer, p.onSurfaceVariant)
            McpConnectionStateUi.DISABLED -> Triple("已关闭",
                p.secondaryContainer, p.onSurfaceVariant)
        }
        return CfTheme.chip(activity, p, label, bg, fg)
            .apply { tag = TAG_CONNECTION_STATE }
    }

    private fun auditRow(p: CfTheme.Palette,
                         entry: McpAuditEntryUi): View {
        val time = SimpleDateFormat("MM-dd HH:mm", Locale.US)
            .format(Date(entry.timestampMillis))
        return LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(CfTheme.dp(activity, 16), CfTheme.dp(activity, 12),
                CfTheme.dp(activity, 16), CfTheme.dp(activity, 12))
            addView(LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(CfTheme.text(activity,
                    "$time · ${entry.tool}", 14f, semibold = true,
                    color = p.onSurface),
                    LinearLayout.LayoutParams(0,
                        ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                if (entry.highRisk) {
                    addView(CfTheme.chip(activity, p, "高危",
                        p.errorContainer, p.onErrorContainer,
                        iconRes = R.drawable.ic_warning))
                    addView(View(activity), LinearLayout.LayoutParams(
                        CfTheme.dp(activity, 6), 1))
                }
                addView(CfTheme.text(activity, entry.outcome, 13f,
                    color = if (entry.highRisk) p.error
                    else p.onSurfaceVariant))
            })
            addView(CfTheme.text(activity,
                listOf(entry.accountLabel, entry.summary)
                    .filter { it.isNotBlank() }.joinToString(" · ")
                    .take(300),
                13f, color = p.onSurfaceVariant).apply {
                setPadding(0, CfTheme.dp(activity, 2), 0, 0)
            })
        }
    }

    private fun showPublicKey(title: String, publicKey: String,
                              fingerprint: String) {
        val p = palette
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(CfTheme.text(activity, publicKey, 13f,
                color = p.onSurface))
            if (fingerprint.isNotEmpty()) {
                addView(CfTheme.text(activity, "指纹：$fingerprint", 13f,
                    color = p.onSurfaceVariant).apply {
                    setPadding(0, CfTheme.dp(activity, 10), 0, 0)
                })
            }
            addView(CfTheme.text(activity,
                "把公钥发给主号粘贴，并逐字核对两边指纹一致。",
                13f, color = p.onSurfaceVariant).apply {
                setPadding(0, CfTheme.dp(activity, 10), 0, 0)
            })
        }
        CfDialogs.show(activity, p, title, content, listOf(
            CfDialogs.Action("关闭") { it.dismiss() },
            CfDialogs.Action("复制公钥", primary = true) { dialog ->
                copyText(title, publicKey)
                dialog.dismiss()
            },
        ))
    }

    private fun copyText(label: String, value: String) {
        if (value.isEmpty()) {
            CfSnack.show(activity, palette, "暂无可复制内容")
            return
        }
        val clipboard = activity.getSystemService(
            Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText(label, value))
        CfSnack.show(activity, palette, "已复制$label")
    }

    private fun header(p: CfTheme.Palette): LinearLayout =
        LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(
                    CfTheme.dp(activity, if (onBack == null) 16 else 8),
                    CfTheme.dp(activity, 12),
                    CfTheme.dp(activity, CfTheme.GUTTER),
                    CfTheme.dp(activity, 4))
                if (onBack != null) {
                    addView(CfWidgets.iconButton(activity, p,
                        R.drawable.ic_chevron_left, "返回") { onBack() })
                }
                addView(CfTheme.text(activity, "MCP 中继", 20f,
                    semibold = true, color = p.onSurface),
                    LinearLayout.LayoutParams(0,
                        ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            })
            addView(CfTheme.text(activity,
                "主号经中继请求本机操作 Cloudflare，默认关闭",
                13f, color = p.onSurfaceVariant).apply {
                setPadding(CfTheme.dp(activity, CfTheme.GUTTER), 0,
                    CfTheme.dp(activity, CfTheme.GUTTER), 0)
            })
        }

    /** Group card with hairline dividers inset 60dp between rows. */
    private fun group(rows: List<View>): FrameLayout {
        val p = palette
        val card = CfTheme.card(activity, p)
        rows.forEachIndexed { index, row ->
            if (index > 0) card.addView(CfTheme.divider(activity, p))
            card.addView(row)
        }
        return FrameLayout(activity).apply {
            setPadding(CfTheme.dp(activity, CfTheme.GUTTER), 0,
                CfTheme.dp(activity, CfTheme.GUTTER), 0)
            addView(card, LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT))
        }
    }

    private fun noteBlock(p: CfTheme.Palette, text: String): TextView =
        CfTheme.text(activity, text, 13f, color = p.onSurfaceVariant)
            .apply {
                setPadding(CfTheme.dp(activity, 16),
                    CfTheme.dp(activity, 12),
                    CfTheme.dp(activity, 16),
                    CfTheme.dp(activity, 12))
            }

    private fun confirmDialog(title: String, message: String,
                              confirmLabel: String, danger: Boolean,
                              onConfirm: () -> Unit) {
        val p = palette
        CfDialogs.show(activity, p, title,
            CfTheme.text(activity, message, 14f, color = p.onSurface),
            listOf(
                CfDialogs.Action("取消") { it.dismiss() },
                CfDialogs.Action(confirmLabel, primary = true,
                    danger = danger) { dialog ->
                    dialog.dismiss()
                    onConfirm()
                },
            ))
    }

    /**
     * Edit dialog (SettingsPage pattern); [onSave] returns an inline
     * error or null on success. Empty input is rejected inline unless
     * [allowEmpty].
     */
    private fun editText(title: String, initial: String, hint: String,
                         helper: String? = null,
                         inputType: Int = InputType.TYPE_CLASS_TEXT,
                         singleLine: Boolean = true,
                         allowEmpty: Boolean = false,
                         onSave: (String) -> String?) {
        val p = palette
        val field = CfWidgets.input(activity, p, hint, initial = initial,
            inputType = inputType, singleLine = singleLine)
        if (!singleLine) field.minLines = 2
        val error = CfWidgets.errorText(activity, p)
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(field)
            addView(error)
            if (helper != null) {
                addView(CfTheme.text(activity, helper, 13f,
                    color = p.onSurfaceVariant).apply {
                    setPadding(0, CfTheme.dp(activity, 10), 0, 0)
                })
            }
        }
        CfDialogs.show(activity, p, title, content, listOf(
            CfDialogs.Action("取消") { it.dismiss() },
            CfDialogs.Action("保存", primary = true) { dialog ->
                if (!allowEmpty &&
                    field.text.toString().trim().isEmpty()) {
                    CfWidgets.showError(error, "不能为空")
                    return@Action
                }
                val result = onSave(field.text.toString())
                if (result != null) {
                    CfWidgets.showError(error, result)
                    return@Action
                }
                dialog.dismiss()
            },
        ))
        field.requestFocus()
        field.setSelection(field.text.length)
    }

    companion object {
        const val TAG_ENABLED_SWITCH = "mcp-enabled-switch"
        const val TAG_CONNECTION_STATE = "mcp-connection-state"
        const val TAG_SECURITY_TOGGLE = "mcp-security-toggle"
        private const val MAX_AUDIT_ROWS = 50
    }
}
