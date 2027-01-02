package io.github.cfmulti.cf_multi.ui

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import io.github.cfmulti.cf_multi.R
import io.github.cfmulti.cf_multi.core.LoginState

/** Programmatic counterparts of theme.dart widgets (CfBackdrop,
 *  CfIconDisc, AccountAvatar, LoginStateChip, showCfSnackBar) plus the
 *  dsh-geometry row / button / input / switch / segmented pieces the
 *  pages compose. No Compose / appcompat / material. */
object CfWidgets {

    fun semibold(): Typeface =
        if (Build.VERSION.SDK_INT >= 28) {
            Typeface.create(Typeface.DEFAULT, 600, false)
        } else {
            Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }

    fun ripple(context: Context, palette: CfTheme.Palette,
               radiusDp: Float): RippleDrawable {
        val mask = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = CfTheme.dp(context, radiusDp).toFloat()
            setColor(Color.WHITE)
        }
        return RippleDrawable(
            ColorStateList.valueOf(
                CfTheme.withAlpha(palette.primary, 0.16f)), null, mask)
    }

    /** Mist / night vertical gradient every page sits on (CfBackdrop). */
    fun backdrop(context: Context, palette: CfTheme.Palette): FrameLayout =
        FrameLayout(context).apply {
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(palette.gradientTop, palette.gradientBottom))
        }

    fun icon(context: Context, res: Int, tint: Int, sizeDp: Int = 24): ImageView =
        ImageView(context).apply {
            setImageResource(res)
            setColorFilter(tint)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            layoutParams = LinearLayout.LayoutParams(
                CfTheme.dp(context, sizeDp), CfTheme.dp(context, sizeDp))
        }

    /** 40dp touch target, [tooltip] becomes the content description. */
    fun iconButton(context: Context, palette: CfTheme.Palette, res: Int,
                   tooltip: String, tint: Int? = null,
                   enabled: Boolean = true,
                   onClick: () -> Unit): FrameLayout =
        FrameLayout(context).apply {
            contentDescription = tooltip
            isClickable = enabled
            isFocusable = enabled
            alpha = if (enabled) 1f else 0.35f
            foreground = ripple(context, palette, 20f)
            layoutParams = LinearLayout.LayoutParams(
                CfTheme.dp(context, 40), CfTheme.dp(context, 40))
            addView(icon(context, res, tint ?: palette.onSurfaceVariant, 22)
                .apply {
                    layoutParams = FrameLayout.LayoutParams(
                        CfTheme.dp(context, 22), CfTheme.dp(context, 22),
                        Gravity.CENTER)
                })
            if (enabled) setOnClickListener { onClick() }
        }

    /** Round tinted icon disc, 32dp / 18dp glyph (CfIconDisc). */
    fun iconDisc(context: Context, palette: CfTheme.Palette, res: Int,
                 tint: Int = 0, danger: Boolean = false): FrameLayout {
        val (identityBg, identityFg) = CfTheme.identity(palette, tint)
        val bg = if (danger) palette.errorContainer else identityBg
        val fg = if (danger) palette.onErrorContainer else identityFg
        return FrameLayout(context).apply {
            background = CfTheme.oval(bg)
            layoutParams = LinearLayout.LayoutParams(
                CfTheme.dp(context, CfTheme.ICON_DISC_DP),
                CfTheme.dp(context, CfTheme.ICON_DISC_DP))
            addView(icon(context, res, fg, CfTheme.ICON_GLYPH_DP).apply {
                layoutParams = FrameLayout.LayoutParams(
                    CfTheme.dp(context, CfTheme.ICON_GLYPH_DP),
                    CfTheme.dp(context, CfTheme.ICON_GLYPH_DP), Gravity.CENTER)
            })
        }
    }

    /** Saturated colour disc + first character w600 at 0.42x (AccountAvatar). */
    fun avatar(context: Context, account: AccountUi, sizeDp: Int = 44): FrameLayout {
        val color = if ((account.colorValue ushr 24) == 0) {
            account.colorValue or 0xFF000000.toInt()
        } else account.colorValue
        return FrameLayout(context).apply {
            background = CfTheme.oval(color)
            layoutParams = LinearLayout.LayoutParams(
                CfTheme.dp(context, sizeDp), CfTheme.dp(context, sizeDp))
            if (account.initial.isEmpty()) {
                addView(icon(context, R.drawable.ic_person, Color.WHITE,
                    (sizeDp * 0.52f).toInt()).apply {
                    layoutParams = FrameLayout.LayoutParams(
                        CfTheme.dp(context, (sizeDp * 0.52f).toInt()),
                        CfTheme.dp(context, (sizeDp * 0.52f).toInt()),
                        Gravity.CENTER)
                })
            } else {
                addView(TextView(context).apply {
                    text = account.initial
                    textSize = sizeDp * 0.42f
                    typeface = semibold()
                    setTextColor(Color.WHITE)
                    includeFontPadding = false
                    gravity = Gravity.CENTER
                    layoutParams = FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER)
                })
            }
        }
    }

    /** Login-state chip: fixed semantic hues (LoginStateChip). */
    fun loginChip(context: Context, palette: CfTheme.Palette,
                  state: LoginState): LinearLayout {
        val (bg, fg, res) = when (state) {
            LoginState.LOGGED_IN -> Triple(palette.successContainer,
                palette.onSuccessContainer, R.drawable.ic_check_circle)
            LoginState.EXPIRED -> Triple(palette.warningContainer,
                palette.onWarningContainer, R.drawable.ic_schedule)
            LoginState.LOGGED_OUT -> Triple(palette.secondaryContainer,
                palette.onSurfaceVariant, R.drawable.ic_logout)
            LoginState.UNKNOWN, LoginState.LOGIN_PENDING,
            LoginState.ERROR -> Triple(Color.TRANSPARENT,
                palette.faint, R.drawable.ic_help)
        }
        return CfTheme.chip(context, palette, state.label, bg, fg,
            iconRes = res, bordered = state == LoginState.UNKNOWN ||
                state == LoginState.LOGIN_PENDING ||
                state == LoginState.ERROR)
    }

    fun primaryButton(context: Context, palette: CfTheme.Palette,
                      label: String, danger: Boolean = false,
                      iconRes: Int? = null,
                      onClick: () -> Unit): LinearLayout =
        LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            isClickable = true
            isFocusable = true
            val fill = if (danger) palette.error else palette.primary
            background = CfTheme.rounded(fill, CfTheme.RADIUS_MD, context)
            foreground = ripple(context, palette, CfTheme.RADIUS_MD)
            setPadding(CfTheme.dp(context, 20), CfTheme.dp(context, 14),
                CfTheme.dp(context, 20), CfTheme.dp(context, 14))
            val fg = if (danger) palette.onError else palette.onPrimary
            if (iconRes != null) {
                addView(icon(context, iconRes, fg, 18))
                addView(View(context), LinearLayout.LayoutParams(
                    CfTheme.dp(context, 8), 1))
            }
            addView(CfTheme.text(context, label, 15f, semibold = true,
                color = fg))
            setOnClickListener { onClick() }
        }

    fun textButton(context: Context, palette: CfTheme.Palette,
                   label: String, color: Int? = null,
                   onClick: () -> Unit): TextView =
        CfTheme.text(context, label, 14f, semibold = true,
            color = color ?: palette.primary).apply {
            isClickable = true
            isFocusable = true
            gravity = Gravity.CENTER
            foreground = ripple(context, palette, CfTheme.RADIUS_SM)
            setPadding(CfTheme.dp(context, 16), CfTheme.dp(context, 12),
                CfTheme.dp(context, 16), CfTheme.dp(context, 12))
            setOnClickListener { onClick() }
        }

    /** Filled input, radius-md, hairline border, primary focus border. */
    fun input(context: Context, palette: CfTheme.Palette, hint: String,
              initial: String = "", inputType: Int = InputType.TYPE_CLASS_TEXT,
              singleLine: Boolean = true, sensitive: Boolean = false): EditText =
        EditText(context).apply {
            setText(initial)
            this.hint = hint
            setHintTextColor(palette.faint)
            setTextColor(palette.onSurface)
            textSize = 15f
            typeface = Typeface.DEFAULT
            this.inputType = inputType
            isSingleLine = singleLine
            setPadding(CfTheme.dp(context, 16), CfTheme.dp(context, 14),
                CfTheme.dp(context, 16), CfTheme.dp(context, 14))
            background = CfTheme.rounded(palette.inputFill,
                CfTheme.RADIUS_MD, context, palette.hairline)
            setOnFocusChangeListener { _, hasFocus ->
                background = CfTheme.rounded(palette.inputFill,
                    CfTheme.RADIUS_MD, context,
                    if (hasFocus) palette.primary else palette.hairline,
                    if (hasFocus) 1.5f else 1f)
            }
            // Password-type inputs are sensitive by construction:
            // anti-overlay touch filter + no accessibility/autofill read.
            val variation = inputType and InputType.TYPE_MASK_VARIATION
            if (sensitive ||
                variation == InputType.TYPE_TEXT_VARIATION_PASSWORD ||
                variation == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD ||
                variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD
            ) {
                SensitiveViews.harden(this)
            }
        }

    fun fieldLabel(context: Context, palette: CfTheme.Palette,
                   label: String): TextView =
        CfTheme.text(context, label, 12f, semibold = true,
            color = palette.onSurfaceVariant).apply {
            setPadding(0, 0, 0, CfTheme.dp(context, 6))
        }

    fun errorText(context: Context, palette: CfTheme.Palette): TextView =
        CfTheme.text(context, "", 13f, color = palette.error).apply {
            visibility = View.GONE
            setPadding(0, CfTheme.dp(context, 6), 0, 0)
        }

    fun showError(view: TextView, message: String?) {
        view.text = message ?: ""
        view.visibility = if (message.isNullOrEmpty()) View.GONE else View.VISIBLE
    }

    /**
     * Settings row in dsh geometry: 32dp icon disc, 12dp gap, 15/1.4
     * title, 13sp subtitle (max 2 lines), chevron when tappable.
     */
    fun row(context: Context, palette: CfTheme.Palette, iconRes: Int,
            tint: Int, title: String, subtitle: String? = null,
            trailing: View? = null, danger: Boolean = false,
            onClick: (() -> Unit)? = null): LinearLayout =
        LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(CfTheme.dp(context, 16), CfTheme.dp(context, 12),
                CfTheme.dp(context, 16), CfTheme.dp(context, 12))
            minimumHeight = CfTheme.dp(context, if (subtitle == null) 52 else 64)
            if (onClick != null) {
                isClickable = true
                isFocusable = true
                foreground = ripple(context, palette, 0f)
                setOnClickListener { onClick() }
            }
            addView(iconDisc(context, palette, iconRes, tint, danger))
            addView(View(context), LinearLayout.LayoutParams(
                CfTheme.dp(context, CfTheme.ICON_TEXT_GAP), 1))
            addView(LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                addView(CfTheme.text(context, title, 15f,
                    color = if (danger) palette.error else palette.onSurface))
                if (subtitle != null) {
                    addView(CfTheme.text(context, subtitle, 13f,
                        color = palette.onSurfaceVariant).apply {
                        maxLines = 2
                        ellipsize = android.text.TextUtils.TruncateAt.END
                        setPadding(0, CfTheme.dp(context, 2), 0, 0)
                    })
                }
            }, LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            when {
                trailing != null -> addView(trailing)
                onClick != null -> addView(icon(context,
                    R.drawable.ic_chevron_right, palette.onSurfaceVariant, 20))
            }
        }

    /**
     * Segmented control (theme 跟随系统/浅色/深色, vault TOTP digits /
     * algorithm, open-page mode). Stateful: selection lives in
     * [SegmentedState] consulted at tap time and the highlight is
     * restyled in place, so every option stays reachable in any order
     * (6 -> 8 -> 6, SHA1 -> SHA256 -> SHA512 -> SHA1) whether or not
     * the host rebuilds the control after a tap. Capturing the
     * build-time selected flag in the click listener was the bug that
     * made the initially-selected option un-tappable forever.
     */
    fun segmented(context: Context, palette: CfTheme.Palette,
                  options: List<Triple<Int, Int, String>>, selected: Int,
                  onSelect: (Int) -> Unit): LinearLayout {
        val state = SegmentedState(selected)
        val cells = mutableListOf<Pair<Int, LinearLayout>>()
        fun restyle() {
            cells.forEach { (value, cell) ->
                val isSel = state.isSelected(value)
                cell.isSelected = isSel
                cell.background = if (isSel) {
                    CfTheme.rounded(palette.primaryContainer,
                        CfTheme.RADIUS_SM, context)
                } else {
                    null
                }
                val fg = if (isSel) palette.onPrimaryContainer
                    else palette.onSurfaceVariant
                for (i in 0 until cell.childCount) {
                    when (val child = cell.getChildAt(i)) {
                        is ImageView -> child.setColorFilter(fg)
                        is TextView -> {
                            child.setTextColor(fg)
                            child.typeface = if (isSel) semibold()
                                else Typeface.DEFAULT
                        }
                    }
                }
            }
        }
        return LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            background = CfTheme.rounded(palette.surfaceContainer,
                CfTheme.RADIUS_MD, context, palette.hairline)
            setPadding(CfTheme.dp(context, 4), CfTheme.dp(context, 4),
                CfTheme.dp(context, 4), CfTheme.dp(context, 4))
            options.forEach { (value, iconRes, label) ->
                val cell = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER
                    tag = "segment-$value"
                    contentDescription = label
                    isClickable = true
                    isFocusable = true
                    foreground = ripple(context, palette, CfTheme.RADIUS_SM)
                    setPadding(CfTheme.dp(context, 8), CfTheme.dp(context, 10),
                        CfTheme.dp(context, 8), CfTheme.dp(context, 10))
                    addView(icon(context, iconRes,
                        palette.onSurfaceVariant, 18))
                    addView(View(context), LinearLayout.LayoutParams(
                        CfTheme.dp(context, 6), 1))
                    addView(CfTheme.text(context, label, 14f,
                        color = palette.onSurfaceVariant).apply {
                        maxLines = 1
                        ellipsize = android.text.TextUtils.TruncateAt.END
                    })
                    setOnClickListener {
                        if (state.select(value)) {
                            restyle()
                            onSelect(value)
                        }
                    }
                }
                cells.add(value to cell)
                addView(cell, LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            }
            restyle()
        }
    }
}

/** Blue capsule switch (dsh style): accent track, white thumb. */
class CfSwitch(context: Context, private val palette: CfTheme.Palette,
               checked: Boolean,
               private val onChanged: (Boolean) -> Unit) : View(context) {

    var isChecked: Boolean = checked
        private set

    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val thumbPaint = Paint(Paint.ANTI_ALIAS_FLAG)

    init {
        isClickable = true
        isFocusable = true
        setOnClickListener { setChecked(!isChecked, notify = true) }
    }

    fun setChecked(value: Boolean, notify: Boolean = false) {
        if (isChecked == value) return
        isChecked = value
        invalidate()
        if (notify) onChanged(value)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(CfTheme.dp(context, 52), CfTheme.dp(context, 32))
    }

    override fun onDraw(canvas: Canvas) {
        val h = height.toFloat()
        val r = h / 2f
        // Checked track/thumb follow the palette: light accent+white,
        // dark lifted accent + deep-ink thumb (white on the lifted
        // accent would wash out).
        trackPaint.color = if (isChecked) palette.primary
            else palette.surfaceHighest
        thumbPaint.color = if (isChecked) palette.onPrimary
            else Color.WHITE
        canvas.drawRoundRect(0f, 0f, width.toFloat(), h, r, r, trackPaint)
        if (!isChecked) {
            trackPaint.style = Paint.Style.STROKE
            trackPaint.strokeWidth = CfTheme.dp(context, 1).toFloat()
            trackPaint.color = palette.hairline
            canvas.drawRoundRect(0.5f, 0.5f, width - 0.5f, h - 0.5f,
                r, r, trackPaint)
            trackPaint.style = Paint.Style.FILL
        }
        val thumbR = r - CfTheme.dp(context, 3)
        val cx = if (isChecked) width - r else r
        canvas.drawCircle(cx, r, thumbR, thumbPaint)
    }
}

/**
 * Floating snack bar (showCfSnackBar): replaces any visible one instead
 * of queueing, caps interpolated text at 140 chars, ink/paper inverted.
 */
object CfSnack {
    private const val TAG = "cf-snack"
    private val handler = Handler(Looper.getMainLooper())
    private var pending: Runnable? = null

    /** Drop any visible snack (theme rebuild: it captured the old
     *  palette and would float over the re-paletted shell). */
    fun clear(activity: Activity) {
        pending?.let { handler.removeCallbacks(it) }
        pending = null
        val decor = activity.window.decorView as ViewGroup
        decor.findViewWithTag<View>(TAG)?.let { decor.removeView(it) }
    }

    fun show(activity: Activity, palette: CfTheme.Palette, message: String) {
        val text = if (message.length > 140) {
            message.substring(0, 140) + "…"
        } else message
        val decor = activity.window.decorView as ViewGroup
        decor.findViewWithTag<View>(TAG)?.let { decor.removeView(it) }
        pending?.let { handler.removeCallbacks(it) }
        val bar = TextView(activity).apply {
            tag = TAG
            this.text = text
            textSize = 14f
            setTextColor(palette.snackText)
            background = CfTheme.rounded(palette.snackFill,
                CfTheme.RADIUS_MD, activity)
            setPadding(CfTheme.dp(activity, 16), CfTheme.dp(activity, 12),
                CfTheme.dp(activity, 16), CfTheme.dp(activity, 12))
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM).apply {
                marginStart = CfTheme.dp(activity, 16)
                marginEnd = CfTheme.dp(activity, 16)
                bottomMargin = CfTheme.dp(activity, 96)
            }
        }
        decor.addView(bar)
        val remove = Runnable { decor.removeView(bar) }
        pending = remove
        handler.postDelayed(remove, 2600)
    }
}

/** ScrollView capped at [maxHeightPx] so long dialog/sheet content
 *  scrolls instead of pushing the window off-screen. */
internal class CappedScrollView(
    context: android.content.Context, maxHeightPx: Int,
) : ScrollView(context) {
    var maxHeightPx: Int = maxHeightPx
        set(value) {
            if (field != value) {
                field = value
                requestLayout()
            }
        }

    override fun onMeasure(w: Int, h: Int) {
        val capped = if (maxHeightPx > 0)
            MeasureSpec.makeMeasureSpec(maxHeightPx, MeasureSpec.AT_MOST)
        else h
        super.onMeasure(w, capped)
    }
}

/** Radius-xl dialog / bottom sheet in dialogFill, custom-built. */
object CfDialogs {

    data class Action(val label: String, val primary: Boolean = false,
                      val danger: Boolean = false,
                      val onClick: (Dialog) -> Unit)

    // Open dialogs capture their palette at construction; a theme
    // switch dismisses them rather than leaving a light dialog over
    // a dark shell (or vice versa). Sheets are in-tree overlays and
    // die with the old shell on rebuild.
    private val openDialogs = mutableSetOf<Dialog>()

    fun dismissAll() {
        openDialogs.toList().forEach { runCatching { it.dismiss() } }
        openDialogs.clear()
    }

    private fun track(dialog: Dialog): Dialog {
        openDialogs.add(dialog)
        dialog.setOnDismissListener { openDialogs.remove(dialog) }
        return dialog
    }

    const val TAG_DIALOG_SCROLL = "cf-dialog-scroll"
    const val TAG_DIALOG_TITLE = "cf-dialog-title"
    const val TAG_DIALOG_ACTIONS = "cf-dialog-actions"
    /** Title + paddings + action row allowance outside the scroll cap. */
    private const val DIALOG_CHROME_DP = 168
    private const val SHEET_CHROME_DP = 96

    private fun imeBottomPx(insets: android.view.WindowInsets): Int =
        if (Build.VERSION.SDK_INT >= 30) {
            maxOf(
                insets.getInsets(
                    android.view.WindowInsets.Type.systemBars()).bottom,
                insets.getInsets(
                    android.view.WindowInsets.Type.ime()).bottom)
        } else {
            @Suppress("DEPRECATION") insets.systemWindowInsetBottom
        }

    fun show(activity: Activity, palette: CfTheme.Palette, title: String,
             content: View, actions: List<Action>): Dialog {
        val dialog = Dialog(activity)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        val screenH = activity.resources.displayMetrics.heightPixels
        val chromePx = CfTheme.dp(activity, DIALOG_CHROME_DP)
        // Adaptive cap: 68% of screen at most, and always leaving room
        // for the fixed title/actions chrome; shrinks further while
        // the IME is up so the form never runs off-screen incomplete.
        val scroll = CappedScrollView(activity,
            DialogCap.contentCapPx(screenH, 0.68f, chromePx,
                minCapPx = CfTheme.dp(activity, 160))).apply {
            tag = TAG_DIALOG_SCROLL
            isFillViewport = true
            isVerticalScrollBarEnabled = true
            isScrollbarFadingEnabled = true
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            addView(content)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = CfTheme.dp(activity, 16)
            }
        }
        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = CfTheme.rounded(palette.dialogFill,
                CfTheme.RADIUS_XL, activity, palette.hairline)
            setPadding(CfTheme.dp(activity, 24), CfTheme.dp(activity, 24),
                CfTheme.dp(activity, 24), CfTheme.dp(activity, 16))
            addView(CfTheme.text(activity, title, 20f, semibold = true,
                color = palette.onSurface).apply { tag = TAG_DIALOG_TITLE })
            addView(scroll)
            addView(LinearLayout(activity).apply {
                tag = TAG_DIALOG_ACTIONS
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.END or Gravity.CENTER_VERTICAL
                setPadding(0, CfTheme.dp(activity, 16), 0, 0)
                actions.forEach { action ->
                    addView(if (action.primary) {
                        CfWidgets.primaryButton(activity, palette,
                            action.label, danger = action.danger) {
                            action.onClick(dialog)
                        }
                    } else {
                        CfWidgets.textButton(activity, palette, action.label) {
                            action.onClick(dialog)
                        }
                    })
                }
            })
        }
        root.setOnApplyWindowInsetsListener { _, insets ->
            scroll.maxHeightPx = DialogCap.contentCapPx(screenH, 0.68f,
                chromePx, imeBottomPx = imeBottomPx(insets),
                minCapPx = CfTheme.dp(activity, 160))
            insets
        }
        dialog.setContentView(root)
        dialog.window?.apply {
            setBackgroundDrawableResource(android.R.color.transparent)
            if (android.os.Build.VERSION.SDK_INT >= 30) {
                setDecorFitsSystemWindows(true)
            }
            setSoftInputMode(
                WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
            setLayout((activity.resources.displayMetrics.widthPixels * 0.92f)
                .toInt(), WindowManager.LayoutParams.WRAP_CONTENT)
        }
        dialog.show()
        return track(dialog)
    }

    /** Bottom sheet: radius-xl top corners, drag handle, full width. */
    fun showSheet(activity: Activity, palette: CfTheme.Palette,
                  content: View): Dialog {
        val dialog = Dialog(activity)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        val bg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(palette.dialogFill)
            val r = CfTheme.dp(activity, CfTheme.RADIUS_XL).toFloat()
            cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
        }
        val screenH = activity.resources.displayMetrics.heightPixels
        val chromePx = CfTheme.dp(activity, SHEET_CHROME_DP)
        val scroll = CappedScrollView(activity,
            DialogCap.contentCapPx(screenH, 0.78f, chromePx,
                minCapPx = CfTheme.dp(activity, 160))).apply {
            tag = TAG_DIALOG_SCROLL
            isFillViewport = true
            isVerticalScrollBarEnabled = true
            isScrollbarFadingEnabled = true
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            addView(content)
        }
        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = bg
            setPadding(0, CfTheme.dp(activity, 8), 0, CfTheme.dp(activity, 8))
            addView(View(activity).apply {
                background = CfTheme.rounded(palette.hairline, 2f, activity)
                layoutParams = LinearLayout.LayoutParams(
                    CfTheme.dp(activity, 36), CfTheme.dp(activity, 4)).apply {
                    gravity = Gravity.CENTER_HORIZONTAL
                    bottomMargin = CfTheme.dp(activity, 8)
                }
            })
            addView(scroll)
        }
        root.setOnApplyWindowInsetsListener { v, insets ->
            val bottom = imeBottomPx(insets)
            v.setPadding(v.paddingLeft, v.paddingTop, v.paddingRight,
                CfTheme.dp(activity, 8) + bottom)
            scroll.maxHeightPx = DialogCap.contentCapPx(screenH, 0.78f,
                chromePx, imeBottomPx = bottom,
                minCapPx = CfTheme.dp(activity, 160))
            insets
        }
        dialog.setContentView(root)
        dialog.window?.apply {
            setBackgroundDrawableResource(android.R.color.transparent)
            setGravity(Gravity.BOTTOM)
            setSoftInputMode(
                WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
            setLayout(WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.WRAP_CONTENT)
        }
        dialog.show()
        return track(dialog)
    }
}
