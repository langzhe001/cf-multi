package io.github.cfmulti.cf_multi.ui

import android.graphics.Color
import io.github.cfmulti.cf_multi.R
import io.github.cfmulti.cf_multi.core.LoginState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Tokens exact from lib/theme.dart + widget tap paths. Not run locally
 *  (no Kotlin/Android toolchain on this host); CI runs Robolectric. */
@RunWith(RobolectricTestRunner::class)
class UiThemeTest {

    @Test
    fun tokensMatchThemeDart() {
        assertEquals(0xFFEBF1FE.toInt(), CfTheme.MIST_TOP)
        assertEquals(0xFFF6F7FC.toInt(), CfTheme.MIST_BOTTOM)
        assertEquals(0xFF1E232E.toInt(), CfTheme.INK)
        assertEquals(0xFF1D222C.toInt(), CfTheme.NIGHT_TOP)
        assertEquals(0xFF1B1C23.toInt(), CfTheme.NIGHT_BOTTOM)
        assertEquals(0xFFE6E9F0.toInt(), CfTheme.PAPER)
        assertEquals(0xFF4B67B4.toInt(), CfTheme.ACCENT)
        assertEquals(0xFF97B1F0.toInt(), CfTheme.ACCENT_DARK)
        assertEquals(0xFFDEE8FF.toInt(), CfTheme.ACCENT_CONTAINER)
        assertEquals(8, CfTheme.IDENTITY.size)
        assertEquals(8, CfTheme.ON_IDENTITY.size)
        assertEquals(0xFFDAECFF.toInt(), CfTheme.IDENTITY[0])
        assertEquals(0xFF173F65.toInt(), CfTheme.ON_IDENTITY[0])
        assertEquals(8, CfTheme.AVATAR_CHOICES.size)
        assertEquals(0xFF4B67B4.toInt(), CfTheme.AVATAR_CHOICES[0])
        assertEquals(20f, CfTheme.RADIUS_LG)
        assertEquals(28f, CfTheme.RADIUS_XL)
        assertEquals(16, CfTheme.GUTTER)
    }

    @Test
    fun palettesResolveLightAndDark() {
        val light = CfTheme.palette(dark = false)
        assertEquals(CfTheme.ACCENT, light.primary)
        assertEquals(Color.WHITE, light.onPrimary)
        assertEquals(0xB3, Color.alpha(light.cardFill)) // white 70% glass
        val dark = CfTheme.palette(dark = true)
        assertEquals(CfTheme.ACCENT_DARK, dark.primary)
        assertEquals(CfTheme.PAPER, dark.onSurface)
        assertEquals(0x0F, Color.alpha(dark.cardFill)) // white 6% glass
    }

    @Test
    fun navFillOpaqueAndFollowsTheme() {
        val light = CfTheme.palette(dark = false)
        val dark = CfTheme.palette(dark = true)
        // Alpha FF both themes: scrolled text must not show through.
        assertEquals(0xFF, Color.alpha(light.navFill))
        assertEquals(0xFF, Color.alpha(dark.navFill))
        assertEquals(CfTheme.MIST_LOWEST, light.navFill)
        assertEquals(CfTheme.NIGHT_CONTAINER, dark.navFill)
        // Dark capsule is a dark base, selected pill stays readable.
        assertTrue(Color.red(dark.navFill) < 0x60)
        assertTrue(Color.red(dark.primaryContainer) < 0x60)
        assertTrue(Color.red(dark.onPrimaryContainer) > 0xC0)
        assertTrue(Color.red(light.navFill) > 0xE0)
        assertEquals(120, CfTheme.BOTTOM_BAR_CLEARANCE_DP)
    }

    @Test
    fun identityDiscsResolvePerTheme() {
        val light = CfTheme.palette(dark = false)
        val dark = CfTheme.palette(dark = true)
        for (tint in 0 until 8) {
            val (lBg, lFg) = CfTheme.identity(light, tint)
            val (dBg, dFg) = CfTheme.identity(dark, tint)
            assertEquals(CfTheme.IDENTITY[tint], lBg)
            assertEquals(CfTheme.ON_IDENTITY[tint], lFg)
            assertEquals(CfTheme.IDENTITY_DARK[tint], dBg)
            assertEquals(CfTheme.ON_IDENTITY_DARK[tint], dFg)
            // Dark container is deep, glyph is lifted.
            assertTrue(Color.red(dBg) < 0x70)
            assertTrue(Color.red(dFg) > 0x90)
        }
        // Tint wraps like the old mod indexing.
        assertEquals(CfTheme.identity(light, 0),
            CfTheme.identity(light, 8))
    }

    @Test
    fun loginChipsCarryExactLabels() {
        val activity = UiTestSupport.activity()
        val p = CfTheme.palette(false)
        val expected = mapOf(
            LoginState.UNKNOWN to "未检测",
            LoginState.LOGIN_PENDING to "未检测",
            LoginState.ERROR to "未检测",
            LoginState.LOGGED_OUT to "未登录",
            LoginState.LOGGED_IN to "已登录",
            LoginState.EXPIRED to "失效需重登",
        )
        expected.forEach { (state, label) ->
            val chip = CfWidgets.loginChip(activity, p, state)
            assertNotNull("chip for $state",
                UiTestSupport.findText(chip, label))
        }
    }

    @Test
    fun switchTogglesOnTap() {
        val activity = UiTestSupport.activity()
        var value: Boolean? = null
        val switch = CfSwitch(activity, CfTheme.palette(false),
            checked = false) { value = it }
        activity.setContentView(switch)
        assertFalse(switch.isChecked)
        assertTrue(switch.performClick())
        assertTrue(switch.isChecked)
        assertEquals(true, value)
        assertTrue(switch.performClick())
        assertFalse(switch.isChecked)
        assertEquals(false, value)
    }

    @Test
    fun segmentedSelectsOnTap() {
        val activity = UiTestSupport.activity()
        var selected = 0
        val control = CfWidgets.segmented(activity, CfTheme.palette(false),
            listOf(
                Triple(0, R.drawable.ic_phone, "跟随系统"),
                Triple(1, R.drawable.ic_light_mode, "浅色"),
                Triple(2, R.drawable.ic_dark_mode, "深色"),
            ), selected = 0) { selected = it }
        activity.setContentView(control)
        val dark = UiTestSupport.findByTag(control, "segment-2")
        assertNotNull(dark)
        assertTrue(dark!!.performClick())
        assertEquals(2, selected)
    }

    @Test
    fun dashboardUrlAllowlist() {
        assertTrue(isAllowedDashboardUrl("https://dash.cloudflare.com/"))
        assertTrue(isAllowedDashboardUrl("https://cloudflare.com/"))
        assertTrue(isAllowedDashboardUrl("https://a.b.cloudflare.com/x"))
        assertFalse(isAllowedDashboardUrl("http://dash.cloudflare.com/"))
        assertFalse(isAllowedDashboardUrl("https://evilcloudflare.com/"))
        assertFalse(isAllowedDashboardUrl("https://cloudflare.com.evil.com/"))
        assertFalse(isAllowedDashboardUrl("https://user@dash.cloudflare.com/"))
        assertFalse(isAllowedDashboardUrl(""))
        assertFalse(isAllowedDashboardUrl("dash.cloudflare.com"))
    }

    @Test
    fun groupedCardSectionAndRowBuild() {
        val activity = UiTestSupport.activity()
        val p = CfTheme.palette(false)
        val card = CfTheme.card(activity, p)
        card.addView(CfWidgets.row(activity, p, R.drawable.ic_cloud,
            tint = 0, title = "CF Multi", subtitle = "说明") {})
        card.addView(CfTheme.divider(activity, p))
        val section = CfTheme.sectionTitle(activity, p, "关于")
        assertNotNull(UiTestSupport.findText(card, "CF Multi"))
        assertNotNull(UiTestSupport.findText(section, "关于"))
        val header = CfTheme.pageHeader(activity, p, "账号")
        assertNotNull(UiTestSupport.findText(header, "账号"))
    }
}
