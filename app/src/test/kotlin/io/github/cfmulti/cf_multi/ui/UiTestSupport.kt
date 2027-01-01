package io.github.cfmulti.cf_multi.ui

import android.app.Activity
import android.app.Dialog
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import io.github.cfmulti.cf_multi.core.LoginState
import org.robolectric.Robolectric
import org.robolectric.shadows.ShadowDialog

/** In-memory fakes mirroring lib/store.dart InMemory* semantics. */
class FakeAccountGateway(seed: List<AccountUi> = emptyList()) :
    AccountGateway {
    private val items = seed.toMutableList()
    private var active: String? = null
    private var counter = 0
    var failNext: Exception? = null

    private fun maybeFail() {
        failNext?.let { failNext = null; throw it }
    }

    override fun accounts(): List<AccountUi> =
        items.sortedBy { it.sortOrder }

    override fun byId(id: String): AccountUi? = items.firstOrNull { it.id == id }

    override fun activeAccountId(): String? = active

    override fun add(name: String, colorValue: Int, emailHint: String?,
                     cfAccountId: String?): AccountUi {
        maybeFail()
        val created = AccountUi(
            id = "acct-${counter++}", name = name.trim(),
            colorValue = colorValue, sortOrder = items.size,
            emailHint = emailHint?.trim()?.ifEmpty { null },
            cfAccountId = cfAccountId?.trim()?.ifEmpty { null },
        )
        items.add(created)
        return created
    }

    override fun update(account: AccountUi) {
        maybeFail()
        val i = items.indexOfFirst { it.id == account.id }
        if (i >= 0) items[i] = account
    }

    override fun delete(id: String) {
        maybeFail()
        items.removeAll { it.id == id }
        if (active == id) active = null
        renumber()
    }

    override fun reorder(orderedIds: List<String>) {
        maybeFail()
        val byId = items.associateBy { it.id }.toMutableMap()
        val next = orderedIds.mapNotNull { byId.remove(it) } +
            byId.values.sortedBy { it.sortOrder }
        items.clear()
        items.addAll(next)
        renumber()
    }

    override fun setActive(id: String?) {
        maybeFail()
        active = id
    }

    override fun search(query: String): List<AccountUi> {
        val q = query.trim().lowercase()
        if (q.isEmpty()) return accounts()
        return accounts().filter {
            it.name.lowercase().contains(q) ||
                (it.emailHint?.lowercase()?.contains(q) ?: false) ||
                (it.cfAccountId?.lowercase()?.contains(q) ?: false)
        }
    }

    fun seed(name: String, loginState: LoginState = LoginState.UNKNOWN,
             emailHint: String? = null,
             cfAccountId: String? = null): AccountUi =
        add(name, CfTheme.AVATAR_CHOICES[items.size % 8], emailHint,
            cfAccountId).also { created ->
            update(created.copy(loginState = loginState))
        }

    private fun renumber() {
        // Preserve current list order (reorder() already arranged items);
        // sorting by the old sortOrder here would undo every reorder.
        val ordered = items.toList()
        items.clear()
        items.addAll(ordered.mapIndexed { i, a -> a.copy(sortOrder = i) })
    }
}

class FakeSettingsGateway(initial: SettingsUi = SettingsUi()) :
    SettingsGateway {
    private var current = initial
    var failNext: Exception? = null
    override fun settings(): SettingsUi = current
    override fun update(settings: SettingsUi) {
        failNext?.let { failNext = null; throw it }
        current = settings
    }
}

object UiTestSupport {
    fun activity(): Activity =
        Robolectric.buildActivity(Activity::class.java).setup().get()

    fun layout(root: View) {
        root.measure(
            View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(1920, View.MeasureSpec.EXACTLY))
        root.layout(0, 0, 1080, 1920)
    }

    fun walk(root: View, out: MutableList<View> = mutableListOf()): List<View> {
        out.add(root)
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) walk(root.getChildAt(i), out)
        }
        return out
    }

    fun texts(root: View): List<String> =
        walk(root).filterIsInstance<TextView>().map { it.text.toString() }

    fun findText(root: View, text: String): TextView? =
        walk(root).filterIsInstance<TextView>()
            .firstOrNull { it.text.toString() == text }

    fun findTextContaining(root: View, part: String): TextView? =
        walk(root).filterIsInstance<TextView>()
            .firstOrNull { it.text.toString().contains(part) }

    fun findByTag(root: View, tag: String): View? =
        walk(root).firstOrNull { it.tag == tag }

    fun findByDescription(root: View, description: String): View? =
        walk(root).firstOrNull { it.contentDescription == description }

    fun findAllByDescription(root: View, description: String): List<View> =
        walk(root).filter { it.contentDescription == description }

    /** Click the nearest clickable ancestor of the labelled text. */
    fun clickText(root: View, text: String): Boolean {
        var view: View? = findText(root, text) ?: return false
        while (view != null) {
            if (view.isClickable) return view.performClick()
            view = view.parent as? View
        }
        return false
    }

    fun latestDialog(): Dialog? = ShadowDialog.getLatestDialog()

    fun dialogRoot(): View =
        latestDialog()?.window?.decorView
            ?: error("no dialog showing")
}
