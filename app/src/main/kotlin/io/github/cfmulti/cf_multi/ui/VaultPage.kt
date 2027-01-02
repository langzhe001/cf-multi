package io.github.cfmulti.cf_multi.ui

import android.app.Activity
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Typeface
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PersistableBundle
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import io.github.cfmulti.cf_multi.R
import io.github.cfmulti.cf_multi.core.Account
import io.github.cfmulti.cf_multi.core.AndroidVaultUnlockGate
import io.github.cfmulti.cf_multi.core.ClipboardPolicy
import io.github.cfmulti.cf_multi.core.VaultIntegrityException
import io.github.cfmulti.cf_multi.core.VaultThrottledException
import io.github.cfmulti.cf_multi.core.Totp
import io.github.cfmulti.cf_multi.core.TotpAlgorithm
import io.github.cfmulti.cf_multi.core.VaultEntry
import io.github.cfmulti.cf_multi.core.VaultImportPreview
import io.github.cfmulti.cf_multi.core.VaultImportStrategy
import io.github.cfmulti.cf_multi.core.VaultLockedException
import io.github.cfmulti.cf_multi.core.VaultSettings
import io.github.cfmulti.cf_multi.core.VaultStore
import io.github.cfmulti.cf_multi.core.VaultUnlockGate

/**
 * Sensitive clipboard copy: marks the clip sensitive on API 33+
 * (`ClipDescription.EXTRA_IS_SENSITIVE`, hides it from clipboard previews)
 * and auto-clears after 15 seconds when enabled — but only if the
 * clipboard still holds the value we put there, so a later user copy is
 * never wiped. The value itself is never logged.
 */
object VaultClipboard {
    const val AUTO_CLEAR_MILLIS = ClipboardPolicy.AUTO_CLEAR_MILLIS

    private val handler = Handler(Looper.getMainLooper())
    private var pendingClear: Runnable? = null

    fun copySensitive(
        context: Context,
        label: String,
        value: String,
        autoClear: Boolean = true,
        clearAfterMillis: Long = AUTO_CLEAR_MILLIS,
    ) {
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE)
            as ClipboardManager
        val clip = ClipData.newPlainText(label, value)
        if (Build.VERSION.SDK_INT >= 33) {
            clip.description.extras = PersistableBundle().apply {
                putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
            }
        }
        clipboard.setPrimaryClip(clip)
        pendingClear?.let { handler.removeCallbacks(it) }
        pendingClear = null
        if (autoClear) {
            val clear = Runnable { clearIfMatches(context, value) }
            pendingClear = clear
            handler.postDelayed(clear, clearAfterMillis)
        }
    }

    /** Clear only when the clipboard still holds [value] verbatim. */
    fun clearIfMatches(context: Context, value: String) {
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE)
            as ClipboardManager
        val current = clipboard.primaryClip
            ?.takeIf { it.itemCount > 0 }
            ?.getItemAt(0)?.coerceToText(context)?.toString()
        if (current != value) return
        if (Build.VERSION.SDK_INT >= 28) {
            clipboard.clearPrimaryClip()
        } else {
            clipboard.setPrimaryClip(ClipData.newPlainText("", ""))
        }
    }
}

/**
 * Password vault page (plan item 4): unlock gate, per-account credential
 * list/edit, TOTP codes with countdown, and grouped security settings in
 * the existing DSH geometry. Display names always come from
 * [Account.displayName] (note-first), never re-assembled here.
 *
 * Coordinator wiring:
 * - construct with the shared [VaultStore] and an accounts provider;
 * - forward `Activity.onActivityResult` to [onActivityResult] (API 23-27
 *   device-credential path);
 * - [onExportVault] receives the encrypted backup text to save via SAF;
 *   [onImportVaultFile] should open a picker and deliver the file text to
 *   its callback (paste-import works without it);
 * - add the normal `USE_BIOMETRIC` permission for the API 28+ prompt.
 *
 * FLAG_SECURE is applied while this page is attached when the vault
 * setting is on (default) and cleared on detach. With auto-lock set to
 * 0 minutes the vault locks as soon as the page is detached.
 */
class VaultPage(
    private val activity: Activity,
    val vault: VaultStore,
    private val accountsProvider: () -> List<Account> = { emptyList() },
    private val paletteProvider: () -> CfTheme.Palette,
    val unlockGate: VaultUnlockGate = AndroidVaultUnlockGate(vault),
    /** Save the encrypted vault backup text (SAF); null = not wired. */
    private val onExportVault: ((String) -> Unit)? = null,
    /** Pick a backup file and deliver its text; null = paste only. */
    private val onImportVaultFile: (((String) -> Unit) -> Unit)? = null,
    /** Bound-key status line for 安全设置; null = legacy wiring. */
    private val bindingStatusProvider: (() -> String)? = null,
) : FrameLayout(activity) {

    private val palette: CfTheme.Palette get() = paletteProvider()
    private val handler = Handler(Looper.getMainLooper())
    private val totpViews = mutableListOf<Triple<VaultEntry, TextView, TextView>>()
    private val remaskRunnables = mutableListOf<Runnable>()

    private val tick = object : Runnable {
        override fun run() {
            if (!isAttachedToWindow) return
            if (vault.isUnlocked) {
                updateTotpViews()
            } else if (totpViews.isNotEmpty()) {
                // Auto-lock fired while the page was open.
                vault.lock()
                refresh(preserveScroll = false)
                CfSnack.show(activity, palette, "密码库已自动锁定")
                return
            }
            handler.postDelayed(this, 1_000L)
        }
    }

    init {
        refresh()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        applyFlagSecure()
        handler.removeCallbacks(tick)
        handler.postDelayed(tick, 1_000L)
    }

    override fun onDetachedFromWindow() {
        handler.removeCallbacks(tick)
        remaskRunnables.forEach { handler.removeCallbacks(it) }
        remaskRunnables.clear()
        totpViews.clear()
        // The page owns FLAG_SECURE only while visible.
        activity.window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        val autoLock = runCatching { vault.settings().autoLockMinutes }
            .getOrNull()
        if (autoLock == 0) vault.lock()
        super.onDetachedFromWindow()
    }

    /** Forward from the host Activity; true when the gate consumed it. */
    fun onActivityResult(requestCode: Int, resultCode: Int): Boolean =
        unlockGate.handleActivityResult(requestCode, resultCode)

    /** Lock now and re-render the gate. */
    fun lockNow() {
        vault.lock()
        // Locking is a navigation to the gate: start at its top.
        refresh(preserveScroll = false)
    }

    private fun applyFlagSecure() {
        val secure = runCatching { vault.settings().flagSecure }
            .getOrDefault(true) // fail secure on unreadable settings
        if (secure) {
            activity.window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        } else {
            activity.window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
    }

    // ------------------------------------------------------------------
    // Rendering
    // ------------------------------------------------------------------

    fun refresh(preserveScroll: Boolean = true) {
        val savedScrollY =
            if (preserveScroll) ScrollPreserve.capture(this) else 0
        remaskRunnables.forEach { handler.removeCallbacks(it) }
        remaskRunnables.clear()
        totpViews.clear()
        removeAllViews()
        if (isAttachedToWindow) applyFlagSecure()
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

        val unlocked = vault.isUnlocked
        val actions = mutableListOf<View>()
        if (unlocked) {
            actions.add(CfWidgets.iconButton(activity, p, R.drawable.ic_add,
                "添加凭据") { showAddAccountSheet() })
            actions.add(CfWidgets.iconButton(activity, p, R.drawable.ic_lock,
                "锁定密码库") { lockNow() })
        }
        column.addView(CfTheme.pageHeader(activity, p, "密码库", actions))

        val body = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, 0, CfTheme.dp(activity, CfTheme.BOTTOM_BAR_CLEARANCE_DP))
        }
        column.addView(ScrollView(activity).apply {
            addView(body, LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT))
        }, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        try {
            if (unlocked) renderUnlocked(body) else renderLocked(body)
        } catch (e: VaultLockedException) {
            renderLocked(body)
        } catch (e: Exception) {
            body.addView(CfTheme.sectionTitle(activity, p, "密码库不可用"))
            body.addView(group(listOf(
                CfWidgets.row(activity, p, R.drawable.ic_warning, tint = 0,
                    title = "无法读取密码库",
                    subtitle = "加密存储不可用或数据损坏，未做任何明文兜底。" +
                        "（${safeMessage(e)}）",
                    danger = true),
                CfWidgets.row(activity, p, R.drawable.ic_refresh, tint = 1,
                    title = "重试") { refresh() },
            )))
        }
        ScrollPreserve.restoreIn(this, savedScrollY)
    }

    private fun renderLocked(body: LinearLayout) {
        val p = palette
        val needsSetup = vault.needsSetup()
        val hasPassphrase = vault.hasPassphrase()
        body.addView(CfTheme.sectionTitle(activity, p, "已锁定"))
        val rows = mutableListOf<View>()
        rows.add(LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(CfTheme.dp(activity, 16), CfTheme.dp(activity, 16),
                CfTheme.dp(activity, 16), CfTheme.dp(activity, 16))
            addView(CfWidgets.iconDisc(activity, p, R.drawable.ic_lock, tint = 0))
            addView(CfTheme.text(activity,
                if (needsSetup) "首次使用密码库" else "密码库已锁定",
                17f, semibold = true, color = p.onSurface).apply {
                setPadding(0, CfTheme.dp(activity, 12), 0, 0)
            })
            addView(CfTheme.text(activity,
                "只保存 Cloudflare 登录邮箱、密码与 TOTP 密钥，加密存放在" +
                    "本机，与账号元数据分开。解锁状态只存内存，进程结束" +
                    "即重新锁定。",
                13f, color = p.onSurfaceVariant).apply {
                setPadding(0, CfTheme.dp(activity, 6), 0, 0)
            })
            addView(CfWidgets.primaryButton(activity, p,
                if (needsSetup) "设置应用口令并进入" else "解锁密码库",
                iconRes = R.drawable.ic_lock) {
                if (needsSetup) showSetupDialog() else requestUnlock()
            }.apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = CfTheme.dp(activity, 16)
                }
            })
            if (needsSetup) {
                addView(CfWidgets.textButton(activity, p,
                    "用生物识别 / 设备凭据进入（不设口令）") {
                    requestUnlock()
                }.apply {
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT)
                })
            } else if (hasPassphrase) {
                addView(CfWidgets.textButton(activity, p, "使用应用口令解锁") {
                    showPassphraseUnlockDialog()
                }.apply {
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT)
                })
            }
        })
        body.addView(group(rows))
        body.addView(aboutEncryptionSection())
    }

    private fun renderUnlocked(body: LinearLayout) {
        val p = palette
        val accounts = accountsProvider()
        val entries = vault.entries()
        val byAccountId = entries.associateBy { it.accountId }
        val knownIds = accounts.map { it.id }.toSet()

        // 凭据 (grouped by account, note-first displayName)
        body.addView(CfTheme.sectionTitle(activity, p, "凭据",
            "密码默认掩码；点眼睛显示 10 秒后自动掩回"))
        val credentialRows = mutableListOf<View>()
        if (accounts.isEmpty() && entries.isEmpty()) {
            credentialRows.add(CfWidgets.row(activity, p,
                R.drawable.ic_person, tint = 0,
                title = "暂无账号", subtitle = "先添加 Cloudflare 账号，再为其保存凭据"))
        }
        for (account in accounts) {
            val entry = byAccountId[account.id]
            credentialRows.add(
                if (entry == null) {
                    CfWidgets.row(activity, p, R.drawable.ic_person, tint = 0,
                        title = account.displayName,
                        subtitle = "未保存凭据，点击添加") {
                        showEditDialog(account, null)
                    }
                } else {
                    entryRow(account, entry)
                },
            )
        }
        body.addView(group(credentialRows))

        val orphans = entries.filter { it.accountId !in knownIds }
        if (orphans.isNotEmpty()) {
            body.addView(CfTheme.sectionTitle(activity, p, "已删除账号的条目",
                "账号已不存在，凭据仍保留，可编辑或删除"))
            body.addView(group(orphans.map { entryRow(null, it) }))
        }

        // 安全设置
        val settings = vault.settings()
        body.addView(CfTheme.sectionTitle(activity, p, "安全设置"))
        body.addView(group(listOf(
            CfWidgets.row(activity, p, R.drawable.ic_schedule, tint = 1,
                title = "自动锁定",
                subtitle = autoLockLabel(settings.autoLockMinutes)) {
                showAutoLockSheet(settings)
            },
            switchRow(R.drawable.ic_lock, tint = 2,
                title = "防截图（FLAG_SECURE）",
                subtitle = "开启时密码库页面不可截图、最近任务不显示预览。" +
                    "关闭后截图与预览将可能泄露凭据。",
                checked = settings.flagSecure) { value ->
                updateSettings(settings.copy(flagSecure = value))
            },
            switchRow(R.drawable.ic_cleaning, tint = 3,
                title = "剪贴板自动清除",
                subtitle = "复制密码 / 验证码后 15 秒自动清除剪贴板（敏感标记）",
                checked = settings.clipboardAutoClear) { value ->
                updateSettings(settings.copy(clipboardAutoClear = value))
            },
            switchRow(R.drawable.ic_check, tint = 4,
                title = "填充后自动提交",
                subtitle = "默认关闭：填充后由你自己点登录。开启后填充完成" +
                    "会立即提交登录表单。",
                checked = settings.autoSubmitAfterFill) { value ->
                if (value) confirmAutoSubmit(settings)
                else updateSettings(settings.copy(autoSubmitAfterFill = false))
            },
            CfWidgets.row(activity, p, R.drawable.ic_lock, tint = 0,
                title = "密钥绑定",
                subtitle = (bindingStatusProvider?.invoke()
                    ?: "旧版主密钥（未接线绑定状态）") +
                    "。解锁会话最长 15 分钟（绑定密钥认证窗口）；" +
                    "签名变更将拒绝解锁。") { },
            CfWidgets.row(activity, p, R.drawable.ic_key, tint = 5,
                title = "应用口令",
                subtitle = if (vault.hasPassphrase()) {
                    "已设置；生物识别 / 设备凭据不可用时用它解锁。" +
                        "只存 PBKDF2 校验哈希，不存明文。"
                } else {
                    "未设置；建议设置，作为生物识别不可用时的解锁兜底"
                }) {
                showPassphraseSheet()
            },
        )))

        // 备份与恢复
        body.addView(CfTheme.sectionTitle(activity, p, "备份与恢复",
            "账号元数据导出永不包含密码库；凭据只走下面的加密备份"))
        body.addView(group(listOf(
            CfWidgets.row(activity, p, R.drawable.ic_download, tint = 6,
                title = "导出密码库备份",
                subtitle = "含全部凭据，口令至少 12 位加密。导出前请确认" +
                    "保存位置安全。") {
                showExportDialog()
            },
            CfWidgets.row(activity, p, R.drawable.ic_add, tint = 7,
                title = "导入密码库备份",
                subtitle = "解密后先预览，冲突条目可跳过或覆盖") {
                showImportEntry()
            },
        )))

        // 危险操作
        body.addView(CfTheme.sectionTitle(activity, p, "危险操作"))
        body.addView(group(listOf(
            CfWidgets.row(activity, p, R.drawable.ic_delete, tint = 0,
                title = "清空密码库",
                subtitle = "删除全部凭据、TOTP 密钥与安全设置，不可恢复",
                danger = true) {
                confirmClear()
            },
        )))

        body.addView(aboutEncryptionSection())
    }

    private fun aboutEncryptionSection(): LinearLayout {
        val p = palette
        val wrapper = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        wrapper.addView(CfTheme.sectionTitle(activity, p, "关于加密"))
        wrapper.addView(group(listOf(
            CfWidgets.row(activity, p, R.drawable.ic_info, tint = 0,
                title = "AES-256-GCM · Android Keystore 单主密钥",
                subtitle = "存储格式已预留后量子升级位（kem: none），" +
                    "但当前并非后量子加密，请勿据此理解为抗量子。" +
                    "解锁门防他人打开 App 查看，不替代设备锁屏。" +
                    "TOTP 使用系统时间，时钟偏差过大时验证码可能失效。"),
        )))
        return wrapper
    }

    private fun entryRow(account: Account?, entry: VaultEntry): View {
        val p = palette
        val title = account?.displayName ?: entry.accountId
        return LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            tag = "vault-entry-${entry.accountId}"
            setPadding(CfTheme.dp(activity, 16), CfTheme.dp(activity, 12),
                CfTheme.dp(activity, 16), CfTheme.dp(activity, 12))

            // Title row: avatar + displayName/email + eye/edit actions.
            addView(LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                if (account != null) {
                    addView(CfWidgets.avatar(activity, AccountUi(
                        id = account.id,
                        name = account.label,
                        colorValue = account.displayColorValue,
                        note = account.note,
                    ), sizeDp = 40))
                    addView(View(activity), LinearLayout.LayoutParams(
                        CfTheme.dp(activity, CfTheme.ICON_TEXT_GAP), 1))
                }
                addView(LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    addView(CfTheme.text(activity, title, 15f,
                        semibold = true, color = p.onSurface))
                    addView(CfTheme.text(activity,
                        entry.email.ifEmpty { "未填写邮箱" },
                        13f, color = p.onSurfaceVariant))
                }, LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                addView(CfWidgets.iconButton(activity, p,
                    R.drawable.ic_edit, "编辑凭据") {
                    if (requireUnlockedUi()) showEditDialog(account, entry)
                })
            })

            // Masked password + reveal/copy.
            val passwordText = CfTheme.text(activity, MASK, 14f,
                color = p.onSurface).apply {
                tag = "vault-password-${entry.accountId}"
                typeface = Typeface.MONOSPACE
            }
            addView(LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, CfTheme.dp(activity, 8), 0, 0)
                addView(passwordText, LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                addView(CfWidgets.iconButton(activity, p,
                    R.drawable.ic_visibility_off, "显示密码") {
                    if (!requireUnlockedUi()) return@iconButton
                    if (entry.password.isEmpty()) {
                        CfSnack.show(activity, p, "未保存密码")
                        return@iconButton
                    }
                    passwordText.text = entry.password
                    val remask = Runnable { passwordText.text = MASK }
                    remaskRunnables.add(remask)
                    handler.postDelayed(remask, REMASK_MILLIS)
                })
                addView(CfWidgets.textButton(activity, p, "复制密码") {
                    if (!requireUnlockedUi()) return@textButton
                    if (entry.password.isEmpty()) {
                        CfSnack.show(activity, p, "未保存密码")
                    } else {
                        copySecret("Cloudflare 密码", entry.password)
                    }
                })
                if (entry.email.isNotEmpty()) {
                    addView(CfWidgets.textButton(activity, p, "复制邮箱") {
                        if (requireUnlockedUi()) {
                            copySecret("Cloudflare 邮箱", entry.email)
                        }
                    })
                }
            })

            // TOTP code + countdown + copy.
            if (entry.hasTotp) {
                val codeText = CfTheme.text(activity, "------", 20f,
                    semibold = true, color = p.onSurface).apply {
                    tag = "vault-totp-${entry.accountId}"
                    typeface = Typeface.MONOSPACE
                }
                val countdownText = CfTheme.text(activity, "", 12f,
                    color = p.onSurfaceVariant)
                totpViews.add(Triple(entry, codeText, countdownText))
                addView(LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(0, CfTheme.dp(activity, 4), 0, 0)
                    addView(codeText)
                    addView(View(activity), LinearLayout.LayoutParams(
                        CfTheme.dp(activity, 10), 1))
                    addView(countdownText, LinearLayout.LayoutParams(0,
                        ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                    addView(CfWidgets.textButton(activity, p, "复制验证码") {
                        if (!requireUnlockedUi()) return@textButton
                        val code = entry.currentTotpCode()
                        if (code == null) {
                            CfSnack.show(activity, p, "未保存 TOTP 密钥")
                        } else {
                            copySecret("TOTP 验证码", code)
                        }
                    })
                })
                updateTotpViews()
            }
            if (entry.note.isNotEmpty()) {
                addView(CfTheme.text(activity, entry.note, 13f,
                    color = p.onSurfaceVariant).apply {
                    setPadding(0, CfTheme.dp(activity, 6), 0, 0)
                })
            }
        }
    }

    private fun updateTotpViews() {
        val nowSeconds = System.currentTimeMillis() / 1000
        for ((entry, codeText, countdownText) in totpViews) {
            codeText.text = entry.currentTotpCode() ?: "------"
            countdownText.text =
                "${Totp.secondsRemaining(nowSeconds, entry.period)} 秒后刷新"
        }
    }

    private fun switchRow(
        iconRes: Int,
        tint: Int,
        title: String,
        subtitle: String,
        checked: Boolean,
        onChanged: (Boolean) -> Unit,
    ): View = CfWidgets.row(activity, palette, iconRes, tint = tint,
        title = title, subtitle = subtitle,
        trailing = CfSwitch(activity, palette, checked) { value ->
            if (requireUnlockedUi()) onChanged(value) else refresh()
        })

    private fun group(rows: List<View>): FrameLayout {
        val p = palette
        val card = CfTheme.card(activity, p)
        rows.forEachIndexed { index, row ->
            if (index > 0) card.addView(CfTheme.divider(activity, p))
            card.addView(row)
        }
        return FrameLayout(activity).apply {
            setPadding(CfTheme.dp(activity, CfTheme.GUTTER), 0,
                CfTheme.dp(activity, CfTheme.GUTTER), 0)
            addView(card, LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT))
        }
    }

    // ------------------------------------------------------------------
    // Unlock flows
    // ------------------------------------------------------------------

    /** Start the platform unlock gate (biometric / device credential). */
    fun requestUnlock() {
        val remaining = vault.throttleRemainingMillis()
        if (remaining > 0) {
            CfSnack.show(activity, palette,
                "解锁失败次数过多，请 ${(remaining + 999) / 1000} 秒后再试")
            return
        }
        unlockGate.authenticate(activity, "解锁密码库",
            "验证身份后查看 Cloudflare 凭据") { success, error ->
            when {
                success -> {
                    try {
                        vault.markUnlocked()
                        refresh()
                    } catch (e: VaultIntegrityException) {
                        CfSnack.show(activity, palette,
                            e.message ?: "完整性校验失败，已拒绝解锁")
                    }
                }
                error == VaultUnlockGate.ERROR_PASSPHRASE_FALLBACK -> {
                    if (vault.hasPassphrase()) {
                        showPassphraseUnlockDialog()
                    } else if (vault.needsSetup()) {
                        showSetupDialog()
                    } else {
                        CfSnack.show(activity, palette,
                            "生物识别 / 设备凭据不可用，且未设置应用口令")
                    }
                }
                else -> {
                    vault.recordUnlockFailure()
                    if (vault.hasPassphrase()) {
                        showPassphraseUnlockDialog()
                    } else {
                        CfSnack.show(activity, palette,
                            error ?: "解锁失败")
                    }
                }
            }
        }
    }

    private fun showPassphraseUnlockDialog() {
        passphraseDialog(
            title = "使用应用口令解锁",
            helper = "输入设置密码库时定的应用口令。",
            confirmLabel = "解锁",
            requireConfirm = false,
        ) { passphrase ->
            try {
                if (vault.verifyPassphrase(passphrase)) {
                    vault.markUnlocked()
                    refresh()
                    null
                } else {
                    "口令不正确"
                }
            } catch (e: VaultThrottledException) {
                "失败次数过多，请 ${(e.remainingMillis + 999) / 1000} 秒后再试"
            } catch (e: VaultIntegrityException) {
                e.message ?: "完整性校验失败，已拒绝解锁"
            }
        }
    }

    private fun showSetupDialog() {
        passphraseDialog(
            title = "设置应用口令",
            helper = "首次使用需设置应用口令（至少 " +
                "${VaultStore.MIN_APP_PASSPHRASE_LENGTH} 位），" +
                "作为生物识别不可用时的解锁兜底。只存校验哈希，不存明文；" +
                "忘记口令且生物识别不可用时将无法解锁。",
            confirmLabel = "设置并进入",
            requireConfirm = true,
        ) { passphrase ->
            try {
                vault.setupPassphraseAndUnlock(passphrase)
                refresh()
                null
            } catch (e: Exception) {
                safeMessage(e)
            }
        }
    }

    private fun showPassphraseSheet() {
        if (!requireUnlockedUi()) return
        if (!vault.hasPassphrase()) {
            showSetPassphraseDialog()
            return
        }
        CfSheet(activity, palette).show(this, "应用口令", listOf(
            CfSheet.Row(R.drawable.ic_edit, "修改应用口令") {
                showSetPassphraseDialog()
            },
            CfSheet.Row(R.drawable.ic_delete, "移除应用口令",
                subtitle = "移除后只能靠生物识别 / 设备凭据解锁",
                danger = true) {
                confirmDialog("移除应用口令",
                    "移除后，生物识别或设备凭据不可用时将无法解锁密码库。" +
                        "确定移除？", "移除", danger = true) {
                    runVaultAction("应用口令已移除") { vault.removePassphrase() }
                }
            },
        ))
    }

    private fun showSetPassphraseDialog() {
        passphraseDialog(
            title = if (vault.hasPassphrase()) "修改应用口令" else "设置应用口令",
            helper = "至少 ${VaultStore.MIN_APP_PASSPHRASE_LENGTH} 位。" +
                "只存 PBKDF2 校验哈希，不存明文，也不作为加密密钥。",
            confirmLabel = "保存",
            requireConfirm = true,
        ) { passphrase ->
            try {
                vault.setPassphrase(passphrase)
                refresh()
                CfSnack.show(activity, palette, "应用口令已保存")
                null
            } catch (e: Exception) {
                safeMessage(e)
            }
        }
    }

    /**
     * Passphrase entry dialog; [onSubmit] returns an inline error or null
     * on success (dialog then dismisses).
     */
    private fun passphraseDialog(
        title: String,
        helper: String,
        confirmLabel: String,
        requireConfirm: Boolean,
        onSubmit: (String) -> String?,
    ) {
        val p = palette
        val field = CfWidgets.input(activity, p, "应用口令",
            inputType = InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_VARIATION_PASSWORD)
        val confirmField = if (requireConfirm) {
            CfWidgets.input(activity, p, "再次输入应用口令",
                inputType = InputType.TYPE_CLASS_TEXT or
                    InputType.TYPE_TEXT_VARIATION_PASSWORD)
        } else {
            null
        }
        val error = CfWidgets.errorText(activity, p)
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(CfTheme.text(activity, helper, 13f,
                color = p.onSurfaceVariant).apply {
                setPadding(0, 0, 0, CfTheme.dp(activity, 12))
            })
            addView(field)
            if (confirmField != null) {
                addView(confirmField, LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = CfTheme.dp(activity, 10)
                })
            }
            addView(error)
        }
        CfDialogs.show(activity, p, title, content, listOf(
            CfDialogs.Action("取消") { it.dismiss() },
            CfDialogs.Action(confirmLabel, primary = true) { dialog ->
                val passphrase = field.text.toString()
                when {
                    passphrase.isEmpty() ->
                        CfWidgets.showError(error, "口令不能为空")
                    confirmField != null &&
                        confirmField.text.toString() != passphrase ->
                        CfWidgets.showError(error, "两次输入的口令不一致")
                    else -> {
                        val result = onSubmit(passphrase)
                        if (result != null) {
                            CfWidgets.showError(error, result)
                        } else {
                            dialog.dismiss()
                        }
                    }
                }
            },
        ))
        field.requestFocus()
    }

    // ------------------------------------------------------------------
    // Entry editing
    // ------------------------------------------------------------------

    private fun showAddAccountSheet() {
        if (!requireUnlockedUi()) return
        val accounts = accountsProvider()
        if (accounts.isEmpty()) {
            CfSnack.show(activity, palette, "暂无账号，先添加 Cloudflare 账号")
            return
        }
        val existingIds = vault.entries().map { it.accountId }.toSet()
        CfSheet(activity, palette).show(this, "为账号保存凭据",
            accounts.map { account ->
                CfSheet.Row(
                    R.drawable.ic_person,
                    account.displayName,
                    subtitle = if (account.id in existingIds) {
                        "已有凭据，点击编辑"
                    } else {
                        account.email ?: "未保存凭据"
                    },
                ) {
                    showEditDialog(account, vault.entryFor(account.id))
                }
            })
    }

    private fun showEditDialog(account: Account?, existing: VaultEntry?) {
        val p = palette
        val accountId = existing?.accountId ?: account?.id ?: return
        var digits = existing?.digits ?: Totp.DEFAULT_DIGITS
        var algorithm = existing?.algorithm ?: TotpAlgorithm.SHA1

        val emailField = CfWidgets.input(activity, p, "登录邮箱",
            initial = existing?.email ?: account?.email ?: "",
            inputType = InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS)
        val passwordField = CfWidgets.input(activity, p, "登录密码",
            initial = existing?.password ?: "",
            inputType = InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_VARIATION_PASSWORD)
        val secretField = CfWidgets.input(activity, p,
            "TOTP 密钥（Base32 或 otpauth:// 链接）",
            initial = existing?.totpSecret ?: "",
            inputType = InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_VARIATION_PASSWORD)
        val periodField = CfWidgets.input(activity, p, "周期（秒）",
            initial = (existing?.period ?: Totp.DEFAULT_PERIOD_SECONDS).toString(),
            inputType = InputType.TYPE_CLASS_NUMBER)
        val noteField = CfWidgets.input(activity, p, "备注（可选）",
            initial = existing?.note ?: "", singleLine = false)
        val error = CfWidgets.errorText(activity, p)

        fun labeled(label: String, field: View): LinearLayout =
            LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, CfTheme.dp(activity, 12), 0, 0)
                addView(CfWidgets.fieldLabel(activity, p, label))
                addView(field)
            }

        // Selection state lives in the digits/algorithm vars; the
        // segmented primitive owns its highlight and stays tappable
        // in any order (6 -> 8 -> 6, SHA1 -> SHA512 -> SHA1).
        val digitsSegmented = CfWidgets.segmented(activity, p, listOf(
            Triple(6, R.drawable.ic_key, "6 位"),
            Triple(8, R.drawable.ic_key, "8 位"),
        ), selected = digits) { value -> digits = value }
        val algorithmSegmented = CfWidgets.segmented(activity, p, listOf(
            Triple(0, R.drawable.ic_lock, "SHA1"),
            Triple(1, R.drawable.ic_lock, "SHA256"),
            Triple(2, R.drawable.ic_lock, "SHA512"),
        ), selected = algorithm.ordinal) { value ->
            algorithm = TotpAlgorithm.entries[value]
        }

        fun sectionHeader(title: String, subtitle: String): LinearLayout =
            LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(CfTheme.dp(activity, 4),
                    CfTheme.dp(activity, 20), CfTheme.dp(activity, 4),
                    CfTheme.dp(activity, 8))
                addView(CfTheme.text(activity, title, 13f, semibold = true,
                    color = p.onSurface).apply { tag = "vault-form-$title" })
                addView(CfTheme.text(activity, subtitle, 12f,
                    color = p.onSurfaceVariant))
            }

        fun sectionCard(rows: List<View>): LinearLayout =
            CfTheme.card(activity, p).apply {
                setPadding(CfTheme.dp(activity, 16), CfTheme.dp(activity, 4),
                    CfTheme.dp(activity, 16), CfTheme.dp(activity, 16))
                rows.forEach { addView(it) }
            }

        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(CfTheme.text(activity,
                "凭据加密保存在本机密码库，不会进入账号元数据或其导出。",
                13f, color = p.onSurfaceVariant))
            addView(sectionHeader("基本信息", "登录 Cloudflare 控制台用"))
            addView(sectionCard(listOf(
                labeled("账号", CfTheme.text(activity,
                    account?.displayName ?: accountId, 15f,
                    color = p.onSurface)),
                labeled("邮箱", emailField),
                labeled("密码", passwordField),
            )))
            addView(sectionHeader("附加信息",
                "两步验证与备注，可选；不填 TOTP 密钥则不生成验证码"))
            addView(sectionCard(listOf(
                labeled("TOTP 密钥", secretField),
                labeled("验证码位数", digitsSegmented),
                labeled("算法", algorithmSegmented),
                labeled("周期（秒）", periodField),
                labeled("备注", noteField),
            )))
            addView(error)
        }

        val actions = mutableListOf(
            CfDialogs.Action("取消") { it.dismiss() },
        )
        if (existing != null) {
            actions.add(CfDialogs.Action("删除", danger = true) { dialog ->
                dialog.dismiss()
                confirmDialog("删除凭据",
                    "删除该账号保存的邮箱、密码与 TOTP 密钥？不可恢复。",
                    "删除", danger = true) {
                    runVaultAction("凭据已删除") { vault.remove(accountId) }
                }
            })
        }
        actions.add(CfDialogs.Action("保存", primary = true) { dialog ->
            val period = periodField.text.toString().trim().toIntOrNull()
            if (period == null) {
                CfWidgets.showError(error, "周期必须是数字（秒）")
                return@Action
            }
            try {
                vault.upsert(VaultEntry(
                    accountId = accountId,
                    email = emailField.text.toString(),
                    password = passwordField.text.toString(),
                    totpSecret = secretField.text.toString(),
                    digits = digits,
                    period = period,
                    algorithm = algorithm,
                    note = noteField.text.toString(),
                    updatedAt = existing?.updatedAt ?: 0L,
                ))
                dialog.dismiss()
                refresh()
                CfSnack.show(activity, p, "凭据已保存")
            } catch (e: VaultLockedException) {
                dialog.dismiss()
                lockNow()
            } catch (e: Exception) {
                CfWidgets.showError(error, editErrorMessage(e))
            }
        })
        CfDialogs.show(activity, p,
            "${account?.displayName ?: accountId} 的凭据", content, actions)
    }

    private fun editErrorMessage(e: Exception): String {
        val message = e.message ?: return "保存失败"
        return when {
            message.contains("Base32") || message.contains("otpauth") ||
                message.contains("secret") ->
                "TOTP 密钥无效：请填 Base32 密钥或完整的 otpauth:// 链接"
            message.contains("digits") -> "验证码位数只能是 6 或 8"
            message.contains("period") -> "周期超出允许范围（5–600 秒）"
            message.contains("too long") -> "输入内容过长"
            else -> "保存失败：${safeMessage(e)}"
        }
    }

    // ------------------------------------------------------------------
    // Security settings actions
    // ------------------------------------------------------------------

    private fun autoLockLabel(minutes: Int): String = when (minutes) {
        0 -> "离开密码库页立即锁定"
        -1 -> "永不自动锁定（不推荐）"
        else -> "无操作 $minutes 分钟后锁定"
    }

    private fun showAutoLockSheet(settings: VaultSettings) {
        if (!requireUnlockedUi()) return
        CfSheet(activity, palette).show(this, "自动锁定",
            VaultSettings.AUTO_LOCK_CHOICES.map { minutes ->
                CfSheet.Row(
                    R.drawable.ic_schedule,
                    autoLockLabel(minutes),
                    trailingCheck = minutes == settings.autoLockMinutes,
                ) {
                    updateSettings(settings.copy(autoLockMinutes = minutes))
                }
            })
    }

    private fun confirmAutoSubmit(settings: VaultSettings) {
        confirmDialog("开启填充后自动提交",
            "开启后，在登录页填充邮箱和密码会立即自动提交登录表单，" +
                "不再等你确认。页面结构变化或触发验证码时可能直接失败。" +
                "默认关闭更稳妥。确定开启？",
            "开启", danger = false,
            onCancel = { refresh() },
        ) {
            updateSettings(settings.copy(autoSubmitAfterFill = true))
        }
    }

    private fun updateSettings(newSettings: VaultSettings) {
        runVaultAction(null) { vault.updateSettings(newSettings) }
    }

    private fun confirmClear() {
        if (!requireUnlockedUi()) return
        confirmDialog("清空密码库",
            "将删除全部凭据、TOTP 密钥、应用口令与安全设置，不可恢复。" +
                "账号本身与登录状态不受影响。确定清空？",
            "清空", danger = true) {
            try {
                vault.clear()
                refresh()
                CfSnack.show(activity, palette, "密码库已清空")
            } catch (e: Exception) {
                CfSnack.show(activity, palette, "清空失败：${safeMessage(e)}")
                refresh()
            }
        }
    }

    // ------------------------------------------------------------------
    // Export / import
    // ------------------------------------------------------------------

    private fun showExportDialog() {
        if (!requireUnlockedUi()) return
        val p = palette
        if (onExportVault == null) {
            CfSnack.show(activity, p, "导出文件保存尚未接线，未生成备份")
            return
        }
        val field = CfWidgets.input(activity, p, "备份口令（至少 12 位）",
            inputType = InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_VARIATION_PASSWORD)
        val confirmField = CfWidgets.input(activity, p, "再次输入备份口令",
            inputType = InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_VARIATION_PASSWORD)
        val error = CfWidgets.errorText(activity, p)
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(CfTheme.text(activity,
                "此备份包含全部登录凭据与 TOTP 密钥，用备份口令加密" +
                    "（PBKDF2 + AES-256-GCM）。确认后选择保存位置（系统" +
                    "文件选择器）。账号元数据导出永不包含" +
                    "密码库，两者是分开的。忘记备份口令将无法恢复。",
                13f, color = p.onSurfaceVariant).apply {
                setPadding(0, 0, 0, CfTheme.dp(activity, 12))
            })
            addView(field)
            addView(confirmField, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = CfTheme.dp(activity, 10)
            })
            addView(error)
        }
        CfDialogs.show(activity, p, "导出密码库备份", content, listOf(
            CfDialogs.Action("取消") { it.dismiss() },
            CfDialogs.Action("导出", primary = true) { dialog ->
                val passphrase = field.text.toString()
                when {
                    passphrase.length < 12 ->
                        CfWidgets.showError(error, "备份口令至少 12 位")
                    confirmField.text.toString() != passphrase ->
                        CfWidgets.showError(error, "两次输入的口令不一致")
                    else -> try {
                        val envelope = vault.exportEncrypted(passphrase)
                        dialog.dismiss()
                        onExportVault.invoke(envelope)
                    } catch (e: Exception) {
                        CfWidgets.showError(error,
                            "导出失败：${safeMessage(e)}")
                    }
                }
            },
        ))
        field.requestFocus()
    }

    private fun showImportEntry() {
        if (!requireUnlockedUi()) return
        val filePicker = onImportVaultFile
        if (filePicker == null) {
            showPasteImportDialog()
            return
        }
        CfSheet(activity, palette).show(this, "导入密码库备份", listOf(
            CfSheet.Row(R.drawable.ic_download, "从文件导入") {
                filePicker.invoke { text -> showImportPassphraseDialog(text) }
            },
            CfSheet.Row(R.drawable.ic_edit, "粘贴备份文本导入") {
                showPasteImportDialog()
            },
        ))
    }

    private fun showPasteImportDialog() {
        if (!requireUnlockedUi()) return
        val p = palette
        val textField = CfWidgets.input(activity, p, "粘贴备份文件内容",
            singleLine = false)
        val error = CfWidgets.errorText(activity, p)
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(textField)
            addView(error)
        }
        CfDialogs.show(activity, p, "粘贴导入", content, listOf(
            CfDialogs.Action("取消") { it.dismiss() },
            CfDialogs.Action("下一步", primary = true) { dialog ->
                val text = textField.text.toString().trim()
                if (text.isEmpty()) {
                    CfWidgets.showError(error, "备份内容不能为空")
                } else {
                    dialog.dismiss()
                    showImportPassphraseDialog(text)
                }
            },
        ))
    }

    private fun showImportPassphraseDialog(envelopeText: String) {
        // The SAF picker may have outlived the auto-lock window.
        if (!requireUnlockedUi()) return
        val p = palette
        val field = CfWidgets.input(activity, p, "备份口令",
            inputType = InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_VARIATION_PASSWORD)
        val error = CfWidgets.errorText(activity, p)
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(CfTheme.text(activity,
                "输入导出时设置的备份口令。解密后先预览，不会直接写入。",
                13f, color = p.onSurfaceVariant).apply {
                setPadding(0, 0, 0, CfTheme.dp(activity, 12))
            })
            addView(field)
            addView(error)
        }
        CfDialogs.show(activity, p, "导入密码库备份", content, listOf(
            CfDialogs.Action("取消") { it.dismiss() },
            CfDialogs.Action("预览", primary = true) { dialog ->
                val passphrase = field.text.toString()
                if (passphrase.length < 12) {
                    CfWidgets.showError(error, "备份口令至少 12 位")
                    return@Action
                }
                try {
                    val preview = vault.previewImport(envelopeText, passphrase)
                    dialog.dismiss()
                    showImportPreviewDialog(preview)
                } catch (e: VaultLockedException) {
                    dialog.dismiss()
                    lockNow()
                } catch (e: Exception) {
                    CfWidgets.showError(error,
                        "无法解密备份：口令不正确或文件已损坏")
                }
            },
        ))
        field.requestFocus()
    }

    private fun showImportPreviewDialog(preview: VaultImportPreview) {
        val p = palette
        val accountsById = accountsProvider().associateBy { it.id }
        fun names(ids: List<String>): String =
            ids.joinToString("、") { accountsById[it]?.displayName ?: it }
        val summary = buildString {
            append("备份中共 ${preview.totalEntries} 条凭据。")
            if (preview.newAccountIds.isNotEmpty()) {
                append("\n新增 ${preview.newAccountIds.size} 条：")
                append(names(preview.newAccountIds))
            }
            if (preview.conflictAccountIds.isNotEmpty()) {
                append("\n与现有凭据冲突 ${preview.conflictAccountIds.size} 条：")
                append(names(preview.conflictAccountIds))
                append("\n跳过将保留现有凭据，覆盖将用备份替换。")
            }
        }
        val actions = mutableListOf(
            CfDialogs.Action("取消") { it.dismiss() },
        )
        if (preview.conflictAccountIds.isNotEmpty()) {
            actions.add(CfDialogs.Action("跳过冲突", primary = true) { dialog ->
                dialog.dismiss()
                applyImport(preview, VaultImportStrategy.SKIP_CONFLICTS)
            })
            actions.add(CfDialogs.Action("覆盖冲突", danger = true) { dialog ->
                dialog.dismiss()
                applyImport(preview, VaultImportStrategy.OVERWRITE_CONFLICTS)
            })
        } else {
            actions.add(CfDialogs.Action("导入", primary = true) { dialog ->
                dialog.dismiss()
                applyImport(preview, VaultImportStrategy.SKIP_CONFLICTS)
            })
        }
        CfDialogs.show(activity, p, "导入预览",
            CfTheme.text(activity, summary, 14f, color = p.onSurface),
            actions)
    }

    private fun applyImport(
        preview: VaultImportPreview,
        strategy: VaultImportStrategy,
    ) {
        try {
            val result = vault.applyImport(preview, strategy)
            refresh()
            CfSnack.show(activity, palette,
                "导入完成：新增 ${result.imported}，覆盖 " +
                    "${result.overwrittenConflicts}，跳过 ${result.skippedConflicts}")
        } catch (e: VaultLockedException) {
            lockNow()
        } catch (e: Exception) {
            CfSnack.show(activity, palette, "导入失败：${safeMessage(e)}")
            refresh()
        }
    }

    // ------------------------------------------------------------------
    // Shared helpers
    // ------------------------------------------------------------------

    private fun copySecret(label: String, value: String) {
        val settings = vault.settings()
        VaultClipboard.copySensitive(activity, label, value,
            autoClear = settings.clipboardAutoClear)
        vault.touch()
        CfSnack.show(activity, palette,
            if (settings.clipboardAutoClear) {
                "已复制，15 秒后自动清除剪贴板"
            } else {
                "已复制到剪贴板"
            })
    }

    /** True (and activity noted) when unlocked; otherwise re-lock the UI. */
    private fun requireUnlockedUi(): Boolean {
        if (vault.isUnlocked) {
            vault.touch()
            return true
        }
        vault.lock()
        refresh()
        CfSnack.show(activity, palette, "密码库已锁定，请重新解锁")
        return false
    }

    private fun runVaultAction(successMessage: String?, action: () -> Unit) {
        try {
            action()
            refresh()
            if (successMessage != null) {
                CfSnack.show(activity, palette, successMessage)
            }
        } catch (e: VaultLockedException) {
            lockNow()
        } catch (e: Exception) {
            CfSnack.show(activity, palette, "操作失败：${safeMessage(e)}")
            refresh()
        }
    }

    private fun confirmDialog(
        title: String,
        message: String,
        confirmLabel: String,
        danger: Boolean,
        onCancel: () -> Unit = {},
        onConfirm: () -> Unit,
    ) {
        val p = palette
        CfDialogs.show(activity, p, title,
            CfTheme.text(activity, message, 14f, color = p.onSurface),
            listOf(
                CfDialogs.Action("取消") { dialog ->
                    dialog.dismiss()
                    onCancel()
                },
                CfDialogs.Action(confirmLabel, primary = true,
                    danger = danger) { dialog ->
                    dialog.dismiss()
                    onConfirm()
                },
            ))
    }

    /** Exception text is static/secret-free by construction; cap it anyway. */
    private fun safeMessage(e: Exception): String =
        (e.message ?: "未知错误").take(120)

    companion object {
        private const val MASK = "••••••••"
        private const val REMASK_MILLIS = 10_000L
    }
}
