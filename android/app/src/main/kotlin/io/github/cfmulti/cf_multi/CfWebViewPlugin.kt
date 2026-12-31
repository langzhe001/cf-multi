package io.github.cfmulti.cf_multi

import android.content.Context
import android.graphics.Bitmap
import android.view.View
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.ProfileStore
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import io.flutter.plugin.common.BinaryMessenger
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import io.flutter.plugin.common.StandardMessageCodec
import io.flutter.plugin.platform.PlatformView
import io.flutter.plugin.platform.PlatformViewFactory

/**
 * Per-account isolated Dashboard WebView.
 *
 * Hard line: without AndroidX WebKit MULTI_PROFILE support every entry
 * point fails closed with MULTI_PROFILE_UNSUPPORTED. There is no
 * shared/default-profile fallback, ever. Each accountId maps to one
 * named profile; cookies, localStorage, IndexedDB and cache live in
 * that profile only.
 */
object CfWebViewPlugin {
    const val VIEW_TYPE = "cf-multi/webview"
    const val CHANNEL = "cf-multi/webview"

    private var channel: MethodChannel? = null
    private var active: CfPlatformView? = null
    private var appContext: Context? = null

    fun supported(): Boolean =
        WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)

    fun register(context: Context, messenger: BinaryMessenger, registry: io.flutter.plugin.platform.PlatformViewRegistry) {
        appContext = context.applicationContext
        processPendingDeletes()
        registry.registerViewFactory(VIEW_TYPE, Factory())
        val ch = MethodChannel(messenger, CHANNEL)
        channel = ch
        ch.setMethodCallHandler { call, result -> handle(call, result) }
    }

    // Hex encoding is injective: distinct account ids can never collide
    // into one profile (a lossy sanitize would silently share sessions).
    private fun profileName(accountId: String): String =
        "cf-" + accountId.toByteArray(Charsets.UTF_8)
            .joinToString("") { "%02x".format(it) }

    private const val PENDING_PREFS = "cf-multi.pendingProfileDeletes"
    private const val PENDING_KEY = "profileNames"

    private fun pendingDeletes(): MutableSet<String> =
        appContext?.getSharedPreferences(PENDING_PREFS, Context.MODE_PRIVATE)
            ?.getStringSet(PENDING_KEY, emptySet())?.toMutableSet()
            ?: mutableSetOf()

    private fun savePendingDeletes(names: Set<String>) {
        appContext?.getSharedPreferences(PENDING_PREFS, Context.MODE_PRIVATE)
            ?.edit()?.putStringSet(PENDING_KEY, names)?.apply()
    }

    /** Cold-start sweep: delete profiles queued last process, before any
     * profile is loaded into memory (deleteProfile throws once loaded). */
    private fun processPendingDeletes() {
        if (!supported()) return
        val pending = pendingDeletes()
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
        savePendingDeletes(remaining)
    }

    private fun cancelPendingDelete(accountId: String) {
        val pending = pendingDeletes()
        if (pending.remove(profileName(accountId))) savePendingDeletes(pending)
    }

    private fun handle(call: MethodCall, result: MethodChannel.Result) {
        when (call.method) {
            "multiProfileSupported" -> result.success(supported())
            "goBack", "goForward", "reload" -> {
                val view = active
                if (view == null || view.accountId != call.argument<String>("accountId")) {
                    result.error("NO_ACTIVE_VIEW", "no active dashboard for account", null)
                } else {
                    when (call.method) {
                        "goBack" -> if (view.webView.canGoBack()) view.webView.goBack()
                        "goForward" -> if (view.webView.canGoForward()) view.webView.goForward()
                        else -> view.webView.reload()
                    }
                    result.success(null)
                }
            }
            "loadUrl" -> {
                val url = call.argument<String>("url")
                if (url.isNullOrBlank() || !url.startsWith("https://")) {
                    result.error("BAD_ARGS", "https url required", null)
                } else if (active?.accountId != call.argument<String>("accountId")) {
                    result.error("NO_ACTIVE_VIEW", "no active dashboard for account", null)
                } else { active?.webView?.loadUrl(url); result.success(null) }
            }
            "importCookies" -> importCookies(call, result)
            "deleteProfile" -> {
                if (!supported()) return unsupported(result)
                val id = call.argument<String>("accountId")?.takeIf { it.isNotBlank() }
                    ?: return result.error("BAD_ARGS", "accountId required", null)
                if (active?.accountId == id) {
                    return result.error("PROFILE_IN_USE", "close dashboard first", null)
                }
                val store = ProfileStore.getInstance()
                if (store.getProfile(profileName(id)) == null) {
                    // Never opened / already deleted: nothing to wipe.
                    result.success(true)
                    return
                }
                try {
                    result.success(store.deleteProfile(profileName(id)))
                } catch (e: IllegalStateException) {
                    // Profile already loaded this process: AndroidX refuses
                    // in-process deletion. Queue it for the cold-start
                    // sweep; the account record may still be deleted, and
                    // the profile is unreachable in the meantime (no UI
                    // entry, re-creating the id cancels the queue entry
                    // only via explicit login/import paths below).
                    savePendingDeletes(pendingDeletes() + profileName(id))
                    result.success(true)
                }
            }
            "clearAccountData" -> {
                if (!supported()) return unsupported(result)
                val id = call.argument<String>("accountId")?.takeIf { it.isNotBlank() }
                    ?: return result.error("BAD_ARGS", "accountId required", null)
                val profile = ProfileStore.getInstance().getProfile(profileName(id))
                if (profile == null) { result.success(true); return }
                if (active?.accountId == id) {
                    // Stop the live page first so it cannot write cookies
                    // back after the wipe.
                    active?.webView?.stopLoading()
                    active?.webView?.loadUrl("about:blank")
                    active?.webView?.clearCache(true)
                    active?.webView?.clearHistory()
                }
                profile.webStorage.deleteAllData()
                profile.cookieManager.removeAllCookies {
                    profile.cookieManager.flush()
                    result.success(true)
                }
            }
            "clearCache" -> {
                if (!supported()) return unsupported(result)
                val ids = call.argument<List<String>>("accountIds") ?: emptyList()
                val store = ProfileStore.getInstance()
                for (id in ids) {
                    if (store.getProfile(profileName(id)) == null) continue
                    if (active?.accountId == id) {
                        active?.webView?.clearCache(true)
                    } else {
                        // clearCache is an instance method; a throwaway
                        // WebView bound to the profile clears its cache
                        // without touching cookies/storage.
                        val tmp = WebView(appContext ?: continue)
                        try {
                            WebViewCompat.setProfile(tmp, profileName(id))
                            tmp.clearCache(true)
                        } finally {
                            tmp.destroy()
                        }
                    }
                }
                result.success(true)
            }
            else -> result.notImplemented()
        }
    }

    private fun unsupported(result: MethodChannel.Result) =
        result.error("MULTI_PROFILE_UNSUPPORTED",
            "device WebView lacks multi-profile; refusing shared profile", null)

    private fun importCookies(call: MethodCall, result: MethodChannel.Result) {
        if (!supported()) return unsupported(result)
        val id = call.argument<String>("accountId")?.takeIf { it.isNotBlank() }
            ?: return result.error("BAD_ARGS", "accountId required", null)
        val cookies = call.argument<List<Map<String, Any?>>>("cookies") ?: emptyList()
        cancelPendingDelete(id)
        val profile = ProfileStore.getInstance().getOrCreateProfile(profileName(id))
        val cm = profile.cookieManager
        cm.setAcceptCookie(true)
        var written = 0
        for (c in cookies) {
            val name = c["name"] as? String ?: continue
            val value = c["value"] as? String ?: continue
            val domain = (c["domain"] as? String)?.trim()?.lowercase()?.trimStart('.') ?: continue
            // Domain binding: Cloudflare dashboard cookies only.
            if (domain != "cloudflare.com" && !domain.endsWith(".cloudflare.com")) continue
            val path = c["path"] as? String ?: "/"
            if (name.any { it in ";=\r\n " } || value.any { it in ";\r\n " } ||
                path.any { it in ";\r\n " }) continue
            val sb = StringBuilder("$name=$value; Domain=$domain; Path=$path")
            // Dashboard cookies are https-only; never import a cleartext one.
            sb.append("; Secure")
            if (c["httpOnly"] == true) sb.append("; HttpOnly")
            (c["expiresAt"] as? Number)?.let { sb.append("; Expires=").append(httpDate(it.toLong())) }
            cm.setCookie("https://$domain/", sb.toString())
            written++
        }
        cm.flush()
        if (written == 0) {
            result.error("NO_COOKIES_IMPORTED",
                "no cookie matched *.cloudflare.com; nothing imported", null)
        } else {
            result.success(true)
        }
    }

    private fun httpDate(epochMs: Long): String {
        val fmt = java.text.SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss 'GMT'", java.util.Locale.US)
        fmt.timeZone = java.util.TimeZone.getTimeZone("GMT")
        return fmt.format(java.util.Date(epochMs))
    }

    private fun emit(method: String, args: Map<String, Any?>) {
        channel?.invokeMethod(method, args)
    }

    class Factory : PlatformViewFactory(StandardMessageCodec.INSTANCE) {
        override fun create(context: Context, viewId: Int, args: Any?): PlatformView {
            val params = (args as? Map<*, *>) ?: emptyMap<Any, Any>()
            val accountId = params["accountId"] as? String ?: ""
            val url = params["url"] as? String ?: "https://dash.cloudflare.com/"
            val ua = params["userAgent"] as? String ?: ""
            return CfPlatformView(context, accountId, url, ua)
        }
    }

    class CfPlatformView(
        context: Context,
        val accountId: String,
        url: String,
        userAgent: String,
    ) : PlatformView {
        val webView: WebView = WebView(context)

        init {
            if (!supported() || accountId.isBlank()) {
                // Fail closed: blank view, explicit error to Dart, no load.
                emit("onLoginState", mapOf("accountId" to accountId, "state" to "unknown"))
            } else {
                cancelPendingDelete(accountId)
                ProfileStore.getInstance().getOrCreateProfile(profileName(accountId))
                WebViewCompat.setProfile(webView, profileName(accountId))
                webView.settings.javaScriptEnabled = true
                webView.settings.domStorageEnabled = true
                webView.settings.databaseEnabled = true
                webView.settings.allowFileAccess = false
                webView.settings.allowContentAccess = false
                webView.settings.mixedContentMode =
                    android.webkit.WebSettings.MIXED_CONTENT_NEVER_ALLOW
                if (android.os.Build.VERSION.SDK_INT >= 26) {
                    webView.settings.safeBrowsingEnabled = true
                }
                if (userAgent.isNotBlank()) webView.settings.userAgentString = userAgent
                ProfileStore.getInstance().getProfile(profileName(accountId))
                    ?.cookieManager?.setAcceptThirdPartyCookies(webView, false)
                webView.webViewClient = object : WebViewClient() {
                    override fun onPageStarted(v: WebView, u: String?, f: Bitmap?) = reportUrl(u)
                    override fun onPageFinished(v: WebView, u: String?) {
                        reportUrl(u); reportLogin(u)
                    }
                    override fun shouldOverrideUrlLoading(v: WebView, r: WebResourceRequest): Boolean {
                        // Keep dashboard navigation in-view; block non-https.
                        return r.url.scheme != "https"
                    }
                }
                webView.webChromeClient = object : WebChromeClient() {
                    override fun onProgressChanged(v: WebView, p: Int) =
                        emit("onProgress", mapOf("accountId" to accountId, "progress" to p / 100.0))
                    override fun onReceivedTitle(v: WebView, t: String?) =
                        emit("onTitleChanged", mapOf("accountId" to accountId, "title" to (t ?: "")))
                }
                active = this
                webView.loadUrl(url)
            }
        }

        private fun reportUrl(u: String?) {
            emit("onUrlChanged", mapOf(
                "accountId" to accountId,
                "url" to (u ?: webView.url ?: ""),
                "canGoBack" to webView.canGoBack(),
                "canGoForward" to webView.canGoForward()))
        }

        private fun reportLogin(u: String?) {
            // Honest detection, scoped to the dashboard host: login path
            // => needs re-login; other dashboard paths => unknown (never
            // fake verified loggedIn from URL alone); off-host pages
            // (SSO etc.) emit nothing.
            val uri = try { android.net.Uri.parse(u ?: return) } catch (e: Exception) { return }
            if (uri.host != "dash.cloudflare.com") return
            val state = if (uri.path?.startsWith("/login") == true) "expired" else "unknown"
            emit("onLoginState", mapOf("accountId" to accountId, "state" to state))
        }

        override fun getView(): View = webView

        override fun dispose() {
            if (active === this) active = null
            webView.stopLoading()
            webView.webViewClient = WebViewClient()
            webView.destroy()
        }
    }
}
