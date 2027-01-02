package io.github.cfmulti.cf_multi.ui.template

import android.annotation.SuppressLint
import android.content.Context
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient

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
 *  - downloads blocked; long-press selection callouts left to host
 *
 * The HTML fed here must come from [TemplateSanitizer.render] (or
 * [TemplateManager.renderEnabled] / preview), never raw template source.
 */
object TemplateWebViewFactory {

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
        s.safeBrowsingEnabled = true
        webView.setDownloadListener { _, _, _, _, _ -> /* blocked */ }
        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(
                view: WebView,
                request: WebResourceRequest,
            ): Boolean = true // block ALL navigation, incl. https links

            @Deprecated("legacy overload")
            override fun shouldOverrideUrlLoading(view: WebView, url: String): Boolean = true
        }
        return webView
    }

    /**
     * Load sanitized HTML with a null base URL so relative references have
     * nothing to resolve against. History is cleared so back-navigation
     * cannot resurrect a previous template.
     */
    fun load(webView: WebView, rendered: RenderedTemplate) {
        webView.clearHistory()
        webView.loadDataWithBaseURL(null, rendered.html, "text/html", "utf-8", null)
    }
}
