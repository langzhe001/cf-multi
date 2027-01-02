package io.github.cfmulti.cf_multi.ui

import android.app.Activity
import android.graphics.Color
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.InputFilter
import android.text.InputType
import android.text.TextUtils
import android.text.TextWatcher
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import io.github.cfmulti.cf_multi.R
import io.github.cfmulti.cf_multi.core.Account
import io.github.cfmulti.cf_multi.core.LoginExpiry
import io.github.cfmulti.cf_multi.core.LoginState
import io.github.cfmulti.cf_multi.core.OpenMode
import io.github.cfmulti.cf_multi.core.PrefetchPlanner
import io.github.cfmulti.cf_multi.core.QuotaHealth
import io.github.cfmulti.cf_multi.core.QuotaLimits
import io.github.cfmulti.cf_multi.core.QuotaMetric
import io.github.cfmulti.cf_multi.core.QuotaSummary
import io.github.cfmulti.cf_multi.core.QuotaSummaryLogic
import io.github.cfmulti.cf_multi.web.WebNavPolicy
import java.text.NumberFormat
import java.util.Locale
import kotlin.math.roundToLong

/**
 * Account list (lib/pages/account_list_page.dart): search, add / rename /
 * delete (long-press menu), reorder mode (up/down buttons + long-press
 * drag handle), avatar colour, login-state chip, tap to open, fast-switch
 * button that only marks the active account. Copy is verbatim Chinese
 * from the Dart page.
 *
 * Phase 2 slice A: a card whose account landed on the dashboard
 * login page (persisted badge set via [loginExpiredIds], or a core
 * EXPIRED record from before the set existed) shows a 登录已过期
 * badge plus a one-tap 重新登录 button; the host opens that
 * account's isolated dashboard at the login URL, where the vault
 * fill is offered. Reorder mode hides both, like the quota area.
 *
 * Phase 1 additions: per-card quota summary (health dot, Workers bar +
 * remaining percent, metric dots; only when the gateway has a cached
 * summary — no summary, no quota layout at all), a persisted
 * sort-by-usage toggle (manual reorder is disabled while it is on), and
 * group sections with persisted collapse + per-group refresh (flat list
 * exactly as before when no account has a group). Reorder mode always
 * shows the flat manual list, ignoring sections, and hides the quota
 * area so dragging stays usable. Searching keeps the gateway's scored
 * order (usage sort does not re-order search results) and forces group
 * sections expanded.
 *
 * Card final layout: avatar top-left on the same row as the name,
 * health dot immediately after the name text, note/ID sub-row below,
 * resources/switch/more icon row at the right. No 未检测 badge, no
 * 当前 word and no blue vertical bar on the card: the selected
 * (active) account is marked only by a blue (palette primary) border
 * plus a subtle primary-tinted elevation glow. The Workers bar spans
 * the full card content width on one row with the bare remaining
 * percent and the (up to five) metric dots right-aligned. An expired
 * login shows exactly one 登录已过期 badge plus 重新登录, never a
 * duplicate status chip.
 */
class AccountListPage(
    private val activity: Activity,
    private val gateway: AccountGateway,
    private val paletteProvider: () -> CfTheme.Palette,
    private val onOpenAccount: (AccountUi) -> Unit,
    /** Wipe the isolated profile before the record is deleted; if it
     *  throws, the record stays (main.dart onDeleteAccountData). */
    private val onDeleteAccountData: ((AccountUi) -> Unit)? = null,
    /** Open the 资源与额度 page for an account (card icon / menu row).
     *  The host live-reads the core record by id before showing it. */
    private val onOpenResources: (AccountUi) -> Unit = {},
    /** Persisted 登录已过期 badge ids (UiStateStore tail key),
     *  re-read on every list refresh. Default: nothing badged. */
    private val loginExpiredIds: () -> Set<String> = { emptySet() },
    /** One-tap 重新登录 for a badged card; the host opens that
     *  account's dashboard at LoginExpiry.LOGIN_URL. Null falls back
     *  to [onOpenAccount] (the dashboard redirects to login anyway). */
    private val onReloginAccount: ((AccountUi) -> Unit)? = null,
    /** Global search over cached resources; null = entry hidden. */
    private val onOpenGlobalSearch: (() -> Unit)? = null,
) : FrameLayout(activity) {

    private var query: String = ""

    /** Search text, so the host can preserve it across a theme rebuild. */
    var searchQuery: String
        get() = query
        set(value) { query = value }
    private var reorderMode: Boolean = false
    private var opening: Boolean = false
    // Badge ids snapshot for the current refreshList pass, so every
    // card in one render judges the same set.
    private var loginExpiredSnapshot: Set<String> = emptySet()

    private lateinit var headerActions: LinearLayout
    private lateinit var searchField: EditText
    private lateinit var clearSearch: FrameLayout
    private lateinit var reorderHint: LinearLayout
    private lateinit var listColumn: LinearLayout
    private lateinit var scrollView: ScrollView

    private val palette: CfTheme.Palette get() = paletteProvider()

    init {
        rebuildAll()
    }

    /** Rebuild chrome + list (theme change / external mutation). */
    fun refresh() = rebuildAll()

    private fun rebuildAll() {
        val savedScrollY = ScrollPreserve.capture(this)
        removeAllViews()
        val p = palette
        val backdrop = CfWidgets.backdrop(activity, p)
        addView(backdrop, LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT))

        val column = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        backdrop.addView(column, LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT))

        headerActions = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        column.addView(CfTheme.pageHeader(activity, p, "账号",
            listOf(headerActions)))

        // Search field with prefix icon + clear button.
        val searchWrap = FrameLayout(activity)
        searchField = CfWidgets.input(activity, p,
            "搜索备注、账号名称、邮箱、分组或 Account ID", initial = query,
            inputType = InputType.TYPE_CLASS_TEXT).apply {
            tag = TAG_SEARCH
            setPadding(CfTheme.dp(activity, 44), CfTheme.dp(activity, 14),
                CfTheme.dp(activity, 44), CfTheme.dp(activity, 14))
            setSelection(text.length)
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int,
                                               b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int,
                                           b: Int, c: Int) {}
                override fun afterTextChanged(s: Editable?) {
                    val value = s?.toString() ?: ""
                    if (value == query) return
                    query = value
                    if (value.trim().isNotEmpty()) reorderMode = false
                    refreshList()
                }
            })
        }
        searchWrap.addView(searchField, LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT))
        searchWrap.addView(CfWidgets.icon(activity, R.drawable.ic_search,
            p.onSurfaceVariant, 20).apply {
            layoutParams = LayoutParams(CfTheme.dp(activity, 20),
                CfTheme.dp(activity, 20), Gravity.START or
                    Gravity.CENTER_VERTICAL).apply {
                marginStart = CfTheme.dp(activity, 14)
            }
        })
        clearSearch = CfWidgets.iconButton(activity, p, R.drawable.ic_clear,
            "清除搜索") {
            searchField.setText("")
            query = ""
            refreshList()
        }.apply {
            layoutParams = LayoutParams(CfTheme.dp(activity, 40),
                CfTheme.dp(activity, 40), Gravity.END or Gravity.CENTER_VERTICAL)
        }
        searchWrap.addView(clearSearch)
        column.addView(searchWrap, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            marginStart = CfTheme.dp(activity, CfTheme.GUTTER)
            marginEnd = CfTheme.dp(activity, CfTheme.GUTTER)
            topMargin = CfTheme.dp(activity, 4)
            bottomMargin = CfTheme.dp(activity, 12)
        })

        reorderHint = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(CfTheme.dp(activity, CfTheme.GUTTER), 0,
                CfTheme.dp(activity, CfTheme.GUTTER), CfTheme.dp(activity, 8))
            visibility = View.GONE
        }
        column.addView(reorderHint)

        listColumn = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(CfTheme.dp(activity, CfTheme.GUTTER), 0,
                CfTheme.dp(activity, CfTheme.GUTTER), CfTheme.dp(activity, CfTheme.BOTTOM_BAR_CLEARANCE_DP))
        }
        scrollView = ScrollView(activity).apply {
            isFillViewport = true
            addView(listColumn, LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        column.addView(scrollView, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        // Extended FAB above the floating bottom bar.
        val fab = CfWidgets.primaryButton(activity, p, "添加账号",
            iconRes = R.drawable.ic_person_add) { showEditDialog(null) }
            .apply {
                tag = TAG_FAB
                background = CfTheme.rounded(p.primary, 28f, activity)
                layoutParams = LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.BOTTOM or Gravity.END).apply {
                    marginEnd = CfTheme.dp(activity, CfTheme.GUTTER)
                    bottomMargin = CfTheme.dp(activity, 104)
                }
            }
        backdrop.addView(fab)

        refreshList()
        ScrollPreserve.restoreIn(this, savedScrollY)
    }

    private fun visibleAccounts(all: List<AccountUi>): List<AccountUi> {
        val q = query.trim()
        if (q.isEmpty()) return all
        return gateway.search(q)
    }

    /** Normalized group of an account; blank stored values count as
     *  ungrouped so a stray "" never forms its own section. */
    private fun groupOf(account: AccountUi): String? =
        account.group?.trim()?.ifEmpty { null }

    private fun refreshList() {
        // Group collapse / sort / reorder rebuild the list inside
        // the same ScrollView; keep scrollY (clamped pre-draw) so
        // folding a group never snaps the page around.
        val savedScrollY =
            if (::scrollView.isInitialized) scrollView.scrollY else 0
        try {
            refreshListInner()
        } finally {
            ScrollPreserve.restoreIn(this, savedScrollY)
        }
    }

    private fun refreshListInner() {
        val p = palette
        val all = gateway.accounts()
        val searching = query.trim().isNotEmpty()
        // Quota / prefs reads are decorative: a store hiccup degrades
        // to no quota area / manual order, never a crashed list.
        val summaries = runCatching { gateway.quotaSummaries() }
            .getOrDefault(emptyMap())
        val sortUsage = runCatching { gateway.sortByUsage() }
            .getOrDefault(false)
        // Badge read is decorative in the same way: a store hiccup
        // degrades to core-state-only badges, never a crashed list.
        loginExpiredSnapshot = runCatching { loginExpiredIds() }
            .getOrDefault(emptySet())
        // Reorder only on the full unfiltered manual list with >= 2
        // accounts; gating here also covers deletions while reorder
        // mode is on. Sort-by-usage disables manual reorder (the
        // stored manual order is left untouched).
        val effectiveReorder = reorderMode && all.size > 1 &&
            !searching && !sortUsage
        var visible = visibleAccounts(all)
        if (sortUsage && !searching) {
            visible = orderByUsage(visible, summaries)
        }

        headerActions.removeAllViews()
        if (all.size > 1 && !searching) {
            headerActions.addView(CfWidgets.iconButton(activity, p,
                R.drawable.ic_bar_chart, "按用量排序",
                tint = if (sortUsage) p.primary else null) {
                try {
                    gateway.setSortByUsage(!sortUsage)
                } catch (e: Exception) {
                    CfSnack.show(activity, palette, "保存失败：${msg(e)}")
                    return@iconButton
                }
                if (!sortUsage) reorderMode = false
                refreshList()
            }.apply { tag = TAG_SORT_USAGE })
            if (!sortUsage) {
                headerActions.addView(CfWidgets.iconButton(activity, p,
                    if (effectiveReorder) R.drawable.ic_check
                    else R.drawable.ic_swap_vert,
                    if (effectiveReorder) "完成排序" else "调整顺序") {
                    reorderMode = !reorderMode
                    refreshList()
                })
            }
        }
        if (onOpenGlobalSearch != null) {
            headerActions.addView(CfWidgets.iconButton(activity, p,
                R.drawable.ic_search, "全局搜索") {
                onOpenGlobalSearch.invoke()
            }.apply { tag = "global-search-entry" })
        }
        headerActions.addView(CfWidgets.iconButton(activity, p,
            R.drawable.ic_add, "添加账号") { showEditDialog(null) })

        clearSearch.visibility = if (searching) View.VISIBLE else View.GONE
        // Hint content exists only in reorder mode (not just GONE), so
        // stale hint text never lingers in the view tree / a11y.
        if (effectiveReorder) {
            if (reorderHint.childCount == 0) {
                reorderHint.addView(CfWidgets.icon(activity,
                    R.drawable.ic_drag_indicator, p.onSurfaceVariant, 16))
                reorderHint.addView(View(activity),
                    LinearLayout.LayoutParams(CfTheme.dp(activity, 6), 1))
                reorderHint.addView(CfTheme.text(activity,
                    "用上下箭头或长按手柄拖动调整顺序，完成后点右上角对勾",
                    13f, color = p.onSurfaceVariant),
                    LinearLayout.LayoutParams(0,
                        ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            }
            reorderHint.visibility = View.VISIBLE
        } else {
            reorderHint.removeAllViews()
            reorderHint.visibility = View.GONE
        }

        listColumn.removeAllViews()
        if (visible.isEmpty()) {
            listColumn.addView(emptyView(searching))
            return
        }
        // Sections only when some visible account has a group.
        // Reorder mode shows the flat manual list, ignoring sections,
        // so drag indices always match the stored order.
        val grouped = !effectiveReorder &&
            visible.any { groupOf(it) != null }
        if (!grouped) {
            visible.forEachIndexed { index, account ->
                if (index > 0) {
                    listColumn.addView(View(activity),
                        LinearLayout.LayoutParams(1,
                            CfTheme.dp(activity, 10)))
                }
                listColumn.addView(accountCard(account,
                    summary = summaries[account.id],
                    dragIndex = if (effectiveReorder) index else null,
                    dragCount = visible.size,
                    onMove = { delta ->
                        applyReorder(visible, index, index + delta)
                    }))
            }
            return
        }
        val collapsed = runCatching { gateway.collapsedGroups() }
            .getOrDefault(emptySet())
        groupSections(visible).forEachIndexed { sectionIndex, section ->
            val (key, accounts) = section
            if (sectionIndex > 0) {
                listColumn.addView(View(activity),
                    LinearLayout.LayoutParams(1,
                        CfTheme.dp(activity, 14)))
            }
            listColumn.addView(groupHeader(key, accounts.size, all,
                searching, collapsed))
            // Searching forces every section expanded so matches are
            // never hidden behind a persisted collapse.
            if (searching || key !in collapsed) {
                accounts.forEachIndexed { index, account ->
                    if (index > 0) {
                        listColumn.addView(View(activity),
                            LinearLayout.LayoutParams(1,
                                CfTheme.dp(activity, 10)))
                    }
                    listColumn.addView(accountCard(account,
                        summary = summaries[account.id],
                        dragIndex = null,
                        dragCount = accounts.size,
                        onMove = {}))
                }
            }
        }
    }

    /** Usage order via core logic; accounts core omits (should not
     *  happen) keep their relative order at the end, never dropped. */
    private fun orderByUsage(visible: List<AccountUi>,
                             summaries: Map<String, QuotaSummary?>):
            List<AccountUi> {
        val byId = visible.associateBy { it.id }
        val orderedIds = QuotaSummaryLogic.sortByUsage(
            visible.map { it.id }, summaries)
        val seen = orderedIds.toSet()
        return orderedIds.mapNotNull { byId[it] } +
            visible.filter { it.id !in seen }
    }

    /** Named groups in first-appearance order in [visible] (manual or
     *  usage order), ungrouped ([UNGROUPED_KEY]) always last. */
    private fun groupSections(visible: List<AccountUi>):
            List<Pair<String, List<AccountUi>>> {
        val named = linkedMapOf<String, MutableList<AccountUi>>()
        val ungrouped = mutableListOf<AccountUi>()
        visible.forEach { account ->
            val group = groupOf(account)
            if (group == null) ungrouped.add(account)
            else named.getOrPut(group) { mutableListOf() }.add(account)
        }
        val sections = named.entries
            .map { it.key to it.value.toList() }.toMutableList()
        if (ungrouped.isNotEmpty()) sections.add(UNGROUPED_KEY to ungrouped.toList())
        return sections
    }

    /**
     * Section header: name + count + collapse chevron (persisted via
     * the gateway) and a refresh-this-group
     * button. Tapping the header toggles collapse, except while
     * searching when sections are forced expanded.
     */
    private fun groupHeader(key: String, count: Int,
                            all: List<AccountUi>, searching: Boolean,
                            collapsed: Set<String>): LinearLayout {
        val p = palette
        val name = if (key == UNGROUPED_KEY) "未分组" else key
        val isCollapsed = !searching && key in collapsed
        return LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            tag = "group-header-$name"
            contentDescription =
                if (isCollapsed) "展开分组 $name" else "折叠分组 $name"
            isClickable = true
            isFocusable = true
            foreground = CfWidgets.ripple(activity, p, CfTheme.RADIUS_SM)
            setPadding(CfTheme.dp(activity, 4), CfTheme.dp(activity, 6),
                0, CfTheme.dp(activity, 8))
            addView(CfWidgets.icon(activity,
                if (isCollapsed) R.drawable.ic_chevron_right
                else R.drawable.ic_expand_more,
                p.onSurfaceVariant, 18))
            addView(View(activity), LinearLayout.LayoutParams(
                CfTheme.dp(activity, 4), 1))
            addView(CfTheme.text(activity, name, 13f, semibold = true,
                color = p.onSurfaceVariant).apply {
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            })
            addView(View(activity), LinearLayout.LayoutParams(
                CfTheme.dp(activity, 6), 1))
            addView(CfTheme.text(activity, count.toString(), 12f,
                color = p.faint))
            addView(View(activity), LinearLayout.LayoutParams(0, 1, 1f))
            addView(CfWidgets.iconButton(activity, p,
                R.drawable.ic_refresh, "刷新分组 $name") {
                // Refresh the whole group, not just search-visible
                // members.
                val ids = all.filter { (groupOf(it) ?: UNGROUPED_KEY) == key }
                    .map { it.id }
                try {
                    gateway.refreshGroup(ids)
                    CfSnack.show(activity, palette,
                        if (key == UNGROUPED_KEY) "正在刷新未分组账号"
                        else "正在刷新「$name」分组")
                } catch (e: Exception) {
                    CfSnack.show(activity, palette,
                        "刷新失败：${msg(e)}")
                }
            }.apply { tag = "group-refresh-$name" })
            setOnClickListener {
                if (searching) return@setOnClickListener
                val next = collapsed.toMutableSet()
                if (!next.remove(key)) next.add(key)
                try {
                    gateway.setCollapsedGroups(next)
                } catch (e: Exception) {
                    CfSnack.show(activity, palette,
                        "保存失败：${msg(e)}")
                    return@setOnClickListener
                }
                // Anchor on this group header across the list
                // rebuild (tag = group-header-<name>), pre-draw.
                val anchor = ScrollPreserve.captureAnchor(it)
                refreshList()
                ScrollPreserve.restoreAnchor(
                    this@AccountListPage, anchor)
            }
        }
    }

    private fun emptyView(searching: Boolean): LinearLayout {
        val p = palette
        return LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(CfTheme.dp(activity, 32), CfTheme.dp(activity, 64),
                CfTheme.dp(activity, 32), CfTheme.dp(activity, 32))
            addView(CfWidgets.iconDisc(activity, p,
                if (searching) R.drawable.ic_search_off
                else R.drawable.ic_cloud, tint = 0))
            addView(View(activity), LinearLayout.LayoutParams(
                1, CfTheme.dp(activity, 16)))
            addView(CfTheme.text(activity,
                if (searching) "没有匹配的账号" else "还没有账号",
                16f, semibold = true, color = p.onSurface))
            addView(View(activity), LinearLayout.LayoutParams(
                1, CfTheme.dp(activity, 6)))
            addView(CfTheme.text(activity,
                if (searching) "换个关键词，或清除搜索查看全部账号。"
                else "添加一个账号后，每个账号的登录状态互相隔离，\n" +
                    "点开即可进入 Cloudflare 控制台。",
                13f, color = p.onSurfaceVariant).apply {
                gravity = Gravity.CENTER
            })
            if (!searching) {
                addView(View(activity), LinearLayout.LayoutParams(
                    1, CfTheme.dp(activity, 20)))
                addView(CfWidgets.primaryButton(activity, p, "添加账号",
                    iconRes = R.drawable.ic_add) { showEditDialog(null) })
            }
        }
    }

    private fun accountCard(account: AccountUi,
                            summary: QuotaSummary?,
                            dragIndex: Int?,
                            dragCount: Int,
                            onMove: (Int) -> Unit): LinearLayout {
        val p = palette
        val isActive = gateway.activeAccountId() == account.id
        // No cached summary = no quota layout at all. Reorder mode
        // also hides it so the drag affordances stay uncluttered. A
        // summary with neither Workers nor dots is no data too (the
        // builder never returns one; guard anyway).
        val quota = if (dragIndex == null) summary else null
        val hasQuotaData = quota != null &&
            (quota.workers != null || quota.dots.isNotEmpty())
        // Title is the note when one is set (displayName), so the label
        // moves into the subtitle to stay identifiable; without a note
        // the label is the title and is not repeated below.
        val hasNote = !account.note.isNullOrBlank()
        val subtitle = listOfNotNull(
            account.name.takeIf { hasNote && it.trim().isNotEmpty() },
            account.emailHint?.takeIf { it.trim().isNotEmpty() },
            account.cfAccountId?.takeIf { it.trim().isNotEmpty() }
                ?.let { "ID $it" },
        ).joinToString(" · ")
        // Expired login: exactly one 登录已过期 badge + 重新登录, and
        // never a duplicate status chip (失效需重登, or a stale 已登录
        // when only the persisted badge set says expired). Reorder
        // mode hides badge + button like the quota area. Undetected
        // states (UNKNOWN / LOGIN_PENDING / ERROR) render no badge at
        // all; only a verified 已登录 / 未登录 keeps its chip.
        val loginExpired = LoginExpiry.badgeVisible(
            loginExpiredSnapshot, account.id,
            account.loginState == LoginState.EXPIRED,
        )
        val showExpiredBadge = dragIndex == null && loginExpired
        val showLoginChip = !loginExpired &&
            (account.loginState == LoginState.LOGGED_IN ||
                account.loginState == LoginState.LOGGED_OUT)

        // Selected = blue border + subtle glow only: no 当前 word, no
        // blue vertical bar. Border/glow colours come from the palette
        // primary token, so both themes stay on-token (light accent,
        // dark lifted accent).
        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            tag = "account-card-${account.id}"
            isSelected = isActive
            background = if (isActive) {
                CfTheme.rounded(p.cardFill, CfTheme.RADIUS_LG, activity,
                    p.primary, strokeDp = 1.5f)
            } else {
                CfTheme.rounded(p.cardFill, CfTheme.RADIUS_LG, activity,
                    p.cardBorder)
            }
            foreground = CfWidgets.ripple(activity, p, CfTheme.RADIUS_LG)
            clipToOutline = true
            elevation = if (isActive) {
                CfTheme.dp(activity, 6).toFloat()
            } else 0f
            if (Build.VERSION.SDK_INT >= 28) {
                outlineSpotShadowColor = if (isActive) {
                    CfTheme.withAlpha(p.primary, 0.45f)
                } else Color.TRANSPARENT
                outlineAmbientShadowColor = if (isActive) {
                    CfTheme.withAlpha(p.primary, 0.35f)
                } else Color.TRANSPARENT
            }
            setPadding(CfTheme.dp(activity, 16), CfTheme.dp(activity, 14),
                CfTheme.dp(activity, 8), CfTheme.dp(activity, 14))
            if (dragIndex == null) {
                isClickable = true
                isFocusable = true
                setOnClickListener { open(account) }
                setOnLongClickListener { showAccountMenu(account); true }
            }
        }

        // Header row: avatar top-left on the same row as the name,
        // text column in the middle, icon row at the right. Everything
        // top-aligned so the avatar/name row stays the card's top row
        // however tall the status/quota area below it grows.
        val header = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.TOP
            tag = "account-header-${account.id}"
        }
        header.addView(avatarView(account).apply {
            tag = "account-avatar-${account.id}"
        })
        header.addView(View(activity), LinearLayout.LayoutParams(
            CfTheme.dp(activity, 12), 1))
        header.addView(LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            // Name row: the health dot follows the name text
            // immediately (never pushed to the row's far end). The
            // name shrink-wraps short titles and ellipsizes long ones
            // into the space left after reserving the dot, so the dot
            // is never starved or pushed into the icon row.
            val nameView = CfTheme.text(activity, account.displayName,
                15f, semibold = true, color = p.onSurface).apply {
                tag = "account-name-${account.id}"
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            // Health is null only for a metric-less summary, which
            // hasQuotaData already excludes; guard anyway.
            val healthDot = if (hasQuotaData) quota?.health?.let { health ->
                View(activity).apply {
                    tag = "quota-dot-${account.id}"
                    contentDescription = healthLabel(health)
                    background = CfTheme.oval(healthColor(p, health))
                    layoutParams = LinearLayout.LayoutParams(
                        CfTheme.dp(activity, 10),
                        CfTheme.dp(activity, 10))
                }
            } else null
            val dotReservePx = if (healthDot != null) {
                CfTheme.dp(activity, 6) + CfTheme.dp(activity, 10)
            } else 0
            addView(object : LinearLayout(activity) {
                override fun onMeasure(widthMeasureSpec: Int,
                                       heightMeasureSpec: Int) {
                    if (MeasureSpec.getMode(widthMeasureSpec) !=
                        MeasureSpec.UNSPECIFIED) {
                        val available = MeasureSpec.getSize(
                            widthMeasureSpec) - paddingLeft - paddingRight
                        nameView.maxWidth =
                            (available - dotReservePx).coerceAtLeast(0)
                    }
                    super.onMeasure(widthMeasureSpec, heightMeasureSpec)
                }
            }.apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                tag = "account-name-row-${account.id}"
                addView(nameView, LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT))
                if (healthDot != null) {
                    addView(View(activity), LinearLayout.LayoutParams(
                        CfTheme.dp(activity, 6), 1))
                    addView(healthDot)
                }
            })
            // Sub-row: note's label / email / ID, under the name.
            if (subtitle.isNotEmpty()) {
                addView(CfTheme.text(activity, subtitle, 13f,
                    color = p.onSurfaceVariant).apply {
                    tag = "account-subtitle-${account.id}"
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    setPadding(0, CfTheme.dp(activity, 2), 0, 0)
                })
            }
            if (showLoginChip || showExpiredBadge) {
                addView(View(activity), LinearLayout.LayoutParams(
                    1, CfTheme.dp(activity, 6)))
                addView(LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    tag = "account-status-${account.id}"
                    if (showLoginChip) {
                        addView(CfWidgets.loginChip(activity, p,
                            account.loginState))
                    }
                    if (showExpiredBadge) {
                        addView(CfTheme.text(activity, "登录已过期", 11f,
                            semibold = true, color = p.onWarningContainer)
                            .apply {
                                tag = "login-expired-badge-${account.id}"
                                background = CfTheme.rounded(
                                    p.warningContainer, CfTheme.RADIUS_XS,
                                    activity)
                                setPadding(CfTheme.dp(activity, 6),
                                    CfTheme.dp(activity, 2),
                                    CfTheme.dp(activity, 6),
                                    CfTheme.dp(activity, 2))
                            })
                        addView(View(activity), LinearLayout.LayoutParams(
                            CfTheme.dp(activity, 6), 1))
                        // The button is its own clickable child, so
                        // tapping it never triggers the card's open.
                        addView(CfTheme.text(activity, "重新登录", 12f,
                            semibold = true, color = p.onPrimaryContainer)
                            .apply {
                                tag = "relogin-${account.id}"
                                contentDescription =
                                    "重新登录 ${account.displayName}"
                                background = CfTheme.rounded(
                                    p.primaryContainer, CfTheme.RADIUS_XS,
                                    activity)
                                setPadding(CfTheme.dp(activity, 8),
                                    CfTheme.dp(activity, 3),
                                    CfTheme.dp(activity, 8),
                                    CfTheme.dp(activity, 3))
                                isClickable = true
                                isFocusable = true
                                setOnClickListener { relogin(account) }
                            })
                    }
                })
            }
        }, LinearLayout.LayoutParams(0,
            ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        // Right icon row, kept exactly: resources / switch / more
        // (reorder mode swaps in up / down / drag handle).
        val actions = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.TOP
            tag = "account-actions-${account.id}"
        }
        if (dragIndex != null) {
            // Move buttons are the guaranteed path; the long-press drag
            // handle stays as a secondary affordance (Dart CI lesson).
            actions.addView(CfWidgets.iconButton(activity, p,
                R.drawable.ic_arrow_upward, "上移",
                enabled = dragIndex > 0) { onMove(-1) })
            actions.addView(CfWidgets.iconButton(activity, p,
                R.drawable.ic_arrow_downward, "下移",
                enabled = dragIndex < dragCount - 1) { onMove(1) })
            actions.addView(dragHandle(card, dragIndex, dragCount))
        } else {
            actions.addView(CfWidgets.iconButton(activity, p,
                R.drawable.ic_dashboard, "资源与额度") {
                openResources(account)
            })
            actions.addView(CfWidgets.iconButton(activity, p,
                if (isActive) R.drawable.ic_check_circle
                else R.drawable.ic_swap_horiz,
                if (isActive) "已是当前账号" else "快速切换为当前账号",
                tint = if (isActive) p.primary else null,
                enabled = !isActive) { fastSwitch(account) })
            actions.addView(CfWidgets.iconButton(activity, p,
                R.drawable.ic_more_vert, "更多操作") {
                showAccountMenu(account)
            })
        }
        header.addView(actions)
        card.addView(header)
        if (hasQuotaData && quota != null) {
            card.addView(quotaBlock(account, quota))
        }
        return card
    }

    // ---- Card quota row ----------------------------------------------
    // Rendered only with a cached summary that has data; no data = no
    // quota layout at all. One full-width row under the header (it
    // spans the whole card content width, under the avatar too):
    // Workers bar flexing to fill, bare remaining percent ("82%", no
    // 剩余 wording), then the metric dots right-aligned at the row's
    // end. Tapping the row swaps the percent to remaining count +
    // relative update time for ~3s; tapping a dot snacks its detail.
    // Both are clickable so taps never open the account; a dot tap is
    // consumed by the dot, so it never triggers the row detail either.

    private fun quotaBlock(account: AccountUi,
                           summary: QuotaSummary): LinearLayout {
        val p = palette
        val workers = summary.workers
        val dots = summary.dots
        val percentText = workers?.let { percentLabel(it.remainingPercent) }
        val percentView = if (workers != null && percentText != null) {
            CfTheme.text(activity, percentText, 12f, semibold = true,
                color = healthColor(p, workers.health)).apply {
                tag = "quota-percent-${account.id}"
                maxLines = 1
            }
        } else null
        val handler = Handler(Looper.getMainLooper())
        var revert: Runnable? = null
        return LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            tag = "quota-area-${account.id}"
            contentDescription =
                if (workers != null) "Workers 额度" else "额度"
            isClickable = true
            isFocusable = true
            foreground = CfWidgets.ripple(activity, p, CfTheme.RADIUS_SM)
            setPadding(0, CfTheme.dp(activity, 8), 0, 0)
            if (workers != null && percentView != null) {
                addView(QuotaMeterBarView(activity, usedFraction(workers),
                    healthColor(p, workers.health), p.surfaceHighest,
                    defaultHeightDp = 6).apply {
                    tag = "quota-bar-${account.id}"
                    contentDescription =
                        "Workers 已用 ${percentLabel(workers.percent)}"
                }, LinearLayout.LayoutParams(0,
                    CfTheme.dp(activity, 6), 1f))
                addView(View(activity), LinearLayout.LayoutParams(
                    CfTheme.dp(activity, 8), 1))
                addView(percentView)
            } else {
                // Dots-only summary: the flex spacer keeps the dots
                // right-aligned with no bar/percent invented.
                addView(View(activity), LinearLayout.LayoutParams(
                    0, 1, 1f))
            }
            if (dots.isNotEmpty()) {
                addView(View(activity), LinearLayout.LayoutParams(
                    CfTheme.dp(activity, 8), 1))
                addView(quotaDots(account, dots))
            }
            setOnClickListener {
                if (workers == null || percentView == null ||
                    percentText == null) {
                    return@setOnClickListener
                }
                revert?.let { handler.removeCallbacks(it) }
                percentView.text =
                    "${metricAmount(workers, workers.remaining)} · " +
                        PrefetchPlanner.relativeTimeText(
                            summary.fetchedAtMillis,
                            System.currentTimeMillis())
                val task = Runnable { percentView.text = percentText }
                revert = task
                handler.postDelayed(task, QUOTA_DETAIL_MS)
            }
        }
    }

    /** Up to five small metric dots (KV/D1/R2 in builder order; an
     *  absent metric stays absent, never a fabricated dot). No visible
     *  labels; tapping one snacks its detail. Gaps between dots fall
     *  through to the quota row's detail tap. */
    private fun quotaDots(account: AccountUi,
                          dots: List<QuotaMetric>): LinearLayout {
        val p = palette
        return LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            tag = "quota-dots-${account.id}"
            dots.forEachIndexed { index, metric ->
                addView(FrameLayout(activity).apply {
                    tag = "quota-dotitem-${account.id}-$index"
                    contentDescription = metric.name
                    isClickable = true
                    isFocusable = true
                    foreground = CfWidgets.ripple(activity, p, 10f)
                    layoutParams = LinearLayout.LayoutParams(
                        CfTheme.dp(activity, 20), CfTheme.dp(activity, 20))
                    addView(View(activity).apply {
                        background = CfTheme.oval(
                            healthColor(p, metric.health))
                        layoutParams = LayoutParams(
                            CfTheme.dp(activity, 8),
                            CfTheme.dp(activity, 8), Gravity.CENTER)
                    })
                    setOnClickListener {
                        CfSnack.show(activity, palette,
                            "${metric.name} 已用 " +
                                "${metricAmount(metric, metric.used)} / " +
                                "${metricAmount(metric, metric.limit)}" +
                                "（${percentLabel(metric.percent)}）")
                    }
                })
            }
        }
    }

    /** Theme-appropriate health colour (same lifts the resources
     *  page uses for its threshold colours). */
    private fun healthColor(p: CfTheme.Palette,
                            health: QuotaHealth): Int = when (health) {
        QuotaHealth.GREEN ->
            if (p.dark) CfTheme.SUCCESS_LIFT else CfTheme.SUCCESS
        QuotaHealth.YELLOW ->
            if (p.dark) CfTheme.WARNING_LIFT else CfTheme.WARNING
        QuotaHealth.RED -> p.error
    }

    private fun healthLabel(health: QuotaHealth): String = when (health) {
        QuotaHealth.GREEN -> "额度正常"
        QuotaHealth.YELLOW -> "额度接近限额"
        QuotaHealth.RED -> "额度已超限额"
    }

    /** Core numeric fields read through [Number] so the page does not
     *  hard-depend on Long vs Double in the summary model. */
    private fun quotaNumber(value: Any?): Double? =
        (value as? Number)?.toDouble()

    private fun quotaLong(value: Any?): Long =
        (value as? Number)?.toLong() ?: 0L

    private fun percentLabel(value: Any?): String =
        quotaNumber(value)?.let { "${it.roundToLong()}%" } ?: "—"

    /** Used ratio clamped 0..1 for the bar fill. */
    private fun usedFraction(metric: QuotaMetric): Float {
        quotaNumber(metric.percent)?.let {
            return (it / 100.0).coerceIn(0.0, 1.0).toFloat()
        }
        val used = quotaNumber(metric.used) ?: return 0f
        val limit = quotaNumber(metric.limit) ?: return 0f
        if (limit <= 0.0) return 0f
        return (used / limit).coerceIn(0.0, 1.0).toFloat()
    }

    /** Count with thousands separators, or a byte size for byte
     *  metrics (core formatter: 1.5 MB / 2.5 GB). */
    private fun metricAmount(metric: QuotaMetric, value: Any?): String =
        if (metric.bytes) QuotaLimits.formatBytes(quotaLong(value))
        else NumberFormat.getIntegerInstance(Locale.US)
            .format(quotaLong(value))

    /**
     * Avatar disc showing [AccountUi.avatarInitial] (first character of
     * the display name, i.e. of the note when set). Same geometry as
     * CfWidgets.avatar, which still renders the label initial.
     */
    private fun avatarView(account: AccountUi, sizeDp: Int = 44): FrameLayout {
        val color = if ((account.colorValue ushr 24) == 0) {
            account.colorValue or 0xFF000000.toInt()
        } else account.colorValue
        return FrameLayout(activity).apply {
            background = CfTheme.oval(color)
            layoutParams = LinearLayout.LayoutParams(
                CfTheme.dp(activity, sizeDp), CfTheme.dp(activity, sizeDp))
            if (account.avatarInitial.isEmpty()) {
                addView(CfWidgets.icon(activity, R.drawable.ic_person,
                    Color.WHITE, (sizeDp * 0.52f).toInt()).apply {
                    layoutParams = LayoutParams(
                        CfTheme.dp(activity, (sizeDp * 0.52f).toInt()),
                        CfTheme.dp(activity, (sizeDp * 0.52f).toInt()),
                        Gravity.CENTER)
                })
            } else {
                addView(TextView(activity).apply {
                    text = account.avatarInitial
                    textSize = sizeDp * 0.42f
                    typeface = CfWidgets.semibold()
                    setTextColor(Color.WHITE)
                    includeFontPadding = false
                    gravity = Gravity.CENTER
                    layoutParams = LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER)
                })
            }
        }
    }

    /**
     * Long-press drag: arm on long-press, the card follows the finger
     * (translationY), release applies the reorder for the crossed slots.
     * Views are not rebuilt mid-gesture, so the touch stream survives.
     */
    private fun dragHandle(card: View, index: Int, count: Int): FrameLayout {
        val p = palette
        var armed = false
        var downY = 0f
        var target = index
        return FrameLayout(activity).apply {
            contentDescription = "拖动排序"
            tag = "drag-handle-$index"
            layoutParams = LinearLayout.LayoutParams(
                CfTheme.dp(activity, 40), CfTheme.dp(activity, 40))
            addView(CfWidgets.icon(activity, R.drawable.ic_drag_handle,
                p.onSurfaceVariant, 22).apply {
                layoutParams = LayoutParams(CfTheme.dp(activity, 22),
                    CfTheme.dp(activity, 22), Gravity.CENTER)
            })
            setOnLongClickListener {
                armed = true
                target = index
                card.alpha = 0.85f
                parent?.requestDisallowInterceptTouchEvent(true)
                true
            }
            setOnTouchListener { _, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        downY = event.rawY
                        false
                    }
                    MotionEvent.ACTION_MOVE -> {
                        if (!armed) false else {
                            val dy = event.rawY - downY
                            val slot = (card.height +
                                CfTheme.dp(activity, 10)).coerceAtLeast(1)
                            val steps = Math.round(dy / slot)
                            target = (index + steps).coerceIn(0, count - 1)
                            card.translationY = dy.coerceIn(
                                -index * slot.toFloat(),
                                (count - 1 - index) * slot.toFloat())
                            true
                        }
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        if (!armed) false else {
                            armed = false
                            card.alpha = 1f
                            card.translationY = 0f
                            parent?.requestDisallowInterceptTouchEvent(false)
                            if (target != index) {
                                applyReorder(gateway.accounts(), index, target)
                            }
                            true
                        }
                    }
                    else -> false
                }
            }
        }
    }

    private fun applyReorder(visible: List<AccountUi>, oldIndex: Int,
                             newIndex: Int) {
        if (newIndex < 0 || newIndex >= visible.size) return
        if (oldIndex == newIndex) return
        val ids = visible.map { it.id }.toMutableList()
        ids.add(newIndex, ids.removeAt(oldIndex))
        // Merge into the CURRENT full list so accounts added/removed
        // while reordering are never dropped by a stale snapshot.
        val current = gateway.accounts().map { it.id }
        val merged = ids.filter { it in current } +
            current.filter { it !in ids }
        try {
            gateway.reorder(merged)
        } catch (e: Exception) {
            CfSnack.show(activity, palette, "排序保存失败：${msg(e)}")
        }
        refreshList()
    }

    private fun open(account: AccountUi) {
        if (opening) return
        val current = gateway.byId(account.id)
        if (current == null) {
            CfSnack.show(activity, palette, "该账号已被删除")
            refreshList()
            return
        }
        opening = true
        try {
            gateway.setActive(current.id)
        } catch (e: Exception) {
            CfSnack.show(activity, palette, "打开失败：${msg(e)}")
            return
        } finally {
            opening = false
        }
        refreshList()
        onOpenAccount(current)
    }

    /**
     * One-tap 重新登录: same fresh-record + setActive discipline as
     * [open], then the host opens this account's isolated dashboard
     * at the login URL (vault fill offered there, no auto-submit).
     */
    private fun relogin(account: AccountUi) {
        if (opening) return
        val current = gateway.byId(account.id)
        if (current == null) {
            CfSnack.show(activity, palette, "该账号已被删除")
            refreshList()
            return
        }
        opening = true
        try {
            gateway.setActive(current.id)
        } catch (e: Exception) {
            CfSnack.show(activity, palette, "打开失败：${msg(e)}")
            return
        } finally {
            opening = false
        }
        refreshList()
        (onReloginAccount ?: onOpenAccount)(current)
    }

    /** Pass the freshest record we have: the card/sheet snapshot may
     *  predate a background edit (e.g. a saved Cloudflare account id);
     *  the host live-reads the core record by id on top of this. */
    private fun openResources(account: AccountUi) {
        onOpenResources(gateway.byId(account.id) ?: account)
    }

    private fun fastSwitch(account: AccountUi) {
        try {
            gateway.setActive(account.id)
        } catch (e: Exception) {
            CfSnack.show(activity, palette, "切换失败：${msg(e)}")
            return
        }
        refreshList()
        CfSnack.show(activity, palette, "已切换为当前账号：${account.displayName}")
    }

    private fun showAccountMenu(account: AccountUi) {
        val p = palette
        lateinit var dialog: android.app.Dialog
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(CfTheme.dp(activity, 16), CfTheme.dp(activity, 12),
                    CfTheme.dp(activity, 16), CfTheme.dp(activity, 12))
                addView(avatarView(account, sizeDp = 36))
                addView(View(activity), LinearLayout.LayoutParams(
                    CfTheme.dp(activity, 12), 1))
                addView(LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    addView(CfTheme.text(activity, account.displayName, 15f,
                        color = p.onSurface).apply {
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                    })
                    addView(CfTheme.text(activity, account.loginState.label,
                        13f, color = p.onSurfaceVariant))
                }, LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            })
            addView(CfTheme.divider(activity, p, indentDp = 0))
            fun item(iconRes: Int, label: String, danger: Boolean = false,
                     action: () -> Unit) {
                addView(CfWidgets.row(activity, p, iconRes,
                    tint = if (danger) 3 else 0, title = label,
                    danger = danger) {
                    dialog.dismiss()
                    action()
                })
            }
            item(R.drawable.ic_open_in_browser, "打开控制台") { open(account) }
            item(R.drawable.ic_dashboard, "资源与额度") {
                openResources(account)
            }
            item(R.drawable.ic_swap_horiz, "快速切换为当前账号") {
                fastSwitch(account)
            }
            item(R.drawable.ic_edit, "重命名 / 编辑") {
                showEditDialog(account)
            }
            item(R.drawable.ic_dashboard, "打开页面") {
                showOpenPageDialog(account)
            }
            // Manual reorder is disabled while sort-by-usage is on.
            if (gateway.accounts().size > 1 && query.trim().isEmpty() &&
                !runCatching { gateway.sortByUsage() }
                    .getOrDefault(false)) {
                item(R.drawable.ic_swap_vert, "调整顺序") {
                    reorderMode = true
                    refreshList()
                }
            }
            item(R.drawable.ic_delete, "删除账号", danger = true) {
                confirmDelete(account)
            }
            addView(View(activity), LinearLayout.LayoutParams(
                1, CfTheme.dp(activity, 8)))
        }
        dialog = CfDialogs.showSheet(activity, p, content)
    }

    private fun confirmDelete(account: AccountUi) {
        val p = palette
        val content = CfTheme.text(activity,
            "删除「${account.displayName}」后，该账号在本机保存的登录状态与网页数据" +
                "会被一并清除，无法恢复。云端账号本身不受影响。",
            14f, color = p.onSurface)
        CfDialogs.show(activity, p, "删除账号", content, listOf(
            CfDialogs.Action("取消") { it.dismiss() },
            CfDialogs.Action("删除", primary = true, danger = true) { dialog ->
                dialog.dismiss()
                try {
                    onDeleteAccountData?.invoke(account)
                    gateway.delete(account.id)
                } catch (e: Exception) {
                    CfSnack.show(activity, palette,
                        "删除失败，账号记录保留：${msg(e)}")
                    return@Action
                }
                refreshList()
                CfSnack.show(activity, palette, "已删除账号：${account.displayName}")
            },
        ))
    }

    private fun showEditDialog(existing: AccountUi?) {
        val p = palette
        var colorValue = existing?.colorValue ?: CfTheme.AVATAR_CHOICES[
            gateway.accounts().size % CfTheme.AVATAR_CHOICES.size]

        val nameField = CfWidgets.input(activity, p, "例如：主账号 / 客户 A",
            initial = existing?.name ?: "")
        val nameError = CfWidgets.errorText(activity, p)
        val emailField = CfWidgets.input(activity, p,
            "仅用于列表识别，不保存密码",
            initial = existing?.emailHint ?: "",
            inputType = InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS)
        val cfIdField = CfWidgets.input(activity, p,
            "控制台地址中的 32 位 ID",
            initial = existing?.cfAccountId ?: "")
        // Note doubles as the card title (displayName) when set.
        val noteField = CfWidgets.input(activity, p,
            "填写后将作为列表标题显示",
            initial = existing?.note ?: "",
            inputType = InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_FLAG_MULTI_LINE,
            singleLine = false).apply {
            tag = TAG_NOTE
            minLines = 2
            gravity = Gravity.TOP or Gravity.START
            filters = arrayOf(InputFilter.LengthFilter(NOTE_MAX_LENGTH))
        }
        val noteCounter = CfTheme.text(activity,
            "${noteField.text.length}/$NOTE_MAX_LENGTH", 12f,
            color = p.faint).apply {
            tag = TAG_NOTE_COUNTER
            gravity = Gravity.END
            setPadding(0, CfTheme.dp(activity, 4), 0, 0)
        }
        noteField.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int,
                                           b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int,
                                       b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) {
                noteCounter.text = "${s?.length ?: 0}/$NOTE_MAX_LENGTH"
            }
        })
        // Group （分组）: free text capped by core, with quick-pick chips
        // for groups already in use. Empty saves as ungrouped (null).
        val groupField = CfWidgets.input(activity, p,
            "例如：客户 / 个人",
            initial = existing?.group ?: "").apply {
            tag = TAG_GROUP
            filters = arrayOf(
                InputFilter.LengthFilter(Account.MAX_GROUP_LENGTH))
        }
        val existingGroups = gateway.accounts()
            .mapNotNull { groupOf(it) }.distinct()
        val groupChips = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            if (existingGroups.isNotEmpty()) {
                setPadding(0, CfTheme.dp(activity, 8), 0, 0)
                existingGroups.chunked(4).forEach { chunk ->
                    addView(LinearLayout(activity).apply {
                        orientation = LinearLayout.HORIZONTAL
                        chunk.forEach { group ->
                            addView(CfTheme.chip(activity, p, group,
                                p.surfaceContainer, p.onSurfaceVariant)
                                .apply {
                                    tag = "group-chip-$group"
                                    isClickable = true
                                    isFocusable = true
                                    foreground = CfWidgets.ripple(
                                        activity, p, CfTheme.RADIUS_SM)
                                    layoutParams =
                                        LinearLayout.LayoutParams(
                                            ViewGroup.LayoutParams
                                                .WRAP_CONTENT,
                                            ViewGroup.LayoutParams
                                                .WRAP_CONTENT).apply {
                                            marginEnd =
                                                CfTheme.dp(activity, 8)
                                            bottomMargin =
                                                CfTheme.dp(activity, 8)
                                        }
                                    setOnClickListener {
                                        groupField.setText(group)
                                        groupField.setSelection(
                                            group.length)
                                    }
                                })
                        }
                    })
                }
            }
        }
        val openPage = buildOpenPageSection(
            existing?.openMode ?: OpenMode.HOME,
            existing?.customOpenUrl ?: "")
        val colorRow = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }

        fun renderColors() {
            colorRow.removeAllViews()
            CfTheme.AVATAR_CHOICES.toList().chunked(6).forEach { chunk ->
                colorRow.addView(LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    chunk.forEach { choice ->
                        val selected = choice == colorValue
                        addView(FrameLayout(activity).apply {
                            tag = "color-$choice"
                            contentDescription = "头像颜色"
                            isClickable = true
                            isFocusable = true
                            background = CfTheme.oval(choice,
                                if (selected) p.onSurface else null,
                                2.5f, activity)
                            layoutParams = LinearLayout.LayoutParams(
                                CfTheme.dp(activity, 36),
                                CfTheme.dp(activity, 36)).apply {
                                marginEnd = CfTheme.dp(activity, 10)
                                bottomMargin = CfTheme.dp(activity, 10)
                            }
                            if (selected) {
                                addView(CfWidgets.icon(activity,
                                    R.drawable.ic_check,
                                    android.graphics.Color.WHITE, 18).apply {
                                    layoutParams = LayoutParams(
                                        CfTheme.dp(activity, 18),
                                        CfTheme.dp(activity, 18),
                                        Gravity.CENTER)
                                })
                            }
                            setOnClickListener {
                                colorValue = choice
                                renderColors()
                            }
                        })
                    }
                })
            }
        }
        renderColors()

        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(CfWidgets.fieldLabel(activity, p, "账号名称"))
            addView(nameField)
            addView(nameError)
            addView(View(activity), LinearLayout.LayoutParams(
                1, CfTheme.dp(activity, 12)))
            addView(CfWidgets.fieldLabel(activity, p, "邮箱提示（可选）"))
            addView(emailField)
            addView(View(activity), LinearLayout.LayoutParams(
                1, CfTheme.dp(activity, 12)))
            addView(CfWidgets.fieldLabel(activity, p,
                "Cloudflare Account ID（可选）"))
            addView(cfIdField)
            addView(View(activity), LinearLayout.LayoutParams(
                1, CfTheme.dp(activity, 12)))
            addView(CfWidgets.fieldLabel(activity, p, "备注（可选）"))
            addView(noteField)
            addView(noteCounter)
            addView(View(activity), LinearLayout.LayoutParams(
                1, CfTheme.dp(activity, 12)))
            addView(CfWidgets.fieldLabel(activity, p, "分组（可选）"))
            addView(groupField)
            addView(groupChips)
            addView(View(activity), LinearLayout.LayoutParams(
                1, CfTheme.dp(activity, 12)))
            addView(CfWidgets.fieldLabel(activity, p, "打开页面"))
            addView(openPage.view)
            addView(View(activity), LinearLayout.LayoutParams(
                1, CfTheme.dp(activity, 16)))
            addView(CfWidgets.fieldLabel(activity, p, "头像颜色"))
            addView(colorRow)
        }

        CfDialogs.show(activity, p,
            if (existing == null) "添加账号" else "编辑账号", content,
            listOf(
                CfDialogs.Action("取消") { it.dismiss() },
                CfDialogs.Action(if (existing == null) "添加" else "保存",
                    primary = true) { dialog ->
                    val name = nameField.text.toString().trim()
                    if (name.isEmpty()) {
                        // Inline error: a snack would hide under the dialog.
                        CfWidgets.showError(nameError, "请填写账号名称")
                        return@Action
                    }
                    // Invalid custom URL blocks the save; the red inline
                    // error is already showing (realtime validation).
                    if (!openPage.validateForSave()) return@Action
                    dialog.dismiss()
                    saveAccount(existing, name,
                        emailField.text.toString().trim(),
                        cfIdField.text.toString().trim(), colorValue,
                        note = noteField.text.toString().trim()
                            .take(NOTE_MAX_LENGTH).ifEmpty { null },
                        group = Account.normalizeGroup(
                            groupField.text.toString())
                            .ifEmpty { null },
                        openMode = openPage.mode,
                        customOpenUrl = openPage.resolvedCustomUrl(
                            existing?.customOpenUrl))
                },
            ))
        nameField.requestFocus()
    }

    private fun saveAccount(existing: AccountUi?, name: String, email: String,
                            cfId: String, colorValue: Int, note: String?,
                            group: String?,
                            openMode: OpenMode, customOpenUrl: String?) {
        try {
            if (existing == null) {
                val created = gateway.add(name, colorValue,
                    email.ifEmpty { null }, cfId.ifEmpty { null })
                // add() has no note/group/open-page params; persist
                // them with an immediate update so a new account keeps
                // them too.
                gateway.update(created.copy(
                    note = note,
                    group = group,
                    openMode = openMode,
                    customOpenUrl = customOpenUrl,
                ))
                refreshList()
                CfSnack.show(activity, palette,
                    "已添加账号：${note ?: created.name}，点开即可登录")
            } else {
                // Base the edit on the current record so a background
                // login-state/sort/lastUrl change is not overwritten.
                val base = gateway.byId(existing.id) ?: existing
                gateway.update(base.copy(
                    name = name,
                    colorValue = colorValue,
                    emailHint = email.ifEmpty { null },
                    cfAccountId = cfId.ifEmpty { null },
                    note = note,
                    group = group,
                    openMode = openMode,
                    customOpenUrl = customOpenUrl,
                ))
                refreshList()
            }
        } catch (e: Exception) {
            CfSnack.show(activity, palette, "保存失败：${msg(e)}")
        }
    }

    /**
     * Open-page editor section shared by the edit dialog and the
     * account menu's 打开页面 submenu dialog: home / last / custom
     * segmented control plus a custom URL field that is only enabled in
     * custom mode and validated in realtime (https Cloudflare host only,
     * via [WebNavPolicy.isAllowedDashboardUrl] — the same allowlist the
     * dashboard entry URL uses, so a lookalike page can never be set as
     * an account's landing page inside its isolated WebView).
     */
    private inner class OpenPageEditor(
        val view: LinearLayout,
        initialMode: OpenMode,
        val urlField: EditText,
        val urlError: TextView,
        private val segmentedHost: LinearLayout,
    ) {
        var mode: OpenMode = initialMode
            private set

        init {
            renderSegmented()
            urlField.addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int,
                                               b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int,
                                           b: Int, c: Int) {}
                override fun afterTextChanged(s: Editable?) {
                    refreshValidation()
                }
            })
            refreshValidation()
        }

        private fun renderSegmented() {
            val p = palette
            segmentedHost.removeAllViews()
            segmentedHost.addView(CfWidgets.segmented(activity, p, listOf(
                Triple(0, R.drawable.ic_dashboard, "首页"),
                Triple(1, R.drawable.ic_schedule, "上次页面"),
                Triple(2, R.drawable.ic_open_in_browser, "自定义"),
            ), selected = when (mode) {
                OpenMode.HOME -> 0
                OpenMode.LAST -> 1
                OpenMode.CUSTOM -> 2
            }) { value ->
                mode = when (value) {
                    1 -> OpenMode.LAST
                    2 -> OpenMode.CUSTOM
                    else -> OpenMode.HOME
                }
                renderSegmented()
                refreshValidation()
            })
        }

        /** Realtime state: field enabled only in custom mode; red error
         *  text (and red field text) while the custom URL is invalid. */
        fun refreshValidation() {
            val p = palette
            val custom = mode == OpenMode.CUSTOM
            urlField.isEnabled = custom
            urlField.alpha = if (custom) 1f else 0.45f
            val error = if (custom) customUrlError() else null
            CfWidgets.showError(urlError, error)
            urlField.setTextColor(if (error != null) p.error else p.onSurface)
        }

        private fun customUrlError(): String? {
            val url = urlField.text.toString().trim()
            return when {
                url.isEmpty() -> "请填写自定义打开页面 URL"
                !WebNavPolicy.isAllowedDashboardUrl(url) ->
                    "仅支持 https://*.cloudflare.com 地址"
                else -> null
            }
        }

        /** False (with the red error showing) blocks the save. */
        fun validateForSave(): Boolean {
            refreshValidation()
            return mode != OpenMode.CUSTOM || customUrlError() == null
        }

        /**
         * URL to persist: the validated custom URL, null when cleared,
         * or — when the field holds invalid text but another mode is
         * selected — the previously saved value, so an unused invalid
         * URL is never stored.
         */
        fun resolvedCustomUrl(previous: String?): String? {
            val url = urlField.text.toString().trim()
            return when {
                url.isEmpty() -> null
                WebNavPolicy.isAllowedDashboardUrl(url) -> url
                else -> previous
            }
        }
    }

    private fun buildOpenPageSection(initialMode: OpenMode,
                                     initialUrl: String): OpenPageEditor {
        val p = palette
        val segmentedHost = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        val urlField = CfWidgets.input(activity, p,
            "https://dash.cloudflare.com/…",
            initial = initialUrl,
            inputType = InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_VARIATION_URI).apply {
            tag = TAG_CUSTOM_URL
        }
        val urlError = CfWidgets.errorText(activity, p).apply {
            tag = TAG_CUSTOM_URL_ERROR
        }
        val view = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(segmentedHost)
            addView(View(activity), LinearLayout.LayoutParams(
                1, CfTheme.dp(activity, 8)))
            addView(urlField)
            addView(urlError)
        }
        return OpenPageEditor(view, initialMode, urlField, urlError,
            segmentedHost)
    }

    /** Menu 打开页面 row: same editor section in its own dialog. */
    private fun showOpenPageDialog(account: AccountUi) {
        val p = palette
        val current = gateway.byId(account.id) ?: account
        val openPage = buildOpenPageSection(current.openMode,
            current.customOpenUrl ?: "")
        CfDialogs.show(activity, p, "打开页面", openPage.view, listOf(
            CfDialogs.Action("取消") { it.dismiss() },
            CfDialogs.Action("保存", primary = true) { dialog ->
                if (!openPage.validateForSave()) return@Action
                dialog.dismiss()
                try {
                    // Rebase on the current record so note/lastUrl and
                    // other fields are preserved untouched.
                    val base = gateway.byId(account.id) ?: current
                    gateway.update(base.copy(
                        openMode = openPage.mode,
                        customOpenUrl = openPage.resolvedCustomUrl(
                            base.customOpenUrl),
                    ))
                    refreshList()
                    CfSnack.show(activity, palette, "已保存打开页面设置")
                } catch (e: Exception) {
                    CfSnack.show(activity, palette, "保存失败：${msg(e)}")
                }
            },
        ))
    }

    private fun msg(e: Exception): String = e.message ?: e.javaClass.simpleName

    companion object {
        const val TAG_SEARCH = "account-search"
        const val TAG_FAB = "add-account-fab"
        const val TAG_NOTE = "account-note"
        const val TAG_NOTE_COUNTER = "account-note-counter"
        const val TAG_CUSTOM_URL = "account-custom-open-url"
        const val TAG_CUSTOM_URL_ERROR = "account-custom-open-url-error"
        const val TAG_GROUP = "account-group"
        const val TAG_SORT_USAGE = "sort-usage-toggle"
        const val NOTE_MAX_LENGTH = 200
        /** How long the tapped quota detail replaces the percent. */
        const val QUOTA_DETAIL_MS = 3_000L
        /**
         * Collapsed-set key for the ungrouped section. Not "": core
         * UiState.normalizeCollapsedGroups drops blanks, so an empty
         * key could never persist. The private-use prefix survives
         * Account.normalizeGroup and cannot be typed as a real group
         * name from a keyboard.
         */
        const val UNGROUPED_KEY = "\uE000ungrouped"
    }
}
