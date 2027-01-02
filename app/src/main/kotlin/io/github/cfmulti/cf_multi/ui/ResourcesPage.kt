package io.github.cfmulti.cf_multi.ui

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Typeface
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.webkit.WebView
import io.github.cfmulti.cf_multi.R
import io.github.cfmulti.cf_multi.core.Account
import io.github.cfmulti.cf_multi.core.PrefetchPlanner
import io.github.cfmulti.cf_multi.core.QuotaLimits
import io.github.cfmulti.cf_multi.core.QuotaStatus
import io.github.cfmulti.cf_multi.core.ResourceSection
import io.github.cfmulti.cf_multi.core.ResourcesSnapshot
import io.github.cfmulti.cf_multi.core.ResourcesStore
import io.github.cfmulti.cf_multi.core.StoredCredentialKind
import io.github.cfmulti.cf_multi.importing.AccountFetch
import io.github.cfmulti.cf_multi.importing.AccountUsage
import io.github.cfmulti.cf_multi.importing.UsageCachePolicy
import io.github.cfmulti.cf_multi.importing.UsageStore
import io.github.cfmulti.cf_multi.importing.GraphqlHttpClient
import io.github.cfmulti.cf_multi.importing.GraphqlUsageApi
import io.github.cfmulti.cf_multi.importing.ResourcesApi
import io.github.cfmulti.cf_multi.importing.ResourcesHttpClient
import io.github.cfmulti.cf_multi.importing.ResourcesPermissions
import io.github.cfmulti.cf_multi.importing.TokenTemplate
import io.github.cfmulti.cf_multi.importing.UsageSection
import io.github.cfmulti.cf_multi.importing.UsageWindow
import io.github.cfmulti.cf_multi.ui.template.BUILTIN_TEMPLATE_ID
import io.github.cfmulti.cf_multi.ui.template.TemplateCandidate
import io.github.cfmulti.cf_multi.ui.template.TemplateData
import io.github.cfmulti.cf_multi.ui.template.TemplateManager
import io.github.cfmulti.cf_multi.ui.template.TemplateState
import io.github.cfmulti.cf_multi.ui.template.TemplateWebViewFactory
import io.github.cfmulti.cf_multi.ui.template.templateSourceLabel
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.roundToLong

/**
 * 资源与额度 page (v0.7.0 resources rewrite, slice B). Structure per
 * reports/cf-multi-resources2-structure.md with Q1-Q6 defaults
 * (A / both) plus the upgraded quota dashboard:
 * fixed header （切换账号 / 刷新） -> top account card （备注最高权重，
 * email / Account ID tap-copy, unset ID tap-to-fill) -> API Token
 * status row (collapsed by default, expands in place) -> quota
 * dashboard (今日/近7天/近30天 segmented, Workers remaining hero +
 * ring, 24h trend, KV/D1 mini-rings, storage bars, R2 ops with no
 * invented reference, local aggregate chips, explicit no-interface
 * lines) -> Zones DNS accordion -> Workers/KV/D1/R2 independent
 * collapsible sections -> source footer.
 *
 * State rules (structure §9):
 *  - The page holds only the current account id; the [Account] is
 *    live-read via [accountProvider] / [accountsProvider] on every
 *    render and every action, so an Account ID saved elsewhere (or
 *    in the in-page fill dialog via [onSaveCfAccountId]) shows
 *    immediately without a restart — the old snapshot-capture bug.
 *  - One [ScrollView] is built once; same-account renders rebuild
 *    only the body and restore scrollY, and Token/Zones/section
 *    expand-collapse toggles visibility in place without any
 *    rebuild, so same-account operations never jump to the top.
 *    Switching account is a new context and scrolls to the top.
 *  - Per-account state (snapshot, usage, expanded zones, Token
 *    expanded, collapsed sections, selected window, status) is
 *    remembered in a map keyed by account id.
 *  - Quota honesty: percentages/remaining only where the period
 *    aligns with a verified free limit (today vs daily, storage
 *    stock vs stock, both labelled 参考对照 where the usage window
 *    is a rolling/UTC-date approximation); 7d/30d show used + 日均
 *    and explicitly no percent/remaining; R2 operations and
 *    Pages/D1-storage GraphQL stay explicit no-reference /
 *    no-interface lines. Per-section errors stay isolated red rows.
 *
 * Token handling is unchanged: default NOT saved (one-shot, memory
 * only), opt-in encrypted save to tokens.v1, Global API Key never
 * saved, masked tail-4 status only, delete restores one-shot.
 * Pull success auto-collapses the Token section; failure keeps it
 * expanded with the error in the status line.
 *
 * Declutter + auto-refresh (v0.7.2 slice B): entering the page (or
 * switching account) auto-refreshes with the saved Token when the
 * snapshot is missing/>10min old or usage is missing/>10min old,
 * keeping old data visible under a small 刷新中… + relative-age
 * indicator, in-flight deduped; long explanatory copy lives in
 * per-section collapsed 详情 expands, default surface is numbers +
 * status + short labels (Token security copy unchanged, in its
 * expanded area).
 */
class ResourcesPage(
    private val activity: Activity,
    private val account: Account,
    private val store: ResourcesStore,
    private val paletteProvider: () -> CfTheme.Palette,
    private val api: ResourcesApi = ResourcesApi(ResourcesHttpClient),
    private val usageApi: GraphqlUsageApi = GraphqlUsageApi(GraphqlHttpClient),
    /** Persisted usage cache (usage.v1); null = memory-only usage
     *  (tests). Production passes the encrypted store so prefetched
     *  usage renders on entry and refresh results persist. */
    private val usageStore: UsageStore? = null,
    private val onBack: () -> Unit = {},
    /**
     * Open [url] in this account's isolated WebView (host wiring).
     * Used by the one-click read-only Token template button; the
     * created token is copied back manually, never scraped.
     */
    private val onCreateToken: (Account, String) -> Unit = { _, _ -> },
    /** All accounts for the in-page switch sheet; live-read. */
    private val accountsProvider: () -> List<Account> = { listOf(account) },
    /** Live-read one account by id (fresh record, never a snapshot). */
    private val accountProvider: (String) -> Account? = {
        if (it == account.id) account else null
    },
    /**
     * Persist a Cloudflare Account ID edit from the account card:
     * (local account id, new CF account id or null to clear). The
     * host writes through its store; this page then live-re-reads
     * via [accountProvider] and re-renders immediately.
     */
    private val onSaveCfAccountId: (String, String?) -> Unit = { _, _ -> },
    /**
     * Custom interface template host (docs/template-system.md).
     * Null (default) = built-in quota dashboard only, exactly the
     * pre-template page. When a custom template is enabled, its
     * isolated card renders above the dashboard; the built-in
     * dashboard is always present below it, and any template render
     * failure/timeout falls back to that dashboard with a status
     * note — never a blank page.
     */
    private val templateManager: TemplateManager? = null,
) : FrameLayout(activity) {

    /** Everything remembered per account across switches. */
    private class AccountState {
        var snapshot: ResourcesSnapshot? = null
        var snapshotLoadStarted: Boolean = false
        /** GraphQL usage: loaded from usage.v1 cache on entry,
         *  replaced by refresh results (degraded results never
         *  overwrite a good cache, in memory or on disk). */
        var usage: AccountUsage? = null
        var loading: Boolean = false
        var statusLine: String? = null
        val expandedZones = mutableSetOf<String>()
        var tokenExpanded: Boolean = false
        /** Masked tail-4 of the saved token; null = none saved. */
        var tokenTail4: String? = null
        var tokenStateLoaded: Boolean = false
        var tokenOptIn: Boolean = false
        /** Pasted-token draft kept only while a pull is in flight /
         *  after a failed pull so retry needs no re-paste. Memory
         *  only, cleared on success; never persisted by itself. */
        var tokenDraft: String = ""
        val collapsedSections = mutableSetOf<String>()
        /** Per-section 详情 expand state (declutter); collapsed by
         *  default, remembered per account across renders/switches. */
        val expandedDetails = mutableSetOf<String>()
        var window: UsageWindow = UsageWindow.TODAY
    }

    private val palette: CfTheme.Palette get() = paletteProvider()
    private val executor = Executors.newSingleThreadExecutor()
    private var currentId: String = account.id
    private val states = mutableMapOf<String, AccountState>()
    /** Last live-read record per id; fallback if a provider drops it. */
    private val lastKnown = mutableMapOf(account.id to account)

    // Shell built once: header holder + the single ScrollView/body.
    private val headerHolder = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
    }
    private val body = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(0, 0, 0, CfTheme.dp(activity, CfTheme.BOTTOM_BAR_CLEARANCE_DP))
    }
    private val scrollView = ScrollView(activity).apply {
        tag = TAG_SCROLL
        addView(
            body,
            LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )
    }
    /** Dashboard card holder, rebuilt in place on window switch. */
    private var dashboardHolder: LinearLayout? = null

    // Template host state. The enabled-template snapshot is read once
    // per page instance (TemplateStore.load decrypts the KV file, so
    // it must not run on every render); the overlay is recreated on
    // each open, and 使用内置 updates the snapshot in place.
    private var templateStateCache: TemplateState? = null
    private var templateWebView: WebView? = null
    /** Load key (template sha + account + window + data) last loaded. */
    private var templateLoadedKey: String? = null
    /** Load key whose render failed/timed out; not retried until the
     *  account, window, data or template changes. */
    private var templateFailedKey: String? = null
    private var templateNote: String? = null

    private fun stateFor(id: String): AccountState =
        states.getOrPut(id) { AccountState() }

    private val state: AccountState get() = stateFor(currentId)

    /** Live-read the current account record; never a stale snapshot. */
    private fun currentAccount(): Account {
        val fresh = accountProvider(currentId)
            ?: accountsProvider().firstOrNull { it.id == currentId }
        if (fresh != null) lastKnown[currentId] = fresh
        return fresh ?: lastKnown[currentId] ?: account
    }

    init {
        val backdrop = CfWidgets.backdrop(activity, palette)
        addView(
            backdrop,
            LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )
        val column = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        backdrop.addView(
            column,
            LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )
        column.addView(headerHolder)
        column.addView(
            scrollView,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f,
            ),
        )
        loadAccountData(currentId)
        render()
    }

    /** Global-search jump: expand [sectionKey] (workers/kv/d1/r2/
     *  zones) and optionally one zone's DNS accordion, then render.
     *  Unknown keys are ignored (account = page top, no-op). */
    fun expandSection(sectionKey: String, zoneId: String? = null) {
        if (sectionKey in setOf("workers", "kv", "d1", "r2", "zones")) {
            state.collapsedSections.remove(sectionKey)
        }
        if (!zoneId.isNullOrBlank()) state.expandedZones.add(zoneId)
        render()
    }

    fun destroy() {
        executor.shutdownNow()
        templateWebView?.let { TemplateWebViewFactory.destroy(it) }
        templateWebView = null
        templateLoadedKey = null
    }

    /**
     * Test seam (Robolectric): inject fetched usage without a live
     * GraphQL round-trip. Production code never calls this; usage
     * normally arrives only from [refreshWithToken].
     */
    internal fun setUsageForTest(accountId: String, usage: AccountUsage?) {
        stateFor(accountId).usage = usage
        if (accountId == currentId) render()
    }

    // ---- data loading ------------------------------------------------

    /**
     * Encrypted snapshot + saved-token tail read off the UI thread;
     * the page renders immediately and re-renders (scroll preserved)
     * when they land. Only the token tail-4 is kept for the status
     * row — the full token is re-loaded at refresh time.
     */
    private fun loadAccountData(id: String) {
        val st = stateFor(id)
        if (st.snapshotLoadStarted) return
        st.snapshotLoadStarted = true
        executor.execute {
            val loaded = try {
                store.loadSnapshot(id)
            } catch (_: Exception) {
                null
            }
            val tail = try {
                store.loadToken(id)?.takeLast(4)
            } catch (_: Exception) {
                null
            }
            val cachedUsage = try {
                usageStore?.load(id)
            } catch (_: Exception) {
                null
            }
            activity.runOnUiThread {
                if (st.snapshot == null) st.snapshot = loaded
                // Prefetched/cached usage renders immediately with
                // its honest age; auto-refresh then only fires
                // when it is actually stale.
                if (st.usage == null) st.usage = cachedUsage
                if (!st.tokenStateLoaded) {
                    st.tokenTail4 = tail
                    st.tokenStateLoaded = true
                }
                if (id == currentId) {
                    render()
                    maybeAutoRefresh(id)
                }
            }
        }
    }

    /**
     * Auto-refresh on enter (init load landing, or switching to an
     * account): only with a saved Token + CF Account ID, only when
     * the snapshot is missing / older than 10 min or usage is
     * missing / older than 10 min. Old snapshot+usage stay on
     * screen while it runs (small 刷新中… indicator, no empty
     * flash); in-flight dedupe is [AccountState.loading], claimed
     * before the token load so a manual tap cannot double-fire.
     * No saved Token = silent no-op (never nag-expand the Token
     * card on enter); manual refresh behaviour is unchanged.
     */
    private fun maybeAutoRefresh(id: String) {
        if (id != currentId) return
        val st = stateFor(id)
        if (st.loading || !st.tokenStateLoaded || st.tokenTail4 == null) {
            return
        }
        if (currentAccount().cloudflareAccountId
                ?.trim()?.ifEmpty { null } == null
        ) {
            return
        }
        val now = System.currentTimeMillis()
        val snapshotStale = st.snapshot == null ||
            now - st.snapshot!!.fetchedAtMillis > AUTO_REFRESH_STALE_MS
        val usageStale = st.usage == null ||
            now - st.usage!!.fetchedAtMillis > AUTO_REFRESH_STALE_MS
        if (snapshotStale || usageStale) {
            refreshWithSavedToken(auto = true)
        }
    }

    // ---- actions -----------------------------------------------------

    private fun switchAccount(id: String) {
        if (id == currentId) return
        currentId = id
        loadAccountData(id)
        render(scrollToTop = true)
        // Re-entering an already-loaded account re-checks staleness;
        // a first load defers to loadAccountData's completion.
        maybeAutoRefresh(id)
    }

    private fun showSwitchSheet() {
        val accounts = accountsProvider().ifEmpty { listOf(currentAccount()) }
        accounts.forEach { lastKnown[it.id] = it }
        val rows = accounts.map { acct ->
            CfSheet.Row(
                iconRes = R.drawable.ic_person,
                title = acct.displayName,
                subtitle = listOfNotNull(
                    acct.email?.ifEmpty { null } ?: "未填写邮箱",
                    acct.cloudflareAccountId?.let { "ID $it" },
                ).joinToString(" · "),
                trailingCheck = acct.id == currentId,
            ) { switchAccount(acct.id) }
        }
        CfSheet(activity, paletteProvider)
            .show(this, "切换账号", rows)
    }

    private fun copyToClipboard(label: String, value: String, toast: String) {
        val clipboard = activity.getSystemService(Context.CLIPBOARD_SERVICE)
            as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText(label, value))
        CfSnack.show(activity, palette, toast)
    }

    private fun showCfIdDialog() {
        val acct = currentAccount()
        val p = palette
        val input = CfWidgets.input(
            activity, p, "Cloudflare Account ID（32 位）",
            initial = acct.cloudflareAccountId ?: "",
        )
        val error = CfWidgets.errorText(activity, p)
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(
                CfTheme.text(
                    activity,
                    "填写后账号级资源（Workers/KV/D1/R2）与用量才能拉取。" +
                        "清空保存则移除已填的 Account ID。",
                    13f, color = p.onSurfaceVariant,
                ),
            )
            addView(spacer(12))
            addView(input)
            addView(error)
        }
        CfDialogs.show(
            activity, p, "填写 Account ID", content,
            listOf(
                CfDialogs.Action("取消") { it.dismiss() },
                CfDialogs.Action("保存", primary = true) { dialog ->
                    val value = input.text.toString().trim()
                    if (value.any { it.isWhitespace() }) {
                        CfWidgets.showError(
                            error, "Account ID 不能包含空格，请检查后重试。",
                        )
                    } else {
                        onSaveCfAccountId(
                            currentId, value.ifEmpty { null },
                        )
                        dialog.dismiss()
                        // Live re-read + immediate re-render: the card
                        // shows the new ID without leaving the page.
                        state.statusLine = if (value.isEmpty()) {
                            "已清除 Account ID"
                        } else {
                            "已保存 Account ID"
                        }
                        render()
                    }
                },
            ),
        )
    }

    private fun refreshWithToken(
        token: String,
        saveOptIn: Boolean,
        fromTokenCard: Boolean,
        /** [AccountState.loading] already claimed by the caller
         *  (saved-token path claims before its async token load). */
        claimed: Boolean = false,
        /** Enter auto-refresh: failures surface in the status line
         *  only, never expand the Token card unprompted. */
        auto: Boolean = false,
    ) {
        val st = state
        if (st.loading && !claimed) return
        val acct = currentAccount()
        val cfAccountId = acct.cloudflareAccountId?.trim()?.ifEmpty { null }
        if (cfAccountId == null) {
            st.loading = false
            if (!auto) {
                st.statusLine = "此账号尚未填写 Cloudflare account id，" +
                    "账号级资源（Workers/KV/D1/R2）无法拉取；" +
                    "请先点账号卡填写，或用 Token 导入自动填充。"
                if (fromTokenCard) st.tokenExpanded = true
            }
            render()
            return
        }
        val id = currentId
        st.loading = true
        st.tokenDraft = token
        // No status-line churn: the 刷新中… chip on the account card
        // (plus dashboard title) is the indicator, and the previous
        // snapshot/usage stay rendered underneath it.
        st.statusLine = null
        render()
        executor.execute {
            var error: String? = null
            var fresh: ResourcesSnapshot? = null
            var freshUsage: AccountUsage? = null
            var degradedKeptOld = false
            try {
                // Resources + usage sections in parallel under one
                // gate (cap 4/account, 429 stops launching).
                val fetched = AccountFetch.fetch(
                    api, usageApi, token, id, cfAccountId,
                )
                // Degraded (429 / entirely failed) snapshot never
                // overwrites the good cache — same guard as
                // prefetch; old data stays on screen and on disk.
                val fetchedSnapshot = fetched.snapshot
                if (fetchedSnapshot != null) {
                    val existingSnapshot = try {
                        store.loadSnapshot(id)
                    } catch (_: Exception) {
                        null
                    }
                    if (PrefetchPlanner.shouldSave(
                            fetchedSnapshot, existingSnapshot != null,
                        )
                    ) {
                        fresh = fetchedSnapshot
                        store.saveSnapshot(fetchedSnapshot)
                    } else {
                        degradedKeptOld = true
                    }
                }
                // Usage failure must not lose the saved snapshot;
                // a rate-limited/entirely-failed usage result never
                // overwrites the good cache (disk or memory).
                val fetchedUsage = fetched.usage
                if (fetchedUsage != null) {
                    val existing = try {
                        usageStore?.load(id)
                    } catch (_: Exception) {
                        null
                    }
                    if (UsageCachePolicy.shouldSave(
                            fetchedUsage, existing != null,
                        )
                    ) {
                        freshUsage = fetchedUsage
                        try {
                            usageStore?.save(id, fetchedUsage)
                        } catch (_: Exception) {
                        }
                    } else if (existing != null) {
                        degradedKeptOld = true
                    }
                }
                if (saveOptIn) {
                    store.saveToken(
                        id, StoredCredentialKind.API_TOKEN, token,
                        optIn = true,
                    )
                }
            } catch (e: Exception) {
                // Never include the token; exception text is ours.
                error = "拉取失败：${e.message ?: e.javaClass.simpleName}"
            }
            activity.runOnUiThread {
                st.loading = false
                if (error == null) {
                    if (fresh != null) st.snapshot = fresh
                    if (freshUsage != null) st.usage = freshUsage
                    if (saveOptIn) {
                        st.tokenTail4 = token.takeLast(4)
                        st.tokenStateLoaded = true
                    }
                    st.tokenDraft = ""
                    // Pull success auto-collapses the Token section.
                    st.tokenExpanded = false
                    st.statusLine = if (degradedKeptOld) {
                        "刷新受限（限流或网络失败），已保留上次数据"
                    } else {
                        "已更新 ${formatTime(System.currentTimeMillis())}"
                    }
                } else {
                    // Failure keeps the Token section expanded (when
                    // the pull started there) with the draft intact;
                    // auto-refresh (fromTokenCard=false) only sets
                    // the status line, old data stays visible.
                    if (fromTokenCard) st.tokenExpanded = true
                    st.statusLine = error
                }
                if (id == currentId) render()
            }
        }
    }

    private fun refreshWithSavedToken(
        fromTokenCard: Boolean = false,
        auto: Boolean = false,
    ) {
        val id = currentId
        val st = state
        // Claim in-flight before the async token load: manual taps
        // and auto-refresh dedupe against each other from here on.
        if (st.loading) return
        st.loading = true
        st.statusLine = null
        if (id == currentId) render()
        executor.execute {
            val token = try {
                store.loadToken(id)
            } catch (_: Exception) {
                null
            }
            activity.runOnUiThread {
                if (token == null) {
                    st.loading = false
                    st.tokenTail4 = null
                    st.tokenStateLoaded = true
                    if (!auto) {
                        st.tokenExpanded = true
                        st.statusLine =
                            "没有已保存的 Token，请粘贴只读 Token 拉取。"
                    }
                    if (id == currentId) render()
                } else if (id == currentId) {
                    refreshWithToken(
                        token, saveOptIn = false,
                        fromTokenCard = fromTokenCard,
                        claimed = true, auto = auto,
                    )
                } else {
                    // Switched away mid-load: release the claim; the
                    // account re-checks staleness when re-entered.
                    st.loading = false
                }
            }
        }
    }

    private fun deleteSavedToken() {
        val id = currentId
        val st = state
        executor.execute {
            try {
                store.deleteToken(id)
            } catch (_: Exception) {
            }
            activity.runOnUiThread {
                // Status row flips to 未保存 as soon as deletion lands.
                st.tokenTail4 = null
                st.tokenStateLoaded = true
                st.statusLine = "已删除保存的 Token，恢复不落盘；下次刷新需重新粘贴。"
                if (id == currentId) render()
            }
        }
    }

    // ---- rendering ---------------------------------------------------
    // The shell (header holder + single ScrollView) is built once in
    // init; render() rebuilds only header actions + body and restores
    // scrollY for same-account operations. Expand/collapse toggles
    // never reach render() — they flip visibility in place.

    private fun render(scrollToTop: Boolean = false) {
        val savedScrollY = if (scrollToTop) 0 else scrollView.scrollY
        val p = palette
        val acct = currentAccount()
        val st = state

        headerHolder.removeAllViews()
        headerHolder.addView(
            CfTheme.pageHeader(
                activity, p, "资源与额度",
                actions = listOf(
                    CfWidgets.iconButton(
                        activity, p, R.drawable.ic_swap_horiz, "切换账号",
                    ) { showSwitchSheet() },
                    CfWidgets.iconButton(
                        activity, p, R.drawable.ic_refresh, "刷新",
                        enabled = !st.loading,
                    ) { refreshWithSavedToken() },
                ),
            ),
        )

        // Detach the template WebView before the rebuild; the host
        // section below re-parents the same instance.
        (templateWebView?.parent as? ViewGroup)?.removeView(templateWebView)
        body.removeAllViews()
        dashboardHolder = null
        body.addView(accountCard(p, acct, st))
        body.addView(tokenSection(p, acct, st))
        templateSection(p, acct, st)?.let { body.addView(it) }
        body.addView(quotaDashboard(p, st))
        val snap = st.snapshot
        if (snap == null) {
            body.addView(
                group(
                    p,
                    listOf(
                        infoRow(p, "尚无资源数据 · 展开 Token 拉取"),
                    ),
                    title = "域名与资源",
                ),
            )
        } else {
            body.addView(zonesSection(p, snap, st))
            body.addView(
                resourceSection(
                    p, st, key = "workers", title = "Workers",
                    iconRes = R.drawable.ic_bolt, tint = 0, snap = snap,
                    section = snap.workers, emptyText = "无 Workers 脚本",
                ) { w ->
                    row(
                        p, R.drawable.ic_bolt, 0, w.name,
                        listOfNotNull(
                            w.modifiedOn?.let { "修改 $it" },
                            w.compatibilityDate?.let { "compat $it" },
                        ).joinToString(" · ").ifEmpty { null },
                    )
                },
            )
            body.addView(
                resourceSection(
                    p, st, key = "kv", title = "KV 命名空间",
                    iconRes = R.drawable.ic_key, tint = 1, snap = snap,
                    section = snap.kvNamespaces,
                    emptyText = "无 KV 命名空间",
                ) { ns ->
                    row(
                        p, R.drawable.ic_key, 1,
                        ns.title.ifEmpty { ns.id },
                        ns.jurisdiction?.let { "jurisdiction $it" },
                    )
                },
            )
            body.addView(
                resourceSection(
                    p, st, key = "d1", title = "D1 数据库",
                    iconRes = R.drawable.ic_database, tint = 2, snap = snap,
                    section = snap.d1Databases, emptyText = "无 D1 数据库",
                ) { db ->
                    row(
                        p, R.drawable.ic_database, 2,
                        db.name.ifEmpty { db.uuid },
                        db.fileSize?.let { "file_size $it（接口原值）" },
                    )
                },
            )
            body.addView(
                resourceSection(
                    p, st, key = "r2", title = "R2 桶",
                    iconRes = R.drawable.ic_storage, tint = 3, snap = snap,
                    section = snap.r2Buckets, emptyText = "无 R2 桶",
                ) { bucket ->
                    row(
                        p, R.drawable.ic_storage, 3, bucket.name,
                        listOfNotNull(bucket.location, bucket.jurisdiction)
                            .joinToString(" · ").ifEmpty { null },
                    )
                },
            )
        }
        body.addView(sourceFooter(p, st))
        // Restore on the layout/pre-draw pass, not post{}: post
        // let one frame draw at the clamped/top position first
        // (the reported jitter). Same-account renders keep the
        // reading position; account switch passes 0 (top).
        ScrollPreserve.restore(scrollView, savedScrollY)
    }

    private fun accountCard(
        p: CfTheme.Palette,
        acct: Account,
        st: AccountState,
    ): View {
        val snap = st.snapshot
        val stale = snap?.isStale(System.currentTimeMillis()) == true
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(
                CfTheme.dp(activity, 16), CfTheme.dp(activity, 16),
                CfTheme.dp(activity, 16), CfTheme.dp(activity, 14),
            )
        }
        val topRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        topRow.addView(
            CfWidgets.avatar(
                activity,
                AccountUi(
                    id = acct.id, name = acct.label,
                    colorValue = acct.displayColorValue,
                    loginState = acct.loginState,
                    emailHint = acct.email,
                    cfAccountId = acct.cloudflareAccountId,
                    note = acct.note,
                ),
                sizeDp = 44,
            ),
        )
        topRow.addView(spacerH(12))
        val titles = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        // 备注 is the highest-weight text on the page (20sp w600);
        // label only appears beneath it when a note replaces it.
        titles.addView(
            CfTheme.text(
                activity, acct.displayName, 20f, semibold = true,
                color = p.onSurface,
            ).apply {
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            },
        )
        if (acct.displayName != acct.label) {
            titles.addView(
                CfTheme.text(
                    activity, acct.label, 13f,
                    color = p.onSurfaceVariant,
                ).apply {
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                },
            )
        }
        topRow.addView(
            titles,
            LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f,
            ),
        )
        topRow.addView(
            CfWidgets.iconButton(
                activity, p, R.drawable.ic_swap_horiz, "切换账号（账号卡）",
            ) { showSwitchSheet() },
        )
        content.addView(topRow)
        content.addView(spacer(10))

        // Email: tap to copy.
        val email = acct.email?.trim()?.ifEmpty { null }
        content.addView(copyLine(p, email ?: "未填写邮箱", email) {
            if (email != null) {
                copyToClipboard("email", email, "已复制邮箱")
            }
        }.apply { contentDescription = "复制邮箱" })

        // Account ID: mono, full, tap to copy; unset = tap to fill.
        val cfId = acct.cloudflareAccountId?.trim()?.ifEmpty { null }
        if (cfId == null) {
            content.addView(
                LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    isClickable = true
                    isFocusable = true
                    contentDescription = "填写 Account ID"
                    foreground = CfWidgets.ripple(activity, p, 8f)
                    setPadding(0, CfTheme.dp(activity, 4), 0,
                        CfTheme.dp(activity, 4))
                    addView(
                        CfTheme.text(
                            activity, "ID 未填写 — 点此填写", 13f,
                            semibold = true, color = p.primary,
                        ),
                    )
                    setOnClickListener { showCfIdDialog() }
                },
            )
        } else {
            val idRow = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            idRow.addView(
                copyLine(p, "ID $cfId", cfId, mono = true) {
                    copyToClipboard("account id", cfId, "已复制 Account ID")
                }.apply {
                    contentDescription = "复制 Account ID"
                },
                LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f,
                ),
            )
            idRow.addView(
                CfWidgets.iconButton(
                    activity, p, R.drawable.ic_edit, "编辑 Account ID",
                ) { showCfIdDialog() },
            )
            content.addView(idRow)
        }
        content.addView(spacer(8))

        // Login chip + freshness / stale chip.
        val chips = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        chips.addView(CfWidgets.loginChip(activity, p, acct.loginState))
        chips.addView(spacerH(8))
        chips.addView(
            when {
                // Refreshing (auto or manual): old data stays below,
                // this small chip + relative age is the only signal.
                st.loading -> CfTheme.chip(
                    activity, p,
                    "刷新中…" + (snap?.let {
                        " · ${relativeTimeText(it.fetchedAtMillis)}"
                    } ?: ""),
                    p.surfaceContainer, p.onSurfaceVariant,
                    iconRes = R.drawable.ic_refresh,
                )
                snap == null -> CfTheme.chip(
                    activity, p, "未拉取资源", p.surfaceContainer,
                    p.onSurfaceVariant, iconRes = R.drawable.ic_schedule,
                )
                stale -> CfTheme.chip(
                    activity, p,
                    "数据已过期 · ${relativeTimeText(snap.fetchedAtMillis)}",
                    p.warningContainer, p.onWarningContainer,
                    iconRes = R.drawable.ic_warning,
                )
                else -> CfTheme.chip(
                    activity, p,
                    relativeTimeText(snap.fetchedAtMillis) + "拉取",
                    p.successContainer, p.onSuccessContainer,
                    iconRes = R.drawable.ic_check_circle,
                )
            },
        )
        content.addView(chips)
        st.statusLine?.let { line ->
            content.addView(spacer(8))
            content.addView(
                CfTheme.text(activity, line, 13f, color = p.onSurfaceVariant),
            )
        }
        return group(p, listOf(content), title = null)
    }

    /** One tappable copy line; [copyValue] null = plain muted text. */
    private fun copyLine(
        p: CfTheme.Palette,
        text: String,
        copyValue: String?,
        mono: Boolean = false,
        onTap: () -> Unit,
    ): View = LinearLayout(activity).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(0, CfTheme.dp(activity, 4), 0, CfTheme.dp(activity, 4))
        if (copyValue != null) {
            isClickable = true
            isFocusable = true
            foreground = CfWidgets.ripple(activity, p, 8f)
            setOnClickListener { onTap() }
        }
        addView(
            CfTheme.text(
                activity, text, if (mono) 12f else 13f,
                color = if (copyValue == null) p.faint else p.onSurfaceVariant,
            ).apply {
                if (mono) typeface = Typeface.MONOSPACE
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            },
            LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f,
            ),
        )
        if (copyValue != null) {
            addView(
                CfWidgets.icon(
                    activity, R.drawable.ic_content_copy,
                    p.onSurfaceVariant, 16,
                ),
            )
        }
    }

    private fun tokenSection(
        p: CfTheme.Palette,
        acct: Account,
        st: AccountState,
    ): View {
        val statusText = when {
            !st.tokenStateLoaded -> "状态读取中…"
            st.tokenTail4 != null -> "已保存 ····${st.tokenTail4}"
            else -> "未保存"
        }
        val chevron = CfWidgets.icon(
            activity, R.drawable.ic_expand_more, p.onSurfaceVariant, 20,
        ).apply { rotation = if (st.tokenExpanded) 180f else 0f }

        val content = tokenContent(p, acct, st)
        content.visibility = if (st.tokenExpanded) View.VISIBLE else View.GONE

        val header = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isClickable = true
            isFocusable = true
            contentDescription = "API Token 状态"
            foreground = CfWidgets.ripple(activity, p, 0f)
            setPadding(
                CfTheme.dp(activity, 16), CfTheme.dp(activity, 12),
                CfTheme.dp(activity, 16), CfTheme.dp(activity, 12),
            )
            minimumHeight = CfTheme.dp(activity, 56)
            addView(CfWidgets.iconDisc(activity, p, R.drawable.ic_key, 1))
            addView(spacerH(CfTheme.ICON_TEXT_GAP))
            addView(
                CfTheme.text(
                    activity, "API Token（只读）", 15f, color = p.onSurface,
                ),
                LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f,
                ),
            )
            addView(
                CfTheme.text(
                    activity, statusText, 13f,
                    semibold = st.tokenTail4 != null,
                    color = if (st.tokenTail4 != null) {
                        p.onSuccessContainer
                    } else {
                        p.onSurfaceVariant
                    },
                ).apply {
                    if (st.tokenTail4 != null) {
                        background = CfTheme.rounded(
                            p.successContainer, CfTheme.RADIUS_SM, activity,
                        )
                        setPadding(
                            CfTheme.dp(activity, 8), CfTheme.dp(activity, 3),
                            CfTheme.dp(activity, 8), CfTheme.dp(activity, 3),
                        )
                    }
                },
            )
            addView(spacerH(4))
            addView(chevron)
            setOnClickListener {
                // In-place expand/collapse: no rebuild, scroll kept,
                // typed draft in the input survives the toggle.
                // Anchor on the header so a collapse clamp cannot
                // snap the page around (Slice C).
                ScrollPreserve.toggleInPlace(it) {
                    st.tokenExpanded = !st.tokenExpanded
                    content.visibility =
                        if (st.tokenExpanded) View.VISIBLE else View.GONE
                    chevron.rotation =
                        if (st.tokenExpanded) 180f else 0f
                }
            }
        }
        val card = cardWithRows(p, listOf(header, content))
        return wrapWithTitle(p, "API Token", card)
    }

    /** Full existing Token content, shown only when expanded. */
    private fun tokenContent(
        p: CfTheme.Palette,
        acct: Account,
        st: AccountState,
    ): View {
        val input = CfWidgets.input(
            activity, p, "粘贴只读 API Token（默认不保存）",
            initial = st.tokenDraft,
            inputType = InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_VARIATION_PASSWORD,
        )
        val optInSwitch = CfSwitch(activity, p, st.tokenOptIn) {
            st.tokenOptIn = it
        }
        return LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(
                CfTheme.dp(activity, 16), CfTheme.dp(activity, 12),
                CfTheme.dp(activity, 16), CfTheme.dp(activity, 12),
            )
            addView(
                CfTheme.text(
                    activity,
                    "默认不保存 Token：一次性拉取，只在内存。" +
                        "勾选下方开关才会加密保存（tokens.v1，与账号数据分离），" +
                        "可随时删除。Global API Key 权限过大，禁止保存，" +
                        "请改用限定范围的只读 API Token。",
                    13f, color = p.onSurfaceVariant,
                ),
            )
            addView(spacer(10))
            addView(
                CfTheme.text(
                    activity,
                    "最小只读权限（官方核实）：" +
                        ResourcesPermissions.MINIMUM_READ_ONLY.joinToString("；") +
                        "。用量统计另需 Account > Account Analytics > Read" +
                        "（只读 GraphQL 查询，缺此权限仅用量区报错）。",
                    13f, color = p.onSurfaceVariant,
                ),
            )
            addView(spacer(12))
            addView(input)
            addView(spacer(12))
            addView(LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(
                    CfTheme.text(
                        activity, "加密保存 Token 以便刷新", 15f,
                        color = p.onSurface,
                    ),
                    LinearLayout.LayoutParams(
                        0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f,
                    ),
                )
                addView(optInSwitch)
            })
            addView(spacer(12))
            addView(
                CfWidgets.primaryButton(
                    activity, p,
                    if (st.loading) "拉取中…" else "拉取资源",
                    iconRes = R.drawable.ic_refresh,
                ) {
                    val token = input.text.toString().trim()
                    if (token.isEmpty()) {
                        refreshWithSavedToken(fromTokenCard = true)
                    } else {
                        refreshWithToken(
                            token, saveOptIn = st.tokenOptIn,
                            fromTokenCard = true,
                        )
                    }
                },
            )
            addView(spacer(12))
            addView(
                CfWidgets.primaryButton(
                    activity, p, "一键创建只读 Token",
                    iconRes = R.drawable.ic_key,
                ) {
                    // Live-read so the template prefill uses the
                    // freshest Account ID, not the render-time one.
                    val fresh = currentAccount()
                    onCreateToken(
                        fresh,
                        TokenTemplate.url(fresh.cloudflareAccountId),
                    )
                },
            )
            addView(spacer(8))
            addView(
                CfTheme.text(
                    activity,
                    "将在此账号的隔离控制台中打开官方 Token 模板页，" +
                        "只读权限已自动勾选" +
                        (acct.cloudflareAccountId?.let {
                            "，账号范围已预填此账号"
                        } ?: "（此账号未填 account id，账号范围请在页面选择）") +
                        "。创建后复制 Token，回到本页粘贴到上方输入框。" +
                        "若 User > User Details > Read 未自动勾选，" +
                        "请手动补上（官方模板未提供该项短 key）。",
                    13f, color = p.onSurfaceVariant,
                ),
            )
            if (st.tokenTail4 != null) {
                addView(spacer(4))
                addView(
                    CfWidgets.textButton(
                        activity, p, "删除已保存的 Token", color = p.error,
                    ) { deleteSavedToken() },
                )
            }
        }
    }

    // ---- custom template host ----------------------------------------
    // Native chrome (主题模板 label + 使用内置) always frames the
    // isolated WebView so a theme can never impersonate app UI, and
    // the built-in quota dashboard below is unconditional. Account
    // switch / window change / fresh usage changes the load key, so
    // render() refills the template with the new account's data.

    private fun templateState(): TemplateState? {
        val manager = templateManager ?: return null
        templateStateCache?.let { return it }
        val loaded = try {
            manager.state()
        } catch (e: Exception) {
            TemplateState()
        }
        templateStateCache = loaded
        return loaded
    }

    /** Enabled custom candidate, or null for builtin/no manager. */
    private fun enabledTemplate(): TemplateCandidate? {
        val state = templateState() ?: return null
        val custom = state.custom ?: return null
        return if (state.enabledId == custom.id &&
            state.enabledId != BUILTIN_TEMPLATE_ID
        ) {
            custom
        } else {
            null
        }
    }

    private fun templateSection(
        p: CfTheme.Palette,
        acct: Account,
        st: AccountState,
    ): View? {
        val manager = templateManager ?: return null
        val candidate = enabledTemplate() ?: return null

        val data = templateData(acct, st)
        val loadKey = candidate.sha256 + "|" + acct.id + "|" +
            st.window.name + "|" +
            (st.usage?.fetchedAtMillis ?: 0L) + "|" +
            data.values.entries.joinToString(",") { "${it.key}=${it.value}" }
        val failed = templateFailedKey == loadKey

        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(
                CfTheme.dp(activity, 16), CfTheme.dp(activity, 12),
                CfTheme.dp(activity, 16), CfTheme.dp(activity, 12),
            )
        }
        // Native chrome row: label + always-reachable escape hatch.
        val chrome = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        chrome.addView(
            CfWidgets.icon(
                activity, R.drawable.ic_dashboard, p.onSurfaceVariant, 18,
            ),
        )
        chrome.addView(spacerH(8))
        chrome.addView(
            CfTheme.text(
                activity, "主题模板 · 自定义已启用", 14f,
                semibold = true, color = p.onSurface,
            ),
            LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f,
            ),
        )
        chrome.addView(
            CfWidgets.textButton(activity, p, "使用内置") {
                try {
                    manager.rollbackToBuiltin()
                } catch (e: Exception) {
                    // Snapshot below still flips this page to builtin;
                    // the settings page surfaces the persisted state.
                }
                templateStateCache = TemplateState(
                    enabledId = BUILTIN_TEMPLATE_ID,
                    custom = candidate,
                )
                templateFailedKey = null
                templateLoadedKey = null
                templateNote = null
                render()
            }.apply { contentDescription = "使用内置模板" },
        )
        content.addView(chrome)
        content.addView(
            CfTheme.text(
                activity,
                "${candidate.id} · ${templateSourceLabel(candidate)} · " +
                    "SHA-256 ${candidate.sha256.take(12)}… · " +
                    "隔离渲染，无脚本/联网",
                12f, color = p.faint,
            ),
        )
        content.addView(spacer(10))

        if (failed) {
            // Auto rollback display: no WebView, explicit note, and
            // the built-in dashboard below carries the page.
            content.addView(
                CfTheme.text(
                    activity,
                    templateNote
                        ?: "主题模板渲染失败，已显示下方内置仪表盘。",
                    13f, color = p.error,
                ),
            )
            return wrapWithTitle(
                p, "主题模板", cardWithRows(p, listOf(content)),
            )
        }

        val webView = templateWebView
            ?: TemplateWebViewFactory.create(activity).also {
                templateWebView = it
            }
        webView.tag = TAG_TEMPLATE_WEBVIEW
        webView.contentDescription = "主题模板"
        content.addView(
            webView,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                CfTheme.dp(activity, TEMPLATE_HEIGHT_DP),
            ),
        )
        templateNote?.let { note ->
            content.addView(spacer(8))
            content.addView(
                CfTheme.text(activity, note, 12f, color = p.faint),
            )
        }

        if (templateLoadedKey != loadKey) {
            templateLoadedKey = loadKey
            val outcome = try {
                manager.renderEnabled(data)
            } catch (e: Exception) {
                null
            }
            if (outcome == null || outcome.usedFallback ||
                outcome.templateId == BUILTIN_TEMPLATE_ID
            ) {
                // Stored template unreadable/corrupt: fail closed to
                // the built-in dashboard, say so, never blank.
                templateFailedKey = loadKey
                templateNote =
                    "主题模板不可用，已自动回退内置仪表盘；" +
                        "可在设置「界面模板」中检查或切回内置。"
                // Re-render once with the failure note (failed key
                // now matches, so this cannot loop).
                body.post { render() }
            } else {
                templateNote = null
                TemplateWebViewFactory.load(
                    webView, outcome.rendered,
                    onFinished = { /* template visible */ },
                    onFailure = {
                        templateFailedKey = loadKey
                        templateNote =
                            "主题模板渲染失败或超时，已自动回退" +
                                "下方内置仪表盘。"
                        render()
                    },
                )
            }
        }
        return wrapWithTitle(
            p, "主题模板", cardWithRows(p, listOf(content)),
        )
    }

    /**
     * Allowlisted display data for the template: account note /
     * email / CF id plus usage numbers already fetched for the
     * dashboard. Limits/percent only for the TODAY window (the only
     * period that aligns with daily free limits, same honesty rule
     * as the dashboard); absent usage omits the numbers entirely
     * instead of inventing zeroes. No token/cookie key exists.
     */
    private fun templateData(
        acct: Account,
        st: AccountState,
    ): TemplateData {
        val raw = linkedMapOf<String, String>()
        raw["note"] = acct.displayName
        acct.email?.trim()?.ifEmpty { null }?.let { raw["email"] = it }
        acct.cloudflareAccountId?.trim()?.ifEmpty { null }
            ?.let { raw["cfId"] = it }
        val usage = st.usage
        if (usage != null) {
            val window = st.window
            val today = window == UsageWindow.TODAY
            val workers = usageSection(usage, "workers", window, "Workers")
            lineValue(workers, "请求", "requests")?.let { used ->
                raw["workersUsed"] = used.toString()
                if (today) {
                    raw["workersLimit"] =
                        QuotaLimits.WORKERS_DAILY_REQUESTS.toString()
                    val percent = meterInfo(
                        used, QuotaLimits.WORKERS_DAILY_REQUESTS,
                    ).percent
                    raw["quotaPercent"] =
                        String.format(Locale.US, "%.1f", percent)
                }
            }
            val kv = usageSection(usage, "kv_ops", window, "KV 操作")
            if (kv != null && kv.error == null) {
                kvActionValue(kv, "read")?.let {
                    raw["kvReadsUsed"] = it.toString()
                }
                kvActionValue(kv, "write")?.let {
                    raw["kvWritesUsed"] = it.toString()
                }
                if (today) {
                    raw["kvReadsLimit"] =
                        QuotaLimits.KV_DAILY_READS.toString()
                    raw["kvWritesLimit"] =
                        QuotaLimits.KV_DAILY_WRITES.toString()
                }
            }
            val d1 = usageSection(usage, "d1_rows", window, "D1")
            lineValue(d1, "行读", "rowsRead")?.let {
                raw["d1RowsRead"] = it.toString()
            }
            lineValue(d1, "行写", "rowsWritten")?.let {
                raw["d1RowsWritten"] = it.toString()
            }
            val kvStorage =
                usageSection(usage, "kv_storage", null, "KV 存储")
            lineValue(kvStorage, "字节", "byteCount")?.let {
                raw["storageBytesUsed"] = it.toString()
            }
            val r2Storage =
                usageSection(usage, "r2_storage", null, "R2 存储")
            val r2Payload = lineValue(r2Storage, "payloadSize")
            if (r2Payload != null) {
                val r2Metadata =
                    lineValue(r2Storage, "metadataSize") ?: 0L
                raw["r2BytesUsed"] = (r2Payload + r2Metadata).toString()
            }
        }
        return TemplateData.from(raw).first
    }

    // ---- declutter: per-section 详情 expand ---------------------------
    // Long explanatory copy (no-interface / period / source /
    // dataset / limit-reference notes) lives behind a collapsed-by-
    // default 详情 toggle per section; the default surface shows
    // numbers + status + short labels only. Everything stays
    // reachable in one tap, toggles flip visibility in place (no
    // rebuild, scroll kept), and state is per account. Token
    // security copy is NOT decluttered: it stays in the Token
    // expanded area exactly as before.

    private fun detailToggle(
        p: CfTheme.Palette,
        st: AccountState,
        key: String,
        lines: List<String>,
    ): View {
        val expanded = key in st.expandedDetails
        val chevron = CfWidgets.icon(
            activity, R.drawable.ic_expand_more, p.faint, 16,
        ).apply { rotation = if (expanded) 180f else 0f }
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            visibility = if (expanded) View.VISIBLE else View.GONE
            setPadding(0, CfTheme.dp(activity, 2), 0, 0)
            lines.forEach { line ->
                addView(
                    CfTheme.text(activity, line, 12f, color = p.faint),
                )
            }
        }
        val header = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isClickable = true
            isFocusable = true
            contentDescription = "详情 $key"
            foreground = CfWidgets.ripple(activity, p, 8f)
            setPadding(0, CfTheme.dp(activity, 4), 0, CfTheme.dp(activity, 4))
            addView(
                CfTheme.text(activity, "详情", 12f, color = p.faint),
            )
            addView(chevron)
            setOnClickListener {
                ScrollPreserve.toggleInPlace(it) {
                    val nowExpanded = key !in st.expandedDetails
                    if (nowExpanded) st.expandedDetails.add(key)
                    else st.expandedDetails.remove(key)
                    content.visibility =
                        if (nowExpanded) View.VISIBLE else View.GONE
                    chevron.rotation = if (nowExpanded) 180f else 0f
                }
            }
        }
        return LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(header)
            addView(content)
        }
    }

    /** Period/source/truncation lines for a usage section's 详情. */
    private fun periodDetailLines(section: UsageSection?): List<String> {
        if (section == null) return emptyList()
        return listOfNotNull(
            "周期：${section.periodLabel}｜来源：${section.source}",
            if (section.truncated) "行数达上限，可能少计" else null,
        )
    }

    // ---- quota dashboard ---------------------------------------------
    // Period honesty: TODAY compares against daily free limits as a
    // labelled 参考对照 (rolling 24h / UTC-date windows vs the daily
    // 00:00 UTC reset); D7/D30 never invent a percent or remaining —
    // used + 日均 only. Storage compares stock vs stock directly.
    // R2 operations have no verified Class A/B mapping, so no
    // reference percent is shown for them at any window.

    private fun quotaDashboard(p: CfTheme.Palette, st: AccountState): View {
        val holder = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        dashboardHolder = holder
        fillDashboard(holder, p, st)
        val title = buildString {
            append("额度与用量")
            if (st.loading) append(" · 刷新中…")
            st.usage?.let {
                append(" · ${relativeTimeText(it.fetchedAtMillis)}")
            }
        }
        return wrapWithTitle(p, title, cardWithRows(p, listOf(holder)))
    }

    private fun fillDashboard(
        holder: LinearLayout,
        p: CfTheme.Palette,
        st: AccountState,
    ) {
        holder.removeAllViews()
        val pad = CfTheme.dp(activity, 16)
        holder.setPadding(pad, CfTheme.dp(activity, 12), pad,
            CfTheme.dp(activity, 14))
        holder.addView(
            CfWidgets.segmented(
                activity, p,
                options = UsageWindow.entries.map { window ->
                    Triple(
                        window.ordinal,
                        when (window) {
                            UsageWindow.TODAY -> R.drawable.ic_schedule
                            UsageWindow.D7 -> R.drawable.ic_bar_chart
                            UsageWindow.D30 -> R.drawable.ic_dashboard
                        },
                        window.label,
                    )
                },
                selected = st.window.ordinal,
            ) { ordinal ->
                st.window = UsageWindow.entries[ordinal]
                // Rebuild only the dashboard card in place; the
                // ScrollView and its position are untouched.
                dashboardHolder?.let { fillDashboard(it, p, st) }
            },
        )
        holder.addView(spacer(14))

        val usage = st.usage
        if (usage == null) {
            holder.addView(
                CfTheme.text(
                    activity,
                    if (st.loading) "尚无官方用量 · 刷新中…" else
                        "尚无官方用量 · 拉取后显示",
                    13f, color = p.onSurfaceVariant,
                ),
            )
            holder.addView(
                detailToggle(
                    p, st, "usage-empty",
                    listOf(
                        "拉取资源后显示官方用量（Workers/KV/D1/R2），" +
                            "需 Token 含 Account > " +
                            "Account Analytics > Read。",
                    ),
                ),
            )
            st.snapshot?.let { snap ->
                holder.addView(spacer(12))
                holder.addView(localAggregateChips(p, st, snap))
            }
            holder.addView(spacer(10))
            holder.addView(noInterfaceLines(p, st, null))
            return
        }

        // Hierarchy: remaining hero > mini-rings > storage bars >
        // resource sections below; spacing steps down with weight.
        val window = st.window
        holder.addView(workersHero(p, st, usage, window))
        holder.addView(spacer(18))
        holder.addView(trendBlock(p, st, usage))
        holder.addView(spacer(18))
        holder.addView(miniRingGrid(p, st, usage, window))
        holder.addView(spacer(18))
        holder.addView(storageBars(p, st, usage, st.snapshot))
        holder.addView(spacer(14))
        holder.addView(r2OpsLine(p, st, usage, window))
        // Any other section error for this window stays visible as
        // its own red row instead of being silently dropped.
        usage.sections
            .filter { it.window == window && it.error != null }
            .filter { it.key !in KNOWN_USAGE_KEYS }
            .forEach { section ->
                holder.addView(spacer(8))
                holder.addView(usageErrorRow(p, st, section))
            }
        st.snapshot?.let { snap ->
            holder.addView(spacer(14))
            holder.addView(localAggregateChips(p, st, snap))
        }
        holder.addView(spacer(10))
        holder.addView(noInterfaceLines(p, st, usage))
    }

    private fun workersHero(
        p: CfTheme.Palette,
        st: AccountState,
        usage: AccountUsage,
        window: UsageWindow,
    ): View {
        val section = usageSection(usage, "workers", window, "Workers")
        if (section?.error != null) return usageErrorRow(p, st, section)
        val used = section?.let { lineValue(it, "请求", "requests") }
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val texts = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        if (used == null) {
            texts.addView(
                CfTheme.text(
                    activity, "Workers 请求量", 15f, semibold = true,
                    color = p.onSurface,
                ),
            )
            texts.addView(
                CfTheme.text(
                    activity, "无数据", 13f, color = p.onSurfaceVariant,
                ),
            )
            row.addView(
                texts,
                LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f,
                ),
            )
            return heroWithDetail(
                p, st, row,
                listOf("本次拉取未返回该区用量。") +
                    periodDetailLines(section),
            )
        }
        val limit = QuotaLimits.WORKERS_DAILY_REQUESTS
        if (window == UsageWindow.TODAY) {
            val meter = meterInfo(used, limit)
            val color = statusColor(p, meter.percent)
            texts.addView(
                CfTheme.text(
                    activity, "Workers 今日剩余（参考）", 13f,
                    semibold = true, color = p.onSurfaceVariant,
                ),
            )
            // Remaining is the largest number on the page today.
            texts.addView(
                CfTheme.text(
                    activity, QuotaLimits.formatCountFull(meter.remaining),
                    40f, semibold = true, color = p.onSurface,
                ),
            )
            texts.addView(
                CfTheme.text(
                    activity,
                    "已用 ${QuotaLimits.formatCountFull(used)} / " +
                        "${QuotaLimits.formatCountFull(limit)} 每日免费 · " +
                        "${percentText(meter.percent)} · " +
                        statusText(meter.status) + " · 参考对照",
                    13f, color = color,
                ),
            )
            row.addView(
                texts,
                LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f,
                ),
            )
            row.addView(spacerH(12))
            row.addView(
                QuotaRingView(
                    activity, meter.fraction,
                    centerText = percentText(meter.percent),
                    ringColor = color,
                    trackColor = p.surfaceHighest,
                    textColor = p.onSurface,
                    centerSubText = statusText(meter.status),
                    strokeDp = 11f, textSizeSp = 20f,
                ).apply {
                    contentDescription =
                        "Workers 今日已用 ${percentText(meter.percent)}"
                    layoutParams = LinearLayout.LayoutParams(
                        CfTheme.dp(activity, 104),
                        CfTheme.dp(activity, 104),
                    )
                },
            )
        } else {
            texts.addView(
                CfTheme.text(
                    activity, "Workers 请求（${window.label}）已用", 13f,
                    semibold = true, color = p.onSurfaceVariant,
                ),
            )
            texts.addView(
                CfTheme.text(
                    activity, QuotaLimits.formatCountFull(used), 32f,
                    semibold = true, color = p.onSurface,
                ),
            )
            texts.addView(
                CfTheme.text(
                    activity,
                    "日均 ${QuotaLimits.formatCountFull(dailyAverage(used, window))}" +
                        " · 无剩余/百分比",
                    13f, color = p.onSurfaceVariant,
                ),
            )
            row.addView(
                texts,
                LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f,
                ),
            )
            row.addView(spacerH(12))
            row.addView(
                CfWidgets.iconDisc(
                    activity, p, R.drawable.ic_bar_chart, 0,
                ).apply {
                    layoutParams = LinearLayout.LayoutParams(
                        CfTheme.dp(activity, 56), CfTheme.dp(activity, 56),
                    )
                },
            )
        }
        val detailLines = if (window == UsageWindow.TODAY) {
            listOf(
                "参考对照：近24小时滚动用量 vs 每日限额" +
                    "（00:00 UTC 重置），剩余与百分比为参考值。",
            )
        } else {
            listOf(
                "周期与每日限额不一致，不计算剩余与百分比；" +
                    "每日免费限额 " +
                    "${QuotaLimits.formatCountFull(limit)} 仅作参照。",
            )
        } + periodDetailLines(section)
        return heroWithDetail(p, st, row, detailLines)
    }

    /** Hero row + its collapsed 详情 (limit-reference/period/source). */
    private fun heroWithDetail(
        p: CfTheme.Palette,
        st: AccountState,
        row: View,
        lines: List<String>,
    ): View = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        addView(row)
        addView(detailToggle(p, st, "workers-hero", lines))
    }

    private fun trendBlock(
        p: CfTheme.Palette,
        st: AccountState,
        usage: AccountUsage,
    ): View {
        val block = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        block.addView(
            CfTheme.text(
                activity, "近24小时趋势 · Workers 请求/小时", 13f,
                semibold = true, color = p.onSurfaceVariant,
            ),
        )
        block.addView(spacer(6))
        val hourlyError = usage.hourlyError
        when {
            hourlyError != null -> {
                block.addView(
                    CfTheme.text(
                        activity,
                        "趋势数据拉取失败：${hourlyError.message}",
                        13f, color = p.error,
                    ),
                )
                block.addView(
                    detailToggle(
                        p, st, "trend",
                        listOf("小时用量拉取失败，不做推测、不补零。"),
                    ),
                )
            }
            usage.hourlyWorkers.isEmpty() -> {
                block.addView(
                    CfTheme.text(
                        activity, "暂无24小时趋势数据", 13f,
                        color = p.onSurfaceVariant,
                    ),
                )
                block.addView(
                    detailToggle(
                        p, st, "trend",
                        listOf("本次拉取未返回小时用量，不做推测。"),
                    ),
                )
            }
            else -> {
                val fractions = QuotaLimits.trendFractions(
                    usage.hourlyWorkers.map { it.requests },
                )
                block.addView(
                    QuotaTrendView(
                        activity, fractions,
                        lineColor = p.primary,
                        fillColor = CfTheme.withAlpha(p.primary, 0.16f),
                        axisColor = p.hairline,
                    ).apply {
                        contentDescription = "近24小时 Workers 请求趋势"
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            CfTheme.dp(activity, 72),
                        )
                    },
                )
                val peak = usage.hourlyWorkers.maxOf { it.requests }
                block.addView(spacer(4))
                block.addView(
                    CfTheme.text(
                        activity,
                        "峰值 ${QuotaLimits.formatCountFull(peak)}/小时 · " +
                            "${usage.hourlyWorkers.size} 个小时点",
                        12f, color = p.faint,
                    ),
                )
                if (usage.hourlyTruncated) {
                    block.addView(
                        detailToggle(
                            p, st, "trend",
                            listOf("行数达上限，可能少计。"),
                        ),
                    )
                }
            }
        }
        return block
    }

    private fun miniRingGrid(
        p: CfTheme.Palette,
        st: AccountState,
        usage: AccountUsage,
        window: UsageWindow,
    ): View {
        val kv = usageSection(usage, "kv_ops", window, "KV 操作")
        val d1 = usageSection(usage, "d1_rows", window, "D1")
        val items = listOf(
            miniRingItem(
                p, "KV 读", kv,
                kvActionValue(kv, "read"),
                QuotaLimits.KV_DAILY_READS, window,
            ),
            miniRingItem(
                p, "KV 写", kv,
                kvActionValue(kv, "write"),
                QuotaLimits.KV_DAILY_WRITES, window,
            ),
            miniRingItem(
                p, "D1 行读", d1,
                lineValue(d1, "行读", "rowsRead"),
                QuotaLimits.D1_DAILY_ROWS_READ, window,
            ),
            miniRingItem(
                p, "D1 行写", d1,
                lineValue(d1, "行写", "rowsWritten"),
                QuotaLimits.D1_DAILY_ROWS_WRITTEN, window,
            ),
        )
        val grid = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        items.chunked(2).forEachIndexed { rowIndex, pair ->
            if (rowIndex > 0) grid.addView(spacer(12))
            val rowView = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
            }
            pair.forEachIndexed { index, item ->
                if (index > 0) rowView.addView(spacerH(12))
                rowView.addView(
                    item,
                    LinearLayout.LayoutParams(
                        0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f,
                    ),
                )
            }
            grid.addView(rowView)
        }
        grid.addView(spacer(4))
        grid.addView(
            detailToggle(
                p, st, "kv-d1-rings",
                listOf(
                    if (window == UsageWindow.TODAY) {
                        "参考对照：KV/D1 为 UTC 日期粒度用量" +
                            "（${kv?.periodLabel ?: "日期粒度"}），" +
                            "与每日限额周期不完全一致。"
                    } else {
                        "KV/D1 ${window.label}只显已用与日均，" +
                            "周期与每日限额不一致，不计算百分比。"
                    },
                ) + periodDetailLines(kv) + periodDetailLines(d1),
            ),
        )
        return grid
    }

    private fun miniRingItem(
        p: CfTheme.Palette,
        label: String,
        section: UsageSection?,
        used: Long?,
        dailyLimit: Long,
        window: UsageWindow,
    ): View {
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val texts = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        texts.addView(
            CfTheme.text(
                activity, label, 13f, semibold = true, color = p.onSurface,
            ),
        )
        when {
            section?.error != null -> {
                texts.addView(
                    CfTheme.text(
                        activity, section.error.message, 12f,
                        color = p.error,
                    ),
                )
                row.addView(
                    QuotaRingView(
                        activity, 0f, centerText = "—",
                        ringColor = p.error, trackColor = p.surfaceHighest,
                        textColor = p.onSurfaceVariant,
                        strokeDp = 7f, textSizeSp = 14f,
                    ).apply {
                        layoutParams = LinearLayout.LayoutParams(
                            CfTheme.dp(activity, 56),
                            CfTheme.dp(activity, 56),
                        )
                    },
                )
            }
            used == null -> {
                texts.addView(
                    CfTheme.text(
                        activity, "无数据", 12f, color = p.onSurfaceVariant,
                    ),
                )
                row.addView(
                    QuotaRingView(
                        activity, 0f, centerText = "—",
                        ringColor = p.primary,
                        trackColor = p.surfaceHighest,
                        textColor = p.onSurfaceVariant,
                        strokeDp = 7f, textSizeSp = 14f,
                    ).apply {
                        layoutParams = LinearLayout.LayoutParams(
                            CfTheme.dp(activity, 56),
                            CfTheme.dp(activity, 56),
                        )
                    },
                )
            }
            window == UsageWindow.TODAY -> {
                val meter = meterInfo(used, dailyLimit)
                val color = statusColor(p, meter.percent)
                texts.addView(
                    CfTheme.text(
                        activity,
                        "${QuotaLimits.formatCountFull(used)} / " +
                            QuotaLimits.formatCountFull(dailyLimit),
                        12f, color = p.onSurfaceVariant,
                    ),
                )
                texts.addView(
                    CfTheme.text(
                        activity,
                        "剩余 ${QuotaLimits.formatCountFull(meter.remaining)} · " +
                            statusText(meter.status),
                        12f, color = color,
                    ),
                )
                row.addView(
                    QuotaRingView(
                        activity, meter.fraction,
                        centerText = percentText(meter.percent),
                        ringColor = color, trackColor = p.surfaceHighest,
                        textColor = p.onSurface,
                        strokeDp = 7f, textSizeSp = 13f,
                    ).apply {
                        contentDescription =
                            "$label 已用 ${percentText(meter.percent)}"
                        layoutParams = LinearLayout.LayoutParams(
                            CfTheme.dp(activity, 56),
                            CfTheme.dp(activity, 56),
                        )
                    },
                )
            }
            else -> {
                texts.addView(
                    CfTheme.text(
                        activity,
                        "已用 ${QuotaLimits.formatCountFull(used)}", 12f,
                        color = p.onSurfaceVariant,
                    ),
                )
                texts.addView(
                    CfTheme.text(
                        activity,
                        "日均 ${QuotaLimits.formatCountFull(dailyAverage(used, window))}" +
                            " · 无百分比",
                        12f, color = p.faint,
                    ),
                )
                row.addView(
                    QuotaRingView(
                        activity, 0f, centerText = "—",
                        ringColor = p.primary,
                        trackColor = p.surfaceHighest,
                        textColor = p.onSurfaceVariant,
                        strokeDp = 7f, textSizeSp = 14f,
                    ).apply {
                        layoutParams = LinearLayout.LayoutParams(
                            CfTheme.dp(activity, 56),
                            CfTheme.dp(activity, 56),
                        )
                    },
                )
            }
        }
        row.addView(spacerH(10))
        row.addView(
            texts,
            LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f,
            ),
        )
        return row
    }

    private fun storageBars(
        p: CfTheme.Palette,
        st: AccountState,
        usage: AccountUsage,
        snap: ResourcesSnapshot?,
    ): View {
        val block = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        block.addView(
            CfTheme.text(
                activity, "存储", 13f, semibold = true,
                color = p.onSurfaceVariant,
            ),
        )
        val kvStorage = usageSection(usage, "kv_storage", null, "KV 存储")
        block.addView(spacer(10))
        block.addView(
            storageBar(
                p, "KV 存储", kvStorage,
                lineValue(kvStorage, "字节", "byteCount"),
                QuotaLimits.KV_STORAGE_BYTES,
            ),
        )
        val d1Sizes = snap?.d1Databases?.items
            ?.mapNotNull { it.fileSize }.orEmpty()
        block.addView(spacer(12))
        block.addView(
            storageBar(
                p, "D1 存储", section = null,
                usedBytes = if (d1Sizes.isEmpty()) null else d1Sizes.sum(),
                limitBytes = QuotaLimits.D1_STORAGE_BYTES,
                missingText = "无本地数据",
            ),
        )
        val r2Storage = usageSection(usage, "r2_storage", null, "R2 存储")
        val r2Payload = lineValue(r2Storage, "payloadSize")
        val r2Metadata = lineValue(r2Storage, "metadataSize") ?: 0L
        block.addView(spacer(12))
        block.addView(
            storageBar(
                p, "R2 存储", r2Storage,
                usedBytes = r2Payload?.plus(r2Metadata),
                limitBytes = QuotaLimits.R2_STORAGE_BYTES,
            ),
        )
        block.addView(spacer(4))
        block.addView(
            detailToggle(
                p, st, "storage",
                listOf(
                    "当前存量 vs 免费存量，存量对存量直接对照。",
                    "KV 存储：GraphQL 最新快照。",
                    "D1 存储：本地聚合 file_size 合计" +
                        "（接口原值，非 GraphQL 用量）；" +
                        "无本地 file_size 数据时拉取资源后显示。",
                    "R2 存储：payloadSize + metadataSize，" +
                        "GraphQL 最新快照。",
                ) + periodDetailLines(kvStorage) +
                    periodDetailLines(r2Storage),
            ),
        )
        return block
    }

    private fun storageBar(
        p: CfTheme.Palette,
        label: String,
        section: UsageSection?,
        usedBytes: Long?,
        limitBytes: Long,
        missingText: String = "无数据",
    ): View {
        val block = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        val head = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        head.addView(
            CfWidgets.icon(activity, R.drawable.ic_storage,
                p.onSurfaceVariant, 16),
        )
        head.addView(spacerH(6))
        head.addView(
            CfTheme.text(
                activity, label, 13f, semibold = true, color = p.onSurface,
            ),
            LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f,
            ),
        )
        when {
            section?.error != null -> {
                block.addView(head)
                block.addView(
                    CfTheme.text(
                        activity, section.error.message, 12f,
                        color = p.error,
                    ),
                )
            }
            usedBytes == null -> {
                block.addView(head)
                block.addView(
                    CfTheme.text(
                        activity, missingText, 12f,
                        color = p.onSurfaceVariant,
                    ),
                )
            }
            else -> {
                val meter = meterInfo(usedBytes, limitBytes)
                val color = statusColor(p, meter.percent)
                head.addView(
                    CfTheme.text(
                        activity, percentText(meter.percent), 13f,
                        semibold = true, color = color,
                    ),
                )
                block.addView(head)
                block.addView(spacer(6))
                block.addView(
                    QuotaMeterBarView(
                        activity, meter.fraction,
                        barColor = color, trackColor = p.surfaceHighest,
                    ).apply {
                        contentDescription =
                            "$label 已用 ${percentText(meter.percent)}"
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            CfTheme.dp(activity, 8),
                        )
                    },
                )
                block.addView(spacer(4))
                block.addView(
                    CfTheme.text(
                        activity,
                        "${QuotaLimits.formatBytes(usedBytes)} / " +
                            "${QuotaLimits.formatBytes(limitBytes)} · " +
                            "剩余 ${QuotaLimits.formatBytes(meter.remaining)} · " +
                            statusText(meter.status),
                        12f, color = p.onSurfaceVariant,
                    ),
                )
            }
        }
        return block
    }

    private fun r2OpsLine(
        p: CfTheme.Palette,
        st: AccountState,
        usage: AccountUsage,
        window: UsageWindow,
    ): View {
        val section = usageSection(usage, "r2_ops", window, "R2 操作")
        if (section?.error != null) return usageErrorRow(p, st, section)
        val total = lineValue(section, "总操作数", "总计", "total")
        val text = if (total == null) {
            "R2 操作（${window.label}）：无数据"
        } else {
            "R2 操作（${window.label}）" +
                "${QuotaLimits.formatCountFull(total)} · 无限额对照"
        }
        return LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(
                CfTheme.text(activity, text, 13f, color = p.onSurfaceVariant),
            )
            addView(
                detailToggle(
                    p, st, "r2-ops",
                    listOf(
                        if (total == null) {
                            "本次拉取未返回该区用量。"
                        } else {
                            "Class A/B 映射未核实，无官方限额对照，" +
                                "不计算百分比。"
                        },
                    ) + periodDetailLines(section),
                ),
            )
        }
    }

    /**
     * Local aggregate, trimmed to one essential-counts line
     * (was a title + two chip rows); provenance in 详情.
     */
    private fun localAggregateChips(
        p: CfTheme.Palette,
        st: AccountState,
        snap: ResourcesSnapshot,
    ): View {
        val block = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        block.addView(
            CfTheme.text(
                activity,
                "本地计数 · Zone ${snap.zones.items.size} · " +
                    "Workers ${snap.workers.items.size} · " +
                    "KV ${snap.kvNamespaces.items.size} · " +
                    "D1 ${snap.d1Databases.items.size} · " +
                    "R2 ${snap.r2Buckets.items.size}",
                12f, color = p.onSurfaceVariant,
            ),
        )
        block.addView(
            detailToggle(
                p, st, "local-counts",
                listOf(
                    "本地聚合为 GET 列表计数，非官方用量；" +
                        "拉取于 ${formatTime(snap.fetchedAtMillis)}" +
                        "（${relativeTimeText(snap.fetchedAtMillis)}）。",
                ),
            ),
        )
        return block
    }

    private fun noInterfaceLines(
        p: CfTheme.Palette,
        st: AccountState,
        usage: AccountUsage?,
    ): View {
        val block = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        val pages = usage?.let {
            usageSection(it, "pages", null, "Pages")
        }
        val d1Storage = usage?.let {
            usageSection(it, "d1_storage", null, "D1 存储")
        }
        // Short labels by default; why there is no number is 详情.
        listOf(
            "Pages 请求量：无接口",
            "D1 存储聚合：无接口",
        ).forEach { line ->
            block.addView(
                CfTheme.text(activity, line, 12f, color = p.faint),
            )
        }
        block.addView(
            detailToggle(
                p, st, "no-interface",
                listOf(
                    "Pages Functions 请求量：无接口" +
                        "（字段形状未核实，不猜查询、不编造数字）。",
                    "D1 存储 GraphQL 聚合：无接口" +
                        "（聚合方式未核实；上方 D1 存储条为" +
                        "本地 file_size 聚合）。",
                ) + periodDetailLines(pages) +
                    periodDetailLines(d1Storage),
            ),
        )
        // Keep the section references honest if slice A renames the
        // no-interface entries: their presence never changes copy.
        if (d1Storage?.error != null) {
            block.addView(
                CfTheme.text(
                    activity, d1Storage.error.message, 12f, color = p.error,
                ),
            )
        }
        return block
    }

    /** Error stays visible red; period/source move to 详情. */
    private fun usageErrorRow(
        p: CfTheme.Palette,
        st: AccountState,
        section: UsageSection,
    ): View = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        addView(
            CfTheme.text(
                activity,
                "${section.label}：${section.error?.message ?: "拉取失败"}",
                13f, color = p.error,
            ),
        )
        addView(
            detailToggle(
                p, st, "error-${section.key}",
                periodDetailLines(section),
            ),
        )
    }

    /**
     * Find a usage section by slice-A [UsageSection.key] + window,
     * falling back to a label match so a key rename degrades to the
     * same section instead of a blank dashboard. A null [window]
     * matches the (windowless) storage / no-interface sections.
     */
    private fun usageSection(
        usage: AccountUsage,
        key: String,
        window: UsageWindow?,
        labelHint: String,
    ): UsageSection? {
        val byKey = usage.sections.firstOrNull {
            it.key == key && (window == null || it.window == window)
        }
        if (byKey != null) return byKey
        return usage.sections.firstOrNull {
            it.label.contains(labelHint) &&
                (window == null || it.window == window)
        } ?: usage.sections.firstOrNull {
            it.label.contains(labelHint) && window == null
        }
    }

    /**
     * KV actionType value ("read"/"write"): a successful section
     * with no such line recorded zero of that action, which is a
     * real 0 — distinct from a missing/errored section (null).
     */
    private fun kvActionValue(
        section: UsageSection?,
        actionType: String,
    ): Long? {
        if (section == null || section.error != null) return null
        return lineValue(section, actionType) ?: 0L
    }

    /** First line whose label contains any hint (case-insensitive). */
    private fun lineValue(
        section: UsageSection?,
        vararg hints: String,
    ): Long? {
        if (section == null || section.error != null) return null
        for (hint in hints) {
            val line = section.lines.firstOrNull {
                it.label.contains(hint, ignoreCase = true)
            }
            if (line?.value != null) return line.value
        }
        return null
    }

    // ---- zones accordion + resource sections -------------------------
    // Expand/collapse flips the already-built content container in
    // place: only that zone's DNS / that section's rows appear, the
    // rest of the page (and scroll position) is untouched.

    private fun zonesSection(
        p: CfTheme.Palette,
        snap: ResourcesSnapshot,
        st: AccountState,
    ): View {
        val rows = mutableListOf<View>()
        rows += sectionHeaderRow(
            p, R.drawable.ic_globe, 4, "域名与 DNS",
            subtitle = sectionTimeText(snap),
            count = snap.zones.items.size,
            chevron = null, onClick = null,
        )
        sectionErrorRow(p, snap.zones)?.let { rows += it }
        if (snap.zones.items.isEmpty() && snap.zones.error == null) {
            rows += infoRow(p, "无域名（Zone）")
        }
        snap.zones.items.forEach { zone ->
            val dns = snap.dnsByZone[zone.id]
            val expanded = zone.id in st.expandedZones
            val chevron = CfWidgets.icon(
                activity, R.drawable.ic_expand_more,
                p.onSurfaceVariant, 20,
            ).apply { rotation = if (expanded) 180f else 0f }
            val dnsBlock = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                visibility = if (expanded) View.VISIBLE else View.GONE
            }
            when {
                dns == null -> dnsBlock.addView(infoRow(p, "未拉取 DNS 记录"))
                dns.error != null -> dnsBlock.addView(
                    CfTheme.text(
                        activity, dns.error.message, 13f, color = p.error,
                    ).apply {
                        setPadding(
                            CfTheme.dp(activity, 60),
                            CfTheme.dp(activity, 8),
                            CfTheme.dp(activity, 16),
                            CfTheme.dp(activity, 8),
                        )
                    },
                )
                dns.items.isEmpty() -> dnsBlock.addView(infoRow(p, "无 DNS 记录"))
                else -> dns.items.forEach { rec ->
                    dnsBlock.addView(dnsRow(p, rec.type, rec.name, listOfNotNull(
                        rec.content.ifEmpty { null },
                        rec.ttl?.let { if (it == 1L) "TTL 自动" else "TTL $it" },
                        rec.proxied?.let { if (it) "已代理" else "仅 DNS" },
                        rec.priority?.let { "priority $it" },
                    ).joinToString(" · ").ifEmpty { null }))
                }
            }
            if (dns?.truncated == true) {
                dnsBlock.addView(infoRow(p, "DNS 记录过多，仅显示前一部分"))
            }
            rows += CfWidgets.row(
                activity, p, R.drawable.ic_globe, tint = 4,
                title = zone.name.ifEmpty { zone.id },
                subtitle = listOfNotNull(
                    zone.status, zone.planName,
                    dns?.let {
                        it.error?.message ?: "DNS ${it.items.size} 条"
                    },
                ).joinToString(" · ").ifEmpty { null },
                trailing = chevron,
            ) {
                // Anchor on the chevron (inside the tapped row;
                // the row itself is not referenceable here).
                ScrollPreserve.toggleInPlace(chevron) {
                    val nowExpanded = zone.id !in st.expandedZones
                    if (nowExpanded) st.expandedZones.add(zone.id)
                    else st.expandedZones.remove(zone.id)
                    dnsBlock.visibility =
                        if (nowExpanded) View.VISIBLE else View.GONE
                    chevron.rotation = if (nowExpanded) 180f else 0f
                }
            }.apply {
                contentDescription = "域名 ${zone.name.ifEmpty { zone.id }}"
            }
            rows += dnsBlock
        }
        if (snap.zones.truncated) {
            rows += infoRow(p, "域名过多，仅显示前一部分")
        }
        return wrapWithTitle(p, "域名与 DNS", cardWithRows(p, rows))
    }

    private fun dnsRow(
        p: CfTheme.Palette,
        type: String,
        name: String,
        subtitle: String?,
    ): View = LinearLayout(activity).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(
            CfTheme.dp(activity, 60), CfTheme.dp(activity, 8),
            CfTheme.dp(activity, 16), CfTheme.dp(activity, 8),
        )
        addView(
            CfTheme.chip(
                activity, p, type, p.surfaceContainer, p.onSurfaceVariant,
            ),
        )
        addView(spacerH(10))
        addView(
            LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                addView(
                    CfTheme.text(activity, name, 14f, color = p.onSurface)
                        .apply {
                            maxLines = 1
                            ellipsize = TextUtils.TruncateAt.END
                        },
                )
                if (subtitle != null) {
                    addView(
                        CfTheme.text(
                            activity, subtitle, 12f,
                            color = p.onSurfaceVariant,
                        ).apply {
                            maxLines = 2
                            ellipsize = TextUtils.TruncateAt.END
                        },
                    )
                }
            },
            LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f,
            ),
        )
        addView(
            CfWidgets.icon(activity, R.drawable.ic_dns,
                p.onSurfaceVariant, 16),
        )
    }

    private fun <T> resourceSection(
        p: CfTheme.Palette,
        st: AccountState,
        key: String,
        title: String,
        iconRes: Int,
        tint: Int,
        snap: ResourcesSnapshot,
        section: ResourceSection<T>,
        emptyText: String,
        itemRow: (T) -> View,
    ): View {
        val collapsed = key in st.collapsedSections
        val chevron = CfWidgets.icon(
            activity, R.drawable.ic_expand_more, p.onSurfaceVariant, 20,
        ).apply { rotation = if (collapsed) 0f else 180f }
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            visibility = if (collapsed) View.GONE else View.VISIBLE
        }
        sectionErrorRow(p, section)?.let { content.addView(it) }
        if (section.items.isEmpty() && section.error == null) {
            content.addView(infoRow(p, emptyText))
        }
        section.items.forEach { content.addView(itemRow(it)) }
        if (section.truncated) {
            content.addView(infoRow(p, "数量过多，仅显示前一部分"))
        }
        val header = sectionHeaderRow(
            p, iconRes, tint, title,
            subtitle = sectionTimeText(snap),
            count = section.items.size,
            chevron = chevron,
        ) {
            ScrollPreserve.toggleInPlace(chevron) {
                val nowCollapsed = key !in st.collapsedSections
                if (nowCollapsed) st.collapsedSections.add(key)
                else st.collapsedSections.remove(key)
                content.visibility =
                    if (nowCollapsed) View.GONE else View.VISIBLE
                chevron.rotation = if (nowCollapsed) 0f else 180f
            }
        }
        return wrapWithTitle(
            p, title, cardWithRows(p, listOf(header, content)),
        )
    }

    /** Section title row inside its card: icon, title, count chip. */
    private fun sectionHeaderRow(
        p: CfTheme.Palette,
        iconRes: Int,
        tint: Int,
        title: String,
        subtitle: String,
        count: Int,
        chevron: View?,
        onClick: (() -> Unit)? = null,
    ): View = LinearLayout(activity).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(
            CfTheme.dp(activity, 16), CfTheme.dp(activity, 12),
            CfTheme.dp(activity, 16), CfTheme.dp(activity, 8),
        )
        if (onClick != null) {
            isClickable = true
            isFocusable = true
            contentDescription = "$title 区"
            foreground = CfWidgets.ripple(activity, p, 0f)
            setOnClickListener { onClick() }
        }
        addView(CfWidgets.iconDisc(activity, p, iconRes, tint))
        addView(spacerH(CfTheme.ICON_TEXT_GAP))
        addView(
            LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                addView(
                    CfTheme.text(
                        activity, title, 15f, semibold = true,
                        color = p.onSurface,
                    ),
                )
                addView(
                    CfTheme.text(
                        activity, subtitle, 12f,
                        color = p.onSurfaceVariant,
                    ),
                )
            },
            LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f,
            ),
        )
        addView(
            CfTheme.chip(
                activity, p, count.toString(), p.surfaceContainer,
                p.onSurfaceVariant,
            ),
        )
        if (chevron != null) {
            addView(spacerH(4))
            addView(chevron)
        }
    }

    private fun sourceFooter(p: CfTheme.Palette, st: AccountState): View {
        val usage = st.usage
        val detail = buildString {
            append("来源：资源列表为只读 GET，官方用量为只读 GraphQL Analytics")
            if (usage != null) {
                append("（拉取于 ${formatTime(usage.fetchedAtMillis)}）")
            }
            append("；本地聚合为列表计数，非官方用量。")
            append("免费限额为官方核实值（docs/quota-limits.md），")
            append("周期不对齐处只作参考对照或不计算百分比。")
            append("Token 默认不保存；用量需 Account Analytics Read 权限。")
        }
        return LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(
                CfTheme.dp(activity, CfTheme.GUTTER + 4),
                CfTheme.dp(activity, 20),
                CfTheme.dp(activity, CfTheme.GUTTER + 4),
                CfTheme.dp(activity, 8),
            )
            addView(
                CfTheme.text(
                    activity, "来源：只读 GET + GraphQL", 12f,
                    color = p.faint,
                ),
            )
            addView(detailToggle(p, st, "source", listOf(detail)))
        }
    }

    // ---- shared view helpers -----------------------------------------

    private fun sectionTimeText(snap: ResourcesSnapshot): String {
        val stale = snap.isStale(System.currentTimeMillis())
        return relativeTimeText(snap.fetchedAtMillis) +
            if (stale) " · 已过期" else ""
    }

    /**
     * Local relative-time text （刚刚 / x分钟前 / x小时前 / x天前）.
     * Slice A owns a core equivalent; duplicated tiny here on
     * purpose so this slice does not couple to core (merge later
     * if the core helper lands with the same wording).
     */
    private fun relativeTimeText(
        millis: Long,
        nowMillis: Long = System.currentTimeMillis(),
    ): String {
        val diff = nowMillis - millis
        return when {
            diff < 60_000L -> "刚刚"
            diff < 60 * 60_000L -> "${diff / 60_000L}分钟前"
            diff < 24 * 60 * 60_000L -> "${diff / (60 * 60_000L)}小时前"
            else -> "${diff / (24 * 60 * 60_000L)}天前"
        }
    }

    private fun sectionErrorRow(
        p: CfTheme.Palette,
        section: ResourceSection<*>,
    ): View? {
        val error = section.error ?: return null
        val label = if (section.isPermissionError) {
            "无权限：${error.message}"
        } else {
            error.message
        }
        return CfWidgets.row(
            activity, p, R.drawable.ic_warning, tint = 0,
            title = label, danger = true,
        )
    }

    private fun row(
        p: CfTheme.Palette,
        iconRes: Int,
        tint: Int,
        title: String,
        subtitle: String?,
    ): View = CfWidgets.row(activity, p, iconRes, tint, title, subtitle)

    private fun infoRow(p: CfTheme.Palette, text: String): View =
        CfTheme.text(activity, text, 13f, color = p.onSurfaceVariant).apply {
            setPadding(
                CfTheme.dp(activity, 16), CfTheme.dp(activity, 10),
                CfTheme.dp(activity, 16), CfTheme.dp(activity, 10),
            )
        }

    /** Card with gutter margins; rows separated by hairline dividers. */
    private fun cardWithRows(
        p: CfTheme.Palette,
        rows: List<View>,
        dividerAfterFirst: Boolean = false,
    ): View {
        val card = CfTheme.card(activity, p).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply {
                marginStart = CfTheme.dp(activity, CfTheme.GUTTER)
                marginEnd = CfTheme.dp(activity, CfTheme.GUTTER)
            }
        }
        rows.forEachIndexed { index, rowView ->
            if (index > 0 && (!dividerAfterFirst || index == 1)) {
                // Token card: divider only under its status header;
                // other cards divide every row. A GONE content row
                // still carries its divider, hidden with the card's
                // clipped outline at the header's bottom edge.
                if (rowView.visibility != View.GONE || dividerAfterFirst) {
                    card.addView(CfTheme.divider(activity, p))
                }
            }
            card.addView(rowView)
        }
        return card
    }

    private fun wrapWithTitle(
        p: CfTheme.Palette,
        title: String,
        card: View,
    ): View = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        addView(CfTheme.sectionTitle(activity, p, title))
        addView(card)
    }

    /** Legacy grouped card (account card / empty state). */
    private fun group(
        p: CfTheme.Palette,
        rows: List<View>,
        title: String?,
    ): View {
        val card = cardWithRows(p, rows)
        if (title == null) {
            return LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, CfTheme.dp(activity, 12), 0, 0)
                addView(card)
            }
        }
        return wrapWithTitle(p, title, card)
    }

    private fun spacer(dp: Int): View = View(activity).apply {
        layoutParams = LinearLayout.LayoutParams(1, CfTheme.dp(activity, dp))
    }

    private fun spacerH(dp: Int): View = View(activity).apply {
        layoutParams = LinearLayout.LayoutParams(CfTheme.dp(activity, dp), 1)
    }

    private fun formatTime(millis: Long): String =
        SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault())
            .format(Date(millis))

    // ---- slice-A contract adapter ------------------------------------
    // Single place that touches core.QuotaLimits' meter shape.
    // Verified against the landed slice A: QuotaLimits.meter(used,
    // limit) -> Meter(remaining/percent/fraction/status),
    // QuotaStatus NORMAL/NEAR/OVER, constants via the alias names
    // WORKERS_DAILY_REQUESTS / KV_DAILY_READS / KV_DAILY_WRITES /
    // D1_DAILY_ROWS_READ / D1_DAILY_ROWS_WRITTEN (canonical
    // WORKERS_DAILY etc.) + KV/D1/R2_STORAGE_BYTES,
    // formatCountFull (grouped; formatCount is compact),
    // formatBytes, trendFractions(List<Long>).

    private data class MeterInfo(
        val remaining: Long,
        val percent: Double,
        val fraction: Float,
        val status: QuotaStatus,
    )

    private fun meterInfo(used: Long, limit: Long): MeterInfo {
        val meter = QuotaLimits.meter(used, limit)
        return MeterInfo(
            remaining = meter.remaining,
            percent = meter.percent,
            fraction = meter.fraction.toFloat(),
            status = meter.status,
        )
    }

    /** Threshold colours: <70 primary blue, 70-90 amber, >90 red. */
    private fun statusColor(p: CfTheme.Palette, percent: Double): Int =
        when {
            percent > 90.0 -> p.error
            percent >= 70.0 ->
                if (p.dark) CfTheme.WARNING_LIFT else CfTheme.WARNING
            else -> p.primary
        }

    /** 正常 / 接近限额 / 已超限额, from slice A's [QuotaStatus]
     *  (NEAR >= 70%, OVER >= 100%; colour above 90% is hotter). */
    private fun statusText(status: QuotaStatus): String = when (status) {
        QuotaStatus.NORMAL -> "正常"
        QuotaStatus.NEAR -> "接近限额"
        QuotaStatus.OVER -> "已超限额"
    }

    private fun percentText(percent: Double): String =
        "${percent.roundToLong()}%"

    private fun dailyAverage(used: Long, window: UsageWindow): Long {
        val days = when (window) {
            UsageWindow.TODAY -> 1L
            UsageWindow.D7 -> 7L
            UsageWindow.D30 -> 30L
        }
        return (used.toDouble() / days).roundToLong()
    }

    companion object {
        const val TAG_SCROLL = "resources-scroll"
        const val TAG_TEMPLATE_WEBVIEW = "resources-template-webview"
        private const val TEMPLATE_HEIGHT_DP = 220

        /** Enter auto-refresh threshold: snapshot/usage older than
         *  this (or missing) refreshes silently with a saved Token. */
        private const val AUTO_REFRESH_STALE_MS: Long = 10 * 60 * 1000L

        /** Usage section keys rendered explicitly in the dashboard. */
        private val KNOWN_USAGE_KEYS: Set<String> = setOf(
            "workers", "kv_ops", "kv_storage", "d1_rows",
            "d1_storage", "r2_ops", "r2_storage", "pages",
        )
    }
}
