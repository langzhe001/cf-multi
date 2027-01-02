package io.github.cfmulti.cf_multi.ui

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView

/**
 * Design tokens ported 1:1 from the Flutter reference `lib/theme.dart`
 * (`CfTokens`, "雾蓝玻璃 / Mist Glass", distilled from dsh) and
 * `docs/ui-style.md`. Hand-built low-saturation palette, mist-blue
 * gradient page, translucent white glass cards with hairline borders,
 * deep-ink text, one restrained accent, five-step radius ladder,
 * 16dp page gutter, system sans with only 400/600 weights.
 *
 * Pure Views: no Compose / appcompat / material. Every helper builds
 * plain framework views programmatically.
 */
object CfTheme {

    // Light: morning mist. (theme.dart CfTokens, verbatim ARGB)
    const val MIST_TOP = 0xFFEBF1FE.toInt()
    const val MIST_BOTTOM = 0xFFF6F7FC.toInt()
    const val MIST = 0xFFF0F4FD.toInt()
    const val MIST_LOWEST = 0xFFFBFCFF.toInt()
    const val MIST_LOW = 0xFFF6F9FE.toInt()
    const val MIST_CONTAINER = 0xFFEEF1F9.toInt()
    const val MIST_HIGH = 0xFFE7EBF4.toInt()
    const val MIST_HIGHEST = 0xFFDFE4EE.toInt()
    const val INK = 0xFF1E232E.toInt()
    const val INK_MUTED = 0xFF4F5562.toInt()
    const val INK_FAINT = 0xFF646974.toInt()
    const val INK_GHOST = 0xFFA1A5AC.toInt()
    const val OUTLINE_LIGHT = 0xFF7E838D.toInt()
    const val RULE_LIGHT = 0xFFDCE0E8.toInt()
    const val SHADOW_INK = 0xFF0B152D.toInt()

    // Dark: deep-sea slate, never pure black.
    const val NIGHT_TOP = 0xFF1D222C.toInt()
    const val NIGHT_BOTTOM = 0xFF1B1C23.toInt()
    const val NIGHT = 0xFF1C1F28.toInt()
    const val NIGHT_LOWEST = 0xFF14171E.toInt()
    const val NIGHT_LOW = 0xFF232730.toInt()
    const val NIGHT_CONTAINER = 0xFF272C36.toInt()
    const val NIGHT_HIGH = 0xFF2D323C.toInt()
    const val NIGHT_HIGHEST = 0xFF343944.toInt()
    const val PAPER = 0xFFE6E9F0.toInt()
    const val PAPER_MUTED = 0xFFB6BBC5.toInt()
    const val PAPER_FAINT = 0xFF9A9EA9.toInt()
    const val OUTLINE_DARK = 0xFF737781.toInt()
    const val RULE_DARK = 0xFF343841.toInt()

    // Accent (dsh default mist-blue seed) + slate secondary + dusk tertiary.
    const val ACCENT = 0xFF4B67B4.toInt()
    const val ACCENT_PRESSED = 0xFF3D569D.toInt()
    const val ACCENT_CONTAINER = 0xFFDEE8FF.toInt()
    const val ON_ACCENT_CONTAINER = 0xFF213262.toInt()
    const val ACCENT_DARK = 0xFF97B1F0.toInt()
    const val ON_ACCENT_DARK = 0xFF121C34.toInt()
    const val ACCENT_CONTAINER_DARK = 0xFF2E3C5F.toInt()
    const val ON_ACCENT_CONTAINER_DARK = 0xFFD8E1F6.toInt()
    const val SLATE = 0xFF545E6F.toInt()
    const val SLATE_CONTAINER = 0xFFE2E6F0.toInt()
    const val SLATE_LIFT = 0xFFB3BED2.toInt()
    const val DUSK = 0xFF6B578F.toInt()
    const val DUSK_CONTAINER = 0xFFECE5FB.toInt()
    const val ON_DUSK_CONTAINER = 0xFF3B2C54.toInt()

    // Semantic status (fixed hues; meaning must not drift with accent).
    const val SUCCESS = 0xFF337250.toInt()
    const val SUCCESS_CONTAINER = 0xFFD9F0E1.toInt()
    const val ON_SUCCESS_CONTAINER = 0xFF1E4630.toInt()
    const val WARNING = 0xFF936123.toInt()
    const val WARNING_CONTAINER = 0xFFF9E9CE.toInt()
    const val ON_WARNING_CONTAINER = 0xFF543A12.toInt()
    const val DANGER = 0xFFA54743.toInt()
    const val DANGER_CONTAINER = 0xFFFFE2E0.toInt()
    const val ON_DANGER_CONTAINER = 0xFF642724.toInt()
    const val DANGER_LIFT = 0xFFE69089.toInt()
    const val DANGER_CONTAINER_DARK = 0xFF542C29.toInt()
    const val ON_DANGER_CONTAINER_DARK = 0xFFF8D9D7.toInt()
    const val SUCCESS_LIFT = 0xFF8BCCA6.toInt()
    const val SUCCESS_CONTAINER_DARK = 0xFF233F2F.toInt()
    const val WARNING_LIFT = 0xFFE6BD7C.toInt()
    const val WARNING_CONTAINER_DARK = 0xFF4C371D.toInt()

    /** Eight fixed identity pairs (pastel container + deep glyph). */
    val IDENTITY = intArrayOf(
        0xFFDAECFF.toInt(), // 晴蓝
        0xFFE9E6FF.toInt(), // 薰衣
        0xFFF9E1F3.toInt(), // 藕荷
        0xFFFFE2E0.toInt(), // 珊瑚
        0xFFF8E6D1.toInt(), // 麦黄
        0xFFE0EFD8.toInt(), // 苔绿
        0xFFD3F1E9.toInt(), // 薄荷
        0xFFD1F0F8.toInt(), // 湖青
    )
    /** Dark identity pairs: deep tinted container + lifted glyph, so
     *  icon discs do not glow pastel against the night surfaces. */
    val IDENTITY_DARK = intArrayOf(
        0xFF27405E.toInt(), // 晴蓝
        0xFF38335C.toInt(), // 薰衣
        0xFF4C2C46.toInt(), // 藕荷
        0xFF552E2E.toInt(), // 珊瑚
        0xFF4F3A1C.toInt(), // 麦黄
        0xFF2C4224.toInt(), // 苔绿
        0xFF1E443C.toInt(), // 薄荷
        0xFF1E404E.toInt(), // 湖青
    )
    val ON_IDENTITY_DARK = intArrayOf(
        0xFFA9CFF5.toInt(),
        0xFFC6BFF2.toInt(),
        0xFFF0BFE2.toInt(),
        0xFFF5C0BC.toInt(),
        0xFFF2D3A0.toInt(),
        0xFFB9DCA6.toInt(),
        0xFF9FE3D2.toInt(),
        0xFF9ADCF0.toInt(),
    )
    val ON_IDENTITY = intArrayOf(
        0xFF173F65.toInt(),
        0xFF3E3463.toInt(),
        0xFF562B4E.toInt(),
        0xFF602A2A.toInt(),
        0xFF563500.toInt(),
        0xFF2A4618.toInt(),
        0xFF00483D.toInt(),
        0xFF004552.toInt(),
    )

    /** Saturated avatar choices; stored in Account.colorValue. */
    val AVATAR_CHOICES = intArrayOf(
        0xFF4B67B4.toInt(),
        0xFF236185.toInt(),
        0xFF726291.toInt(),
        0xFF34766F.toInt(),
        0xFF97464F.toInt(),
        0xFF90561A.toInt(),
        0xFF336F43.toInt(),
        0xFF6A499B.toInt(),
    )

    // Radius ladder (dsh AppShape): xs/sm/md/lg/xl + pill.
    const val RADIUS_XS = 6f
    const val RADIUS_SM = 10f
    const val RADIUS_MD = 14f
    const val RADIUS_LG = 20f
    const val RADIUS_XL = 28f

    // Spacing (dsh AppSpace): 4-based, 16 page gutter, 24 between groups.
    const val GUTTER = 16
    const val GROUP_GAP = 24
    const val CARD_PADDING = 16

    /** Bottom-bar clearance for scroll content: bar height (~66dp:
     *  6+6 padding, 7+7 item padding, 22 icon, 2 gap, ~17 label)
     *  + 16dp bottom margin + breathing room. The bar is opaque, so
     *  this only guarantees the last row can scroll fully clear. */
    const val BOTTOM_BAR_CLEARANCE_DP = 120

    // Settings row geometry (dsh SettingsMetrics).
    const val ICON_DISC_DP = 32
    const val ICON_GLYPH_DP = 18
    const val ICON_TEXT_GAP = 12
    const val DIVIDER_INDENT = 60

    // THEME-DECISION-BEGIN (pure, no Android deps; harness-extractable)
    /** What a theme-mode / system-night change must do to the shell. */
    enum class ThemeAction { NO_OP, REBUILD_SHELL }

    /**
     * Effective dark state for a stored theme mode
     * (0 = follow system, 1 = light, 2 = dark; anything else is
     * treated as follow-system, matching the persisted clamp).
     */
    fun resolveDark(modeIndex: Int, systemNight: Boolean): Boolean =
        when (modeIndex) {
            1 -> false
            2 -> true
            else -> systemNight
        }

    /**
     * A switch that does not flip the effective palette (e.g.
     * follow-system-in-light -> light) must not rebuild anything:
     * rebuilding the shell for a no-op switch is what tore down
     * resident pages (and crashed on retained views) for no visual
     * change. [appliedDark] null (nothing built yet) always builds.
     */
    fun themeAction(appliedDark: Boolean?, newDark: Boolean): ThemeAction =
        if (appliedDark == newDark) ThemeAction.NO_OP
        else ThemeAction.REBUILD_SHELL
    // THEME-DECISION-END

    fun palette(dark: Boolean): Palette = if (dark) DARK else LIGHT

    val LIGHT = Palette(
        dark = false,
        gradientTop = MIST_TOP, gradientBottom = MIST_BOTTOM,
        surface = MIST, surfaceLowest = MIST_LOWEST, surfaceLow = MIST_LOW,
        surfaceContainer = MIST_CONTAINER, surfaceHigh = MIST_HIGH,
        surfaceHighest = MIST_HIGHEST,
        onSurface = INK, onSurfaceVariant = INK_MUTED, faint = INK_FAINT,
        ghost = INK_GHOST,
        primary = ACCENT, onPrimary = Color.WHITE,
        primaryContainer = ACCENT_CONTAINER,
        onPrimaryContainer = ON_ACCENT_CONTAINER,
        secondary = SLATE, secondaryContainer = SLATE_CONTAINER,
        tertiary = DUSK, tertiaryContainer = DUSK_CONTAINER,
        onTertiaryContainer = ON_DUSK_CONTAINER,
        error = DANGER, onError = 0xFFFDF9F8.toInt(),
        errorContainer = DANGER_CONTAINER,
        onErrorContainer = ON_DANGER_CONTAINER,
        successContainer = SUCCESS_CONTAINER,
        onSuccessContainer = ON_SUCCESS_CONTAINER,
        warningContainer = WARNING_CONTAINER,
        onWarningContainer = ON_WARNING_CONTAINER,
        outline = OUTLINE_LIGHT, hairline = RULE_LIGHT,
        // Glass card: white 70% + ink 8% hairline (theme.dart cardTheme).
        cardFill = Color.argb(0xB3, 0xFF, 0xFF, 0xFF),
        cardBorder = withAlpha(SHADOW_INK, 0.08f),
        inputFill = Color.argb(0x9E, 0xFF, 0xFF, 0xFF), // white 62%
        // Opaque (alpha FF): translucent nav let scrolled body text
        // show through and overlap the labels (device feedback).
        navFill = MIST_LOWEST,
        navStroke = withAlpha(OUTLINE_LIGHT, 0.45f),
        snackFill = INK, snackText = PAPER,
        dialogFill = MIST_LOW,
    )

    val DARK = Palette(
        dark = true,
        gradientTop = NIGHT_TOP, gradientBottom = NIGHT_BOTTOM,
        surface = NIGHT, surfaceLowest = NIGHT_LOWEST, surfaceLow = NIGHT_LOW,
        surfaceContainer = NIGHT_CONTAINER, surfaceHigh = NIGHT_HIGH,
        surfaceHighest = NIGHT_HIGHEST,
        onSurface = PAPER, onSurfaceVariant = PAPER_MUTED, faint = PAPER_FAINT,
        ghost = PAPER_FAINT,
        primary = ACCENT_DARK, onPrimary = ON_ACCENT_DARK,
        primaryContainer = ACCENT_CONTAINER_DARK,
        onPrimaryContainer = ON_ACCENT_CONTAINER_DARK,
        secondary = SLATE_LIFT,
        secondaryContainer = Color.argb(0x17, 0xFF, 0xFF, 0xFF),
        tertiary = 0xFFBEAEDE.toInt(),
        tertiaryContainer = 0xFF3E3451.toInt(),
        onTertiaryContainer = 0xFFE4DDF3.toInt(),
        error = DANGER_LIFT, onError = 0xFF331513.toInt(),
        errorContainer = DANGER_CONTAINER_DARK,
        onErrorContainer = ON_DANGER_CONTAINER_DARK,
        successContainer = SUCCESS_CONTAINER_DARK,
        onSuccessContainer = SUCCESS_LIFT,
        warningContainer = WARNING_CONTAINER_DARK,
        onWarningContainer = WARNING_LIFT,
        outline = OUTLINE_DARK, hairline = RULE_DARK,
        // Glass card: white 6% + white 10% hairline.
        cardFill = Color.argb(0x0F, 0xFF, 0xFF, 0xFF),
        cardBorder = Color.argb(0x1A, 0xFF, 0xFF, 0xFF),
        inputFill = Color.argb(0x0F, 0xFF, 0xFF, 0xFF),
        // Opaque dark base, one step above the night surface so the
        // capsule reads as a raised bar, never a light-grey slab.
        navFill = NIGHT_CONTAINER,
        navStroke = withAlpha(OUTLINE_DARK, 0.55f),
        snackFill = PAPER, snackText = INK,
        dialogFill = NIGHT_LOW,
    )

    /** Identity disc pair for [tint] in the palette's theme. */
    fun identity(palette: Palette, tint: Int): Pair<Int, Int> {
        val i = tint.mod(IDENTITY.size)
        return if (palette.dark) IDENTITY_DARK[i] to ON_IDENTITY_DARK[i]
        else IDENTITY[i] to ON_IDENTITY[i]
    }

    fun withAlpha(color: Int, alpha: Float): Int =
        Color.argb((alpha * 255).toInt().coerceIn(0, 255),
            Color.red(color), Color.green(color), Color.blue(color))

    /** Resolved light/dark role colours (theme.dart ColorSchemes). */
    data class Palette(
        val dark: Boolean,
        val gradientTop: Int, val gradientBottom: Int,
        val surface: Int, val surfaceLowest: Int, val surfaceLow: Int,
        val surfaceContainer: Int, val surfaceHigh: Int,
        val surfaceHighest: Int,
        val onSurface: Int, val onSurfaceVariant: Int, val faint: Int,
        val ghost: Int,
        val primary: Int, val onPrimary: Int,
        val primaryContainer: Int, val onPrimaryContainer: Int,
        val secondary: Int, val secondaryContainer: Int,
        val tertiary: Int, val tertiaryContainer: Int,
        val onTertiaryContainer: Int,
        val error: Int, val onError: Int,
        val errorContainer: Int, val onErrorContainer: Int,
        val successContainer: Int, val onSuccessContainer: Int,
        val warningContainer: Int, val onWarningContainer: Int,
        val outline: Int, val hairline: Int,
        val cardFill: Int, val cardBorder: Int,
        val inputFill: Int, val navFill: Int, val navStroke: Int,
        val snackFill: Int, val snackText: Int,
        val dialogFill: Int,
    )

    // ---- view helpers (INTERFACES: dp/card/row/chip/switch/...) ----

    fun dp(context: Context, value: Float): Int =
        TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP, value, context.resources.displayMetrics,
        ).toInt()

    fun dp(context: Context, value: Int): Int = dp(context, value.toFloat())

    fun rounded(fill: Int, radiusDp: Float, context: Context,
                strokeColor: Int? = null, strokeDp: Float = 1f): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(context, radiusDp).toFloat()
            setColor(fill)
            if (strokeColor != null) setStroke(dp(context, strokeDp), strokeColor)
        }

    fun oval(fill: Int, strokeColor: Int? = null, strokeDp: Float = 1f,
             context: Context? = null): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(fill)
            if (strokeColor != null && context != null) {
                setStroke(dp(context, strokeDp), strokeColor)
            }
        }

    /** Glass grouped card: radius-lg, hairline border, no elevation. */
    fun card(context: Context, palette: Palette): LinearLayout =
        LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(palette.cardFill, RADIUS_LG, context,
                palette.cardBorder)
            clipToOutline = true
        }

    /** Group label above a card: 12sp w600 muted, letter-spacing 0.4. */
    fun sectionTitle(context: Context, palette: Palette, title: String,
                     subtitle: String? = null): LinearLayout =
        LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(context, GUTTER), dp(context, GROUP_GAP),
                dp(context, GUTTER), dp(context, 8))
            addView(text(context, title, 12f, semibold = true,
                color = palette.onSurfaceVariant).apply {
                letterSpacing = 0.033f // ~0.4dp at 12sp
            })
            if (subtitle != null) {
                addView(text(context, subtitle, 13f,
                    color = palette.onSurfaceVariant).apply {
                    setPadding(0, dp(context, 2), 0, 0)
                })
            }
        }

    /** Page header: 20sp w600 title left, optional action views right. */
    fun pageHeader(context: Context, palette: Palette, title: String,
                   actions: List<View> = emptyList()): LinearLayout =
        LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(context, GUTTER), dp(context, 12),
                dp(context, 8), dp(context, 8))
            addView(text(context, title, 20f, semibold = true,
                color = palette.onSurface),
                LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            actions.forEach { addView(it) }
        }

    /** Hairline divider inset to the text start (60dp) inside a card. */
    fun divider(context: Context, palette: Palette,
                indentDp: Int = DIVIDER_INDENT): View =
        View(context).apply {
            setBackgroundColor(palette.hairline)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(context, 1)).apply {
                marginStart = dp(context, indentDp)
                marginEnd = dp(context, GUTTER)
            }
        }

    fun text(context: Context, value: String, sizeSp: Float,
             semibold: Boolean = false, color: Int): TextView =
        TextView(context).apply {
            text = value
            textSize = sizeSp
            setTextColor(color)
            typeface = if (semibold) CfWidgets.semibold() else Typeface.DEFAULT
            includeFontPadding = false
            setLineSpacing(0f, 1.4f)
        }

    /** Small semantic chip (radius-sm, 12sp w600), e.g. login state. */
    fun chip(context: Context, palette: Palette, label: String,
             fill: Int, fg: Int, iconRes: Int? = null,
             bordered: Boolean = false): LinearLayout =
        LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = rounded(fill, RADIUS_SM, context,
                if (bordered) palette.hairline else null)
            setPadding(dp(context, 8), dp(context, 3),
                dp(context, 8), dp(context, 3))
            if (iconRes != null) {
                addView(CfWidgets.icon(context, iconRes, fg, 13))
                addView(View(context), LinearLayout.LayoutParams(
                    dp(context, 4), 1))
            }
            addView(text(context, label, 12f, semibold = true, color = fg))
        }
}
