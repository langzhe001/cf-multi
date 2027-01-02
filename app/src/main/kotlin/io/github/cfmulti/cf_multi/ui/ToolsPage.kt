package io.github.cfmulti.cf_multi.ui

import android.app.Activity
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import io.github.cfmulti.cf_multi.R
import io.github.cfmulti.cf_multi.core.DevTools
import java.util.Locale
import java.util.TimeZone

/**
 * Developer tools page: ten purely local utilities (password / UUID /
 * hash / codec / JWT / timestamp / JSON / regex / colour / CIDR) in the
 * existing dsh geometry. All computation goes through
 * [DevTools]; this page owns only presentation and input state.
 *
 * Privacy contract: nothing typed or produced here is persisted — no
 * SharedPreferences, no KvStore, no files. State lives in the view
 * tree only. [clearSecrets] (host calls it when leaving the tab),
 * returning to the tool list, detaching the page, and [refresh]
 * (theme rebuild) all wipe every input/output; refresh keeps the
 * open tool but rebuilds it with fresh, empty inputs. Copies go
 * through [VaultClipboard.copySensitive] (sensitive clip flag +
 * 30-second auto-clear).
 *
 * Host wiring: construct with the palette provider, forward the
 * system back press to [handleBack] before leaving the tab, and call
 * [clearSecrets] when the tools tab loses focus.
 */
class ToolsPage(
    private val activity: Activity,
    private val paletteProvider: () -> CfTheme.Palette,
) : FrameLayout(activity) {

    private val palette: CfTheme.Palette get() = paletteProvider()

    /** Open tool id, null = tool list. */
    private var openToolId: String? = null

    /**
     * Bumped on every rebuild / wipe / detach. Background work
     * (hash / JSON / regex / codec-sized jobs) captures the current
     * generation and drops its result if the page moved on, so a
     * stale result can never land in a fresh (or cleared) page.
     */
    private var generation: Int = 0

    private data class ToolDef(
        val id: String,
        val group: String,
        val title: String,
        val subtitle: String,
        val iconRes: Int,
        val tint: Int,
    )

    private val tools = listOf(
        ToolDef("password", "生成", "密码/Token 生成器",
            "长度、字符集、前后缀与批量生成，附熵估算",
            R.drawable.ic_password, 0),
        ToolDef("uuid", "生成", "UUID/随机数",
            "UUID v4、随机 Hex 与随机 Base64",
            R.drawable.ic_fingerprint_id, 1),
        ToolDef("hash", "编码与摘要", "哈希/HMAC",
            "SHA-1/256/384/512，Hex 与 Base64 双输出",
            R.drawable.ic_hash, 2),
        ToolDef("codec", "编码与摘要", "Base64/URL/Hex",
            "三种编码互转，含 URL-safe 与组件编码",
            R.drawable.ic_swap_horiz, 3),
        ToolDef("jwt", "编码与摘要", "JWT 解码",
            "只解码 Header/Payload，不验证签名",
            R.drawable.ic_token, 4),
        ToolDef("time", "数据与文本", "时间戳",
            "秒/毫秒与本地、UTC 日期时间互转",
            R.drawable.ic_schedule, 5),
        ToolDef("json", "数据与文本", "JSON 格式化",
            "格式化、压缩与校验，错误位置明示",
            R.drawable.ic_code, 6),
        ToolDef("regex", "数据与文本", "正则测试",
            "匹配列表、区间与捕获组，i/m/s 开关",
            R.drawable.ic_search, 7),
        ToolDef("color", "颜色与网络", "颜色转换",
            "HEX/RGB/HSL/HSV 与黑白对比度、AA 判定",
            R.drawable.ic_brightness, 0),
        ToolDef("cidr", "颜色与网络", "CIDR 子网",
            "IPv4/IPv6 网络、主机范围与地址数量",
            R.drawable.ic_globe, 1),
    )

    init {
        refresh()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        // Rebuild fresh on (re)attach: whatever was wiped on detach
        // must not reappear, and the palette may have changed.
        refresh()
    }

    override fun onDetachedFromWindow() {
        generation++
        wipeTree(this)
        openToolId = null
        super.onDetachedFromWindow()
    }

    /**
     * Rebuild with the current palette. The open tool stays open but
     * its inputs/outputs are NOT carried over — a theme switch must
     * never resurrect a secret into a new view tree.
     */
    fun refresh() {
        generation++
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

        val tool = tools.firstOrNull { it.id == openToolId }
        if (tool == null) {
            column.addView(CfTheme.pageHeader(activity, p, "工具"))
            column.addView(CfTheme.text(activity,
                "纯本地 · 零外发 · 输入不保存", 13f,
                color = p.onSurfaceVariant).apply {
                setPadding(CfTheme.dp(activity, CfTheme.GUTTER), 0,
                    CfTheme.dp(activity, CfTheme.GUTTER),
                    CfTheme.dp(activity, 4))
            })
        } else {
            column.addView(detailHeader(p, tool))
        }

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

        if (tool == null) renderList(body, p) else renderDetail(body, p, tool)
    }

    /** Wipe every input/output and return to the tool list. */
    fun clearSecrets() {
        generation++
        wipeTree(this)
        openToolId = null
        refresh()
    }

    /** Detail -> list consumes the press; on the list, not handled. */
    fun handleBack(): Boolean {
        if (openToolId == null) return false
        clearSecrets()
        return true
    }

    private fun openTool(id: String) {
        generation++
        wipeTree(this)
        openToolId = id
        refresh()
    }

    /**
     * Blank every EditText and every view tagged sensitive, and drop
     * dynamic result rows, anywhere in the current tree. Runs before
     * the tree is discarded so secrets do not linger in detached
     * views the host might still reference.
     */
    private fun wipeTree(view: View) {
        when (view) {
            is EditText -> view.setText("")
            is TextView -> if (view.tag == TAG_SENSITIVE) view.text = ""
        }
        if (view is ViewGroup) {
            if (view.tag == TAG_RESULTS) view.removeAllViews()
            for (i in 0 until view.childCount) wipeTree(view.getChildAt(i))
        }
    }

    // ------------------------------------------------------------------
    // List + detail scaffold
    // ------------------------------------------------------------------

    private fun renderList(body: LinearLayout, p: CfTheme.Palette) {
        tools.groupBy { it.group }.forEach { (groupName, defs) ->
            body.addView(CfTheme.sectionTitle(activity, p, groupName))
            body.addView(group(p, defs.map { def ->
                CfWidgets.row(activity, p, def.iconRes, tint = def.tint,
                    title = def.title, subtitle = def.subtitle) {
                    openTool(def.id)
                }.apply { tag = "tool-${def.id}" }
            }))
        }
        body.addView(CfTheme.text(activity,
            "离开工具页、返回列表或切换主题时，输入与输出都会被清除；" +
                "复制的内容 30 秒后自动从剪贴板清除。",
            12f, color = p.faint).apply {
            setPadding(CfTheme.dp(activity, CfTheme.GUTTER),
                CfTheme.dp(activity, 20),
                CfTheme.dp(activity, CfTheme.GUTTER), 0)
        })
    }

    private fun detailHeader(p: CfTheme.Palette, tool: ToolDef): LinearLayout =
        LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(CfTheme.dp(activity, 8), CfTheme.dp(activity, 12),
                CfTheme.dp(activity, CfTheme.GUTTER),
                CfTheme.dp(activity, 8))
            addView(CfWidgets.iconButton(activity, p,
                R.drawable.ic_chevron_left, "返回工具列表") {
                handleBack()
            })
            addView(CfWidgets.iconDisc(activity, p, tool.iconRes,
                tint = tool.tint))
            addView(spacerW(12))
            addView(LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                addView(CfTheme.text(activity, tool.title, 20f,
                    semibold = true, color = p.onSurface))
                addView(CfTheme.text(activity, tool.subtitle, 13f,
                    color = p.onSurfaceVariant).apply {
                    maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.END
                })
            }, LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }

    private fun renderDetail(body: LinearLayout, p: CfTheme.Palette,
                             tool: ToolDef) {
        when (tool.id) {
            "password" -> buildPassword(body, p)
            "uuid" -> buildUuid(body, p)
            "hash" -> buildHash(body, p)
            "codec" -> buildCodec(body, p)
            "jwt" -> buildJwt(body, p)
            "time" -> buildTime(body, p)
            "json" -> buildJson(body, p)
            "regex" -> buildRegex(body, p)
            "color" -> buildColor(body, p)
            "cidr" -> buildCidr(body, p)
        }
    }

    // ------------------------------------------------------------------
    // Shared building blocks (SettingsPage/VaultPage geometry)
    // ------------------------------------------------------------------

    /** Group card with hairline dividers inset 60dp between rows. */
    private fun group(p: CfTheme.Palette, rows: List<View>): FrameLayout {
        val card = CfTheme.card(activity, p)
        rows.forEachIndexed { index, row ->
            if (index > 0) card.addView(CfTheme.divider(activity, p))
            card.addView(row)
        }
        return gutterFrame(card)
    }

    /** Card whose children stack without dividers (padded content). */
    private fun card(p: CfTheme.Palette, vararg views: View): FrameLayout {
        val card = CfTheme.card(activity, p)
        views.forEach { card.addView(it) }
        return gutterFrame(card)
    }

    private fun gutterFrame(content: View): FrameLayout =
        FrameLayout(activity).apply {
            setPadding(CfTheme.dp(activity, CfTheme.GUTTER), 0,
                CfTheme.dp(activity, CfTheme.GUTTER), 0)
            addView(content, LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT))
        }

    /** Vertical stack with 16dp side padding inside a card. */
    private fun pad(vararg views: View, top: Int = 16,
                    bottom: Int = 16): LinearLayout =
        LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(CfTheme.dp(activity, 16), CfTheme.dp(activity, top),
                CfTheme.dp(activity, 16), CfTheme.dp(activity, bottom))
            views.forEach { addView(it) }
        }

    private fun spacer(h: Int): View = View(activity).apply {
        layoutParams = LinearLayout.LayoutParams(1, CfTheme.dp(activity, h))
    }

    private fun spacerW(w: Int): View = View(activity).apply {
        layoutParams = LinearLayout.LayoutParams(CfTheme.dp(activity, w), 1)
    }

    private fun section(body: LinearLayout, p: CfTheme.Palette,
                        title: String) {
        body.addView(CfTheme.sectionTitle(activity, p, title))
    }

    private fun switchRow(p: CfTheme.Palette, iconRes: Int, tint: Int,
                          title: String, subtitle: String,
                          checked: Boolean,
                          onChanged: (Boolean) -> Unit): View =
        CfWidgets.row(activity, p, iconRes, tint = tint, title = title,
            subtitle = subtitle,
            trailing = CfSwitch(activity, p, checked) { onChanged(it) })

    private fun textInput(p: CfTheme.Palette, hint: String,
                          initial: String = "",
                          inputType: Int = InputType.TYPE_CLASS_TEXT or
                              InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS,
                          singleLine: Boolean = true,
                          minLines: Int = 1,
                          mono: Boolean = false): EditText =
        CfWidgets.input(activity, p, hint, initial = initial,
            inputType = if (singleLine) inputType else
                inputType or InputType.TYPE_TEXT_FLAG_MULTI_LINE,
            singleLine = singleLine).apply {
            if (!singleLine) {
                this.minLines = minLines
                gravity = Gravity.TOP or Gravity.START
            }
            if (mono) {
                typeface = Typeface.MONOSPACE
                textSize = 13f
            }
        }

    private fun numberInput(p: CfTheme.Palette, hint: String,
                            initial: String): EditText =
        textInput(p, hint, initial = initial,
            inputType = InputType.TYPE_CLASS_NUMBER)

    /** Label + input (+ optional helper) as one stacked field. */
    private fun field(p: CfTheme.Palette, label: String, input: EditText,
                      helper: String? = null): LinearLayout =
        LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(CfWidgets.fieldLabel(activity, p, label))
            addView(input)
            if (helper != null) {
                addView(CfTheme.text(activity, helper, 12f,
                    color = p.onSurfaceVariant).apply {
                    setPadding(0, CfTheme.dp(activity, 6), 0, 0)
                })
            }
        }

    /** Two fields side by side, equal weight. */
    private fun fieldPair(left: View, right: View): LinearLayout =
        LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(left, LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(spacerW(12))
            addView(right, LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }

    /** Monospace, selectable, wipe-tagged value text. */
    private fun mono(p: CfTheme.Palette, value: String = "",
                     sizeSp: Float = 13f): TextView =
        CfTheme.text(activity, value, sizeSp, color = p.onSurface).apply {
            tag = TAG_SENSITIVE
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
        }

    private fun copyButton(p: CfTheme.Palette, label: String,
                           value: () -> String): View =
        CfWidgets.iconButton(activity, p, R.drawable.ic_content_copy,
            "复制$label") { copyValue(label, value()) }

    private fun copyValue(label: String, value: String) {
        if (value.isEmpty()) {
            CfSnack.show(activity, palette, "暂无可复制内容")
            return
        }
        VaultClipboard.copySensitive(activity, label, value,
            autoClear = true)
        CfSnack.show(activity, palette, "已复制 · 30 秒后自动清除")
    }

    /**
     * Output card: header row (label + copy icon) over a monospace
     * selectable value. Empty value shows a faint placeholder hint
     * that is never copied.
     */
    private fun outputCard(p: CfTheme.Palette,
                           label: String): Pair<FrameLayout, TextView> {
        val value = mono(p).apply {
            hint = "暂无输出"
            setHintTextColor(p.faint)
        }
        val header = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(CfTheme.text(activity, label, 13f, semibold = true,
                color = p.onSurfaceVariant),
                LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(copyButton(p, label) { value.text.toString() })
        }
        return card(p, pad(header, value, top = 8)) to value
    }

    /** One copyable result line: mono value + copy icon. */
    private fun resultRow(p: CfTheme.Palette, label: String,
                          value: String): LinearLayout =
        LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(CfTheme.dp(activity, 16), CfTheme.dp(activity, 6),
                CfTheme.dp(activity, 8), CfTheme.dp(activity, 6))
            addView(mono(p, value), LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(copyButton(p, label) { value })
        }

    /** Label over copyable mono value (meta / conversion results). */
    private fun kvRow(p: CfTheme.Palette, label: String,
                      value: String): LinearLayout =
        LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(CfTheme.dp(activity, 16), CfTheme.dp(activity, 10),
                CfTheme.dp(activity, 8), CfTheme.dp(activity, 10))
            addView(CfTheme.text(activity, label, 12f, semibold = true,
                color = p.onSurfaceVariant))
            addView(LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(mono(p, value), LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                addView(copyButton(p, label) { value })
            })
        }

    /** Dynamic results container (wiped wholesale by clearSecrets). */
    private fun resultsContainer(): LinearLayout =
        LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            tag = TAG_RESULTS
        }

    private fun fillRows(p: CfTheme.Palette, container: LinearLayout,
                         rows: List<View>, emptyText: String) {
        container.removeAllViews()
        if (rows.isEmpty()) {
            container.addView(CfTheme.text(activity, emptyText, 13f,
                color = p.faint).apply {
                tag = TAG_SENSITIVE
                setPadding(CfTheme.dp(activity, 16),
                    CfTheme.dp(activity, 14),
                    CfTheme.dp(activity, 16), CfTheme.dp(activity, 14))
            })
            return
        }
        rows.forEachIndexed { index, row ->
            if (index > 0) {
                container.addView(CfTheme.divider(activity, p,
                    indentDp = 16))
            }
            container.addView(row)
        }
    }

    /** Secondary (outlined-container) button matching primary height. */
    private fun secondaryButton(p: CfTheme.Palette, label: String,
                                iconRes: Int? = null,
                                onClick: () -> Unit): LinearLayout =
        LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            isClickable = true
            isFocusable = true
            background = CfTheme.rounded(p.surfaceContainer,
                CfTheme.RADIUS_MD, activity, p.hairline)
            foreground = CfWidgets.ripple(activity, p, CfTheme.RADIUS_MD)
            setPadding(CfTheme.dp(activity, 16), CfTheme.dp(activity, 14),
                CfTheme.dp(activity, 16), CfTheme.dp(activity, 14))
            if (iconRes != null) {
                addView(CfWidgets.icon(activity, iconRes, p.onSurface, 18))
                addView(spacerW(8))
            }
            addView(CfTheme.text(activity, label, 15f, semibold = true,
                color = p.onSurface))
            setOnClickListener { onClick() }
        }

    /** Full-width action row in the page gutter, equal-weight buttons. */
    private fun buttonRow(vararg buttons: View): FrameLayout {
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            buttons.forEachIndexed { index, button ->
                if (index > 0) addView(spacerW(12))
                addView(button, LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            }
        }
        return gutterFrame(row).apply {
            setPadding(CfTheme.dp(activity, CfTheme.GUTTER),
                CfTheme.dp(activity, 16),
                CfTheme.dp(activity, CfTheme.GUTTER), 0)
        }
    }

    /** Error/status line in the gutter; returns frame + text view. */
    private fun errorBlock(p: CfTheme.Palette): Pair<FrameLayout, TextView> {
        val error = CfWidgets.errorText(activity, p)
        val frame = gutterFrame(error).apply {
            setPadding(CfTheme.dp(activity, CfTheme.GUTTER),
                CfTheme.dp(activity, 2),
                CfTheme.dp(activity, CfTheme.GUTTER), 0)
        }
        return frame to error
    }

    private fun msg(e: Exception): String =
        if (e is IllegalArgumentException) {
            e.message ?: "输入不合法"
        } else {
            "操作失败：${e.message ?: e.javaClass.simpleName}"
        }

    private fun showErr(p: CfTheme.Palette, error: TextView, e: Exception) {
        error.setTextColor(p.error)
        CfWidgets.showError(error, msg(e))
    }

    /** Synchronous action with explicit red error reporting. */
    private inline fun guard(p: CfTheme.Palette, error: TextView,
                             block: () -> Unit) {
        try {
            CfWidgets.showError(error, null)
            block()
        } catch (e: Exception) {
            showErr(p, error, e)
        }
    }

    /**
     * Background action for heavy work (hash / JSON / regex always;
     * anything that could jank on large input). The result is
     * dropped if the page was cleared, rebuilt or detached meanwhile.
     */
    private fun <T> runAsync(p: CfTheme.Palette, error: TextView,
                             compute: () -> T, onOk: (T) -> Unit) {
        val gen = generation
        error.setTextColor(p.onSurfaceVariant)
        CfWidgets.showError(error, "处理中…")
        Thread {
            try {
                val result = compute()
                post {
                    if (gen == generation) {
                        CfWidgets.showError(error, null)
                        onOk(result)
                    }
                }
            } catch (e: Exception) {
                post { if (gen == generation) showErr(p, error, e) }
            }
        }.apply {
            isDaemon = true
            name = "cf-tools"
        }.start()
    }

    private fun parseInt(input: EditText, label: String,
                         min: Int, max: Int): Int {
        val raw = input.text.toString().trim()
        val value = raw.toIntOrNull()
            ?: throw IllegalArgumentException("${label}需为整数")
        if (value !in min..max) {
            throw IllegalArgumentException("${label}需在 ${min}–${max} 之间")
        }
        return value
    }

    private fun watcher(onChange: (String) -> Unit): TextWatcher =
        object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int,
                                           count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int,
                                       before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                onChange(s?.toString() ?: "")
            }
        }

    /** Format a core numeric (Double/Int/Long) without type guessing. */
    private fun fmt(value: Any?, digits: Int = 1): String {
        val d = (value as? Number)?.toDouble() ?: return value.toString()
        return String.format(Locale.US, "%.${digits}f", d)
    }

    companion object {
        private const val TAG_SENSITIVE = "tool-sensitive"
        private const val TAG_RESULTS = "tool-results"
        private const val MAX_RENDERED_MATCHES = 200
    }

    // ------------------------------------------------------------------
    // 密码/Token 生成器
    // ------------------------------------------------------------------

    private fun buildPassword(body: LinearLayout, p: CfTheme.Palette) {
        var upper = true
        var lower = true
        var digits = true
        var symbols = true
        var excludeAmbiguous = false
        var customOnly = false
        var lastResults: List<String> = emptyList()

        val lengthInput = numberInput(p, "16", "16")
        val seek = SeekBar(activity).apply {
            max = 60 // 4..64; API 23 has no SeekBar.min
            progress = 12
            progressTintList = ColorStateList.valueOf(p.primary)
            thumbTintList = ColorStateList.valueOf(p.primary)
            progressBackgroundTintList =
                ColorStateList.valueOf(p.surfaceHighest)
        }
        var syncing = false
        lengthInput.addTextChangedListener(watcher { text ->
            if (syncing) return@watcher
            val value = text.trim().toIntOrNull() ?: return@watcher
            if (value in 4..64) {
                syncing = true
                seek.progress = value - 4
                syncing = false
            }
        })
        seek.setOnSeekBarChangeListener(
            object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar?, progress: Int,
                                               fromUser: Boolean) {
                    if (!fromUser || syncing) return
                    syncing = true
                    val text = (progress + 4).toString()
                    lengthInput.setText(text)
                    lengthInput.setSelection(text.length)
                    syncing = false
                }
                override fun onStartTrackingTouch(bar: SeekBar?) {}
                override fun onStopTrackingTouch(bar: SeekBar?) {}
            })

        val customInput = textInput(p, "例如 abcXYZ019!@#", mono = true)
        val prefixInput = textInput(p, "可空", mono = true)
        val suffixInput = textInput(p, "可空", mono = true)
        val separatorInput = textInput(p, "例如 -", mono = true)
        val groupInput = numberInput(p, "0 = 不分组", "0")
        val batchInput = numberInput(p, "一次生成个数", "5")

        section(body, p, "长度与字符集")
        body.addView(card(p,
            pad(
                CfWidgets.fieldLabel(activity, p,
                    "长度（滑杆 4–64，输入框可到 256）"),
                LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    addView(seek, LinearLayout.LayoutParams(0,
                        ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                    addView(spacerW(12))
                    addView(lengthInput, LinearLayout.LayoutParams(
                        CfTheme.dp(activity, 88),
                        ViewGroup.LayoutParams.WRAP_CONTENT))
                },
                bottom = 8),
            CfTheme.divider(activity, p),
            switchRow(p, R.drawable.ic_code, 0, "大写字母",
                "A–Z", upper) { upper = it },
            CfTheme.divider(activity, p),
            switchRow(p, R.drawable.ic_code, 1, "小写字母",
                "a–z", lower) { lower = it },
            CfTheme.divider(activity, p),
            switchRow(p, R.drawable.ic_hash, 2, "数字",
                "0–9", digits) { digits = it },
            CfTheme.divider(activity, p),
            switchRow(p, R.drawable.ic_bolt, 3, "符号",
                "!@#\$%^&* 等标点符号", symbols) { symbols = it },
            CfTheme.divider(activity, p),
            switchRow(p, R.drawable.ic_search, 4, "排除易混淆字符",
                "去掉 0/O、1/l/I 等难以区分的字符",
                excludeAmbiguous) { excludeAmbiguous = it },
        ))

        section(body, p, "自定义与格式")
        body.addView(card(p,
            pad(
                field(p, "自定义字符集", customInput,
                    "与上方字符集合并；开启下方开关时只用它"),
                spacer(14),
                fieldPair(field(p, "前缀", prefixInput),
                    field(p, "后缀", suffixInput)),
                spacer(14),
                fieldPair(field(p, "分组分隔符", separatorInput),
                    field(p, "每组字符数", groupInput)),
                spacer(14),
                field(p, "批量数量", batchInput, "1–100，逐条可复制"),
                bottom = 8),
            CfTheme.divider(activity, p),
            switchRow(p, R.drawable.ic_key, 5, "仅使用自定义字符集",
                "忽略大写/小写/数字/符号开关",
                customOnly) { customOnly = it },
        ))

        val (errorFrame, error) = errorBlock(p)
        val entropyText = CfTheme.text(activity,
            "熵：— · 字符池：— · 强度：—", 13f,
            color = p.onSurfaceVariant).apply { tag = TAG_SENSITIVE }
        val results = resultsContainer()
        fillRows(p, results, emptyList(), "尚未生成")

        body.addView(buttonRow(
            CfWidgets.primaryButton(activity, p, "生成密码",
                iconRes = R.drawable.ic_refresh) {
                guard(p, error) {
                    val options = DevTools.PasswordOptions(
                        length = parseInt(lengthInput, "长度", 4, 256),
                        upper = upper,
                        lower = lower,
                        digits = digits,
                        symbols = symbols,
                        excludeAmbiguous = excludeAmbiguous,
                        customCharset = customInput.text.toString(),
                        customOnly = customOnly,
                        prefix = prefixInput.text.toString(),
                        suffix = suffixInput.text.toString(),
                        separator = separatorInput.text.toString(),
                        groupSize = parseInt(groupInput, "每组字符数",
                            0, 256),
                        batch = parseInt(batchInput, "批量数量", 1, 100),
                    )
                    val result = DevTools.generatePasswords(options)
                    lastResults = result.passwords
                    val bits = (result.entropyBits as? Number)
                        ?.toDouble() ?: 0.0
                    val strength = when {
                        bits < 40 -> "弱"
                        bits < 70 -> "中"
                        bits < 100 -> "强"
                        else -> "极强"
                    }
                    entropyText.text = "熵：${fmt(result.entropyBits)} bit" +
                        " · 字符池：${result.poolSize} · 强度：$strength"
                    fillRows(p, results,
                        result.passwords.map {
                            resultRow(p, "密码", it)
                        }, "未生成任何密码")
                }
            },
            secondaryButton(p, "复制全部",
                R.drawable.ic_content_copy) {
                copyValue("密码", lastResults.joinToString("\n"))
            },
        ))
        body.addView(errorFrame)

        section(body, p, "结果")
        body.addView(card(p,
            pad(entropyText, top = 14, bottom = 4),
            results))
    }

    // ------------------------------------------------------------------
    // UUID/随机数
    // ------------------------------------------------------------------

    private fun buildUuid(body: LinearLayout, p: CfTheme.Palette) {
        var mode = 0 // 0 UUID, 1 Hex, 2 Base64
        var urlSafe = false
        var lastResults: List<String> = emptyList()

        val countInput = numberInput(p, "生成个数", "5")
        val bytesInput = numberInput(p, "字节数", "16")

        section(body, p, "类型与数量")
        body.addView(card(p,
            pad(
                CfWidgets.segmented(activity, p, listOf(
                    Triple(0, R.drawable.ic_fingerprint_id, "UUID"),
                    Triple(1, R.drawable.ic_hash, "Hex"),
                    Triple(2, R.drawable.ic_code, "Base64"),
                ), selected = mode) { mode = it },
                spacer(14),
                fieldPair(field(p, "数量", countInput, "1–100"),
                    field(p, "字节数", bytesInput,
                        "仅 Hex/Base64，1–512")),
                bottom = 8),
            CfTheme.divider(activity, p),
            switchRow(p, R.drawable.ic_globe, 6, "URL-safe Base64",
                "用 -_ 代替 +/，仅 Base64 模式",
                urlSafe) { urlSafe = it },
        ))

        val (errorFrame, error) = errorBlock(p)
        val results = resultsContainer()
        fillRows(p, results, emptyList(), "尚未生成")

        body.addView(buttonRow(
            CfWidgets.primaryButton(activity, p, "生成",
                iconRes = R.drawable.ic_refresh) {
                guard(p, error) {
                    val count = parseInt(countInput, "数量", 1, 100)
                    val bytes = parseInt(bytesInput, "字节数", 1, 512)
                    lastResults = when (mode) {
                        0 -> DevTools.uuids(count)
                        1 -> List(count) { DevTools.randomHex(bytes) }
                        else -> List(count) {
                            DevTools.randomBase64(bytes, urlSafe)
                        }
                    }
                    fillRows(p, results,
                        lastResults.map { resultRow(p, "随机值", it) },
                        "未生成任何结果")
                }
            },
            secondaryButton(p, "复制全部",
                R.drawable.ic_content_copy) {
                copyValue("随机值", lastResults.joinToString("\n"))
            },
        ))
        body.addView(errorFrame)

        section(body, p, "结果")
        body.addView(card(p, results))
    }

    // ------------------------------------------------------------------
    // 哈希/HMAC
    // ------------------------------------------------------------------

    private fun buildHash(body: LinearLayout, p: CfTheme.Palette) {
        var algo = DevTools.HashAlgo.SHA256
        var hmac = false

        val input = textInput(p, "输入要计算哈希的文本",
            singleLine = false, minLines = 3, mono = true)
        val keyInput = textInput(p, "HMAC 密钥（按 UTF-8）",
            inputType = InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD or
                InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS,
            mono = true).apply {
            isEnabled = false
            alpha = 0.45f
        }

        section(body, p, "算法与输入")
        body.addView(card(p,
            pad(
                CfWidgets.segmented(activity, p, listOf(
                    Triple(0, R.drawable.ic_hash, "SHA-1"),
                    Triple(1, R.drawable.ic_hash, "SHA-256"),
                    Triple(2, R.drawable.ic_hash, "SHA-384"),
                    Triple(3, R.drawable.ic_hash, "SHA-512"),
                ), selected = algo.ordinal) { value ->
                    algo = DevTools.HashAlgo.entries[value]
                },
                spacer(14),
                field(p, "输入文本", input, "按 UTF-8 编码；可为空文本"),
                spacer(14),
                field(p, "HMAC 密钥", keyInput,
                    "仅开启下方 HMAC 开关时使用"),
                bottom = 8),
            CfTheme.divider(activity, p),
            switchRow(p, R.drawable.ic_key, 4, "HMAC",
                "用密钥计算消息认证码，而非裸哈希", hmac) { value ->
                hmac = value
                keyInput.isEnabled = value
                keyInput.alpha = if (value) 1f else 0.45f
            },
        ))

        val (errorFrame, error) = errorBlock(p)
        val (hexCard, hexOut) = outputCard(p, "Hex 输出")
        val (b64Card, b64Out) = outputCard(p, "Base64 输出")

        body.addView(buttonRow(
            CfWidgets.primaryButton(activity, p, "计算",
                iconRes = R.drawable.ic_hash) {
                val text = input.text.toString()
                val key = keyInput.text.toString()
                val useHmac = hmac
                val selectedAlgo = algo
                if (useHmac && key.isEmpty()) {
                    showErr(p, error,
                        IllegalArgumentException("HMAC 密钥不能为空"))
                    return@primaryButton
                }
                runAsync(p, error, compute = {
                    val data = text.toByteArray(Charsets.UTF_8)
                    val digest = if (useHmac) {
                        DevTools.hmac(selectedAlgo,
                            key.toByteArray(Charsets.UTF_8), data)
                    } else {
                        DevTools.hash(selectedAlgo, data)
                    }
                    DevTools.hexEncode(digest, false) to
                        DevTools.base64Encode(digest, false, true)
                }) { (hex, b64) ->
                    hexOut.text = hex
                    b64Out.text = b64
                }
            },
        ))
        body.addView(errorFrame)

        section(body, p, "输出")
        body.addView(hexCard)
        body.addView(spacer(12))
        body.addView(b64Card)
    }

    // ------------------------------------------------------------------
    // Base64/URL/Hex
    // ------------------------------------------------------------------

    private fun buildCodec(body: LinearLayout, p: CfTheme.Palette) {
        var mode = 0 // 0 Base64, 1 URL, 2 Hex
        var urlSafe = false
        var padding = true
        var upperHex = false
        var component = true

        val input = textInput(p, "输入要编码或解码的文本",
            singleLine = false, minLines = 3, mono = true)

        section(body, p, "模式与选项")
        body.addView(card(p,
            pad(
                CfWidgets.segmented(activity, p, listOf(
                    Triple(0, R.drawable.ic_code, "Base64"),
                    Triple(1, R.drawable.ic_globe, "URL"),
                    Triple(2, R.drawable.ic_hash, "Hex"),
                ), selected = mode) { mode = it },
                spacer(14),
                field(p, "输入", input, "文本按 UTF-8 编码"),
                bottom = 8),
            CfTheme.divider(activity, p),
            switchRow(p, R.drawable.ic_globe, 6, "URL-safe Base64",
                "用 -_ 代替 +/，仅 Base64 模式",
                urlSafe) { urlSafe = it },
            CfTheme.divider(activity, p),
            switchRow(p, R.drawable.ic_code, 1, "Base64 填充",
                "保留末尾 = 填充，仅 Base64 编码",
                padding) { padding = it },
            CfTheme.divider(activity, p),
            switchRow(p, R.drawable.ic_hash, 2, "Hex 大写",
                "A–F 大写输出，仅 Hex 编码",
                upperHex) { upperHex = it },
            CfTheme.divider(activity, p),
            switchRow(p, R.drawable.ic_swap_horiz, 3, "URL 组件编码",
                "连 / ? & = 一并编码，仅 URL 编码",
                component) { component = it },
        ))

        val (errorFrame, error) = errorBlock(p)
        val (outCard, out) = outputCard(p, "输出")

        fun convert(encode: Boolean) {
            guard(p, error) {
                val text = input.text.toString()
                out.text = when (mode) {
                    0 -> if (encode) {
                        DevTools.base64Encode(
                            text.toByteArray(Charsets.UTF_8),
                            urlSafe, padding)
                    } else {
                        String(DevTools.base64Decode(text.trim(), urlSafe),
                            Charsets.UTF_8)
                    }
                    1 -> if (encode) {
                        DevTools.urlEncode(text, component)
                    } else {
                        DevTools.urlDecode(text)
                    }
                    else -> if (encode) {
                        DevTools.hexEncode(
                            text.toByteArray(Charsets.UTF_8), upperHex)
                    } else {
                        String(DevTools.hexDecode(text.trim()),
                            Charsets.UTF_8)
                    }
                }
            }
        }

        body.addView(buttonRow(
            CfWidgets.primaryButton(activity, p, "编码") { convert(true) },
            secondaryButton(p, "解码") { convert(false) },
            secondaryButton(p, "交换", R.drawable.ic_swap_horiz) {
                val oldInput = input.text.toString()
                input.setText(out.text.toString())
                input.setSelection(input.text.length)
                out.text = oldInput
            },
        ))
        body.addView(errorFrame)

        section(body, p, "输出")
        body.addView(outCard)
    }

    // ------------------------------------------------------------------
    // JWT 解码
    // ------------------------------------------------------------------

    private fun buildJwt(body: LinearLayout, p: CfTheme.Palette) {
        val input = textInput(p, "粘贴 JWT（header.payload.signature）",
            singleLine = false, minLines = 3, mono = true)

        // Prominent, non-dismissible warning: decode-only, never trust.
        body.addView(spacer(16))
        body.addView(gutterFrame(LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(CfTheme.chip(activity, p, "不验证签名 · 仅解码",
                p.warningContainer, p.onWarningContainer,
                iconRes = R.drawable.ic_warning))
            addView(CfTheme.text(activity,
                "以下内容未经签名校验，任何人都可以伪造；" +
                    "不要据此信任令牌中的身份或权限声明。",
                13f, color = p.onWarningContainer).apply {
                setPadding(0, CfTheme.dp(activity, 8), 0, 0)
            })
        }))

        section(body, p, "令牌")
        body.addView(card(p, pad(field(p, "JWT", input))))

        val (errorFrame, error) = errorBlock(p)
        val status = CfTheme.text(activity, "", 14f, semibold = true,
            color = p.onSurface).apply {
            tag = TAG_SENSITIVE
            visibility = View.GONE
        }
        val meta = resultsContainer()
        fillRows(p, meta, emptyList(), "尚未解码")
        val (headerCard, headerOut) = outputCard(p, "Header JSON")
        val (payloadCard, payloadOut) = outputCard(p, "Payload JSON")

        fun jwtTime(sec: Long?): String =
            sec?.let {
                DevTools.formatTimestamp(it * 1000,
                    TimeZone.getDefault()) + "（本地）"
            } ?: "—（未提供）"

        body.addView(buttonRow(
            CfWidgets.primaryButton(activity, p, "解码",
                iconRes = R.drawable.ic_token) {
                guard(p, error) {
                    val token = input.text.toString().trim()
                    if (token.isEmpty()) {
                        throw IllegalArgumentException("请输入 JWT")
                    }
                    val result = DevTools.decodeJwt(token)
                    headerOut.text = result.headerJson
                    payloadOut.text = result.payloadJson
                    val nowSec = System.currentTimeMillis() / 1000
                    val exp = result.expiresAtSec
                    val nbf = result.notBeforeSec
                    val (statusText, statusColor) = when {
                        exp != null && nowSec >= exp ->
                            "已过期（exp 已到）" to p.error
                        nbf != null && nowSec < nbf ->
                            "尚未生效（nbf 未到）" to p.error
                        exp != null ->
                            "未过期（仅时间判断，签名未验证）" to
                                p.onSuccessContainer
                        else ->
                            "无 exp，无法判断是否过期（签名未验证）" to
                                p.onSurfaceVariant
                    }
                    status.text = statusText
                    status.setTextColor(statusColor)
                    status.visibility = View.VISIBLE
                    fillRows(p, meta, listOf(
                        kvRow(p, "算法 alg",
                            result.algorithm?.takeIf { it.isNotEmpty() }
                                ?: "—（未提供）"),
                        kvRow(p, "类型 typ",
                            result.type?.takeIf { it.isNotEmpty() }
                                ?: "—（未提供）"),
                        kvRow(p, "签名段",
                            if (result.signaturePresent) {
                                "有（未验证）"
                            } else {
                                "无"
                            }),
                        kvRow(p, "过期 exp", jwtTime(exp)),
                        kvRow(p, "签发 iat", jwtTime(result.issuedAtSec)),
                        kvRow(p, "生效 nbf", jwtTime(nbf)),
                    ), "尚未解码")
                }
            },
        ))
        body.addView(errorFrame)

        section(body, p, "声明摘要")
        body.addView(gutterFrame(status).apply {
            setPadding(CfTheme.dp(activity, CfTheme.GUTTER), 0,
                CfTheme.dp(activity, CfTheme.GUTTER),
                CfTheme.dp(activity, 8))
        })
        body.addView(card(p, meta))
        body.addView(spacer(12))
        body.addView(headerCard)
        body.addView(spacer(12))
        body.addView(payloadCard)
    }

    // ------------------------------------------------------------------
    // 时间戳
    // ------------------------------------------------------------------

    private fun buildTime(body: LinearLayout, p: CfTheme.Palette) {
        val localTz = TimeZone.getDefault()
        val utcTz = TimeZone.getTimeZone("UTC")

        fun secondsText(millis: Long): String =
            if (millis % 1000L == 0L) {
                (millis / 1000).toString()
            } else {
                String.format(Locale.US, "%.3f", millis / 1000.0)
            }

        fun timeRows(millis: Long): List<View> = listOf(
            kvRow(p, "本地时间（${localTz.id}）",
                DevTools.formatTimestamp(millis, localTz)),
            kvRow(p, "UTC 时间",
                DevTools.formatTimestamp(millis, utcTz)),
            kvRow(p, "秒级时间戳", secondsText(millis)),
            kvRow(p, "毫秒级时间戳", millis.toString()),
        )

        // Timestamp -> date time
        val tsInput = textInput(p, "例如 1767225600 或 1767225600000",
            mono = true)
        section(body, p, "时间戳转日期")
        body.addView(card(p, pad(field(p, "时间戳（秒或毫秒）", tsInput,
            "本地时区：${localTz.id}"))))
        val (tsErrorFrame, tsError) = errorBlock(p)
        val tsResults = resultsContainer()
        fillRows(p, tsResults, emptyList(), "尚未转换")

        fun convertTimestamp() {
            guard(p, tsError) {
                val raw = tsInput.text.toString().trim()
                if (raw.isEmpty()) {
                    throw IllegalArgumentException("请输入时间戳")
                }
                val millis = DevTools.parseTimestampMillis(raw)
                fillRows(p, tsResults, timeRows(millis), "尚未转换")
            }
        }

        body.addView(buttonRow(
            CfWidgets.primaryButton(activity, p, "转换") {
                convertTimestamp()
            },
            secondaryButton(p, "填入当前时间",
                R.drawable.ic_schedule) {
                tsInput.setText(System.currentTimeMillis().toString())
                tsInput.setSelection(tsInput.text.length)
                convertTimestamp()
            },
        ))
        body.addView(tsErrorFrame)
        body.addView(spacer(12))
        body.addView(card(p, tsResults))

        // Date time -> timestamp
        val dtInput = textInput(p, "例如 2027-01-02 15:52:21",
            mono = true)
        section(body, p, "日期转时间戳")
        body.addView(card(p, pad(field(p, "日期时间（本地时区）", dtInput,
            "按本地时区 ${localTz.id} 解析"))))
        val (dtErrorFrame, dtError) = errorBlock(p)
        val dtResults = resultsContainer()
        fillRows(p, dtResults, emptyList(), "尚未转换")

        body.addView(buttonRow(
            CfWidgets.primaryButton(activity, p, "转换") {
                guard(p, dtError) {
                    val raw = dtInput.text.toString().trim()
                    if (raw.isEmpty()) {
                        throw IllegalArgumentException("请输入日期时间")
                    }
                    val millis =
                        DevTools.parseDateTimeToMillis(raw, localTz)
                    fillRows(p, dtResults, timeRows(millis), "尚未转换")
                }
            },
            secondaryButton(p, "填入当前时间",
                R.drawable.ic_schedule) {
                dtInput.setText(DevTools.formatTimestamp(
                    System.currentTimeMillis(), localTz))
                dtInput.setSelection(dtInput.text.length)
            },
        ))
        body.addView(dtErrorFrame)
        body.addView(spacer(12))
        body.addView(card(p, dtResults))
    }

    // ------------------------------------------------------------------
    // JSON 格式化
    // ------------------------------------------------------------------

    private fun buildJson(body: LinearLayout, p: CfTheme.Palette) {
        var indent = 2
        val input = textInput(p, "粘贴 JSON 文本",
            singleLine = false, minLines = 5, mono = true)

        section(body, p, "输入与缩进")
        body.addView(card(p, pad(
            CfWidgets.segmented(activity, p, listOf(
                Triple(2, R.drawable.ic_code, "2 空格"),
                Triple(4, R.drawable.ic_code, "4 空格"),
            ), selected = indent) { indent = it },
            spacer(14),
            field(p, "JSON", input),
        )))

        val (errorFrame, error) = errorBlock(p)
        val (outCard, out) = outputCard(p, "输出")

        fun runJson(action: (String) -> String, validateOnly: Boolean) {
            val text = input.text.toString()
            if (text.isBlank()) {
                showErr(p, error,
                    IllegalArgumentException("请输入 JSON"))
                return
            }
            runAsync(p, error, compute = { action(text) }) { result ->
                if (validateOnly) {
                    error.setTextColor(p.onSuccessContainer)
                    CfWidgets.showError(error, "JSON 有效")
                } else {
                    out.text = result
                }
            }
        }

        body.addView(buttonRow(
            CfWidgets.primaryButton(activity, p, "格式化") {
                val useIndent = indent
                runJson({ DevTools.jsonFormat(it, useIndent) },
                    validateOnly = false)
            },
            secondaryButton(p, "压缩") {
                runJson({ DevTools.jsonMinify(it) }, validateOnly = false)
            },
            secondaryButton(p, "校验") {
                val useIndent = indent
                runJson({ DevTools.jsonFormat(it, useIndent) },
                    validateOnly = true)
            },
        ))
        body.addView(errorFrame)

        section(body, p, "输出")
        body.addView(outCard)
        body.addView(gutterFrame(
            CfWidgets.textButton(activity, p, "输出回填到输入") {
                if (out.text.isNotEmpty()) {
                    input.setText(out.text.toString())
                    input.setSelection(input.text.length)
                } else {
                    CfSnack.show(activity, palette, "暂无输出可回填")
                }
            }).apply {
            setPadding(CfTheme.dp(activity, CfTheme.GUTTER),
                CfTheme.dp(activity, 4),
                CfTheme.dp(activity, CfTheme.GUTTER), 0)
        })
    }

    // ------------------------------------------------------------------
    // 正则测试
    // ------------------------------------------------------------------

    private fun buildRegex(body: LinearLayout, p: CfTheme.Palette) {
        var ignoreCase = false
        var multiline = false
        var dotAll = false

        val patternInput = textInput(p, "例如 (\\d{4})-(\\d{2})-(\\d{2})",
            mono = true)
        val textInputView = textInput(p, "输入要测试的文本",
            singleLine = false, minLines = 4, mono = true)

        section(body, p, "表达式与文本")
        body.addView(card(p,
            pad(
                field(p, "正则表达式", patternInput),
                spacer(14),
                field(p, "测试文本", textInputView),
                bottom = 8),
            CfTheme.divider(activity, p),
            switchRow(p, R.drawable.ic_search, 7, "忽略大小写 i",
                "IGNORE_CASE", ignoreCase) { ignoreCase = it },
            CfTheme.divider(activity, p),
            switchRow(p, R.drawable.ic_code, 6, "多行模式 m",
                "^ 与 $ 匹配每行首尾", multiline) { multiline = it },
            CfTheme.divider(activity, p),
            switchRow(p, R.drawable.ic_bolt, 3, "dotAll s",
                ". 同时匹配换行符", dotAll) { dotAll = it },
        ))

        val (errorFrame, error) = errorBlock(p)
        val countText = CfTheme.text(activity, "共 0 处匹配", 13f,
            semibold = true, color = p.onSurfaceVariant).apply {
            tag = TAG_SENSITIVE
        }
        val results = resultsContainer()
        fillRows(p, results, emptyList(), "尚未测试")

        body.addView(buttonRow(
            CfWidgets.primaryButton(activity, p, "测试",
                iconRes = R.drawable.ic_search) {
                val pattern = patternInput.text.toString()
                val text = textInputView.text.toString()
                if (pattern.isEmpty()) {
                    showErr(p, error,
                        IllegalArgumentException("请输入正则表达式"))
                    return@primaryButton
                }
                val i = ignoreCase
                val m = multiline
                val s = dotAll
                runAsync(p, error, compute = {
                    DevTools.regexTest(pattern, text, i, m, s)
                }) { matches ->
                    countText.text = if (matches.size >
                        MAX_RENDERED_MATCHES) {
                        "共 ${matches.size} 处匹配" +
                            "（仅显示前 $MAX_RENDERED_MATCHES 处）"
                    } else {
                        "共 ${matches.size} 处匹配"
                    }
                    fillRows(p, results,
                        matches.take(MAX_RENDERED_MATCHES).map { match ->
                            LinearLayout(activity).apply {
                                orientation = LinearLayout.VERTICAL
                                setPadding(CfTheme.dp(activity, 16),
                                    CfTheme.dp(activity, 10),
                                    CfTheme.dp(activity, 8),
                                    CfTheme.dp(activity, 10))
                                addView(LinearLayout(activity).apply {
                                    orientation = LinearLayout.HORIZONTAL
                                    gravity = Gravity.CENTER_VERTICAL
                                    addView(mono(p, match.value),
                                        LinearLayout.LayoutParams(0,
                                            ViewGroup.LayoutParams
                                                .WRAP_CONTENT, 1f))
                                    addView(copyButton(p, "匹配文本") {
                                        match.value
                                    })
                                })
                                val groupsText = if (match.groups
                                        .isEmpty()) {
                                    "无捕获组"
                                } else {
                                    match.groups.mapIndexed { index, g ->
                                        "组${index + 1}：" +
                                            (g ?: "∅（未参与）")
                                    }.joinToString(" · ")
                                }
                                addView(mono(p,
                                    "区间 [${match.start}, ${match.end})" +
                                        " · $groupsText", 12f).apply {
                                    setTextColor(p.onSurfaceVariant)
                                })
                            }
                        }, "无匹配")
                }
            },
        ))
        body.addView(errorFrame)

        section(body, p, "匹配结果")
        body.addView(gutterFrame(countText).apply {
            setPadding(CfTheme.dp(activity, CfTheme.GUTTER), 0,
                CfTheme.dp(activity, CfTheme.GUTTER),
                CfTheme.dp(activity, 8))
        })
        body.addView(card(p, results))
    }

    // ------------------------------------------------------------------
    // 颜色转换
    // ------------------------------------------------------------------

    private fun buildColor(body: LinearLayout, p: CfTheme.Palette) {
        val input = textInput(p, "#4B67B4 / rgb(75,103,180) / hsl(...)",
            initial = "#4B67B4", mono = true)

        section(body, p, "颜色输入")
        body.addView(card(p, pad(field(p, "颜色值", input,
            "支持 HEX、RGB、HSL、HSV 等常见写法"))))

        val (errorFrame, error) = errorBlock(p)

        val swatch = View(activity).apply {
            background = CfTheme.rounded(p.surfaceContainer,
                CfTheme.RADIUS_MD, activity, p.hairline)
            layoutParams = LinearLayout.LayoutParams(
                CfTheme.dp(activity, 72), CfTheme.dp(activity, 72))
        }
        val swatchHex = mono(p, "—", 16f)
        val swatchRgb = CfTheme.text(activity, "尚未转换", 13f,
            color = p.onSurfaceVariant).apply { tag = TAG_SENSITIVE }
        val values = resultsContainer()
        fillRows(p, values, emptyList(), "尚未转换")
        val contrast = resultsContainer()
        fillRows(p, contrast, emptyList(), "尚未转换")

        fun contrastRow(label: String, ratio: Any?): LinearLayout {
            val value = (ratio as? Number)?.toDouble() ?: 0.0
            val aaPass = value >= 4.5
            return LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(CfTheme.dp(activity, 16),
                    CfTheme.dp(activity, 12),
                    CfTheme.dp(activity, 16), CfTheme.dp(activity, 12))
                addView(LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    addView(CfTheme.text(activity, label, 14f,
                        color = p.onSurface))
                    addView(mono(p, "${fmt(ratio, 2)} : 1", 12f).apply {
                        setTextColor(p.onSurfaceVariant)
                    })
                }, LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                addView(CfTheme.chip(activity, p,
                    if (aaPass) "AA 通过" else "AA 未通过",
                    if (aaPass) p.successContainer
                    else p.warningContainer,
                    if (aaPass) p.onSuccessContainer
                    else p.onWarningContainer,
                    iconRes = if (aaPass) R.drawable.ic_check
                    else R.drawable.ic_warning))
            }
        }

        fun convert() {
            guard(p, error) {
                val raw = input.text.toString().trim()
                if (raw.isEmpty()) {
                    throw IllegalArgumentException("请输入颜色值")
                }
                val result = DevTools.parseColor(raw)
                swatch.background = CfTheme.rounded(
                    Color.argb(result.a, result.r, result.g, result.b),
                    CfTheme.RADIUS_MD, activity, p.hairline)
                swatchHex.text = result.hex
                swatchRgb.text = result.rgbText +
                    if (result.a < 255) " · Alpha ${result.a}" else ""
                val rows = mutableListOf(
                    kvRow(p, "HEX", result.hex),
                    kvRow(p, "RGB", result.rgbText),
                    kvRow(p, "HSL", result.hslText),
                    kvRow(p, "HSV", result.hsvText),
                )
                if (result.a < 255) {
                    rows.add(kvRow(p, "Alpha", result.a.toString()))
                }
                fillRows(p, values, rows, "尚未转换")
                fillRows(p, contrast, listOf(
                    contrastRow("与黑色文字对比度",
                        result.contrastBlack),
                    contrastRow("与白色文字对比度",
                        result.contrastWhite),
                ), "尚未转换")
            }
        }

        body.addView(buttonRow(
            CfWidgets.primaryButton(activity, p, "转换",
                iconRes = R.drawable.ic_brightness) { convert() },
        ))
        body.addView(errorFrame)

        section(body, p, "预览")
        body.addView(card(p, pad(LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(swatch)
            addView(spacerW(16))
            addView(LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                addView(swatchHex)
                addView(swatchRgb)
            })
        })))

        section(body, p, "各格式（逐行可复制）")
        body.addView(card(p, values))

        section(body, p, "对比度（AA 正文需 ≥ 4.5 : 1）")
        body.addView(card(p, contrast))

        // Show the prefilled example immediately so the swatch and
        // contrast chips are meaningful on first open.
        convert()
    }

    // ------------------------------------------------------------------
    // CIDR 子网
    // ------------------------------------------------------------------

    private fun buildCidr(body: LinearLayout, p: CfTheme.Palette) {
        val input = textInput(p, "例如 192.168.1.0/24 或 2001:db8::/32",
            mono = true)

        section(body, p, "网段输入")
        body.addView(card(p, pad(field(p, "CIDR", input,
            "IPv4 或 IPv6 地址加前缀长度"))))

        val (errorFrame, error) = errorBlock(p)
        val results = resultsContainer()
        fillRows(p, results, emptyList(), "尚未计算")

        body.addView(buttonRow(
            CfWidgets.primaryButton(activity, p, "计算",
                iconRes = R.drawable.ic_globe) {
                guard(p, error) {
                    val raw = input.text.toString().trim()
                    if (raw.isEmpty()) {
                        throw IllegalArgumentException("请输入 CIDR 网段")
                    }
                    val result = DevTools.cidr(raw)
                    val versionText = when (result.version.toString()) {
                        "4" -> "IPv4"
                        "6" -> "IPv6"
                        else -> result.version.toString()
                    }
                    val prefixText = result.prefix.toString().let {
                        if (it.startsWith("/")) it else "/$it"
                    }
                    fillRows(p, results, listOf(
                        kvRow(p, "协议版本", versionText),
                        kvRow(p, "网络地址 network", result.network),
                        kvRow(p, "末地址 lastAddress",
                            result.lastAddress),
                        kvRow(p, "首个主机 firstHost", result.firstHost),
                        kvRow(p, "末个主机 lastHost", result.lastHost),
                        kvRow(p, "前缀长度 prefix", prefixText),
                        kvRow(p, "地址总数 totalAddresses",
                            result.totalAddresses.toString()),
                        kvRow(p, "可用主机 usableHosts",
                            result.usableHosts.toString()),
                        kvRow(p, "子网掩码 netmask",
                            result.netmask ?: "—（IPv6 无子网掩码）"),
                    ), "尚未计算")
                }
            },
        ))
        body.addView(errorFrame)

        section(body, p, "计算结果（逐行可复制）")
        body.addView(card(p, results))
    }
}
