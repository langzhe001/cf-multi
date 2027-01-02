package io.github.cfmulti.cf_multi.web

import android.content.ComponentCallbacks2
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.View
import android.webkit.WebView
import android.widget.FrameLayout
import io.github.cfmulti.cf_multi.core.Account
import io.github.cfmulti.cf_multi.core.LoginState
import io.github.cfmulti.cf_multi.core.OpenMode

/**
 * Resident per-account dashboard WebViews (change-plan items 1+2).
 *
 * Up to [capProvider] account pages stay alive in [host] (settings
 * `CfSettings.webViewPoolCap`, clamped 2..8). Switching accounts only
 * flips visibility + WebView.onPause/onResume: a resident page is
 * never destroyed and never reloaded, so scroll position, SPA state
 * and in-flight work survive the switch. Beyond the cap the
 * least-recently-used entry is recycled (its last URL is persisted
 * through [onPersistLastUrl] first, then the view is destroyed; the
 * account's isolated profile/session is untouched).
 *
 * Deliberate non-goals / invariants:
 * - `WebView.pauseTimers()` is NEVER called: it is process-global and
 *   would freeze every resident page (and any other WebView).
 * - Callbacks from a non-current entry update that entry's snapshot
 *   only; they never touch the visible UI. Login-state probes are the
 *   one exception: they are forwarded to the store for any entry
 *   (persistence, not UI), otherwise a background page finishing a
 *   load would lose its probe result until the next navigation.
 *   Third-party-login dialogs fire for the current entry only.
 * - [detach] (leaving the dashboard) pauses the current page and
 *   keeps the whole pool; [destroy] tears everything down.
 * - [removeAccount] must be called before deleting an account or
 *   clearing its profile data, so no live view can write cookies back
 *   into a profile that is being wiped (ProfileWebView's single
 *   "active" registry cannot park every pooled view).
 * - [markDirty] (e.g. Cookie import changed the session underneath)
 *   rebuilds the page on the next switch to it, keeping its last URL.
 *
 * All methods must be called on the main thread (WebView requirement).
 * [factory] / [destroyer] are seams for Robolectric tests; production
 * uses [ProfileWebView.create] / [ProfileWebView.destroy], which fail
 * closed (null) without MULTI_PROFILE.
 */
class WebViewPool(
    private val context: Context,
    private val host: FrameLayout,
    private val capProvider: () -> Int,
    private val factory: (
        accountId: String,
        initialUrl: String,
        callbacks: ProfileWebView.Callbacks,
    ) -> WebView?,
    private val destroyer: (WebView?) -> Unit = { ProfileWebView.destroy(it) },
    /** Persist an account's last URL (debounced, and on recycle). */
    private val onPersistLastUrl: (accountId: String, url: String) -> Unit =
        { _, _ -> },
    /** Current entry's snapshot changed: refresh header/address/nav. */
    private val onCurrentChanged: (Entry) -> Unit = {},
    /** Login probe result for any resident entry: persist it. */
    private val onLoginState: (accountId: String, state: LoginState) -> Unit =
        { _, _ -> },
    /** IdP login intercepted on the current entry: show guidance. */
    private val onThirdPartyLogin: (accountId: String, provider: String) -> Unit =
        { _, _ -> },
    /**
     * Sensitive-path navigation intercepted on the current entry:
     * show the second-confirmation dialog. [proceed] loads the URL
     * in that entry's WebView and must be invoked at most once, only
     * after the user confirms (and the one-shot token is granted).
     */
    private val onSensitiveNavigation: (
        accountId: String,
        url: String,
        pattern: String,
        proceed: () -> Unit,
    ) -> Unit = { _, _, _, _ -> },
    /** A dirty entry was rebuilt on switch: surface the toast copy. */
    private val onDirtyRebuilt: (accountId: String) -> Unit = {},
    private val extraAllowedHosts: Set<String> = emptySet(),
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val animatorScale: () -> Float = {
        try {
            Settings.Global.getFloat(
                context.contentResolver,
                Settings.Global.ANIMATOR_DURATION_SCALE, 1f,
            )
        } catch (e: Exception) {
            1f
        }
    },
) {

    /** One resident account page plus its UI snapshot. */
    class Entry internal constructor(
        val accountId: String,
        val webView: WebView,
        initialUrl: String,
        nowMillis: Long,
    ) {
        var currentUrl: String = initialUrl
        var title: String = ""
        var canGoBack: Boolean = false
        var canGoForward: Boolean = false

        /** Load progress 0.0..1.0 (1.0 = done, bar hidden). */
        var progress: Double = 1.0
        var lastUsedMillis: Long = nowMillis

        /** IdP guidance already shown for this resident page. */
        var idpShown: Boolean = false

        /** User left for the system browser; hint on host resume. */
        var pendingCookieImportHint: Boolean = false

        /** Session changed underneath: rebuild on next switch. */
        var dirty: Boolean = false

        internal var lastPersistedUrl: String? = null
        internal var persistRunnable: Runnable? = null
    }

    // Access-ordered by hand: switch re-inserts at the tail, so the
    // head is always the least recently used entry.
    private val entries = LinkedHashMap<String, Entry>()
    private val handler = Handler(Looper.getMainLooper())

    var currentId: String? = null
        private set

    private var detached: Boolean = false

    val size: Int get() = entries.size

    fun isResident(accountId: String): Boolean = entries.containsKey(accountId)

    fun residentIds(): Set<String> = entries.keys.toSet()

    fun entry(accountId: String): Entry? = entries[accountId]

    fun currentEntry(): Entry? = currentId?.let { entries[it] }

    private fun cap(): Int = capProvider().coerceIn(MIN_CAP, MAX_CAP)

    private val callbacks = object : ProfileWebView.Callbacks {
        override fun onUrlChanged(
            accountId: String,
            url: String,
            canGoBack: Boolean,
            canGoForward: Boolean,
        ) {
            val entry = entries[accountId] ?: return
            entry.currentUrl = url
            entry.canGoBack = canGoBack
            entry.canGoForward = canGoForward
            schedulePersistLastUrl(entry)
            if (accountId == currentId) onCurrentChanged(entry)
        }

        override fun onTitleChanged(accountId: String, title: String) {
            val entry = entries[accountId] ?: return
            entry.title = title
            if (accountId == currentId) onCurrentChanged(entry)
        }

        override fun onProgress(accountId: String, progress: Double) {
            if (!progress.isFinite()) return
            val entry = entries[accountId] ?: return
            entry.progress = progress.coerceIn(0.0, 1.0)
            if (accountId == currentId) onCurrentChanged(entry)
        }

        override fun onLoginState(accountId: String, state: LoginState) {
            // Persistence, not UI: forward for resident entries even
            // when backgrounded. Late callbacks for a removed entry
            // are dropped.
            if (!entries.containsKey(accountId)) return
            this@WebViewPool.onLoginState(accountId, state)
        }

        override fun onThirdPartyLogin(accountId: String, provider: String) {
            // A dialog for a background account would be wrong; the
            // navigation was already blocked by ProfileWebView.
            if (accountId != currentId) return
            this@WebViewPool.onThirdPartyLogin(accountId, provider)
        }

        override fun onSensitiveNavigation(
            accountId: String,
            url: String,
            pattern: String,
            proceed: () -> Unit,
        ) {
            // Same rule as IdP: only the visible account may prompt.
            // A background entry's sensitive navigation stays blocked
            // (proceed dropped); switching to it does not resurrect
            // the request, the user navigates again in the open.
            if (accountId != currentId) return
            this@WebViewPool.onSensitiveNavigation(
                accountId, url, pattern, proceed)
        }
    }

    /**
     * Make [accountId]'s page the visible one, creating it at
     * [initialUrl] only when it is not resident (or is dirty, in which
     * case it is rebuilt at its kept last URL). A resident clean page
     * is shown as-is: no destroy, no loadUrl. Returns null when the
     * factory fails closed (MULTI_PROFILE unsupported) — the caller
     * shows the honest unsupported UI; other entries stay resident.
     */
    fun obtain(accountId: String, initialUrl: String): Entry? {
        val existing = entries[accountId]
        if (existing != null && !existing.dirty) {
            touch(existing)
            show(existing, animate = accountId != currentId)
            return existing
        }
        var startUrl = initialUrl
        var rebuiltDirty = false
        if (existing != null) {
            // Dirty rebuild keeps the page the user was on (falling
            // back to the resolved open URL when that page must not
            // be restored, e.g. a login page).
            startUrl = existing.currentUrl
                .takeIf { isStorableLastUrl(it, extraAllowedHosts) }
                ?: initialUrl
            removeEntry(existing, persistLastUrl = false)
            rebuiltDirty = true
        }
        val webView = factory(accountId, startUrl, callbacks) ?: run {
            // Fail closed: nothing becomes current, previous page
            // (if any) stays paused/gone rather than half-shown.
            currentId = null
            entries.values.forEach {
                it.webView.visibility = View.GONE
                it.webView.onPause()
            }
            return null
        }
        val entry = Entry(accountId, webView, startUrl, clock())
        entries[accountId] = entry
        webView.visibility = View.GONE
        host.addView(
            webView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ),
        )
        show(entry, animate = true)
        evictBeyondCap()
        if (rebuiltDirty) onDirtyRebuilt(accountId)
        return entry
    }

    /** Visibility + pause/resume flip; the only switch mechanics. */
    private fun show(entry: Entry, animate: Boolean) {
        val previousId = currentId
        currentId = entry.accountId
        detached = false
        for (other in entries.values) {
            if (other === entry) continue
            if (other.webView.visibility != View.GONE) {
                other.webView.visibility = View.GONE
            }
            other.webView.onPause()
        }
        entry.webView.visibility = View.VISIBLE
        entry.webView.onResume()
        if (animate && previousId != entry.accountId) animateIn(entry.webView)
        onCurrentChanged(entry)
    }

    private fun animateIn(view: WebView) {
        val scale = animatorScale()
        view.animate().cancel()
        if (!scale.isFinite() || scale <= 0f) {
            view.alpha = 1f
            view.translationX = 0f
            return
        }
        val shift = 16f * view.resources.displayMetrics.density
        view.alpha = 0f
        view.translationX = shift
        view.animate()
            .alpha(1f)
            .translationX(0f)
            .setDuration((SWITCH_ANIMATION_MS * scale).toLong())
            .start()
    }

    private fun touch(entry: Entry) {
        entry.lastUsedMillis = clock()
        // Re-insert at the tail: head stays least-recently-used.
        entries.remove(entry.accountId)
        entries[entry.accountId] = entry
    }

    /** Re-apply the (possibly just lowered) cap from settings. */
    fun refreshCap() = evictBeyondCap()

    private fun evictBeyondCap() {
        val cap = cap()
        while (entries.size > cap) {
            val victim = entries.values.firstOrNull {
                it.accountId != currentId
            } ?: return
            removeEntry(victim, persistLastUrl = true)
        }
    }

    /**
     * Memory pressure: shed resident pages, current page last.
     * UI-hidden / background / critical: keep only the current page.
     * Running-low: keep at most half the cap. The current page is
     * never recycled here — the user is looking at it (or returns to
     * it); its last URL is flushed instead.
     */
    fun onTrimMemory(level: Int) {
        val target = when {
            level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN ||
                level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL -> 1
            level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW ->
                maxOf(1, cap() / 2)
            else -> return
        }
        currentEntry()?.let { flushPersistLastUrl(it) }
        while (entries.size > target) {
            val victim = entries.values.firstOrNull {
                it.accountId != currentId
            } ?: return
            removeEntry(victim, persistLastUrl = true)
        }
    }

    /**
     * Leaving the dashboard: pause the current page, keep the pool
     * resident for an instant, reload-free return. Flushes the
     * pending last-URL write so a process kill still restores well.
     */
    fun detach() {
        if (detached) return
        detached = true
        entries.values.forEach { flushPersistLastUrl(it) }
        currentEntry()?.webView?.onPause()
    }

    /** Returning to the dashboard after [detach]. */
    fun attach() {
        if (!detached) return
        detached = false
        currentEntry()?.let {
            it.webView.visibility = View.VISIBLE
            it.webView.onResume()
            onCurrentChanged(it)
        }
    }

    /**
     * The host view tree was rebuilt around the pool (theme switch:
     * the native shell is re-paletted and the dashboard page is
     * detached from the old shell and re-attached to the new one).
     * Resident pages are NOT destroyed, reloaded or re-created; the
     * current page is simply re-asserted visible/resumed after the
     * move (a WebView that left the window may have paused its
     * rendering). When the pool is [detach]ed (dashboard hidden
     * behind another tab) this is a no-op: a hidden dashboard must
     * stay paused, never resumed by a theme switch.
     */
    fun onHostReattached() {
        if (detached) return
        currentEntry()?.let {
            it.webView.visibility = View.VISIBLE
            it.webView.onResume()
            onCurrentChanged(it)
        }
    }

    /**
     * Recolour the backdrop behind every resident page (theme
     * switch) so a loading / letterboxed page does not flash the
     * old theme's surface. Touches no page state: no load, no
     * destroy, no visibility or pause change.
     */
    fun applyBackgroundColor(color: Int) {
        entries.values.forEach { it.webView.setBackgroundColor(color) }
    }

    /**
     * Drop one account's resident page NOW (before account delete or
     * profile clear). No last-URL persist: the record is going away
     * or its session is being wiped. Returns true when a page was
     * resident.
     */
    fun removeAccount(accountId: String): Boolean {
        val entry = entries[accountId] ?: return false
        removeEntry(entry, persistLastUrl = false)
        if (currentId == accountId) currentId = null
        return true
    }

    /**
     * The session under this account changed (Cookie import, clear):
     * rebuild its page on the next switch to it, keeping the last URL.
     * A non-resident account needs nothing — its next page is fresh.
     */
    fun markDirty(accountId: String) {
        entries[accountId]?.dirty = true
    }

    /** Full teardown: destroy every resident page, empty the host. */
    fun destroy() {
        entries.values.toList().forEach {
            removeEntry(it, persistLastUrl = true)
        }
        currentId = null
        detached = false
    }

    private fun removeEntry(entry: Entry, persistLastUrl: Boolean) {
        entry.persistRunnable?.let { handler.removeCallbacks(it) }
        entry.persistRunnable = null
        if (persistLastUrl) flushPersistLastUrl(entry)
        entries.remove(entry.accountId)
        entry.webView.animate().cancel()
        entry.webView.onPause()
        host.removeView(entry.webView)
        destroyer(entry.webView)
    }

    // ---- last-URL persistence (debounced 1s) --------------------------

    private fun schedulePersistLastUrl(entry: Entry) {
        if (!isStorableLastUrl(entry.currentUrl, extraAllowedHosts)) return
        if (entry.currentUrl == entry.lastPersistedUrl) return
        entry.persistRunnable?.let { handler.removeCallbacks(it) }
        val runnable = Runnable {
            entry.persistRunnable = null
            flushPersistLastUrl(entry)
        }
        entry.persistRunnable = runnable
        handler.postDelayed(runnable, LAST_URL_DEBOUNCE_MS)
    }

    private fun flushPersistLastUrl(entry: Entry) {
        entry.persistRunnable?.let { handler.removeCallbacks(it) }
        entry.persistRunnable = null
        val url = entry.currentUrl
        if (!isStorableLastUrl(url, extraAllowedHosts)) return
        if (url == entry.lastPersistedUrl) return
        entry.lastPersistedUrl = url
        try {
            onPersistLastUrl(entry.accountId, url)
        } catch (e: Exception) {
            // Persistence failure must not escape a WebView callback;
            // allow a later navigation/detach to retry.
            entry.lastPersistedUrl = null
        }
    }

    companion object {
        const val MIN_CAP = 2
        const val MAX_CAP = 8
        const val DEFAULT_CAP = 4
        const val SWITCH_ANIMATION_MS = 180L
        const val LAST_URL_DEBOUNCE_MS = 1_000L

        /**
         * A URL may be remembered/restored as an account's last page
         * only when it is an allowlisted dashboard URL and is not a
         * login surface: restoring a login page (or an IdP hop) after
         * the session changed would strand the user, and the login
         * URL itself is never stored.
         */
        fun isStorableLastUrl(
            url: String?,
            extraAllowedHosts: Set<String> = emptySet(),
        ): Boolean {
            if (url.isNullOrBlank()) return false
            if (!WebNavPolicy.isAllowedDashboardUrl(url, extraAllowedHosts)) {
                return false
            }
            if (WebNavPolicy.probeLoginState(url) == LoginState.EXPIRED) {
                return false
            }
            if (WebNavPolicy.thirdPartyLoginProvider(url) != null) {
                return false
            }
            return true
        }

        /**
         * Where a freshly created page for [account] opens, per its
         * open mode: dashboard home, last page, or the custom page.
         * Last/custom URLs are whitelist-checked through
         * [WebNavPolicy]; anything unusable falls back to [homeUrl]
         * (already sanitized by the caller).
         */
        fun resolveOpenUrl(
            account: Account,
            homeUrl: String,
            extraAllowedHosts: Set<String> = emptySet(),
        ): String = when (account.openMode) {
            OpenMode.HOME -> homeUrl
            OpenMode.LAST ->
                account.lastUrl
                    ?.takeIf { isStorableLastUrl(it, extraAllowedHosts) }
                    ?: homeUrl
            OpenMode.CUSTOM ->
                account.customOpenUrl
                    ?.takeIf {
                        WebNavPolicy.isAllowedDashboardUrl(
                            it, extraAllowedHosts)
                    }
                    ?: homeUrl
        }
    }
}
