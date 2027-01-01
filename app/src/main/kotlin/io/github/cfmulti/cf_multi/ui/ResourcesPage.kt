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
import io.github.cfmulti.cf_multi.core.Account
import io.github.cfmulti.cf_multi.core.ResourceSection
import io.github.cfmulti.cf_multi.core.ResourcesSnapshot
import io.github.cfmulti.cf_multi.core.ResourcesStore
import io.github.cfmulti.cf_multi.core.StoredCredentialKind
import io.github.cfmulti.cf_multi.importing.AccountUsage
import io.github.cfmulti.cf_multi.importing.GraphqlHttpClient
import io.github.cfmulti.cf_multi.importing.GraphqlUsageApi
import io.github.cfmulti.cf_multi.importing.ResourcesApi
import io.github.cfmulti.cf_multi.importing.ResourcesHttpClient
import io.github.cfmulti.cf_multi.importing.ResourcesPermissions
import io.github.cfmulti.cf_multi.importing.TokenTemplate
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/**
 * 账号资源与额度 page (plan item 5, P1 slice B). Grouped sections:
 * 域名 Zone -> DNS 记录（点开）/ Workers / KV / D1 / R2 / 额度汇总，
 * each with fetch time, refresh, and per-section permission state —
 * one section's 403 never blanks the page.
 *
 * Token handling (strong copy in-page):
 *  - Default NOT saved: paste a scoped read-only API Token, one-shot
 *    fetch, memory only.
 *  - Opt-in checkbox "加密保存 Token 以便刷新" -> [ResourcesStore]
 *    tokens.v1 (encrypted, separate from accounts.v1); delete button
 *    removes it and restores one-shot behavior.
 *  - Global API Key is never accepted for saving here (store hard-
 *    rejects it); minimum verified read-only permissions are listed
 *    verbatim from [ResourcesPermissions].
 * Snapshot is encrypted (resources.v1) with timestamp; stale data is
 * marked 过期. Quota numbers are local aggregates with source/date.
 * Official usage comes from read-only GraphQL Analytics POST
 * ([GraphqlUsageApi], docs/graphql-usage.md), fetched with the same
 * token alongside the GET lists and held in memory only (not in the
 * snapshot); when present it replaces the snapshot's no-GET-interface
 * quota lines, per-section errors isolated. Unverified surfaces
 * (Pages, D1 storage) stay explicit no-interface lines.
 */
class ResourcesPage(
    private val activity: Activity,
    private val account: Account,
    private val store: ResourcesStore,
    private val paletteProvider: () -> CfTheme.Palette,
    private val api: ResourcesApi = ResourcesApi(ResourcesHttpClient),
    private val usageApi: GraphqlUsageApi = GraphqlUsageApi(GraphqlHttpClient),
    private val onBack: () -> Unit = {},
    /**
     * Open [url] in this account's isolated WebView (host wiring).
     * Used by the one-click read-only Token template button; the
     * created token is copied back manually, never scraped.
     */
    private val onCreateToken: (Account, String) -> Unit = { _, _ -> },
) : FrameLayout(activity) {

    private val palette: CfTheme.Palette get() = paletteProvider()
    private val executor = Executors.newSingleThreadExecutor()
    private var snapshot: ResourcesSnapshot? = null
    /** GraphQL usage, memory-only; null until a refresh fetches it. */
    private var usage: AccountUsage? = null
    private var loading: Boolean = false
    private var statusLine: String? = null
    private val expandedZones = mutableSetOf<String>()

    init {
        // Encrypted snapshot read off the UI thread; page renders
        // immediately and re-renders when it lands.
        executor.execute {
            val loaded = try {
                store.loadSnapshot(account.id)
            } catch (_: Exception) {
                null
            }
            activity.runOnUiThread {
                if (snapshot == null) snapshot = loaded
                render()
            }
        }
        render()
    }

    fun destroy() {
        executor.shutdownNow()
    }

    // ---- actions -----------------------------------------------------

    private fun refreshWithToken(token: String, saveOptIn: Boolean) {
        if (loading) return
        val cfAccountId = account.cloudflareAccountId?.trim()?.ifEmpty { null }
        if (cfAccountId == null) {
            statusLine = "此账号尚未填写 Cloudflare account id，" +
                "账号级资源（Workers/KV/D1/R2）无法拉取；" +
                "请先在账号编辑中填写，或用 Token 导入自动填充。"
            render()
            return
        }
        loading = true
        statusLine = "正在拉取（只读 GET + GraphQL 用量）…"
        render()
        executor.execute {
            var error: String? = null
            var fresh: ResourcesSnapshot? = null
            var freshUsage: AccountUsage? = null
            try {
                fresh = api.fetchAll(token, account.id, cfAccountId)
                store.saveSnapshot(fresh)
                // Usage is per-section isolated inside fetchUsage; a
                // failure here must not lose the saved snapshot.
                freshUsage = try {
                    usageApi.fetchUsage(token, cfAccountId)
                } catch (_: Exception) {
                    null
                }
                if (saveOptIn) {
                    store.saveToken(
                        account.id, StoredCredentialKind.API_TOKEN, token,
                        optIn = true,
                    )
                }
            } catch (e: Exception) {
                // Never include the token; exception text is ours.
                error = "拉取失败：${e.message ?: e.javaClass.simpleName}"
            }
            activity.runOnUiThread {
                loading = false
                if (fresh != null) snapshot = fresh
                if (freshUsage != null) usage = freshUsage
                statusLine = error ?: "已更新 ${formatTime(System.currentTimeMillis())}"
                render()
            }
        }
    }

    private fun refreshWithSavedToken() {
        executor.execute {
            val token = try {
                store.loadToken(account.id)
            } catch (_: Exception) {
                null
            }
            activity.runOnUiThread {
                if (token == null) {
                    statusLine = "没有已保存的 Token，请粘贴只读 Token 拉取。"
                    render()
                } else {
                    refreshWithToken(token, saveOptIn = false)
                }
            }
        }
    }

    private fun deleteSavedToken() {
        executor.execute {
            try {
                store.deleteToken(account.id)
            } catch (_: Exception) {
            }
            activity.runOnUiThread {
                statusLine = "已删除保存的 Token，恢复不落盘；下次刷新需重新粘贴。"
                render()
            }
        }
    }

    // ---- rendering ---------------------------------------------------

    private fun render() {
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
        column.addView(
            CfTheme.pageHeader(
                activity, p, "账号资源",
                actions = listOf(
                    CfWidgets.iconButton(
                        activity, p, R.drawable.ic_refresh, "刷新",
                        enabled = !loading,
                    ) { refreshWithSavedToken() },
                ),
            ),
        )
        val body = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, 0, CfTheme.dp(activity, 120))
        }
        column.addView(
            ScrollView(activity).apply {
                addView(
                    body,
                    LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ),
                )
            },
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f,
            ),
        )

        body.addView(headerCard(p))
        body.addView(tokenCard(p))

        val snap = snapshot
        if (snap == null) {
            body.addView(CfTheme.sectionTitle(activity, p, "资源"))
            body.addView(group(p, listOf(infoRow(p, "尚无数据。粘贴只读 API Token 后点「拉取资源」。"))))
            return
        }
        body.addView(zonesSection(p, snap))
        body.addView(
            section(
                p, "Workers", snap,
                snap.workers,
                emptyText = "无 Workers 脚本",
            ) { w ->
                row(
                    p, R.drawable.ic_cloud, 0, w.name,
                    listOfNotNull(
                        w.modifiedOn?.let { "修改 $it" },
                        w.compatibilityDate?.let { "compat $it" },
                    ).joinToString(" · ").ifEmpty { null },
                )
            },
        )
        body.addView(
            section(
                p, "KV 命名空间", snap, snap.kvNamespaces,
                emptyText = "无 KV 命名空间",
            ) { ns ->
                row(
                    p, R.drawable.ic_key, 1, ns.title.ifEmpty { ns.id },
                    ns.jurisdiction?.let { "jurisdiction $it" },
                )
            },
        )
        body.addView(
            section(
                p, "D1 数据库", snap, snap.d1Databases,
                emptyText = "无 D1 数据库",
            ) { db ->
                row(
                    p, R.drawable.ic_dashboard, 2, db.name.ifEmpty { db.uuid },
                    db.fileSize?.let { "file_size $it（接口原值）" },
                )
            },
        )
        body.addView(
            section(
                p, "R2 桶", snap, snap.r2Buckets,
                emptyText = "无 R2 桶",
            ) { bucket ->
                row(
                    p, R.drawable.ic_cloud, 3, bucket.name,
                    listOfNotNull(bucket.location, bucket.jurisdiction)
                        .joinToString(" · ").ifEmpty { null },
                )
            },
        )
        body.addView(quotaSection(p, snap))
    }

    private fun headerCard(p: CfTheme.Palette): View {
        val snap = snapshot
        val stale = snap?.isStale(System.currentTimeMillis()) == true
        val lines = mutableListOf<View>()
        lines += row(
            p, R.drawable.ic_person, 0, account.displayName,
            listOfNotNull(
                account.email,
                account.cloudflareAccountId?.let { "account $it" },
            ).joinToString(" · ").ifEmpty { null },
        )
        lines += infoRow(
            p,
            when {
                snap == null -> "未拉取过资源"
                stale -> "数据已过期（拉取于 ${formatTime(snap.fetchedAtMillis)}），请刷新"
                else -> "拉取于 ${formatTime(snap.fetchedAtMillis)}"
            },
        )
        statusLine?.let { lines += infoRow(p, it) }
        return group(p, lines, title = null)
    }

    private fun tokenCard(p: CfTheme.Palette): View {
        val input = CfWidgets.input(
            activity, p, "粘贴只读 API Token（默认不保存）",
            inputType = InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_VARIATION_PASSWORD,
        )
        var optIn = false
        val optInSwitch = CfSwitch(activity, p, false) { optIn = it }
        val content = LinearLayout(activity).apply {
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
                    if (loading) "拉取中…" else "拉取资源",
                    iconRes = R.drawable.ic_refresh,
                ) {
                    val token = input.text.toString().trim()
                    if (token.isEmpty()) {
                        refreshWithSavedToken()
                    } else {
                        refreshWithToken(token, saveOptIn = optIn)
                    }
                },
            )
            addView(spacer(12))
            addView(
                CfWidgets.primaryButton(
                    activity, p, "一键创建只读 Token",
                    iconRes = R.drawable.ic_key,
                ) {
                    onCreateToken(
                        account,
                        TokenTemplate.url(account.cloudflareAccountId),
                    )
                },
            )
            addView(spacer(8))
            addView(
                CfTheme.text(
                    activity,
                    "将在此账号的隔离控制台中打开官方 Token 模板页，" +
                        "只读权限已自动勾选" +
                        (account.cloudflareAccountId?.let {
                            "，账号范围已预填此账号"
                        } ?: "（此账号未填 account id，账号范围请在页面选择）") +
                        "。创建后复制 Token，回到本页粘贴到上方输入框。" +
                        "若 User > User Details > Read 未自动勾选，" +
                        "请手动补上（官方模板未提供该项短 key）。",
                    13f, color = p.onSurfaceVariant,
                ),
            )
            addView(spacer(4))
            addView(
                CfWidgets.textButton(
                    activity, p, "删除已保存的 Token", color = p.error,
                ) { deleteSavedToken() },
            )
        }
        val wrap = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(CfTheme.sectionTitle(activity, p, "API Token（只读）"))
            addView(group(p, listOf(content), title = null))
        }
        return wrap
    }

    private fun zonesSection(
        p: CfTheme.Palette,
        snap: ResourcesSnapshot,
    ): View {
        val rows = mutableListOf<View>()
        sectionErrorRow(p, snap.zones)?.let { rows += it }
        if (snap.zones.items.isEmpty() && snap.zones.error == null) {
            rows += infoRow(p, "无域名（Zone）")
        }
        snap.zones.items.forEach { zone ->
            val dns = snap.dnsByZone[zone.id]
            val expanded = zone.id in expandedZones
            rows += CfWidgets.row(
                activity, p, R.drawable.ic_cloud, tint = 4,
                title = zone.name.ifEmpty { zone.id },
                subtitle = listOfNotNull(
                    zone.status, zone.planName,
                    dns?.let {
                        it.error?.message ?: "DNS ${it.items.size} 条"
                    },
                ).joinToString(" · ").ifEmpty { null },
                trailing = CfWidgets.icon(
                    activity,
                    if (expanded) {
                        R.drawable.ic_arrow_upward
                    } else {
                        R.drawable.ic_chevron_right
                    },
                    p.onSurfaceVariant, 20,
                ),
            ) {
                if (expanded) expandedZones.remove(zone.id)
                else expandedZones.add(zone.id)
                render()
            }
            if (expanded) {
                when {
                    dns == null -> rows += infoRow(p, "未拉取 DNS 记录")
                    dns.error != null -> rows += infoRow(p, dns.error.message)
                    dns.items.isEmpty() -> rows += infoRow(p, "无 DNS 记录")
                    else -> dns.items.forEach { rec ->
                        rows += row(
                            p, R.drawable.ic_info, 5,
                            "${rec.type}  ${rec.name}",
                            listOfNotNull(
                                rec.content.ifEmpty { null },
                                rec.ttl?.let { "TTL $it" },
                                rec.proxied?.let { if (it) "已代理" else "仅 DNS" },
                                rec.priority?.let { "priority $it" },
                            ).joinToString(" · ").ifEmpty { null },
                        )
                    }
                }
                if (dns?.truncated == true) {
                    rows += infoRow(p, "DNS 记录过多，仅显示前一部分")
                }
            }
        }
        if (snap.zones.truncated) rows += infoRow(p, "域名过多，仅显示前一部分")
        return group(p, rows, title = sectionTitleText("域名与 DNS", snap))
    }

    private fun quotaSection(
        p: CfTheme.Palette,
        snap: ResourcesSnapshot,
    ): View {
        val currentUsage = usage
        // With GraphQL usage in hand, its verified sections replace
        // the snapshot's no-GET-interface lines for the same usage;
        // local aggregates (counts, D1 file_size) stay.
        val quotaEntries = if (currentUsage == null) {
            snap.quota
        } else {
            snap.quota.filter { it.label !in REPLACED_BY_GRAPHQL }
        }
        val rows = mutableListOf<View>()
        quotaEntries.forEach { entry ->
            rows += row(
                p, R.drawable.ic_info, 6,
                if (entry.value == null) {
                    entry.label
                } else {
                    "${entry.label}：${entry.value}"
                },
                "${entry.note}｜来源 ${entry.source}｜" +
                    formatTime(snap.fetchedAtMillis),
            )
        }
        if (currentUsage == null) {
            rows += infoRow(
                p,
                "官方用量（Workers/KV/D1/R2 请求与操作量）将在拉取资源时" +
                    "经只读 GraphQL 查询一并获取，需 Token 含 " +
                    "Account > Account Analytics > Read。",
            )
        } else {
            rows += infoRow(
                p,
                "官方用量（GraphQL，拉取于 " +
                    "${formatTime(currentUsage.fetchedAtMillis)}）：" +
                    AccountUsage.PERMISSION_NOTE,
            )
            currentUsage.sections.forEach { section ->
                val subtitle = "${section.periodLabel}｜来源 " +
                    "${section.source}｜" +
                    formatTime(currentUsage.fetchedAtMillis) +
                    if (section.truncated) "｜行数达上限，可能少计" else ""
                val error = section.error
                if (error != null) {
                    rows += CfWidgets.row(
                        activity, p, R.drawable.ic_warning, tint = 0,
                        title = "${section.label}：${error.message}",
                        subtitle = subtitle, danger = true,
                    )
                } else {
                    section.lines.forEach { line ->
                        rows += row(
                            p, R.drawable.ic_info, 6,
                            if (line.value == null) {
                                "${section.label} ${line.label}：无接口"
                            } else {
                                "${section.label} ${line.label}：" +
                                    formatCount(line.value)
                            },
                            listOfNotNull(line.note, subtitle)
                                .joinToString("｜"),
                        )
                    }
                }
            }
        }
        if (rows.isEmpty()) rows += infoRow(p, "尚无额度汇总")
        return group(p, rows, title = sectionTitleText("额度与用量", snap))
    }

    private fun formatCount(value: Long): String =
        java.text.NumberFormat.getIntegerInstance(Locale.getDefault())
            .format(value)

    private companion object {
        /** Snapshot quota labels superseded by GraphQL usage sections. */
        val REPLACED_BY_GRAPHQL: Set<String> = setOf(
            "Workers 请求量", "KV 读写/存储用量",
            "D1 行读/行写用量", "R2 操作/存储用量",
        )
    }

    private fun <T> section(
        p: CfTheme.Palette,
        title: String,
        snap: ResourcesSnapshot,
        section: ResourceSection<T>,
        emptyText: String,
        itemRow: (T) -> View,
    ): View {
        val rows = mutableListOf<View>()
        sectionErrorRow(p, section)?.let { rows += it }
        if (section.items.isEmpty() && section.error == null) {
            rows += infoRow(p, emptyText)
        }
        section.items.forEach { rows += itemRow(it) }
        if (section.truncated) rows += infoRow(p, "数量过多，仅显示前一部分")
        return group(p, rows, title = sectionTitleText(title, snap))
    }

    private fun sectionTitleText(
        title: String,
        snap: ResourcesSnapshot,
    ): String {
        val stale = snap.isStale(System.currentTimeMillis())
        return "$title · ${formatTime(snap.fetchedAtMillis)}" +
            if (stale) " · 已过期" else ""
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

    private fun group(
        p: CfTheme.Palette,
        rows: List<View>,
        title: String? = null,
    ): View {
        val wrap = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        if (title != null) {
            wrap.addView(CfTheme.sectionTitle(activity, p, title))
        }
        val card = CfTheme.card(activity, p).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply {
                marginStart = CfTheme.dp(activity, CfTheme.GUTTER)
                marginEnd = CfTheme.dp(activity, CfTheme.GUTTER)
                if (title == null) topMargin = CfTheme.dp(activity, 12)
            }
        }
        rows.forEachIndexed { index, row ->
            if (index > 0) card.addView(CfTheme.divider(activity, p))
            card.addView(row)
        }
        wrap.addView(card)
        return wrap
    }

    private fun spacer(dp: Int): View = View(activity).apply {
        layoutParams = LinearLayout.LayoutParams(1, CfTheme.dp(activity, dp))
    }

    private fun formatTime(millis: Long): String =
        SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault())
            .format(Date(millis))
}
