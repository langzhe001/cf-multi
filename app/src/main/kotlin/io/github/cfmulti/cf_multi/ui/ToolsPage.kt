package io.github.cfmulti.cf_multi.ui

import android.app.Activity
import android.content.res.ColorStateList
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

/**
 * Developer tools page: two purely local utilities (password/token
 * generation and UUID / random generation) in the existing dsh
 * geometry. All computation goes through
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
        wipeTree(this)
        openToolId = null
        super.onDetachedFromWindow()
    }

    /**
     * Rebuild with the current palette. The open tool stays open but
     * its inputs/outputs are NOT carried over — a theme switch must
     * never resurrect a secret into a new view tree.
     */
    fun refresh(preserveScroll: Boolean = true) {
        // List<->detail is navigation (preserveScroll=false from
        // openTool/clearSecrets); theme/external refresh keeps place.
        val savedScrollY =
            if (preserveScroll) ScrollPreserve.capture(this) else 0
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
        ScrollPreserve.restoreIn(this, savedScrollY)
    }

    /** Wipe every input/output and return to the tool list. */
    fun clearSecrets() {
        wipeTree(this)
        openToolId = null
        refresh(preserveScroll = false)
    }

    /** Detail -> list consumes the press; on the list, not handled. */
    fun handleBack(): Boolean {
        if (openToolId == null) return false
        clearSecrets()
        return true
    }

    private fun openTool(id: String) {
        wipeTree(this)
        openToolId = id
        refresh(preserveScroll = false)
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
                          mono: Boolean = false): EditText =
        CfWidgets.input(activity, p, hint, initial = initial,
            inputType = inputType, singleLine = true).apply {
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
    private fun mono(p: CfTheme.Palette, value: String = ""): TextView =
        CfTheme.text(activity, value, 13f, color = p.onSurface).apply {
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
    private fun fmt(value: Any?): String {
        val d = (value as? Number)?.toDouble() ?: return value.toString()
        return String.format(Locale.US, "%.1f", d)
    }

    companion object {
        private const val TAG_SENSITIVE = "tool-sensitive"
        private const val TAG_RESULTS = "tool-results"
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
            max = 256 // slider 0..256; input may go to 512 (slider pins at 256)
            progress = 16
            progressTintList = ColorStateList.valueOf(p.primary)
            thumbTintList = ColorStateList.valueOf(p.primary)
            progressBackgroundTintList =
                ColorStateList.valueOf(p.surfaceHighest)
        }
        var syncing = false
        lengthInput.addTextChangedListener(watcher { text ->
            if (syncing) return@watcher
            val value = text.trim().toIntOrNull() ?: return@watcher
            if (value in 0..512) {
                // Above the slider range the thumb pins at 256 while the
                // input keeps showing the actual length.
                syncing = true
                seek.progress = minOf(value, 256)
                syncing = false
            }
        })
        seek.setOnSeekBarChangeListener(
            object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar?, progress: Int,
                                               fromUser: Boolean) {
                    if (!fromUser || syncing) return
                    syncing = true
                    val text = progress.toString()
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
                    "长度（滑杆 0–256，输入框可到 512）"),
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
                        length = parseInt(lengthInput, "长度", 0, 512),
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
                            0, 64),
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
                        " · 字符池：${result.poolSize} · 强度：$strength" +
                        "（仅核心，前后缀/分隔符不计）"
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
}
