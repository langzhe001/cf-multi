package io.github.cfmulti.cf_multi.ui

import android.app.Activity
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import io.github.cfmulti.cf_multi.R
import io.github.cfmulti.cf_multi.core.SensitiveNavPolicy
import io.github.cfmulti.cf_multi.web.SharedStaticCache

/**
 * Grouped settings (lib/pages/settings_page.dart) in dsh geometry:
 * 16 gutter, group cards radius-lg, 32dp identity icon discs, 15/1.4 row
 * titles, hairline dividers inset to the text start (60dp). Every row
 * and string is ported verbatim; theme segmented control writes through
 * the SettingsStore gateway and notifies [onThemeModeChanged] so the
 * host re-palettes the whole shell.
 */
class SettingsPage(
    private val activity: Activity,
    private val gateway: SettingsGateway,
    private val paletteProvider: () -> CfTheme.Palette,
    private val onThemeModeChanged: (Int) -> Unit = {},
    /** Clear WebView caches (not login state); null = not wired yet. */
    private val onClearCache: (() -> Unit)? = null,
    /** Shared static-asset cache occupancy in bytes (display only). */
    private val sharedCacheSizeBytes: () -> Long = { 0 },
    private val version: String = "0.2.0",
    /**
     * Resident dashboard page cap (CfSettings.webViewPoolCap, 2..8).
     * Wired by the host until SettingsUi carries the field; the row
     * always displays [poolCapProvider]'s value, never a local guess.
     */
    private val poolCapProvider: () -> Int = { 4 },
    /** Persist a new cap; null = not wired yet (row is display-only). */
    private val onPoolCapChanged: ((Int) -> Unit)? = null,
    private val onOpenMcp: (() -> Unit)? = null,
    private val onOpenTemplate: (() -> Unit)? = null,
    private val templateSummaryProvider: () -> String =
        { "内置模板 · 可拉取 HTML+CSS 主题" },
    /**
     * Recent-visits recording toggle (Phase 2 slice C), backed by
     * core.RecentVisitsStore. Null provider = section hidden (not
     * wired yet), same pattern as template/MCP rows. Disabling
     * clears existing entries — the row copy states that.
     */
    private val recentVisitsEnabledProvider: (() -> Boolean)? = null,
    private val onRecentVisitsEnabledChanged: ((Boolean) -> Unit)? = null,
    /** Open the recent-visits list; null = row hidden. */
    private val onOpenRecentVisits: (() -> Unit)? = null,
    /** Clear all recent visits; null = row hidden. */
    private val onClearRecentVisits: (() -> Unit)? = null,
    /** Entry count for the open-row subtitle, live-read. */
    private val recentVisitsCountProvider: () -> Int = { 0 },
    /** Full-app backup/restore; null = section hidden (not wired). */
    backupGateway: BackupGateway? = null,
) : FrameLayout(activity) {

    private val backupController: BackupSectionController? =
        backupGateway?.let { gateway ->
            BackupSectionController(activity, paletteProvider, gateway) {
                refresh()
            }
        }

    private var clearing: Boolean = false

    /** Showing sensitive-pattern list dialog, dismissed before the
     *  list reopens on persisted state (no dialog stacking). */
    private var sensitivePatternsDialog: android.app.Dialog? = null

    /** 安全说明默认收起，点开才展开全文（不占首屏高度）。 */
    private var securityExpanded: Boolean = false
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
        val settings = gateway.settings()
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
        column.addView(CfTheme.pageHeader(activity, p, "设置"))

        val body = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, 0, CfTheme.dp(activity, CfTheme.BOTTOM_BAR_CLEARANCE_DP))
        }
        column.addView(ScrollView(activity).apply {
            addView(body, LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT))
        }, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        // 控制台
        body.addView(CfTheme.sectionTitle(activity, p, "控制台"))
        body.addView(group(listOf(
            CfWidgets.row(activity, p, R.drawable.ic_dashboard, tint = 0,
                title = "控制台地址", subtitle = settings.dashboardUrl) {
                editText(title = "控制台地址",
                    initial = gateway.settings().dashboardUrl,
                    hint = "https://dash.cloudflare.com/",
                    inputType = InputType.TYPE_CLASS_TEXT or
                        InputType.TYPE_TEXT_VARIATION_URI,
                    // Empty handled below with the specific copy
                    // (地址不能为空), not the generic 不能为空.
                    allowEmpty = true,
                ) { value ->
                    val url = value.trim()
                    if (url.isEmpty()) return@editText "地址不能为空"
                    if (!isAllowedDashboardUrl(url)) {
                        return@editText "只允许 https 的 cloudflare.com 域名地址"
                    }
                    try {
                        gateway.update(gateway.settings()
                            .copy(dashboardUrl = url))
                    } catch (e: Exception) {
                        return@editText "保存失败：${msg(e)}"
                    }
                    refresh()
                    null
                }
            },
            CfWidgets.row(activity, p, R.drawable.ic_devices, tint = 7,
                title = "User-Agent 覆盖",
                subtitle = settings.userAgentOverride.ifEmpty {
                    "使用 WebView 默认值"
                }) {
                editText(title = "User-Agent 覆盖",
                    initial = gateway.settings().userAgentOverride,
                    hint = "留空使用默认值",
                    helper = "修改后需重新打开账号页面生效。" +
                        "部分登录验证对 UA 敏感，非必要不要改。",
                    allowEmpty = true,
                ) { value ->
                    // UA goes into a native header: strip CR/LF so a
                    // pasted value cannot smuggle extra headers.
                    val ua = value.replace(Regex("[\r\n]"), " ").trim()
                    try {
                        gateway.update(gateway.settings()
                            .copy(userAgentOverride = ua))
                    } catch (e: Exception) {
                        return@editText "保存失败：${msg(e)}"
                    }
                    refresh()
                    null
                }
            },
            poolCapRow(p),
        )))

        // 外观
        body.addView(CfTheme.sectionTitle(activity, p, "外观"))
        body.addView(group(listOf(
            LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(CfTheme.dp(activity, 16), CfTheme.dp(activity, 14),
                    CfTheme.dp(activity, 16), CfTheme.dp(activity, 14))
                addView(LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    addView(CfWidgets.iconDisc(activity, p,
                        R.drawable.ic_brightness, tint = 1))
                    addView(View(activity), LinearLayout.LayoutParams(
                        CfTheme.dp(activity, 12), 1))
                    addView(CfTheme.text(activity, "主题", 15f,
                        color = p.onSurface))
                })
                addView(View(activity), LinearLayout.LayoutParams(
                    1, CfTheme.dp(activity, 12)))
                addView(CfWidgets.segmented(activity, p, listOf(
                    Triple(0, R.drawable.ic_phone, "跟随系统"),
                    Triple(1, R.drawable.ic_light_mode, "浅色"),
                    Triple(2, R.drawable.ic_dark_mode, "深色"),
                ), selected = settings.themeModeIndex.coerceIn(0, 2)) { value ->
                    try {
                        gateway.update(gateway.settings()
                            .copy(themeModeIndex = value))
                    } catch (e: Exception) {
                        CfSnack.show(activity, palette,
                            "主题保存失败：${msg(e)}")
                        return@segmented
                    }
                    onThemeModeChanged(value)
                    refresh()
                })
            },
        )))

        // 界面模板：独立成节，不再与主题混在同一张卡里。
        if (onOpenTemplate != null) {
            body.addView(CfTheme.sectionTitle(activity, p, "模板",
                subtitle = "只改变资源页外观，不影响账号与登录状态"))
            body.addView(group(listOf(
                CfWidgets.row(activity, p,
                    R.drawable.ic_dashboard, tint = 3,
                    title = "界面模板",
                    subtitle = runCatching { templateSummaryProvider() }
                        .getOrDefault("内置模板 · 可拉取 HTML+CSS 主题")) {
                    onOpenTemplate.invoke()
                },
            )))
        }

        // MCP 多账号中继：独立成节，与界面模板互不混排。
        if (onOpenMcp != null) {
            body.addView(CfTheme.sectionTitle(activity, p, "MCP 中继",
                subtitle = "主号经端到端加密中继请求本机操作，默认关闭"))
            body.addView(group(listOf(
                CfWidgets.row(activity, p, R.drawable.ic_lock, tint = 1,
                    title = "MCP 多账号中继",
                    subtitle = "端到端加密 · 默认关闭 · 写操作指纹确认") {
                    onOpenMcp.invoke()
                },
            )))
        }

        // 存储
        body.addView(CfTheme.sectionTitle(activity, p, "存储"))
        body.addView(group(listOf(
            CfWidgets.row(activity, p, R.drawable.ic_cleaning, tint = 5,
                title = "清除网页缓存",
                subtitle = "只清缓存，不影响各账号登录状态 · " +
                    "共享静态缓存 " +
                    SharedStaticCache.formatSize(
                        runCatching { sharedCacheSizeBytes() }
                            .getOrDefault(0))) {
                clearCache()
            },
        )))

        // 备份与恢复：全部数据口令加密单文件，SAF 保存/选择。
        backupController?.let { controller ->
            body.addView(CfTheme.sectionTitle(activity, p, "备份与恢复",
                subtitle = "全部账号与凭据 · 口令加密 · 不自动同步云端"))
            body.addView(group(controller.rows()))
        }

        // 敏感操作二次确认（URL 层，默认开启）：开关、规则增删/
        // 恢复默认、限制说明、页面层注入骨架（评估中未启用）。
        body.addView(CfTheme.sectionTitle(activity, p, "敏感操作二次确认",
            subtitle = "仅拦截控制台地址跳转，默认开启"))
        body.addView(group(sensitiveNavRows(p)))

        // 最近访问：开关/入口/清除，任一未接线则整节隐藏。
        if (recentVisitsEnabledProvider != null ||
            onOpenRecentVisits != null || onClearRecentVisits != null
        ) {
            body.addView(CfTheme.sectionTitle(activity, p, "最近访问",
                subtitle = "仅记录控制台页面路径，加密保存在本机"))
            body.addView(group(recentVisitsRows(p)))
        }

        // 安全说明：默认收起为一行，点开查看全部条目（原文保留）。
        body.addView(CfTheme.sectionTitle(activity, p, "安全说明"))
        body.addView(group(listOf(securityBlock(p))))

        // 关于
        body.addView(CfTheme.sectionTitle(activity, p, "关于"))
        body.addView(group(listOf(
            CfWidgets.row(activity, p, R.drawable.ic_cloud, tint = 0,
                title = "CF Multi",
                subtitle = "Cloudflare 多账号隔离控制台",
                trailing = CfTheme.text(activity, "版本 $version", 13f,
                    color = p.onSurfaceVariant)),
            CfWidgets.row(activity, p, R.drawable.ic_info, tint = 3,
                title = "说明",
                subtitle = "非 Cloudflare 官方应用，与 Cloudflare, Inc. 无关联") {
                showAbout()
            },
        )))
        ScrollPreserve.restoreIn(this, savedScrollY)
    }

    /**
     * Collapsed-by-default 安全说明: one tappable header row; the full
     * notes render only after a tap, so they cost no first-screen
     * height yet stay one tap away, verbatim.
     */
    private fun securityBlock(p: CfTheme.Palette): View {
        val notes = listOf(
            R.drawable.ic_lock to
                "每个账号的 Cookie 与网页存储互相隔离，切换账号不会串号。",
            R.drawable.ic_cleaning to
                "各账号仅共用 JS/CSS/图片/字体等静态资源缓存，" +
                "取源不带任何账号的 Cookie，缓存里不含登录数据。",
            R.drawable.ic_key to
                "API Token 只在内存中验证后即清除、不落盘；Cookie 只存在" +
                "各账号隔离空间里，两者都不会随元数据导出。",
            R.drawable.ic_visibility_off to
                "列表里的邮箱提示仅用于识别账号，本应用不保存 " +
                "Cloudflare 密码。",
            R.drawable.ic_warning to
                "导入的 Cookie 等同于登录凭据，请勿从不可信来源粘贴，" +
                "也不要分享给他人。",
        )
        val block = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        // In-place fold (Slice C): notes are built into
        // contentHost on expand and removed on collapse, so
        // collapsed text stays out of the tree exactly as
        // before, but the page/ScrollView is never rebuilt
        // and scroll position cannot jump to the top.
        var subtitleView: TextView? = null
        var chevronView: View? = null
        val contentHost = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        fun renderNotes() {
            contentHost.removeAllViews()
            if (securityExpanded) {
                contentHost.addView(CfTheme.divider(activity, p))
                contentHost.addView(LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(CfTheme.dp(activity, 16), CfTheme.dp(activity, 14),
                        CfTheme.dp(activity, 16), CfTheme.dp(activity, 14))
                    notes.forEachIndexed { index, (iconRes, text) ->
                        if (index > 0) {
                            addView(View(activity), LinearLayout.LayoutParams(
                                1, CfTheme.dp(activity, 12)))
                        }
                        addView(LinearLayout(activity).apply {
                            orientation = LinearLayout.HORIZONTAL
                            addView(CfWidgets.icon(activity, iconRes,
                                p.onSurfaceVariant, 18))
                            addView(View(activity), LinearLayout.LayoutParams(
                                CfTheme.dp(activity, 12), 1))
                            addView(CfTheme.text(activity, text, 14f,
                                color = p.onSurface),
                                LinearLayout.LayoutParams(0,
                                    ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                        })
                    }
                })
            }
        }
        block.addView(LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(CfTheme.dp(activity, 16), CfTheme.dp(activity, 12),
                CfTheme.dp(activity, 16), CfTheme.dp(activity, 12))
            minimumHeight = CfTheme.dp(activity, 64)
            isClickable = true
            isFocusable = true
            tag = TAG_SECURITY_TOGGLE
            contentDescription =
                if (securityExpanded) "收起安全说明" else "展开安全说明"
            setOnClickListener {
                ScrollPreserve.toggleInPlace(it) {
                    securityExpanded = !securityExpanded
                    it.contentDescription = if (securityExpanded) "收起安全说明" else "展开安全说明"
                    subtitleView?.text =
                        if (securityExpanded) "点按收起"
                        else "共 ${notes.size} 条 · 点开查看"
                    chevronView?.rotation =
                        if (securityExpanded) 180f else 0f
                    renderNotes()
                }
            }
            addView(CfWidgets.iconDisc(activity, p,
                R.drawable.ic_lock, tint = 6))
            addView(View(activity), LinearLayout.LayoutParams(
                CfTheme.dp(activity, CfTheme.ICON_TEXT_GAP), 1))
            addView(LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                addView(CfTheme.text(activity, "账号隔离与凭据说明", 15f,
                    color = p.onSurface))
                addView(CfTheme.text(activity,
                    if (securityExpanded) {
                        "点按收起"
                    } else {
                        "共 ${notes.size} 条 · 点开查看"
                    }, 13f, color = p.onSurfaceVariant).apply {
                    subtitleView = this
                    setPadding(0, CfTheme.dp(activity, 2), 0, 0)
                })
            }, LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(CfWidgets.icon(activity, R.drawable.ic_expand_more,
                p.onSurfaceVariant, 20).apply {
                chevronView = this
                rotation = if (securityExpanded) 180f else 0f
            })
        })
        block.addView(contentHost)
        renderNotes()
        return block
    }

    /**
     * 常驻控制台数量 (webViewPoolCap): how many account pages stay
     * resident for reload-free switching, 2..8, LRU recycle beyond.
     * Stepper writes through [onPoolCapChanged] and re-reads the
     * provider on refresh, so the shown value is the persisted one.
     */
    private fun poolCapRow(p: CfTheme.Palette): View {
        val cap = poolCapProvider().coerceIn(2, 8)
        fun stepButton(label: String, description: String,
                       delta: Int): TextView =
            CfTheme.text(activity, label, 18f, color = p.primary).apply {
                contentDescription = description
                gravity = Gravity.CENTER
                setPadding(CfTheme.dp(activity, 12), CfTheme.dp(activity, 6),
                    CfTheme.dp(activity, 12), CfTheme.dp(activity, 6))
                isClickable = true
                isFocusable = true
                val next = (cap + delta).coerceIn(2, 8)
                isEnabled = onPoolCapChanged != null && next != cap
                alpha = if (isEnabled) 1f else 0.35f
                setOnClickListener {
                    val change = onPoolCapChanged ?: return@setOnClickListener
                    try {
                        change(next)
                    } catch (e: Exception) {
                        CfSnack.show(activity, palette,
                            "保存失败：${msg(e)}")
                        return@setOnClickListener
                    }
                    refresh()
                }
            }
        val stepper = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(stepButton("−", "减少常驻数量", -1))
            addView(CfTheme.text(activity, "$cap 个", 15f,
                color = p.onSurface).apply {
                tag = TAG_POOL_CAP_VALUE
                gravity = Gravity.CENTER
                minWidth = CfTheme.dp(activity, 44)
            })
            addView(stepButton("+", "增加常驻数量", +1))
        }
        return CfWidgets.row(activity, p, R.drawable.ic_swap_horiz,
            tint = 2,
            title = "常驻控制台数量",
            subtitle = "切换账号不重新加载；超出后回收最久未用的页面",
            trailing = stepper)
    }

    /**
     * Recent-visits rows: record toggle (disabling clears existing
     * entries, per RecentVisitsStore.setEnabled), list entry with
     * live count, and clear-all with confirm. Each row renders only
     * when its callback is wired.
     */
    private fun recentVisitsRows(p: CfTheme.Palette): List<View> {
        val rows = mutableListOf<View>()
        val enabledProvider = recentVisitsEnabledProvider
        if (enabledProvider != null) {
            val enabled = runCatching { enabledProvider() }
                .getOrDefault(true)
            rows.add(CfWidgets.row(activity, p, R.drawable.ic_schedule,
                tint = 2,
                title = "记录最近访问",
                subtitle = if (enabled) {
                    "关闭后立即清除已有记录且不再记录"
                } else {
                    "已关闭，不记录控制台页面"
                },
                trailing = CfSwitch(activity, p, enabled) { value ->
                    val change = onRecentVisitsEnabledChanged
                    if (change == null) {
                        refresh()
                        return@CfSwitch
                    }
                    try {
                        change(value)
                    } catch (e: Exception) {
                        CfSnack.show(activity, palette,
                            "保存失败：${msg(e)}")
                    }
                    refresh()
                },
            ).apply { tag = TAG_RECENT_VISITS_TOGGLE })
        }
        if (onOpenRecentVisits != null) {
            val count = runCatching { recentVisitsCountProvider() }
                .getOrDefault(0)
            rows.add(CfWidgets.row(activity, p, R.drawable.ic_dashboard,
                tint = 0,
                title = "查看最近访问",
                subtitle = if (count > 0) {
                    "共 $count 条 · 点按用对应账号打开"
                } else {
                    "暂无记录"
                },
            ) {
                onOpenRecentVisits.invoke()
            }.apply { tag = TAG_RECENT_VISITS_OPEN })
        }
        if (onClearRecentVisits != null) {
            rows.add(CfWidgets.row(activity, p, R.drawable.ic_delete,
                tint = 3,
                title = "清除最近访问记录",
                subtitle = "只清最近访问，不影响账号与登录状态",
                danger = true,
            ) {
                clearRecentVisits()
            }.apply { tag = TAG_RECENT_VISITS_CLEAR })
        }
        return rows
    }

    /**
     * Sensitive-operation second confirmation rows (URL layer).
     * The toggle and pattern list persist through the settings
     * gateway (encrypted KV, same store as every other setting).
     * The limitation copy is always visible, and the page-layer
     * injection row is a disabled skeleton: default off, switch
     * not operable, no script is injected anywhere.
     */
    private fun sensitiveNavRows(p: CfTheme.Palette): List<View> {
        val settings = gateway.settings()
        val enabled = settings.sensitiveNavConfirmEnabled
        val patterns = settings.effectiveSensitiveNavPatterns
        val customized = settings.sensitiveNavPatterns != null
        val rows = mutableListOf<View>()
        rows.add(CfWidgets.row(activity, p, R.drawable.ic_warning,
            tint = 3,
            title = "敏感区域二次确认",
            subtitle = if (enabled) {
                "进入成员、账单、API Token、防火墙、SSL/TLS、DNS、" +
                    "设置与删除等敏感路径前先确认"
            } else {
                "已关闭，进入敏感路径不再确认"
            },
            trailing = CfSwitch(activity, p, enabled) { value ->
                try {
                    gateway.update(gateway.settings()
                        .copy(sensitiveNavConfirmEnabled = value))
                } catch (e: Exception) {
                    CfSnack.show(activity, palette,
                        "保存失败：${msg(e)}")
                }
                refresh()
            },
        ).apply { tag = TAG_SENSITIVE_TOGGLE })
        rows.add(CfWidgets.row(activity, p, R.drawable.ic_key,
            tint = 1,
            title = "敏感路径规则",
            subtitle = "共 ${patterns.size} 条" +
                (if (customized) "（已自定义）" else "（默认）") +
                " · 点按查看、增删或恢复默认",
        ) {
            showSensitivePatterns()
        }.apply { tag = TAG_SENSITIVE_PATTERNS })
        // Honest limitation, always visible (not buried in a dialog):
        // URL layer only, SPA in-page changes are not intercepted.
        rows.add(LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(CfTheme.dp(activity, 16), CfTheme.dp(activity, 12),
                CfTheme.dp(activity, 16), CfTheme.dp(activity, 12))
            addView(CfWidgets.icon(activity, R.drawable.ic_info,
                p.onSurfaceVariant, 18))
            addView(View(activity), LinearLayout.LayoutParams(
                CfTheme.dp(activity, 12), 1))
            addView(CfTheme.text(activity,
                "限制：本确认只看地址路径。控制台是单页应用，页内" +
                    "点击切换（pushState）和页内按钮（如删除）不会" +
                    "触发拦截；已打开的常驻页面切回不重复确认。" +
                    "确认只放行一次，不设永久白名单。",
                13f, color = p.onSurfaceVariant),
                LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }.apply { tag = TAG_SENSITIVE_LIMITATION })
        // Page-layer injection skeleton: default OFF, disabled,
        // clearly labelled. Tapping explains; the switch itself is
        // not operable and no injection code exists or runs.
        rows.add(CfWidgets.row(activity, p, R.drawable.ic_lock,
            tint = 6,
            title = "页面层注入确认（评估中）",
            subtitle = "评估中未启用：不会向控制台页面注入脚本，" +
                "开关不可用",
            trailing = CfSwitch(activity, p, false) {}.apply {
                isEnabled = false
                alpha = 0.35f
                contentDescription = "页面层注入确认，评估中未启用"
            },
        ) {
            showPageLayerSkeleton()
        }.apply { tag = TAG_SENSITIVE_PAGE_LAYER })
        return rows
    }

    private fun showPageLayerSkeleton() {
        val p = palette
        CfDialogs.show(activity, p, "页面层注入确认（评估中）",
            CfTheme.text(activity,
                "评估中未启用。当前只有 URL 层拦截：进入敏感路径" +
                    "前确认，页内切换与页内按钮不在拦截范围内。\n\n" +
                    "页面层注入将来若要做，需要单独评估脚本注入的" +
                    "安全边界（注入代码能看到页面内容），在评估完成" +
                    "并明确启用前，本开关保持关闭且不可操作，" +
                    "应用不会向控制台页面注入任何脚本。",
                14f, color = p.onSurface),
            listOf(
                CfDialogs.Action("知道了", primary = true) {
                    it.dismiss()
                },
            ))
    }

    /** Pattern list dialog: every rule visible, per-rule delete,
     *  add, and reset-to-defaults. Reopens itself after each change
     *  so the list always shows the persisted state. */
    private fun showSensitivePatterns() {
        val p = palette
        val settings = gateway.settings()
        val patterns = settings.effectiveSensitiveNavPatterns
        val customized = settings.sensitiveNavPatterns != null
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(CfTheme.text(activity,
                "规则匹配 dash.cloudflare.com 的地址路径：* 匹配" +
                    "一段（如账号/站点），** 匹配零或多段。" +
                    (if (customized) "当前为自定义规则。"
                    else "当前为默认规则。") +
                    "最多 ${SensitiveNavPolicy.MAX_PATTERNS} 条。",
                13f, color = p.onSurfaceVariant))
            if (patterns.isEmpty()) {
                addView(CfTheme.text(activity,
                    "暂无规则：敏感确认不会拦截任何路径。" +
                        "可添加规则或恢复默认。",
                    14f, color = p.onSurface).apply {
                    setPadding(0, CfTheme.dp(activity, 12), 0, 0)
                })
            }
            patterns.forEach { pattern ->
                addView(LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(0, CfTheme.dp(activity, 6), 0,
                        CfTheme.dp(activity, 6))
                    addView(CfTheme.text(activity, pattern, 13f,
                        color = p.onSurface),
                        LinearLayout.LayoutParams(0,
                            ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                    addView(CfWidgets.textButton(activity, p, "删除",
                        color = p.error) {
                        updateSensitivePatterns(
                            patterns - pattern)
                    }.apply {
                        contentDescription = "删除规则 $pattern"
                    })
                })
            }
        }
        sensitivePatternsDialog?.let { runCatching { it.dismiss() } }
        sensitivePatternsDialog = CfDialogs.show(
            activity, p, "敏感路径规则", content, listOf(
                CfDialogs.Action("恢复默认") { dialog ->
                    dialog.dismiss()
                    sensitivePatternsDialog = null
                    updateSensitivePatterns(null)
                },
                CfDialogs.Action("添加规则") { dialog ->
                    dialog.dismiss()
                    sensitivePatternsDialog = null
                    addSensitivePattern()
                },
                CfDialogs.Action("关闭", primary = true) { dialog ->
                    dialog.dismiss()
                    sensitivePatternsDialog = null
                },
            ))
    }

    /** Persist a new pattern list (null = back to defaults), then
     *  refresh the page and reopen the list on the stored state. */
    private fun updateSensitivePatterns(patterns: List<String>?) {
        try {
            gateway.update(gateway.settings()
                .copy(sensitiveNavPatterns = patterns))
        } catch (e: Exception) {
            CfSnack.show(activity, palette, "保存失败：${msg(e)}")
            return
        }
        refresh()
        showSensitivePatterns()
    }

    private fun addSensitivePattern() {
        editText(title = "添加敏感路径规则",
            initial = "",
            hint = "例如 /*/billing/**",
            helper = "以 / 开头；* 匹配一段，** 匹配零或多段；" +
                "每段只能是小写字母/数字/._~-。例如 " +
                "/*/workers/**/settings/**",
        ) { value ->
            val error = SensitiveNavPolicy.patternError(value)
            if (error != null) return@editText error
            val pattern = SensitiveNavPolicy.normalizePattern(value)
                ?: return@editText "格式不正确"
            val current =
                gateway.settings().effectiveSensitiveNavPatterns
            if (pattern in current) return@editText "该规则已存在"
            if (current.size >= SensitiveNavPolicy.MAX_PATTERNS) {
                return@editText "规则已达上限" +
                    "（${SensitiveNavPolicy.MAX_PATTERNS} 条）"
            }
            try {
                gateway.update(gateway.settings().copy(
                    sensitiveNavPatterns = current + pattern))
            } catch (e: Exception) {
                return@editText "保存失败：${msg(e)}"
            }
            refresh()
            showSensitivePatterns()
            null
        }
    }

    private fun clearRecentVisits() {
        val clear = onClearRecentVisits ?: return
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
                            "清除失败：${msg(e)}")
                        return@Action
                    }
                    refresh()
                    CfSnack.show(activity, palette, "最近访问记录已清除")
                },
            ))
    }

    /** Group card with hairline dividers inset 60dp between rows. */
    private fun group(rows: List<View>): FrameLayout {
        val p = palette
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

    private fun clearCache() {
        if (clearing) return
        val p = palette
        CfDialogs.show(activity, p, "清除网页缓存",
            CfTheme.text(activity,
                "将清除所有账号的网页缓存，并同时清除各账号共用的" +
                    "静态资源缓存（当前 " +
                    SharedStaticCache.formatSize(
                        runCatching { sharedCacheSizeBytes() }
                            .getOrDefault(0)) +
                    "）。共享的只是 JS/CSS/图片/字体等静态资源，" +
                    "不含 Cookie 等登录数据；各账号登录状态不受影响。",
                14f, color = p.onSurface),
            listOf(
                CfDialogs.Action("取消") { it.dismiss() },
                CfDialogs.Action("清除", primary = true) { dialog ->
                    dialog.dismiss()
                    if (clearing) return@Action
                    clearing = true
                    try {
                        if (onClearCache == null) {
                            CfSnack.show(activity, palette,
                                "缓存清理尚未接入原生层，未执行")
                        } else {
                            onClearCache.invoke()
                            refresh()
                            CfSnack.show(activity, palette, "网页缓存已清除")
                        }
                    } catch (e: Exception) {
                        CfSnack.show(activity, palette,
                            "缓存清理失败：${msg(e)}")
                    } finally {
                        clearing = false
                    }
                },
            ))
    }

    private fun showAbout() {
        val p = palette
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(CfTheme.text(activity, version, 14f,
                color = p.onSurfaceVariant))
            addView(View(activity), LinearLayout.LayoutParams(
                1, CfTheme.dp(activity, 12)))
            addView(CfTheme.text(activity,
                "非 Cloudflare 官方应用。Cloudflare 为 Cloudflare, Inc. 的商标。",
                14f, color = p.onSurface))
        }
        CfDialogs.show(activity, p, "CF Multi", content, listOf(
            CfDialogs.Action("关闭", primary = true) { it.dismiss() },
        ))
    }

    /**
     * Edit dialog; [onSave] returns an inline error message or null on
     * success (dialog then dismisses). Empty input is rejected inline
     * unless [allowEmpty].
     */
    private fun editText(title: String, initial: String, hint: String,
                         helper: String? = null,
                         inputType: Int = InputType.TYPE_CLASS_TEXT,
                         allowEmpty: Boolean = false,
                         onSave: (String) -> String?) {
        val p = palette
        val field = CfWidgets.input(activity, p, hint, initial = initial,
            inputType = inputType)
        val error = CfWidgets.errorText(activity, p)
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(field)
            addView(error)
            if (helper != null) {
                addView(CfTheme.text(activity, helper, 13f,
                    color = p.onSurfaceVariant).apply {
                    setPadding(0, CfTheme.dp(activity, 10), 0, 0)
                })
            }
        }
        CfDialogs.show(activity, p, title, content, listOf(
            CfDialogs.Action("取消") { it.dismiss() },
            CfDialogs.Action("保存", primary = true) { dialog ->
                if (!allowEmpty && field.text.toString().trim().isEmpty()) {
                    CfWidgets.showError(error, "不能为空")
                    return@Action
                }
                val result = onSave(field.text.toString())
                if (result != null) {
                    CfWidgets.showError(error, result)
                    return@Action
                }
                dialog.dismiss()
            },
        ))
        field.requestFocus()
        field.setSelection(field.text.length)
    }

    private fun msg(e: Exception): String = e.message ?: e.javaClass.simpleName

    companion object {
        const val TAG_POOL_CAP_VALUE = "pool-cap-value"
        const val TAG_SECURITY_TOGGLE = "settings-security-toggle"
        const val TAG_RECENT_VISITS_TOGGLE = "recent-visits-toggle"
        const val TAG_RECENT_VISITS_OPEN = "recent-visits-open"
        const val TAG_RECENT_VISITS_CLEAR = "recent-visits-clear"
        const val TAG_SENSITIVE_TOGGLE = "sensitive-nav-toggle"
        const val TAG_SENSITIVE_PATTERNS = "sensitive-nav-patterns"
        const val TAG_SENSITIVE_LIMITATION = "sensitive-nav-limitation"
        const val TAG_SENSITIVE_PAGE_LAYER = "sensitive-page-layer"
    }
}
