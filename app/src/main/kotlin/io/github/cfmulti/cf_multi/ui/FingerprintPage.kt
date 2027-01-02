package io.github.cfmulti.cf_multi.ui

import android.app.Activity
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
import android.widget.TextView
import io.github.cfmulti.cf_multi.R
import io.github.cfmulti.cf_multi.core.FingerprintConfig
import io.github.cfmulti.cf_multi.core.FingerprintPresets
import io.github.cfmulti.cf_multi.core.FingerprintSeed
import io.github.cfmulti.cf_multi.core.FingerprintSeverity
import io.github.cfmulti.cf_multi.core.FingerprintStore
import io.github.cfmulti.cf_multi.core.FingerprintValidator
import io.github.cfmulti.cf_multi.core.formatFingerprintNumber
import io.github.cfmulti.cf_multi.web.FingerprintScript

/**
 * Persistence seam for [FingerprintPage] (same gateway pattern as
 * [SettingsGateway]): the page never touches the encrypted store
 * directly, so it stays pumpable in Robolectric with an in-memory
 * fake. Implementations throw on failure; [save] returns the config
 * as actually stored (seed filled).
 */
interface FingerprintGateway {
    fun load(accountId: String): FingerprintConfig
    fun save(accountId: String, config: FingerprintConfig): FingerprintConfig
}

/**
 * Per-account fingerprint configuration page (plan item 7).
 *
 * Every field is visible and editable, grouped: 状态 / 预设 / 身份 /
 * 屏幕 / 硬件 / WebGL / 噪声 / 校验结果 / 注入摘要 / 诚实边界.
 * Default OFF = zero injection. Saving a changed config fires
 * [onDirty] with the account id so the coordinator can mark that
 * account's resident WebView for rebuild (pool dirty, plan item 1);
 * the page itself never touches WebViews.
 *
 * Draft model: text fields are collected on every action; switches
 * update the draft in place; preset/random/restore rebuild the page
 * from the new draft. Nothing is persisted until 保存 (恢复默认 is
 * the one immediate-save action, behind a confirm dialog).
 * Validation previews against a copy with enabled=true so findings
 * show before the user flips the switch; ERROR findings block saving
 * an enabled config, WARNING findings never block.
 */
class FingerprintPage(
    private val activity: Activity,
    private val accountId: String,
    private val accountName: String,
    private val gateway: FingerprintGateway,
    private val paletteProvider: () -> CfTheme.Palette,
    private val onBack: () -> Unit = {},
    /** Saved config changed: mark this account's tab dirty/rebuild. */
    private val onDirty: (accountId: String) -> Unit = {},
) : FrameLayout(activity) {

    /** Convenience wiring straight onto the encrypted store. */
    constructor(
        activity: Activity,
        accountId: String,
        accountName: String,
        store: FingerprintStore,
        paletteProvider: () -> CfTheme.Palette,
        onBack: () -> Unit = {},
        onDirty: (accountId: String) -> Unit = {},
    ) : this(
        activity, accountId, accountName,
        object : FingerprintGateway {
            override fun load(accountId: String): FingerprintConfig =
                store.configFor(accountId)

            override fun save(
                accountId: String,
                config: FingerprintConfig,
            ): FingerprintConfig = store.save(accountId, config)
        },
        paletteProvider, onBack, onDirty,
    )

    private val palette: CfTheme.Palette get() = paletteProvider()

    private var loadError: String? = null
    private var draft: FingerprintConfig = try {
        gateway.load(accountId)
    } catch (e: Exception) {
        loadError = e.message ?: e.javaClass.simpleName
        FingerprintConfig(seed = FingerprintSeed.derive(accountId))
    }

    private val fields = mutableMapOf<String, EditText>()
    private var validationView: TextView? = null
    private var summaryView: TextView? = null

    init {
        refresh()
    }

    fun refresh() {
        // Fold/scroll: rebuild creates a fresh ScrollView at 0;
        // carry the old position over, restored pre-draw.
        val savedScrollY = ScrollPreserve.capture(this)
        removeAllViews()
        fields.clear()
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

        val body = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, 0, CfTheme.dp(activity, CfTheme.BOTTOM_BAR_CLEARANCE_DP))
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

        // 状态
        body.addView(CfTheme.sectionTitle(activity, p, "状态"))
        body.addView(
            group(
                listOf(
                    switchRow(
                        p, R.drawable.ic_visibility_off, tint = 0,
                        title = "启用指纹配置",
                        subtitle = "关闭时不注入任何脚本，行为与未配置时一致",
                        checked = draft.enabled,
                        tag = TAG_ENABLED,
                    ) { checked ->
                        draft = collectDraft().first.copy(enabled = checked)
                        updateValidationAndSummary()
                    },
                    noteBlock(
                        p,
                        if (draft.seed.isBlank()) {
                            "种子将在保存时按账号派生并固定，重启不变。"
                        } else {
                            "种子 ${draft.seed.take(8)}… 已固定，重启/重装同账号" +
                                "一致；只有「随机生成一套」才会换种子。"
                        },
                    ),
                ),
            ),
        )
        loadError?.let { message ->
            body.addView(
                CfTheme.text(
                    activity, "读取已保存配置失败：$message（当前显示默认值，未覆盖原数据）",
                    13f, color = p.error,
                ).apply {
                    setPadding(
                        CfTheme.dp(activity, CfTheme.GUTTER),
                        CfTheme.dp(activity, 8),
                        CfTheme.dp(activity, CfTheme.GUTTER), 0,
                    )
                },
            )
        }

        // 预设
        body.addView(CfTheme.sectionTitle(activity, p, "真机预设"))
        val presetRows = mutableListOf<View>()
        FingerprintPresets.ALL.forEachIndexed { index, preset ->
            presetRows += CfWidgets.row(
                activity, p, R.drawable.ic_devices, tint = index,
                title = preset.label,
                subtitle = "${preset.screenWidth}×${preset.screenHeight}" +
                    " · DPR ${formatFingerprintNumber(preset.devicePixelRatio)}" +
                    " · ${preset.hardwareConcurrency} 核" +
                    " · 内存 ${formatFingerprintNumber(preset.deviceMemory)}GB",
                trailing = if (draft.presetId == preset.id) {
                    CfWidgets.icon(activity, R.drawable.ic_check, p.primary, 20)
                } else {
                    null
                },
            ) {
                val current = collectDraft().first
                draft = preset.toConfig(
                    seed = current.seed.ifBlank {
                        FingerprintSeed.derive(accountId)
                    },
                    language = current.language,
                    languages = current.languages,
                    timezone = current.timezone,
                )
                refresh()
            }.apply { tag = "fp-preset-${preset.id}" }
        }
        presetRows += CfWidgets.row(
            activity, p, R.drawable.ic_refresh, tint = 3,
            title = "随机生成一套",
            subtitle = "从真机预设中抽取并换新种子，保存后固定不变",
        ) {
            draft = FingerprintPresets.randomConfig(FingerprintSeed.random())
            refresh()
            CfSnack.show(activity, palette, "已随机生成一套，保存后固定不变")
        }.apply { tag = TAG_RANDOM }
        body.addView(group(presetRows))

        // 身份
        body.addView(CfTheme.sectionTitle(activity, p, "身份"))
        body.addView(
            group(
                listOf(
                    fieldBlock(
                        p, "User-Agent（原生请求头）", "userAgent",
                        draft.userAgent, "Mozilla/5.0 (Linux; Android …)",
                        singleLine = false,
                    ),
                    fieldBlock(
                        p, "语言 language", "language",
                        draft.language, "zh-CN",
                    ),
                    fieldBlock(
                        p, "语言列表 languages（逗号分隔）", "languages",
                        draft.languages.joinToString(", "), "zh-CN, zh, en",
                    ),
                    fieldBlock(
                        p, "时区 timezone", "timezone",
                        draft.timezone, "Asia/Shanghai",
                    ),
                    fieldBlock(
                        p, "平台 platform", "platform",
                        draft.platform, "Linux armv8l",
                    ),
                ),
            ),
        )

        // 屏幕
        body.addView(CfTheme.sectionTitle(activity, p, "屏幕（报告值）"))
        body.addView(
            group(
                listOf(
                    fieldBlock(
                        p, "屏幕宽（CSS px，留空不覆盖）", "screenWidth",
                        intText(draft.screenWidth), "412",
                        inputType = InputType.TYPE_CLASS_NUMBER,
                    ),
                    fieldBlock(
                        p, "屏幕高（CSS px，留空不覆盖）", "screenHeight",
                        intText(draft.screenHeight), "915",
                        inputType = InputType.TYPE_CLASS_NUMBER,
                    ),
                    fieldBlock(
                        p, "devicePixelRatio（留空不覆盖）", "devicePixelRatio",
                        doubleText(draft.devicePixelRatio), "2.625",
                        inputType = InputType.TYPE_CLASS_NUMBER or
                            InputType.TYPE_NUMBER_FLAG_DECIMAL,
                    ),
                ),
            ),
        )

        // 硬件
        body.addView(CfTheme.sectionTitle(activity, p, "硬件"))
        body.addView(
            group(
                listOf(
                    fieldBlock(
                        p, "hardwareConcurrency 核数（留空不覆盖）",
                        "hardwareConcurrency",
                        intText(draft.hardwareConcurrency), "8",
                        inputType = InputType.TYPE_CLASS_NUMBER,
                    ),
                    fieldBlock(
                        p, "deviceMemory 内存 GB（档位 0.25–8，留空不覆盖）",
                        "deviceMemory",
                        doubleText(draft.deviceMemory), "8",
                        inputType = InputType.TYPE_CLASS_NUMBER or
                            InputType.TYPE_NUMBER_FLAG_DECIMAL,
                    ),
                    fieldBlock(
                        p, "maxTouchPoints 触摸点（留空不覆盖，手机通常 5）",
                        "maxTouchPoints",
                        if (draft.maxTouchPoints >= 0) {
                            draft.maxTouchPoints.toString()
                        } else {
                            ""
                        },
                        "5",
                        inputType = InputType.TYPE_CLASS_NUMBER or
                            InputType.TYPE_NUMBER_FLAG_SIGNED,
                    ),
                ),
            ),
        )

        // WebGL
        body.addView(CfTheme.sectionTitle(activity, p, "WebGL"))
        body.addView(
            group(
                listOf(
                    fieldBlock(
                        p, "vendor（留空报告真实值）", "webglVendor",
                        draft.webglVendor, "Google Inc. (ARM)",
                    ),
                    fieldBlock(
                        p, "renderer（留空报告真实值）", "webglRenderer",
                        draft.webglRenderer,
                        "ANGLE (ARM, Mali-G715, OpenGL ES 3.2)",
                    ),
                ),
            ),
        )

        // 噪声
        body.addView(CfTheme.sectionTitle(activity, p, "种子噪声"))
        body.addView(
            group(
                listOf(
                    switchRow(
                        p, R.drawable.ic_edit, tint = 1,
                        title = "Canvas 噪声",
                        subtitle = "toDataURL / getImageData 读回加固定微噪声",
                        checked = draft.noiseCanvas,
                        tag = "fp-noise-canvas",
                    ) { checked ->
                        draft = collectDraft().first.copy(noiseCanvas = checked)
                        updateValidationAndSummary()
                    },
                    switchRow(
                        p, R.drawable.ic_devices, tint = 2,
                        title = "WebGL 噪声与 GPU 字符串",
                        subtitle = "getParameter 报告上面的 vendor/renderer",
                        checked = draft.noiseWebgl,
                        tag = "fp-noise-webgl",
                    ) { checked ->
                        draft = collectDraft().first.copy(noiseWebgl = checked)
                        updateValidationAndSummary()
                    },
                    switchRow(
                        p, R.drawable.ic_settings, tint = 4,
                        title = "Audio 噪声",
                        subtitle = "AudioContext 采样读回加固定微噪声",
                        checked = draft.noiseAudio,
                        tag = "fp-noise-audio",
                    ) { checked ->
                        draft = collectDraft().first.copy(noiseAudio = checked)
                        updateValidationAndSummary()
                    },
                ),
            ),
        )

        // 校验结果
        body.addView(CfTheme.sectionTitle(activity, p, "校验结果"))
        validationView = CfTheme.text(activity, "", 14f, color = p.onSurface)
            .apply {
                tag = TAG_VALIDATION
                setPadding(
                    CfTheme.dp(activity, 16), CfTheme.dp(activity, 14),
                    CfTheme.dp(activity, 16), CfTheme.dp(activity, 14),
                )
            }
        body.addView(group(listOf(validationView!!)))

        // 注入摘要
        body.addView(CfTheme.sectionTitle(activity, p, "注入摘要（可审计）"))
        summaryView = CfTheme.text(
            activity, "", 13f, color = p.onSurfaceVariant,
        ).apply {
            tag = TAG_SUMMARY
            setTextIsSelectable(true)
            setPadding(
                CfTheme.dp(activity, 16), CfTheme.dp(activity, 14),
                CfTheme.dp(activity, 16), CfTheme.dp(activity, 14),
            )
        }
        body.addView(group(listOf(summaryView!!)))

        // 诚实边界
        body.addView(CfTheme.sectionTitle(activity, p, "诚实边界"))
        body.addView(group(listOf(limitsBlock(p))))

        // 操作
        body.addView(
            FrameLayout(activity).apply {
                setPadding(
                    CfTheme.dp(activity, CfTheme.GUTTER),
                    CfTheme.dp(activity, CfTheme.GROUP_GAP),
                    CfTheme.dp(activity, CfTheme.GUTTER), 0,
                )
                addView(
                    CfWidgets.primaryButton(activity, p, "保存") { save() }
                        .apply { tag = TAG_SAVE },
                    LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ),
                )
            },
        )
        body.addView(
            CfWidgets.textButton(
                activity, p, "恢复默认（关闭指纹）", color = p.error,
            ) { confirmRestoreDefault() }.apply {
                tag = TAG_RESTORE
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                )
            },
        )

        updateValidationAndSummary()
        ScrollPreserve.restoreIn(this, savedScrollY)
    }

    // ---- draft collection / validation ----

    /**
     * Read every text field into a config. Returns the config plus
     * Chinese parse errors for non-numeric numeric fields (blank
     * numeric = the field's do-not-override sentinel). Editing any
     * preset-owned field away from the preset clears presetId.
     */
    private fun collectDraft(): Pair<FingerprintConfig, List<String>> {
        val parseErrors = mutableListOf<String>()
        fun text(key: String): String =
            fields[key]?.text?.toString()?.trim() ?: ""
        fun intField(key: String, label: String, blank: Int): Int {
            val raw = text(key)
            if (raw.isEmpty()) return blank
            return raw.toIntOrNull() ?: run {
                parseErrors += "$label「$raw」不是整数。"
                blank
            }
        }
        fun doubleField(key: String, label: String): Double {
            val raw = text(key)
            if (raw.isEmpty()) return 0.0
            return raw.toDoubleOrNull()?.takeIf { it.isFinite() } ?: run {
                parseErrors += "$label「$raw」不是数字。"
                0.0
            }
        }
        val language = text("language")
        val languages = text("languages")
            .split(Regex("[,，\\s]+"))
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        var config = draft.copy(
            userAgent = text("userAgent")
                .replace(Regex("[\\r\\n]"), " ").trim(),
            language = language,
            languages = languages,
            timezone = text("timezone"),
            platform = text("platform"),
            screenWidth = intField("screenWidth", "屏幕宽", 0),
            screenHeight = intField("screenHeight", "屏幕高", 0),
            devicePixelRatio = doubleField("devicePixelRatio", "devicePixelRatio"),
            hardwareConcurrency = intField(
                "hardwareConcurrency", "hardwareConcurrency", 0,
            ),
            deviceMemory = doubleField("deviceMemory", "deviceMemory"),
            maxTouchPoints = intField("maxTouchPoints", "maxTouchPoints", -1),
            webglVendor = text("webglVendor"),
            webglRenderer = text("webglRenderer"),
        )
        val preset = FingerprintPresets.byId(config.presetId)
        if (preset != null && !matchesPreset(config, preset.id)) {
            config = config.copy(presetId = "")
        }
        return config to parseErrors
    }

    private fun matchesPreset(config: FingerprintConfig, presetId: String): Boolean {
        val preset = FingerprintPresets.byId(presetId) ?: return false
        return config.userAgent == preset.userAgent &&
            config.platform == preset.platform &&
            config.screenWidth == preset.screenWidth &&
            config.screenHeight == preset.screenHeight &&
            config.devicePixelRatio == preset.devicePixelRatio &&
            config.hardwareConcurrency == preset.hardwareConcurrency &&
            config.deviceMemory == preset.deviceMemory &&
            config.maxTouchPoints == preset.maxTouchPoints &&
            config.webglVendor == preset.webglVendor &&
            config.webglRenderer == preset.webglRenderer
    }

    private fun updateValidationAndSummary() {
        val (config, parseErrors) = collectDraft()
        val issues = FingerprintValidator.validate(config.copy(enabled = true))
        val lines = mutableListOf<String>()
        parseErrors.forEach { lines += "错误：$it" }
        issues.forEach { issue ->
            val prefix = if (issue.severity == FingerprintSeverity.ERROR) {
                "错误"
            } else {
                "警告"
            }
            lines += "$prefix：${issue.message}"
        }
        val hasErrors = parseErrors.isNotEmpty() ||
            issues.any { it.severity == FingerprintSeverity.ERROR }
        validationView?.apply {
            text = if (lines.isEmpty()) {
                "校验通过：未发现矛盾组合。"
            } else {
                lines.joinToString("\n")
            }
            setTextColor(if (hasErrors) palette.error else palette.onSurface)
        }
        summaryView?.text = FingerprintScript.summary(config)
    }

    // ---- actions ----

    private fun save() {
        val (config, parseErrors) = collectDraft()
        if (parseErrors.isNotEmpty()) {
            updateValidationAndSummary()
            CfSnack.show(activity, palette, "有填写错误，未保存")
            return
        }
        val errors = FingerprintValidator.errors(config)
        if (errors.isNotEmpty()) {
            updateValidationAndSummary()
            CfSnack.show(
                activity, palette,
                "有 ${errors.size} 处矛盾，未保存（见校验结果）",
            )
            return
        }
        draft = try {
            gateway.save(accountId, config)
        } catch (e: Exception) {
            CfSnack.show(
                activity, palette,
                "保存失败：${e.message ?: e.javaClass.simpleName}",
            )
            return
        }
        loadError = null
        onDirty(accountId)
        CfSnack.show(
            activity, palette,
            if (draft.enabled) {
                "指纹已保存，该账号页面将重载"
            } else {
                "已保存（未启用，不注入任何脚本）"
            },
        )
        refresh()
    }

    private fun confirmRestoreDefault() {
        val p = palette
        CfDialogs.show(
            activity, p, "恢复默认",
            CfTheme.text(
                activity,
                "关闭此账号的指纹配置并立即保存：不再注入任何脚本，" +
                    "User-Agent 回到全局设置/默认值。当前未保存的修改将丢弃，" +
                    "该账号页面将重载。种子保留，重新启用时噪声不变。",
                14f, color = p.onSurface,
            ),
            listOf(
                CfDialogs.Action("取消") { it.dismiss() },
                CfDialogs.Action("恢复默认", primary = true, danger = true) { dialog ->
                    dialog.dismiss()
                    draft = try {
                        gateway.save(
                            accountId,
                            FingerprintConfig(enabled = false, seed = draft.seed),
                        )
                    } catch (e: Exception) {
                        CfSnack.show(
                            activity, palette,
                            "恢复失败：${e.message ?: e.javaClass.simpleName}",
                        )
                        return@Action
                    }
                    loadError = null
                    onDirty(accountId)
                    CfSnack.show(activity, palette, "已恢复默认，该账号页面将重载")
                    refresh()
                },
            ),
        )
    }

    // ---- view helpers (SettingsPage geometry) ----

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
                            activity, "指纹配置", 20f,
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
                    "$accountName · 仅此账号生效，默认关闭",
                    13f, color = p.onSurfaceVariant,
                ).apply {
                    setPadding(
                        CfTheme.dp(activity, CfTheme.GUTTER), 0,
                        CfTheme.dp(activity, CfTheme.GUTTER), 0,
                    )
                },
            )
        }

    private fun group(rows: List<View>): FrameLayout {
        val p = palette
        val card = CfTheme.card(activity, p)
        rows.forEachIndexed { index, row ->
            if (index > 0) card.addView(CfTheme.divider(activity, p))
            card.addView(row)
        }
        return FrameLayout(activity).apply {
            setPadding(
                CfTheme.dp(activity, CfTheme.GUTTER), 0,
                CfTheme.dp(activity, CfTheme.GUTTER), 0,
            )
            addView(
                card,
                LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ),
            )
        }
    }

    private fun fieldBlock(
        p: CfTheme.Palette,
        label: String,
        key: String,
        initial: String,
        hint: String,
        inputType: Int = InputType.TYPE_CLASS_TEXT,
        singleLine: Boolean = true,
    ): LinearLayout {
        val input = CfWidgets.input(
            activity, p, hint, initial = initial,
            inputType = inputType, singleLine = singleLine,
        ).apply {
            tag = "fp-field-$key"
            if (!singleLine) minLines = 2
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(
                    s: CharSequence?, start: Int, count: Int, after: Int,
                ) = Unit

                override fun onTextChanged(
                    s: CharSequence?, start: Int, before: Int, count: Int,
                ) = Unit

                override fun afterTextChanged(s: Editable?) {
                    updateValidationAndSummary()
                }
            })
        }
        fields[key] = input
        return LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(
                CfTheme.dp(activity, 16), CfTheme.dp(activity, 12),
                CfTheme.dp(activity, 16), CfTheme.dp(activity, 12),
            )
            addView(CfWidgets.fieldLabel(activity, p, label))
            addView(
                input,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ),
            )
        }
    }

    private fun switchRow(
        p: CfTheme.Palette,
        iconRes: Int,
        tint: Int,
        title: String,
        subtitle: String,
        checked: Boolean,
        tag: String,
        onChanged: (Boolean) -> Unit,
    ): LinearLayout {
        val switch = CfSwitch(activity, p, checked, onChanged)
            .apply { this.tag = tag }
        return CfWidgets.row(
            activity, p, iconRes, tint = tint,
            title = title, subtitle = subtitle, trailing = switch,
        )
    }

    private fun noteBlock(p: CfTheme.Palette, text: String): TextView =
        CfTheme.text(activity, text, 13f, color = p.onSurfaceVariant).apply {
            setPadding(
                CfTheme.dp(activity, 16), CfTheme.dp(activity, 12),
                CfTheme.dp(activity, 16), CfTheme.dp(activity, 12),
            )
        }

    private fun limitsBlock(p: CfTheme.Palette): LinearLayout {
        val notes = listOf(
            R.drawable.ic_lock to
                "改不了的：TLS/JA3 指纹、出口 IP、WebView 内核真实版本。" +
                "多个账号共用同一出口 IP 时仍可被关联，需要配合不同网络。",
            R.drawable.ic_warning to
                "Accept-Language 请求头本期未改写，仍是系统语言，" +
                "可能与页面 JS 读到的 language 不一致。",
            R.drawable.ic_info to
                "屏幕尺寸/DPR 只改报告值，布局视口与 CSS 媒体查询仍是真值，" +
                "两者矛盾时反而显眼；预设的比例已按真机对齐。",
            R.drawable.ic_visibility_off to
                "本功能只做账号间信息隔离与自身稳定，不承诺绕过任何风控；" +
                "与 Cloudflare 自身脚本的相互影响不可预知，所以默认关闭、逐账号开启。",
        )
        return LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(
                CfTheme.dp(activity, 16), CfTheme.dp(activity, 14),
                CfTheme.dp(activity, 16), CfTheme.dp(activity, 14),
            )
            notes.forEachIndexed { index, (iconRes, text) ->
                if (index > 0) {
                    addView(
                        View(activity),
                        LinearLayout.LayoutParams(
                            1, CfTheme.dp(activity, 12),
                        ),
                    )
                }
                addView(
                    LinearLayout(activity).apply {
                        orientation = LinearLayout.HORIZONTAL
                        addView(
                            CfWidgets.icon(
                                activity, iconRes, p.onSurfaceVariant, 18,
                            ),
                        )
                        addView(
                            View(activity),
                            LinearLayout.LayoutParams(
                                CfTheme.dp(activity, 12), 1,
                            ),
                        )
                        addView(
                            CfTheme.text(activity, text, 14f, color = p.onSurface),
                            LinearLayout.LayoutParams(
                                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f,
                            ),
                        )
                    },
                )
            }
        }
    }

    private fun intText(value: Int): String =
        if (value == 0) "" else value.toString()

    private fun doubleText(value: Double): String =
        if (value == 0.0) "" else formatFingerprintNumber(value)

    companion object {
        const val TAG_ENABLED = "fp-enabled"
        const val TAG_RANDOM = "fp-random"
        const val TAG_SAVE = "fp-save"
        const val TAG_RESTORE = "fp-restore"
        const val TAG_VALIDATION = "fp-validation"
        const val TAG_SUMMARY = "fp-summary"
    }
}
