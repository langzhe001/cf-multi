package io.github.cfmulti.cf_multi.ui

import android.app.Activity
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import io.github.cfmulti.cf_multi.R
import io.github.cfmulti.cf_multi.core.RecentVisit
import io.github.cfmulti.cf_multi.core.RecentVisitPolicy

/**
 * Recent-visits list (Phase 2 slice C), plain Views in the same
 * dsh geometry as SettingsPage/ToolsPage: backdrop, header, group
 * card with hairline dividers, 32dp icon discs.
 *
 * The page owns presentation only. The host supplies entries
 * (RecentVisitsStore.entries), account display names, and decides
 * what opening means: a tap reports (accountId, sanitizedPath) via
 * [onOpen] and the coordinator builds the whitelist URL with
 * RecentVisitPolicy.openUrl(path, account.cfAccountId) — this page
 * never constructs or loads a URL itself, and never sees the
 * Cloudflare account id (stored paths carry `{account}` instead).
 *
 * [onClearAll] null hides the clear action (not wired yet);
 * [enabledProvider] false renders the disabled notice instead of
 * pretending the empty list is just unused.
 */
class RecentVisitsPage(
    private val activity: Activity,
    private val paletteProvider: () -> CfTheme.Palette,
    private val entriesProvider: () -> List<RecentVisit>,
    /** Local account id -> display name; null = unknown/deleted. */
    private val accountNameProvider: (String) -> String? = { null },
    /** Tap: coordinator opens the whitelist URL for this entry. */
    private val onOpen: (accountId: String, path: String) -> Unit,
    private val onBack: (() -> Unit)? = null,
    /** Clear-all action; null = not wired, action hidden. */
    private val onClearAll: (() -> Unit)? = null,
    private val enabledProvider: () -> Boolean = { true },
    private val nowProvider: () -> Long = { System.currentTimeMillis() },
) : FrameLayout(activity) {

    private val palette: CfTheme.Palette get() = paletteProvider()

    init {
        refresh()
    }

    fun refresh() {
        // Fold/scroll: rebuild creates a fresh ScrollView at 0;
        // carry the old position over, restored pre-draw.
        val savedScrollY = ScrollPreserve.capture(this)
        removeAllViews()
        val p = palette
        val entries = runCatching { entriesProvider() }
        val enabled = runCatching { enabledProvider() }
            .getOrDefault(true)
        val list = entries.getOrDefault(emptyList())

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
        column.addView(header(p, list.size, enabled))

        val body = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, 0,
                CfTheme.dp(activity, CfTheme.BOTTOM_BAR_CLEARANCE_DP))
        }
        column.addView(ScrollView(activity).apply {
            addView(body, LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT))
        }, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        when {
            entries.isFailure -> {
                body.addView(CfTheme.sectionTitle(activity, p, "最近访问"))
                body.addView(group(p, listOf(
                    CfWidgets.row(activity, p, R.drawable.ic_warning,
                        tint = 3,
                        title = "最近访问读取失败",
                        subtitle = "加密记录暂时无法读取，点按重试",
                    ) { refresh() }.apply { tag = TAG_ERROR },
                )))
            }
            !enabled -> {
                body.addView(CfTheme.sectionTitle(activity, p, "最近访问",
                    subtitle = "记录已关闭"))
                body.addView(group(p, listOf(
                    CfWidgets.row(activity, p,
                        R.drawable.ic_visibility_off, tint = 6,
                        title = "未记录控制台页面",
                        subtitle = "可在「设置 · 最近访问」中重新开启；" +
                            "关闭时已有记录已清除",
                    ).apply { tag = TAG_DISABLED },
                )))
            }
            list.isEmpty() -> {
                body.addView(CfTheme.sectionTitle(activity, p, "最近访问"))
                body.addView(group(p, listOf(
                    CfWidgets.row(activity, p, R.drawable.ic_schedule,
                        tint = 2,
                        title = "暂无最近访问",
                        subtitle = "打开账号控制台页面后，这里会留下" +
                            "可快速返回的入口",
                    ).apply { tag = TAG_EMPTY },
                )))
            }
            else -> {
                body.addView(CfTheme.sectionTitle(activity, p, "最近访问",
                    subtitle = "共 ${list.size} 条 · 加密保存在本机 · " +
                        "点按用对应账号打开"))
                val now = nowProvider()
                body.addView(group(p, list.mapIndexed { index, entry ->
                    entryRow(p, entry, now).apply {
                        tag = TAG_ROW_PREFIX + index
                    }
                }))
            }
        }

        body.addView(CfTheme.text(activity,
            "只记录控制台页面路径：登录、成员、账单、API Token " +
                "等敏感页面不会记录，链接参数与账号编号不会保存。",
            12f, color = p.faint).apply {
            setPadding(CfTheme.dp(activity, CfTheme.GUTTER),
                CfTheme.dp(activity, 20),
                CfTheme.dp(activity, CfTheme.GUTTER), 0)
        })
        ScrollPreserve.restoreIn(this, savedScrollY)
    }

    private fun header(
        p: CfTheme.Palette,
        count: Int,
        enabled: Boolean,
    ): View = LinearLayout(activity).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(
            CfTheme.dp(activity, if (onBack != null) 8 else CfTheme.GUTTER),
            CfTheme.dp(activity, 12),
            CfTheme.dp(activity, 8),
            CfTheme.dp(activity, 8),
        )
        if (onBack != null) {
            addView(CfWidgets.iconButton(activity, p,
                R.drawable.ic_chevron_left, "返回") { onBack.invoke() })
        }
        addView(LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(CfTheme.text(activity, "最近访问", 20f,
                semibold = true, color = p.onSurface))
            addView(CfTheme.text(activity,
                when {
                    !enabled -> "记录已关闭"
                    count > 0 -> "共 $count 条"
                    else -> "控制台页面快捷入口"
                },
                13f, color = p.onSurfaceVariant))
        }, LinearLayout.LayoutParams(0,
            ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        if (onClearAll != null && count > 0) {
            addView(CfWidgets.iconButton(activity, p,
                R.drawable.ic_delete, "清除最近访问记录") {
                confirmClear()
            }.apply { tag = TAG_CLEAR })
        }
    }

    private fun entryRow(
        p: CfTheme.Palette,
        entry: RecentVisit,
        nowMillis: Long,
    ): View {
        val accountName = runCatching {
            accountNameProvider(entry.accountId)
        }.getOrNull()?.trim()?.ifEmpty { null }
        val displayPath = entry.path.replace(
            RecentVisitPolicy.ACCOUNT_PLACEHOLDER, "…")
        val subtitle = buildString {
            append(accountName ?: "未知账号")
            append(" · ")
            append(RecentVisitPolicy.relativeTimeLabel(
                nowMillis, entry.visitedAtMillis))
            append("\n")
            append(displayPath)
        }
        return CfWidgets.row(
            activity, p, R.drawable.ic_schedule,
            tint = entry.accountId.hashCode(),
            title = entry.label,
            subtitle = subtitle,
        ) {
            onOpen(entry.accountId, entry.path)
        }.apply {
            contentDescription = "${entry.label}，${accountName ?: "未知账号"}"
        }
    }

    private fun confirmClear() {
        val clear = onClearAll ?: return
        val p = palette
        CfDialogs.show(activity, p, "清除最近访问记录",
            CfTheme.text(activity,
                "将清除全部最近访问记录。账号、登录状态与网页缓存" +
                    "不受影响。",
                14f, color = p.onSurface),
            listOf(
                CfDialogs.Action("取消") { it.dismiss() },
                CfDialogs.Action("清除", primary = true) { dialog ->
                    dialog.dismiss()
                    try {
                        clear.invoke()
                    } catch (e: Exception) {
                        CfSnack.show(activity, palette,
                            "清除失败：${e.message ?: e.javaClass.simpleName}")
                        return@Action
                    }
                    refresh()
                    CfSnack.show(activity, palette, "最近访问记录已清除")
                },
            ))
    }

    /** Group card with hairline dividers inset 60dp between rows. */
    private fun group(p: CfTheme.Palette, rows: List<View>): FrameLayout {
        val card = CfTheme.card(activity, p)
        rows.forEachIndexed { index, row ->
            if (index > 0) card.addView(CfTheme.divider(activity, p))
            card.addView(row)
        }
        return FrameLayout(activity).apply {
            setPadding(CfTheme.dp(activity, CfTheme.GUTTER), 0,
                CfTheme.dp(activity, CfTheme.GUTTER), 0)
            addView(card, LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT))
        }
    }

    companion object {
        const val TAG_ROW_PREFIX = "recent-visit-row-"
        const val TAG_EMPTY = "recent-visit-empty"
        const val TAG_DISABLED = "recent-visit-disabled"
        const val TAG_ERROR = "recent-visit-error"
        const val TAG_CLEAR = "recent-visit-clear"
    }
}
