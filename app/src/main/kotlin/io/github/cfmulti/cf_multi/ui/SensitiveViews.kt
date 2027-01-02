package io.github.cfmulti.cf_multi.ui

import android.os.Build
import android.view.View
import android.widget.EditText

/**
 * Anti-overlay / anti-scraping hardening for sensitive surfaces:
 * - `filterTouchesWhenObscured`: taps are dropped while another app's
 *   window obscures this view (tapjacking / overlay phishing).
 * - `importantForAccessibility = NO`: accessibility services cannot
 *   read the secret text/input content. Tradeoff stated: screen
 *   readers also cannot read these fields; labels around them stay
 *   readable.
 * - Autofill opt-out (API 26+): no autofill service harvests or
 *   fills these fields.
 */
object SensitiveViews {
    fun harden(view: View): View {
        view.filterTouchesWhenObscured = true
        view.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        if (Build.VERSION.SDK_INT >= 26) {
            view.importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
        }
        if (view is EditText) {
            view.setAutofillHints()
        }
        return view
    }

    /** Harden a whole subtree (dialogs/sheets holding secrets). */
    fun hardenTree(root: View) {
        harden(root)
        if (root is android.view.ViewGroup) {
            for (i in 0 until root.childCount) {
                hardenTree(root.getChildAt(i))
            }
        }
    }
}
