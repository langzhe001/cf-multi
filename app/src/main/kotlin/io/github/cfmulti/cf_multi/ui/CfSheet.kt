package io.github.cfmulti.cf_multi.ui

import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.provider.Settings
import android.text.TextUtils
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import io.github.cfmulti.cf_multi.R

/**
 * Mist-glass bottom sheet (plan item 3): an in-parent overlay, not a
 * [android.app.Dialog], so the integrator keeps ownership of the host
 * view tree and of the system-back chain.
 *
 * ```
 * val sheet = CfSheet(context, palette)          // or paletteProvider
 * sheet.show(parent, "账号操作", listOf(
 *     CfSheet.Row(R.drawable.ic_edit, "重命名 / 编辑") { ... },
 *     CfSheet.Row(R.drawable.ic_delete, "删除账号", danger = true) { ... },
 * ))
 * // host back handling, before its own fallback:
 * if (sheet.onBackPressed()) return
 * ```
 *
 * Visuals reuse the existing tokens/rows: radius-xl top corners over
 * [CfTheme.Palette.dialogFill] with a hairline stroke, 36x4 grabber,
 * menu rows built by [CfWidgets.row] (32dp icon disc, 15sp title,
 * 13sp subtitle, danger in [CfTheme.Palette.error]) when the row has
 * an icon, and the same geometry hand-built when it does not. The
 * trailing slot carries the selected check and/or the resident dot
 * instead of [CfWidgets.row]'s chevron.
 *
 * Behaviour: scrim tap, [dismiss], [onBackPressed] and an enabled row
 * tap all close the sheet; a row tap dismisses first and only then
 * runs [Row.onClick] (the account-menu order), so the action may open
 * a dialog or another sheet without this overlay above it. Dismissal
 * removes the overlay synchronously; only the entry slides/fades,
 * scaled by the system animator-duration scale (0 = appear at once).
 * Showing while already showing replaces the current sheet. Rows
 * scroll inside a height-capped [ScrollView] (whole sheet <= 85% of
 * the host height, grabber/title fixed above the scroll area); the
 * overlay is hosted by the nearest [FrameLayout] ancestor so a
 * vertical-LinearLayout page cannot stack it below its content and
 * push the sheet off-screen. The sheet pads its
 * bottom (and sides) by the system-bar insets it is dispatched.
 *
 * Pure framework Views, zero dependencies; icons are vector drawables
 * loaded with `setImageResource` via [CfWidgets.icon]/[CfWidgets.row].
 */
class CfSheet(
    private val context: Context,
    private val paletteProvider: () -> CfTheme.Palette,
) {

    /** Fixed-palette form, matching the other ui helpers' parameter. */
    constructor(context: Context, palette: CfTheme.Palette) :
        this(context, { palette })

    /**
     * One menu row. [iconRes] is a vector drawable resource or null
     * for a text-only row; [trailingCheck] marks the selected entry,
     * [residentDot] marks a resident/live entry (both may show, dot
     * first); [danger] renders title and icon disc in the error
     * colours; a disabled row is dimmed and inert.
     */
    data class Row(
        val iconRes: Int? = null,
        val title: String,
        val subtitle: String? = null,
        val trailingCheck: Boolean = false,
        val residentDot: Boolean = false,
        val danger: Boolean = false,
        val enabled: Boolean = true,
        val onClick: () -> Unit,
    )

    private var overlay: FrameLayout? = null

    /** True while the overlay is attached to its parent. */
    val isShowing: Boolean get() = overlay?.parent != null

    /**
     * Show [rows] under [title] (blank title = no title line) as a
     * bottom sheet over [parent], replacing any sheet this instance
     * is already showing. The palette is re-read on every show, so a
     * provider-backed sheet follows theme changes between shows.
     */
    fun show(parent: ViewGroup, title: String, rows: List<Row>) {
        dismiss()
        val p = paletteProvider()

        val scrim = View(context).apply {
            tag = TAG_SCRIM
            contentDescription = "关闭"
            setBackgroundColor(CfTheme.withAlpha(
                CfTheme.SHADOW_INK, if (p.dark) 0.55f else 0.32f))
            isClickable = true
            setOnClickListener { dismiss() }
        }

        val sheet = LinearLayout(context).apply {
            tag = TAG_SHEET
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                // Mist glass: dialogFill kept near-opaque so row text
                // stays readable over the scrim in both themes (the
                // card glass fill is far too translucent in dark).
                setColor(CfTheme.withAlpha(p.dialogFill, 0.98f))
                val r = CfTheme.dp(context, CfTheme.RADIUS_XL).toFloat()
                cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
                setStroke(CfTheme.dp(context, 1), p.hairline)
            }
            clipToOutline = true
            // Consume taps on sheet chrome so they never reach the scrim.
            isClickable = true
            setPadding(0, CfTheme.dp(context, 10), 0,
                CfTheme.dp(context, BASE_BOTTOM_PADDING_DP))
            addView(View(context).apply {
                tag = TAG_GRABBER
                background = CfTheme.rounded(
                    CfTheme.withAlpha(p.ghost, 0.55f), 2f, context)
                layoutParams = LinearLayout.LayoutParams(
                    CfTheme.dp(context, 36), CfTheme.dp(context, 4)).apply {
                    gravity = Gravity.CENTER_HORIZONTAL
                }
            })
            if (title.isNotBlank()) {
                addView(CfTheme.text(context, title, 17f, semibold = true,
                    color = p.onSurface).apply {
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    setPadding(CfTheme.dp(context, CfTheme.GUTTER),
                        CfTheme.dp(context, 12),
                        CfTheme.dp(context, CfTheme.GUTTER),
                        CfTheme.dp(context, 8))
                })
                addView(CfTheme.divider(context, p,
                    indentDp = CfTheme.GUTTER))
            } else {
                addView(View(context), LinearLayout.LayoutParams(
                    1, CfTheme.dp(context, 6)))
            }
        }

        val rowsColumn = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            rows.forEachIndexed { index, row ->
                addView(rowView(p, index, row))
            }
            addView(View(context), LinearLayout.LayoutParams(
                1, CfTheme.dp(context, 4)))
        }
        val host = overlayHost(parent)
        val screenH = context.resources.displayMetrics.heightPixels
        val heightBasis = listOf(host.height, parent.height, screenH)
            .filter { it > 0 }.minOrNull() ?: screenH
        val headerPx = CfTheme.dp(context, 10 + 4) +
            if (title.isNotBlank()) CfTheme.dp(context, 12 + 24 + 8 + 1)
            else CfTheme.dp(context, 6)
        val maxScroll = maxScrollHeightPx(heightBasis, headerPx +
            CfTheme.dp(context, BASE_BOTTOM_PADDING_DP))
        sheet.addView(CappedScrollView(context, maxScroll).apply {
            tag = TAG_SCROLL
            isVerticalScrollBarEnabled = true
            isScrollbarFadingEnabled = true
            isFillViewport = true
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            addView(rowsColumn, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT))
        }, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT))

        // Nav-bar (and landscape side-bar) insets become sheet padding
        // so the last row clears the gesture/3-button bar. Returned
        // unconsumed, like CfDialogs.showSheet.
        sheet.setOnApplyWindowInsetsListener { v, insets ->
            val left: Int
            val right: Int
            val bottom: Int
            if (Build.VERSION.SDK_INT >= 30) {
                val bars = insets.getInsets(
                    android.view.WindowInsets.Type.systemBars())
                val ime = insets.getInsets(
                    android.view.WindowInsets.Type.ime())
                left = bars.left; right = bars.right
                bottom = maxOf(bars.bottom, ime.bottom)
            } else {
                @Suppress("DEPRECATION")
                left = insets.systemWindowInsetLeft
                @Suppress("DEPRECATION")
                right = insets.systemWindowInsetRight
                @Suppress("DEPRECATION")
                bottom = insets.systemWindowInsetBottom
            }
            v.setPadding(left, v.paddingTop, right,
                CfTheme.dp(context, BASE_BOTTOM_PADDING_DP) + bottom)
            insets
        }

        val root = FrameLayout(context).apply {
            tag = TAG_OVERLAY
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT)
            addView(scrim, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT))
            addView(sheet, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM))
            // Hardware back while focus is inside the sheet; the host
            // hook below remains the primary path (predictive back).
            isFocusable = true
            setOnKeyListener { _, keyCode, event ->
                keyCode == KeyEvent.KEYCODE_BACK &&
                    event.action == KeyEvent.ACTION_UP && onBackPressed()
            }
        }
        root.elevation = CfTheme.dp(context, 24).toFloat()
        overlay = root
        host.addView(root)
        root.bringToFront()
        root.requestApplyInsets()
        animateIn(root, sheet)
    }

    /** Remove the sheet now. Idempotent; safe when not showing. */
    fun dismiss() {
        val root = overlay ?: return
        overlay = null
        root.animate().cancel()
        (root.parent as? ViewGroup)?.removeView(root)
    }

    /**
     * Host back hook: call before the host's own back fallback.
     * Returns true (and closes the sheet) when showing, else false so
     * the host proceeds with its normal back handling.
     */
    fun onBackPressed(): Boolean {
        if (!isShowing) return false
        dismiss()
        return true
    }

    private fun rowView(p: CfTheme.Palette, index: Int, row: Row): View {
        val trailing = trailingView(p, row)
        val view: LinearLayout = if (row.iconRes != null) {
            // Always pass a trailing view (possibly empty) so the row
            // helper does not append its chevron.
            CfWidgets.row(context, p, row.iconRes,
                tint = if (row.danger) 3 else 0, title = row.title,
                subtitle = row.subtitle, trailing = trailing,
                danger = row.danger) {
                dismiss()
                row.onClick()
            }
        } else {
            LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(CfTheme.dp(context, 16), CfTheme.dp(context, 12),
                    CfTheme.dp(context, 16), CfTheme.dp(context, 12))
                minimumHeight = CfTheme.dp(context,
                    if (row.subtitle == null) 52 else 64)
                isClickable = true
                isFocusable = true
                foreground = CfWidgets.ripple(context, p, 0f)
                setOnClickListener {
                    dismiss()
                    row.onClick()
                }
                addView(LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    addView(CfTheme.text(context, row.title, 15f,
                        color = if (row.danger) p.error else p.onSurface))
                    if (row.subtitle != null) {
                        addView(CfTheme.text(context, row.subtitle, 13f,
                            color = p.onSurfaceVariant).apply {
                            maxLines = 2
                            ellipsize = TextUtils.TruncateAt.END
                            setPadding(0, CfTheme.dp(context, 2), 0, 0)
                        })
                    }
                }, LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                addView(trailing)
            }
        }
        view.tag = "$TAG_ROW_PREFIX$index"
        view.contentDescription = row.title
        if (!row.enabled) {
            // performClick/accessibility clicks ignore isClickable, so
            // drop the listener too: a disabled row is fully inert.
            // Order matters: setOnClickListener re-enables clickable.
            view.setOnClickListener(null)
            view.isClickable = false
            view.isFocusable = false
            view.foreground = null
            view.alpha = 0.38f
        }
        return view
    }

    /** Check and/or resident dot, dot first; empty spacer when neither. */
    private fun trailingView(p: CfTheme.Palette, row: Row): View {
        if (!row.trailingCheck && !row.residentDot) {
            return View(context).apply {
                layoutParams = LinearLayout.LayoutParams(0, 1)
            }
        }
        return LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(CfTheme.dp(context, 12), 0, 0, 0)
            if (row.residentDot) {
                addView(View(context).apply {
                    tag = TAG_DOT
                    contentDescription = "常驻"
                    background = CfTheme.oval(
                        if (p.dark) CfTheme.SUCCESS_LIFT else CfTheme.SUCCESS)
                    layoutParams = LinearLayout.LayoutParams(
                        CfTheme.dp(context, 8), CfTheme.dp(context, 8))
                })
            }
            if (row.trailingCheck) {
                if (row.residentDot) {
                    addView(View(context), LinearLayout.LayoutParams(
                        CfTheme.dp(context, 8), 1))
                }
                addView(CfWidgets.icon(context, R.drawable.ic_check,
                    if (row.danger) p.error else p.primary, 22).apply {
                    tag = TAG_CHECK
                    contentDescription = "已选中"
                })
            }
        }
    }

    /**
     * Entry slide-up + fade, duration scaled by the system animator
     * scale; scale 0 (animations off) shows the sheet immediately.
     * Starts on first layout so the sheet height is known and the
     * initial alpha-0 frame never flashes at rest position.
     */
    private fun animateIn(root: FrameLayout, sheet: View) {
        val scale = animatorScale()
        if (scale <= 0f) {
            root.alpha = 1f
            sheet.translationY = 0f
            return
        }
        root.alpha = 0f
        var started = false
        sheet.addOnLayoutChangeListener(object : View.OnLayoutChangeListener {
            override fun onLayoutChange(
                v: View, left: Int, top: Int, right: Int, bottom: Int,
                oldLeft: Int, oldTop: Int, oldRight: Int, oldBottom: Int,
            ) {
                if (started || v.height <= 0) return
                started = true
                v.removeOnLayoutChangeListener(this)
                if (overlay !== root) return // dismissed/replaced pre-layout
                sheet.translationY = v.height.toFloat()
                val duration = (ENTRY_MS * scale).toLong()
                    .coerceIn(1L, MAX_ENTRY_MS)
                root.animate().alpha(1f).setDuration(duration)
                    .setInterpolator(DecelerateInterpolator()).start()
                sheet.animate().translationY(0f).setDuration(duration)
                    .setInterpolator(DecelerateInterpolator()).start()
            }
        })
    }

    private fun animatorScale(): Float = try {
        Settings.Global.getFloat(context.contentResolver,
            Settings.Global.ANIMATOR_DURATION_SCALE, 1f)
    } catch (e: Exception) {
        1f
    }

    /** ScrollView whose measured height never exceeds [maxHeightPx]. */
    private class CappedScrollView(
        context: Context, private val maxHeightPx: Int,
    ) : ScrollView(context) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val capped = if (maxHeightPx > 0) {
                MeasureSpec.makeMeasureSpec(maxHeightPx, MeasureSpec.AT_MOST)
            } else {
                heightMeasureSpec
            }
            super.onMeasure(widthMeasureSpec, capped)
        }
    }

    /**
     * Topmost [FrameLayout] at or above [parent]. Two device bugs:
     * (1) a MATCH_PARENT overlay added to a vertical LinearLayout
     * (DashboardPage) is stacked after the page content, so
     * Gravity.BOTTOM lands below the visible area (off-screen);
     * (2) hosted inside the page frame (VaultPage), the activity
     * bottom tab bar -- a later sibling in the root backdrop --
     * renders over the sheet. Hosting in the root frame and adding
     * last puts the sheet above page and tab bar alike.
     */
    private fun overlayHost(parent: ViewGroup): ViewGroup {
        var host: ViewGroup = parent
        var v: View? = parent
        while (v != null) {
            // Highest app FrameLayout, but not the window decor or
            // android.R.id.content above it.
            if (v is FrameLayout && v.id != android.R.id.content &&
                v.parent is View) host = v
            v = v.parent as? View
        }
        return host
    }

    companion object {
        /** Whole-sheet cap: 85% of host height (landscape-safe). */
        const val MAX_SHEET_FRACTION = 0.85f

        /**
         * Scroll-area cap so grabber+title+scroll+padding stays
         * within [MAX_SHEET_FRACTION] of [basisPx]; never negative,
         * and a tiny basis still leaves a usable sliver.
         */
        fun maxScrollHeightPx(basisPx: Int, chromePx: Int): Int {
            if (basisPx <= 0) return 0
            val cap = (basisPx * MAX_SHEET_FRACTION).toInt() - chromePx
            return cap.coerceAtLeast(minOf(basisPx / 4, 48))
        }

        // View tags, stable for integrator/Robolectric lookups.
        const val TAG_OVERLAY = "cf-sheet-overlay"
        const val TAG_SCRIM = "cf-sheet-scrim"
        const val TAG_SHEET = "cf-sheet"
        const val TAG_GRABBER = "cf-sheet-grabber"
        const val TAG_SCROLL = "cf-sheet-scroll"
        const val TAG_ROW_PREFIX = "cf-sheet-row-"
        const val TAG_CHECK = "cf-sheet-check"
        const val TAG_DOT = "cf-sheet-dot"

        private const val BASE_BOTTOM_PADDING_DP = 8
        private const val ENTRY_MS = 260f
        private const val MAX_ENTRY_MS = 500L
    }
}
