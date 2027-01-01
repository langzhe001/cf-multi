package io.github.cfmulti.cf_multi.ui

import android.app.Activity
import android.text.Editable
import android.text.InputType
import android.text.TextUtils
import android.text.TextWatcher
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import io.github.cfmulti.cf_multi.R

/**
 * Account list (lib/pages/account_list_page.dart): search, add / rename /
 * delete (long-press menu), reorder mode (up/down buttons + long-press
 * drag handle), avatar colour, login-state chip, tap to open, fast-switch
 * button that only marks the active account. Copy is verbatim Chinese
 * from the Dart page.
 */
class AccountListPage(
    private val activity: Activity,
    private val gateway: AccountGateway,
    private val paletteProvider: () -> CfTheme.Palette,
    private val onOpenAccount: (AccountUi) -> Unit,
    /** Wipe the isolated profile before the record is deleted; if it
     *  throws, the record stays (main.dart onDeleteAccountData). */
    private val onDeleteAccountData: ((AccountUi) -> Unit)? = null,
) : FrameLayout(activity) {

    private var query: String = ""

    /** Search text, so the host can preserve it across a theme rebuild. */
    var searchQuery: String
        get() = query
        set(value) { query = value }
    private var reorderMode: Boolean = false
    private var opening: Boolean = false

    private lateinit var headerActions: LinearLayout
    private lateinit var searchField: EditText
    private lateinit var clearSearch: FrameLayout
    private lateinit var reorderHint: LinearLayout
    private lateinit var listColumn: LinearLayout
    private lateinit var scrollView: ScrollView

    private val palette: CfTheme.Palette get() = paletteProvider()

    init {
        rebuildAll()
    }

    /** Rebuild chrome + list (theme change / external mutation). */
    fun refresh() = rebuildAll()

    private fun rebuildAll() {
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

        headerActions = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        column.addView(CfTheme.pageHeader(activity, p, "账号",
            listOf(headerActions)))

        // Search field with prefix icon + clear button.
        val searchWrap = FrameLayout(activity)
        searchField = CfWidgets.input(activity, p,
            "搜索账号名称、邮箱或 Account ID", initial = query,
            inputType = InputType.TYPE_CLASS_TEXT).apply {
            tag = TAG_SEARCH
            setPadding(CfTheme.dp(activity, 44), CfTheme.dp(activity, 14),
                CfTheme.dp(activity, 44), CfTheme.dp(activity, 14))
            setSelection(text.length)
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int,
                                               b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int,
                                           b: Int, c: Int) {}
                override fun afterTextChanged(s: Editable?) {
                    val value = s?.toString() ?: ""
                    if (value == query) return
                    query = value
                    if (value.trim().isNotEmpty()) reorderMode = false
                    refreshList()
                }
            })
        }
        searchWrap.addView(searchField, LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT))
        searchWrap.addView(CfWidgets.icon(activity, R.drawable.ic_search,
            p.onSurfaceVariant, 20).apply {
            layoutParams = LayoutParams(CfTheme.dp(activity, 20),
                CfTheme.dp(activity, 20), Gravity.START or
                    Gravity.CENTER_VERTICAL).apply {
                marginStart = CfTheme.dp(activity, 14)
            }
        })
        clearSearch = CfWidgets.iconButton(activity, p, R.drawable.ic_clear,
            "清除搜索") {
            searchField.setText("")
            query = ""
            refreshList()
        }.apply {
            layoutParams = LayoutParams(CfTheme.dp(activity, 40),
                CfTheme.dp(activity, 40), Gravity.END or Gravity.CENTER_VERTICAL)
        }
        searchWrap.addView(clearSearch)
        column.addView(searchWrap, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            marginStart = CfTheme.dp(activity, CfTheme.GUTTER)
            marginEnd = CfTheme.dp(activity, CfTheme.GUTTER)
            topMargin = CfTheme.dp(activity, 4)
            bottomMargin = CfTheme.dp(activity, 12)
        })

        reorderHint = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(CfTheme.dp(activity, CfTheme.GUTTER), 0,
                CfTheme.dp(activity, CfTheme.GUTTER), CfTheme.dp(activity, 8))
            visibility = View.GONE
        }
        column.addView(reorderHint)

        listColumn = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(CfTheme.dp(activity, CfTheme.GUTTER), 0,
                CfTheme.dp(activity, CfTheme.GUTTER), CfTheme.dp(activity, 120))
        }
        scrollView = ScrollView(activity).apply {
            isFillViewport = true
            addView(listColumn, LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        column.addView(scrollView, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        // Extended FAB above the floating bottom bar.
        val fab = CfWidgets.primaryButton(activity, p, "添加账号",
            iconRes = R.drawable.ic_person_add) { showEditDialog(null) }
            .apply {
                tag = TAG_FAB
                background = CfTheme.rounded(p.primary, 28f, activity)
                layoutParams = LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.BOTTOM or Gravity.END).apply {
                    marginEnd = CfTheme.dp(activity, CfTheme.GUTTER)
                    bottomMargin = CfTheme.dp(activity, 104)
                }
            }
        backdrop.addView(fab)

        refreshList()
    }

    private fun visibleAccounts(all: List<AccountUi>): List<AccountUi> {
        val q = query.trim()
        if (q.isEmpty()) return all
        return gateway.search(q)
    }

    private fun refreshList() {
        val p = palette
        val all = gateway.accounts()
        val visible = visibleAccounts(all)
        val searching = query.trim().isNotEmpty()
        // Reorder only on the full unfiltered list with >= 2 accounts;
        // gating here also covers deletions while reorder mode is on.
        val effectiveReorder = reorderMode && all.size > 1 && !searching

        headerActions.removeAllViews()
        if (all.size > 1 && !searching) {
            headerActions.addView(CfWidgets.iconButton(activity, p,
                if (effectiveReorder) R.drawable.ic_check
                else R.drawable.ic_swap_vert,
                if (effectiveReorder) "完成排序" else "调整顺序") {
                reorderMode = !reorderMode
                refreshList()
            })
        }
        headerActions.addView(CfWidgets.iconButton(activity, p,
            R.drawable.ic_add, "添加账号") { showEditDialog(null) })

        clearSearch.visibility = if (searching) View.VISIBLE else View.GONE
        // Hint content exists only in reorder mode (not just GONE), so
        // stale hint text never lingers in the view tree / a11y.
        if (effectiveReorder) {
            if (reorderHint.childCount == 0) {
                reorderHint.addView(CfWidgets.icon(activity,
                    R.drawable.ic_drag_indicator, p.onSurfaceVariant, 16))
                reorderHint.addView(View(activity),
                    LinearLayout.LayoutParams(CfTheme.dp(activity, 6), 1))
                reorderHint.addView(CfTheme.text(activity,
                    "用上下箭头或长按手柄拖动调整顺序，完成后点右上角对勾",
                    13f, color = p.onSurfaceVariant),
                    LinearLayout.LayoutParams(0,
                        ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            }
            reorderHint.visibility = View.VISIBLE
        } else {
            reorderHint.removeAllViews()
            reorderHint.visibility = View.GONE
        }

        listColumn.removeAllViews()
        if (visible.isEmpty()) {
            listColumn.addView(emptyView(searching))
            return
        }
        visible.forEachIndexed { index, account ->
            if (index > 0) {
                listColumn.addView(View(activity),
                    LinearLayout.LayoutParams(1, CfTheme.dp(activity, 10)))
            }
            listColumn.addView(accountCard(account,
                dragIndex = if (effectiveReorder) index else null,
                dragCount = visible.size,
                onMove = { delta ->
                    applyReorder(visible, index, index + delta)
                }))
        }
    }

    private fun emptyView(searching: Boolean): LinearLayout {
        val p = palette
        return LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(CfTheme.dp(activity, 32), CfTheme.dp(activity, 64),
                CfTheme.dp(activity, 32), CfTheme.dp(activity, 32))
            addView(CfWidgets.iconDisc(activity, p,
                if (searching) R.drawable.ic_search_off
                else R.drawable.ic_cloud, tint = 0))
            addView(View(activity), LinearLayout.LayoutParams(
                1, CfTheme.dp(activity, 16)))
            addView(CfTheme.text(activity,
                if (searching) "没有匹配的账号" else "还没有账号",
                16f, semibold = true, color = p.onSurface))
            addView(View(activity), LinearLayout.LayoutParams(
                1, CfTheme.dp(activity, 6)))
            addView(CfTheme.text(activity,
                if (searching) "换个关键词，或清除搜索查看全部账号。"
                else "添加一个账号后，每个账号的登录状态互相隔离，\n" +
                    "点开即可进入 Cloudflare 控制台。",
                13f, color = p.onSurfaceVariant).apply {
                gravity = Gravity.CENTER
            })
            if (!searching) {
                addView(View(activity), LinearLayout.LayoutParams(
                    1, CfTheme.dp(activity, 20)))
                addView(CfWidgets.primaryButton(activity, p, "添加账号",
                    iconRes = R.drawable.ic_add) { showEditDialog(null) })
            }
        }
    }

    private fun accountCard(account: AccountUi, dragIndex: Int?,
                            dragCount: Int,
                            onMove: (Int) -> Unit): LinearLayout {
        val p = palette
        val isActive = gateway.activeAccountId() == account.id
        val subtitle = listOfNotNull(
            account.emailHint?.takeIf { it.trim().isNotEmpty() },
            account.cfAccountId?.takeIf { it.trim().isNotEmpty() }
                ?.let { "ID $it" },
        ).joinToString(" · ")

        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            tag = "account-card-${account.id}"
            background = CfTheme.rounded(p.cardFill, CfTheme.RADIUS_LG,
                activity, p.cardBorder)
            foreground = CfWidgets.ripple(activity, p, CfTheme.RADIUS_LG)
            clipToOutline = true
            setPadding(CfTheme.dp(activity, 16), CfTheme.dp(activity, 14),
                CfTheme.dp(activity, 8), CfTheme.dp(activity, 14))
            if (dragIndex == null) {
                isClickable = true
                isFocusable = true
                setOnClickListener { open(account) }
                setOnLongClickListener { showAccountMenu(account); true }
            }
        }
        card.addView(CfWidgets.avatar(activity, account))
        card.addView(View(activity), LinearLayout.LayoutParams(
            CfTheme.dp(activity, 12), 1))
        card.addView(LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(CfTheme.text(activity, account.name, 15f,
                    semibold = true, color = p.onSurface).apply {
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                }, LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                if (isActive) {
                    addView(View(activity), LinearLayout.LayoutParams(
                        CfTheme.dp(activity, 6), 1))
                    addView(CfTheme.text(activity, "当前", 11f,
                        semibold = true, color = p.onPrimaryContainer)
                        .apply {
                            background = CfTheme.rounded(p.primaryContainer,
                                CfTheme.RADIUS_XS, activity)
                            setPadding(CfTheme.dp(activity, 6),
                                CfTheme.dp(activity, 1),
                                CfTheme.dp(activity, 6),
                                CfTheme.dp(activity, 1))
                        })
                }
            })
            if (subtitle.isNotEmpty()) {
                addView(CfTheme.text(activity, subtitle, 13f,
                    color = p.onSurfaceVariant).apply {
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    setPadding(0, CfTheme.dp(activity, 2), 0, 0)
                })
            }
            addView(View(activity), LinearLayout.LayoutParams(
                1, CfTheme.dp(activity, 6)))
            addView(LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                addView(CfWidgets.loginChip(activity, p, account.loginState))
            })
        }, LinearLayout.LayoutParams(0,
            ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        if (dragIndex != null) {
            // Move buttons are the guaranteed path; the long-press drag
            // handle stays as a secondary affordance (Dart CI lesson).
            card.addView(CfWidgets.iconButton(activity, p,
                R.drawable.ic_arrow_upward, "上移",
                enabled = dragIndex > 0) { onMove(-1) })
            card.addView(CfWidgets.iconButton(activity, p,
                R.drawable.ic_arrow_downward, "下移",
                enabled = dragIndex < dragCount - 1) { onMove(1) })
            card.addView(dragHandle(card, dragIndex, dragCount))
        } else {
            card.addView(CfWidgets.iconButton(activity, p,
                if (isActive) R.drawable.ic_check_circle
                else R.drawable.ic_swap_horiz,
                if (isActive) "已是当前账号" else "快速切换为当前账号",
                tint = if (isActive) p.primary else null,
                enabled = !isActive) { fastSwitch(account) })
            card.addView(CfWidgets.iconButton(activity, p,
                R.drawable.ic_more_vert, "更多操作") {
                showAccountMenu(account)
            })
        }
        return card
    }

    /**
     * Long-press drag: arm on long-press, the card follows the finger
     * (translationY), release applies the reorder for the crossed slots.
     * Views are not rebuilt mid-gesture, so the touch stream survives.
     */
    private fun dragHandle(card: View, index: Int, count: Int): FrameLayout {
        val p = palette
        var armed = false
        var downY = 0f
        var target = index
        return FrameLayout(activity).apply {
            contentDescription = "拖动排序"
            tag = "drag-handle-$index"
            layoutParams = LinearLayout.LayoutParams(
                CfTheme.dp(activity, 40), CfTheme.dp(activity, 40))
            addView(CfWidgets.icon(activity, R.drawable.ic_drag_handle,
                p.onSurfaceVariant, 22).apply {
                layoutParams = LayoutParams(CfTheme.dp(activity, 22),
                    CfTheme.dp(activity, 22), Gravity.CENTER)
            })
            setOnLongClickListener {
                armed = true
                target = index
                card.alpha = 0.85f
                parent?.requestDisallowInterceptTouchEvent(true)
                true
            }
            setOnTouchListener { _, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        downY = event.rawY
                        false
                    }
                    MotionEvent.ACTION_MOVE -> {
                        if (!armed) false else {
                            val dy = event.rawY - downY
                            val slot = (card.height +
                                CfTheme.dp(activity, 10)).coerceAtLeast(1)
                            val steps = Math.round(dy / slot)
                            target = (index + steps).coerceIn(0, count - 1)
                            card.translationY = dy.coerceIn(
                                -index * slot.toFloat(),
                                (count - 1 - index) * slot.toFloat())
                            true
                        }
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        if (!armed) false else {
                            armed = false
                            card.alpha = 1f
                            card.translationY = 0f
                            parent?.requestDisallowInterceptTouchEvent(false)
                            if (target != index) {
                                applyReorder(gateway.accounts(), index, target)
                            }
                            true
                        }
                    }
                    else -> false
                }
            }
        }
    }

    private fun applyReorder(visible: List<AccountUi>, oldIndex: Int,
                             newIndex: Int) {
        if (newIndex < 0 || newIndex >= visible.size) return
        if (oldIndex == newIndex) return
        val ids = visible.map { it.id }.toMutableList()
        ids.add(newIndex, ids.removeAt(oldIndex))
        // Merge into the CURRENT full list so accounts added/removed
        // while reordering are never dropped by a stale snapshot.
        val current = gateway.accounts().map { it.id }
        val merged = ids.filter { it in current } +
            current.filter { it !in ids }
        try {
            gateway.reorder(merged)
        } catch (e: Exception) {
            CfSnack.show(activity, palette, "排序保存失败：${msg(e)}")
        }
        refreshList()
    }

    private fun open(account: AccountUi) {
        if (opening) return
        val current = gateway.byId(account.id)
        if (current == null) {
            CfSnack.show(activity, palette, "该账号已被删除")
            refreshList()
            return
        }
        opening = true
        try {
            gateway.setActive(current.id)
        } catch (e: Exception) {
            CfSnack.show(activity, palette, "打开失败：${msg(e)}")
            return
        } finally {
            opening = false
        }
        refreshList()
        onOpenAccount(current)
    }

    private fun fastSwitch(account: AccountUi) {
        try {
            gateway.setActive(account.id)
        } catch (e: Exception) {
            CfSnack.show(activity, palette, "切换失败：${msg(e)}")
            return
        }
        refreshList()
        CfSnack.show(activity, palette, "已切换为当前账号：${account.name}")
    }

    private fun showAccountMenu(account: AccountUi) {
        val p = palette
        lateinit var dialog: android.app.Dialog
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(CfTheme.dp(activity, 16), CfTheme.dp(activity, 12),
                    CfTheme.dp(activity, 16), CfTheme.dp(activity, 12))
                addView(CfWidgets.avatar(activity, account, sizeDp = 36))
                addView(View(activity), LinearLayout.LayoutParams(
                    CfTheme.dp(activity, 12), 1))
                addView(LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    addView(CfTheme.text(activity, account.name, 15f,
                        color = p.onSurface).apply {
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                    })
                    addView(CfTheme.text(activity, account.loginState.label,
                        13f, color = p.onSurfaceVariant))
                }, LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            })
            addView(CfTheme.divider(activity, p, indentDp = 0))
            fun item(iconRes: Int, label: String, danger: Boolean = false,
                     action: () -> Unit) {
                addView(CfWidgets.row(activity, p, iconRes,
                    tint = if (danger) 3 else 0, title = label,
                    danger = danger) {
                    dialog.dismiss()
                    action()
                })
            }
            item(R.drawable.ic_open_in_browser, "打开控制台") { open(account) }
            item(R.drawable.ic_swap_horiz, "快速切换为当前账号") {
                fastSwitch(account)
            }
            item(R.drawable.ic_edit, "重命名 / 编辑") {
                showEditDialog(account)
            }
            if (gateway.accounts().size > 1 && query.trim().isEmpty()) {
                item(R.drawable.ic_swap_vert, "调整顺序") {
                    reorderMode = true
                    refreshList()
                }
            }
            item(R.drawable.ic_delete, "删除账号", danger = true) {
                confirmDelete(account)
            }
            addView(View(activity), LinearLayout.LayoutParams(
                1, CfTheme.dp(activity, 8)))
        }
        dialog = CfDialogs.showSheet(activity, p, content)
    }

    private fun confirmDelete(account: AccountUi) {
        val p = palette
        val content = CfTheme.text(activity,
            "删除「${account.name}」后，该账号在本机保存的登录状态与网页数据" +
                "会被一并清除，无法恢复。云端账号本身不受影响。",
            14f, color = p.onSurface)
        CfDialogs.show(activity, p, "删除账号", content, listOf(
            CfDialogs.Action("取消") { it.dismiss() },
            CfDialogs.Action("删除", primary = true, danger = true) { dialog ->
                dialog.dismiss()
                try {
                    onDeleteAccountData?.invoke(account)
                    gateway.delete(account.id)
                } catch (e: Exception) {
                    CfSnack.show(activity, palette,
                        "删除失败，账号记录保留：${msg(e)}")
                    return@Action
                }
                refreshList()
                CfSnack.show(activity, palette, "已删除账号：${account.name}")
            },
        ))
    }

    private fun showEditDialog(existing: AccountUi?) {
        val p = palette
        var colorValue = existing?.colorValue ?: CfTheme.AVATAR_CHOICES[
            gateway.accounts().size % CfTheme.AVATAR_CHOICES.size]

        val nameField = CfWidgets.input(activity, p, "例如：主账号 / 客户 A",
            initial = existing?.name ?: "")
        val nameError = CfWidgets.errorText(activity, p)
        val emailField = CfWidgets.input(activity, p,
            "仅用于列表识别，不保存密码",
            initial = existing?.emailHint ?: "",
            inputType = InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS)
        val cfIdField = CfWidgets.input(activity, p,
            "控制台地址中的 32 位 ID",
            initial = existing?.cfAccountId ?: "")
        val colorRow = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }

        fun renderColors() {
            colorRow.removeAllViews()
            CfTheme.AVATAR_CHOICES.toList().chunked(6).forEach { chunk ->
                colorRow.addView(LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    chunk.forEach { choice ->
                        val selected = choice == colorValue
                        addView(FrameLayout(activity).apply {
                            tag = "color-$choice"
                            contentDescription = "头像颜色"
                            isClickable = true
                            isFocusable = true
                            background = CfTheme.oval(choice,
                                if (selected) p.onSurface else null,
                                2.5f, activity)
                            layoutParams = LinearLayout.LayoutParams(
                                CfTheme.dp(activity, 36),
                                CfTheme.dp(activity, 36)).apply {
                                marginEnd = CfTheme.dp(activity, 10)
                                bottomMargin = CfTheme.dp(activity, 10)
                            }
                            if (selected) {
                                addView(CfWidgets.icon(activity,
                                    R.drawable.ic_check,
                                    android.graphics.Color.WHITE, 18).apply {
                                    layoutParams = LayoutParams(
                                        CfTheme.dp(activity, 18),
                                        CfTheme.dp(activity, 18),
                                        Gravity.CENTER)
                                })
                            }
                            setOnClickListener {
                                colorValue = choice
                                renderColors()
                            }
                        })
                    }
                })
            }
        }
        renderColors()

        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(CfWidgets.fieldLabel(activity, p, "账号名称"))
            addView(nameField)
            addView(nameError)
            addView(View(activity), LinearLayout.LayoutParams(
                1, CfTheme.dp(activity, 12)))
            addView(CfWidgets.fieldLabel(activity, p, "邮箱提示（可选）"))
            addView(emailField)
            addView(View(activity), LinearLayout.LayoutParams(
                1, CfTheme.dp(activity, 12)))
            addView(CfWidgets.fieldLabel(activity, p,
                "Cloudflare Account ID（可选）"))
            addView(cfIdField)
            addView(View(activity), LinearLayout.LayoutParams(
                1, CfTheme.dp(activity, 16)))
            addView(CfWidgets.fieldLabel(activity, p, "头像颜色"))
            addView(colorRow)
        }

        CfDialogs.show(activity, p,
            if (existing == null) "添加账号" else "编辑账号", content,
            listOf(
                CfDialogs.Action("取消") { it.dismiss() },
                CfDialogs.Action(if (existing == null) "添加" else "保存",
                    primary = true) { dialog ->
                    val name = nameField.text.toString().trim()
                    if (name.isEmpty()) {
                        // Inline error: a snack would hide under the dialog.
                        CfWidgets.showError(nameError, "请填写账号名称")
                        return@Action
                    }
                    dialog.dismiss()
                    saveAccount(existing, name,
                        emailField.text.toString().trim(),
                        cfIdField.text.toString().trim(), colorValue)
                },
            ))
        nameField.requestFocus()
    }

    private fun saveAccount(existing: AccountUi?, name: String, email: String,
                            cfId: String, colorValue: Int) {
        try {
            if (existing == null) {
                val created = gateway.add(name, colorValue,
                    email.ifEmpty { null }, cfId.ifEmpty { null })
                refreshList()
                CfSnack.show(activity, palette,
                    "已添加账号：${created.name}，点开即可登录")
            } else {
                // Base the edit on the current record so a background
                // login-state/sort change is not overwritten.
                val base = gateway.byId(existing.id) ?: existing
                gateway.update(base.copy(
                    name = name,
                    colorValue = colorValue,
                    emailHint = email.ifEmpty { null },
                    cfAccountId = cfId.ifEmpty { null },
                ))
                refreshList()
            }
        } catch (e: Exception) {
            CfSnack.show(activity, palette, "保存失败：${msg(e)}")
        }
    }

    private fun msg(e: Exception): String = e.message ?: e.javaClass.simpleName

    companion object {
        const val TAG_SEARCH = "account-search"
        const val TAG_FAB = "add-account-fab"
    }
}
