package io.github.cfmulti.cf_multi.ui

import android.app.Activity
import android.os.Looper
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import io.github.cfmulti.cf_multi.R
import io.github.cfmulti.cf_multi.core.Account
import io.github.cfmulti.cf_multi.core.InMemoryKvStore
import io.github.cfmulti.cf_multi.core.TotpAlgorithm
import io.github.cfmulti.cf_multi.core.VaultEntry
import io.github.cfmulti.cf_multi.core.VaultGateAvailability
import io.github.cfmulti.cf_multi.core.VaultStore
import io.github.cfmulti.cf_multi.core.VaultUnlockGate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * Vault add-credential form regressions (device bugs): TOTP digits /
 * algorithm segmented controls stuck after switching away from the
 * initial option, dialog content taller than the page, and the
 * 基本信息 / 附加信息 section split. Also sweeps the other segmented
 * hosts (theme, open-page mode) for round-trip selection.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class VaultFormTest {

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun segment(root: View, value: Int): View =
        UiTestSupport.walk(root).first { it.tag == "segment-$value" }

    @Test
    fun segmentedRoundTripsEveryOption() {
        val activity = UiTestSupport.activity()
        val p = CfTheme.palette(false)

        // Digits shape: initial 6 must stay tappable after 8.
        val digitsSeen = mutableListOf<Int>()
        val digits = CfWidgets.segmented(activity, p, listOf(
            Triple(6, R.drawable.ic_key, "6 位"),
            Triple(8, R.drawable.ic_key, "8 位"),
        ), selected = 6) { digitsSeen.add(it) }
        assertTrue(segment(digits, 6).isSelected)
        segment(digits, 8).performClick()
        assertTrue(segment(digits, 8).isSelected)
        assertFalse(segment(digits, 6).isSelected)
        segment(digits, 6).performClick() // was stuck here
        assertTrue(segment(digits, 6).isSelected)
        segment(digits, 6).performClick() // re-tap: no duplicate notify
        segment(digits, 8).performClick()
        assertEquals(listOf(8, 6, 8), digitsSeen)

        // Algorithm shape: SHA1 -> SHA256 -> SHA512 -> SHA1.
        val algoSeen = mutableListOf<Int>()
        val algo = CfWidgets.segmented(activity, p, listOf(
            Triple(0, R.drawable.ic_lock, "SHA1"),
            Triple(1, R.drawable.ic_lock, "SHA256"),
            Triple(2, R.drawable.ic_lock, "SHA512"),
        ), selected = 0) { algoSeen.add(it) }
        segment(algo, 1).performClick()
        segment(algo, 2).performClick()
        segment(algo, 0).performClick() // was stuck here
        assertTrue(segment(algo, 0).isSelected)
        assertEquals(listOf(1, 2, 0), algoSeen)

        // Sweep: theme (initial middle) and open-mode (initial last)
        // shapes round-trip too, without host rebuild.
        for (initial in 0..2) {
            val seen = mutableListOf<Int>()
            val control = CfWidgets.segmented(activity, p, listOf(
                Triple(0, R.drawable.ic_phone, "a"),
                Triple(1, R.drawable.ic_light_mode, "b"),
                Triple(2, R.drawable.ic_dark_mode, "c"),
            ), selected = initial) { seen.add(it) }
            for (target in listOf(0, 1, 2, initial)) {
                segment(control, target).performClick()
                assertTrue("initial=$initial target=$target",
                    segment(control, target).isSelected)
            }
            assertEquals(initial, seen.lastOrNull() ?: initial)
        }
    }

    @Test
    fun dialogCapPureLogic() {
        // Tall screen: fraction wins.
        assertEquals((1920 * 0.68f).toInt(),
            DialogCap.contentCapPx(1920, 0.68f, chromePx = 400))
        // Short screen / landscape: chrome fit wins, never off-screen.
        assertEquals(800 - 400,
            DialogCap.contentCapPx(800, 0.68f, chromePx = 400))
        // IME up: cap shrinks by the keyboard height.
        assertEquals(1920 - 400 - 900,
            DialogCap.contentCapPx(1920, 0.68f, chromePx = 400,
                imeBottomPx = 900))
        // Floor keeps a usable sliver but never exceeds the fraction.
        assertTrue(DialogCap.contentCapPx(500, 0.68f, chromePx = 490,
            minCapPx = 160) in 1..(500 * 0.68f).toInt())
        assertEquals(0, DialogCap.contentCapPx(0, 0.68f, chromePx = 400))
    }

    @Test
    fun longDialogContentScrollsUnderCapWithFixedChrome() {
        val activity = UiTestSupport.activity()
        val p = CfTheme.palette(false)
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            repeat(40) { i ->
                addView(TextView(activity).apply {
                    text = "字段$i"
                    setPadding(0, 40, 0, 40)
                })
            }
        }
        val dialog = CfDialogs.show(activity, p, "长表单", content,
            listOf(CfDialogs.Action("取消") { it.dismiss() },
                CfDialogs.Action("保存", primary = true) { it.dismiss() }))
        idle()
        val root = UiTestSupport.dialogRoot()
        UiTestSupport.layout(root)
        val scroll = UiTestSupport.findByTag(root,
            CfDialogs.TAG_DIALOG_SCROLL) as ScrollView
        val screenH = activity.resources.displayMetrics.heightPixels
        assertTrue(scroll.measuredHeight in
            1..(screenH * 0.68f).toInt())
        assertTrue(scroll.getChildAt(0).measuredHeight >
            scroll.measuredHeight)
        assertTrue(scroll.canScrollVertically(1))
        // Title and actions are fixed outside the scroll area.
        assertNotNull(UiTestSupport.findByTag(root,
            CfDialogs.TAG_DIALOG_TITLE))
        assertNotNull(UiTestSupport.findByTag(root,
            CfDialogs.TAG_DIALOG_ACTIONS))
        assertFalse(UiTestSupport.walk(scroll).any {
            it.tag == CfDialogs.TAG_DIALOG_ACTIONS
        })
        scroll.fullScroll(View.FOCUS_DOWN); idle()
        assertTrue(scroll.scrollY > 0)
        assertNotNull(UiTestSupport.findText(root, "字段39"))
        dialog.dismiss()
    }

    private class FakeGate : VaultUnlockGate {
        override fun availability(activity: Activity) =
            VaultGateAvailability.BIOMETRIC

        override fun authenticate(
            activity: Activity, title: String, subtitle: String,
            onResult: (success: Boolean, error: String?) -> Unit,
        ) = onResult(true, null)
    }

    @Test
    fun vaultFormSectionsAndSegmentedPersist() {
        val activity = UiTestSupport.activity()
        val vault = VaultStore(InMemoryKvStore())
        vault.markUnlocked()
        vault.upsert(VaultEntry(
            accountId = "acct-1",
            email = "user@example.com",
            password = "pw",
            totpSecret = "JBSWY3DPEHPK3PXP",
            digits = 6,
            algorithm = TotpAlgorithm.SHA1,
        ))
        val account = Account(
            id = "acct-1", label = "label",
            email = "user@example.com",
            createdAtMillis = 1L, updatedAtMillis = 1L, note = "备注名")
        val page = VaultPage(
            activity = activity,
            vault = vault,
            accountsProvider = { listOf(account) },
            paletteProvider = { CfTheme.palette(false) },
            unlockGate = FakeGate(),
        )
        activity.setContentView(page)
        idle(); UiTestSupport.layout(page)

        // 添加凭据 -> account sheet -> edit dialog.
        assertTrue(UiTestSupport.findByDescription(page, "添加凭据")!!.performClick())
        idle(); UiTestSupport.layout(page)
        val row = UiTestSupport.walk(page)
            .first { it.tag == "cf-sheet-row-0" }
        row.performClick()
        idle()
        assertTrue(UiTestSupport.latestDialog()!!.isShowing)
        val root = UiTestSupport.dialogRoot()
        UiTestSupport.layout(root)

        // Sections clearly separated, basic before additional.
        val basic = UiTestSupport.findByTag(root, "vault-form-基本信息")!!
        val extra = UiTestSupport.findByTag(root, "vault-form-附加信息")!!
        assertNotNull(UiTestSupport.findText(root, "基本信息"))
        assertNotNull(UiTestSupport.findText(root, "附加信息"))
        val order = UiTestSupport.walk(root)
        assertTrue(order.indexOf(basic) < order.indexOf(extra))
        assertNotNull(UiTestSupport.findText(root, "邮箱"))
        assertNotNull(UiTestSupport.findText(root, "TOTP 密钥"))

        // Digits 6 -> 8 -> 6 and algorithm SHA1 -> SHA512 -> SHA256,
        // then save: the round-tripped values persist.
        fun seg(value: Int, label: String): View =
            UiTestSupport.walk(root).first {
                it.tag == "segment-$value" &&
                    it.contentDescription == label
            }
        seg(8, "8 位").performClick()
        assertTrue(seg(8, "8 位").isSelected)
        seg(6, "6 位").performClick()
        assertTrue(seg(6, "6 位").isSelected)
        seg(2, "SHA512").performClick()
        seg(0, "SHA1").performClick()
        assertTrue(seg(0, "SHA1").isSelected)
        seg(1, "SHA256").performClick()

        assertTrue(UiTestSupport.clickText(root, "保存"))
        idle()
        val saved = vault.entryFor("acct-1")!!
        assertEquals(6, saved.digits)
        assertEquals(TotpAlgorithm.SHA256, saved.algorithm)
    }
}
