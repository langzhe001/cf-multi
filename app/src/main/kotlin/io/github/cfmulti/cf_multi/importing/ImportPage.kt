package io.github.cfmulti.cf_multi.importing

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import io.github.cfmulti.cf_multi.R
import io.github.cfmulti.cf_multi.ui.CfDialogs
import io.github.cfmulti.cf_multi.ui.CfWidgets
import io.github.cfmulti.cf_multi.ui.ScrollPreserve
import io.github.cfmulti.cf_multi.ui.CfTheme
import java.util.concurrent.Executors

/**
 * Import page view: WebView 登录 / API Token·Global Key 预填 /
 * Cookie 导入 / 元数据导入导出（加密口令）. Pure Kotlin Views port of
 * Flutter lib/pages/import_page.dart; user-visible copy is copied exactly
 * (additions, from docs/import-research.md: the Google/passkey WebView
 * warning and the Global API Key route + full-access warning).
 *
 * Constructor contract for the coordinator / MainActivity:
 * ```
 * ImportPage(
 *     activity: Activity,
 *     accountStore: ImportAccountStore,   // adapter over core.AccountStore
 *     onDone: () -> Unit,                 // after a successful import route
 *     onOpenLogin: (accountId: String) -> Unit, // open dashboard login flow
 *     profileSink: ProfileCookieSink? = null,   // web.ProfileWebView adapter
 *     passphraseCrypto: PassphraseCrypto? = null, // core.PassphraseEnvelope
 *     tokenStore: ImportTokenStore? = null,       // core.ResourcesStore tokens.v1
 * )
 * ```
 * Without a sink/crypto the affected route explains it is not wired yet
 * instead of pretending to succeed (source behavior). Secrets typed here
 * are cleared on submit and on detach; the only persistence is the
 * explicit opt-in checkbox saving a verified API token into the
 * encrypted tokens.v1 store (default unsaved; a Global API Key is
 * hard-refused). When verification returns multiple Cloudflare
 * accounts the user picks one — the first is never auto-applied.
 * Call [refresh] when the account list may have changed and
 * [clearSecrets] when the page is hidden (source isActive=false rule).
 */

/**
 * Opt-in saved-token store for the import page (existing encrypted
 * `tokens.v1`, separate from account data). Implementations must
 * hard-refuse Global API Keys; the page additionally never offers
 * saving for the Global Key route. Token values must not be logged.
 */
interface ImportTokenStore {
    fun hasSavedToken(accountId: String): Boolean
    /** Save a verified API token for [accountId]. Throw on refusal. */
    fun saveToken(accountId: String, token: String)
    fun deleteToken(accountId: String)
}
class ImportPage(
    private val activity: Activity,
    private val accountStore: ImportAccountStore,
    private val onDone: () -> Unit,
    private val onOpenLogin: (accountId: String) -> Unit,
    private val profileSink: ProfileCookieSink? = null,
    private val passphraseCrypto: PassphraseCrypto? = null,
    private val tokenStore: ImportTokenStore? = null,
    private val httpGet: TokenHttpGet = CloudflareApiHttpClient,
    /** App palette (in-app theme mode wins over system night);
     *  null follows the system, for standalone/test construction. */
    private val paletteProvider: (() -> CfTheme.Palette)? = null,
) : ScrollView(activity) {

    private val handlers: ImportHandlers? =
        if (profileSink != null && passphraseCrypto != null) {
            ImportHandlers(accountStore, profileSink, passphraseCrypto, httpGet)
        } else null

    // Palette re-read per access so a rebuilt page follows the
    // in-app theme mode; the old system-uiMode-only read left this
    // page light under an in-app dark theme (and vice versa).
    private val palette: CfTheme.Palette
        get() = paletteProvider?.invoke() ?: CfTheme.palette(
            (activity.resources.configuration.uiMode and
                Configuration.UI_MODE_NIGHT_MASK) ==
                Configuration.UI_MODE_NIGHT_YES)
    private val ink: Int get() = palette.onSurface
    private val inkMuted: Int get() = palette.onSurfaceVariant
    private val cardBg: Int get() = palette.surfaceLowest
    private val fieldBg: Int get() = palette.surfaceContainer
    private val accent: Int get() = palette.primary
    private val onAccent: Int get() = palette.onPrimary

    private var selectedAccountId: String? = null
    private var fallbackNoticeShown = false
    private var openRoute = 0
    private var busy = false
    private var cookieFormat = CookieFormat.AUTO
    private var detectedFormat: CookieFormat? = null
    private var credentialKind = ApiCredentialKind.API_TOKEN

    /** Routes whose 安全说明 is expanded; all collapsed by default. */
    private val expandedSecurity = mutableSetOf<Int>()
    private var showToken = false

    /** Opt-in only; default unsaved, reset after every submit/leave. */
    private var saveTokenOptIn = false

    private val executor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())
    private var detectRunnable: Runnable? = null

    private lateinit var root: LinearLayout
    private var tokenField: EditText? = null
    private var globalEmailField: EditText? = null
    private var cookieField: EditText? = null
    private var exportPassField: EditText? = null
    private var importPassField: EditText? = null
    private var metadataField: EditText? = null
    private var detectedLabel: TextView? = null

    init {
        isFillViewport = true
        setBackgroundColor(palette.surface)
        rebuild()
    }

    override fun onDetachedFromWindow() {
        clearSecrets()
        super.onDetachedFromWindow()
    }

    /** Re-read the account list and re-render (call when shown again). */
    fun refresh() {
        rebuild()
    }

    /** Leaving the tab clears secret inputs (source isActive rule). */
    fun clearSecrets() {
        tokenField?.setText("")
        globalEmailField?.setText("")
        cookieField?.setText("")
        exportPassField?.setText("")
        importPassField?.setText("")
        showToken = false
        saveTokenOptIn = false
        detectedFormat = null
    }

    // --- account selection ---------------------------------------------------

    private fun selectedAccount(accounts: List<ImportAccountRef>): ImportAccountRef? {
        if (accounts.isEmpty()) return null
        accounts.firstOrNull { it.id == selectedAccountId }?.let { return it }
        val activeId = accountStore.activeAccountId()
        accounts.firstOrNull { it.id == activeId }?.let { return it }
        return accounts.first()
    }

    // --- rendering -------------------------------------------------------------

    private fun rebuild() {
        // This page IS the ScrollView; rebuilding its child must
        // not lose scrollY (method/security folds land here).
        val savedScrollY = scrollY
        // Preserve in-progress secret input across expand/collapse renders.
        val saved = mapOf(
            "token" to (tokenField?.text?.toString() ?: ""),
            "email" to (globalEmailField?.text?.toString() ?: ""),
            "cookie" to (cookieField?.text?.toString() ?: ""),
            "exportPass" to (exportPassField?.text?.toString() ?: ""),
            "importPass" to (importPassField?.text?.toString() ?: ""),
            "metadata" to (metadataField?.text?.toString() ?: ""),
        )
        removeAllViews()
        root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, 0, dp(CfTheme.BOTTOM_BAR_CLEARANCE_DP))
        }
        addView(root, LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ))

        val accounts = accountStore.accounts()
        val selected = selectedAccount(accounts)
        // If the previously selected account was deleted, selection falls
        // back with a notice — importing into the wrong account's
        // isolated space must not happen quietly.
        if (selectedAccountId != null &&
            accounts.none { it.id == selectedAccountId } &&
            selected != null && !fallbackNoticeShown
        ) {
            fallbackNoticeShown = true
            val fallbackName = selected.name
            mainHandler.post {
                selectedAccountId = null
                notice("原目标账号已被删除，已切换为「$fallbackName」，请确认后再导入")
            }
        }

        root.addView(pageTitle("导入"))
        root.addView(sectionHeader("目标账号", "下面的登录方式都会写入所选账号的隔离空间。"))
        root.addView(accountPickerCard(accounts, selected))
        root.addView(sectionHeader("登录方式",
            "按推荐顺序排列，不确定就选第一种；" +
                "点开任意一种看优缺点与步骤。"))
        root.addView(webLoginCard(selected))
        root.addView(tokenCard(selected, saved))
        root.addView(cookieCard(selected, saved))
        root.addView(metadataCard(saved))
        ScrollPreserve.restore(this, savedScrollY)
    }

    private fun accountPickerCard(
        accounts: List<ImportAccountRef>,
        selected: ImportAccountRef?,
    ): View {
        val card = card()
        if (accounts.isEmpty() || selected == null) {
            card.setPadding(dp(16), dp(14), dp(16), dp(14))
            card.addView(titleText("还没有账号"))
            card.addView(bodyText("先在「账号」页添加一个账号，再回来导入。"))
        } else {
            val row = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(16), dp(8), dp(16), dp(8))
                isClickable = true
                setOnClickListener {
                    val names = accounts.map {
                        "${it.name}（${it.loginStateLabel}）"
                    }.toTypedArray()
                    pickDialog("目标账号", names) { which ->
                        selectedAccountId = accounts[which].id
                        fallbackNoticeShown = false
                        rebuild()
                    }
                }
            }
            row.addView(avatarDisc(selected.name))
            row.addView(TextView(activity).apply {
                text = selected.name
                textSize = 16f
                setTextColor(ink)
                maxLines = 1
                layoutParams = LinearLayout.LayoutParams(0, -2, 1f).apply {
                    leftMargin = dp(10)
                }
            })
            row.addView(chip(selected.loginStateLabel))
            row.addView(CfWidgets.icon(activity,
                R.drawable.ic_expand_more, inkMuted, 20).apply {
                layoutParams = LinearLayout.LayoutParams(dp(28), dp(28))
            })
            card.addView(row)
        }
        return gutterWrap(card)
    }

    private fun webLoginCard(selected: ImportAccountRef?): View =
        routeCard(
            0, "WebView 登录", "在隔离的内置浏览器里登录 Cloudflare 控制台",
            badge = "推荐", recommended = true,
            guide = RouteGuide(
                pros = "不用粘贴任何凭据，直接在该账号的隔离空间里登录，" +
                    "登录状态与其他账号互不影响。",
                cons = "Google 登录会被 Google 拦截（disallowed_useragent），" +
                    "passkey / 安全密钥二次验证也无法在内置浏览器完成；" +
                    "这类账号改用 Cookie 导入，或先设置密码再用邮箱密码登录。",
                steps = listOf(
                    "确认上方目标账号无误",
                    "点「打开控制台登录」",
                    "在控制台完成登录，遇到验证按页面提示完成",
                    "返回后确认该账号显示已登录",
                ),
            ),
        ) { body ->
            body.addView(securityBlock(0, listOf(
                "推荐方式。登录状态只保存在该账号自己的空间里，与其他账号互不影响；遇到验证时按页面提示完成即可。",
                "注意：Google 登录在内置浏览器中会被 Google 拦截（disallowed_useragent），" +
                    "passkey / 安全密钥二次验证在内置浏览器中也无法完成；这类账号请改用 Cookie 导入，" +
                    "或先为账号设置密码再用邮箱密码登录。",
            )))
            body.addView(spacer(12))
            body.addView(primaryButton("打开控制台登录", selected != null && !busy) {
                val account = selected ?: return@primaryButton
                try {
                    onOpenLogin(account.id)
                } catch (error: Exception) {
                    notice("打开失败：$error")
                }
            })
        }

    private fun tokenCard(
        selected: ImportAccountRef?,
        saved: Map<String, String>,
    ): View = routeCard(
        1, "API Token 预填",
        "验证 Token 并预填邮箱 / Account ID，默认不保存 Token、不等于登录",
        badge = "仅预填 · 不等于登录",
        guide = RouteGuide(
            pros = "用权限最小的 Token 验证身份，自动预填邮箱与 " +
                "Account ID；返回多个账号时由你手动选择，不会自动取第一个。",
            cons = "不等于登录，之后仍需 WebView 登录或 Cookie 导入；" +
                "Global API Key 拥有账号全部权限且无法限权，能不用就不用。",
            steps = listOf(
                "选择 API Token（优先）或 Global API Key",
                "粘贴凭据，不要带 Bearer 前缀",
                "需要时勾选加密保存（仅 API Token 可保存）",
                "点「验证并预填」，多账号时手动选择",
                "再用 WebView 登录或 Cookie 导入完成登录",
            ),
        ),
    ) { body ->
        body.addView(segmented(
            listOf("API Token", "Global API Key"),
            if (credentialKind == ApiCredentialKind.API_TOKEN) 0 else 1,
        ) { index ->
            credentialKind = if (index == 0) {
                ApiCredentialKind.API_TOKEN
            } else ApiCredentialKind.GLOBAL_KEY
            showToken = false
            // Saving is API-token-only; switching routes drops opt-in.
            saveTokenOptIn = false
            rebuild()
        })
        body.addView(spacer(12))
        if (credentialKind == ApiCredentialKind.GLOBAL_KEY) {
            globalEmailField = field(
                label = "账号邮箱",
                hint = "Global API Key 对应的 Cloudflare 账号邮箱",
                secret = false,
                initial = saved["email"] ?: "",
            )
            body.addView(globalEmailField)
            body.addView(spacer(8))
        }
        tokenField = field(
            label = if (credentialKind == ApiCredentialKind.API_TOKEN) {
                "API Token"
            } else "Global API Key",
            hint = if (credentialKind == ApiCredentialKind.API_TOKEN) {
                "粘贴 Token，不要带 Bearer 前缀"
            } else "粘贴 Global API Key，不要带任何前缀",
            secret = !showToken,
            initial = saved["token"] ?: "",
        )
        body.addView(tokenField)
        body.addView(textButton(if (showToken) "隐藏" else "显示") {
            showToken = !showToken
            rebuild()
        })
        body.addView(securityBlock(1, listOf(
            if (credentialKind == ApiCredentialKind.API_TOKEN) {
                "Token 只在内存中用于本次验证，验证后立即清除输入框；默认不落盘、" +
                    "不等于 Dashboard 登录；登录仍需 WebView 登录或 Cookie 导入。" +
                    "请使用权限最小的 Token。验证返回多个 Cloudflare 账号时需手动选择，" +
                    "不会自动取第一个。"
            } else {
                "Global API Key 拥有账号全部权限且无法限权，风险远高于 API Token；" +
                    "能用权限最小的 API Token 就不要用它。它同样只在内存中用于本次验证，验证后立即清除，" +
                    "不落盘、不等于 Dashboard 登录；登录仍需 WebView 登录或 Cookie 导入。"
            },
        )))
        body.addView(spacer(8))
        // Opt-in save entry: unchecked by default, API token only.
        val isApiToken = credentialKind == ApiCredentialKind.API_TOKEN
        body.addView(CheckBox(activity).apply {
            tag = TAG_SAVE_TOKEN
            text = "加密保存 Token 以便刷新（tokens.v1）"
            textSize = 14f
            setTextColor(ink)
            isChecked = isApiToken && saveTokenOptIn
            isEnabled = !busy && isApiToken && tokenStore != null &&
                selected != null
            setOnCheckedChangeListener { _, checked ->
                saveTokenOptIn = checked && isApiToken
            }
        })
        body.addView(bodyText(
            when {
                !isApiToken ->
                    "Global API Key 禁止保存（硬拒绝）：只能本次内存验证，不落盘。" +
                        "如需保存以便刷新，请改用权限最小的 API Token。"
                tokenStore == null ->
                    "Token 保存尚未接线，当前只能本次验证、不保存。"
                else ->
                    "默认不保存。勾选后，验证通过的 Token 会加密保存到 tokens.v1" +
                        "（与账号数据分离），供资源页刷新，可随时删除。"
            },
        ))
        val savedForSelected = selected != null && tokenStore != null &&
            try {
                tokenStore.hasSavedToken(selected.id)
            } catch (e: Exception) {
                false
            }
        if (savedForSelected && selected != null) {
            body.addView(spacer(8))
            body.addView(bodyText("此账号已保存加密 Token（tokens.v1）。"))
            body.addView(outlineButton("删除已保存 Token", !busy) {
                confirmDeleteSavedToken(selected)
            }.apply { tag = TAG_DELETE_SAVED_TOKEN })
        }
        body.addView(spacer(12))
        body.addView(primaryButton("验证并预填", selected != null && !busy) {
            if (selected != null) submitToken(selected)
        })
    }

    private fun cookieCard(
        selected: ImportAccountRef?,
        saved: Map<String, String>,
    ): View = routeCard(
        2, "Cookie 导入", "粘贴 JSON / Netscape / Header 格式的 Cookie",
        badge = "Google / passkey 账号适用",
        guide = RouteGuide(
            pros = "适合 Google 登录或 passkey 账号；支持 JSON / " +
                "Netscape / Header 三种常见导出格式，可自动识别。",
            cons = "Cookie 等同于登录凭据，来源必须可信；" +
                "Cookie 过期后需要重新导入。",
            steps = listOf(
                "在自己的浏览器登录 Cloudflare 并导出 Cookie",
                "确认上方目标账号无误",
                "选择格式（或保持自动识别）并粘贴 Cookie 内容",
                "点「导入 Cookie」",
            ),
        ),
    ) { body ->
        body.addView(segmented(
            CookieFormat.entries.map { it.label },
            CookieFormat.entries.indexOf(cookieFormat),
        ) { index ->
            cookieFormat = CookieFormat.entries[index]
            rebuild()
        })
        body.addView(spacer(12))
        cookieField = field(
            label = "Cookie 内容",
            hint = "JSON 数组、Netscape 导出文本，或 name=value; ...",
            secret = false,
            initial = saved["cookie"] ?: "",
            minLines = 4,
            maxLines = 8,
            monospace = true,
        )
        cookieField?.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) {
                // Debounce: detection parses the whole paste; per-keystroke
                // on a large export janks.
                detectRunnable?.let { mainHandler.removeCallbacks(it) }
                val value = s?.toString() ?: ""
                if (value.trim().isEmpty()) {
                    detectedFormat = null
                    return
                }
                val runnable = Runnable {
                    // Update only the label: rebuilding would drop focus
                    // and cursor position mid-paste.
                    detectedFormat = detectCookieFormat(value)
                    detectedLabel?.text = detectedFormat?.let { "识别为：${it.label}" }
                        ?: "支持浏览器扩展导出的三种常见格式。"
                }
                detectRunnable = runnable
                mainHandler.postDelayed(runnable, 300)
            }
        })
        body.addView(cookieField)
        body.addView(spacer(8))
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        detectedLabel = TextView(activity).apply {
            text = detectedFormat?.let { "识别为：${it.label}" }
                ?: "支持浏览器扩展导出的三种常见格式。"
            textSize = 13f
            setTextColor(inkMuted)
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
        }
        row.addView(detectedLabel)
        row.addView(textButton("从剪贴板粘贴") { pasteCookies() })
        body.addView(row)
        body.addView(spacer(4))
        body.addView(securityBlock(2, listOf(
            "Cookie 等同于登录凭据：只粘贴你自己浏览器导出的内容，" +
                "不要从不可信来源粘贴，也不要分享给他人。" +
                "导入后只写入上方所选账号的隔离空间。",
        )))
        body.addView(spacer(4))
        body.addView(primaryButton("导入 Cookie", selected != null && !busy) {
            if (selected != null) submitCookies(selected)
        })
    }

    private fun metadataCard(saved: Map<String, String>): View = routeCard(
        3, "元数据导入 / 导出", "账号清单加密备份，口令保护，不含登录凭据",
        badge = "仅备份清单 · 不含凭据",
        guide = RouteGuide(
            pros = "把账号清单加密备份，或迁移到另一台设备，口令保护。",
            cons = "不包含 Cookie、Token 或密码，不能代替登录；" +
                "导入是整表替换，不在清单里的账号会被删除" +
                "（导入前有确认弹窗）。",
            steps = listOf(
                "导出：设置至少 12 位口令，点「加密导出并复制」并妥善保存",
                "导入：粘贴之前导出的加密文本",
                "导入：输入导出时设置的口令，点「解密并导入」",
                "导入后仍需逐个账号重新登录",
            ),
        ),
    ) { body ->
        body.addView(securityBlock(3, listOf(
            "导出内容只有账号名称、颜色、邮箱提示与 Account ID，不包含 Cookie、Token 或密码。文件用你设置的口令加密。",
        )))
        body.addView(spacer(12))
        body.addView(subHead("导出备份"))
        body.addView(spacer(12))
        exportPassField = field(
            label = "导出口令",
            hint = "至少 12 位，请自行妥善保管",
            secret = true,
            initial = saved["exportPass"] ?: "",
        )
        body.addView(exportPassField)
        body.addView(spacer(12))
        body.addView(outlineButton("加密导出并复制", !busy) { exportMetadata() })
        body.addView(spacer(20))
        body.addView(subHead("导入备份"))
        body.addView(spacer(8))
        metadataField = field(
            label = "待导入的元数据",
            hint = "粘贴之前导出的加密文本",
            secret = false,
            initial = saved["metadata"] ?: "",
            minLines = 3,
            maxLines = 6,
            monospace = true,
        )
        body.addView(metadataField)
        body.addView(spacer(12))
        importPassField = field(
            label = "导入口令",
            hint = "导出时设置的口令",
            secret = true,
            initial = saved["importPass"] ?: "",
        )
        body.addView(importPassField)
        body.addView(spacer(12))
        body.addView(primaryButton("解密并导入", !busy) { importMetadata() })
    }

    // --- actions -----------------------------------------------------------------

    private fun notice(message: String) {
        // Account names / error text are interpolated; cap the length.
        val text = if (message.length > 140) message.substring(0, 140) + "…" else message
        Toast.makeText(activity, text, Toast.LENGTH_LONG).show()
    }

    private fun runAsync(action: () -> String?, after: () -> Unit = {}) {
        if (busy) return
        busy = true
        rebuild()
        executor.execute {
            var message: String? = null
            var failure: Exception? = null
            try {
                message = action()
            } catch (e: Exception) {
                failure = e
            }
            mainHandler.post {
                busy = false
                after()
                rebuild()
                when {
                    failure != null -> notice("操作失败：${failure.message ?: failure}")
                    message != null -> notice(message)
                }
            }
        }
    }

    private fun submitToken(account: ImportAccountRef) {
        val token = tokenField?.text?.toString()?.trim() ?: ""
        if (token.isEmpty()) {
            notice(
                if (credentialKind == ApiCredentialKind.API_TOKEN) {
                    "请先粘贴 API Token"
                } else "请先粘贴 Global API Key",
            )
            return
        }
        val email = globalEmailField?.text?.toString()?.trim() ?: ""
        if (credentialKind == ApiCredentialKind.GLOBAL_KEY && email.isEmpty()) {
            notice("请先填写账号邮箱")
            return
        }
        if (busy) return
        val kind = credentialKind
        // Hard refusal, second line behind the disabled checkbox: a
        // Global API Key is never saved, even if opt-in state leaked.
        val optIn = saveTokenOptIn && kind == ApiCredentialKind.API_TOKEN
        if (saveTokenOptIn && kind == ApiCredentialKind.GLOBAL_KEY) {
            notice("Global API Key 禁止保存，已拒绝保存；仅做本次验证")
        }
        busy = true
        rebuild()
        executor.execute {
            var outcome: TokenVerifyOutcome? = null
            var failure: Exception? = null
            try {
                outcome = verifyCredential(kind, email, token)
            } catch (e: Exception) {
                failure = e
            }
            mainHandler.post {
                // Clear only what was submitted; never eat newer input.
                if (tokenField?.text?.toString()?.trim() == token) {
                    tokenField?.setText("")
                }
                showToken = false
                val verified = outcome
                when {
                    failure != null || verified == null -> {
                        busy = false
                        saveTokenOptIn = false
                        rebuild()
                        notice("操作失败：${failure?.message ?: failure}")
                    }
                    verified.accounts.size > 1 -> {
                        // Never auto-apply the first account.
                        showCfAccountPicker(verified.accounts) { chosen ->
                            if (chosen == null) {
                                busy = false
                                saveTokenOptIn = false
                                rebuild()
                                notice("已取消选择，未预填，也未保存 Token")
                            } else {
                                applyPrefillAsync(
                                    account, verified.email, chosen,
                                    kind, token, optIn)
                            }
                        }
                    }
                    else -> applyPrefillAsync(
                        account, verified.email,
                        verified.accounts.firstOrNull(), kind, token, optIn)
                }
            }
        }
    }

    private class TokenVerifyOutcome(
        val email: String?,
        val accounts: List<CfAccountRef>,
    )

    /**
     * Verify + collect prefill metadata. Blocking; call off-main.
     * Prefill fetches are best-effort (a scoped token may not read
     * /accounts or /user — that degrades prefill, not verification),
     * but every returned account is kept for the picker.
     */
    private fun verifyCredential(
        kind: ApiCredentialKind,
        email: String,
        token: String,
    ): TokenVerifyOutcome {
        val session = TokenImportSession().apply { setToken(token) }
        try {
            val verifiedEmail: String?
            val accounts: List<CfAccountRef>
            if (kind == ApiCredentialKind.API_TOKEN) {
                val verification = verifyApiToken(session.requireToken(), httpGet)
                if (!verification.isActive) {
                    val detail = verification.errors.ifEmpty {
                        listOf("status=${verification.status ?: "unknown"}")
                    }.joinToString("; ")
                    throw IllegalStateException("API Token 验证未通过：$detail")
                }
                accounts = fetchCfAccounts {
                    buildAccountsListRequest(session.requireToken())
                }
                verifiedEmail = try {
                    val response = httpGet.get(
                        buildUserRequest(session.requireToken()))
                    parseCfUserEmail(response.statusCode, response.body)
                } catch (e: Exception) {
                    null
                }
            } else {
                val userResponse = httpGet.get(
                    buildGlobalKeyUserRequest(email, session.requireToken()))
                verifiedEmail = parseCfUserEmail(
                    userResponse.statusCode, userResponse.body,
                ) ?: throw IllegalStateException(
                    "Global API Key 验证未通过（HTTP ${userResponse.statusCode}）",
                )
                accounts = fetchCfAccounts {
                    buildGlobalKeyAccountsRequest(email, session.requireToken())
                }
            }
            return TokenVerifyOutcome(verifiedEmail, accounts)
        } finally {
            session.clear()
        }
    }

    private fun fetchCfAccounts(
        request: () -> ApiRequestSpec,
    ): List<CfAccountRef> = try {
        val response = httpGet.get(request())
        if (response.statusCode == 200) {
            parseAccountsList(response.body).distinctBy { it.id }
        } else {
            emptyList()
        }
    } catch (e: Exception) {
        emptyList()
    }

    /** Picker for multiple Cloudflare accounts; cancel applies nothing. */
    private fun showCfAccountPicker(
        accounts: List<CfAccountRef>,
        onChosen: (CfAccountRef?) -> Unit,
    ) {
        val labels = accounts.map { cf ->
            val name = cf.name.ifBlank { cf.id }
            "$name（…${cf.id.takeLast(6)}）"
        }.toTypedArray()
        var delivered = false
        fun deliver(chosen: CfAccountRef?) {
            if (delivered) return
            delivered = true
            onChosen(chosen)
        }
        pickDialog("选择 Cloudflare 账号", labels,
            onCancel = { deliver(null) }) { which -> deliver(accounts[which]) }
    }


    /** Palette-following list picker (platform AlertDialog follows the
     *  system theme, not the in-app palette). */
    private fun pickDialog(title: String, items: Array<String>,
                           onCancel: (() -> Unit)? = null,
                           onPick: (Int) -> Unit) {
        val list = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        var dialogRef: android.app.Dialog? = null
        items.forEachIndexed { index, label ->
            list.addView(TextView(activity).apply {
                text = label
                textSize = 15f
                setTextColor(ink)
                setPadding(dp(8), dp(12), dp(8), dp(12))
                isClickable = true
                setOnClickListener {
                    dialogRef?.dismiss()
                    onPick(index)
                }
            })
        }
        val actions = if (onCancel != null) listOf(
            CfDialogs.Action("取消") { it.dismiss(); onCancel() }
        ) else emptyList()
        dialogRef = CfDialogs.show(activity, palette, title, list, actions)
        if (onCancel != null) {
            dialogRef?.setOnCancelListener { onCancel() }
        }
    }


    private fun confirmDialog(title: String, message: String,
                              positive: String, danger: Boolean = false,
                              onCancel: (() -> Unit)? = null,
                              onPositive: () -> Unit) {
        val body = TextView(activity).apply {
            text = message
            textSize = 14f
            setTextColor(inkMuted)
        }
        CfDialogs.show(activity, palette, title, body, listOf(
            CfDialogs.Action("取消") { it.dismiss(); onCancel?.invoke() },
            CfDialogs.Action(positive, primary = !danger, danger = danger) {
                it.dismiss(); onPositive()
            },
        ))
    }

    private fun applyPrefillAsync(
        account: ImportAccountRef,
        email: String?,
        chosen: CfAccountRef?,
        kind: ApiCredentialKind,
        token: String,
        optIn: Boolean,
    ) {
        executor.execute {
            var message: String? = null
            var failure: Exception? = null
            try {
                accountStore.applyTokenPrefill(account.id, email, chosen?.id)
                message = prefillMessage(account, chosen, kind, token, optIn)
            } catch (e: Exception) {
                failure = e
            }
            mainHandler.post {
                busy = false
                saveTokenOptIn = false
                rebuild()
                if (failure != null) {
                    notice("操作失败：${failure.message ?: failure}")
                } else {
                    notice(message ?: "已验证并预填")
                    onDone()
                }
            }
        }
    }

    /**
     * Save-on-opt-in happens only after successful verification and
     * prefill. A save refusal (e.g. a cfk_-shaped Global Key pasted as
     * a token, refused by the store) is reported without undoing the
     * prefill, and never echoes the credential.
     */
    private fun prefillMessage(
        account: ImportAccountRef,
        chosen: CfAccountRef?,
        kind: ApiCredentialKind,
        token: String,
        optIn: Boolean,
    ): String {
        val base = "已为「${account.name}」验证并预填" +
            (chosen?.let { "（${it.name.ifBlank { it.id }}）" } ?: "") +
            "，未登录"
        if (!optIn) return "$base（未保存 Token）"
        if (kind == ApiCredentialKind.GLOBAL_KEY) {
            return "$base（Global API Key 禁止保存，已拒绝保存）"
        }
        val store = tokenStore
            ?: return "$base（Token 保存尚未接线，未保存）"
        return try {
            store.saveToken(account.id, token)
            "$base（Token 已加密保存到 tokens.v1）"
        } catch (e: Exception) {
            if (token.startsWith("cfk_")) {
                "$base（疑似 Global API Key，禁止保存，已拒绝保存）"
            } else {
                "$base（Token 保存失败，未保存）"
            }
        }
    }

    private fun confirmDeleteSavedToken(account: ImportAccountRef) {
        val store = tokenStore ?: return
        confirmDialog(
            "删除已保存 Token",
            "删除「${account.name}」已加密保存的 Token（tokens.v1）？" +
                "之后刷新资源需要重新输入 Token。账号与登录状态不受影响。",
            "删除", danger = true,
        ) {
            try {
                store.deleteToken(account.id)
                notice("已删除「${account.name}」保存的 Token")
            } catch (e: Exception) {
                notice("删除失败，未删除已保存 Token")
            }
            rebuild()
        }
    }

    private fun pasteCookies() {
        val clipboard = activity.getSystemService(Context.CLIPBOARD_SERVICE)
            as ClipboardManager
        val text = clipboard.primaryClip
            ?.takeIf { it.itemCount > 0 }
            ?.getItemAt(0)?.coerceToText(activity)?.toString() ?: ""
        if (text.isEmpty()) {
            notice("剪贴板里没有文本")
            return
        }
        cookieField?.setText(text)
        detectedFormat = detectCookieFormat(text)
        rebuild()
    }

    private fun submitCookies(account: ImportAccountRef) {
        val raw = cookieField?.text?.toString()?.trim() ?: ""
        if (raw.isEmpty()) {
            notice("请先粘贴 Cookie 内容")
            return
        }
        val format = if (cookieFormat == CookieFormat.AUTO) {
            detectCookieFormat(raw)
        } else cookieFormat
        if (format == CookieFormat.AUTO) {
            notice("无法识别 Cookie 格式，请手动选择格式后重试")
            return
        }
        val h = handlers
        if (h == null) {
            notice("Cookie 注入尚未接入原生层，未导入")
            return
        }
        runAsync(
            action = {
                h.applyCookies(account.id, raw, format)
                "已为「${account.name}」导入 Cookie（${format.label}）"
            },
            after = {
                if (cookieField?.text?.toString()?.trim() == raw) {
                    cookieField?.setText("")
                    detectedFormat = null
                }
                onDone()
            },
        )
    }

    private fun exportMetadata() {
        val passphrase = exportPassField?.text?.toString() ?: ""
        if (passphrase.length < 12 || passphrase.trim().isEmpty()) {
            notice("导出口令至少 12 位")
            return
        }
        val h = handlers
        if (h == null) {
            notice("元数据导出尚未接入持久化层")
            exportPassField?.setText("")
            return
        }
        runAsync(
            action = {
                val payload = h.exportMetadataEncrypted(passphrase)
                if (payload.isEmpty()) {
                    "导出失败：没有生成内容"
                } else {
                    mainHandler.post {
                        val clipboard = activity.getSystemService(
                            Context.CLIPBOARD_SERVICE,
                        ) as ClipboardManager
                        // Sensitive + 15s auto-clear (encrypted payload).
                        io.github.cfmulti.cf_multi.ui.VaultClipboard
                            .copySensitive(activity, "cf-multi metadata", payload)
                    }
                    "加密元数据已复制到剪贴板"
                }
            },
            after = { exportPassField?.setText("") },
        )
    }

    private fun importMetadata() {
        val payload = metadataField?.text?.toString()?.trim() ?: ""
        val passphrase = importPassField?.text?.toString() ?: ""
        if (payload.isEmpty()) {
            notice("请先粘贴待导入的元数据")
            return
        }
        if (passphrase.isEmpty()) {
            notice("请输入导入口令")
            return
        }
        val h = handlers
        if (h == null) {
            notice("元数据导入尚未接入持久化层")
            importPassField?.setText("")
            return
        }
        confirmDialog(
            "导入将替换全部账号",
            "导入是整表替换：现有账号清单会被导入内容取代，" +
                "不在导入清单里的账号，其隔离浏览器空间（含 Cookie）会被删除。" +
                "同 ID 账号保留原有登录空间。确定继续吗？",
            "确定导入", danger = true,
            onCancel = {
                // Cancelled: passphrase does not linger; payload stays.
                importPassField?.setText("")
            },
        ) {
            runAsync(
                action = {
                    h.importMetadataEncrypted(payload, passphrase)
                    "元数据导入完成"
                },
                after = {
                    metadataField?.setText("")
                    importPassField?.setText("")
                    selectedAccountId = null
                    onDone()
                },
            )
        }
    }

    // --- small view helpers -------------------------------------------------------

    private fun dp(v: Int): Int = (v * activity.resources.displayMetrics.density).toInt()

    private fun pageTitle(text: String): View = TextView(activity).apply {
        this.text = text
        textSize = 22f
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        setTextColor(ink)
        setPadding(dp(16), dp(16), dp(16), 0)
    }

    private fun sectionHeader(title: String, subtitle: String?): View =
        LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(24), dp(16), dp(8))
            addView(TextView(activity).apply {
                text = title
                textSize = 13f
                typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                setTextColor(inkMuted)
            })
            if (subtitle != null) {
                addView(TextView(activity).apply {
                    text = subtitle
                    textSize = 13f
                    setTextColor(inkMuted)
                    setPadding(0, dp(2), 0, 0)
                })
            }
        }

    private fun card(): LinearLayout = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        background = GradientDrawable().apply {
            cornerRadius = dp(16).toFloat()
            setColor(cardBg)
        }
    }

    private fun gutterWrap(view: View): View = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(16), 0, dp(16), dp(10))
        addView(view, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ))
    }

    /** Tutorial copy for one import route: pros / cons / steps. */
    private data class RouteGuide(
        val pros: String,
        val cons: String,
        val steps: List<String>,
    )

    /**
     * One numbered import method. Header carries the method number,
     * title, badge (推荐 stands out; the rest are neutral) and an
     * expand chevron. The expanded body starts with the tutorial
     * guide, then the route's own controls ([body], handlers
     * unchanged).
     */
    private fun routeCard(
        index: Int,
        title: String,
        subtitle: String,
        badge: String,
        guide: RouteGuide,
        recommended: Boolean = false,
        body: (LinearLayout) -> Unit,
    ): View {
        val open = openRoute == index
        val card = card()
        val header = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(14))
            isClickable = true
            isFocusable = true
            tag = "import-route-$index"
            contentDescription =
                if (open) "收起$title" else "展开$title"
            setOnClickListener {
                // Accordion rebuild is unavoidable (only the open
                // route's secret fields exist), so anchor on this
                // header: opening a lower route closes the one
                // above and plain scrollY would shift it away.
                val anchor = ScrollPreserve.captureAnchor(it)
                clearFocus()
                if (open || index != 1) showToken = false
                openRoute = if (open) -1 else index
                rebuild()
                ScrollPreserve.restoreAnchor(this@ImportPage, anchor)
            }
        }
        header.addView(numberDisc(index + 1, active = open))
        header.addView(View(activity), LinearLayout.LayoutParams(dp(12), 1))
        val texts = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
        }
        texts.addView(LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(titleText(title))
            addView(View(activity), LinearLayout.LayoutParams(dp(8), 1))
            addView(CfTheme.chip(activity, palette, badge,
                fill = if (recommended) {
                    palette.successContainer
                } else {
                    palette.secondaryContainer
                },
                fg = if (recommended) {
                    palette.onSuccessContainer
                } else {
                    palette.onSurfaceVariant
                }))
        })
        texts.addView(TextView(activity).apply {
            text = subtitle
            textSize = 13f
            setTextColor(inkMuted)
            setPadding(0, dp(2), 0, 0)
        })
        header.addView(texts)
        header.addView(CfWidgets.icon(activity,
            R.drawable.ic_expand_more, inkMuted, 20).apply {
            rotation = if (open) 180f else 0f
            layoutParams = LinearLayout.LayoutParams(dp(28), dp(28))
        })
        card.addView(header)
        if (open) {
            val bodyLayout = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(16), 0, dp(16), dp(16))
            }
            bodyLayout.addView(guideBlock(guide))
            bodyLayout.addView(View(activity).apply {
                setBackgroundColor(palette.hairline)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, dp(1)).apply {
                    topMargin = dp(12)
                    bottomMargin = dp(12)
                }
            })
            body(bodyLayout)
            card.addView(bodyLayout)
        }
        return gutterWrap(card)
    }

    /** 优点 / 注意 / 编号步骤 tutorial block above a route's controls. */
    private fun guideBlock(guide: RouteGuide): View =
        LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(guideRow(R.drawable.ic_check_circle, "优点",
                guide.pros, accent))
            addView(spacer(8))
            addView(guideRow(R.drawable.ic_warning, "注意",
                guide.cons, palette.onWarningContainer))
            addView(spacer(12))
            addView(subHead("步骤"))
            guide.steps.forEachIndexed { i, step ->
                addView(spacer(8))
                addView(LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    addView(numberDisc(i + 1, active = false, sizeDp = 22))
                    addView(View(activity),
                        LinearLayout.LayoutParams(dp(10), 1))
                    addView(TextView(activity).apply {
                        text = step
                        textSize = 13f
                        setTextColor(ink)
                        layoutParams =
                            LinearLayout.LayoutParams(0, -2, 1f)
                    })
                })
            }
        }

    private fun guideRow(iconRes: Int, label: String, text: String,
                         iconTint: Int): View =
        LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(CfWidgets.icon(activity, iconRes, iconTint, 18))
            addView(View(activity), LinearLayout.LayoutParams(dp(10), 1))
            addView(LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
                addView(TextView(activity).apply {
                    this.text = label
                    textSize = 13f
                    typeface = Typeface.create(
                        Typeface.DEFAULT, Typeface.BOLD)
                    setTextColor(ink)
                })
                addView(TextView(activity).apply {
                    this.text = text
                    textSize = 13f
                    setTextColor(inkMuted)
                    setPadding(0, dp(2), 0, 0)
                })
            })
        }

    /**
     * Collapsed-by-default 安全说明 inside a route card: one tappable
     * header row; [notes] render only after a tap (one tap away).
     * Toggling is in place (Slice C): no rebuild, so in-progress
     * secret input and scroll position are both untouched.
     */
    private fun securityBlock(routeIndex: Int,
                              notes: List<String>): View {
        var expanded = routeIndex in expandedSecurity
        var subtitleView: TextView? = null
        var chevronView: View? = null
        val contentHost = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        fun renderNotes() {
            contentHost.removeAllViews()
            if (expanded) {
                notes.forEach { note ->
                    contentHost.addView(bodyText(note).apply {
                        setPadding(dp(28), 0, 0, dp(8))
                    })
                }
            }
        }
        return LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                cornerRadius = dp(12).toFloat()
                setColor(fieldBg)
            }
            setPadding(dp(12), dp(4), dp(12), dp(4))
            addView(LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(8), 0, dp(8))
                isClickable = true
                isFocusable = true
                tag = securityToggleTag(routeIndex)
                contentDescription =
                    if (expanded) "收起安全说明" else "展开安全说明"
                setOnClickListener {
                    ScrollPreserve.toggleInPlace(it) {
                        expanded = !expanded
                        if (expanded) {
                            expandedSecurity.add(routeIndex)
                        } else {
                            expandedSecurity.remove(routeIndex)
                        }
                        it.contentDescription =
                            if (expanded) "收起安全说明"
                            else "展开安全说明"
                        subtitleView?.text =
                            if (expanded) "点按收起"
                            else "共 ${notes.size} 条 · 点开查看"
                        chevronView?.rotation =
                            if (expanded) 180f else 0f
                        renderNotes()
                    }
                }
                addView(CfWidgets.icon(activity, R.drawable.ic_lock,
                    inkMuted, 18))
                addView(View(activity),
                    LinearLayout.LayoutParams(dp(10), 1))
                addView(LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
                    addView(TextView(activity).apply {
                        text = "安全说明"
                        textSize = 14f
                        typeface = Typeface.create(
                            Typeface.DEFAULT, Typeface.BOLD)
                        setTextColor(ink)
                    })
                    addView(TextView(activity).apply {
                        subtitleView = this
                        text = if (expanded) {
                            "点按收起"
                        } else {
                            "共 ${notes.size} 条 · 点开查看"
                        }
                        textSize = 12f
                        setTextColor(inkMuted)
                    })
                })
                addView(CfWidgets.icon(activity,
                    R.drawable.ic_expand_more, inkMuted, 20).apply {
                    chevronView = this
                    rotation = if (expanded) 180f else 0f
                })
            })
            addView(contentHost)
            renderNotes()
        }
    }

    private fun subHead(text: String): TextView =
        TextView(activity).apply {
            this.text = text
            textSize = 14f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            setTextColor(ink)
        }

    /** Numbered disc (method / step), palette tokens only. */
    private fun numberDisc(number: Int, active: Boolean,
                           sizeDp: Int = 28): View =
        TextView(activity).apply {
            text = number.toString()
            textSize = if (sizeDp >= 28) 14f else 12f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            gravity = Gravity.CENTER
            setTextColor(if (active) onAccent else palette.onPrimaryContainer)
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(if (active) accent else palette.primaryContainer)
            }
            layoutParams = LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp))
        }

    private fun titleText(text: String): TextView = TextView(activity).apply {
        this.text = text
        textSize = 16f
        setTextColor(ink)
    }

    private fun bodyText(text: String): TextView = TextView(activity).apply {
        this.text = text
        textSize = 13f
        setTextColor(inkMuted)
        setPadding(0, dp(4), 0, 0)
    }

    private fun spacer(heightDp: Int): View = View(activity).apply {
        layoutParams = LinearLayout.LayoutParams(1, dp(heightDp))
    }

    private fun avatarDisc(name: String): View = TextView(activity).apply {
        text = name.trim().take(1)
        textSize = 13f
        gravity = Gravity.CENTER
        setTextColor(onAccent)
        background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(accent)
        }
        layoutParams = LinearLayout.LayoutParams(dp(28), dp(28))
    }

    private fun chip(label: String): View = TextView(activity).apply {
        text = label
        textSize = 12f
        setTextColor(inkMuted)
        setPadding(dp(8), dp(2), dp(8), dp(2))
        background = GradientDrawable().apply {
            cornerRadius = dp(999).toFloat()
            setColor(fieldBg)
        }
    }

    private fun segmented(
        labels: List<String>,
        selectedIndex: Int,
        onSelect: (Int) -> Unit,
    ): View {
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            background = GradientDrawable().apply {
                cornerRadius = dp(12).toFloat()
                setColor(fieldBg)
            }
            setPadding(dp(4), dp(4), dp(4), dp(4))
        }
        labels.forEachIndexed { i, label ->
            row.addView(TextView(activity).apply {
                text = label
                textSize = 13f
                gravity = Gravity.CENTER
                maxLines = 1
                setPadding(dp(4), dp(8), dp(4), dp(8))
                setTextColor(if (i == selectedIndex) onAccent else inkMuted)
                if (i == selectedIndex) {
                    background = GradientDrawable().apply {
                        cornerRadius = dp(9).toFloat()
                        setColor(accent)
                    }
                }
                isClickable = true
                setOnClickListener { onSelect(i) }
                layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
            })
        }
        return row
    }

    private fun field(
        label: String,
        hint: String,
        secret: Boolean,
        initial: String,
        minLines: Int = 1,
        maxLines: Int = 1,
        monospace: Boolean = false,
    ): EditText = EditText(activity).apply {
        this.hint = "$label · $hint"
        setText(initial)
        setSelection(text.length)
        textSize = if (monospace) 13f else 15f
        if (monospace) typeface = Typeface.MONOSPACE
        setTextColor(ink)
        setHintTextColor(inkMuted)
        isEnabled = !busy
        this.minLines = minLines
        this.maxLines = maxLines
        gravity = if (minLines > 1) Gravity.TOP else Gravity.CENTER_VERTICAL
        inputType = when {
            secret -> InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_VARIATION_PASSWORD
            minLines > 1 -> InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            else -> InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        }
        // No autocorrect / personalized learning for secret material.
        privateImeOptions = "nm"
        background = GradientDrawable().apply {
            cornerRadius = dp(12).toFloat()
            setColor(fieldBg)
        }
        setPadding(dp(12), dp(10), dp(12), dp(10))
    }

    private fun primaryButton(
        label: String,
        enabled: Boolean,
        onClick: () -> Unit,
    ): Button = Button(activity).apply {
        text = label
        isEnabled = enabled
        setTextColor(onAccent)
        background = GradientDrawable().apply {
            cornerRadius = dp(999).toFloat()
            setColor(if (enabled) accent else palette.surfaceHighest)
        }
        setOnClickListener { onClick() }
    }

    private fun outlineButton(
        label: String,
        enabled: Boolean,
        onClick: () -> Unit,
    ): Button = Button(activity).apply {
        text = label
        isEnabled = enabled
        setTextColor(accent)
        background = GradientDrawable().apply {
            cornerRadius = dp(999).toFloat()
            setColor(Color.TRANSPARENT)
            setStroke(dp(1), accent)
        }
        setOnClickListener { onClick() }
    }

    private fun textButton(label: String, onClick: () -> Unit): Button =
        Button(activity).apply {
            text = label
            isEnabled = !busy
            setTextColor(accent)
            background = null
            setOnClickListener { onClick() }
        }

    companion object {
        const val TAG_SAVE_TOKEN = "import-save-token"
        const val TAG_DELETE_SAVED_TOKEN = "import-delete-saved-token"

        /** Tag of a route card's 安全说明 toggle (route index 0..3). */
        fun securityToggleTag(routeIndex: Int): String =
            "import-security-toggle-$routeIndex"
    }
}
