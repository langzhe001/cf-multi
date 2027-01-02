package io.github.cfmulti.cf_multi.ui

import android.app.Activity
import android.content.Context
import android.text.Editable
import android.text.InputFilter
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import io.github.cfmulti.cf_multi.R
import io.github.cfmulti.cf_multi.core.Account
import io.github.cfmulti.cf_multi.core.GlobalSearchIndex
import io.github.cfmulti.cf_multi.core.GlobalSearchKind
import io.github.cfmulti.cf_multi.core.GlobalSearchLogic
import io.github.cfmulti.cf_multi.core.GlobalSearchOutcome
import io.github.cfmulti.cf_multi.core.GlobalSearchResult
import io.github.cfmulti.cf_multi.core.GlobalSearchSection
import io.github.cfmulti.cf_multi.core.ResourcesSnapshot
import java.util.concurrent.Executors

/**
 * 全局搜索 page (Phase2 slice B): search every account plus its
 * cached resources (zone/DNS/Worker/KV/D1/R2) from the local
 * snapshot cache only — ZERO network requests, ever. Accounts
 * without a cached snapshot contribute only their account fields;
 * the page says so (no-cache banner / empty state) instead of
 * pretending to have searched their resources.
 *
 * Host wiring (coordinator; this slice deliberately does not edit
 * MainActivity, which slice A is touching):
 *
 * ```
 * val page = GlobalSearchPage(
 *     activity = this,
 *     paletteProvider = { palette() },
 *     accountsProvider = { accountStore.accounts },
 *     // Cache-only read, same per-account degrade pattern as
 *     // quotaSummaries(); called off the UI thread by the page.
 *     snapshotProvider = { id ->
 *         try { resourcesStore.loadSnapshot(id) }
 *         catch (e: Exception) { null }
 *     },
 *     onBack = { closeOverlay() },
 *     onOpen = { accountId, section ->
 *         // Open that account's ResourcesPage and expand
 *         // section.key ("workers"/"kv"/"d1"/"r2" collapsible
 *         // keys; "zones" = domain/DNS area; "account" = just
 *         // the account/resources page top).
 *     },
 *     // Optional richer tap: full result incl. zoneId for the
 *     // per-zone DNS accordion. When set it replaces onOpen.
 *     onOpenResult = { result -> /* result.zoneId … */ },
 * )
 * // On overlay close / theme rebuild: page.destroy()
 * ```
 *
 * The index is built once per cache load on a background thread
 * (snapshot reads decrypt the encrypted KV); keystrokes then run
 * the pure [GlobalSearchIndex.search] scan synchronously.
 * [refresh] rebuilds the view tree with the current palette
 * (query kept, cache not re-read); [reload] re-reads the cache.
 */
class GlobalSearchPage(
    private val activity: Activity,
    private val paletteProvider: () -> CfTheme.Palette,
    /** Live account list; read on the page's background thread. */
    private val accountsProvider: () -> List<Account>,
    /**
     * Cached snapshot for one account, or null when none is
     * cached. May block (encrypted-KV decrypt) — always called
     * off the UI thread. A throw degrades that account to
     * no-cache, never fails the page.
     */
    private val snapshotProvider: (String) -> ResourcesSnapshot?,
    private val onBack: () -> Unit = {},
    /** Tap: (accountId, section) for the coordinator to jump to
     *  that account's resources page and expand the section. */
    private val onOpen: (String, GlobalSearchSection) -> Unit =
        { _, _ -> },
    /** Optional richer tap with the full result (zoneId etc.);
     *  when non-null it is called instead of [onOpen]. */
    private val onOpenResult: ((GlobalSearchResult) -> Unit)? = null,
    initialQuery: String = "",
) : FrameLayout(activity) {

    private val palette: CfTheme.Palette get() = paletteProvider()
    private val executor = Executors.newSingleThreadExecutor()
    private var destroyed = false
    private var loadGeneration = 0

    private var query: String = initialQuery
    private var index: GlobalSearchIndex? = null
    private var loadFailed = false

    private var shellBuiltOnce = false
    private lateinit var searchField: EditText
    private lateinit var clearButton: View
    private lateinit var body: LinearLayout
    private lateinit var scrollView: ScrollView

    init {
        buildShell()
        reload()
    }

    /** Stop the loader thread; host calls on overlay close. */
    fun destroy() {
        destroyed = true
        executor.shutdownNow()
    }

    /** Rebuild with the current palette; query and index kept. */
    fun refresh() {
        if (destroyed) return
        val savedScrollY = ScrollPreserve.capture(this)
        buildShell()
        renderResults()
        ScrollPreserve.restoreIn(this, savedScrollY)
    }

    /** Re-read accounts + cached snapshots and rebuild the index. */
    fun reload() {
        if (destroyed) return
        val generation = ++loadGeneration
        index = null
        loadFailed = false
        renderResults()
        executor.execute {
            val built = try {
                val accounts = accountsProvider()
                // Per-account degrade (quotaSummaries pattern): one
                // unreadable snapshot = that account has no cache.
                val snapshots = accounts.associate { account ->
                    account.id to try {
                        snapshotProvider(account.id)
                    } catch (_: Exception) {
                        null
                    }
                }
                GlobalSearchIndex(accounts, snapshots)
            } catch (_: Exception) {
                null
            }
            activity.runOnUiThread {
                if (destroyed || generation != loadGeneration) {
                    return@runOnUiThread
                }
                index = built
                loadFailed = built == null
                renderResults()
            }
        }
    }

    // ---- shell ------------------------------------------------------

    private fun buildShell() {
        removeAllViews()
        val p = palette
        val backdrop = CfWidgets.backdrop(activity, p)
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
        column.addView(header(p))
        column.addView(searchWrap(p))
        body = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            tag = TAG_RESULTS
            setPadding(
                0, 0, 0,
                CfTheme.dp(activity, CfTheme.BOTTOM_BAR_CLEARANCE_DP),
            )
        }
        scrollView = ScrollView(activity).apply {
            isFillViewport = true
            addView(
                body,
                LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ),
            )
        }
        column.addView(
            scrollView,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f,
            ),
        )
        // Autofocus only on first build: a theme-refresh rebuild
        // must not pop the keyboard over whatever the user is doing.
        if (!shellBuiltOnce) {
            shellBuiltOnce = true
            searchField.post {
                if (destroyed) return@post
                searchField.requestFocus()
                val imm = activity
                    .getSystemService(Context.INPUT_METHOD_SERVICE)
                    as? InputMethodManager
                imm?.showSoftInput(
                    searchField, InputMethodManager.SHOW_IMPLICIT)
            }
        }
    }

    private fun header(p: CfTheme.Palette): LinearLayout =
        LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(
                LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(
                        CfTheme.dp(activity, 8), CfTheme.dp(activity, 12),
                        CfTheme.dp(activity, CfTheme.GUTTER),
                        CfTheme.dp(activity, 4),
                    )
                    addView(
                        CfWidgets.iconButton(
                            activity, p, R.drawable.ic_chevron_left, "返回",
                        ) { onBack() },
                    )
                    addView(
                        CfTheme.text(
                            activity, "全局搜索", 20f,
                            semibold = true, color = p.onSurface,
                        ),
                        LinearLayout.LayoutParams(
                            0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f,
                        ),
                    )
                },
            )
            addView(
                CfTheme.text(
                    activity,
                    "全部账号与已缓存资源 · 仅本地缓存，不发起请求",
                    13f, color = p.onSurfaceVariant,
                ).apply {
                    setPadding(
                        CfTheme.dp(activity, CfTheme.GUTTER), 0,
                        CfTheme.dp(activity, CfTheme.GUTTER), 0,
                    )
                },
            )
        }

    private fun searchWrap(p: CfTheme.Palette): FrameLayout {
        val wrap = FrameLayout(activity)
        searchField = CfWidgets.input(
            activity, p,
            "搜索账号、域名、Worker、KV、D1、R2",
            initial = query,
            inputType = InputType.TYPE_CLASS_TEXT,
        ).apply {
            tag = TAG_SEARCH
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            filters = arrayOf(
                InputFilter.LengthFilter(GlobalSearchLogic.MAX_QUERY_LENGTH),
            )
            setPadding(
                CfTheme.dp(activity, 44), CfTheme.dp(activity, 14),
                CfTheme.dp(activity, 44), CfTheme.dp(activity, 14),
            )
            setSelection(text.length)
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(
                    s: CharSequence?, a: Int, b: Int, c: Int,
                ) {}
                override fun onTextChanged(
                    s: CharSequence?, a: Int, b: Int, c: Int,
                ) {}
                override fun afterTextChanged(s: Editable?) {
                    val value = s?.toString() ?: ""
                    if (value == query) return
                    query = value
                    renderResults()
                    scrollView.scrollTo(0, 0)
                }
            })
        }
        wrap.addView(
            searchField,
            LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )
        wrap.addView(
            CfWidgets.icon(activity, R.drawable.ic_search,
                p.onSurfaceVariant, 20).apply {
                layoutParams = LayoutParams(
                    CfTheme.dp(activity, 20), CfTheme.dp(activity, 20),
                    Gravity.START or Gravity.CENTER_VERTICAL,
                ).apply { marginStart = CfTheme.dp(activity, 14) }
            },
        )
        clearButton = CfWidgets.iconButton(
            activity, p, R.drawable.ic_clear, "清除搜索",
        ) {
            searchField.setText("")
            query = ""
            renderResults()
        }.apply {
            layoutParams = LayoutParams(
                CfTheme.dp(activity, 40), CfTheme.dp(activity, 40),
                Gravity.END or Gravity.CENTER_VERTICAL,
            )
            visibility = if (query.isEmpty()) View.GONE else View.VISIBLE
        }
        wrap.addView(clearButton)
        wrap.layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply {
            marginStart = CfTheme.dp(activity, CfTheme.GUTTER)
            marginEnd = CfTheme.dp(activity, CfTheme.GUTTER)
            topMargin = CfTheme.dp(activity, 12)
            bottomMargin = CfTheme.dp(activity, 4)
        }
        return wrap
    }

    // ---- results ----------------------------------------------------

    private fun renderResults() {
        if (!::body.isInitialized) return
        val p = palette
        clearButton.visibility =
            if (query.isEmpty()) View.GONE else View.VISIBLE
        body.removeAllViews()

        val idx = index
        when {
            loadFailed -> body.addView(
                stateView(
                    p, R.drawable.ic_warning, "读取本地缓存失败",
                    "账号或资源缓存暂时读不出来，搜索未执行。",
                    actionLabel = "重试",
                ) { reload() },
            )
            idx == null -> body.addView(
                stateView(
                    p, R.drawable.ic_schedule, "正在读取本地缓存",
                    "只读本机已缓存的资源快照，不发起网络请求。",
                ),
            )
            else -> renderOutcome(
                p,
                idx.search(query, System.currentTimeMillis()),
            )
        }
    }

    private fun renderOutcome(p: CfTheme.Palette, outcome: GlobalSearchOutcome) {
        if (outcome.accountCount == 0) {
            body.addView(
                stateView(
                    p, R.drawable.ic_cloud, "还没有账号",
                    "添加账号并在资源页拉取一次后，即可在这里跨账号搜索。",
                ),
            )
            return
        }
        if (outcome.query.isEmpty()) {
            body.addView(
                if (outcome.hasCache) {
                    stateView(
                        p, R.drawable.ic_search, "搜索全部账号与已缓存资源",
                        "已索引 ${outcome.indexedResourceCount} 个缓存资源 · " +
                            "${outcome.cachedAccountCount}/${outcome.accountCount} " +
                            "个账号有资源缓存。结果标注缓存时间，过期会明示。",
                    )
                } else {
                    stateView(
                        p, R.drawable.ic_search_off, "尚无资源缓存",
                        "目前只能搜索账号本身（备注、名称、邮箱、分组）。" +
                            "在任一账号的资源页拉取一次后，域名、Worker、" +
                            "KV、D1、R2 即可在这里跨账号搜索。",
                    )
                },
            )
            return
        }
        if (outcome.results.isEmpty()) {
            body.addView(
                if (outcome.hasCache) {
                    stateView(
                        p, R.drawable.ic_search_off, "没有匹配结果",
                        "已搜索 ${outcome.indexedResourceCount} 个缓存资源与 " +
                            "${outcome.accountCount} 个账号，换个关键词试试。",
                    )
                } else {
                    stateView(
                        p, R.drawable.ic_search_off, "没有匹配的账号",
                        "尚无资源缓存，本次只搜索了账号本身；" +
                            "在资源页拉取后才能搜域名、Worker、KV、D1、R2。",
                    )
                },
            )
            return
        }
        if (!outcome.hasCache) {
            body.addView(banner(
                p,
                "尚无资源缓存，以下仅为账号匹配；" +
                    "在资源页拉取后即可搜域名、Worker、KV、D1、R2。",
            ))
        } else if (outcome.cachedAccountCount < outcome.accountCount) {
            body.addView(banner(
                p,
                "${outcome.cachedAccountCount}/${outcome.accountCount} " +
                    "个账号有资源缓存，其余账号仅按账号信息匹配。",
            ))
        }
        for (group in outcome.grouped()) {
            body.addView(
                CfTheme.sectionTitle(
                    activity, p,
                    "${group.kind.label} · ${group.results.size}",
                ),
            )
            body.addView(cardWithRows(
                p,
                group.results.map { resultRow(p, outcome, it) },
            ))
        }
        val notes = listOfNotNull(
            if (outcome.truncated) {
                "共 ${outcome.totalMatches} 条，仅显示前 " +
                    "${outcome.results.size} 条，缩小关键词查看更多。"
            } else {
                null
            },
            if (outcome.indexTruncated) {
                "缓存资源过多，索引已达上限，部分资源未纳入搜索。"
            } else {
                null
            },
        )
        for (note in notes) body.addView(footerNote(p, note))
    }

    private fun resultRow(
        p: CfTheme.Palette,
        outcome: GlobalSearchOutcome,
        result: GlobalSearchResult,
    ): View {
        val (iconRes, tint) = when (result.kind) {
            GlobalSearchKind.ACCOUNT -> R.drawable.ic_person to 5
            GlobalSearchKind.ZONE -> R.drawable.ic_globe to 4
            GlobalSearchKind.DNS -> R.drawable.ic_dns to 4
            GlobalSearchKind.WORKER -> R.drawable.ic_bolt to 0
            GlobalSearchKind.KV -> R.drawable.ic_key to 1
            GlobalSearchKind.D1 -> R.drawable.ic_database to 2
            GlobalSearchKind.R2 -> R.drawable.ic_storage to 3
        }
        val subtitle = if (result.kind == GlobalSearchKind.ACCOUNT) {
            result.detail ?: result.kind.label
        } else {
            listOfNotNull(
                result.accountDisplay,
                result.kind.label,
                result.detail,
                result.staleLabel(outcome.searchedAtMillis)
                    ?.let { "缓存 $it" },
            ).joinToString(" · ")
        }
        return CfWidgets.row(
            activity, p, iconRes, tint, result.name, subtitle,
        ) {
            val rich = onOpenResult
            if (rich != null) rich(result)
            else onOpen(result.accountId, result.section)
        }.apply {
            tag = "global-search-result-${result.kind.name}-" +
                "${result.accountId}-${result.resourceId ?: result.name}"
            contentDescription = "${result.kind.label} ${result.name}，" +
                "账号 ${result.accountDisplay}"
        }
    }

    // ---- shared pieces (ResourcesPage / AccountListPage geometry) ---

    private fun cardWithRows(
        p: CfTheme.Palette,
        rows: List<View>,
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
            if (index > 0) card.addView(CfTheme.divider(activity, p))
            card.addView(rowView)
        }
        return card
    }

    private fun banner(p: CfTheme.Palette, text: String): View =
        CfTheme.text(activity, text, 13f, color = p.onSurfaceVariant)
            .apply {
                tag = TAG_BANNER
                setPadding(
                    CfTheme.dp(activity, CfTheme.GUTTER + 4),
                    CfTheme.dp(activity, 12),
                    CfTheme.dp(activity, CfTheme.GUTTER + 4),
                    CfTheme.dp(activity, 4),
                )
            }

    private fun footerNote(p: CfTheme.Palette, text: String): View =
        CfTheme.text(activity, text, 12f, color = p.faint).apply {
            setPadding(
                CfTheme.dp(activity, CfTheme.GUTTER + 4),
                CfTheme.dp(activity, 16),
                CfTheme.dp(activity, CfTheme.GUTTER + 4),
                CfTheme.dp(activity, 4),
            )
        }

    private fun stateView(
        p: CfTheme.Palette,
        iconRes: Int,
        title: String,
        subtitle: String,
        actionLabel: String? = null,
        onAction: (() -> Unit)? = null,
    ): LinearLayout = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
        tag = TAG_STATE
        setPadding(
            CfTheme.dp(activity, 32), CfTheme.dp(activity, 56),
            CfTheme.dp(activity, 32), CfTheme.dp(activity, 32),
        )
        addView(CfWidgets.iconDisc(activity, p, iconRes, tint = 0))
        addView(View(activity), LinearLayout.LayoutParams(
            1, CfTheme.dp(activity, 16)))
        addView(CfTheme.text(
            activity, title, 16f, semibold = true, color = p.onSurface))
        addView(View(activity), LinearLayout.LayoutParams(
            1, CfTheme.dp(activity, 6)))
        addView(CfTheme.text(
            activity, subtitle, 13f, color = p.onSurfaceVariant).apply {
            gravity = Gravity.CENTER
        })
        if (actionLabel != null && onAction != null) {
            addView(View(activity), LinearLayout.LayoutParams(
                1, CfTheme.dp(activity, 20)))
            addView(CfWidgets.primaryButton(
                activity, p, actionLabel, iconRes = R.drawable.ic_refresh,
            ) { onAction() })
        }
    }

    companion object {
        const val TAG_SEARCH = "global-search-input"
        const val TAG_RESULTS = "global-search-results"
        const val TAG_STATE = "global-search-state"
        const val TAG_BANNER = "global-search-banner"
    }
}
