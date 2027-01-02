package io.github.cfmulti.cf_multi.ui

import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/** Native tools page: list/detail navigation, secret wipe, both
 *  themes. Not run locally (no Android SDK); CI runs Robolectric.
 *  Core logic is covered by core/DevToolsTest (plain JUnit). */
@RunWith(RobolectricTestRunner::class)
class ToolsPageTest {

    private fun page(dark: Boolean): ToolsPage {
        val activity = Robolectric.buildActivity(
            android.app.Activity::class.java).setup().get()
        return ToolsPage(activity) { CfTheme.palette(dark) }
    }

    private fun findByTag(root: View, tag: String): View? {
        if (root.tag == tag) return root
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) {
                findByTag(root.getChildAt(i), tag)?.let { return it }
            }
        }
        return null
    }

    private fun editTexts(root: View, out: MutableList<EditText>) {
        if (root is EditText) out.add(root)
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) {
                editTexts(root.getChildAt(i), out)
            }
        }
    }

    @Test
    fun listShowsAllTenTools() {
        val p = page(dark = false)
        for (id in listOf("password", "uuid", "hash", "codec", "jwt",
            "time", "json", "regex", "color", "cidr")) {
            assertNotNull("tool-$id", findByTag(p, "tool-$id"))
        }
        assertFalse(p.handleBack())
    }

    @Test
    fun detailOpensAndBackReturnsToList() {
        val p = page(dark = false)
        findByTag(p, "tool-password")!!.performClick()
        assertTrue(p.handleBack())
        assertNotNull(findByTag(p, "tool-jwt"))
        assertFalse(p.handleBack())
    }

    @Test
    fun clearSecretsWipesInputsAndReturnsToList() {
        val p = page(dark = true)
        findByTag(p, "tool-jwt")!!.performClick()
        val edits = mutableListOf<EditText>()
        editTexts(p, edits)
        assertTrue(edits.isNotEmpty())
        edits.forEach { it.setText("secret-value") }
        p.clearSecrets()
        assertNotNull(findByTag(p, "tool-password"))
        val after = mutableListOf<EditText>()
        editTexts(p, after)
        assertTrue(after.none { it.text.toString() == "secret-value" })
    }

    @Test
    fun darkThemeBuilds() {
        val p = page(dark = true)
        findByTag(p, "tool-color")!!.performClick()
        assertTrue(p.handleBack())
        assertEquals(View.VISIBLE, p.visibility)
        assertNotNull(RuntimeEnvironment.getApplication())
    }
}
