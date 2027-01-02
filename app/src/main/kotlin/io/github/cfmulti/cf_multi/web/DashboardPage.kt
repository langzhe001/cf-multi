package io.github.cfmulti.cf_multi.web

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.webkit.WebView
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import io.github.cfmulti.cf_multi.R
import io.github.cfmulti.cf_multi.core.Account
import io.github.cfmulti.cf_multi.core.FingerprintConfig
import io.github.cfmulti.cf_multi.core.LoginExpiry
import io.github.cfmulti.cf_multi.core.LoginState
import io.github.cfmulti.cf_multi.core.OpenMode
import io.github.cfmulti.cf_multi.core.SensitiveNavConfig
import io.github.cfmulti.cf_multi.core.SensitiveNavOneShotGate
import io.github.cfmulti.cf_multi.core.VaultAutofill
import io.github.cfmulti.cf_multi.ui.CfSheet
import io.github.cfmulti.cf_multi.ui.CfTheme
import io.github.cfmulti.cf_multi.ui.CfDialogs
import io.github.cfmulti.cf_multi.ui.CfWidgets

/**
 * Account operations the dashboard needs (lib/store.dart AccountStore).
 * MainActivity adapts the encrypted core store onto this interface.
 * Implementations throw on persistence failure; the page surfaces the
 * exact Dart error copy. [setLoginState] adapters must preserve the
 * source guard (native_bridge.dart): a probe UNKNOWN must not downgrade
 * a LOGGED_IN / LOGIN_PENDING account.
 *
 * [setLastUrl] / [setOpenPage] default to no-op ONLY so older adapters
 * keep compiling during integration; the production adapter MUST
 * override both (persist Account.lastUrl / openMode+customOpenUrl),
 * otherwise last-page restore and the open-page setting silently do
 * nothing across restarts.
 */
interface DashboardAccountStore {
    /** All accounts, sorted by sortOrder ascending. */
    fun accounts(): List<Account>
    fun byId(id: String): Account?
    fun activeAccountId(): String?
    fun setActive(id: String?)
    fun setLoginState(id: String, state: LoginState)

    /** Persist the account's last dashboard URL (never a login URL). */
    fun setLastUrl(id: String, url: String) {}

    /** Persist open mode (+ custom URL when [OpenMode.CUSTOM]). */
    fun setOpenPage(id: String, openMode: OpenMode, customOpenUrl: String?) {}
}

/**
 * Dashboard host page: address bar, progress, back/forward/refresh,
 * account switch sheet, overflow sheet. Resident account pages live
 * in a [WebViewPool]: switching accounts (or leaving and returning to
 * the dashboard) reuses the same WebView instance — no destroy, no
 * reload — up to the settings cap (CfSettings.webViewPoolCap, 2..8,
 * LRU recycle beyond it).
 *
 * Constructor contract (coordinator/MainActivity wiring):
 * - [activity]: host activity (dialogs, clipboard, WebView context).
 * - [accountStore]: see [DashboardAccountStore].
 * - [onBack]: leave the dashboard (header back affordance, unsupported
 *   panel 知道了， or system back once WebView history is exhausted —
 *   route Activity.onBackPressed to [handleSystemBack] first and call
 *   [onBack] only when it returns false). Leaving must call [detach]
 *   (keep the pool), NOT [destroy].
 * - [onSwitchAccount]: notified with the new account id after a
 *   successful in-page switch (active account already persisted).
 * - [initialAccountId]: account to open; defaults to the store's active
 *   account, then the first account. Throws if no account resolves —
 *   the source page likewise required an account.
 * - [dashboardUrl] / [userAgentOverride]: user settings (CfSettings);
 *   the URL is sanitized through the Cloudflare allowlist plus
 *   [extraAllowedHosts] (user-configured hosts).
 * - [poolCap]: resident-page cap provider, wired to
 *   CfSettings.webViewPoolCap by the host; re-read on every switch so
 *   a settings change applies without recreating the page.
 * - [dark]: null = follow system night mode.
 * - [onLoginStateChanged]: optional probe-result observer (account list
 *   chip refresh); persistence already happens via the store.
 * - [onLoginExpiredChanged]: 登录已过期 badge observer, reported only
 *   from a finished navigation's final URL (see [LoginExpiry]):
 *   login landing badges, non-login dashboard landing clears, SSO /
 *   off-host intermediates report nothing. The host persists it
 *   (UiStateStore tail key) and refreshes the account list.
 * - [onFillLoginNoSubmit]: fill offered by the login-expired bar.
 *   Same unlock-first exact-host path as [onFillLogin], but the host
 *   must never auto-submit on this route, whatever the vault's
 *   auto-submit opt-in says. Null falls back to [onFillLogin].
 * - [webViewFactory] / [webViewDestroyer]: test seams; production
 *   leaves them null and pages come from [ProfileWebView].
 *
 * Lifecycle: [detach] on leaving (pool kept), [onHostResume] on return,
 * [onTrimMemory] forwarded from the Activity, [destroy] only when the
 * page is permanently removed (Activity destroy). A theme switch
 * calls [applyPalette]: the native chrome is recoloured in place and
 * the resident pool is kept alive, never torn down.
 * Before deleting an account or clearing its data elsewhere, call
 * [removeAccount]; after an external session change (Cookie import)
 * call [markDirty].
 *
 * If MULTI_PROFILE is unsupported the page shows the honest unsupported
 * panel (exact main.dart copy) and never creates a shared-profile
 * WebView.
 */
class DashboardPage(
    private val activity: Activity,
    private val accountStore: DashboardAccountStore,
    private val onBack: () -> Unit,
    private val onSwitchAccount: (accountId: String) -> Unit,
    initialAccountId: String? = null,
    dashboardUrl: String = WebNavPolicy.DEFAULT_DASHBOARD_URL,
    private val userAgentOverride: String = "",
    private val extraAllowedHosts: Set<String> = emptySet(),
    private val poolCap: () -> Int = { WebViewPool.DEFAULT_CAP },
    dark: Boolean? = null,
    private val onLoginStateChanged: ((accountId: String, state: LoginState) -> Unit)? = null,
    webViewFactory: ((
        accountId: String,
        initialUrl: String,
        callbacks: ProfileWebView.Callbacks,
    ) -> WebView?)? = null,
    webViewDestroyer: ((WebView?) -> Unit)? = null,
    private val fingerprintProvider: (String) -> FingerprintConfig? =
        { null },
    private val hasVaultEntry: (String) -> Boolean = { false },
    private val onFillLogin: (Account, WebView?, String) -> Unit =
        { _, _, _ -> },
    /** Existence-only TOTP check (locked-safe); arms the code-step bar. */
    private val hasVaultTotp: (String) -> Boolean = { false },
    /**
     * Fill the current TOTP code into the confident code step. The host
     * re-checks the exact host, runs the vault unlock gate, re-probes,
     * and injects without auto-submit.
     */
    private val onFillTotp: (Account, WebView?, String) -> Unit =
        { _, _, _ -> },
    private val onOpenResources: (Account) -> Unit = {},
    private val onOpenFingerprint: (Account) -> Unit = {},
    /** Settled dashboard URL (debounced persist point); host records
     *  recent visits through its whitelist policy. */
    private val onPageFinished: (accountId: String, url: String) -> Unit =
        { _, _ -> },
    private val onLoginExpiredChanged:
        ((accountId: String, expired: Boolean) -> Unit)? = null,
    private val onFillLoginNoSubmit: ((Account, WebView?, String) -> Unit)? =
        null,
    /**
     * Sensitive-operation second confirmation config (URL layer),
     * re-read on every navigation so settings changes apply to
     * resident pages at once. Defaults to enabled with the default
     * patterns; the host wires it to CfSettings.
     */
    private val sensitiveConfigProvider: () -> SensitiveNavConfig =
        { SensitiveNavConfig() },
) : LinearLayout(activity) {

    // Var, not val: a theme switch recolours this page in place
    // (applyPalette) instead of destroying it and its resident pool.
    private var palette: CfTheme.Palette = CfTheme.palette(
        dark ?: ((activity.resources.configuration.uiMode and
            Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES),
    )
    private val homeUrl: String =
        WebNavPolicy.sanitizeDashboardUrl(dashboardUrl, extraAllowedHosts)

    private var account: Account = resolveInitialAccount(initialAccountId)
    private val supported: Boolean = ProfileWebView.isMultiProfileSupported()

    // Snapshot mirrors for when no entry is resident (unsupported
    // panel, IdP test path). With a resident entry these delegate to
    // the entry so background pages keep their own state.
    private var fallbackUrl: String = openUrlFor(account)
    private var fallbackTitle: String = ""
    private var fallbackIdpShown: Boolean = false
    private var fallbackPendingHint: Boolean = false

    private lateinit var headerBackButton: android.widget.ImageView
    private lateinit var switchButton: android.widget.ImageView
    private lateinit var moreButton: android.widget.ImageView
    private lateinit var totpDismissButton: TextView
    private lateinit var avatarView: TextView
    private lateinit var nameView: TextView
    private lateinit var subtitleView: TextView
    private lateinit var backButton: android.widget.ImageView
    private lateinit var forwardButton: android.widget.ImageView
    private lateinit var refreshButton: android.widget.ImageView
    private lateinit var addressField: EditText
    private lateinit var progressBar: ProgressBar
    private lateinit var totpBar: LinearLayout
    private lateinit var totpBarText: TextView
    private lateinit var totpFillButton: TextView
    private lateinit var loginFillBar: LinearLayout
    private lateinit var loginFillBarText: TextView
    private lateinit var loginFillButton: TextView
    private lateinit var loginFillDismissButton: TextView
    // Login-expired fill bar: dismissed per account+URL, like the
    // TOTP bar; a fresh login landing (new URL) offers it again.
    private var loginFillDismissedKey: String? = null
    private val host: FrameLayout = FrameLayout(activity)

    // TOTP code-step watch: armed after a password fill (and while on a
    // login / two-factor path) so an SPA transition to the code step is
    // probed even without a navigation or progress event.
    private val totpHandler = Handler(Looper.getMainLooper())
    private var totpWatchUntilMillis: Long = 0L
    private var totpProbeInFlightAtMillis: Long = 0L
    private var totpDismissedKey: String? = null
    private var totpAvailabilityCache: Triple<String, Boolean, Long>? = null
    private var totpPollScheduled: Boolean = false
    private val totpPoll = object : Runnable {
        override fun run() {
            totpPollScheduled = false
            if (!isAttachedToWindow || visibility != View.VISIBLE) return
            if (!shouldWatchTotp()) return
            probeTotpStep(manual = false)
            ensureTotpPolling()
        }
    }
    private var unsupportedPanel: View? = null

    // Provider-backed: a sheet shown after a theme switch reads the
    // current palette instead of the construction-time one.
    private val sheet = CfSheet(activity) { palette }

    // Sensitive-operation second confirmation (URL layer): the
    // one-shot gate shared with ProfileWebView, plus the single
    // pending dialog guard so redirect/repeat navigations cannot
    // stack prompts. Declared before the pool, whose factory and
    // callbacks capture both.
    private val sensitiveGate = SensitiveNavOneShotGate()
    private var sensitiveDialog: android.app.Dialog? = null
    private var sensitivePendingKey: String? = null

    // Built before the view tree so the snapshot getters above are
    // safe during init; callbacks only fire once a page is obtained,
    // after every view exists.
    private val pool: WebViewPool = WebViewPool(
        context = activity,
        host = host,
        capProvider = poolCap,
        factory = webViewFactory ?: { accountId, url, callbacks ->
            ProfileWebView.create(
                context = activity,
                accountId = accountId,
                url = url,
                userAgentOverride = userAgentOverride,
                extraAllowedHosts = extraAllowedHosts,
                callbacks = callbacks,
                fingerprint = fingerprintProvider(accountId),
                sensitiveConfigProvider = sensitiveConfigProvider,
                sensitiveGate = sensitiveGate,
            )
        },
        destroyer = webViewDestroyer ?: { ProfileWebView.destroy(it) },
        onPersistLastUrl = { accountId, url ->
            onPageFinished(accountId, url)
            accountStore.setLastUrl(accountId, url)
        },
        onCurrentChanged = { refreshFromEntry(it) },
        onLoginState = { accountId, state -> persistLoginState(accountId, state) },
        onThirdPartyLogin = { _, provider -> handleThirdPartyLogin(provider) },
        onSensitiveNavigation = { accountId, url, pattern, proceed ->
            requestSensitiveNavigation(
                accountId, url, pattern, grantToken = true, proceed)
        },
        onDirtyRebuilt = { notice("登录状态已更新，页面已刷新") },
        extraAllowedHosts = extraAllowedHosts,
    )

    private val entry: WebViewPool.Entry? get() = pool.currentEntry()
    private val webView: WebView? get() = entry?.webView
    private var currentUrl: String
        get() = entry?.currentUrl ?: fallbackUrl
        set(value) {
            val e = entry
            if (e != null) e.currentUrl = value else fallbackUrl = value
        }
    private val title: String get() = entry?.title ?: fallbackTitle
    private val canGoBack: Boolean get() = entry?.canGoBack ?: false
    private val canGoForward: Boolean get() = entry?.canGoForward ?: false
    private var idpDialogShown: Boolean
        get() = entry?.idpShown ?: fallbackIdpShown
        set(value) {
            val e = entry
            if (e != null) e.idpShown = value else fallbackIdpShown = value
        }
    private var pendingCookieImportHint: Boolean
        get() = entry?.pendingCookieImportHint ?: fallbackPendingHint
        set(value) {
            val e = entry
            if (e != null) e.pendingCookieImportHint = value
            else fallbackPendingHint = value
        }

    init {
        orientation = VERTICAL
        setBackgroundColor(palette.surface)
        isFocusableInTouchMode = true
        setOnKeyListener { _, keyCode, event ->
            if (keyCode == KeyEvent.KEYCODE_BACK &&
                event.action == KeyEvent.ACTION_UP
            ) {
                if (!handleSystemBack()) onBack()
                true
            } else {
                false
            }
        }

        // Header: back, avatar, name/title, switch, more (AppBar parity).
        val header = LinearLayout(activity).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(8), dp(4), dp(4))
        }
        headerBackButton =
            iconButton(R.drawable.ic_chevron_left, "返回") { onBack() }
        header.addView(headerBackButton)
        avatarView = TextView(activity).apply {
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
        }
        header.addView(
            avatarView,
            LayoutParams(dp(32), dp(32)).apply { marginEnd = dp(10) },
        )
        val titles = LinearLayout(activity).apply { orientation = VERTICAL }
        nameView = TextView(activity).apply {
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(palette.onSurface)
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        subtitleView = TextView(activity).apply {
            textSize = 12f
            setTextColor(palette.onSurfaceVariant)
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        titles.addView(nameView)
        titles.addView(subtitleView)
        header.addView(titles, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        switchButton =
            iconButton(R.drawable.ic_swap_horiz, "切换账号") { showSwitcher() }
        header.addView(switchButton)
        moreButton =
            iconButton(R.drawable.ic_more_vert, "更多操作") { showOverflow() }
        header.addView(moreButton)
        addView(header)

        // Address row: back / forward / refresh / address field.
        val addressRow = LinearLayout(activity).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), 0, dp(8), dp(8))
        }
        backButton = iconButton(R.drawable.ic_chevron_left, "后退") {
            if (canGoBack) navigateHistory(-1)
        }
        forwardButton = iconButton(R.drawable.ic_chevron_right, "前进") {
            if (canGoForward) navigateHistory(+1)
        }
        refreshButton = iconButton(R.drawable.ic_refresh, "刷新") {
            webView?.reload()
        }
        addressRow.addView(backButton)
        addressRow.addView(forwardButton)
        addressRow.addView(refreshButton)
        addressField = EditText(activity).apply {
            hint = "输入地址"
            setText(currentUrl)
            textSize = 14f
            setTextColor(palette.onSurface)
            setHintTextColor(palette.ghost)
            inputType = InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_VARIATION_URI
            imeOptions = EditorInfo.IME_ACTION_GO
            isSingleLine = true
            background = CfTheme.rounded(
                palette.inputFill, CfTheme.RADIUS_MD, activity,
                strokeColor = palette.hairline,
            )
            setPadding(dp(12), dp(10), dp(12), dp(10))
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_GO) {
                    submitAddress(text.toString())
                    true
                } else {
                    false
                }
            }
        }
        addressRow.addView(
            addressField,
            LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f),
        )
        addView(addressRow)

        progressBar = ProgressBar(
            activity, null, android.R.attr.progressBarStyleHorizontal,
        ).apply {
            max = 1000
            visibility = View.INVISIBLE
            progressTintList = ColorStateList.valueOf(palette.primary)
            indeterminateTintList = ColorStateList.valueOf(palette.primary)
        }
        addView(progressBar, LayoutParams(LayoutParams.MATCH_PARENT, dp(2)))

        // TOTP fill bar: hidden until the code step is detected.
        // Confident detection offers the fill action; uncertain
        // detection shows the manual-copy hint only (no fill button).
        totpBarText = TextView(activity).apply {
            tag = TAG_TOTP_TEXT
            textSize = 13f
            setTextColor(palette.onPrimaryContainer)
        }
        totpFillButton = textButton("填充验证码", "填充验证码") {
            onFillTotp(account, webView, currentUrl)
        }.apply {
            tag = TAG_TOTP_FILL
            typeface = Typeface.DEFAULT_BOLD
        }
        totpBar = LinearLayout(activity).apply {
            tag = TAG_TOTP_BAR
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            background = CfTheme.rounded(
                palette.primaryContainer, CfTheme.RADIUS_MD, activity)
            setPadding(dp(12), dp(6), dp(6), dp(6))
            addView(totpBarText, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
            addView(totpFillButton)
            totpDismissButton = textButton("关闭", "关闭验证码提示") {
                totpDismissedKey = totpBarKey()
                totpBar.visibility = View.GONE
            }.apply { tag = TAG_TOTP_DISMISS }
            addView(totpDismissButton)
        }
        addView(totpBar, LayoutParams(
            LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
            marginStart = dp(8)
            marginEnd = dp(8)
            bottomMargin = dp(8)
        })

        // Login-expired fill bar: shown only on a whitelisted login
        // landing (LoginExpiry) when the vault holds this account's
        // credential. Fill goes through the existing unlock-first
        // exact-host host path, forced no-auto-submit.
        loginFillBarText = TextView(activity).apply {
            tag = TAG_LOGIN_FILL_TEXT
            text = "登录已过期，可填充密码库凭据（解锁后填充，不自动提交）"
            textSize = 13f
            setTextColor(palette.onPrimaryContainer)
        }
        loginFillButton = textButton("填充登录", "填充登录") {
            fillLoginFromBar()
        }.apply {
            tag = TAG_LOGIN_FILL
            typeface = Typeface.DEFAULT_BOLD
        }
        loginFillBar = LinearLayout(activity).apply {
            tag = TAG_LOGIN_FILL_BAR
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            background = CfTheme.rounded(
                palette.primaryContainer, CfTheme.RADIUS_MD, activity)
            setPadding(dp(12), dp(6), dp(6), dp(6))
            addView(loginFillBarText,
                LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
            addView(loginFillButton)
            loginFillDismissButton = textButton("关闭", "关闭填充提示") {
                loginFillDismissedKey = loginFillBarKey()
                loginFillBar.visibility = View.GONE
            }.apply { tag = TAG_LOGIN_FILL_DISMISS }
            addView(loginFillDismissButton)
        }
        addView(loginFillBar, LayoutParams(
            LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
            marginStart = dp(8)
            marginEnd = dp(8)
            bottomMargin = dp(8)
        })

        addView(host, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))

        refreshHeader()
        refreshNavButtons()
        if (supported || webViewFactory != null) {
            showAccount(account)
        } else {
            showUnsupportedPanel()
        }
    }

    private fun resolveInitialAccount(initialAccountId: String?): Account {
        val resolved = initialAccountId?.let { accountStore.byId(it) }
            ?: accountStore.activeAccountId()?.let { accountStore.byId(it) }
            ?: accountStore.accounts().firstOrNull()
        return requireNotNull(resolved) {
            "DashboardPage requires an existing account"
        }
    }

    private fun openUrlFor(target: Account): String =
        WebViewPool.resolveOpenUrl(target, homeUrl, extraAllowedHosts)

    private fun dp(value: Int): Int = CfTheme.dp(activity, value)

    private fun textButton(
        text: String,
        description: String,
        onClick: () -> Unit,
    ): TextView = TextView(activity).apply {
        this.text = text
        contentDescription = description
        textSize = 14f
        setTextColor(palette.primary)
        gravity = Gravity.CENTER
        setPadding(dp(10), dp(8), dp(10), dp(8))
        isClickable = true
        isFocusable = true
        setOnClickListener { onClick() }
    }

    private fun iconButton(
        res: Int,
        description: String,
        onClick: () -> Unit,
    ): android.widget.ImageView =
        CfWidgets.icon(activity, res, palette.primary, 22).apply {
            contentDescription = description
            setPadding(dp(9), dp(9), dp(9), dp(9))
            layoutParams = LayoutParams(dp(40), dp(40))
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick() }
        }

    private fun refreshHeader() {
        val display = account.displayName
        avatarView.text = initialOf(display)
        avatarView.background = CfTheme.oval(account.displayColorValue)
        nameView.text = display
        subtitleView.text = title.ifEmpty { account.loginState.label }
    }

    private fun initialOf(text: String): String {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return ""
        val cp = Character.codePointAt(trimmed, 0)
        return String(Character.toChars(cp))
    }

    private fun refreshNavButtons() {
        val enabled = webView != null
        backButton.isEnabled = enabled && canGoBack
        forwardButton.isEnabled = enabled && canGoForward
        refreshButton.isEnabled = enabled
        addressField.isEnabled = enabled || supported
        val dim = palette.ghost
        backButton.setColorFilter(
            if (backButton.isEnabled) palette.primary else dim)
        forwardButton.setColorFilter(
            if (forwardButton.isEnabled) palette.primary else dim)
        refreshButton.setColorFilter(
            if (refreshButton.isEnabled) palette.primary else dim)
        backButton.alpha = if (backButton.isEnabled) 1f else 0.4f
        forwardButton.alpha = if (forwardButton.isEnabled) 1f else 0.4f
        refreshButton.alpha = if (refreshButton.isEnabled) 1f else 0.4f
    }

    /** Pool callback: only ever fires for the visible entry. */
    private fun refreshFromEntry(entry: WebViewPool.Entry) {
        if (entry.accountId != account.id) return
        // Never stomp text the user is typing.
        if (!addressField.hasFocus() &&
            addressField.text.toString() != entry.currentUrl
        ) {
            addressField.setText(entry.currentUrl)
        }
        if (entry.progress >= 1.0) {
            progressBar.visibility = View.INVISIBLE
        } else {
            progressBar.visibility = View.VISIBLE
            progressBar.progress = (entry.progress * 1000).toInt()
        }
        refreshHeader()
        refreshNavButtons()
        // Display only: the badge itself is reported from the
        // page-finished probe (persistLoginState), never from here —
        // entry.progress defaults to 1.0 before a load finishes, so
        // judging a landing here could clear a badge on an
        // intermediate redirect URL.
        refreshLoginFillBar()
        // Page finished / URL moved: the code step may have appeared.
        if (entry.progress >= 1.0) probeTotpStep(manual = false)
        ensureTotpPolling()
    }

    // ---- TOTP code-step fill bar --------------------------------------

    private fun totpBarKey(): String = "${account.id}\n$currentUrl"

    /** Cached existence check: the vault document is encrypted, so do
     *  not re-read it on every poll. */
    private fun hasTotpCached(accountId: String): Boolean {
        val now = System.currentTimeMillis()
        val cached = totpAvailabilityCache
        if (cached != null && cached.first == accountId &&
            now - cached.third < TOTP_AVAILABILITY_TTL_MILLIS
        ) {
            return cached.second
        }
        val value = try {
            hasVaultTotp(accountId)
        } catch (e: Exception) {
            false
        }
        totpAvailabilityCache = Triple(accountId, value, now)
        return value
    }

    private fun shouldWatchTotp(): Boolean {
        if (webView == null) return false
        if (!VaultAutofill.isAllowedTotpHostUrl(currentUrl)) return false
        if (!hasTotpCached(account.id)) return false
        return VaultAutofill.isAllowedFillUrl(currentUrl) ||
            VaultAutofill.isLikelyTotpPath(currentUrl) ||
            System.currentTimeMillis() < totpWatchUntilMillis
    }

    /** Arm the watch window (password fill / manual request). */
    private fun armTotpWatch() {
        totpWatchUntilMillis =
            System.currentTimeMillis() + TOTP_WATCH_MILLIS
        totpAvailabilityCache = null
        ensureTotpPolling()
    }

    private fun ensureTotpPolling() {
        if (totpPollScheduled) return
        if (!shouldWatchTotp()) return
        totpPollScheduled = true
        totpHandler.postDelayed(totpPoll, TOTP_POLL_MILLIS)
    }

    private fun stopTotpWatch() {
        totpHandler.removeCallbacks(totpPoll)
        totpPollScheduled = false
        totpWatchUntilMillis = 0L
        if (::totpBar.isInitialized) totpBar.visibility = View.GONE
    }

    /**
     * Probe the page for a code step (metadata only, no values read).
     * Exact-host gate first: off-host pages are never probed. The
     * account/URL snapshot is re-checked when the result returns, so a
     * late result for a previous page/account is dropped.
     */
    internal fun probeTotpStep(manual: Boolean) {
        val view = webView ?: return
        if (!::totpBar.isInitialized) return
        val url = currentUrl
        if (!VaultAutofill.isAllowedTotpHostUrl(url)) {
            totpBar.visibility = View.GONE
            if (manual) notice("当前页面不是 Cloudflare 控制台，已拒绝填充验证码")
            return
        }
        if (!hasTotpCached(account.id)) {
            totpBar.visibility = View.GONE
            if (manual) notice("密码库暂无此账号的 TOTP 密钥")
            return
        }
        // Automatic probes only while watching (login / two-factor
        // path, or the post-fill armed window); manual probes run
        // anywhere on the exact host. Leaving the watch surface hides
        // a stale bar.
        if (!manual && !shouldWatchTotp()) {
            totpBar.visibility = View.GONE
            return
        }
        val now = System.currentTimeMillis()
        if (!manual && now - totpProbeInFlightAtMillis <
            TOTP_PROBE_MIN_INTERVAL_MILLIS
        ) {
            return
        }
        totpProbeInFlightAtMillis = now
        val accountId = account.id
        view.evaluateJavascript(VaultAutofill.buildTotpProbeScript()) { result ->
            if (account.id != accountId || currentUrl != url) return@evaluateJavascript
            when (VaultAutofill.totpDetection(url, result)) {
                VaultAutofill.TotpDetection.CONFIDENT -> {
                    if (totpDismissedKey != totpBarKey()) {
                        totpBarText.text =
                            "检测到验证码步骤，可填充当前 TOTP 验证码（不自动提交）"
                        totpFillButton.visibility = View.VISIBLE
                        totpBar.visibility = View.VISIBLE
                    }
                }
                VaultAutofill.TotpDetection.UNCERTAIN -> {
                    if (totpDismissedKey != totpBarKey()) {
                        totpBarText.text =
                            "可能需要验证码：未能确认输入框，" +
                                "请到密码库手动复制验证码"
                        totpFillButton.visibility = View.GONE
                        totpBar.visibility = View.VISIBLE
                    }
                }
                VaultAutofill.TotpDetection.NONE -> {
                    totpBar.visibility = View.GONE
                    if (manual) {
                        notice("未检测到验证码输入框，请到密码库手动复制验证码")
                    }
                }
            }
        }
    }

    private fun persistLoginState(accountId: String, state: LoginState) {
        try {
            accountStore.setLoginState(accountId, state)
        } catch (e: Exception) {
            // Persistence failure must not escape; next load retries.
            return
        }
        onLoginStateChanged?.invoke(accountId, state)
        // 登录已过期 badge: this callback is the page-finished probe,
        // so the entry URL is the redirect chain's final URL. Login
        // landing badges, non-login dashboard landing clears, SSO /
        // off-host intermediates never reach here (probe emits
        // nothing off-host) and auth-adjacent dash paths classify
        // OTHER and change nothing. Per-account: the entry is the
        // navigating account's own, background entries included.
        val landedUrl = pool.entry(accountId)?.currentUrl
            ?: currentUrl.takeIf { account.id == accountId }
        reportLoginLanding(accountId, landedUrl)
        if (account.id == accountId) {
            accountStore.byId(accountId)?.let { refreshed ->
                account = refreshed
                refreshHeader()
            }
            refreshLoginFillBar()
        }
    }

    /** Badge observer dispatch; a host failure must not escape into
     *  the WebView callback (next landing re-reports). */
    private fun reportLoginLanding(accountId: String, url: String?) {
        val expired = when (LoginExpiry.classify(url)) {
            LoginExpiry.DashboardLanding.LOGIN -> true
            LoginExpiry.DashboardLanding.DASHBOARD -> false
            LoginExpiry.DashboardLanding.OTHER -> return
        }
        try {
            onLoginExpiredChanged?.invoke(accountId, expired)
        } catch (e: Exception) {
            // Host persistence failure: badge retries on next landing.
        }
    }

    private fun loginFillBarKey(): String = "${account.id}\n$currentUrl"

    /**
     * Offer the vault fill only on a whitelisted login landing for
     * an account with a stored credential, and only until dismissed
     * for this account+URL. Display state only — no badge change.
     */
    private fun refreshLoginFillBar() {
        if (!::loginFillBar.isInitialized) return
        val offer = webView != null &&
            LoginExpiry.classify(currentUrl) ==
                LoginExpiry.DashboardLanding.LOGIN &&
            loginFillDismissedKey != loginFillBarKey() &&
            try {
                hasVaultEntry(account.id)
            } catch (e: Exception) {
                false
            }
        loginFillBar.visibility = if (offer) View.VISIBLE else View.GONE
    }

    /**
     * Bar fill tap: re-judge the landing at tap time (the page may
     * have moved since the bar showed), then hand to the host's
     * unlock-first exact-host fill, forced no-auto-submit. The host
     * re-checks the exact host again before unlocking.
     */
    private fun fillLoginFromBar() {
        if (LoginExpiry.classify(currentUrl) !=
            LoginExpiry.DashboardLanding.LOGIN
        ) {
            loginFillBar.visibility = View.GONE
            notice("当前页面不是 Cloudflare 登录页，已拒绝填充")
            return
        }
        // After the password fill / login submit the code step may
        // appear without a navigation: watch for the TOTP bar.
        armTotpWatch()
        (onFillLoginNoSubmit ?: onFillLogin)(account, webView, currentUrl)
    }

    /**
     * Show [target]'s resident page (creating it at its resolved open
     * URL only when not resident). False when creation failed closed.
     */
    private fun showAccount(target: Account): Boolean {
        account = target
        totpAvailabilityCache = null
        totpDismissedKey = null
        if (::totpBar.isInitialized) totpBar.visibility = View.GONE
        fallbackUrl = openUrlFor(target)
        fallbackTitle = ""
        // Sensitive initial page (last-page restore / custom open
        // URL / dirty rebuild at a kept sensitive URL): a resident
        // clean page is already open and is shown as-is, but a page
        // that would be freshly loaded at a sensitive URL is gated
        // first — obtain at home, prompt, load only on confirm.
        val existing = pool.entry(target.id)
        val freshStartUrl = when {
            existing == null -> fallbackUrl
            existing.dirty -> existing.currentUrl
                .takeIf {
                    WebViewPool.isStorableLastUrl(it, extraAllowedHosts)
                } ?: fallbackUrl
            else -> null
        }
        val gatedStartUrl = freshStartUrl?.takeIf {
            sensitiveConfig().matchedPattern(it) != null
        }
        if (gatedStartUrl != null && existing?.dirty == true) {
            // Drop the dirty resident so the pool cannot rebuild it
            // straight at the sensitive URL behind the dialog; the
            // isolated profile/session is untouched.
            pool.removeAccount(target.id)
        }
        val obtained = pool.obtain(
            target.id,
            if (gatedStartUrl != null) homeUrl else fallbackUrl,
        )
        if (obtained == null) {
            showUnsupportedPanel()
            return false
        }
        hideUnsupportedPanel()
        addressField.setText(obtained.currentUrl)
        progressBar.visibility =
            if (obtained.progress >= 1.0) View.INVISIBLE else View.VISIBLE
        refreshHeader()
        refreshNavButtons()
        // A resident page already sitting on the login page offers
        // the fill again on return.
        refreshLoginFillBar()
        if (gatedStartUrl != null) {
            loadUrlGated(target.id, gatedStartUrl)
        }
        return true
    }

    /** Exact main.dart unsupported copy; never a shared profile. */
    private fun showUnsupportedPanel() {
        if (unsupportedPanel != null) {
            refreshNavButtons()
            return
        }
        val panel = LinearLayout(activity).apply {
            orientation = VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(32), dp(32), dp(32), dp(32))
        }
        panel.addView(TextView(activity).apply {
            text = "设备 WebView 不支持账号隔离"
            textSize = 17f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(palette.onSurface)
            gravity = Gravity.CENTER
        })
        panel.addView(TextView(activity).apply {
            text = "当前 Android System WebView 不支持 MULTI_PROFILE，" +
                "无法为每个账号提供隔离的登录空间。为避免账号串话，" +
                "已阻止打开控制台，也不会导入 Cookie。\n\n" +
                "请更新 Android System WebView 后重试；" +
                "在此之前仍可使用「导入」页的 API Token 预填。"
            textSize = 14f
            setTextColor(palette.onSurfaceVariant)
            gravity = Gravity.CENTER
            setPadding(0, dp(12), 0, dp(16))
        })
        panel.addView(textButton("知道了", "知道了") { onBack() })
        unsupportedPanel = panel
        host.addView(
            panel,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ),
        )
        refreshNavButtons()
    }

    private fun hideUnsupportedPanel() {
        unsupportedPanel?.let { host.removeView(it) }
        unsupportedPanel = null
    }

    /**
     * Open (or switch to) [accountId] — MainActivity re-entry after
     * [detach], account-list tap, import-page login. Resident pages
     * are reused as-is; no reload.
     */
    /**
     * Open [accountId]'s isolated page at [url] (e.g. the official
     * read-only Token template). Only allowlisted dashboard URLs;
     * anything else is refused, never loaded in a shared profile.
     */
    fun openAccountUrl(accountId: String, url: String): Boolean {
        if (!WebNavPolicy.isAllowedDashboardUrl(url, extraAllowedHosts)) {
            return false
        }
        val target = accountStore.byId(accountId) ?: return false
        pool.attach()
        if (target.id != account.id || entry == null || entry!!.dirty) {
            try {
                accountStore.setActive(target.id)
            } catch (e: Exception) {
                notice("切换失败：$e")
                return false
            }
            val fresh = accountStore.byId(target.id) ?: target
            if (!showAccount(fresh)) return false
            onSwitchAccount(fresh.id)
        }
        // Programmatic open (e.g. the read-only Token template at
        // /profile/api-tokens) goes through the same sensitive
        // confirmation as an in-page navigation. True means loaded
        // or confirmation showing; the URL is claimed only on load.
        if (sensitiveConfig().matchedPattern(url) == null) {
            currentUrl = url
            if (::addressField.isInitialized && !addressField.hasFocus()) {
                addressField.setText(url)
            }
        }
        val accepted = loadUrlGated(target.id, url)
        return accepted && webView != null
    }

    fun openAccount(accountId: String) {
        val target = accountStore.byId(accountId) ?: return
        pool.attach()
        if (target.id == account.id && entry != null && !entry!!.dirty) {
            refreshFromEntry(entry!!)
            return
        }
        switchTo(target)
    }

    /**
     * System back: sheet first, then WebView history (source PopScope
     * parity). Returns true when consumed; the caller leaves the page
     * (onBack) only when this returns false.
     */
    fun handleSystemBack(): Boolean {
        if (sheet.isShowing) {
            sheet.onBackPressed()
            return true
        }
        // A showing sensitive confirmation is not cancelable by back;
        // the user must choose 取消 / 继续进入 explicitly.
        if (sensitiveDialog != null) return true
        val view = webView ?: return false
        if (view.canGoBack()) {
            navigateHistory(-1)
            return true
        }
        return false
    }

    /**
     * Leaving the dashboard: pause the current page, keep every
     * resident page in the pool for a reload-free return.
     */
    fun detach() {
        if (sheet.isShowing) sheet.dismiss()
        // Leaving aborts a pending sensitive confirmation: the
        // navigation never proceeds behind the user's back.
        dismissSensitiveDialog()
        stopTotpWatch()
        pool.detach()
    }

    /** Forwarded from Activity.onTrimMemory. */
    fun onTrimMemory(level: Int) = pool.onTrimMemory(level)

    /**
     * Drop [accountId]'s resident page. MUST be called before the
     * account is deleted or its profile data cleared elsewhere, so no
     * live view writes cookies back into the wiped profile.
     */
    fun removeAccount(accountId: String) {
        pool.removeAccount(accountId)
        if (accountId == account.id) refreshNavButtons()
    }

    /**
     * Session under [accountId] changed externally (Cookie import):
     * rebuild its page on next switch, keeping the last URL.
     */
    fun markDirty(accountId: String) = pool.markDirty(accountId)

    /** Resident account ids (switcher dot / diagnostics). */
    fun residentAccountIds(): Set<String> = pool.residentIds()

    /** Dark state of the palette the native chrome currently wears. */
    internal val paletteDark: Boolean get() = palette.dark

    /**
     * Theme switch: recolour the native chrome in place and keep
     * every resident WebView alive — no destroy, no reload, no
     * re-create, page/SPA/scroll state untouched. The host has
     * already moved this page from the old shell into the new one;
     * [WebViewPool.onHostReattached] re-asserts the current page
     * (and stays paused while the dashboard is hidden). A showing
     * sheet captured the old palette in the old tree, so it is
     * dismissed; the next show reads the new palette via the
     * provider. Web content itself follows the system night mode
     * (prefers-color-scheme), as before; only its backdrop colour
     * follows the in-app palette so it cannot flash the old theme.
     */
    fun applyPalette(newPalette: CfTheme.Palette) {
        val changed = newPalette !== palette
        palette = newPalette
        if (sheet.isShowing) sheet.dismiss()
        // The dialog captured the old palette; dismissing aborts the
        // pending sensitive navigation rather than recolouring it.
        if (changed) dismissSensitiveDialog()
        if (changed && ::nameView.isInitialized) {
            setBackgroundColor(palette.surface)
            nameView.setTextColor(palette.onSurface)
            subtitleView.setTextColor(palette.onSurfaceVariant)
            headerBackButton.setColorFilter(palette.primary)
            switchButton.setColorFilter(palette.primary)
            moreButton.setColorFilter(palette.primary)
            addressField.setTextColor(palette.onSurface)
            addressField.setHintTextColor(palette.ghost)
            addressField.background = CfTheme.rounded(
                palette.inputFill, CfTheme.RADIUS_MD, activity,
                strokeColor = palette.hairline)
            progressBar.progressTintList =
                ColorStateList.valueOf(palette.primary)
            progressBar.indeterminateTintList =
                ColorStateList.valueOf(palette.primary)
            totpBar.background = CfTheme.rounded(
                palette.primaryContainer, CfTheme.RADIUS_MD, activity)
            totpBarText.setTextColor(palette.onPrimaryContainer)
            totpFillButton.setTextColor(palette.primary)
            totpDismissButton.setTextColor(palette.primary)
            loginFillBar.background = CfTheme.rounded(
                palette.primaryContainer, CfTheme.RADIUS_MD, activity)
            loginFillBarText.setTextColor(palette.onPrimaryContainer)
            loginFillButton.setTextColor(palette.primary)
            loginFillDismissButton.setTextColor(palette.primary)
            // The unsupported panel captured the old palette in its
            // children; rebuild just that panel, never the pool.
            if (unsupportedPanel != null) {
                hideUnsupportedPanel()
                showUnsupportedPanel()
            }
            refreshNavButtons()
        }
        pool.applyBackgroundColor(palette.surface)
        pool.onHostReattached()
    }

    /** Permanent removal: destroy every resident page. */
    fun destroy() {
        if (sheet.isShowing) sheet.dismiss()
        dismissSensitiveDialog()
        sensitiveGate.clear()
        stopTotpWatch()
        pool.destroy()
        hideUnsupportedPanel()
    }

    private fun notice(message: String) {
        Toast.makeText(activity, message, Toast.LENGTH_SHORT).show()
    }

    // ---- sensitive-operation second confirmation (URL layer) ------

    private fun sensitiveConfig(): SensitiveNavConfig =
        runCatching { sensitiveConfigProvider() }
            .getOrDefault(SensitiveNavConfig())

    /**
     * Gate one sensitive navigation behind the native confirm
     * dialog. Returns true when [proceed] ran immediately (one-shot
     * token consumed) or the dialog is showing; false when another
     * confirmation is already pending and this request was dropped
     * (its navigation stays aborted either way).
     *
     * Cancel invokes nothing: the current page, its history and the
     * address bar stay exactly as they were. Confirm grants the
     * one-shot token for this account+URL (when [grantToken], i.e.
     * the proceed path is a loadUrl whose same-URL redirect may
     * re-enter shouldOverrideUrlLoading) and invokes [proceed]
     * exactly once. No permanent whitelist is recorded.
     */
    private fun requestSensitiveNavigation(
        accountId: String,
        url: String,
        pattern: String,
        grantToken: Boolean,
        proceed: () -> Unit,
    ): Boolean {
        // One-shot token is consumed only by ProfileWebView on
        // shouldOverrideUrlLoading re-entry, never here: consuming
        // at prompt entry would turn one confirm into a 15s
        // whitelist for repeated navigations.
        val key = "$accountId\n$url"
        if (sensitiveDialog != null) {
            // One prompt at a time; repeats of the same request are
            // absorbed, a different one stays blocked until the user
            // decides on the showing dialog.
            return sensitivePendingKey == key
        }
        sensitivePendingKey = key
        val accountName = accountStore.byId(accountId)?.displayName
            ?: account.displayName
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(CfTheme.text(activity,
                "即将进入敏感区域。成员与角色、账单、API Token、" +
                    "防火墙与 SSL/TLS、DNS、Worker/KV/D1/R2 设置与" +
                    "删除、账号与站点设置等操作都在这类页面里完成，" +
                    "误操作可能影响线上服务或账号安全。",
                14f, color = palette.onSurface))
            addView(CfTheme.text(activity,
                "账号：$accountName\n目标：$url\n命中规则：$pattern",
                13f, color = palette.onSurfaceVariant).apply {
                setPadding(0, dp(12), 0, 0)
            })
            addView(CfTheme.text(activity,
                "本次确认只放行这一次进入，不会加入白名单。" +
                    "说明：本确认只拦截地址跳转；控制台是单页应用，" +
                    "页内切换和页内按钮不会触发本确认。",
                13f, color = palette.onSurfaceVariant).apply {
                setPadding(0, dp(12), 0, 0)
            })
        }
        val dialog = CfDialogs.show(
            activity, palette, "进入敏感区域？", content,
            listOf(
                CfDialogs.Action("取消") {
                    dismissSensitiveDialog()
                    // Address bar may show the typed target; restore
                    // the page actually still being displayed.
                    if (::addressField.isInitialized &&
                        !addressField.hasFocus()
                    ) {
                        addressField.setText(currentUrl)
                    }
                },
                CfDialogs.Action("继续进入", primary = true,
                    danger = true) {
                    if (sensitiveDialog == null) return@Action
                    dismissSensitiveDialog()
                    if (grantToken) {
                        sensitiveGate.grant(
                            accountId, url,
                            System.currentTimeMillis())
                    }
                    proceed()
                },
            ))
        // The choice must be explicit: back / outside touch cannot
        // dismiss a security confirmation into an ambiguous state.
        dialog.setCancelable(false)
        dialog.setCanceledOnTouchOutside(false)
        sensitiveDialog = dialog
        return true
    }

    private fun dismissSensitiveDialog() {
        sensitiveDialog?.let { runCatching { it.dismiss() } }
        sensitiveDialog = null
        sensitivePendingKey = null
    }

    /**
     * Gate a programmatic load (address bar, openAccountUrl, initial
     * restore) that would bypass shouldOverrideUrlLoading. Non-
     * sensitive URLs load at once; sensitive ones prompt first.
     * Returns false only when the request was dropped behind an
     * already-showing confirmation.
     */
    private fun loadUrlGated(accountId: String, url: String): Boolean {
        val pattern = sensitiveConfig().matchedPattern(url)
            ?: run {
                webView?.loadUrl(url)
                return true
            }
        return requestSensitiveNavigation(
            accountId, url, pattern, grantToken = true,
        ) {
            if (account.id == accountId) {
                currentUrl = url
                if (::addressField.isInitialized &&
                    !addressField.hasFocus()
                ) {
                    addressField.setText(url)
                }
            }
            // The entry may have been recycled while the dialog was
            // up; only load into this account's still-resident view.
            pool.entry(accountId)?.webView?.loadUrl(url)
        }
    }

    /**
     * Back/forward: history navigation never passes through
     * shouldOverrideUrlLoading, so the target history URL is checked
     * here. Cancel stays on the current page with history intact;
     * confirm moves exactly one step. No token is granted (history
     * moves are not re-intercepted, so a token would only linger).
     */
    private fun navigateHistory(delta: Int): Boolean {
        val view = webView ?: return false
        val targetUrl = runCatching {
            val list = view.copyBackForwardList()
            val index = list.currentIndex + delta
            if (index in 0 until list.size) {
                list.getItemAtIndex(index)?.url
            } else {
                null
            }
        }.getOrNull()
        val pattern = targetUrl?.let {
            sensitiveConfig().matchedPattern(it)
        }
        if (pattern == null || targetUrl == null) {
            if (delta < 0) view.goBack() else view.goForward()
            return true
        }
        return requestSensitiveNavigation(
            account.id, targetUrl, pattern, grantToken = false,
        ) {
            val current = pool.entry(account.id)?.webView
                ?: return@requestSensitiveNavigation
            if (delta < 0) {
                if (current.canGoBack()) current.goBack()
            } else {
                if (current.canGoForward()) current.goForward()
            }
        }
    }

    private fun submitAddress(raw: String) {
        val url = WebNavPolicy.normalizeAddressInput(raw)
        if (url == null) {
            if (raw.isNotBlank()) notice("地址格式不正确")
            return
        }
        // Only claim the URL once it actually loads (or is confirmed
        // in the sensitive dialog, which sets it in proceed).
        if (sensitiveConfig().matchedPattern(url) == null) {
            currentUrl = url
        }
        loadUrlGated(account.id, url)
    }

    private fun copyCurrentUrl() {
        try {
            val clipboard = activity.getSystemService(
                Context.CLIPBOARD_SERVICE,
            ) as ClipboardManager
            // Strip query/fragment: URLs can carry token parameters.
            val safeUrl = currentUrl.substringBefore('?').substringBefore('#')
            clipboard.setPrimaryClip(ClipData.newPlainText("url", safeUrl))
            notice("已复制当前地址（不含参数）")
        } catch (e: Exception) {
            notice("复制失败：$e")
        }
    }

    private fun openInBrowser(url: String) {
        if (!url.startsWith("https://")) {
            notice("未找到可用的浏览器")
            return
        }
        try {
            activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (e: ActivityNotFoundException) {
            notice("未找到可用的浏览器")
        }
    }

    // ---- sheets -------------------------------------------------------

    private fun showSwitcher() {
        val accounts = accountStore.accounts()
        sheet.show(
            this,
            "切换账号",
            accounts.map { candidate ->
                CfSheet.Row(
                    iconRes = R.drawable.ic_person,
                    title = candidate.displayName,
                    subtitle = candidate.emailHint?.takeIf { it.isNotBlank() }
                        ?: candidate.loginState.label,
                    trailingCheck = candidate.id == account.id,
                    residentDot = pool.isResident(candidate.id),
                    danger = false,
                    enabled = true,
                    onClick = {
                        sheet.dismiss()
                        switchTo(candidate)
                    },
                )
            },
        )
    }

    private fun showOverflow() {
        sheet.show(
            this,
            "更多操作",
            listOf(
                CfSheet.Row(
                    iconRes = R.drawable.ic_dashboard,
                    title = "回到控制台首页",
                    subtitle = homeUrl,
                    trailingCheck = false,
                    residentDot = false,
                    danger = false,
                    enabled = webView != null,
                    onClick = {
                        sheet.dismiss()
                        submitAddress(homeUrl)
                    },
                ),
                CfSheet.Row(
                    iconRes = R.drawable.ic_edit,
                    title = "复制当前地址",
                    subtitle = currentUrl,
                    trailingCheck = false,
                    residentDot = false,
                    danger = false,
                    enabled = true,
                    onClick = {
                        sheet.dismiss()
                        copyCurrentUrl()
                    },
                ),
                CfSheet.Row(
                    iconRes = R.drawable.ic_open_in_browser,
                    title = "在浏览器打开",
                    subtitle = currentUrl,
                    trailingCheck = false,
                    residentDot = false,
                    danger = false,
                    enabled = currentUrl.startsWith("https://"),
                    onClick = {
                        sheet.dismiss()
                        openInBrowser(currentUrl)
                    },
                ),
                CfSheet.Row(
                    iconRes = R.drawable.ic_settings,
                    title = "设置打开页",
                    subtitle = openModeLabel(account.openMode),
                    trailingCheck = false,
                    residentDot = false,
                    danger = false,
                    enabled = true,
                    onClick = { showOpenPageSheet() },
                ),
                CfSheet.Row(
                    iconRes = R.drawable.ic_key,
                    title = "填充登录",
                    subtitle = if (hasVaultEntry(account.id))
                        "指纹解锁后填充邮箱与密码，不自动提交"
                    else "密码库暂无此账号凭据",
                    trailingCheck = false,
                    residentDot = false,
                    danger = false,
                    enabled = hasVaultEntry(account.id),
                    onClick = {
                        sheet.dismiss()
                        // After the password fill / login submit the
                        // code step may appear without a navigation:
                        // watch for it and offer the TOTP fill bar.
                        armTotpWatch()
                        onFillLogin(account, webView, currentUrl)
                    },
                ),
                CfSheet.Row(
                    iconRes = R.drawable.ic_key,
                    title = "填充验证码",
                    subtitle = if (hasTotpCached(account.id))
                        "检测验证码步骤后填充 TOTP，不自动提交"
                    else "密码库暂无此账号的 TOTP 密钥",
                    trailingCheck = false,
                    residentDot = false,
                    danger = false,
                    enabled = hasTotpCached(account.id),
                    onClick = {
                        sheet.dismiss()
                        totpDismissedKey = null
                        armTotpWatch()
                        probeTotpStep(manual = true)
                    },
                ),
                CfSheet.Row(
                    iconRes = R.drawable.ic_cloud,
                    title = "账号资源与额度",
                    subtitle = "域名 / DNS / Workers / KV / D1 / R2",
                    trailingCheck = false,
                    residentDot = false,
                    danger = false,
                    enabled = true,
                    onClick = {
                        sheet.dismiss()
                        // The pooled page's account snapshot can
                        // predate an edit/prefill (e.g. a saved
                        // Cloudflare account id); resolve fresh at
                        // click time and keep the page in sync.
                        val fresh = accountStore.byId(account.id)
                            ?: account
                        account = fresh
                        onOpenResources(fresh)
                    },
                ),
                CfSheet.Row(
                    iconRes = R.drawable.ic_devices,
                    title = "指纹配置",
                    subtitle = "逐账号浏览器指纹，默认关",
                    trailingCheck = false,
                    residentDot = false,
                    danger = false,
                    enabled = true,
                    onClick = {
                        sheet.dismiss()
                        onOpenFingerprint(account)
                    },
                ),
                CfSheet.Row(
                    iconRes = R.drawable.ic_cleaning,
                    title = "清除此账号数据",
                    subtitle = null,
                    trailingCheck = false,
                    residentDot = false,
                    danger = true,
                    enabled = true,
                    onClick = {
                        sheet.dismiss()
                        confirmClearData()
                    },
                ),
            ),
        )
    }

    private fun openModeLabel(mode: OpenMode): String = when (mode) {
        OpenMode.HOME -> "每次打开控制台首页"
        OpenMode.LAST -> "上次离开的页面"
        OpenMode.CUSTOM -> "自定义地址"
    }

    private fun showOpenPageSheet() {
        sheet.show(
            this,
            "设置打开页",
            listOf(
                CfSheet.Row(
                    iconRes = R.drawable.ic_dashboard,
                    title = "每次打开控制台首页",
                    subtitle = homeUrl,
                    trailingCheck = account.openMode == OpenMode.HOME,
                    residentDot = false,
                    danger = false,
                    enabled = true,
                    onClick = {
                        sheet.dismiss()
                        saveOpenPage(OpenMode.HOME, account.customOpenUrl)
                    },
                ),
                CfSheet.Row(
                    iconRes = R.drawable.ic_schedule,
                    title = "上次离开的页面",
                    subtitle = account.lastUrl ?: "暂无记录，首次打开控制台首页",
                    trailingCheck = account.openMode == OpenMode.LAST,
                    residentDot = false,
                    danger = false,
                    enabled = true,
                    onClick = {
                        sheet.dismiss()
                        saveOpenPage(OpenMode.LAST, account.customOpenUrl)
                    },
                ),
                CfSheet.Row(
                    iconRes = R.drawable.ic_edit,
                    title = "自定义地址",
                    subtitle = account.customOpenUrl ?: "只允许 https 的 cloudflare.com 域名地址",
                    trailingCheck = account.openMode == OpenMode.CUSTOM,
                    residentDot = false,
                    danger = false,
                    enabled = true,
                    onClick = {
                        sheet.dismiss()
                        editCustomOpenUrl()
                    },
                ),
            ),
        )
    }

    private fun saveOpenPage(mode: OpenMode, customOpenUrl: String?) {
        try {
            accountStore.setOpenPage(account.id, mode, customOpenUrl)
        } catch (e: Exception) {
            notice("保存失败：$e")
            return
        }
        account = accountStore.byId(account.id)
            ?: account.copy(openMode = mode, customOpenUrl = customOpenUrl)
        notice("打开页已设置为：${openModeLabel(mode)}")
    }

    private fun editCustomOpenUrl() {
        // CfDialogs, not platform AlertDialog: the platform dialog
        // follows the system theme, so in-app dark over system
        // light showed a light dialog (same class as the bar bug).
        val field = CfWidgets.input(activity, palette,
            "https://dash.cloudflare.com/",
            initial = account.customOpenUrl ?: "",
            inputType = InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_VARIATION_URI)
        field.setSelection(field.text.length)
        CfDialogs.show(activity, palette, "自定义打开地址", field,
            listOf(
                CfDialogs.Action("取消") { it.dismiss() },
                CfDialogs.Action("保存", primary = true) { dialog ->
                    val url = field.text.toString().trim()
                    dialog.dismiss()
                    if (!WebNavPolicy.isAllowedDashboardUrl(
                            url, extraAllowedHosts)) {
                        notice("只允许 https 的 cloudflare.com 域名地址")
                    } else {
                        saveOpenPage(OpenMode.CUSTOM, url)
                    }
                },
            ))
    }

    private fun switchTo(picked: Account) {
        if (picked.id == account.id && entry != null && !entry!!.dirty) return
        try {
            accountStore.setActive(picked.id)
        } catch (e: Exception) {
            notice("切换失败：$e")
            return
        }
        // Re-read: the sheet snapshot may carry a stale login state.
        val target = accountStore.byId(picked.id) ?: picked
        if (showAccount(target)) {
            onSwitchAccount(target.id)
            notice("已切换到账号：${target.displayName}")
        }
    }

    /**
     * Known IdP login navigation was intercepted (never loaded here:
     * Google et al. reject embedded WebViews with
     * disallowed_useragent). Offer the system browser, email/password
     * in this WebView, or staying put. Returns true when the dialog
     * was shown; false when suppressed by the once-per-resident-page
     * guard (the navigation is blocked either way). Internal for tests.
     */
    internal fun handleThirdPartyLogin(provider: String): Boolean {
        if (idpDialogShown) return false
        idpDialogShown = true
        CfDialogs.show(activity, palette, "第三方登录",
            CfTheme.text(activity,
                "检测到 $provider 登录。$provider 等第三方登录会拦截" +
                    "应用内置浏览器（disallowed_useragent），在这里" +
                    "继续大概率会被拒绝。\n\n" +
                    "建议打开系统浏览器登录 Cloudflare，完成后返回" +
                    "本应用，到「导入」页用 Cookie 导入接续当前账号。" +
                    "也可以改用邮箱密码在本页登录。",
                14f, color = palette.onSurface),
            listOf(
                CfDialogs.Action("取消") { it.dismiss() },
                CfDialogs.Action("改用邮箱密码") { dialog ->
                    dialog.dismiss()
                    // Stay in this account's isolated WebView, back
                    // at the Cloudflare email/password login page.
                    currentUrl = LOGIN_URL
                    if (!addressField.hasFocus()) {
                        addressField.setText(LOGIN_URL)
                    }
                    webView?.loadUrl(LOGIN_URL)
                },
                CfDialogs.Action("打开浏览器", primary = true) { dialog ->
                    dialog.dismiss()
                    openSystemBrowserLogin()
                },
            ))
        return true
    }

    private fun openSystemBrowserLogin() {
        pendingCookieImportHint = true
        try {
            activity.startActivity(
                Intent(Intent.ACTION_VIEW, Uri.parse(LOGIN_URL)),
            )
        } catch (e: ActivityNotFoundException) {
            pendingCookieImportHint = false
            notice("未找到可用的浏览器")
        }
    }

    /**
     * Host activity resumed / dashboard re-entered: resume the
     * resident page (no reload), then after a system-browser login
     * trip show the Cookie-import steps exactly once.
     */
    fun onHostResume() {
        pool.attach()
        totpAvailabilityCache = null
        probeTotpStep(manual = false)
        ensureTotpPolling()
        if (!pendingCookieImportHint) return
        pendingCookieImportHint = false
        CfDialogs.show(activity, palette, "导入 Cookie 接续登录",
            CfTheme.text(activity,
                "已在系统浏览器登录 Cloudflare？按下面步骤把登录" +
                    "状态带回当前账号：\n\n" +
                    "1. 在浏览器里复制 dash.cloudflare.com 的 Cookie；\n" +
                    "2. 打开本应用底部「导入」页，选择当前账号，" +
                    "用 Cookie 导入；\n" +
                    "3. 导入成功后重新打开控制台，即为登录状态。\n\n" +
                    "Cookie 等同于登录凭据，请勿分享给他人。",
                14f, color = palette.onSurface),
            listOf(CfDialogs.Action("知道了", primary = true) {
                it.dismiss()
            }))
    }

    private fun confirmClearData() {
        // Snapshot the target: every step acts on THIS account even if
        // the hosted account changes while clearing.
        val target = account
        CfDialogs.show(activity, palette, "清除此账号数据",
            CfTheme.text(activity,
                "将清除「${target.displayName}」在本机保存的 Cookie、缓存与网页存储，" +
                    "登录状态会变为未登录。账号记录本身保留。",
                14f, color = palette.onSurface),
            listOf(
                CfDialogs.Action("取消") { it.dismiss() },
                CfDialogs.Action("清除", primary = true, danger = true) {
                    it.dismiss()
                    clearData(target)
                },
            ))
    }

    private fun clearData(target: Account) {
        // Drop the resident page BEFORE wiping the profile, so the
        // live view cannot write cookies back (pool invariant).
        pool.removeAccount(target.id)
        // Current profile only; other accounts' profiles are untouched.
        ProfileWebView.clearProfile(activity, target.id) { cleared ->
            if (!cleared) {
                notice(
                    "操作失败：device WebView lacks multi-profile; " +
                        "refusing shared profile",
                )
                if (account.id == target.id) showAccount(account)
                return@clearProfile
            }
            try {
                accountStore.setLoginState(target.id, LoginState.LOGGED_OUT)
            } catch (e: Exception) {
                notice("数据已清除，但登录状态保存失败：$e")
                if (account.id == target.id) {
                    accountStore.byId(target.id)?.let { showAccount(it) }
                }
                return@clearProfile
            }
            onLoginStateChanged?.invoke(target.id, LoginState.LOGGED_OUT)
            val refreshed = accountStore.byId(target.id)
            if (refreshed != null && account.id == target.id) {
                // Fresh page in the wiped profile: lands on the
                // resolved open URL, which redirects to login.
                showAccount(refreshed)
            }
            notice("已清除账号数据：${target.displayName}")
        }
    }

    companion object {
        /** Cloudflare login: system-browser target and email fallback. */
        const val LOGIN_URL = "https://dash.cloudflare.com/login"

        const val TAG_TOTP_BAR = "totp-fill-bar"
        const val TAG_TOTP_TEXT = "totp-fill-text"
        const val TAG_TOTP_FILL = "totp-fill-button"
        const val TAG_TOTP_DISMISS = "totp-fill-dismiss"
        const val TAG_LOGIN_FILL_BAR = "login-fill-bar"
        const val TAG_LOGIN_FILL_TEXT = "login-fill-text"
        const val TAG_LOGIN_FILL = "login-fill-button"
        const val TAG_LOGIN_FILL_DISMISS = "login-fill-dismiss"

        private const val TOTP_WATCH_MILLIS = 180_000L
        private const val TOTP_POLL_MILLIS = 1_500L
        private const val TOTP_PROBE_MIN_INTERVAL_MILLIS = 1_200L
        private const val TOTP_AVAILABILITY_TTL_MILLIS = 30_000L
    }
}
