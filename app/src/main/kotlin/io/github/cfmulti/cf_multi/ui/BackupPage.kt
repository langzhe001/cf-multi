package io.github.cfmulti.cf_multi.ui

import android.app.Activity
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import io.github.cfmulti.cf_multi.R
import io.github.cfmulti.cf_multi.core.BackupEngine
import io.github.cfmulti.cf_multi.core.BackupInventoryRow
import io.github.cfmulti.cf_multi.core.BackupMode
import io.github.cfmulti.cf_multi.core.BackupPreview
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Full-app backup/restore UI (Phase 3 slice A): the 备份与恢复
 * settings section and its export/import dialogs. All crypto,
 * inventory, merge and atomic-apply logic is in core.BackupEngine;
 * this file only renders and collects passphrases. The host
 * (MainActivity) implements [BackupGateway] over the encrypted KV
 * plus SAF file pickers, runs heavy work off the UI thread, and
 * invokes callbacks on the UI thread.
 *
 * Passphrases are handed over as [CharArray]; the gateway wipes
 * them. (EditText itself holds a String internally — fields are
 * cleared as soon as the value is copied out.)
 */
interface BackupGateway {
    /** Current inventory with counts, for the export preview. */
    fun inventory(
        callback: (List<BackupInventoryRow>?, String?) -> Unit)

    /**
     * Encrypt everything and save via SAF. Callback error is null
     * only after the file is actually written; cancel is an error
     * message. Wipes [passphrase].
     */
    fun export(passphrase: CharArray, callback: (String?) -> Unit)

    /** Pick + read a backup file via SAF (size-capped by host). */
    fun pickImport(callback: (ByteArray?, String?) -> Unit)

    /**
     * Decrypt [bytes] and preview against current data. The
     * decrypted payload stays in the gateway until [apply] or
     * [discardPreview]. Wipes [passphrase].
     */
    fun preview(
        bytes: ByteArray,
        passphrase: CharArray,
        callback: (BackupPreview?, String?) -> Unit,
    )

    /** Atomically apply the previewed payload in [mode]. */
    fun apply(mode: BackupMode, callback: (String?) -> Unit)

    /** Drop any previewed (decrypted) payload from memory. */
    fun discardPreview()
}

/**
 * Settings section controller: export/import rows plus a collapsed
 * security-notes block (same pattern as 安全说明). One instance per
 * SettingsPage; palette is live-read so theme rebuilds re-palette.
 */
class BackupSectionController(
    private val activity: Activity,
    private val paletteProvider: () -> CfTheme.Palette,
    private val gateway: BackupGateway,
    private val onDataChanged: () -> Unit = {},
) {
    private var notesExpanded: Boolean = false
    private var busy: Boolean = false
    private val palette: CfTheme.Palette get() = paletteProvider()

    fun rows(): List<View> {
        val p = palette
        return listOf(
            CfWidgets.row(activity, p, R.drawable.ic_download, tint = 2,
                title = "导出备份",
                subtitle = "全部账号与凭据 · 口令加密单文件 · " +
                    "不会自动同步到云端") {
                startExport()
            }.apply { tag = TAG_BACKUP_EXPORT },
            CfWidgets.row(activity, p, R.drawable.ic_storage, tint = 3,
                title = "导入备份",
                subtitle = "合并（现有优先）或覆盖 · 失败自动回滚") {
                startImport()
            }.apply { tag = TAG_BACKUP_IMPORT },
            notesBlock(p),
        )
    }

    // R.drawable has no upload icon; reuse the download glyph
    // rotated via a wrapper is overkill — ic_storage reads as
    // restore-into-app. Kept as a function so the choice is explicit.

    /** Collapsed-by-default notes: what is/isn't in the backup. */
    private fun notesBlock(p: CfTheme.Palette): View {
        val notes = listOf(
            "备份包含全部凭据：密码库（密码与 TOTP）、已保存的 " +
                "API Token、MCP 中继密钥。只用至少 " +
                "${BackupEngine.MIN_PASSPHRASE_LENGTH} 位的强口令加密" +
                "（PBKDF2-HMAC-SHA256 ${BackupEngine.ITERATIONS} 次 + " +
                "AES-256-GCM），口令丢失无法找回，请妥善保管备份文件与口令。",
            "不会自动同步到云端：文件只保存到你选择的位置，" +
                "应用不上传任何备份数据。",
        ) + BackupEngine.EXCLUDED.map { (label, reason) ->
            "不包含「$label」：$reason"
        } + listOf(
            "合并导入时现有数据优先，冲突项保留本机版本；覆盖导入" +
                "整体替换。MCP 计数器两种模式都只增不减（防重放）。" +
                "导入失败会自动回滚到导入前状态，不会留下半成品。",
        )
        val block = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        // In-place fold (Slice C): notes are built into
        // contentHost on expand and removed on collapse, so
        // collapsed text stays out of the tree exactly as
        // before, but the page/ScrollView is never rebuilt
        // and scroll position cannot jump to the top.
        var subtitleView: TextView? = null
        var chevronView: View? = null
        val contentHost = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        fun renderNotes() {
            contentHost.removeAllViews()
            if (notesExpanded) {
                contentHost.addView(CfTheme.divider(activity, p))
                contentHost.addView(LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(CfTheme.dp(activity, 16),
                        CfTheme.dp(activity, 14),
                        CfTheme.dp(activity, 16),
                        CfTheme.dp(activity, 14))
                    notes.forEachIndexed { index, text ->
                        if (index > 0) {
                            addView(View(activity),
                                LinearLayout.LayoutParams(
                                    1, CfTheme.dp(activity, 12)))
                        }
                        addView(LinearLayout(activity).apply {
                            orientation = LinearLayout.HORIZONTAL
                            addView(CfWidgets.icon(activity,
                                R.drawable.ic_info, p.onSurfaceVariant, 18))
                            addView(View(activity),
                                LinearLayout.LayoutParams(
                                    CfTheme.dp(activity, 12), 1))
                            addView(CfTheme.text(activity, text, 14f,
                                color = p.onSurface),
                                LinearLayout.LayoutParams(0,
                                    ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                        })
                    }
                })
            }
        }
        block.addView(LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(CfTheme.dp(activity, 16), CfTheme.dp(activity, 12),
                CfTheme.dp(activity, 16), CfTheme.dp(activity, 12))
            minimumHeight = CfTheme.dp(activity, 64)
            isClickable = true
            isFocusable = true
            tag = TAG_BACKUP_NOTES_TOGGLE
            contentDescription =
                if (notesExpanded) "收起备份说明" else "展开备份说明"
            setOnClickListener {
                ScrollPreserve.toggleInPlace(it) {
                    notesExpanded = !notesExpanded
                    it.contentDescription = if (notesExpanded) "收起备份说明" else "展开备份说明"
                    subtitleView?.text =
                        if (notesExpanded) "点按收起"
                        else "共 ${notes.size} 条 · 点开查看"
                    chevronView?.rotation =
                        if (notesExpanded) 180f else 0f
                    renderNotes()
                }
            }
            addView(CfWidgets.iconDisc(activity, p,
                R.drawable.ic_lock, tint = 6))
            addView(View(activity), LinearLayout.LayoutParams(
                CfTheme.dp(activity, CfTheme.ICON_TEXT_GAP), 1))
            addView(LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                addView(CfTheme.text(activity, "备份包含什么", 15f,
                    color = p.onSurface))
                addView(CfTheme.text(activity,
                    if (notesExpanded) "点按收起"
                    else "共 ${notes.size} 条 · 点开查看",
                    13f, color = p.onSurfaceVariant).apply {
                    subtitleView = this
                    setPadding(0, CfTheme.dp(activity, 2), 0, 0)
                })
            }, LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(CfWidgets.icon(activity, R.drawable.ic_expand_more,
                p.onSurfaceVariant, 20).apply {
                chevronView = this
                rotation = if (notesExpanded) 180f else 0f
            })
        })
        block.addView(contentHost)
        renderNotes()
        return block
    }

    // ------------------------------------------------------------------
    // Export
    // ------------------------------------------------------------------

    private fun startExport() {
        if (busy) return
        busy = true
        gateway.inventory { rows, error ->
            busy = false
            if (rows == null) {
                CfSnack.show(activity, palette,
                    error ?: "无法读取本机数据，未导出备份")
                return@inventory
            }
            showExportDialog(rows)
        }
    }

    private fun showExportDialog(rows: List<BackupInventoryRow>) {
        val p = palette
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        content.addView(CfTheme.text(activity,
            "备份将包含以下全部数据，其中包括全部凭据" +
                "（密码库、已保存的 API Token、MCP 中继密钥）。" +
                "文件用你设置的口令加密，不会自动同步到云端，" +
                "只保存到你下一步选择的位置。口令丢失无法找回。",
            14f, color = p.error))
        content.addView(spacer(12))
        content.addView(CfTheme.text(activity, inventoryText(rows),
            13f, color = p.onSurfaceVariant))
        content.addView(spacer(12))
        content.addView(CfTheme.text(activity,
            "不包含各账号网页登录状态（Cookie），恢复后需重新登录；" +
                "密码库在备份内，可辅助登录。",
            13f, color = p.onSurfaceVariant))
        content.addView(spacer(16))
        val passphraseField = passwordField(p,
            "备份口令（至少 ${BackupEngine.MIN_PASSPHRASE_LENGTH} 位）")
        val confirmField = passwordField(p, "再次输入口令")
        val error = CfWidgets.errorText(activity, p)
        content.addView(passphraseField)
        content.addView(spacer(10))
        content.addView(confirmField)
        content.addView(error)
        CfDialogs.show(activity, p, "导出备份", content, listOf(
            CfDialogs.Action("取消") { it.dismiss() },
            CfDialogs.Action("选择保存位置", primary = true) { dialog ->
                val passphrase = takeChars(passphraseField)
                val confirm = takeChars(confirmField)
                val problem = passphraseProblem(passphrase, confirm)
                confirm.fill('\u0000')
                if (problem != null) {
                    passphrase.fill('\u0000')
                    CfWidgets.showError(error, problem)
                    return@Action
                }
                dialog.dismiss()
                if (busy) {
                    passphrase.fill('\u0000')
                    return@Action
                }
                busy = true
                CfSnack.show(activity, palette,
                    "正在加密备份，请稍候")
                gateway.export(passphrase) { exportError ->
                    busy = false
                    CfSnack.show(activity, palette,
                        exportError ?: "备份已导出（口令加密）")
                }
            },
        ))
        passphraseField.requestFocus()
    }

    // ------------------------------------------------------------------
    // Import
    // ------------------------------------------------------------------

    private fun startImport() {
        if (busy) return
        busy = true
        gateway.pickImport { bytes, error ->
            busy = false
            if (bytes == null) {
                CfSnack.show(activity, palette,
                    error ?: "未选择备份文件")
                return@pickImport
            }
            showImportPassphraseDialog(bytes)
        }
    }

    private fun showImportPassphraseDialog(bytes: ByteArray) {
        val p = palette
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        content.addView(CfTheme.text(activity,
            "输入导出时设置的备份口令。解密只在本机进行；" +
                "口令错误或文件损坏会直接报错，不会改动现有数据。",
            14f, color = p.onSurface))
        content.addView(spacer(16))
        val passphraseField = passwordField(p, "备份口令")
        val error = CfWidgets.errorText(activity, p)
        content.addView(passphraseField)
        content.addView(error)
        CfDialogs.show(activity, p, "导入备份", content, listOf(
            CfDialogs.Action("取消") { dialog ->
                bytes.fill(0)
                dialog.dismiss()
            },
            CfDialogs.Action("解密并预览", primary = true) { dialog ->
                val passphrase = takeChars(passphraseField)
                if (passphrase.size <
                    BackupEngine.MIN_PASSPHRASE_LENGTH) {
                    passphrase.fill('\u0000')
                    CfWidgets.showError(error,
                        "口令至少 ${BackupEngine.MIN_PASSPHRASE_LENGTH} 位")
                    return@Action
                }
                dialog.dismiss()
                if (busy) {
                    passphrase.fill('\u0000')
                    bytes.fill(0)
                    return@Action
                }
                busy = true
                CfSnack.show(activity, palette, "正在解密备份，请稍候")
                gateway.preview(bytes, passphrase) { preview, previewError ->
                    busy = false
                    bytes.fill(0)
                    if (preview == null) {
                        CfSnack.show(activity, palette,
                            previewError ?: "无法解密备份，未导入")
                        return@preview
                    }
                    showPreviewDialog(preview)
                }
            },
        ))
        passphraseField.requestFocus()
    }

    private fun showPreviewDialog(preview: BackupPreview) {
        val p = palette
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        val created = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US)
            .format(Date(preview.createdAtMillis))
        content.addView(CfTheme.text(activity,
            "备份时间 $created" +
                (preview.appVersion?.let { " · 应用版本 $it" } ?: "") +
                " · 共 ${formatBytes(preview.totalIncomingBytes)}",
            13f, color = p.onSurfaceVariant))
        content.addView(spacer(12))
        content.addView(CfTheme.text(activity, previewText(preview),
            13f, color = p.onSurface))
        content.addView(spacer(12))
        content.addView(CfTheme.text(activity,
            "合并导入：并入新数据，冲突时保留本机现有版本" +
                "（设置类整项保留本机）。覆盖导入：整体替换为备份" +
                "内容，备份中没有的项会被删除。两种模式下 MCP " +
                "计数器都只增不减。导入失败自动回滚，不留半成品。" +
                "若 MCP 中继正在运行，导入会先停止它，之后需手动" +
                "重新开启。网页登录状态不在备份内，恢复后需重新登录。",
            13f, color = p.onSurfaceVariant))
        CfDialogs.show(activity, p, "导入预览", content, listOf(
            CfDialogs.Action("取消") { dialog ->
                gateway.discardPreview()
                dialog.dismiss()
            },
            CfDialogs.Action("覆盖导入", danger = true) { dialog ->
                dialog.dismiss()
                confirmOverwrite(preview)
            },
            CfDialogs.Action("合并导入", primary = true) { dialog ->
                dialog.dismiss()
                runApply(BackupMode.MERGE)
            },
        ))
    }

    private fun confirmOverwrite(preview: BackupPreview) {
        val p = palette
        CfDialogs.show(activity, p, "确认覆盖导入",
            CfTheme.text(activity,
                "本机现有账号、密码库、Token、设置等将整体替换为" +
                    "备份内容，备份中没有的项会被删除。此操作" +
                    "无法撤销（导入过程本身失败时会自动回滚）。",
                14f, color = p.error),
            listOf(
                CfDialogs.Action("取消") { dialog ->
                    gateway.discardPreview()
                    dialog.dismiss()
                },
                CfDialogs.Action("确认覆盖", primary = true,
                    danger = true) { dialog ->
                    dialog.dismiss()
                    runApply(BackupMode.OVERWRITE)
                },
            ))
    }

    private fun runApply(mode: BackupMode) {
        if (busy) {
            gateway.discardPreview()
            return
        }
        busy = true
        CfSnack.show(activity, palette, "正在导入备份，请稍候")
        gateway.apply(mode) { error ->
            busy = false
            if (error != null) {
                CfSnack.show(activity, palette, error)
                return@apply
            }
            onDataChanged()
            CfDialogs.show(activity, palette, "导入完成",
                CfTheme.text(activity,
                    "备份已导入。网页登录状态不在备份内，" +
                        "各账号需重新登录（可用密码库辅助）。" +
                        "MCP 中继如被停止，需在 MCP 页手动重新开启。",
                    14f, color = palette.onSurface),
                listOf(CfDialogs.Action("完成", primary = true) {
                    it.dismiss()
                }))
        }
    }

    // ------------------------------------------------------------------
    // Text helpers
    // ------------------------------------------------------------------

    private fun inventoryText(rows: List<BackupInventoryRow>): String =
        rows.joinToString("\n") { row ->
            val count = when {
                !row.present -> "无"
                row.count == null -> "未知数量"
                else -> "${row.count} 项"
            }
            val secret = if (row.spec.secret && row.present) {
                " · 含凭据"
            } else {
                ""
            }
            "· ${row.spec.label}（${row.spec.key}）：$count" +
                if (row.present) {
                    " · ${formatBytes(row.bytes)}$secret"
                } else {
                    ""
                }
        }

    private fun previewText(preview: BackupPreview): String {
        val lines = preview.sections.map { section ->
            val current = when {
                !section.currentPresent -> "本机无"
                section.currentCount == null -> "本机未知数量"
                else -> "本机 ${section.currentCount} 项"
            }
            val incoming = when {
                !section.incomingPresent -> "备份无"
                section.incomingCount == null -> "备份未知数量"
                else -> "备份 ${section.incomingCount} 项"
            }
            val diff = when {
                !section.incomingPresent -> ""
                section.newCount == null -> " · 新增/冲突未知"
                else -> " · 合并新增 ${section.newCount} 项" +
                    " · 冲突 ${section.conflictCount ?: 0} 项（保留本机）"
            }
            "· ${section.spec.label}：$current · $incoming$diff"
        }.toMutableList()
        val emailConflicts = preview.accountEmailConflicts
        if (emailConflicts != null && emailConflicts > 0) {
            lines.add("· 其中 $emailConflicts 个备份账号与本机邮箱+" +
                "Cloudflare 账号相同但本地 id 不同，合并时跳过" +
                "（其密码库/Token 等附属数据一并跳过）")
        }
        return lines.joinToString("\n")
    }

    private fun passwordField(
        p: CfTheme.Palette,
        hint: String,
    ): EditText = CfWidgets.input(activity, p, hint,
        inputType = InputType.TYPE_CLASS_TEXT or
            InputType.TYPE_TEXT_VARIATION_PASSWORD)

    /** Copy the field out as CharArray and clear the field. */
    private fun takeChars(field: EditText): CharArray {
        val chars = field.text.toString().toCharArray()
        field.text.clear()
        return chars
    }

    private fun passphraseProblem(
        passphrase: CharArray,
        confirm: CharArray,
    ): String? = when {
        passphrase.size < BackupEngine.MIN_PASSPHRASE_LENGTH ->
            "口令至少 ${BackupEngine.MIN_PASSPHRASE_LENGTH} 位"
        passphrase.all { it == passphrase[0] } ->
            "口令不能是单个字符重复"
        !passphrase.contentEquals(confirm) -> "两次输入的口令不一致"
        else -> null
    }

    private fun spacer(dp: Int): View = View(activity).apply {
        layoutParams = LinearLayout.LayoutParams(
            1, CfTheme.dp(activity, dp))
    }

    companion object {
        const val TAG_BACKUP_EXPORT = "backup-export"
        const val TAG_BACKUP_IMPORT = "backup-import"
        const val TAG_BACKUP_NOTES_TOGGLE = "backup-notes-toggle"

        fun formatBytes(bytes: Int): String = when {
            bytes < 1024 -> "$bytes B"
            bytes < 1024 * 1024 ->
                String.format(Locale.US, "%.1f KB", bytes / 1024.0)
            else ->
                String.format(Locale.US, "%.1f MB",
                    bytes / (1024.0 * 1024.0))
        }
    }
}
