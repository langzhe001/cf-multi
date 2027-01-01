package io.github.cfmulti.cf_multi.web

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.text.InputType
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.webkit.WebView
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import io.github.cfmulti.cf_multi.core.Account
import io.github.cfmulti.cf_multi.core.LoginState
import io.github.cfmulti.cf_multi.R
import io.github.cfmulti.cf_multi.ui.CfTheme
import io.github.cfmulti.cf_multi.ui.CfWidgets

/**
 * Account operations the dashboard needs (lib/store.dart AccountStore).
 * MainActivity adapts the encrypted core store onto this interface.
 * Implementations throw on persistence failure; the page surfaces the
 * exact Dart error copy. [setLoginState] adapters must preserve the
 * source guard (native_bridge.dart): a probe UNKNOWN must not downgrade
 * a LOGGED_IN / LOGIN_PENDING account.
 */
interface DashboardAccountStore {
    /** All accounts, sorted by sortOrder ascending. */
    fun accounts(): List<Account>
    fun byId(id: String): Account?
    fun activeAccountId(): String?
    fun setActive(id: String?)
    fun setLoginState(id: String, state: LoginState)
}

/**
 * Dashboard host page: address bar, progress, back/forward/refresh,
 * account switch sheet, clear-current-account-data. Native port of
 * lib/pages/dashboard_page.dart with exact Chinese copy.
 *
 * Constructor contract (coordinator/MainActivity wiring):
 * - [activity]: host activity (dialogs, clipboard, WebView context).
 * - [accountStore]: see [DashboardAccountStore].
 * - [onBack]: leave the dashboard (header back affordance, unsupported
 *   panel 知道了， or system back once WebView history is exhausted —
 *   route Activity.onBackPressed to [handleSystemBack] first and call
 *   [onBack] only when it returns false).
 * - [onSwitchAccount]: notified with the new account id after a
 *   successful in-page switch (the page itself recreates the WebView
 *   under the other account's isolated profile and persists the active
 *   account via the store, matching the source switcher).
 * - [initialAccountId]: account to open; defaults to the store's active
 *   account, then the first account. Throws if no account resolves —
 *   the source page likewise required an account.
 * - [dashboardUrl] / [userAgentOverride]: user settings (CfSettings);
 *   the URL is sanitized through the Cloudflare allowlist plus
 *   [extraAllowedHosts] (user-configured hosts).
 * - [dark]: null = follow system night mode.
 * - [onLoginStateChanged]: optional probe-result observer (account list
 *   chip refresh); persistence already happens via the store.
 *
 * If MULTI_PROFILE is unsupported the page shows the honest unsupported
 * panel (exact main.dart copy) and never creates a shared-profile
 * WebView. Call [destroy] when the page is permanently removed.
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
    dark: Boolean? = null,
    private val onLoginStateChanged: ((accountId: String, state: LoginState) -> Unit)? = null,
) : LinearLayout(activity) {

    private val palette: CfTheme.Palette = CfTheme.palette(
        dark ?: ((activity.resources.configuration.uiMode and
            Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES),
    )
    private val homeUrl: String =
        WebNavPolicy.sanitizeDashboardUrl(dashboardUrl, extraAllowedHosts)

    private var account: Account = resolveInitialAccount(initialAccountId)
    private var webView: WebView? = null
    private var currentUrl: String = homeUrl
    private var title: String = ""
    private var canGoBack: Boolean = false
    private var canGoForward: Boolean = false
    private val supported: Boolean = ProfileWebView.isMultiProfileSupported()

    // Third-party login guidance: at most one dialog per dashboard
    // open (reset on account switch), so repeated IdP hops cannot
    // spam dialogs. Set when the user leaves for the system browser;
    // the next host resume then shows the Cookie-import steps once.
    private var idpDialogShown: Boolean = false
    private var pendingCookieImportHint: Boolean = false

    private val avatarView: TextView
    private val nameView: TextView
    private val subtitleView: TextView
    private val backButton: android.widget.ImageView
    private val forwardButton: android.widget.ImageView
    private val refreshButton: android.widget.ImageView
    private val addressField: EditText
    private val progressBar: ProgressBar
    private val host: FrameLayout

    private val callbacks = object : ProfileWebView.Callbacks {
        // Drop late callbacks from a previous account's view (source
        // channel guard): they must never write into the current UI.
        override fun onUrlChanged(
            accountId: String,
            url: String,
            canGoBack: Boolean,
            canGoForward: Boolean,
        ) {
            if (accountId != account.id) return
            currentUrl = url
            this@DashboardPage.canGoBack = canGoBack
            this@DashboardPage.canGoForward = canGoForward
            refreshNavButtons()
            // Never stomp text the user is typing.
            if (!addressField.hasFocus() && addressField.text.toString() != url) {
                addressField.setText(url)
            }
        }

        override fun onTitleChanged(accountId: String, title: String) {
            if (accountId != account.id) return
            this@DashboardPage.title = title
            refreshHeader()
        }

        override fun onProgress(accountId: String, progress: Double) {
            if (accountId != account.id || !progress.isFinite()) return
            if (progress >= 1.0) {
                progressBar.visibility = View.INVISIBLE
            } else {
                progressBar.visibility = View.VISIBLE
                progressBar.progress =
                    (progress.coerceIn(0.0, 1.0) * 1000).toInt()
            }
        }

        override fun onLoginState(accountId: String, state: LoginState) {
            if (accountId != account.id) return
            try {
                accountStore.setLoginState(accountId, state)
            } catch (e: Exception) {
                // Persistence failure must not escape; next load retries.
                return
            }
            onLoginStateChanged?.invoke(accountId, state)
            accountStore.byId(accountId)?.let { refreshed ->
                if (account.id == accountId) {
                    account = refreshed
                    refreshHeader()
                }
            }
        }

        override fun onThirdPartyLogin(accountId: String, provider: String) {
            if (accountId != account.id) return
            handleThirdPartyLogin(provider)
        }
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
        header.addView(iconButton(R.drawable.ic_chevron_left, "返回") { onBack() })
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
        header.addView(iconButton(R.drawable.ic_swap_horiz, "切换账号") { showSwitcher() })
        val moreButton = iconButton(R.drawable.ic_more_vert, "更多操作") {}
        moreButton.setOnClickListener { showMoreMenu(moreButton) }
        header.addView(moreButton)
        addView(header)

        // Address row: back / forward / refresh / address field.
        val addressRow = LinearLayout(activity).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), 0, dp(8), dp(8))
        }
        backButton = iconButton(R.drawable.ic_chevron_left, "后退") {
            if (canGoBack) webView?.goBack()
        }
        forwardButton = iconButton(R.drawable.ic_chevron_right, "前进") {
            if (canGoForward) webView?.goForward()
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
        }
        addView(progressBar, LayoutParams(LayoutParams.MATCH_PARENT, dp(2)))

        host = FrameLayout(activity)
        addView(host, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))

        refreshHeader()
        refreshNavButtons()
        if (supported) {
            attachWebView()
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
        avatarView.text = account.initial
        avatarView.background = CfTheme.oval(account.displayColorValue)
        nameView.text = account.name
        subtitleView.text = title.ifEmpty { account.loginState.label }
    }

    private fun refreshNavButtons() {
        val enabled = supported && webView != null
        backButton.isEnabled = enabled && canGoBack
        forwardButton.isEnabled = enabled && canGoForward
        refreshButton.isEnabled = enabled
        addressField.isEnabled = supported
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

    private fun attachWebView() {
        val hostedId = account.id
        val created = ProfileWebView.create(
            context = activity,
            accountId = hostedId,
            url = homeUrl,
            userAgentOverride = userAgentOverride,
            extraAllowedHosts = extraAllowedHosts,
            callbacks = callbacks,
        )
        if (created == null) {
            // Raced with support loss / blank id: fail closed, honest UI.
            showUnsupportedPanel()
            return
        }
        webView = created
        host.removeAllViews()
        host.addView(
            created,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ),
        )
        refreshNavButtons()
    }

    /** Exact main.dart unsupported copy; never a shared profile. */
    private fun showUnsupportedPanel() {
        webView = null
        host.removeAllViews()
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
        host.addView(
            panel,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ),
        )
        refreshNavButtons()
    }

    /**
     * System back walks WebView history first (source PopScope parity).
     * Returns true when the press was consumed by history; the caller
     * leaves the page (onBack) only when this returns false.
     */
    fun handleSystemBack(): Boolean {
        val view = webView ?: return false
        if (view.canGoBack()) {
            view.goBack()
            return true
        }
        return false
    }

    /** Release the hosted WebView. Profile/session data is untouched. */
    fun destroy() {
        ProfileWebView.destroy(webView)
        webView = null
        host.removeAllViews()
    }

    private fun notice(message: String) {
        Toast.makeText(activity, message, Toast.LENGTH_SHORT).show()
    }

    private fun submitAddress(raw: String) {
        val url = WebNavPolicy.normalizeAddressInput(raw)
        if (url == null) {
            if (raw.isNotBlank()) notice("地址格式不正确")
            return
        }
        currentUrl = url
        webView?.loadUrl(url)
    }

    private fun copyCurrentUrl() {
        try {
            val clipboard = activity.getSystemService(
                Context.CLIPBOARD_SERVICE,
            ) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("url", currentUrl))
            notice("已复制当前地址")
        } catch (e: Exception) {
            notice("复制失败：$e")
        }
    }

    private fun showMoreMenu(anchor: View) {
        val menu = PopupMenu(activity, anchor)
        menu.menu.add(0, 1, 0, "回到控制台首页")
        menu.menu.add(0, 2, 1, "复制当前地址")
        menu.menu.add(0, 3, 2, "清除此账号数据")
        menu.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                1 -> submitAddress(homeUrl)
                2 -> copyCurrentUrl()
                3 -> confirmClearData()
            }
            true
        }
        menu.show()
    }

    private fun showSwitcher() {
        val accounts = accountStore.accounts()
        val list = LinearLayout(activity).apply { orientation = VERTICAL }
        lateinit var dialog: AlertDialog
        for (candidate in accounts) {
            val isCurrent = candidate.id == account.id
            val row = LinearLayout(activity).apply {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(16), dp(10), dp(16), dp(10))
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    dialog.dismiss()
                    switchTo(candidate)
                }
            }
            row.addView(
                TextView(activity).apply {
                    text = candidate.initial
                    gravity = Gravity.CENTER
                    setTextColor(Color.WHITE)
                    textSize = 16f
                    typeface = Typeface.DEFAULT_BOLD
                    background = CfTheme.oval(candidate.displayColorValue)
                },
                LayoutParams(dp(36), dp(36)).apply { marginEnd = dp(12) },
            )
            val texts = LinearLayout(activity).apply {
                orientation = VERTICAL
            }
            texts.addView(TextView(activity).apply {
                text = candidate.name
                textSize = 15f
                setTextColor(palette.onSurface)
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
            })
            texts.addView(TextView(activity).apply {
                text = candidate.emailHint?.takeIf { it.isNotBlank() }
                    ?: candidate.loginState.label
                textSize = 12f
                setTextColor(palette.onSurfaceVariant)
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
            })
            row.addView(texts, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
            row.addView(TextView(activity).apply {
                text = if (isCurrent) "当前" else candidate.loginState.label
                textSize = 13f
                setTextColor(
                    if (isCurrent) palette.primary
                    else palette.onSurfaceVariant,
                )
            })
            list.addView(row)
        }
        dialog = AlertDialog.Builder(activity)
            .setTitle("切换账号")
            .setView(ScrollView(activity).apply { addView(list) })
            .create()
        dialog.show()
    }

    private fun switchTo(picked: Account) {
        if (picked.id == account.id) return
        try {
            accountStore.setActive(picked.id)
        } catch (e: Exception) {
            notice("切换失败：$e")
            return
        }
        // Re-read: the sheet snapshot may carry a stale login state.
        val target = accountStore.byId(picked.id) ?: picked
        ProfileWebView.destroy(webView)
        webView = null
        account = target
        currentUrl = homeUrl
        title = ""
        idpDialogShown = false
        pendingCookieImportHint = false
        canGoBack = false
        canGoForward = false
        progressBar.visibility = View.INVISIBLE
        addressField.setText(currentUrl)
        refreshHeader()
        if (supported) attachWebView() else showUnsupportedPanel()
        onSwitchAccount(target.id)
        notice("已切换到账号：${picked.name}")
    }

    /**
     * Known IdP login navigation was intercepted (never loaded here:
     * Google et al. reject embedded WebViews with
     * disallowed_useragent). Offer the system browser, email/password
     * in this WebView, or staying put. Returns true when the dialog
     * was shown; false when suppressed by the once-per-open guard
     * (the navigation is blocked either way). Internal for tests.
     */
    internal fun handleThirdPartyLogin(provider: String): Boolean {
        if (idpDialogShown) return false
        idpDialogShown = true
        AlertDialog.Builder(activity)
            .setTitle("第三方登录")
            .setMessage(
                "检测到 $provider 登录。$provider 等第三方登录会拦截" +
                    "应用内置浏览器（disallowed_useragent），在这里" +
                    "继续大概率会被拒绝。\n\n" +
                    "建议打开系统浏览器登录 Cloudflare，完成后返回" +
                    "本应用，到「导入」页用 Cookie 导入接续当前账号。" +
                    "也可以改用邮箱密码在本页登录。",
            )
            .setPositiveButton("打开浏览器") { _, _ ->
                openSystemBrowserLogin()
            }
            .setNeutralButton("改用邮箱密码") { _, _ ->
                // Stay in this account's isolated WebView, back at
                // the Cloudflare email/password login page.
                currentUrl = LOGIN_URL
                if (!addressField.hasFocus()) {
                    addressField.setText(LOGIN_URL)
                }
                webView?.loadUrl(LOGIN_URL)
            }
            .setNegativeButton("取消", null)
            .show()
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
     * Host activity resumed. After a system-browser login trip, show
     * the Cookie-import steps exactly once; otherwise a no-op.
     * MainActivity forwards onResume here.
     */
    fun onHostResume() {
        if (!pendingCookieImportHint) return
        pendingCookieImportHint = false
        AlertDialog.Builder(activity)
            .setTitle("导入 Cookie 接续登录")
            .setMessage(
                "已在系统浏览器登录 Cloudflare？按下面步骤把登录" +
                    "状态带回当前账号：\n\n" +
                    "1. 在浏览器里复制 dash.cloudflare.com 的 Cookie；\n" +
                    "2. 打开本应用底部「导入」页，选择当前账号，" +
                    "用 Cookie 导入；\n" +
                    "3. 导入成功后重新打开控制台，即为登录状态。\n\n" +
                    "Cookie 等同于登录凭据，请勿分享给他人。",
            )
            .setPositiveButton("知道了", null)
            .show()
    }

    private fun confirmClearData() {
        // Snapshot the target: every step acts on THIS account even if
        // the hosted account changes while clearing.
        val target = account
        AlertDialog.Builder(activity)
            .setTitle("清除此账号数据")
            .setMessage(
                "将清除「${target.name}」在本机保存的 Cookie、缓存与网页存储，" +
                    "登录状态会变为未登录。账号记录本身保留。",
            )
            .setNegativeButton("取消", null)
            .setPositiveButton("清除") { _, _ -> clearData(target) }
            .show()
    }

    private fun clearData(target: Account) {
        // Current profile only; other accounts' profiles are untouched.
        ProfileWebView.clearProfile(activity, target.id) { cleared ->
            if (!cleared) {
                notice(
                    "操作失败：device WebView lacks multi-profile; " +
                        "refusing shared profile",
                )
                return@clearProfile
            }
            try {
                accountStore.setLoginState(target.id, LoginState.LOGGED_OUT)
            } catch (e: Exception) {
                notice("数据已清除，但登录状态保存失败：$e")
                return@clearProfile
            }
            onLoginStateChanged?.invoke(target.id, LoginState.LOGGED_OUT)
            val refreshed = accountStore.byId(target.id)
            if (refreshed != null && account.id == target.id) {
                account = refreshed
                refreshHeader()
            }
            notice("已清除账号数据：${target.name}")
        }
    }

    companion object {
        /** Cloudflare login: system-browser target and email fallback. */
        const val LOGIN_URL = "https://dash.cloudflare.com/login"
    }
}
