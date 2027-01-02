package io.github.cfmulti.cf_multi

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.res.Configuration
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.inputmethod.InputMethodManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import io.github.cfmulti.cf_multi.core.Account
import io.github.cfmulti.cf_multi.core.BackupEngine
import io.github.cfmulti.cf_multi.core.BackupException
import io.github.cfmulti.cf_multi.core.BackupMode
import io.github.cfmulti.cf_multi.core.BackupPayload
import io.github.cfmulti.cf_multi.core.BackupRawKv
import io.github.cfmulti.cf_multi.core.AccountStore
import io.github.cfmulti.cf_multi.core.CfSettings
import io.github.cfmulti.cf_multi.core.ConnectivityLogic
import io.github.cfmulti.cf_multi.core.CredentialKind
import io.github.cfmulti.cf_multi.core.CryptoOperationException
import io.github.cfmulti.cf_multi.core.CryptoUnavailableException
import io.github.cfmulti.cf_multi.core.AndroidVaultUnlockGate
import io.github.cfmulti.cf_multi.core.EncryptedFileKvStore
import io.github.cfmulti.cf_multi.core.FingerprintConfig
import io.github.cfmulti.cf_multi.core.FingerprintStore
import io.github.cfmulti.cf_multi.core.ResourcesStore
import io.github.cfmulti.cf_multi.core.StoredCredentialKind
import io.github.cfmulti.cf_multi.core.VaultAutofill
import io.github.cfmulti.cf_multi.core.MigratingVaultEnvelope
import io.github.cfmulti.cf_multi.core.SignatureGuard
import io.github.cfmulti.cf_multi.core.VaultAuthRequiredException
import io.github.cfmulti.cf_multi.core.VaultIntegrityException
import io.github.cfmulti.cf_multi.core.VaultStore
import io.github.cfmulti.cf_multi.core.VaultUnlockGate
import io.github.cfmulti.cf_multi.core.IsoTime
import io.github.cfmulti.cf_multi.core.LoginExpiry
import io.github.cfmulti.cf_multi.core.GlobalSearchResult
import io.github.cfmulti.cf_multi.core.GlobalSearchSection
import io.github.cfmulti.cf_multi.core.RecentVisitPolicy
import io.github.cfmulti.cf_multi.core.RecentVisitsStore
import io.github.cfmulti.cf_multi.core.LoginState
import io.github.cfmulti.cf_multi.core.OpenMode
import io.github.cfmulti.cf_multi.core.PassphraseEnvelope
import io.github.cfmulti.cf_multi.core.PrefetchEngine
import io.github.cfmulti.cf_multi.core.PersistentAccountStore
import io.github.cfmulti.cf_multi.core.QuotaSummary
import io.github.cfmulti.cf_multi.core.SettingsStore
import io.github.cfmulti.cf_multi.core.UiStateStore
import io.github.cfmulti.cf_multi.importing.CookieEntry
import io.github.cfmulti.cf_multi.importing.ImportAccountRef
import io.github.cfmulti.cf_multi.importing.ImportAccountStore
import io.github.cfmulti.cf_multi.importing.ImportPage
import io.github.cfmulti.cf_multi.importing.ImportTokenStore
import io.github.cfmulti.cf_multi.importing.MetadataAccount
import io.github.cfmulti.cf_multi.importing.PassphraseCrypto
import io.github.cfmulti.cf_multi.importing.ProfileCookieSink
import io.github.cfmulti.cf_multi.importing.GraphqlHttpClient
import io.github.cfmulti.cf_multi.importing.GraphqlUsageApi
import io.github.cfmulti.cf_multi.importing.ResourcesApi
import io.github.cfmulti.cf_multi.importing.UsageCachePolicy
import io.github.cfmulti.cf_multi.importing.UsageStore
import io.github.cfmulti.cf_multi.importing.buildQuotaSummary
import io.github.cfmulti.cf_multi.importing.ResourcesHttpClient
import io.github.cfmulti.cf_multi.ui.AccountGateway
import io.github.cfmulti.cf_multi.ui.ScrollPreserve
import io.github.cfmulti.cf_multi.ui.BackupGateway
import io.github.cfmulti.cf_multi.ui.AccountListPage
import io.github.cfmulti.cf_multi.ui.AccountUi
import io.github.cfmulti.cf_multi.ui.CfDialogs
import io.github.cfmulti.cf_multi.ui.CfSnack
import io.github.cfmulti.cf_multi.ui.CfTheme
import io.github.cfmulti.cf_multi.ui.CfWidgets
import io.github.cfmulti.cf_multi.ui.SettingsGateway
import io.github.cfmulti.cf_multi.ui.SettingsPage
import io.github.cfmulti.cf_multi.ui.FingerprintPage
import io.github.cfmulti.cf_multi.ui.GlobalSearchPage
import io.github.cfmulti.cf_multi.ui.RecentVisitsPage
import io.github.cfmulti.cf_multi.ui.ResourcesPage
import io.github.cfmulti.cf_multi.ui.SettingsUi
import io.github.cfmulti.cf_multi.ui.ToolsPage
import io.github.cfmulti.cf_multi.ui.VaultPage
import io.github.cfmulti.cf_multi.mcp.*
import io.github.cfmulti.cf_multi.web.DashboardAccountStore
import io.github.cfmulti.cf_multi.web.DashboardPage
import io.github.cfmulti.cf_multi.web.ImportCookie
import io.github.cfmulti.cf_multi.web.ProfileWebView

/**
 * INTERFACES addendum — cross-shard contracts as actually wired here
 * (all direct calls, no reflection):
 *
 * core (shard A):
 *   PersistentAccountStore(kv).load() / .accounts / .byId(id) /
 *     .activeAccountId / .search(q) / .add(name,colorValue,emailHint,
 *     cfAccountId) / .update(Account) / .remove(id) /
 *     .reorder(orderedIds) / .setActive(id?) /
 *     .setLoginState(id, UiLoginState) / .applyTokenPrefill(...) /
 *     .markLoginPending(id, CredentialKind) / .replaceAllFromImport(...)
 *   SettingsStore(kv).load() / .settings: CfSettings / .update(CfSettings)
 *   Account(id,label,email,cloudflareAccountId,tags,credentialKind,
 *     colorValue,loginState,sortOrder,createdAtMillis,updatedAtMillis,...)
 *     with UI aliases name/emailHint/cfAccountId/displayColorValue.
 *   PassphraseEnvelope.encrypt(plaintext, passphrase) /
 *     .decrypt(envelope, passphrase)
 *
 * web (shard C):
 *   DashboardPage(activity, store: DashboardAccountStore, onBack,
 *     onSwitchAccount, initialAccountId, dashboardUrl,
 *     userAgentOverride, extraAllowedHosts, dark, onLoginStateChanged)
 *     : View, fun handleSystemBack(): Boolean, fun destroy()
 *   ProfileWebView.isMultiProfileSupported() /
 *     .deleteProfile(context, accountId): Boolean /
 *     .clearCache(context, accountIds) /
 *     .importCookies(context, accountId, List<ImportCookie>): Int /
 *     .processPendingDeletes(context)  (once at startup)
 *
 * importing (shard D):
 *   ImportPage(activity, store: ImportAccountStore, onDone,
 *     onOpenLogin: (accountId) -> Unit, profileSink: ProfileCookieSink,
 *     passphraseCrypto: PassphraseCrypto) : View,
 *     fun refresh(), fun clearSecrets()
 *
 * ui (shard B, this file): single-activity page swapping over
 * Page{ACCOUNTS,DASHBOARD,IMPORT,SETTINGS}; pages stay alive across tab
 * switches (IndexedStack parity), the dashboard is created fresh per
 * open and destroyed on leave (pushed-route parity), leaving the import
 * tab clears its secret fields, and every tab switch drops focus /
 * hides the keyboard. Startup is fail-closed: crypto unavailable or
 * stored data unreadable shows the fatal page instead of silently
 * falling back to in-memory state (lib/main.dart parity).
 */
enum class Page { ACCOUNTS, DASHBOARD, IMPORT, VAULT, TOOLS, SETTINGS }

class MainActivity : Activity() {

    /**
     * Everything the shell needs, adapted from the real shards in
     * [buildProductionDependencies]. Tests inject fakes through
     * [dependenciesOverride] so the real Activity can be pumped in
     * Robolectric without Android Keystore / WebView profiles.
     */
    class Dependencies(
        val accountGateway: AccountGateway,
        val settingsGateway: SettingsGateway,
        val multiProfileSupported: () -> Boolean,
        val deleteProfile: (accountId: String) -> Unit,
        val clearCache: () -> Unit,
        val dashboardFactory: (accountId: String) -> View,
        val importFactory: () -> View,
        val version: String,
        val vaultFactory: (() -> View)? = null,
        val overlayFactory: ((kind: String, account: Account) -> View?)? = null,
        val fingerprintProvider: (String) -> FingerprintConfig? = { null },
        val hasVaultEntry: (String) -> Boolean = { false },
        val fillLogin: (Account, android.webkit.WebView?, String) -> Unit =
            { _, _, _ -> },
        val onActivityResultHook: (Int, Int) -> Boolean = { _, _ -> false },
        val mcpFactory: (() -> View)? = null,
        /** Live-read a core account by id (accountStore.byId in
         *  production). The shell only holds the AccountUi projection,
         *  so overlay entries resolve the fresh core record through
         *  this before showing; null falls back to the passed item. */
        val coreAccountById: (String) -> Account? = { null },
        val templateManager: io.github.cfmulti.cf_multi.ui.template.TemplateManager? = null,
        /** Background resources prefetch; null in tests. */
        val prefetchFactory: (() -> PrefetchEngine)? = null,
        /** Persisted 登录已过期 badge ids (UiStateStore tail key);
         *  empty in tests unless injected. */
        val loginExpiredIds: () -> Set<String> = { emptySet() },
        /** Global search overlay factory; null = entry hidden. */
        val globalSearchFactory: (() -> View)? = null,
        /** Recent-visits overlay factory; null = settings row hidden. */
        val recentVisitsFactory: (() -> View)? = null,
        val recentVisitsEnabledProvider: (() -> Boolean)? = null,
        val onRecentVisitsEnabledChanged: ((Boolean) -> Unit)? = null,
        val onClearRecentVisits: (() -> Unit)? = null,
        val recentVisitsCountProvider: () -> Int = { 0 },
        /** Full-app backup/restore gateway; null = section hidden. */
        val backupGateway: BackupGateway? = null,
    )

    private var deps: Dependencies? = null
    private var currentPage: Page = Page.ACCOUNTS
    private var root: FrameLayout? = null
    private var pageHost: FrameLayout? = null
    private var bottomBar: LinearLayout? = null
    private var accountPage: AccountListPage? = null
    private var settingsPage: SettingsPage? = null
    private var importPage: View? = null
    private var dashboardPage: View? = null
    private var dashboardOpen: Boolean = false
    private var vaultPage: View? = null
    private var toolsPage: ToolsPage? = null
    private var overlayPage: View? = null
    private var navBarInset: Int = 0
    private var statusInsetTop: Int = 0

    // Offline banner (slice C): connectivity state survives shell /
    // theme rebuilds (fields, not view state); the banner view is
    // recreated per buildShell with the current palette.
    private var online: Boolean = true
    private var offlineDismissed: Boolean = false
    private var offlineBanner: LinearLayout? = null
    private var connectivityManager: ConnectivityManager? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    /** Coalesces prefetch-completion list refreshes (UI thread). */
    private var accountRefreshPending: Boolean = false

    // Vault SAF round-trip state. The export envelope is ciphertext
    // (passphrase envelope); it is held only until the picker returns
    // and is never logged. Process death mid-picker drops both, and
    // the result handler then asks the user to retry.
    private var pendingVaultExportEnvelope: String? = null
    private var pendingVaultImportCallback: ((String) -> Unit)? = null

    // Full-app backup SAF round-trip state (ciphertext bytes only;
    // process death mid-picker drops both and the user retries).
    private var pendingBackupExport: Pair<ByteArray, (String?) -> Unit>? =
        null
    private var pendingBackupImportCallback:
        ((ByteArray?, String?) -> Unit)? = null

    // Background resources prefetch (slice A): created ~1.5s after the
    // first frame, shut down in onDestroy. The pending runnable is
    // removed on destroy so a fast exit never starts it.
    private var prefetchEngine: PrefetchEngine? = null
    private var prefetchStartRunnable: Runnable? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Predictive back (targetSdk 36): onBackPressed is not called;
        // register the framework dispatcher so back walks
        // dashboard history -> accounts tab -> exit, in that order.
        if (Build.VERSION.SDK_INT >= 33) {
            onBackInvokedDispatcher.registerOnBackInvokedCallback(
                android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT
            ) {
                if (!handleBackPress()) finish()
            }
        }
        start()
    }

    private fun start() {
        val built = try {
            dependenciesOverride?.invoke(this) ?: buildProductionDependencies()
        } catch (e: Exception) {
            showFatal(fatalMessage(e))
            return
        }
        deps = built
        // Probe + register before first shell so an offline cold
        // start shows the banner immediately (and skips prefetch).
        registerConnectivity()
        buildShell()
        show(Page.ACCOUNTS)
        schedulePrefetch(built)
    }

    /** Non-blocking prefetch kick-off: ~1.5s after the first frame so
     *  cold start / first paint never compete with it. Planning and
     *  fetching all run on the engine's background pool. Idempotent
     *  across fatal-page retries (one engine per activity). */
    private fun schedulePrefetch(built: Dependencies) {
        val factory = built.prefetchFactory ?: return
        if (prefetchEngine != null || prefetchStartRunnable != null) return
        // Offline: do not even create the engine. The reconnect
        // transition re-calls schedulePrefetch (see
        // onConnectivityObserved), so nothing is lost.
        if (!online) return
        val runnable = Runnable {
            prefetchStartRunnable = null
            if (isDestroyed || isFinishing) return@Runnable
            // Went offline (or a group refresh created the engine)
            // during the delay: skip; reconnect reschedules.
            if (!online || prefetchEngine != null) return@Runnable
            prefetchEngine = try {
                factory().also { it.start() }
            } catch (e: Exception) {
                null // background best-effort; never break startup
            }
        }
        prefetchStartRunnable = runnable
        window.decorView.postDelayed(runnable, 1_500L)
    }

    /** The prefetch engine, creating it on demand via the same
     *  factory (group refresh before the scheduled kick-off, or
     *  after an offline start). Cancels the pending kick-off so
     *  it cannot create a second engine over this one. Null when
     *  no factory is wired (tests) or creation fails. */
    private fun ensurePrefetchEngine(): PrefetchEngine? {
        prefetchEngine?.let { return it }
        val factory = deps?.prefetchFactory ?: return null
        prefetchStartRunnable?.let { window.decorView.removeCallbacks(it) }
        prefetchStartRunnable = null
        val engine = try {
            factory()
        } catch (e: Exception) {
            return null
        }
        prefetchEngine = engine
        return engine
    }

    /** AccountGateway.refreshGroup: user-intent forced refresh of
     *  one group's accounts through the prefetch engine (token /
     *  CF-id / in-flight / 429-backoff rules still apply inside).
     *  Offline is a snack, not a silent no-op. */
    private fun refreshGroupAccounts(ids: List<String>) {
        if (ids.isEmpty()) return
        if (!online) {
            runOnUiThread {
                if (!isDestroyed) {
                    CfSnack.show(this, palette(), "已离线，未刷新")
                }
            }
            return
        }
        ensurePrefetchEngine()?.refreshAccounts(ids.toSet())
    }

    /** Prefetch job finished (pool thread): refresh the account
     *  list from the updated caches, coalesced so a burst of
     *  completions rebuilds the list once. */
    private fun onPrefetchJobFinished() {
        window.decorView.post {
            if (isDestroyed || accountRefreshPending) return@post
            accountRefreshPending = true
            window.decorView.postDelayed({
                accountRefreshPending = false
                if (!isDestroyed) accountPage?.refresh()
            }, 250L)
        }
    }

    // ---- connectivity / offline banner (slice C) --------------------

    /**
     * Initial probe + callback registration. Online = a network
     * with NET_CAPABILITY_INTERNET; VALIDATED is not required
     * (captive portal counts as online-ish — see
     * core/Connectivity.kt). minSdk is 23, so
     * registerDefaultNetworkCallback (API 24+) is guarded; API 23
     * falls back to registerNetworkCallback for INTERNET networks
     * (API 21+), same callback, probe-based state either way.
     * Fail-open: any platform/shadow error leaves [online] true
     * and no callback, i.e. pre-slice behaviour.
     */
    private fun registerConnectivity() {
        if (networkCallback != null) return
        val cm = try {
            getSystemService(ConnectivityManager::class.java)
        } catch (e: Exception) {
            null
        } ?: return
        connectivityManager = cm
        online = probeOnline(cm)
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                onConnectivityObserved(probeOnline(cm))
            }

            override fun onLost(network: Network) {
                // Probe, don't assume offline: a new default may
                // already be active (wifi -> cellular handover).
                onConnectivityObserved(probeOnline(cm))
            }

            override fun onCapabilitiesChanged(
                network: Network,
                capabilities: NetworkCapabilities,
            ) {
                // Default-network callback (API 24+): this network
                // IS the default, its capabilities decide. The
                // API 23 fallback watches every INTERNET network,
                // so one network losing the capability must not
                // read as offline while another remains: probe.
                onConnectivityObserved(
                    if (Build.VERSION.SDK_INT >= 24) {
                        ConnectivityLogic.isOnline(
                            listOf(
                                capabilities.hasCapability(
                                    NetworkCapabilities
                                        .NET_CAPABILITY_INTERNET,
                                ),
                            ),
                        )
                    } else {
                        probeOnline(cm)
                    },
                )
            }
        }
        try {
            if (Build.VERSION.SDK_INT >= 24) {
                cm.registerDefaultNetworkCallback(callback)
            } else {
                cm.registerNetworkCallback(
                    NetworkRequest.Builder()
                        .addCapability(
                            NetworkCapabilities.NET_CAPABILITY_INTERNET,
                        )
                        .build(),
                    callback,
                )
            }
            networkCallback = callback
        } catch (e: Exception) {
            // No live updates; initial probe state stands.
            networkCallback = null
        }
    }

    private fun unregisterConnectivity() {
        val callback = networkCallback ?: return
        networkCallback = null
        try {
            connectivityManager?.unregisterNetworkCallback(callback)
        } catch (e: Exception) {
            // Already unregistered / shadow gap: nothing to leak
            // beyond this activity, which is being destroyed.
        }
        connectivityManager = null
    }

    /** Current online state from the active network. Fail-open
     *  (true) on platform error; a genuinely absent network is
     *  offline. */
    private fun probeOnline(cm: ConnectivityManager): Boolean = try {
        val network = cm.activeNetwork
        val capabilities = network?.let { cm.getNetworkCapabilities(it) }
        ConnectivityLogic.isOnline(
            listOf(
                capabilities?.hasCapability(
                    NetworkCapabilities.NET_CAPABILITY_INTERNET,
                ) ?: false,
            ),
        )
    } catch (e: Exception) {
        true
    }

    /** Apply an observed state on the UI thread (callbacks arrive
     *  on a binder thread). Reconnect auto-hides the banner,
     *  re-arms the dismiss, and resumes prefetch. */
    private fun onConnectivityObserved(observedOnline: Boolean) {
        runOnUiThread {
            if (isDestroyed) return@runOnUiThread
            val previousOnline = online
            offlineDismissed = ConnectivityLogic.nextDismissed(
                previousOnline, observedOnline, offlineDismissed,
            )
            online = observedOnline
            applyOfflineBanner()
            if (observedOnline && !previousOnline) {
                val engine = prefetchEngine
                if (engine != null) {
                    engine.start() // replan; in-flight deduped
                } else {
                    deps?.let { schedulePrefetch(it) }
                }
            }
        }
    }

    /** Fixed-height top strip below the status inset, above
     *  pageHost; pageHost top padding reserves its height while
     *  visible (see [applyOfflineBanner]) so it never permanently
     *  covers page content or the bottom bar. */
    private fun buildOfflineBanner(p: CfTheme.Palette): LinearLayout =
        LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            tag = TAG_OFFLINE_BANNER
            // Opaque warning surface (alpha FF in both palettes).
            setBackgroundColor(p.warningContainer)
            setPadding(
                CfTheme.dp(this@MainActivity, CfTheme.GUTTER), 0,
                CfTheme.dp(this@MainActivity, 8), 0,
            )
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                CfTheme.dp(this@MainActivity, OFFLINE_BANNER_HEIGHT_DP),
                Gravity.TOP,
            ).apply { topMargin = statusInsetTop }
            elevation = CfTheme.dp(this@MainActivity, 4).toFloat()
            addView(
                CfWidgets.icon(
                    this@MainActivity, R.drawable.ic_warning,
                    p.onWarningContainer, 18,
                ),
            )
            addView(
                View(this@MainActivity),
                LinearLayout.LayoutParams(
                    CfTheme.dp(this@MainActivity, 8), 1,
                ),
            )
            addView(
                CfTheme.text(
                    this@MainActivity, "当前离线，数据可能不是最新", 13f,
                    semibold = true, color = p.onWarningContainer,
                ).apply {
                    maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.END
                },
                LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f,
                ),
            )
            addView(
                CfWidgets.iconButton(
                    this@MainActivity, p, R.drawable.ic_clear,
                    "关闭离线提示", tint = p.onWarningContainer,
                ) {
                    // Hides until the next offline transition.
                    offlineDismissed = true
                    applyOfflineBanner()
                },
            )
        }

    /** Sync banner visibility/position and the pageHost top
     *  padding (status inset + banner height while visible).
     *  Safe before the shell exists (no-op on null views). */
    private fun applyOfflineBanner() {
        val visible = ConnectivityLogic.bannerVisible(
            online, offlineDismissed,
        )
        offlineBanner?.let { banner ->
            banner.visibility = if (visible) View.VISIBLE else View.GONE
            (banner.layoutParams as? FrameLayout.LayoutParams)?.let {
                it.topMargin = statusInsetTop
                banner.layoutParams = it
            }
        }
        pageHost?.setPadding(
            0,
            statusInsetTop + if (visible) {
                CfTheme.dp(this, OFFLINE_BANNER_HEIGHT_DP)
            } else {
                0
            },
            0, 0,
        )
    }

    /** Sanitized fatal copy (main.dart _fatalMessage): raw exception
     *  text can embed stored payload snippets, so only known-safe
     *  messages pass through. */
    private fun fatalMessage(error: Exception): String = when (error) {
        is CryptoUnavailableException -> error.message ?: "原生加密不可用。"
        is CryptoOperationException -> error.message ?: "原生加密操作失败。"
        is IllegalArgumentException ->
            "本地保存的数据损坏或无法解密。为避免覆盖原有数据，" +
                "已停止启动且未清除任何内容。"
        else -> "启动失败（${error.javaClass.simpleName}），" +
            "已停止启动且未清除任何内容。"
    }

    private fun showFatal(message: String) {
        val p = palette()
        val backdrop = CfWidgets.backdrop(this, p)
        backdrop.addView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(CfTheme.dp(this@MainActivity, 32),
                CfTheme.dp(this@MainActivity, 32),
                CfTheme.dp(this@MainActivity, 32),
                CfTheme.dp(this@MainActivity, 32))
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER)
            addView(CfWidgets.icon(this@MainActivity, R.drawable.ic_lock,
                p.onSurfaceVariant, 48))
            addView(View(this@MainActivity), LinearLayout.LayoutParams(
                1, CfTheme.dp(this@MainActivity, 16)))
            addView(CfTheme.text(this@MainActivity, "无法安全启动", 20f,
                semibold = true, color = p.onSurface))
            addView(View(this@MainActivity), LinearLayout.LayoutParams(
                1, CfTheme.dp(this@MainActivity, 8)))
            addView(CfTheme.text(this@MainActivity, message, 14f,
                color = p.onSurfaceVariant).apply {
                gravity = Gravity.CENTER
            })
            addView(View(this@MainActivity), LinearLayout.LayoutParams(
                1, CfTheme.dp(this@MainActivity, 20)))
            addView(CfWidgets.primaryButton(this@MainActivity, p, "重试") {
                start()
            })
        })
        setContentView(backdrop)
        applySystemBars(p)
    }

    // ---- shell -------------------------------------------------------

    private fun isDark(): Boolean {
        val mode = deps?.settingsGateway?.settings()?.themeModeIndex ?: 0
        val systemNight = (resources.configuration.uiMode and
            Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        return CfTheme.resolveDark(mode, systemNight)
    }

    private fun palette(): CfTheme.Palette = CfTheme.palette(isDark())

    /** Dark state the current shell was built with. */
    private var appliedDark: Boolean? = null

    /**
     * Manifest keeps uiMode in configChanges (resident WebViews must
     * not reload), so a system dark/light toggle arrives here
     * instead of recreating the activity. Without this the shell —
     * bottom bar included — kept the old palette while pages that
     * refresh on tab switch re-paletted, leaving a light capsule
     * over a dark UI (device screenshot). Rebuild instantly when
     * the effective theme actually flips.
     */
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        // applyTheme itself no-ops when the effective palette did
        // not flip (e.g. system toggle while pinned light/dark).
        applyTheme()
    }

    private fun buildShell() {
        val d = deps ?: return
        val p = palette()
        appliedDark = p.dark
        val backdrop = CfWidgets.backdrop(this, p)
        root = backdrop
        pageHost = FrameLayout(this)
        backdrop.addView(pageHost, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT))
        // Offline banner: top overlay strip over pageHost, under
        // the bottom bar (added later). State (online/dismissed)
        // lives in fields, so a theme rebuild preserves it and
        // only re-palettes the strip.
        offlineBanner = buildOfflineBanner(p)
        backdrop.addView(offlineBanner)
        applyOfflineBanner()

        accountPage = AccountListPage(
            activity = this,
            gateway = d.accountGateway,
            paletteProvider = { palette() },
            onOpenAccount = { account -> openDashboard(account.id) },
            onDeleteAccountData = { account -> d.deleteProfile(account.id) },
            onOpenResources = { account ->
                // Live-read the core record: the list item may predate
                // a saved Cloudflare account id / token prefill. The
                // passed item is only the fallback if it vanished.
                showOverlay("resources",
                    d.coreAccountById(account.id) ?: account.toCore())
            },
            loginExpiredIds = { d.loginExpiredIds() },
            // One-tap 重新登录: that account's isolated dashboard at
            // the whitelisted login URL; the vault fill bar is
            // offered there (unlock-first, no auto-submit).
            onReloginAccount = { account ->
                openDashboard(account.id, LoginExpiry.LOGIN_URL)
            },
            onOpenGlobalSearch = d.globalSearchFactory?.let { f ->
                { showGenericOverlay(f) }
            },
        )
        settingsPage = SettingsPage(
            activity = this,
            gateway = d.settingsGateway,
            paletteProvider = { palette() },
            onThemeModeChanged = { applyTheme() },
            onClearCache = { d.clearCache() },
            sharedCacheSizeBytes = {
                ProfileWebView.sharedStaticCacheSizeBytes(
                    applicationContext)
            },
            version = d.version,
            poolCapProvider = { d.settingsGateway.settings().webViewPoolCap },
            onOpenMcp = { deps?.mcpFactory?.invoke()?.let { v ->
                closeOverlay(); overlayPage = v
                pageHost?.addView(v, matchParent())
                v.visibility = View.VISIBLE; refreshBottomBar() } },
            onOpenTemplate = { showTemplateSettings() },
            templateSummaryProvider = {
                val st = deps?.templateManager?.state()
                if (st == null || st.enabledId == "builtin")
                    "内置模板 · 可拉取 HTML+CSS 主题"
                else "自定义模板已启用 · ${st.enabledId}"
            },
            onPoolCapChanged = { cap ->
                val s = d.settingsGateway.settings()
                d.settingsGateway.update(s.copy(webViewPoolCap = cap))
            },
            recentVisitsEnabledProvider = d.recentVisitsEnabledProvider,
            onRecentVisitsEnabledChanged = d.onRecentVisitsEnabledChanged,
            onOpenRecentVisits = d.recentVisitsFactory?.let { f ->
                { showGenericOverlay(f) }
            },
            onClearRecentVisits = d.onClearRecentVisits,
            recentVisitsCountProvider = d.recentVisitsCountProvider,
            backupGateway = d.backupGateway,
        )
        pageHost?.addView(accountPage, matchParent())
        pageHost?.addView(settingsPage, matchParent())
        // Retained pages (vault/tools/overlay/import/dashboard)
        // survive a shell rebuild with their state — and the
        // dashboard's resident WebView pool — intact. They are
        // still children of the OLD pageHost at this point, so each
        // must be detached before re-adding: addView on a view that
        // already has a parent throws IllegalStateException, which
        // is exactly how a theme switch used to kill the app once
        // the vault tab had been visited (vaultPage was the one
        // retained page the old applyTheme did not drop first).
        vaultPage?.let { addRetained(it) }
        toolsPage?.let { addRetained(it) }
        overlayPage?.let { addRetained(it) }
        importPage?.let { addRetained(it) }
        dashboardPage?.let { addRetained(it) }

        bottomBar = buildBottomBar(p)
        backdrop.addView(bottomBar)
        // targetSdk 36 is edge-to-edge: keep page content below the
        // status bar and the floating bar above the navigation bar
        // (Flutter AppBar/SafeArea did this implicitly).
        backdrop.setOnApplyWindowInsetsListener { _, insets ->
            val top: Int
            val bottom: Int
            if (Build.VERSION.SDK_INT >= 30) {
                val bars = insets.getInsets(WindowInsets.Type.systemBars())
                top = bars.top; bottom = bars.bottom
            } else {
                @Suppress("DEPRECATION")
                top = insets.systemWindowInsetTop
                @Suppress("DEPRECATION")
                bottom = insets.systemWindowInsetBottom
            }
            statusInsetTop = top
            // Banner sits below the status inset; pageHost padding
            // reserves inset + banner height while it is visible.
            applyOfflineBanner()
            if (bottom != navBarInset) {
                navBarInset = bottom
                bottomBar?.let { bar ->
                    (bar.layoutParams as? FrameLayout.LayoutParams)?.let {
                        it.bottomMargin = CfTheme.dp(this, 16) + bottom
                        bar.layoutParams = it
                    }
                }
            }
            insets
        }
        setContentView(backdrop)
        backdrop.requestApplyInsets()
        applySystemBars(p)
    }

    private fun matchParent() = FrameLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT,
        ViewGroup.LayoutParams.MATCH_PARENT)

    /** Move a retained page from the old shell into the new pageHost. */
    private fun addRetained(view: View) {
        (view.parent as? ViewGroup)?.removeView(view)
        pageHost?.addView(view, matchParent())
    }

    /** First ScrollView under [view] (page scroll state), if any. */
    private fun firstScrollView(view: View?): ScrollView? {
        if (view == null) return null
        if (view is ScrollView) return view
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                firstScrollView(view.getChildAt(i))?.let { return it }
            }
        }
        return null
    }

    /** Floating capsule bottom bar: 账号 / 导入 / 设置. */
    private fun buildBottomBar(p: CfTheme.Palette): LinearLayout {
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            tag = TAG_BOTTOM_BAR
            // Opaque tokenized base (alpha FF both themes) + stroke;
            // elevation supplies the shadow over scrolled content.
            background = CfTheme.rounded(p.navFill, 28f, this@MainActivity,
                p.navStroke)
            setPadding(CfTheme.dp(this@MainActivity, 6),
                CfTheme.dp(this@MainActivity, 6),
                CfTheme.dp(this@MainActivity, 6),
                CfTheme.dp(this@MainActivity, 6))
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM).apply {
                marginStart = CfTheme.dp(this@MainActivity, CfTheme.GUTTER)
                marginEnd = CfTheme.dp(this@MainActivity, CfTheme.GUTTER)
                bottomMargin = CfTheme.dp(this@MainActivity, 16) + navBarInset
            }
            elevation = CfTheme.dp(this@MainActivity, 6).toFloat()
        }
        val items = listOf(
            Triple(Page.ACCOUNTS, R.drawable.ic_people, "账号"),
            Triple(Page.IMPORT, R.drawable.ic_download, "导入"),
            Triple(Page.VAULT, R.drawable.ic_lock, "密码库"),
            Triple(Page.TOOLS, R.drawable.ic_tools, "工具"),
            Triple(Page.SETTINGS, R.drawable.ic_settings, "设置"),
        )
        items.forEach { (page, iconRes, label) ->
            val selected = currentPage == page
            bar.addView(LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                tag = "nav-${page.name.lowercase()}"
                contentDescription = label
                isClickable = true
                isFocusable = true
                if (selected) {
                    background = CfTheme.rounded(p.primaryContainer, 22f,
                        this@MainActivity)
                }
                foreground = CfWidgets.ripple(this@MainActivity, p, 22f)
                setPadding(0, CfTheme.dp(this@MainActivity, 7), 0,
                    CfTheme.dp(this@MainActivity, 7))
                val fg = if (selected) p.onPrimaryContainer
                    else p.onSurfaceVariant
                addView(CfWidgets.icon(this@MainActivity, iconRes, fg, 22)
                    .apply {
                        (layoutParams as LinearLayout.LayoutParams).gravity =
                            Gravity.CENTER_HORIZONTAL
                    })
                addView(CfTheme.text(this@MainActivity, label, 12f,
                    semibold = selected,
                    color = if (selected) p.onSurface
                        else p.onSurfaceVariant).apply {
                    gravity = Gravity.CENTER
                    setPadding(0, CfTheme.dp(this@MainActivity, 2), 0, 0)
                }, LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    gravity = Gravity.CENTER_HORIZONTAL
                })
                setOnClickListener { show(page) }
            }, LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }
        return bar
    }

    private fun refreshBottomBar() {
        val backdrop = root ?: return
        bottomBar?.let { backdrop.removeView(it) }
        bottomBar = buildBottomBar(palette())
        backdrop.addView(bottomBar)
        // Overlay pages (resources/fingerprint/MCP) live in pageHost
        // under the backdrop bottom bar: bar over overlay occluded
        // content and ate/deadened taps until Back (device bug).
        // Hide the bar while any overlay or the dashboard is open.
        bottomBar?.visibility =
            if (currentPage == Page.DASHBOARD || overlayPage != null)
                View.GONE else View.VISIBLE
    }

    private fun applySystemBars(p: CfTheme.Palette) {
        window.statusBarColor = p.gradientTop
        window.navigationBarColor = p.gradientBottom
        if (Build.VERSION.SDK_INT >= 30) {
            val appearance = if (p.dark) 0
                else WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
                    WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
            window.decorView.windowInsetsController
                ?.setSystemBarsAppearance(appearance,
                    WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
                        WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS)
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility =
                if (p.dark) 0 else View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
        }
    }

    /**
     * Theme changed (settings segmented control, or a system
     * night-mode toggle in follow-system mode): re-palette the
     * shell instantly, in place, without exiting.
     *
     * - No effective flip (follow-system <-> the mode it already
     *   resolves to, system toggle while pinned): no-op. The old
     *   unconditional rebuild tore everything down even then.
     * - Flip: only the native shell (backdrop, bottom bar, system
     *   bars, account/settings pages) is rebuilt. Retained pages
     *   keep their state: import/tools/vault are re-attached as-is
     *   (their paletteProvider is live, and show() refreshes the
     *   visible one / each on next entry, so nothing stays stale),
     *   and the dashboard's resident WebView pool is NOT torn
     *   down — DashboardPage.applyPalette recolours its native
     *   chrome around the untouched pool.
     * - Dialogs/snack captured the old palette in separate
     *   windows and overlay pages capture it at construction, so
     *   those still close instead of surviving in the old theme.
     * - Account search text and account/settings scroll positions
     *   are carried across the shell rebuild.
     */
    private fun applyTheme() {
        if (deps == null || root == null) return
        if (CfTheme.themeAction(appliedDark, isDark()) ==
            CfTheme.ThemeAction.NO_OP) return
        CfDialogs.dismissAll()
        CfSnack.clear(this)
        closeOverlay()
        val savedQuery = accountPage?.searchQuery ?: ""
        val savedAccountScroll =
            firstScrollView(accountPage)?.scrollY ?: 0
        val savedSettingsScroll =
            firstScrollView(settingsPage)?.scrollY ?: 0
        buildShell()
        accountPage?.searchQuery = savedQuery
        // ImportPage paints its own surface once at construction;
        // its children re-palette on refresh, the backdrop would not.
        importPage?.setBackgroundColor(palette().surface)
        (dashboardPage as? DashboardPage)?.applyPalette(palette())
        show(currentPage)
        // Pre-draw restore (Slice C): post{} drew one frame at
        // the top first.
        if (savedAccountScroll > 0) {
            firstScrollView(accountPage)?.let { scroll ->
                ScrollPreserve.restore(scroll, savedAccountScroll)
            }
        }
        if (savedSettingsScroll > 0) {
            firstScrollView(settingsPage)?.let { scroll ->
                ScrollPreserve.restore(scroll, savedSettingsScroll)
            }
        }
    }

    // ---- navigation ----------------------------------------------------

    fun show(page: Page, accountId: String? = null) {
        val d = deps ?: return
        if (page == Page.DASHBOARD) {
            val id = accountId ?: d.accountGateway.activeAccountId()
                ?: d.accountGateway.accounts().firstOrNull()?.id
            if (id != null) openDashboard(id)
            return
        }
        // Tab switch always drops any overlay first, so an overlay
        // can never linger as a dead layer over the target tab.
        closeOverlay()
        if (currentPage == Page.IMPORT && page != Page.IMPORT) {
            (importPage as? ImportPage)?.clearSecrets()
        }
        if (currentPage == Page.TOOLS && page != Page.TOOLS) {
            // Tool inputs/outputs are sensitive and memory-only:
            // wipe them whenever the tab is left.
            toolsPage?.clearSecrets()
        }
        if (currentPage == Page.DASHBOARD && page != Page.DASHBOARD) {
            // Leaving the dashboard keeps resident pages pooled;
            // only destroyDashboard() (Activity destroy) tears
            // them down. A theme switch keeps the pool alive.
            (dashboardPage as? DashboardPage)?.detach()
            dashboardOpen = false
        }
        // Drop focus on every tab switch so the keyboard cannot stay up
        // over the next tab (main.dart onDestinationSelected).
        currentFocus?.clearFocus()
        (getSystemService(INPUT_METHOD_SERVICE) as? InputMethodManager)
            ?.hideSoftInputFromWindow(window.decorView.windowToken, 0)

        currentPage = page
        if (page == Page.IMPORT && importPage == null) {
            importPage = d.importFactory()
            pageHost?.addView(importPage, matchParent())
        }
        if (page == Page.TOOLS && toolsPage == null) {
            toolsPage = ToolsPage(this) { palette() }
            pageHost?.addView(toolsPage, matchParent())
        }
        if (page == Page.VAULT && vaultPage == null) {
            vaultPage = d.vaultFactory?.invoke()
            vaultPage?.let { pageHost?.addView(it, matchParent()) }
        }
        if (currentPage == Page.VAULT && page != Page.VAULT) {
            (vaultPage as? VaultPage)?.lockNow()
        }
        accountPage?.visibility =
            if (page == Page.ACCOUNTS) View.VISIBLE else View.GONE
        importPage?.visibility =
            if (page == Page.IMPORT) View.VISIBLE else View.GONE
        settingsPage?.visibility =
            if (page == Page.SETTINGS) View.VISIBLE else View.GONE
        vaultPage?.visibility =
            if (page == Page.VAULT) View.VISIBLE else View.GONE
        toolsPage?.visibility =
            if (page == Page.TOOLS) View.VISIBLE else View.GONE
        dashboardPage?.visibility = View.GONE
        when (page) {
            Page.ACCOUNTS -> accountPage?.refresh()
            Page.IMPORT -> (importPage as? ImportPage)?.refresh()
            Page.SETTINGS -> settingsPage?.refresh()
            Page.VAULT -> (vaultPage as? VaultPage)?.refresh()
            Page.TOOLS -> toolsPage?.refresh()
            Page.DASHBOARD -> Unit
        }
        refreshBottomBar()
    }

    private fun openDashboard(accountId: String, initialUrl: String? = null) {
        val d = deps ?: return
        if (!d.multiProfileSupported()) {
            // Fail closed: without MULTI_PROFILE there is no per-account
            // isolation, so the dashboard must not open in a shared
            // profile (main.dart _openDashboard, exact copy).
            val p = palette()
            CfDialogs.show(this, p, "设备 WebView 不支持账号隔离",
                CfTheme.text(this,
                    "当前 Android System WebView 不支持 MULTI_PROFILE，" +
                        "无法为每个账号提供隔离的登录空间。为避免账号串话，" +
                        "已阻止打开控制台，也不会导入 Cookie。\n\n" +
                        "请更新 Android System WebView 后重试；" +
                        "在此之前仍可使用「导入」页的 API Token 预填。",
                    14f, color = p.onSurface),
                listOf(CfDialogs.Action("知道了", primary = true) {
                    it.dismiss()
                }))
            return
        }
        val existing = dashboardPage as? DashboardPage
        if (dashboardOpen && existing == null) return
        dashboardOpen = true
        if (existing != null) {
            // Re-enter the pooled dashboard: resident pages are
            // reused as-is, switching only flips visibility.
            if (existing.parent == null) {
                pageHost?.addView(existing, matchParent())
            }
            accountPage?.visibility = View.GONE
            importPage?.visibility = View.GONE
            settingsPage?.visibility = View.GONE
            toolsPage?.visibility = View.GONE
            existing.visibility = View.VISIBLE
            currentPage = Page.DASHBOARD
            if (initialUrl != null) {
                existing.openAccountUrl(accountId, initialUrl)
            } else {
                existing.openAccount(accountId)
            }
            refreshBottomBar()
            return
        }
        val page = d.dashboardFactory(accountId)
        dashboardPage = page
        pageHost?.addView(page, matchParent())
        accountPage?.visibility = View.GONE
        importPage?.visibility = View.GONE
        settingsPage?.visibility = View.GONE
        toolsPage?.visibility = View.GONE
        page.visibility = View.VISIBLE
        currentPage = Page.DASHBOARD
        if (initialUrl != null) {
            (page as? DashboardPage)?.openAccountUrl(accountId, initialUrl)
        }
        refreshBottomBar()
    }

    private fun closeDashboard() {
        // Detach, do not destroy: resident account pages stay pooled
        // so returning to the dashboard does not reload them.
        (dashboardPage as? DashboardPage)?.detach()
        dashboardPage?.visibility = View.GONE
        dashboardOpen = false
        show(Page.ACCOUNTS)
    }

    /** Permanent teardown (Activity destroy) only — never on a
     *  theme switch, which recolours around the resident pool. */
    private fun destroyDashboard() {
        (dashboardPage as? DashboardPage)?.destroy()
        dashboardPage?.let { pageHost?.removeView(it) }
        dashboardPage = null
    }

    /** Returns true when back was consumed in-app; false only at the
     *  accounts root, where the caller exits. Dialogs/sheets are
     *  separate windows and consume back themselves first. */
    internal fun handleBackPress(): Boolean {
        if (overlayPage != null) {
            closeOverlay()
            return true
        }
        if (currentPage == Page.DASHBOARD) {
            val handled = (dashboardPage as? DashboardPage)
                ?.handleSystemBack() ?: false
            if (!handled) closeDashboard()
            return true
        }
        if (currentPage == Page.TOOLS &&
            toolsPage?.handleBack() == true) {
            return true
        }
        if (currentPage != Page.ACCOUNTS) {
            show(Page.ACCOUNTS)
            return true
        }
        return false
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (!handleBackPress()) {
            @Suppress("DEPRECATION")
            super.onBackPressed()
        }
    }


    private fun showTemplateSettings() {
        val mgr = deps?.templateManager ?: return
        closeOverlay()
        val v = io.github.cfmulti.cf_multi.ui.template
            .TemplateSettingsPage(
                activity = this, manager = mgr,
                paletteProvider = { palette() },
                onBack = { closeOverlay() })
        overlayPage = v
        pageHost?.addView(v, matchParent())
        v.visibility = View.VISIBLE
        refreshBottomBar()
    }

    private fun showOverlay(kind: String, account: Account) {
        val view = deps?.overlayFactory?.invoke(kind, account) ?: return
        closeOverlay()
        overlayPage = view
        pageHost?.addView(view, matchParent())
        view.visibility = View.VISIBLE
        refreshBottomBar()
    }

    private fun showGenericOverlay(factory: (() -> View)?) {
        val view = factory?.invoke() ?: return
        closeOverlay()
        overlayPage = view
        pageHost?.addView(view, matchParent())
        view.visibility = View.VISIBLE
        refreshBottomBar()
    }

    private fun closeOverlay() {
        val had = overlayPage != null
        (overlayPage as? ResourcesPage)?.destroy()
        (overlayPage as? GlobalSearchPage)?.destroy()
        (overlayPage as? io.github.cfmulti.cf_multi.ui.template.TemplateSettingsPage)?.destroy()
        overlayPage?.let { pageHost?.removeView(it) }
        overlayPage = null
        if (had) refreshBottomBar()
    }

    @Deprecated("Deprecated in Java")
    public override fun onActivityResult(requestCode: Int, resultCode: Int,
                                  data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (handleBackupSafResult(requestCode, resultCode, data)) return
        if (handleVaultSafResult(requestCode, resultCode, data)) return
        if ((overlayPage as? io.github.cfmulti.cf_multi.ui.template.TemplateSettingsPage)?.onActivityResult(
                requestCode, resultCode, data) == true) return
        if ((vaultPage as? VaultPage)?.onActivityResult(
                requestCode, resultCode) == true) return
        deps?.onActivityResultHook?.invoke(requestCode, resultCode)
    }

    // ---- vault SAF import/export ---------------------------------------
    // ACTION_CREATE_DOCUMENT / ACTION_OPEN_DOCUMENT: the user picks the
    // file, so no storage permission is needed and the app never sees
    // a path. Content is the existing passphrase envelope only.

    private fun safToast(message: String) {
        android.widget.Toast.makeText(this, message,
            android.widget.Toast.LENGTH_LONG).show()
    }

    /** VaultPage export hook: save the encrypted envelope via SAF. */
    internal fun launchVaultExport(envelope: String) {
        pendingVaultExportEnvelope = envelope
        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "application/json"
            putExtra(Intent.EXTRA_TITLE, VAULT_BACKUP_FILE_NAME)
        }
        try {
            @Suppress("DEPRECATION")
            startActivityForResult(intent, REQUEST_VAULT_EXPORT)
        } catch (e: ActivityNotFoundException) {
            pendingVaultExportEnvelope = null
            safToast("未找到可用的文件保存应用，未导出备份")
        }
    }

    /** VaultPage import hook: pick a backup file, deliver its text. */
    internal fun launchVaultImport(onText: (String) -> Unit) {
        pendingVaultImportCallback = onText
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            // Backup files may carry any provider MIME type; content is
            // validated by the passphrase-envelope preview downstream.
            type = "*/*"
            putExtra(Intent.EXTRA_MIME_TYPES, arrayOf(
                "application/json", "text/plain",
                "application/octet-stream"))
        }
        try {
            @Suppress("DEPRECATION")
            startActivityForResult(intent, REQUEST_VAULT_IMPORT)
        } catch (e: ActivityNotFoundException) {
            pendingVaultImportCallback = null
            safToast("未找到可用的文件选择应用，未导入备份")
        }
    }

    /** True when [requestCode] was a vault SAF round-trip. */
    internal fun handleVaultSafResult(requestCode: Int, resultCode: Int,
                                      data: Intent?): Boolean {
        when (requestCode) {
            REQUEST_VAULT_EXPORT -> {
                val envelope = pendingVaultExportEnvelope
                pendingVaultExportEnvelope = null
                val uri = data?.data
                if (resultCode != RESULT_OK || uri == null) {
                    safToast("已取消导出密码库备份")
                    return true
                }
                if (envelope == null) {
                    safToast("导出已中断，请重新导出密码库备份")
                    return true
                }
                writeVaultBackup(uri, envelope)
                return true
            }
            REQUEST_VAULT_IMPORT -> {
                val callback = pendingVaultImportCallback
                pendingVaultImportCallback = null
                val uri = data?.data
                if (resultCode != RESULT_OK || uri == null) {
                    safToast("已取消导入密码库备份")
                    return true
                }
                if (callback == null) {
                    safToast("导入已中断，请重新选择备份文件")
                    return true
                }
                readVaultBackup(uri, callback)
                return true
            }
            else -> return false
        }
    }

    private fun writeVaultBackup(uri: Uri, envelope: String) {
        // Provider I/O can block (cloud documents): off the main thread.
        Thread {
            val ok = try {
                val stream = contentResolver.openOutputStream(uri, "wt")
                    ?: throw IllegalStateException("no output stream")
                stream.use { it.write(envelope.toByteArray(Charsets.UTF_8)) }
                true
            } catch (e: Exception) {
                false
            }
            runOnUiThread {
                safToast(if (ok) "密码库备份已导出（口令加密）"
                    else "导出失败：无法写入所选文件，未生成备份")
            }
        }.start()
    }

    private fun readVaultBackup(uri: Uri, callback: (String) -> Unit) {
        Thread {
            var text: String? = null
            var failure: String? = null
            try {
                val stream = contentResolver.openInputStream(uri)
                    ?: throw IllegalStateException("no input stream")
                val bytes = stream.use { input ->
                    val out = java.io.ByteArrayOutputStream()
                    val buf = ByteArray(8192)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        if (out.size() > VAULT_BACKUP_MAX_BYTES) {
                            throw IllegalStateException("backup too large")
                        }
                    }
                    out.toByteArray()
                }
                text = String(bytes, Charsets.UTF_8).trim()
                if (text.isNullOrEmpty()) failure = "所选文件为空，未导入备份"
            } catch (e: IllegalStateException) {
                failure = if (e.message == "backup too large") {
                    "备份文件过大，已拒绝导入"
                } else {
                    "无法读取所选文件，未导入备份"
                }
            } catch (e: Exception) {
                failure = "无法读取所选文件，未导入备份"
            }
            val deliver = text
            val error = failure
            runOnUiThread {
                if (error != null || deliver.isNullOrEmpty()) {
                    safToast(error ?: "无法读取所选文件，未导入备份")
                } else {
                    // VaultPage: passphrase -> preview -> conflict choice.
                    callback(deliver)
                }
            }
        }.start()
    }

    // ---- full-app backup SAF import/export ---------------------------
    // Same SAF pattern as the vault backup, but byte-oriented and
    // capped at BackupEngine.MAX_FILE_BYTES. Content is the
    // passphrase-encrypted backup file only.

    internal fun launchBackupExport(
        bytes: ByteArray,
        callback: (String?) -> Unit,
    ) {
        pendingBackupExport = bytes to callback
        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "application/octet-stream"
            putExtra(Intent.EXTRA_TITLE, BACKUP_FILE_NAME)
        }
        try {
            @Suppress("DEPRECATION")
            startActivityForResult(intent, REQUEST_BACKUP_EXPORT)
        } catch (e: ActivityNotFoundException) {
            pendingBackupExport = null
            bytes.fill(0)
            callback("未找到可用的文件保存应用，未导出备份")
        }
    }

    internal fun launchBackupImport(
        callback: (ByteArray?, String?) -> Unit,
    ) {
        pendingBackupImportCallback = callback
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            putExtra(Intent.EXTRA_MIME_TYPES, arrayOf(
                "application/octet-stream", "application/json",
                "text/plain"))
        }
        try {
            @Suppress("DEPRECATION")
            startActivityForResult(intent, REQUEST_BACKUP_IMPORT)
        } catch (e: ActivityNotFoundException) {
            pendingBackupImportCallback = null
            callback(null, "未找到可用的文件选择应用，未导入备份")
        }
    }

    internal fun handleBackupSafResult(
        requestCode: Int,
        resultCode: Int,
        data: Intent?,
    ): Boolean {
        when (requestCode) {
            REQUEST_BACKUP_EXPORT -> {
                val pending = pendingBackupExport
                pendingBackupExport = null
                val uri = data?.data
                if (pending == null) return true
                val (bytes, callback) = pending
                if (resultCode != RESULT_OK || uri == null) {
                    bytes.fill(0)
                    callback("已取消导出备份")
                    return true
                }
                Thread {
                    val ok = try {
                        val stream = contentResolver
                            .openOutputStream(uri, "wt")
                            ?: throw IllegalStateException("no stream")
                        stream.use { it.write(bytes) }
                        true
                    } catch (e: Exception) {
                        false
                    } finally {
                        bytes.fill(0)
                    }
                    runOnUiThread {
                        callback(if (ok) null else
                            "导出失败：无法写入所选文件，未生成备份")
                    }
                }.start()
                return true
            }
            REQUEST_BACKUP_IMPORT -> {
                val callback = pendingBackupImportCallback
                pendingBackupImportCallback = null
                val uri = data?.data
                if (callback == null) return true
                if (resultCode != RESULT_OK || uri == null) {
                    callback(null, "已取消导入备份")
                    return true
                }
                Thread {
                    var bytes: ByteArray? = null
                    var error: String? = null
                    try {
                        val stream = contentResolver.openInputStream(uri)
                            ?: throw IllegalStateException("no stream")
                        bytes = stream.use { input ->
                            val out = java.io.ByteArrayOutputStream()
                            val buf = ByteArray(8192)
                            while (true) {
                                val n = input.read(buf)
                                if (n < 0) break
                                out.write(buf, 0, n)
                                if (out.size() >
                                    BackupEngine.MAX_FILE_BYTES) {
                                    throw BackupException(
                                        BackupException.TOO_LARGE,
                                        "backup file too large")
                                }
                            }
                            out.toByteArray()
                        }
                        if (bytes.isEmpty()) {
                            error = "所选文件为空，未导入备份"
                            bytes = null
                        }
                    } catch (e: BackupException) {
                        error = "备份文件过大，已拒绝导入"
                    } catch (e: Exception) {
                        error = "无法读取所选文件，未导入备份"
                    }
                    val deliver = bytes
                    val failure = error
                    runOnUiThread { callback(deliver, failure) }
                }.start()
                return true
            }
            else -> return false
        }
    }

    override fun onResume() {
        super.onResume()
        // After a system-browser third-party login trip, the
        // dashboard shows the Cookie-import steps once.
        (dashboardPage as? DashboardPage)?.onHostResume()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        // Shed resident dashboard pages under memory pressure; the
        // current page is kept (see WebViewPool.onTrimMemory).
        (dashboardPage as? DashboardPage)?.onTrimMemory(level)
    }

    @Deprecated("Deprecated in Java")
    override fun onLowMemory() {
        super.onLowMemory()
        (dashboardPage as? DashboardPage)?.onTrimMemory(
            android.content.ComponentCallbacks2.TRIM_MEMORY_COMPLETE)
    }

    override fun onDestroy() {
        unregisterConnectivity()
        prefetchStartRunnable?.let { window.decorView.removeCallbacks(it) }
        prefetchStartRunnable = null
        prefetchEngine?.shutdown()
        prefetchEngine = null
        destroyDashboard()
        (importPage as? ImportPage)?.clearSecrets()
        (overlayPage as? GlobalSearchPage)?.destroy()
        super.onDestroy()
    }

    // ---- production wiring ---------------------------------------------

    private fun buildProductionDependencies(): Dependencies {
        val kv = EncryptedFileKvStore(applicationContext)
        // Vault document lives under its own auth-bound key envelope
        // (legacy master until first-unlock migration). Backup routes
        // vault.v1 through it; hint/guard/pin records stay device-local
        // in the legacy store and are never backed up.
        val vaultEnvelope = MigratingVaultEnvelope(applicationContext)
        val vaultKv = EncryptedFileKvStore(applicationContext, vaultEnvelope)
        val backupKv = object : BackupRawKv {
            override fun read(key: String): String? =
                if (key == VaultStore.VAULT_KEY) vaultKv.read(key)
                else kv.read(key)
            override fun write(key: String, value: String) =
                if (key == VaultStore.VAULT_KEY) vaultKv.write(key, value)
                else kv.write(key, value)
            override fun delete(key: String) =
                if (key == VaultStore.VAULT_KEY) vaultKv.delete(key)
                else kv.delete(key)
        }
        // Interrupted backup import (process death mid-apply):
        // restore the pre-import snapshot before any store loads.
        // A corrupt journal throws -> fatal page, fail closed.
        BackupEngine.recoverIfNeeded(backupKv)
        val appVersion = try {
            @Suppress("DEPRECATION")
            packageManager.getPackageInfo(packageName, 0).versionName
                ?: "0.2.0"
        } catch (e: Exception) {
            "0.2.0"
        }
        // Retained so a backup import can stop a running MCP relay
        // before swapping its settings/counters underneath it.
        var mcpServiceRef: McpService? = null
        // One UiStateStore instance shared with PersistentAccountStore
        // (its primary constructor): the gateway delegates
        // sortByUsage/collapsedGroups to this same store, so a
        // second instance can never clobber activeAccountId (or
        // vice versa) by persisting a stale ui-state payload.
        val uiStateStore = UiStateStore(kv)
        val accountStore = PersistentAccountStore(
            AccountStore(kv), uiStateStore,
        )
        val settingsStore = SettingsStore(kv)
        accountStore.load()
        settingsStore.load()
        val signatureGuard = SignatureGuard(applicationContext, kv)
        val vaultStore = VaultStore(
            vaultKv,
            hintKv = kv,
            keyMigration = vaultEnvelope,
            integrityCheck = { signatureGuard.verifyOrPin() },
        )
        val resourcesStore = ResourcesStore(kv)
        val templateManager = io.github.cfmulti.cf_multi.ui.template.TemplateManager(
            io.github.cfmulti.cf_multi.ui.template.TemplateStore(kv))
        val fingerprintStore = FingerprintStore(kv)
        val usageStore = UsageStore(kv)
        val recentVisitsStore = RecentVisitsStore(kv)
        fingerprintStore.load()
        fingerprintStore.onChanged = { accountId ->
            (dashboardPage as? DashboardPage)?.markDirty(accountId)
        }
        val vaultGate = AndroidVaultUnlockGate(vaultStore)
        // Cold-start sweep of queued profile deletes, before any profile
        // loads (ProfileWebView contract).
        ProfileWebView.processPendingDeletes(applicationContext)

        val accountGateway = object : AccountGateway {
            override fun accounts(): List<AccountUi> =
                accountStore.accounts.map { it.toUi() }
            override fun byId(id: String): AccountUi? =
                accountStore.byId(id)?.toUi()
            override fun activeAccountId(): String? =
                accountStore.activeAccountId
            override fun add(name: String, colorValue: Int,
                             emailHint: String?,
                             cfAccountId: String?): AccountUi =
                accountStore.add(name, colorValue, emailHint, cfAccountId)
                    .toUi()
            override fun update(account: AccountUi) {
                val base = accountStore.byId(account.id) ?: return
                accountStore.update(base.copy(
                    label = account.name,
                    email = account.emailHint,
                    cloudflareAccountId = account.cfAccountId,
                    colorValue = account.colorValue,
                    note = account.note,
                    openMode = account.openMode,
                    customOpenUrl = account.customOpenUrl,
                    group = account.group,
                ))
            }
            override fun delete(id: String) {
                accountStore.remove(id)
                // The 登录已过期 badge dies with the account too.
                try { uiStateStore.setLoginExpired(id, false) }
                catch (e: Exception) { }
                // Secrets/resources/fingerprint die with the account.
                try { vaultStore.remove(id) } catch (e: Exception) { }
                try { resourcesStore.deleteAllForAccount(id) }
                catch (e: Exception) { }
                try { usageStore.delete(id) } catch (e: Exception) { }
                try { recentVisitsStore.deleteForAccount(id) }
                catch (e: Exception) { }
                try { fingerprintStore.remove(id) } catch (e: Exception) { }
            }
            override fun reorder(orderedIds: List<String>) =
                accountStore.reorder(orderedIds)
            override fun setActive(id: String?) = accountStore.setActive(id)
            override fun search(query: String): List<AccountUi> =
                accountStore.search(query).map { it.toUi() }

            /** Cache-only quota summaries: persisted usage.v1 via
             *  [UsageStore.load], ZERO network. A per-account read
             *  failure degrades to a null entry, never the list. */
            override fun quotaSummaries(): Map<String, QuotaSummary?> =
                accountStore.accounts.associate { account ->
                    account.id to try {
                        buildQuotaSummary(usageStore.load(account.id))
                    } catch (e: Exception) {
                        null
                    }
                }

            override fun sortByUsage(): Boolean = uiStateStore.sortByUsage
            override fun setSortByUsage(v: Boolean) =
                uiStateStore.setSortByUsage(v)
            override fun collapsedGroups(): Set<String> =
                uiStateStore.collapsedGroups
            override fun setCollapsedGroups(groups: Set<String>) =
                uiStateStore.setCollapsedGroups(groups)

            override fun refreshGroup(accountIds: List<String>) =
                refreshGroupAccounts(accountIds)
        }

        val settingsGateway = object : SettingsGateway {
            override fun settings(): SettingsUi =
                settingsStore.settings.let {
                    SettingsUi(it.dashboardUrl, it.userAgentOverride,
                        it.themeModeIndex, it.effectiveWebViewPoolCap,
                        sensitiveNavConfirmEnabled =
                            it.sensitiveNavConfirmEnabled,
                        sensitiveNavPatterns = it.sensitiveNavPatterns,
                        sensitivePageLayerInjectionEnabled = false)
                }
            override fun update(settings: SettingsUi) {
                settingsStore.update(CfSettings(
                    dashboardUrl = settings.dashboardUrl,
                    userAgentOverride = settings.userAgentOverride,
                    themeModeIndex = settings.themeModeIndex,
                    webViewPoolCap = settings.webViewPoolCap,
                    sensitiveNavConfirmEnabled =
                        settings.sensitiveNavConfirmEnabled,
                    sensitiveNavPatterns =
                        settings.sensitiveNavPatterns,
                    // Page-layer injection skeleton: never enabled.
                    sensitivePageLayerInjectionEnabled = false,
                ))
            }
        }

        val dashboardStore = object : DashboardAccountStore {
            override fun accounts(): List<Account> = accountStore.accounts
            override fun byId(id: String): Account? = accountStore.byId(id)
            override fun activeAccountId(): String? =
                accountStore.activeAccountId
            override fun setActive(id: String?) = accountStore.setActive(id)
            override fun setLastUrl(id: String, url: String) =
                accountStore.setLastUrl(id, url)
            override fun setOpenPage(id: String, openMode: OpenMode,
                                     customOpenUrl: String?) {
                val a = accountStore.byId(id) ?: return
                accountStore.updateNoteAndOpen(id, a.note ?: "", openMode,
                    customOpenUrl ?: "")
            }
            override fun setLoginState(id: String, state: LoginState) {
                // Core guard: probe UNKNOWN never downgrades a verified
                // or pending login (native_bridge.dart parity).
                accountStore.setLoginState(id, state.toUiState())
            }
        }

        val importStore = object : ImportAccountStore {
            override fun accounts(): List<ImportAccountRef> =
                accountStore.accounts.map {
                    ImportAccountRef(it.id, it.label, it.loginState.label)
                }
            override fun activeAccountId(): String? =
                accountStore.activeAccountId
            override fun applyTokenPrefill(accountId: String,
                                           email: String?,
                                           cloudflareAccountId: String?) =
                accountStore.applyTokenPrefill(accountId, email,
                    cloudflareAccountId)
            override fun markLoginPending(accountId: String,
                                          credentialKind: String) =
                accountStore.markLoginPending(accountId,
                    CredentialKind.fromWireName(credentialKind))
            override fun metadataAccounts(): List<MetadataAccount> =
                accountStore.coreAccounts.map { a ->
                    MetadataAccount(
                        id = a.id, label = a.label, email = a.email,
                        cloudflareAccountId = a.cloudflareAccountId,
                        tags = a.tags,
                        credentialKind = a.credentialKind.wireName,
                        colorValue = a.colorValue?.let {
                            it.toLong() and 0xFFFFFFFFL
                        },
                        loginState = a.loginState.wireName,
                        sortOrder = a.sortOrder,
                        createdAt = IsoTime.formatUtc(a.createdAtMillis),
                        updatedAt = IsoTime.formatUtc(a.updatedAtMillis),
                        lastVerifiedAt = a.lastVerifiedAtMillis?.let {
                            IsoTime.formatUtc(it)
                        },
                        note = a.note ?: "", openMode = a.openMode.wireName,
                        customOpenUrl = a.customOpenUrl ?: "",
                        lastUrl = a.lastUrl ?: "", group = a.group ?: "",
                    )
                }
            override fun replaceAllFromImport(
                accounts: List<MetadataAccount>) {
                accountStore.replaceAllFromImport(accounts.map { m ->
                    Account(
                        id = m.id, label = m.label, email = m.email,
                        cloudflareAccountId = m.cloudflareAccountId,
                        tags = m.tags,
                        credentialKind =
                            CredentialKind.fromWireName(m.credentialKind),
                        colorValue = m.colorValue?.toInt(),
                        loginState = LoginState.fromWireName(m.loginState),
                        sortOrder = m.sortOrder,
                        createdAtMillis =
                            IsoTime.parseToMillis(m.createdAt) ?: 0L,
                        updatedAtMillis =
                            IsoTime.parseToMillis(m.updatedAt) ?: 0L,
                        lastVerifiedAtMillis =
                            m.lastVerifiedAt?.let { IsoTime.parseToMillis(it) },
                        note = m.note.ifBlank { null },
                        openMode = OpenMode.fromWireName(m.openMode),
                        customOpenUrl = m.customOpenUrl.ifBlank { null },
                        lastUrl = m.lastUrl.ifBlank { null },
                        group = m.group.ifBlank { null },
                    )
                })
            }
        }

        val profileSink = object : ProfileCookieSink {
            override fun multiProfileSupported(): Boolean =
                ProfileWebView.isMultiProfileSupported()
            override fun importCookies(accountId: String,
                                       cookies: List<CookieEntry>) {
                val written = ProfileWebView.importCookies(
                    applicationContext, accountId,
                    cookies.map {
                        ImportCookie(it.name, it.value, it.domain, it.path,
                            it.httpOnly, it.expiresAtMs)
                    })
                if (written == 0) {
                    // Nothing matched *.cloudflare.com: surface failure,
                    // never claim success (NO_COOKIES_IMPORTED parity).
                    throw IllegalStateException(
                        "没有 Cookie 写入隔离空间（域名不匹配），导入未生效。")
                }
                (dashboardPage as? DashboardPage)?.markDirty(accountId)
            }
            override fun deleteProfile(accountId: String) {
                (dashboardPage as? DashboardPage)?.removeAccount(accountId)
                check(ProfileWebView.deleteProfile(applicationContext,
                    accountId)) { "profile delete failed" }
            }
        }

        val passphraseCrypto = object : PassphraseCrypto {
            override fun encrypt(plaintext: String,
                                 passphrase: String): String =
                PassphraseEnvelope.encrypt(plaintext, passphrase)
            override fun decrypt(envelope: String,
                                 passphrase: String): String =
                PassphraseEnvelope.decrypt(envelope, passphrase)
        }

        // Full-app backup gateway: core.BackupEngine over the same
        // encrypted KV + SAF above. Heavy work (PBKDF2, IO) runs on
        // a worker thread; callbacks land on the UI thread.
        var pendingBackupPayload: BackupPayload? = null
        fun backupError(e: Exception): String = when (e) {
            is BackupException -> when (e.code) {
                BackupException.WEAK_PASSPHRASE ->
                    "口令至少 ${BackupEngine.MIN_PASSPHRASE_LENGTH} 位" +
                        "且不能是单个字符重复"
                BackupException.AUTH_FAILED ->
                    "口令错误或备份文件已损坏，未导入"
                BackupException.UNKNOWN_VERSION ->
                    "备份版本不受支持，请先升级应用，未导入"
                BackupException.UNKNOWN_ENTRY ->
                    "备份包含本版本不认识的数据，请先升级应用，未导入"
                BackupException.TOO_LARGE -> "备份文件过大，已拒绝"
                BackupException.MANIFEST_MISMATCH ->
                    "备份内容校验失败（清单不匹配），未导入"
                BackupException.CURRENT_MALFORMED ->
                    "本机现有数据损坏，合并已中止，未做任何改动"
                BackupException.APPLY_FAILED ->
                    "导入失败，已自动回滚到导入前状态"
                BackupException.APPLY_ROLLBACK_FAILED ->
                    "导入失败且回滚未完成，请重启应用完成恢复"
                else -> "备份文件格式不正确，未导入"
            }
            else -> "操作失败，未做任何改动"
        }
        val backupGateway = object : BackupGateway {
            override fun inventory(
                callback: (List<io.github.cfmulti.cf_multi.core
                    .BackupInventoryRow>?, String?) -> Unit,
            ) {
                if (!vaultStore.isUnlocked) {
                    callback(null, "请先在密码库页解锁，再备份/恢复（含全部凭据）")
                    return
                }
                Thread {
                    val rows = try {
                        BackupEngine.inventory(backupKv)
                    } catch (e: Exception) {
                        null
                    }
                    runOnUiThread {
                        callback(rows,
                            if (rows == null) {
                                "无法读取本机数据，未导出备份"
                            } else {
                                null
                            })
                    }
                }.start()
            }

            override fun export(
                passphrase: CharArray,
                callback: (String?) -> Unit,
            ) {
                if (!vaultStore.isUnlocked) {
                    passphrase.fill('\u0000')
                    callback("请先在密码库页解锁，再导出备份（含全部凭据）")
                    return
                }
                Thread {
                    var bytes: ByteArray? = null
                    var error: String? = null
                    try {
                        bytes = BackupEngine.encrypt(
                            BackupEngine.collect(backupKv), passphrase,
                            System.currentTimeMillis(), appVersion)
                    } catch (e: Exception) {
                        error = backupError(e)
                    } finally {
                        passphrase.fill('\u0000')
                    }
                    val deliver = bytes
                    val failure = error
                    runOnUiThread {
                        if (deliver == null) {
                            callback(failure ?: "导出失败，未生成备份")
                        } else {
                            launchBackupExport(deliver, callback)
                        }
                    }
                }.start()
            }

            override fun pickImport(
                callback: (ByteArray?, String?) -> Unit,
            ) {
                launchBackupImport(callback)
            }

            override fun preview(
                bytes: ByteArray,
                passphrase: CharArray,
                callback: (io.github.cfmulti.cf_multi.core
                    .BackupPreview?, String?) -> Unit,
            ) {
                Thread {
                    var preview: io.github.cfmulti.cf_multi.core
                        .BackupPreview? = null
                    var error: String? = null
                    try {
                        val payload = BackupEngine.decrypt(
                            bytes, passphrase)
                        val current = BackupEngine.INVENTORY.associate {
                            it.key to backupKv.read(it.key)
                        }
                        preview = BackupEngine.preview(current, payload)
                        pendingBackupPayload = payload
                    } catch (e: Exception) {
                        pendingBackupPayload = null
                        error = backupError(e)
                    } finally {
                        passphrase.fill('\u0000')
                    }
                    val deliver = preview
                    val failure = error
                    runOnUiThread { callback(deliver, failure) }
                }.start()
            }

            override fun apply(
                mode: BackupMode,
                callback: (String?) -> Unit,
            ) {
                if (!vaultStore.isUnlocked) {
                    callback("请先在密码库页解锁，再导入备份（将覆盖凭据）")
                    return
                }
                val payload = pendingBackupPayload
                pendingBackupPayload = null
                if (payload == null) {
                    callback("导入已中断，请重新选择备份文件")
                    return
                }
                Thread {
                    var error: String? = null
                    try {
                        // Quiesce writers that could swap data
                        // underneath the apply: MCP relay, prefetch,
                        // and lock the vault.
                        try { mcpServiceRef?.stop() } catch (e: Exception) {
                        }
                        try {
                            prefetchEngine?.shutdown()
                            prefetchEngine = null
                        } catch (e: Exception) {
                        }
                        try { vaultStore.lock() } catch (e: Exception) {
                        }
                        val current = BackupEngine.INVENTORY.associate {
                            it.key to backupKv.read(it.key)
                        }
                        val staged = BackupEngine.plan(
                            current, payload, mode)
                        val removedAccountIds = BackupEngine
                            .accountIdsOf(current[BackupEngine
                                .KEY_ACCOUNTS]) -
                            BackupEngine.accountIdsOf(
                                staged[BackupEngine.KEY_ACCOUNTS])
                        BackupEngine.apply(backupKv, staged)
                        // Overwrite may drop accounts: delete their
                        // isolated WebView profiles so sessions do
                        // not linger orphaned (merge never removes).
                        for (id in removedAccountIds) {
                            try {
                                (dashboardPage as? DashboardPage)
                                    ?.removeAccount(id)
                            } catch (e: Exception) {
                            }
                            try {
                                ProfileWebView.deleteProfile(
                                    applicationContext, id)
                            } catch (e: Exception) {
                            }
                        }
                        // Reload in-memory stores from the new raw
                        // payloads; read-through stores (resources,
                        // usage, recents, templates, MCP settings)
                        // pick the new data up on next access. MCP
                        // stays stopped until manually re-enabled.
                        accountStore.load()
                        settingsStore.load()
                        uiStateStore.load { id ->
                            accountStore.byId(id) != null
                        }
                        fingerprintStore.load()
                    } catch (e: Exception) {
                        error = backupError(e)
                    }
                    val failure = error
                    runOnUiThread {
                        if (failure == null) {
                            buildShell()
                            show(Page.SETTINGS)
                        }
                        callback(failure)
                    }
                }.start()
            }

            override fun discardPreview() {
                pendingBackupPayload = null
            }
        }

        return Dependencies(
            accountGateway = accountGateway,
            settingsGateway = settingsGateway,
            multiProfileSupported = {
                ProfileWebView.isMultiProfileSupported()
            },
            deleteProfile = { accountId ->
                (dashboardPage as? DashboardPage)?.removeAccount(accountId)
                check(ProfileWebView.deleteProfile(applicationContext,
                    accountId)) { "profile delete failed" }
            },
            clearCache = {
                ProfileWebView.clearCache(applicationContext,
                    accountStore.accounts.map { it.id })
            },
            dashboardFactory = { accountId ->
                val settings = settingsStore.settings
                DashboardPage(
                    activity = this,
                    accountStore = dashboardStore,
                    onBack = { closeDashboard() },
                    onSwitchAccount = { accountPage?.refresh() },
                    initialAccountId = accountId,
                    dashboardUrl = settings.dashboardUrl,
                    userAgentOverride = settings.userAgentOverride,
                    poolCap = { settingsStore.settings.effectiveWebViewPoolCap },
                    dark = isDark(),
                    onLoginStateChanged = { _, _ -> accountPage?.refresh() },
                    // 登录已过期 badge: persist the landing verdict
                    // in the ui-state tail key; refresh the list only
                    // when the set actually changed.
                    onLoginExpiredChanged = { accountId, expired ->
                        val changed = try {
                            uiStateStore.setLoginExpired(accountId, expired)
                        } catch (e: Exception) {
                            false
                        }
                        if (changed) accountPage?.refresh()
                    },
                    fingerprintProvider = { id ->
                        try { fingerprintStore.configFor(id) }
                        catch (e: Exception) { null }
                    },
                    hasVaultEntry = { id -> vaultStore.hasEntry(id) },
                    onFillLogin = { account, webView, url ->
                        fillLogin(vaultStore, vaultGate, account, webView, url)
                    },
                    // Login-expired bar fill: same unlock-first
                    // exact-host path, never auto-submit.
                    onFillLoginNoSubmit = { account, webView, url ->
                        fillLogin(vaultStore, vaultGate, account, webView,
                            url, forceNoAutoSubmit = true)
                    },
                    hasVaultTotp = { id -> vaultStore.hasTotpEntry(id) },
                    onFillTotp = { account, webView, url ->
                        fillTotp(vaultStore, vaultGate, account, webView, url)
                    },
                    onOpenResources = { account ->
                        // The pooled dashboard's account snapshot can
                        // predate an edit/prefill; live-read by id.
                        showOverlay("resources",
                            accountStore.byId(account.id) ?: account)
                    },
                    onOpenFingerprint = { account ->
                        showOverlay("fingerprint", account)
                    },
                    onPageFinished = { accountId, url ->
                        runCatching {
                            recentVisitsStore.record(accountId, url)
                        }
                    },
                    // Sensitive-operation second confirmation (URL
                    // layer), live-read from encrypted settings.
                    sensitiveConfigProvider = {
                        settingsStore.settings.sensitiveNavConfig()
                    },
                )
            },
            importFactory = {
                ImportPage(
                    activity = this,
                    accountStore = importStore,
                    onDone = {
                        accountPage?.refresh()
                        show(Page.ACCOUNTS)
                    },
                    onOpenLogin = { accountId -> openDashboard(accountId) },
                    profileSink = profileSink,
                    passphraseCrypto = passphraseCrypto,
                    paletteProvider = { palette() },
                    tokenStore = object : ImportTokenStore {
                        override fun hasSavedToken(accountId: String): Boolean =
                            try {
                                resourcesStore.hasSavedToken(accountId)
                            } catch (e: Exception) {
                                false
                            }

                        override fun saveToken(accountId: String,
                                               token: String) {
                            // Existing encrypted tokens.v1 store; the
                            // store itself hard-refuses Global API Keys
                            // (kind + cfk_ prefix) as a second line.
                            resourcesStore.saveToken(
                                accountId, StoredCredentialKind.API_TOKEN,
                                token, optIn = true)
                        }

                        override fun deleteToken(accountId: String) =
                            resourcesStore.deleteToken(accountId)
                    },
                )
            },
            vaultFactory = {
                VaultPage(
                    activity = this,
                    vault = vaultStore,
                    accountsProvider = { accountStore.accounts },
                    paletteProvider = { palette() },
                    unlockGate = vaultGate,
                    onExportVault = { envelope ->
                        launchVaultExport(envelope)
                    },
                    onImportVaultFile = { onText ->
                        launchVaultImport(onText)
                    },
                    bindingStatusProvider = { vaultEnvelope.bindingStatus() },
                )
            },
            overlayFactory = { kind, account ->
                when (kind) {
                    "resources" -> ResourcesPage(
                        activity = this, account = account,
                        store = resourcesStore,
                        usageStore = usageStore,
                        paletteProvider = { palette() },
                        onBack = { closeOverlay() },
                        onCreateToken = { acct, url ->
                            closeOverlay()
                            openDashboard(acct.id, url)
                        },
                        // Slice B contract: live account list / by-id
                        // read, and persist a Cloudflare account id
                        // the page resolved (blank clears it), then
                        // refresh the list behind the overlay.
                        accountsProvider = { accountStore.accounts },
                        accountProvider = { accountStore.byId(it) },
                        onSaveCfAccountId = { id, cfId ->
                            accountStore.byId(id)?.let { current ->
                                accountStore.update(current.copy(
                                    cloudflareAccountId =
                                        cfId?.trim()?.ifEmpty { null }))
                                accountPage?.refresh()
                            }
                        },
                        templateManager = templateManager,
                    )
                    "fingerprint" -> FingerprintPage(
                        activity = this, accountId = account.id,
                        accountName = account.displayName,
                        store = fingerprintStore,
                        paletteProvider = { palette() },
                        onBack = { closeOverlay() },
                        onDirty = { id ->
                            (dashboardPage as? DashboardPage)?.markDirty(id)
                        },
                    )
                    else -> null
                }
            },
            fingerprintProvider = { id ->
                try { fingerprintStore.configFor(id) }
                catch (e: Exception) { null }
            },
            hasVaultEntry = { id -> vaultStore.hasEntry(id) },
            fillLogin = { account, webView, url ->
                fillLogin(vaultStore, vaultGate, account, webView, url)
            },
            loginExpiredIds = { uiStateStore.loginExpiredAccountIds },
            globalSearchFactory = {
                GlobalSearchPage(
                    activity = this,
                    paletteProvider = { palette() },
                    accountsProvider = { accountStore.accounts },
                    snapshotProvider = { id: String ->
                        try { resourcesStore.loadSnapshot(id) }
                        catch (e: Exception) { null }
                    },
                    onBack = { closeOverlay() },
                    onOpen = { accountId: String, section: GlobalSearchSection ->
                        accountStore.byId(accountId)?.let { acct ->
                            showOverlay("resources", acct)
                            (overlayPage as? ResourcesPage)
                                ?.expandSection(section.key)
                        }
                    },
                    onOpenResult = { result: GlobalSearchResult ->
                        accountStore.byId(result.accountId)?.let { acct ->
                            showOverlay("resources", acct)
                            (overlayPage as? ResourcesPage)?.expandSection(
                                result.section.key, result.zoneId)
                        }
                    },
                )
            },
            recentVisitsFactory = {
                RecentVisitsPage(
                    activity = this,
                    paletteProvider = { palette() },
                    entriesProvider = { recentVisitsStore.entries() },
                    accountNameProvider = { id ->
                        accountStore.byId(id)?.displayName
                    },
                    onOpen = { accountId: String, path: String ->
                        val acct = accountStore.byId(accountId)
                        val url = RecentVisitPolicy.openUrl(
                            path, acct?.cloudflareAccountId)
                        if (acct != null && url != null) {
                            closeOverlay()
                            openDashboard(accountId, url)
                        }
                    },
                    onBack = { closeOverlay() },
                    onClearAll = {
                        runCatching { recentVisitsStore.clearAll() }
                    },
                    enabledProvider = {
                        runCatching { recentVisitsStore.isEnabled() }
                            .getOrDefault(false)
                    },
                )
            },
            recentVisitsEnabledProvider = {
                runCatching { recentVisitsStore.isEnabled() }
                    .getOrDefault(false)
            },
            onRecentVisitsEnabledChanged = { enabled ->
                runCatching { recentVisitsStore.setEnabled(enabled) }
            },
            onClearRecentVisits = {
                runCatching { recentVisitsStore.clearAll() }
            },
            recentVisitsCountProvider = {
                runCatching { recentVisitsStore.entries().size }
                    .getOrDefault(0)
            },
            backupGateway = backupGateway,
            onActivityResultHook = { req, res ->
                vaultGate.handleActivityResult(req, res)
            },
            mcpFactory = {
                val mcpStore = McpSettingsStore(kv)
                lateinit var page: McpSettingsPage
                val service = McpService(kv, mcpStore,
                    accounts = { accountStore.accounts },
                    tokenFor = { id -> resourcesStore.loadToken(id) },
                    confirmWrite = { call, cls, decide ->
                        runOnUiThread { page.showWriteConfirm(
                            McpWriteRequestUi(call.name, "", call.name,
                                summary = McpRedactor.redactToJson(call.arguments),
                                highRisk = cls.risk == McpToolRisk.HIGH_RISK), decide) }
                    },
                    onStateChanged = { runOnUiThread { page.refresh() } })
                mcpServiceRef = service
                page = McpSettingsPage(this, mcpStore, { palette() },
                    connectionStateProvider = { service.state },
                    pairingProvider = { service.pairingInfo() },
                    auditLog = object : McpAuditLogGateway {
                        override fun entries() = service.audit.list().map {
                            McpAuditEntryUi(it.timestampMs,
                                it.accountLabel ?: "", it.toolName,
                                it.resultSummary ?: "", it.outcome.name,
                                it.risk == McpToolRisk.HIGH_RISK) }
                        override fun exportText() = service.audit.exportText()
                        override fun prune(retentionDays: Int) { service.audit.prune() }
                    },
                    fingerprintConfirm = object : McpFingerprintConfirm {
                        override fun confirm(activity: android.app.Activity,
                            title: String, subtitle: String,
                            onResult: (Boolean) -> Unit) {
                            vaultGate.authenticate(activity, title, subtitle) { ok, _ -> onResult(ok) }
                        }
                    },
                    onEnabledChanged = { on -> if (on) service.start() else service.stop() },
                    onConfigChanged = { if (mcpStore.settings.enabled) service.start() },
                    onBack = { closeOverlay() })
                if (mcpStore.settings.enabled) service.start()
                page
            },
            version = appVersion,
            coreAccountById = { id -> accountStore.byId(id) },
            templateManager = templateManager,
            prefetchFactory = {
                val api = ResourcesApi(ResourcesHttpClient)
                val usageApi = GraphqlUsageApi(GraphqlHttpClient)
                PrefetchEngine.createDefault(
                    accounts = { accountStore.accounts },
                    hasSavedToken = { id -> try { resourcesStore.hasSavedToken(id) } catch (e: Exception) { false } },
                    loadToken = { id -> try { resourcesStore.loadToken(id) } catch (e: Exception) { null } },
                    snapshotFetchedAt = { id -> try { resourcesStore.loadSnapshot(id)?.fetchedAtMillis } catch (e: Exception) { null } },
                    saveSnapshot = { snapshot -> resourcesStore.saveSnapshot(snapshot) },
                    fetchSnapshot = { token, localId, cfId, gate ->
                        api.fetchAll(token, localId, cfId, gate = gate)
                    },
                    usageFetchedAt = { id ->
                        try { usageStore.load(id)?.fetchedAtMillis }
                        catch (e: Exception) { null }
                    },
                    prefetchUsage = { token, localId, cfId, gate ->
                        val usage = usageApi.fetchUsage(token, cfId, gate = gate)
                        val existing = try { usageStore.load(localId) }
                            catch (e: Exception) { null }
                        if (UsageCachePolicy.shouldSave(usage, existing != null)) {
                            try { usageStore.save(localId, usage) }
                            catch (e: Exception) { }
                        }
                        UsageCachePolicy.isRateLimited(usage)
                    },
                    // List reflects refreshed caches (quota
                    // summaries / stamps) without a manual revisit.
                    onJobFinished = { onPrefetchJobFinished() },
                )
            },
        )
    }

    /** Re-login autofill: unlock gate first, exact-host whitelist,
     *  inject values only, no auto-submit unless user opted in.
     *  [forceNoAutoSubmit] (login-expired bar route) overrides the
     *  opt-in: that fill never submits, the user taps 登录. */
    private fun fillLogin(vault: VaultStore,
                          gate: AndroidVaultUnlockGate,
                          account: Account,
                          webView: android.webkit.WebView?,
                          url: String,
                          forceNoAutoSubmit: Boolean = false) {
        val p = palette()
        fun toast(msg: String) {
            android.widget.Toast.makeText(this, msg,
                android.widget.Toast.LENGTH_LONG).show()
        }
        if (webView == null) { toast("页面未就绪"); return }
        if (!VaultAutofill.isAllowedFillUrl(url)) {
            toast("当前页面不是 Cloudflare 登录页，已拒绝填充")
            return
        }
        fun doFill() {
            // Re-check the LIVE url at inject time (gate prompt / async
            // gaps may have let the page navigate away).
            if (!VaultAutofill.isAllowedFillUrl(webView.url)) {
                toast("页面已跳转，已拒绝填充")
                return
            }
            val entry = try { vault.entryFor(account.id) }
                catch (e: Exception) { null }
            if (entry == null) { toast("密码库暂无此账号凭据"); return }
            val auto = if (forceNoAutoSubmit) false else try {
                vault.settings().autoSubmitAfterFill
            } catch (e: Exception) { false }
            webView.evaluateJavascript(
                VaultAutofill.buildFillScript(
                    entry.email, entry.password, auto)) { result ->
                if (result == "0" || result == "null") {
                    toast("未能自动填充，请到密码库手动复制")
                } else {
                    toast("已填充，请确认后点登录")
                }
            }
        }
        if (vault.isUnlocked) doFill()
        else gate.authenticate(this, "解锁密码库", "填充登录凭据") { ok, _ ->
            if (ok) {
                try { vault.markUnlocked(); doFill() }
                catch (e: VaultIntegrityException) { toast(e.message ?: "完整性校验失败") }
            } else toast("未解锁，已取消填充（可在密码库用口令解锁）")
        }
    }

    /**
     * TOTP code-step fill: exact-host whitelist, vault unlock gate,
     * then a fresh probe — inject only on CONFIDENT detection, never
     * auto-submit. Uncertain detection degrades to a manual-copy hint.
     * The code/script are never logged.
     */
    internal fun fillTotp(vault: VaultStore,
                          gate: VaultUnlockGate,
                          account: Account,
                          webView: android.webkit.WebView?,
                          url: String) {
        fun toast(msg: String) {
            android.widget.Toast.makeText(this, msg,
                android.widget.Toast.LENGTH_LONG).show()
        }
        if (webView == null) { toast("页面未就绪"); return }
        if (!VaultAutofill.isAllowedTotpHostUrl(url)) {
            toast("当前页面不是 Cloudflare 控制台，已拒绝填充验证码")
            return
        }
        fun doFill() {
            if (!VaultAutofill.isAllowedTotpHostUrl(webView.url)) {
                toast("页面已跳转，已拒绝填充验证码")
                return
            }
            val entry = try { vault.entryFor(account.id) }
                catch (e: Exception) { null }
            if (entry == null || !entry.hasTotp) {
                toast("密码库暂无此账号的 TOTP 密钥")
                return
            }
            // Re-probe at inject time: the page may have moved on since
            // the fill bar was shown.
            webView.evaluateJavascript(
                VaultAutofill.buildTotpProbeScript()) { probe ->
                if (VaultAutofill.totpDetection(webView.url, probe) !=
                    VaultAutofill.TotpDetection.CONFIDENT
                ) {
                    toast("未能确认验证码输入框，请到密码库手动复制验证码")
                    return@evaluateJavascript
                }
                val code = try {
                    entry.currentTotpCode()
                } catch (e: Exception) {
                    null
                }
                if (code == null) {
                    toast("验证码生成失败，请到密码库手动复制")
                    return@evaluateJavascript
                }
                webView.evaluateJavascript(
                    VaultAutofill.buildTotpFillScript(code)) { result ->
                    if (result == "1") {
                        toast("已填充验证码，请确认后提交")
                    } else {
                        toast("未能自动填充验证码，请到密码库手动复制")
                    }
                }
            }
        }
        if (vault.isUnlocked) doFill()
        else gate.authenticate(this, "解锁密码库", "填充验证码") { ok, _ ->
            if (ok) {
                try { vault.markUnlocked(); doFill() }
                catch (e: VaultIntegrityException) { toast(e.message ?: "完整性校验失败") }
            } else toast("未解锁，已取消填充验证码（可在密码库用口令解锁）")
        }
    }

    /** Fallback core record from the list projection, used only when
     *  the live byId read misses (record deleted under the tap). The
     *  projection carries no timestamps/tags/credential kind, so those
     *  default; display + Cloudflare account id survive. */
    private fun AccountUi.toCore(): Account = Account(
        id = id,
        label = name,
        email = emailHint,
        cloudflareAccountId = cfAccountId,
        colorValue = colorValue,
        loginState = loginState,
        sortOrder = sortOrder,
        createdAtMillis = 0L,
        updatedAtMillis = 0L,
        note = note, openMode = openMode,
        customOpenUrl = customOpenUrl, lastUrl = lastUrl,
        group = group,
    )

    private fun Account.toUi(): AccountUi = AccountUi(
        id = id,
        name = label,
        colorValue = displayColorValue,
        loginState = loginState,
        sortOrder = sortOrder,
        emailHint = email,
        cfAccountId = cloudflareAccountId,
        note = note, openMode = openMode,
        customOpenUrl = customOpenUrl, lastUrl = lastUrl,
        group = group,
    )

    companion object {
        const val TAG_BOTTOM_BAR = "bottom-bar"
        const val TAG_OFFLINE_BANNER = "offline-banner"
        const val OFFLINE_BANNER_HEIGHT_DP = 40

        // Vault SAF request codes (0xCF01 is the unlock gate's).
        const val REQUEST_VAULT_EXPORT = 0xCF02
        const val REQUEST_VAULT_IMPORT = 0xCF03
        const val REQUEST_BACKUP_EXPORT = 0xCF04
        const val REQUEST_BACKUP_IMPORT = 0xCF05
        const val BACKUP_FILE_NAME = "cf-multi-backup.cfmbak"
        const val VAULT_BACKUP_FILE_NAME = "cf-multi-vault-backup.json"
        private const val VAULT_BACKUP_MAX_BYTES = 2 * 1024 * 1024

        /** Test seam (Robolectric): replaces production wiring. */
        @Volatile
        var dependenciesOverride: ((MainActivity) -> Dependencies)? = null
    }
}
