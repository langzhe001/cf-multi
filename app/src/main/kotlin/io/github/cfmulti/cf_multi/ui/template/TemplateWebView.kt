package io.github.cfmulti.cf_multi.ui.template

import android.annotation.SuppressLint
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import java.io.ByteArrayInputStream
import java.util.WeakHashMap

/**
 * Isolated renderer for sanitized templates. This WebView is a leaf:
 * it holds no account session, no cookies jar shared with the dashboard
 * profiles, no JS bridge, and cannot navigate anywhere.
 *
 * Hard settings (do not relax without updating docs/template-system.md):
 *  - JavaScript OFF (templates are pure HTML+CSS by contract)
 *  - file access / content access / file-URL access OFF
 *  - DOM storage OFF, database OFF, geolocation OFF, media autoplay OFF
 *  - no addJavascriptInterface, ever
 *  - every navigation request blocked (links are decoration)
 *  - every subresource request blocked in shouldInterceptRequest,
 *    except inline `data:image/(png|jpeg|gif|webp);base64,…` (the only
 *    image form the sanitizer emits; it never touches the network).
 *    Everything else — http(s), file, content, blob, data:text/html,
 *    SVG data URIs — gets an empty 403 response.
 *  - downloads blocked; long-press selection callouts left to host
 *
 * The HTML fed here must come from [TemplateSanitizer.render] (or
 * [TemplateManager.renderEnabled] / preview), never raw template source.
 *
 * Watchdog: [load] with callbacks arms a timeout (default
 * [LOAD_TIMEOUT_MS]). Exactly one of onFinished / onFailure fires per
 * load: onPageFinished wins, a main-frame load error, a renderer
 * process death (API 26+), or the timeout reports failure with a
 * redacted reason constant ([FAIL_TIMEOUT] / [FAIL_LOAD_ERROR] /
 * [FAIL_RENDERER_GONE]) — never a URL or error description. Hosts use
 * onFailure to fall back to the built-in dashboard so a broken custom
 * template can never blank the page.
 */
object TemplateWebViewFactory {

    /** Default watchdog budget for one template load. */
    const val LOAD_TIMEOUT_MS = 3_000L

    const val FAIL_TIMEOUT = "timeout"
    const val FAIL_LOAD_ERROR = "load-error"
    const val FAIL_RENDERER_GONE = "renderer-gone"

    /** Per-WebView watchdog state; callbacks are one-shot per load. */
    internal class Watchdog {
        var generation: Int = 0
        var settled: Boolean = true
        var onFinished: (() -> Unit)? = null
        var onFailure: ((String) -> Unit)? = null
        var timeout: Runnable? = null

        fun settleFinished() {
            if (settled) return
            settled = true
            cancelTimeout()
            val cb = onFinished
            onFinished = null
            onFailure = null
            cb?.invoke()
        }

        fun settleFailure(reason: String) {
            if (settled) return
            settled = true
            cancelTimeout()
            val cb = onFailure
            onFinished = null
            onFailure = null
            cb?.invoke(reason)
        }

        fun cancelTimeout() {
            timeout?.let { mainHandler.removeCallbacks(it) }
            timeout = null
        }

        fun disarm() {
            generation++
            settled = true
            cancelTimeout()
            onFinished = null
            onFailure = null
        }
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val watchdogs = WeakHashMap<WebView, Watchdog>()

    private fun watchdogFor(webView: WebView): Watchdog =
        synchronized(watchdogs) {
            watchdogs.getOrPut(webView) { Watchdog() }
        }

    @SuppressLint("SetJavaScriptEnabled")
    fun create(context: Context): WebView {
        val webView = WebView(context)
        val s: WebSettings = webView.settings
        s.javaScriptEnabled = false
        s.allowFileAccess = false
        s.allowContentAccess = false
        @Suppress("DEPRECATION")
        s.allowFileAccessFromFileURLs = false
        @Suppress("DEPRECATION")
        s.allowUniversalAccessFromFileURLs = false
        s.domStorageEnabled = false
        s.databaseEnabled = false
        s.setGeolocationEnabled(false)
        s.mediaPlaybackRequiresUserGesture = true
        s.javaScriptCanOpenWindowsAutomatically = false
        s.setSupportMultipleWindows(false)
        s.loadsImagesAutomatically = true // data: images only (CSP + sanitizer)
        s.blockNetworkImage = true // belt & braces: no remote img loads
        s.blockNetworkLoads = true // no subresource network at all
        s.cacheMode = WebSettings.LOAD_NO_CACHE
        s.saveFormData = false
        s.savePassword = false
        if (Build.VERSION.SDK_INT >= 26) {
            s.safeBrowsingEnabled = true
        }
        webView.setDownloadListener { _, _, _, _, _ -> /* blocked */ }
        val watchdog = watchdogFor(webView)
        webView.webViewClient =
            if (Build.VERSION.SDK_INT >= 26) {
                RendererAwareClient(watchdog)
            } else {
                WatchdogClient(watchdog)
            }
        return webView
    }

    /**
     * Load sanitized HTML with a null base URL so relative references
     * have nothing to resolve against. History is cleared so
     * back-navigation cannot resurrect a previous template.
     */
    fun load(webView: WebView, rendered: RenderedTemplate) {
        load(webView, rendered, LOAD_TIMEOUT_MS, null, null)
    }

    /**
     * Watchdog load: exactly one callback fires (main thread), or
     * neither if [destroy] / a newer load supersedes this one first.
     * A null callback pair still arms the timeout so a hung renderer
     * is stopped instead of spinning forever.
     */
    fun load(
        webView: WebView,
        rendered: RenderedTemplate,
        timeoutMs: Long = LOAD_TIMEOUT_MS,
        onFinished: (() -> Unit)? = null,
        onFailure: ((String) -> Unit)? = null,
    ) {
        val watchdog = watchdogFor(webView)
        watchdog.disarm()
        val generation = watchdog.generation
        watchdog.settled = false
        watchdog.onFinished = onFinished
        watchdog.onFailure = onFailure
        val timeout = Runnable {
            if (watchdog.generation != generation || watchdog.settled) {
                return@Runnable
            }
            // Stop the hung load before reporting so the fallback UI
            // is not painted over by a late-finishing template.
            try {
                webView.stopLoading()
            } catch (e: Exception) {
                // Renderer already gone; failure still reported below.
            }
            watchdog.settleFailure(FAIL_TIMEOUT)
        }
        watchdog.timeout = timeout
        mainHandler.postDelayed(timeout, timeoutMs.coerceAtLeast(1L))
        webView.clearHistory()
        webView.loadDataWithBaseURL(null, rendered.html, "text/html", "utf-8", null)
    }

    /**
     * Full teardown: disarm the watchdog (no callback fires), detach
     * from the parent, stop and destroy the WebView. Safe to call
     * twice and after a renderer-process death.
     */
    fun destroy(webView: WebView) {
        synchronized(watchdogs) { watchdogs.remove(webView) }
            ?.disarm()
        try {
            webView.stopLoading()
        } catch (e: Exception) {
            // Renderer gone; destroy below still releases the view.
        }
        (webView.parent as? android.view.ViewGroup)?.removeView(webView)
        webView.webViewClient = WebViewClient()
        try {
            webView.destroy()
        } catch (e: Exception) {
            // Already destroyed (e.g. after renderer death).
        }
    }

    /** Inline raster data images are the only subresource allowed. */
    internal fun isAllowedDataImage(url: String?): Boolean {
        if (url == null) return false
        val lower = url.lowercase()
        return ALLOWED_DATA_IMAGE_PREFIXES.any { lower.startsWith(it) }
    }

    private val ALLOWED_DATA_IMAGE_PREFIXES = listOf(
        "data:image/png;base64,",
        "data:image/jpeg;base64,",
        "data:image/gif;base64,",
        "data:image/webp;base64,",
    )

    private fun blockedResponse(): WebResourceResponse =
        WebResourceResponse(
            "text/plain", "utf-8", 403, "Blocked",
            emptyMap(), ByteArrayInputStream(ByteArray(0)),
        )

    private open class WatchdogClient(
        private val watchdog: Watchdog,
    ) : WebViewClient() {

        override fun shouldOverrideUrlLoading(
            view: WebView,
            request: WebResourceRequest,
        ): Boolean = true // block ALL navigation, incl. https links

        @Deprecated("legacy overload")
        override fun shouldOverrideUrlLoading(
            view: WebView,
            url: String,
        ): Boolean = true

        override fun shouldInterceptRequest(
            view: WebView,
            request: WebResourceRequest,
        ): WebResourceResponse? =
            if (isAllowedDataImage(request.url?.toString())) {
                null // inline bytes, no network; let the renderer decode
            } else {
                blockedResponse()
            }

        @Deprecated("legacy overload")
        override fun shouldInterceptRequest(
            view: WebView,
            url: String,
        ): WebResourceResponse? =
            if (isAllowedDataImage(url)) null else blockedResponse()

        override fun onPageFinished(view: WebView, url: String?) {
            watchdog.settleFinished()
        }

        override fun onReceivedError(
            view: WebView,
            request: WebResourceRequest,
            error: WebResourceError,
        ) {
            // Subresource errors are expected (everything is blocked);
            // only a main-frame failure means the template itself
            // did not render. The URL/description are never surfaced.
            if (request.isForMainFrame) {
                watchdog.settleFailure(FAIL_LOAD_ERROR)
            }
        }

        @Deprecated("legacy overload")
        override fun onReceivedError(
            view: WebView,
            errorCode: Int,
            description: String?,
            failingUrl: String?,
        ) {
            watchdog.settleFailure(FAIL_LOAD_ERROR)
        }

        override fun onReceivedHttpError(
            view: WebView,
            request: WebResourceRequest,
            errorResponse: WebResourceResponse,
        ) {
            if (request.isForMainFrame) {
                watchdog.settleFailure(FAIL_LOAD_ERROR)
            }
        }
    }

    /**
     * API 26+ client: also reports renderer-process death. Kept in a
     * separate class so API 23-25 never loads [RenderProcessGoneDetail]
     * (minSdk is 23); instantiated only behind the SDK_INT check.
     */
    private class RendererAwareClient(
        private val wd: Watchdog,
    ) : WatchdogClient(wd) {

        override fun onRenderProcessGone(
            view: WebView,
            detail: RenderProcessGoneDetail,
        ): Boolean {
            wd.settleFailure(FAIL_RENDERER_GONE)
            return true // handled: host falls back, app must not crash
        }
    }
}
