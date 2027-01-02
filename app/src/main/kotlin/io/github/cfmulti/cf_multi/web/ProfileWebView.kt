package io.github.cfmulti.cf_multi.web

import android.content.Context
import android.graphics.Bitmap
import android.os.Build
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.ProfileStore
import io.github.cfmulti.cf_multi.core.FingerprintConfig
import io.github.cfmulti.cf_multi.core.LoginState
import io.github.cfmulti.cf_multi.core.SensitiveNavConfig
import io.github.cfmulti.cf_multi.core.SensitiveNavOneShotGate
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import java.lang.ref.WeakReference

/**
 * Per-account isolated Dashboard WebView factory (shard C).
 *
 * Direct native port of the Flutter v0.1.15 CfWebViewPlugin: same
 * profile naming ([WebProfile.profileName]), same pending-delete queue,
 * same WebSettings, same navigation/login-probe rules, so an
 * install-over upgrade reuses each account's existing isolated profile
 * (cookies, localStorage, IndexedDB, cache) unchanged.
 *
 * Hard line: without AndroidX WebKit MULTI_PROFILE support every entry
 * point fails closed. [create] returns null and the mutating operations
 * throw [MultiProfileUnsupportedException]; there is no
 * shared/default-profile fallback, ever.
 *
 * All methods must be called on the main thread (WebView requirement).
 */
object ProfileWebView {

    /** Events from the hosted WebView; every event carries accountId so
     *  late callbacks from a previous account's view can be dropped. */
    interface Callbacks {
        fun onUrlChanged(
            accountId: String,
            url: String,
            canGoBack: Boolean,
            canGoForward: Boolean,
        ) {}

        fun onTitleChanged(accountId: String, title: String) {}

        /** Progress in 0.0..1.0, matching the source onProgress event. */
        fun onProgress(accountId: String, progress: Double) {}

        /**
         * Honest login-state probe result: only UNKNOWN or EXPIRED,
         * never a fabricated LOGGED_IN. See [WebNavPolicy.probeLoginState].
         */
        fun onLoginState(accountId: String, state: LoginState) {}

        /**
         * A navigation to a known third-party IdP login surface
         * ([provider], e.g. "Google") was intercepted and NOT loaded:
         * those providers reject embedded WebViews
         * (disallowed_useragent). The dashboard shows the
         * system-browser + Cookie-import guidance. No user agent is
         * spoofed and no verification is bypassed.
         */
        fun onThirdPartyLogin(accountId: String, provider: String) {}

        /**
         * A main-frame navigation to a sensitive dash.cloudflare.com
         * path ([pattern] matched) was intercepted and NOT loaded:
         * the sensitive-operation second confirmation (URL layer).
         * The host shows the native confirm dialog; confirming must
         * grant the one-shot token and then invoke [proceed] exactly
         * once, cancelling must invoke nothing so the current page
         * stays put. The default implementation drops [proceed], so
         * an unwired host fails closed (navigation aborted), never
         * silently loads the sensitive page. SPA in-page route
         * changes (pushState) never reach this callback.
         */
        fun onSensitiveNavigation(
            accountId: String,
            url: String,
            pattern: String,
            proceed: () -> Unit,
        ) {}
    }

    private val noCallbacks = object : Callbacks {}

    // The one live dashboard view, mirroring CfWebViewPlugin.active:
    // clear/delete of the hosted account must stop/park it first, and
    // deleteProfile refuses while its dashboard is open.
    private var activeAccountId: String? = null
    private var activeWebView: WeakReference<WebView>? = null

    fun isMultiProfileSupported(): Boolean =
        WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)

    /** Profile name for [accountId]; identical to CfWebViewPlugin. */
    fun profileName(accountId: String): String = WebProfile.profileName(accountId)

    /** Honest login-state probe for a finished page URL (null = off-host,
     *  emit nothing). Pure delegation to [WebNavPolicy.probeLoginState]. */
    fun probeLoginState(url: String?): LoginState? =
        WebNavPolicy.probeLoginState(url)

    /**
     * Create the isolated WebView for [accountId] and load [url]
     * (sanitized through the dashboard allowlist; an untrusted entry URL
     * falls back to the default dashboard). Returns null — fail closed,
     * nothing loaded, no shared profile touched — when MULTI_PROFILE is
     * unsupported or [accountId] is blank; the caller must show the
     * honest unsupported UI state instead of a WebView.
     *
     * [userAgentOverride] empty = WebView default UA (source parity).
     * The returned view is registered as the active dashboard; release
     * it with [destroy] when the dashboard closes or switches account.
     *
     * [sensitiveConfigProvider] is re-read on every navigation (a
     * settings change applies to resident pages at once); it defaults
     * to enabled with the default patterns, and a throwing provider
     * also falls back to that default rather than disabling the
     * confirmation. [sensitiveGate] is the shared one-shot allow
     * token the host grants on confirm; this layer consumes it when
     * the confirmed load (or its same-URL redirect) re-enters
     * shouldOverrideUrlLoading.
     */
    fun create(
        context: Context,
        accountId: String,
        url: String = WebNavPolicy.DEFAULT_DASHBOARD_URL,
        userAgentOverride: String = "",
        extraAllowedHosts: Set<String> = emptySet(),
        callbacks: Callbacks = noCallbacks,
        fingerprint: FingerprintConfig? = null,
        sensitiveConfigProvider: () -> SensitiveNavConfig =
            { SensitiveNavConfig() },
        sensitiveGate: SensitiveNavOneShotGate =
            SensitiveNavOneShotGate(),
    ): WebView? {
        if (!WebProfile.canCreateProfileWebView(isMultiProfileSupported(), accountId)) {
            callbacks.onLoginState(accountId, LoginState.UNKNOWN)
            return null
        }
        val appContext = context.applicationContext
        cancelPendingDelete(appContext, accountId)
        val name = profileName(accountId)
        val profile = ProfileStore.getInstance().getOrCreateProfile(name)
        val webView = WebView(context)
        WebViewCompat.setProfile(webView, name)
        webView.settings.javaScriptEnabled = true
        webView.settings.domStorageEnabled = true
        @Suppress("DEPRECATION")
        webView.settings.databaseEnabled = true
        webView.settings.allowFileAccess = false
        webView.settings.allowContentAccess = false
        webView.settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
        if (Build.VERSION.SDK_INT >= 26) {
            webView.settings.safeBrowsingEnabled = true
        }
        if (userAgentOverride.isNotBlank()) {
            webView.settings.userAgentString = userAgentOverride
        }
        profile.cookieManager.setAcceptThirdPartyCookies(webView, false)
        webView.webViewClient = object : WebViewClient() {
            override fun onPageStarted(view: WebView, u: String?, favicon: Bitmap?) {
                // Fingerprint fallback when DOCUMENT_START_SCRIPT is
                // unsupported; no-op when disabled/document-start.
                if (fingerprint != null) {
                    FingerprintScript.onPageStarted(view, fingerprint)
                }
                reportUrl(view, accountId, u, callbacks)
            }

            override fun onPageFinished(view: WebView, u: String?) {
                reportUrl(view, accountId, u, callbacks)
                probeLoginState(u)?.let { callbacks.onLoginState(accountId, it) }
            }

            override fun shouldOverrideUrlLoading(
                view: WebView,
                request: WebResourceRequest,
            ): Boolean {
                val url = request.url?.toString()
                // Known IdP login hops never load in the isolated
                // WebView (disallowed_useragent); the dashboard
                // offers system-browser login + Cookie import.
                WebNavPolicy.thirdPartyLoginProvider(url)?.let { provider ->
                    callbacks.onThirdPartyLogin(accountId, provider)
                    return true
                }
                // Keep dashboard https navigation in-view; block
                // every non-https scheme with no external dispatch.
                if (WebNavPolicy.shouldBlockNavigation(url)) return true
                // Sensitive-operation second confirmation (URL
                // layer): a main-frame navigation to a high-risk
                // dash.cloudflare.com path is aborted here and the
                // host confirms natively. Confirm grants the
                // one-shot token and proceeds exactly once; cancel
                // leaves the current page untouched. Other hosts
                // never match (exact-host policy), subframes are
                // not gated, and SPA pushState never reaches here.
                if (request.isForMainFrame && url != null) {
                    val config = runCatching {
                        sensitiveConfigProvider()
                    }.getOrDefault(SensitiveNavConfig())
                    val pattern = config.matchedPattern(url)
                    if (pattern != null) {
                        if (sensitiveGate.consume(
                                accountId, url,
                                System.currentTimeMillis())
                        ) {
                            // The confirmed navigation itself (or its
                            // same-URL redirect): allow exactly once.
                            return false
                        }
                        callbacks.onSensitiveNavigation(
                            accountId, url, pattern,
                        ) {
                            // The view may have been recycled while
                            // the dialog was up; never load into a
                            // destroyed WebView.
                            runCatching { view.loadUrl(url) }
                        }
                        return true
                    }
                }
                return false
            }

            override fun shouldInterceptRequest(
                view: WebView,
                request: WebResourceRequest,
            ): WebResourceResponse? =
                // Shared static-asset cache only: anonymous fetch,
                // Set-Cookie stripped, HTML/API/auth never touched.
                // Null = WebView loads it in this account's profile
                // exactly as before. See SharedStaticCache.
                try {
                    SharedStaticWebCache.intercept(appContext, request)
                } catch (e: Exception) {
                    null
                }
        }
        webView.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView, newProgress: Int) =
                callbacks.onProgress(accountId, newProgress / 100.0)

            override fun onReceivedTitle(view: WebView, title: String?) =
                callbacks.onTitleChanged(accountId, title ?: "")
        }
        // Per-account fingerprint: native UA first, then script
        // install, both before first loadUrl. Disabled = zero
        // injection, behavior identical to before.
        if (fingerprint != null && fingerprint.enabled) {
            FingerprintScript.applyUserAgent(
                webView, fingerprint, userAgentOverride)
            FingerprintScript.install(webView, fingerprint)
        }
        activeAccountId = accountId
        activeWebView = WeakReference(webView)
        val initialUrl =
            WebNavPolicy.sanitizeDashboardUrl(url, extraAllowedHosts)
        // A programmatic first load never passes through
        // shouldOverrideUrlLoading, so a sensitive restore/custom
        // open URL is gated here too: park on the dashboard root and
        // ask the host to confirm (posted, so the pool has made this
        // entry current before the dialog is routed). Cancel stays
        // on the root; an unwired host simply never proceeds.
        val initialPattern = runCatching { sensitiveConfigProvider() }
            .getOrDefault(SensitiveNavConfig())
            .matchedPattern(initialUrl)
        if (initialPattern != null &&
            !sensitiveGate.consume(
                accountId, initialUrl, System.currentTimeMillis())
        ) {
            webView.loadUrl(WebNavPolicy.DEFAULT_DASHBOARD_URL)
            webView.post {
                callbacks.onSensitiveNavigation(
                    accountId, initialUrl, initialPattern,
                ) { runCatching { webView.loadUrl(initialUrl) } }
            }
        } else {
            webView.loadUrl(initialUrl)
        }
        return webView
    }

    private fun reportUrl(
        view: WebView,
        accountId: String,
        url: String?,
        callbacks: Callbacks,
    ) {
        callbacks.onUrlChanged(
            accountId,
            url ?: view.url ?: "",
            view.canGoBack(),
            view.canGoForward(),
        )
    }

    /**
     * Release a view returned by [create]: stop loading, detach clients,
     * destroy, and clear the active registry if it pointed at this view.
     * The account's profile (session) is untouched.
     */
    fun destroy(webView: WebView?) {
        if (webView == null) return
        if (activeWebView?.get() === webView) {
            activeAccountId = null
            activeWebView = null
        }
        webView.stopLoading()
        webView.webViewClient = WebViewClient()
        webView.webChromeClient = WebChromeClient()
        webView.destroy()
    }

    /** Account whose dashboard is currently hosted, if any. */
    fun activeAccountId(): String? = activeAccountId

    /**
     * Import [cookies] into the account's own profile CookieManager and
     * flush. Domain binding/validation/Secure forcing are in
     * [WebProfile.buildImportCookieHeader] (source parity). Returns the
     * number of cookies written; 0 means nothing matched
     * *.cloudflare.com and the caller must surface an import failure
     * (source: NO_COOKIES_IMPORTED), never claim success.
     *
     * @throws MultiProfileUnsupportedException if MULTI_PROFILE is
     *   unsupported — cookies must not land in a shared jar.
     */
    fun importCookies(
        context: Context,
        accountId: String,
        cookies: List<ImportCookie>,
    ): Int {
        if (!isMultiProfileSupported()) throw MultiProfileUnsupportedException()
        require(accountId.isNotBlank()) { "accountId required" }
        val appContext = context.applicationContext
        cancelPendingDelete(appContext, accountId)
        val profile = ProfileStore.getInstance()
            .getOrCreateProfile(profileName(accountId))
        val cookieManager = profile.cookieManager
        cookieManager.setAcceptCookie(true)
        var written = 0
        for (cookie in cookies) {
            val header = WebProfile.buildImportCookieHeader(cookie) ?: continue
            cookieManager.setCookie(WebProfile.importCookieUrl(cookie), header)
            written++
        }
        cookieManager.flush()
        return written
    }

    /**
     * Clear one account's profile data (cookies, web storage, and — when
     * its dashboard is live — cache/history after parking the page on
     * about:blank so it cannot write cookies back). The profile and the
     * account record are kept. [onDone] receives false only when
     * MULTI_PROFILE is unsupported (fail closed: nothing was cleared,
     * the caller must not claim success or flip login state); a profile
     * that was never opened counts as already clear (true), matching
     * the source clearAccountData.
     */
    fun clearProfile(
        context: Context,
        accountId: String,
        onDone: (Boolean) -> Unit,
    ) {
        if (!isMultiProfileSupported()) {
            onDone(false)
            return
        }
        require(accountId.isNotBlank()) { "accountId required" }
        val profile = ProfileStore.getInstance().getProfile(profileName(accountId))
        if (profile == null) {
            onDone(true)
            return
        }
        if (activeAccountId == accountId) {
            activeWebView?.get()?.let { live ->
                live.stopLoading()
                live.loadUrl("about:blank")
                live.clearCache(true)
                live.clearHistory()
            }
        }
        profile.webStorage.deleteAllData()
        profile.cookieManager.removeAllCookies {
            profile.cookieManager.flush()
            onDone(true)
        }
    }

    /**
     * Delete the account's isolated profile entirely. Returns true when
     * the profile is gone or queued for the cold-start sweep (AndroidX
     * refuses deleting a profile already loaded this process; the queued
     * profile is unreachable meanwhile and [processPendingDeletes]
     * removes it before any profile loads next start — source parity).
     *
     * @throws MultiProfileUnsupportedException if MULTI_PROFILE is
     *   unsupported; the caller must keep the account record rather than
     *   claim its data was wiped.
     * @throws IllegalStateException if this account's dashboard is open
     *   (source: PROFILE_IN_USE, "close dashboard first").
     */
    fun deleteProfile(context: Context, accountId: String): Boolean {
        if (!isMultiProfileSupported()) throw MultiProfileUnsupportedException()
        require(accountId.isNotBlank()) { "accountId required" }
        check(activeAccountId != accountId) { "close dashboard first" }
        val appContext = context.applicationContext
        val store = ProfileStore.getInstance()
        val name = profileName(accountId)
        if (store.getProfile(name) == null) {
            // Never opened / already deleted: nothing to wipe.
            return true
        }
        return try {
            store.deleteProfile(name)
        } catch (e: IllegalStateException) {
            savePendingDeletes(appContext, pendingDeletes(appContext) + name)
            true
        }
    }

    /**
     * Clear WebView caches for [accountIds] only; cookies, storage and
     * login state are untouched (source clearCache). Non-active profiles
     * are cleared through a throwaway WebView bound to the profile.
     *
     * @throws MultiProfileUnsupportedException if MULTI_PROFILE is
     *   unsupported.
     */
    fun clearCache(context: Context, accountIds: List<String>) {
        val appContext = context.applicationContext
        // The shared static cache holds no login data and is cleared
        // together with the per-profile webpage caches (settings
        // 「清除网页缓存」), even on a device without MULTI_PROFILE.
        SharedStaticWebCache.clear(appContext)
        if (!isMultiProfileSupported()) throw MultiProfileUnsupportedException()
        val store = ProfileStore.getInstance()
        for (id in accountIds) {
            if (id.isBlank()) continue
            val name = profileName(id)
            if (store.getProfile(name) == null) continue
            if (activeAccountId == id) {
                activeWebView?.get()?.clearCache(true)
            } else {
                val tmp = WebView(appContext)
                try {
                    WebViewCompat.setProfile(tmp, name)
                    tmp.clearCache(true)
                } finally {
                    tmp.destroy()
                }
            }
        }
    }

    /** Bytes held by the shared static-asset cache (settings row). */
    fun sharedStaticCacheSizeBytes(context: Context): Long =
        SharedStaticWebCache.sizeBytes(context.applicationContext)

    /** Clear only the shared static-asset cache; no login data in it. */
    fun clearSharedStaticCache(context: Context) =
        SharedStaticWebCache.clear(context.applicationContext)

    /**
     * Cold-start sweep: delete profiles queued last process, before any
     * profile is loaded into memory (deleteProfile throws once loaded).
     * The coordinator/MainActivity must call this once at startup,
     * before opening any dashboard or importing cookies — the native
     * equivalent of CfWebViewPlugin.register().
     */
    fun processPendingDeletes(context: Context) {
        if (!isMultiProfileSupported()) return
        val appContext = context.applicationContext
        val pending = pendingDeletes(appContext)
        if (pending.isEmpty()) return
        val store = ProfileStore.getInstance()
        val remaining = pending.filter { name ->
            try {
                store.getProfile(name) == null || store.deleteProfile(name)
                store.getProfile(name) != null
            } catch (e: IllegalStateException) {
                true
            }
        }.toSet()
        savePendingDeletes(appContext, remaining)
    }

    private fun pendingDeletes(context: Context): MutableSet<String> =
        context.getSharedPreferences(WebProfile.PENDING_PREFS, Context.MODE_PRIVATE)
            .getStringSet(WebProfile.PENDING_KEY, emptySet())
            ?.toMutableSet() ?: mutableSetOf()

    private fun savePendingDeletes(context: Context, names: Set<String>) {
        context.getSharedPreferences(WebProfile.PENDING_PREFS, Context.MODE_PRIVATE)
            .edit().putStringSet(WebProfile.PENDING_KEY, names).apply()
    }

    private fun cancelPendingDelete(context: Context, accountId: String) {
        val pending = pendingDeletes(context)
        if (pending.remove(profileName(accountId))) {
            savePendingDeletes(context, pending)
        }
    }
}
