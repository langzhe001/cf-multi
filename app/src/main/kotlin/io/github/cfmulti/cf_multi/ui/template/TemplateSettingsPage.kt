package io.github.cfmulti.cf_multi.ui.template

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import io.github.cfmulti.cf_multi.R
import io.github.cfmulti.cf_multi.ui.CfSnack
import io.github.cfmulti.cf_multi.ui.CfTheme
import io.github.cfmulti.cf_multi.ui.CfWidgets
import io.github.cfmulti.cf_multi.ui.ScrollPreserve
import java.net.URI
import java.util.concurrent.Executors

/**
 * 界面模板 overlay page (docs/template-system.md wiring slice):
 * status of the enabled/stored template, https fetch (optional
 * SHA-256 pin + optional Ed25519 key/signature) or paste-HTML import,
 * isolated preview with the sanitizer [TemplateReport], and explicit
 * Enable / Discard / Rollback-to-builtin actions.
 *
 * Safety rules enforced here, on top of [TemplateManager]:
 *  - Fetch/validation runs off the UI thread; staging + preview never
 *    change the enabled template. Only the explicit 启用此模板 tap
 *    persists, and only after re-checking that the staged candidate's
 *    SHA-256 is still exactly the hash that was previewed
 *    (hash-bound enable; [TemplateManager.enableStaged] re-validates
 *    the pin again before saving).
 *  - A preview that fails/times out in the watchdog WebView cannot be
 *    enabled from this page — re-fetch/re-paste first. The currently
 *    enabled template is untouched either way.
 *  - Status shows the source host only (never the full URL, path or
 *    query), a short SHA-256, and pin/signature status. Error copy is
 *    mapped through [redactFetchError]: no URL query, response body,
 *    pasted HTML or exception text is ever shown or logged.
 *  - Preview data is the current account's display values when the
 *    host supplies them via [previewDataProvider], else sample data.
 *    Only allowlisted [TemplateData] keys exist; there is no token /
 *    cookie / bridge placeholder to leak.
 *
 * The host must call [destroy] when the overlay closes (executor +
 * preview WebView teardown), mirroring ResourcesPage.destroy().
 * File import/export uses SAF launched from this page; the host
 * Activity must forward `onActivityResult` to [onActivityResult]
 * (same pattern as VaultPage) or the picker result never arrives.
 */
class TemplateSettingsPage(
    private val activity: Activity,
    private val manager: TemplateManager,
    private val paletteProvider: () -> CfTheme.Palette,
    /** Current-account display data for preview; null = sample data. */
    private val previewDataProvider: (() -> TemplateData)? = null,
    /** Transport seam for tests; production is https-only. */
    private val transportFactory: () -> TemplateTransport =
        { HttpsTemplateTransport() },
    /** Notified after enable / rollback so hosts can refresh. */
    private val onTemplateChanged: () -> Unit = {},
    private val onBack: (() -> Unit)? = null,
) : FrameLayout(activity) {

    private val palette: CfTheme.Palette get() = paletteProvider()
    private val executor = Executors.newSingleThreadExecutor()
    private var destroyed = false
    private var busy = false

    // Input drafts survive refresh() rebuilds.
    private var urlDraft = ""
    private var pinDraft = ""
    private var pubKeyDraft = ""
    private var signatureDraft = ""
    private var pasteDraft = ""

    /** 安全说明默认收起，点开才展开全文（不占首屏高度）。 */
    private var securityExpanded: Boolean = false

    /** 占位符参考默认收起，点开逐行点按复制。 */
    private var placeholdersExpanded: Boolean = false

    private var statusLine: String? = null
    private var errorLine: String? = null

    /** Re-runs the failed action from the error card's 重试 button.
     *  Drafts (URL/pin/paste) are kept, so retry uses the same input
     *  unless the user edits it first. */
    private var lastFailedAction: (() -> Unit)? = null

    /** Candidate awaiting the SAF export picker result. */
    private var pendingExport: TemplateCandidate? = null

    /** Preview of the staged candidate; null = nothing staged/shown. */
    private var preview: RenderedTemplate? = null

    /** SHA-256 that was previewed; enable is bound to this hash. */
    private var previewSha: String? = null
    private var previewFailed = false
    /** Watchdog reason constant (timeout/load-error/renderer-gone). */
    private var previewFailReason: String? = null
    private var previewWebView: WebView? = null
    private var previewLoadedSha: String? = null

    init {
        // A candidate staged in a previous visit is re-previewed so
        // enable is always bound to a hash shown on this page.
        manager.stagedCandidate()?.let {
            val bound = manager.previewBound(previewData())
            preview = bound?.rendered
            previewSha = bound?.sha256
        }
        refresh()
    }

    fun destroy() {
        destroyed = true
        executor.shutdownNow()
        previewWebView?.let { TemplateWebViewFactory.destroy(it) }
        previewWebView = null
        previewLoadedSha = null
    }

    // ---- actions -----------------------------------------------------

    private fun fetchFromUrl(retryUrl: String? = null) {
        if (busy || destroyed) return
        val url = (retryUrl ?: urlDraft).trim()
        if (url.isEmpty()) {
            showError("请先填写模板的 https 地址")
            return
        }
        val pin = pinDraft.trim().ifEmpty { null }
        val pubKey = pubKeyDraft.trim().ifEmpty { null }
        val signature = signatureDraft.trim().ifEmpty { null }
        inputError(pin, pubKey, signature)?.let { showError(it); return }
        busy = true
        errorLine = null
        statusLine = "正在拉取模板…"
        refresh()
        executor.execute {
            val result = try {
                TemplateFetcher.fetch(
                    url, transportFactory(), pin, pubKey, signature,
                )
            } catch (e: Exception) {
                TemplateFetchResult.Rejected("fetch failed")
            }
            activity.runOnUiThread {
                if (destroyed) return@runOnUiThread
                busy = false
                // Query/fragment may carry tokens: never keep them
                // in the visible draft after a fetch attempt.
                urlDraft = runCatching { val u = java.net.URI(url); "${u.scheme}://${u.host}" }.getOrDefault("")
                onCandidateResult(
                    result, "已拉取并生成预览，尚未启用",
                    retry = { fetchFromUrl(url) },
                )
            }
        }
    }

    private fun importPasted() {
        if (busy || destroyed) return
        val html = pasteDraft
        if (html.isBlank()) {
            showError("请先粘贴模板 HTML")
            return
        }
        val pin = pinDraft.trim().ifEmpty { null }
        val pubKey = pubKeyDraft.trim().ifEmpty { null }
        val signature = signatureDraft.trim().ifEmpty { null }
        inputError(pin, pubKey, signature)?.let { showError(it); return }
        busy = true
        errorLine = null
        statusLine = "正在校验粘贴的模板…"
        refresh()
        executor.execute {
            val result = try {
                TemplateFetcher.validateBody(
                    html.toByteArray(Charsets.UTF_8), null,
                    pin, pubKey, signature,
                )
            } catch (e: Exception) {
                TemplateFetchResult.Rejected("validate failed")
            }
            activity.runOnUiThread {
                if (destroyed) return@runOnUiThread
                busy = false
                onCandidateResult(
                    result, "已导入并生成预览，尚未启用",
                    retry = { importPasted() },
                )
            }
        }
    }

    private fun onCandidateResult(
        result: TemplateFetchResult,
        okStatus: String,
        retry: (() -> Unit)? = null,
    ) {
        when (result) {
            is TemplateFetchResult.Ok -> {
                if (!manager.stage(result.candidate)) {
                    showError("模板校验未通过，未暂存", retry)
                    return
                }
                val bound = try {
                    manager.previewBound(previewData())
                } catch (e: Exception) {
                    null
                }
                if (bound == null) {
                    showError("预览生成失败，未暂存", retry)
                    return
                }
                preview = bound.rendered
                previewSha = bound.sha256
                previewFailed = false
                previewFailReason = null
                previewLoadedSha = null
                errorLine = null
                lastFailedAction = null
                statusLine = okStatus
            }
            is TemplateFetchResult.Rejected -> {
                // Drafts stay filled; the error card offers 重试 with
                // the same input (fetch URL included).
                showError(redactFetchError(result.reason), retry)
                return
            }
        }
        refresh()
    }

    private fun enableStaged() {
        if (busy || destroyed) return
        val staged = manager.stagedCandidate()
        val expectedSha = previewSha
        if (staged == null || expectedSha == null || preview == null) {
            showError("没有可启用的预览，请先拉取或粘贴模板")
            return
        }
        if (previewFailed) {
            showError("预览渲染失败，不能启用；请重新拉取或粘贴模板")
            return
        }
        // Hash-bound enable: the staged bytes must still be exactly
        // what was previewed. Any drift discards the preview instead
        // of enabling something the user never saw.
        val actualSha = TemplateFetcher.sha256Hex(
            staged.html.toByteArray(Charsets.UTF_8),
        )
        if (staged.sha256 != expectedSha || actualSha != expectedSha) {
            preview = null
            previewSha = null
            previewLoadedSha = null
            showError("模板内容已变化，预览已失效；请重新拉取后再启用")
            return
        }
        val ok = try {
            manager.enableStaged(expectedSha)
        } catch (e: Exception) {
            false
        }
        if (!ok) {
            showError("启用失败（校验未通过），当前模板未改变")
            return
        }
        preview = null
        previewSha = null
        previewFailed = false
        previewFailReason = null
        previewLoadedSha = null
        errorLine = null
        statusLine = "自定义模板已启用，资源页将显示主题模板卡片"
        onTemplateChanged()
        refresh()
        CfSnack.show(activity, palette, "界面模板已启用")
    }

    private fun discardStaged() {
        if (busy || destroyed) return
        manager.discardStaged()
        preview = null
        previewSha = null
        previewFailed = false
        previewFailReason = null
        previewLoadedSha = null
        errorLine = null
        statusLine = "已丢弃待预览模板，当前模板未改变"
        refresh()
    }

    private fun rollbackToBuiltin() {
        if (busy || destroyed) return
        try {
            manager.rollbackToBuiltin()
        } catch (e: Exception) {
            showError("切换内置模板失败，当前模板未改变")
            return
        }
        errorLine = null
        statusLine = "已切换为内置模板（自定义模板仍保留，可重新预览启用）"
        onTemplateChanged()
        refresh()
        CfSnack.show(activity, palette, "已使用内置模板")
    }

    private fun showError(
        message: String,
        retry: (() -> Unit)? = null,
    ) {
        errorLine = message
        statusLine = null
        lastFailedAction = retry
        refresh()
    }

    /** One-tap sample: stage + preview; enable stays explicit. */
    private fun previewSample(sample: SampleTemplate) {
        if (busy || destroyed) return
        onCandidateResult(
            sample.candidate(),
            "内置样例「${sample.label}」预览中，尚未启用",
            retry = { previewSample(sample) },
        )
    }

    /** Re-preview the saved-but-disabled custom template. */
    private fun repreviewStored() {
        if (busy || destroyed) return
        if (!manager.stageStoredCustom()) {
            showError("没有已保存的自定义模板可重新预览")
            return
        }
        val bound = try {
            manager.previewBound(previewData())
        } catch (e: Exception) {
            null
        }
        if (bound == null) {
            showError("预览生成失败，当前模板未改变", { repreviewStored() })
            return
        }
        preview = bound.rendered
        previewSha = bound.sha256
        previewFailed = false
        previewFailReason = null
        previewLoadedSha = null
        errorLine = null
        lastFailedAction = null
        statusLine = "已保存模板预览中，尚未启用"
        refresh()
    }

    /**
     * Re-fetch the stored template's own source and compare SHA-256.
     * A changed template is staged as a new preview only — never
     * auto-enabled; the enabled template is untouched until the
     * user previews and taps 启用此模板.
     */
    private fun checkForUpdate() {
        if (busy || destroyed) return
        val custom = manager.state().custom
        if (custom?.sourceUrl == null) {
            showError("当前模板没有 https 来源，无法检查更新")
            return
        }
        busy = true
        errorLine = null
        lastFailedAction = null
        statusLine = "正在检查模板更新…"
        refresh()
        executor.execute {
            val result = try {
                manager.checkForUpdate(transportFactory())
            } catch (e: Exception) {
                TemplateUpdateCheck.Rejected("fetch failed")
            }
            activity.runOnUiThread {
                if (destroyed) return@runOnUiThread
                busy = false
                when (result) {
                    is TemplateUpdateCheck.UpToDate -> {
                        errorLine = null
                        statusLine = "已是最新版本（SHA-256 " +
                            "${result.sha256.take(12)}…），无需更新"
                    }
                    is TemplateUpdateCheck.UpdateAvailable -> {
                        val bound = try {
                            manager.previewBound(previewData())
                        } catch (e: Exception) {
                            null
                        }
                        preview = bound?.rendered
                        previewSha = bound?.sha256
                        previewFailed = false
                        previewFailReason = null
                        previewLoadedSha = null
                        errorLine = null
                        statusLine = "发现新版本（SHA-256 " +
                            "${result.candidate.sha256.take(12)}…），" +
                            "已生成预览，尚未启用；确认后再启用。" +
                            if (result.wasPinned) {
                                "原模板带哈希固定/签名，新版本未携带，" +
                                    "请核对新哈希。"
                            } else {
                                ""
                            }
                    }
                    is TemplateUpdateCheck.NoSource ->
                        showError("当前模板没有 https 来源，无法检查更新")
                    is TemplateUpdateCheck.Rejected -> {
                        showError(
                            "检查更新失败：" +
                                redactFetchError(result.reason) +
                                "（当前模板未改变）",
                            retry = { checkForUpdate() },
                        )
                        return@runOnUiThread
                    }
                }
                refresh()
            }
        }
    }

    /** Reload a failed preview in a fresh WebView. */
    private fun retryPreview() {
        if (busy || destroyed) return
        previewWebView?.let { TemplateWebViewFactory.destroy(it) }
        previewWebView = null
        previewFailed = false
        previewFailReason = null
        previewLoadedSha = null
        errorLine = null
        statusLine = "正在重新渲染预览…"
        refresh()
    }

    private fun copyPlaceholder(doc: TemplatePlaceholderDoc) {
        try {
            val clipboard = activity.getSystemService(
                Context.CLIPBOARD_SERVICE,
            ) as ClipboardManager
            clipboard.setPrimaryClip(
                ClipData.newPlainText("template-placeholder", doc.token),
            )
            CfSnack.show(activity, palette, "已复制 ${doc.token}")
        } catch (e: Exception) {
            showError("复制失败，请长按手动复制 ${doc.token}")
        }
    }

    // ---- SAF file import / export ------------------------------------
    // The user picks the file, so no storage permission is needed and
    // the app never sees a path. Imported bytes pass the same
    // sanitize + preview + explicit-enable path as paste/fetch.

    private fun launchFileImport() {
        if (busy || destroyed) return
        val pin = pinDraft.trim().ifEmpty { null }
        val pubKey = pubKeyDraft.trim().ifEmpty { null }
        val signature = signatureDraft.trim().ifEmpty { null }
        inputError(pin, pubKey, signature)?.let { showError(it); return }
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            // Providers report varied MIME types for .html; the
            // extension/MIME guards + content validation decide.
            type = "*/*"
            putExtra(
                Intent.EXTRA_MIME_TYPES,
                arrayOf(
                    "text/html", "text/plain",
                    "application/xhtml+xml",
                    "application/octet-stream",
                ),
            )
        }
        try {
            @Suppress("DEPRECATION")
            activity.startActivityForResult(intent, REQUEST_TEMPLATE_IMPORT)
        } catch (e: ActivityNotFoundException) {
            showError(
                "未找到可用的文件选择应用，未导入模板",
                retry = { launchFileImport() },
            )
        }
    }

    private fun launchFileExport() {
        if (busy || destroyed) return
        val custom = manager.state().custom
        if (custom == null) {
            showError("尚未保存自定义模板，没有可导出的文件")
            return
        }
        pendingExport = custom
        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "text/html"
            putExtra(
                Intent.EXTRA_TITLE,
                TemplateFileImport.exportFileName(custom),
            )
        }
        try {
            @Suppress("DEPRECATION")
            activity.startActivityForResult(intent, REQUEST_TEMPLATE_EXPORT)
        } catch (e: ActivityNotFoundException) {
            pendingExport = null
            showError(
                "未找到可用的文件保存应用，未导出模板",
                retry = { launchFileExport() },
            )
        }
    }

    /**
     * Host Activity forwards `onActivityResult` here. Returns true
     * when the request was a template SAF round-trip.
     */
    fun onActivityResult(
        requestCode: Int,
        resultCode: Int,
        data: Intent?,
    ): Boolean {
        if (destroyed) return false
        when (requestCode) {
            REQUEST_TEMPLATE_IMPORT -> {
                val uri = data?.data
                if (resultCode != Activity.RESULT_OK || uri == null) {
                    errorLine = null
                    statusLine = "已取消从文件导入，当前模板未改变"
                    refresh()
                    return true
                }
                readImportedFile(uri)
                return true
            }
            REQUEST_TEMPLATE_EXPORT -> {
                val candidate = pendingExport
                pendingExport = null
                val uri = data?.data
                if (resultCode != Activity.RESULT_OK || uri == null) {
                    errorLine = null
                    statusLine = "已取消导出模板文件"
                    refresh()
                    return true
                }
                if (candidate == null) {
                    showError(
                        "导出已中断，请重新导出",
                        retry = { launchFileExport() },
                    )
                    return true
                }
                writeExportedFile(uri, candidate)
                return true
            }
            else -> return false
        }
    }

    private fun readImportedFile(uri: Uri) {
        val pin = pinDraft.trim().ifEmpty { null }
        val pubKey = pubKeyDraft.trim().ifEmpty { null }
        val signature = signatureDraft.trim().ifEmpty { null }
        busy = true
        errorLine = null
        statusLine = "正在读取并校验模板文件…"
        refresh()
        executor.execute {
            val result = try {
                val resolver = activity.contentResolver
                val mime = try {
                    resolver.getType(uri)
                } catch (e: Exception) {
                    null
                }
                val name = try {
                    resolver.query(
                        uri,
                        arrayOf(OpenableColumns.DISPLAY_NAME),
                        null, null, null,
                    )?.use { cursor ->
                        if (cursor.moveToFirst()) {
                            cursor.getString(0)
                        } else {
                            null
                        }
                    }
                } catch (e: Exception) {
                    null
                }
                val stream = resolver.openInputStream(uri)
                    ?: throw IllegalStateException("no input stream")
                val bytes = stream.use { input ->
                    val buf = ByteArray(
                        TemplateLimits.MAX_SOURCE_BYTES + 1,
                    )
                    var read = 0
                    while (read < buf.size) {
                        val r = input.read(buf, read, buf.size - read)
                        if (r < 0) break
                        read += r
                    }
                    buf.copyOf(read) // >cap sentinel kept for rejection
                }
                TemplateFileImport.validate(
                    name, mime, bytes, pin, pubKey, signature,
                )
            } catch (e: Exception) {
                TemplateFetchResult.Rejected("template file unreadable")
            }
            activity.runOnUiThread {
                if (destroyed) return@runOnUiThread
                busy = false
                onCandidateResult(
                    result, "已从文件导入并生成预览，尚未启用",
                    retry = { launchFileImport() },
                )
            }
        }
    }

    private fun writeExportedFile(uri: Uri, candidate: TemplateCandidate) {
        busy = true
        errorLine = null
        statusLine = "正在导出模板文件…"
        refresh()
        executor.execute {
            val ok = try {
                val stream = activity.contentResolver
                    .openOutputStream(uri, "wt")
                    ?: throw IllegalStateException("no output stream")
                stream.use {
                    it.write(TemplateFileImport.exportBytes(candidate))
                }
                true
            } catch (e: Exception) {
                false
            }
            activity.runOnUiThread {
                if (destroyed) return@runOnUiThread
                busy = false
                if (ok) {
                    errorLine = null
                    lastFailedAction = null
                    statusLine = "模板文件已导出（" +
                        "${TemplateFileImport.exportFileName(candidate)}，" +
                        "SHA-256 ${candidate.sha256.take(12)}…）"
                    refresh()
                    CfSnack.show(activity, palette, "模板文件已导出")
                } else {
                    showError(
                        "导出失败：无法写入所选文件，未生成模板文件",
                        retry = { launchFileExport() },
                    )
                }
            }
        }
    }

    private fun inputError(
        pin: String?,
        pubKey: String?,
        signature: String?,
    ): String? = when {
        pin != null && !PIN_PATTERN.matches(pin) ->
            "SHA-256 固定值应为 64 位十六进制"
        (pubKey == null) != (signature == null) ->
            "Ed25519 公钥与签名需同时填写，或都留空"
        else -> null
    }

    private fun previewData(): TemplateData =
        try {
            previewDataProvider?.invoke() ?: sampleData()
        } catch (e: Exception) {
            sampleData()
        }

    // ---- rendering ---------------------------------------------------

    fun refresh() {
        if (destroyed) return
        // Fold/scroll: rebuild creates a fresh ScrollView at 0;
        // carry the old position over, restored pre-draw.
        val savedScrollY = ScrollPreserve.capture(this)
        // Detach the preview WebView before the rebuild; it is
        // re-parented into the new preview card below.
        (previewWebView?.parent as? ViewGroup)?.removeView(previewWebView)
        removeAllViews()
        val p = palette
        val backdrop = CfWidgets.backdrop(activity, p)
        addView(
            backdrop,
            LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )
        val column = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        backdrop.addView(
            column,
            LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )
        column.addView(header(p))

        val body = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, 0, CfTheme.dp(activity, CfTheme.BOTTOM_BAR_CLEARANCE_DP))
        }
        column.addView(
            ScrollView(activity).apply {
                addView(
                    body,
                    LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ),
                )
            },
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f,
            ),
        )

        errorLine?.let { body.addView(messageCard(p, it, isError = true)) }
        statusLine?.let { body.addView(messageCard(p, it, isError = false)) }

        body.addView(CfTheme.sectionTitle(activity, p, "当前模板"))
        body.addView(group(listOf(statusBlock(p))))

        body.addView(CfTheme.sectionTitle(activity, p, "内置样例（一键预览）"))
        body.addView(group(listOf(sampleBlock(p))))

        body.addView(CfTheme.sectionTitle(activity, p, "拉取模板（https）"))
        body.addView(group(listOf(fetchBlock(p))))

        body.addView(CfTheme.sectionTitle(activity, p, "从文件导入"))
        body.addView(group(listOf(fileBlock(p))))

        body.addView(CfTheme.sectionTitle(activity, p, "粘贴 HTML 导入"))
        body.addView(group(listOf(pasteBlock(p))))

        val staged = manager.stagedCandidate()
        if (staged != null && preview != null) {
            body.addView(CfTheme.sectionTitle(activity, p, "预览（尚未启用）"))
            body.addView(group(listOf(previewBlock(p, staged))))
        }

        body.addView(CfTheme.sectionTitle(activity, p, "占位符参考"))
        body.addView(group(listOf(placeholderBlock(p))))

        body.addView(CfTheme.sectionTitle(activity, p, "安全说明"))
        body.addView(group(listOf(securityBlock(p))))
        ScrollPreserve.restoreIn(this, savedScrollY)
    }

    private fun header(p: CfTheme.Palette): LinearLayout =
        LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(
                    CfTheme.dp(activity, if (onBack == null) 16 else 8),
                    CfTheme.dp(activity, 12),
                    CfTheme.dp(activity, CfTheme.GUTTER),
                    CfTheme.dp(activity, 4),
                )
                if (onBack != null) {
                    addView(
                        CfWidgets.iconButton(
                            activity, p,
                            R.drawable.ic_chevron_left, "返回",
                        ) { onBack() },
                    )
                }
                addView(
                    CfTheme.text(
                        activity, "界面模板", 20f,
                        semibold = true, color = p.onSurface,
                    ),
                    LinearLayout.LayoutParams(
                        0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f,
                    ),
                )
            })
            addView(
                CfTheme.text(
                    activity,
                    "纯 HTML+CSS 主题，隔离渲染；预览确认后才启用，" +
                        "随时可切回内置模板",
                    13f, color = p.onSurfaceVariant,
                ).apply {
                    setPadding(
                        CfTheme.dp(activity, CfTheme.GUTTER), 0,
                        CfTheme.dp(activity, CfTheme.GUTTER), 0,
                    )
                },
            )
        }

    private fun statusBlock(p: CfTheme.Palette): View {
        val state = manager.state()
        val custom = state.custom
        val customEnabled = custom != null &&
            state.enabledId == custom.id
        val block = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(
                CfTheme.dp(activity, 16), CfTheme.dp(activity, 14),
                CfTheme.dp(activity, 16), CfTheme.dp(activity, 14),
            )
        }
        block.addView(
            CfTheme.text(
                activity,
                if (customEnabled) "自定义模板已启用" else "内置模板使用中",
                15f, semibold = true, color = p.onSurface,
            ),
        )
        if (custom != null) {
            block.addView(spacer(6))
            block.addView(
                CfTheme.text(
                    activity,
                    candidateSummary(custom) +
                        if (customEnabled) "" else " · 已保存，未启用",
                    13f, color = p.onSurfaceVariant,
                ),
            )
        } else {
            block.addView(spacer(6))
            block.addView(
                CfTheme.text(
                    activity,
                    "尚未保存自定义模板。拉取或粘贴后先预览，" +
                        "确认无误再启用。",
                    13f, color = p.onSurfaceVariant,
                ),
            )
        }
        if (customEnabled) {
            block.addView(spacer(12))
            block.addView(
                CfWidgets.textButton(
                    activity, p, "使用内置模板（停用自定义）",
                ) {
                    rollbackToBuiltin()
                }.apply {
                    contentDescription = "使用内置模板"
                    gravity = Gravity.START
                },
            )
        }
        if (custom != null && !customEnabled) {
            block.addView(spacer(12))
            block.addView(
                CfWidgets.textButton(activity, p, "重新预览并启用") {
                    repreviewStored()
                }.apply {
                    contentDescription = "重新预览并启用"
                    gravity = Gravity.START
                    isEnabled = !busy
                },
            )
        }
        if (custom != null) {
            if (custom.sourceUrl != null) {
                block.addView(spacer(4))
                block.addView(
                    CfWidgets.textButton(
                        activity, p,
                        if (busy) "处理中…" else "检查模板更新",
                    ) {
                        checkForUpdate()
                    }.apply {
                        contentDescription = "检查模板更新"
                        gravity = Gravity.START
                        isEnabled = !busy
                        alpha = if (busy) 0.5f else 1f
                    },
                )
            } else {
                block.addView(spacer(8))
                block.addView(
                    CfTheme.text(
                        activity,
                        "本地模板没有 https 来源，无法检查更新。",
                        12f, color = p.onSurfaceVariant,
                    ),
                )
            }
            block.addView(spacer(4))
            block.addView(
                CfWidgets.textButton(activity, p, "导出模板文件") {
                    launchFileExport()
                }.apply {
                    contentDescription = "导出模板文件"
                    gravity = Gravity.START
                    isEnabled = !busy
                },
            )
        }
        return block
    }

    /**
     * Built-in samples: one tap stages + previews; the explicit
     * 启用此模板 tap in the preview card is still what enables.
     * State is explicit per sample （已启用 / 预览中）.
     */
    private fun sampleBlock(p: CfTheme.Palette): View {
        val state = manager.state()
        val stagedSha = manager.stagedCandidate()?.sha256
        val block = formBlock()
        SAMPLE_TEMPLATES.forEachIndexed { index, sample ->
            if (index > 0) block.addView(spacer(14))
            val enabled = state.custom?.sha256 == sample.sha256 &&
                state.enabledId == state.custom?.id
            val previewing = stagedSha == sample.sha256 && preview != null
            block.addView(
                CfTheme.text(
                    activity,
                    sample.label + when {
                        enabled -> " · 已启用"
                        previewing -> " · 预览中（尚未启用）"
                        else -> ""
                    },
                    15f, semibold = true, color = p.onSurface,
                ),
            )
            block.addView(spacer(4))
            block.addView(
                CfTheme.text(
                    activity, sample.description,
                    13f, color = p.onSurfaceVariant,
                ),
            )
            block.addView(spacer(8))
            block.addView(
                CfWidgets.textButton(
                    activity, p,
                    if (enabled) "已启用此样例" else "预览此样例",
                ) {
                    previewSample(sample)
                }.apply {
                    contentDescription = "预览样例：${sample.label}"
                    gravity = Gravity.START
                    isEnabled = !busy && !enabled
                    alpha = if (isEnabled) 1f else 0.5f
                },
            )
        }
        block.addView(spacer(10))
        block.addView(
            CfTheme.text(
                activity,
                "样例与拉取的模板走同一条净化、预览、确认启用流程；" +
                    "启用后可导出文件作为自己主题的起点。",
                12f, color = p.onSurfaceVariant,
            ),
        )
        return block
    }

    private fun fileBlock(p: CfTheme.Palette): View {
        val block = formBlock()
        block.addView(
            CfTheme.text(
                activity,
                "选择 .html / .htm / .txt 模板文件（上限 256KB）。" +
                    "导入后同样先净化预览，确认后才启用；" +
                    "上方 SHA-256 / 签名填写时一并校验。",
                13f, color = p.onSurfaceVariant,
            ),
        )
        block.addView(spacer(12))
        block.addView(
            CfWidgets.primaryButton(
                activity, p,
                if (busy) "处理中…" else "从文件导入并预览",
                iconRes = R.drawable.ic_download,
            ) { launchFileImport() }.apply {
                contentDescription = "从文件导入并预览"
                isEnabled = !busy
                alpha = if (busy) 0.5f else 1f
            },
        )
        return block
    }

    /**
     * Placeholder reference: every allowlisted key with its meaning;
     * tap a row to copy `{{key}}`. The list is generated from
     * [TemplatePlaceholderCatalog], which a test pins to the
     * allowlist exactly — no secret key can appear here.
     */
    private fun placeholderBlock(p: CfTheme.Palette): View {
        val block = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        block.addView(LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(
                CfTheme.dp(activity, 16), CfTheme.dp(activity, 12),
                CfTheme.dp(activity, 16), CfTheme.dp(activity, 12),
            )
            minimumHeight = CfTheme.dp(activity, 64)
            isClickable = true
            isFocusable = true
            tag = TAG_PLACEHOLDER_TOGGLE
            contentDescription =
                if (placeholdersExpanded) "收起占位符参考" else "展开占位符参考"
            setOnClickListener {
                placeholdersExpanded = !placeholdersExpanded
                refresh()
            }
            addView(
                CfWidgets.iconDisc(
                    activity, p, R.drawable.ic_content_copy, tint = 6,
                ),
            )
            addView(
                View(activity),
                LinearLayout.LayoutParams(
                    CfTheme.dp(activity, CfTheme.ICON_TEXT_GAP), 1,
                ),
            )
            addView(
                LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    addView(
                        CfTheme.text(
                            activity, "可用占位符", 15f,
                            color = p.onSurface,
                        ),
                    )
                    addView(
                        CfTheme.text(
                            activity,
                            if (placeholdersExpanded) {
                                "点按一行复制 {{键名}}"
                            } else {
                                "共 ${TemplatePlaceholderCatalog.entries.size} 个" +
                                    " · 点开查看"
                            },
                            13f, color = p.onSurfaceVariant,
                        ).apply {
                            setPadding(0, CfTheme.dp(activity, 2), 0, 0)
                        },
                    )
                },
                LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f,
                ),
            )
            addView(
                CfWidgets.icon(
                    activity, R.drawable.ic_expand_more,
                    p.onSurfaceVariant, 20,
                ).apply {
                    rotation = if (placeholdersExpanded) 180f else 0f
                },
            )
        })
        if (placeholdersExpanded) {
            block.addView(CfTheme.divider(activity, p))
            block.addView(
                noteBlock(
                    p,
                    "占位符只在文本中替换（不能写在属性或样式里），" +
                        "数值缺失时显示为空。没有 Token、Cookie、" +
                        "密码等占位符。点按一行复制。",
                ),
            )
            for (doc in TemplatePlaceholderCatalog.entries) {
                block.addView(CfTheme.divider(activity, p))
                block.addView(LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(
                        CfTheme.dp(activity, 16), CfTheme.dp(activity, 10),
                        CfTheme.dp(activity, 16), CfTheme.dp(activity, 10),
                    )
                    isClickable = true
                    isFocusable = true
                    contentDescription = "复制占位符 ${doc.token}"
                    setOnClickListener { copyPlaceholder(doc) }
                    addView(
                        CfTheme.text(
                            activity, doc.token, 14f,
                            semibold = true, color = p.onSurface,
                        ),
                    )
                    addView(
                        CfTheme.text(
                            activity,
                            doc.meaning +
                                if (doc.isNumber) " · 数字" else " · 文本",
                            13f, color = p.onSurfaceVariant,
                        ).apply {
                            setPadding(0, CfTheme.dp(activity, 2), 0, 0)
                        },
                    )
                })
            }
        }
        return block
    }

    private fun fetchBlock(p: CfTheme.Palette): View {
        val block = formBlock()
        block.addView(CfWidgets.fieldLabel(activity, p, "模板地址（https）"))
        block.addView(
            draftInput(
                p, "https://example.com/theme.html", urlDraft,
                InputType.TYPE_CLASS_TEXT or
                    InputType.TYPE_TEXT_VARIATION_URI,
                description = "模板地址",
            ) { urlDraft = it },
        )
        block.addView(spacer(12))
        block.addView(
            CfWidgets.fieldLabel(activity, p, "SHA-256 固定值（可选）"),
        )
        block.addView(
            draftInput(
                p, "64 位十六进制，内容不符则拒绝", pinDraft,
                InputType.TYPE_CLASS_TEXT,
                description = "SHA-256 固定值",
            ) { pinDraft = it },
        )
        block.addView(spacer(12))
        block.addView(
            CfWidgets.fieldLabel(
                activity, p, "Ed25519 公钥（可选，base64）",
            ),
        )
        block.addView(
            draftInput(
                p, "与签名同时填写时校验", pubKeyDraft,
                InputType.TYPE_CLASS_TEXT,
                description = "Ed25519 公钥",
            ) { pubKeyDraft = it },
        )
        block.addView(spacer(12))
        block.addView(
            CfWidgets.fieldLabel(
                activity, p, "Ed25519 签名（可选，base64）",
            ),
        )
        block.addView(
            draftInput(
                p, "对模板原始字节的签名", signatureDraft,
                InputType.TYPE_CLASS_TEXT,
                description = "Ed25519 签名",
            ) { signatureDraft = it },
        )
        block.addView(spacer(14))
        block.addView(
            CfWidgets.primaryButton(
                activity, p,
                if (busy) "处理中…" else "拉取并预览",
                iconRes = R.drawable.ic_download,
            ) { fetchFromUrl() }.apply {
                contentDescription = "拉取并预览"
                isEnabled = !busy
                alpha = if (busy) 0.5f else 1f
            },
        )
        return block
    }

    private fun pasteBlock(p: CfTheme.Palette): View {
        val block = formBlock()
        block.addView(CfWidgets.fieldLabel(activity, p, "模板 HTML"))
        val input = CfWidgets.input(
            activity, p, "<style>…</style><div>{{note}}</div>",
            initial = pasteDraft, singleLine = false,
        ).apply {
            contentDescription = "粘贴模板 HTML"
            minLines = 4
            maxLines = 8
            gravity = Gravity.TOP or Gravity.START
            addTextChangedListener(draftWatcher { pasteDraft = it })
        }
        block.addView(input)
        block.addView(spacer(12))
        block.addView(
            CfWidgets.primaryButton(
                activity, p,
                if (busy) "处理中…" else "导入并预览",
                iconRes = R.drawable.ic_content_copy,
            ) { importPasted() }.apply {
                contentDescription = "导入并预览"
                isEnabled = !busy
                alpha = if (busy) 0.5f else 1f
            },
        )
        return block
    }

    private fun previewBlock(
        p: CfTheme.Palette,
        staged: TemplateCandidate,
    ): View {
        val rendered = preview ?: return noteBlock(p, "暂无预览")
        val block = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(
                CfTheme.dp(activity, 16), CfTheme.dp(activity, 14),
                CfTheme.dp(activity, 16), CfTheme.dp(activity, 14),
            )
        }
        block.addView(
            CfTheme.text(
                activity, candidateSummary(staged),
                13f, color = p.onSurfaceVariant,
            ),
        )
        block.addView(spacer(10))
        if (previewFailed) {
            block.addView(
                CfTheme.text(
                    activity,
                    "预览渲染失败（${previewFailText(previewFailReason)}），" +
                        "已保留当前模板；此模板不能启用。" +
                        "可重新渲染预览，或重新拉取 / 导入。",
                    13f, color = p.error,
                ),
            )
            block.addView(spacer(8))
            block.addView(
                CfWidgets.textButton(activity, p, "重新渲染预览") {
                    retryPreview()
                }.apply {
                    contentDescription = "重新渲染预览"
                    gravity = Gravity.START
                },
            )
        } else {
            val webView = previewWebView
                ?: TemplateWebViewFactory.create(activity).also {
                    previewWebView = it
                }
            webView.tag = TAG_PREVIEW_WEBVIEW
            webView.contentDescription = "模板预览"
            block.addView(
                webView,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    CfTheme.dp(activity, PREVIEW_HEIGHT_DP),
                ),
            )
            if (previewLoadedSha != staged.sha256) {
                previewLoadedSha = staged.sha256
                TemplateWebViewFactory.load(
                    webView, rendered,
                    onFinished = { /* preview visible; nothing to do */ },
                    onFailure = { reason ->
                        if (!destroyed) {
                            previewFailed = true
                            previewFailReason = reason
                            refresh()
                        }
                    },
                )
            }
        }
        block.addView(spacer(10))
        block.addView(
            CfTheme.text(
                activity, reportSummary(rendered.report),
                13f, color = p.onSurfaceVariant,
            ),
        )
        block.addView(spacer(14))
        block.addView(
            CfWidgets.primaryButton(
                activity, p, "启用此模板",
                iconRes = R.drawable.ic_check,
            ) { enableStaged() }.apply {
                contentDescription = "启用此模板"
                isEnabled = !busy && !previewFailed
                alpha = if (isEnabled) 1f else 0.5f
            },
        )
        block.addView(spacer(4))
        block.addView(
            CfWidgets.textButton(activity, p, "丢弃此模板") {
                discardStaged()
            }.apply {
                contentDescription = "丢弃此模板"
            },
        )
        return block
    }

    // ---- small builders ------------------------------------------------

    private fun formBlock(): LinearLayout = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(
            CfTheme.dp(activity, 16), CfTheme.dp(activity, 14),
            CfTheme.dp(activity, 16), CfTheme.dp(activity, 14),
        )
    }

    private fun draftInput(
        p: CfTheme.Palette,
        hint: String,
        initial: String,
        inputType: Int,
        description: String,
        onChange: (String) -> Unit,
    ): EditText = CfWidgets.input(
        activity, p, hint, initial = initial, inputType = inputType,
    ).apply {
        contentDescription = description
        addTextChangedListener(draftWatcher(onChange))
    }

    private fun draftWatcher(onChange: (String) -> Unit): TextWatcher =
        object : TextWatcher {
            override fun beforeTextChanged(
                s: CharSequence?, start: Int, count: Int, after: Int,
            ) = Unit

            override fun onTextChanged(
                s: CharSequence?, start: Int, before: Int, count: Int,
            ) = Unit

            override fun afterTextChanged(s: Editable?) {
                onChange(s?.toString() ?: "")
            }
        }

    private fun messageCard(
        p: CfTheme.Palette,
        text: String,
        isError: Boolean,
    ): View {
        val card = CfTheme.card(activity, p).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply {
                marginStart = CfTheme.dp(activity, CfTheme.GUTTER)
                marginEnd = CfTheme.dp(activity, CfTheme.GUTTER)
                topMargin = CfTheme.dp(activity, 12)
            }
        }
        val inner = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(
                CfTheme.dp(activity, 16), CfTheme.dp(activity, 12),
                CfTheme.dp(activity, 16), CfTheme.dp(activity, 12),
            )
        }
        inner.addView(
            CfTheme.text(
                activity, text, 13f,
                color = if (isError) p.error else p.onSurfaceVariant,
            ),
        )
        val retry = if (isError) lastFailedAction else null
        if (retry != null) {
            inner.addView(spacer(6))
            inner.addView(
                CfWidgets.textButton(activity, p, "重试") { retry() }
                    .apply {
                        contentDescription = "重试"
                        gravity = Gravity.START
                        isEnabled = !busy
                    },
            )
        }
        card.addView(inner)
        return card
    }

    /** Group card with hairline dividers inset 60dp between rows. */
    private fun group(rows: List<View>): FrameLayout {
        val p = palette
        val card = CfTheme.card(activity, p)
        rows.forEachIndexed { index, row ->
            if (index > 0) card.addView(CfTheme.divider(activity, p))
            card.addView(row)
        }
        return FrameLayout(activity).apply {
            setPadding(
                CfTheme.dp(activity, CfTheme.GUTTER), 0,
                CfTheme.dp(activity, CfTheme.GUTTER), 0,
            )
            addView(
                card,
                LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ),
            )
        }
    }


    /**
     * Collapsed-by-default 安全说明: one tappable header row; the
     * isolation note plus the fetch/paste footnotes (moved here
     * verbatim) render only after a tap.
     */
    private fun securityBlock(p: CfTheme.Palette): View {
        val notes = listOf(
            SECURITY_NOTE,
            "拉取不带 Cookie、Token 或账号信息；仅 https，" +
                "大小上限 256KB。地址只显示域名，不记录查询参数。",
            "粘贴内容同样经过净化与预览；上方 SHA-256 / 签名" +
                "填写时一并校验。",
        )
        val block = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        // In-place fold (Slice C): notes built into contentHost
        // on expand, removed on collapse; page/ScrollView is
        // never rebuilt, so scroll cannot jump to the top.
        var subtitleView: TextView? = null
        var chevronView: View? = null
        val contentHost = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        fun renderNotes() {
            contentHost.removeAllViews()
            if (securityExpanded) {
                contentHost.addView(CfTheme.divider(activity, p))
                notes.forEach { note ->
                    contentHost.addView(noteBlock(p, note))
                }
            }
        }
        block.addView(LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(
                CfTheme.dp(activity, 16), CfTheme.dp(activity, 12),
                CfTheme.dp(activity, 16), CfTheme.dp(activity, 12),
            )
            minimumHeight = CfTheme.dp(activity, 64)
            isClickable = true
            isFocusable = true
            tag = TAG_SECURITY_TOGGLE
            contentDescription =
                if (securityExpanded) "收起安全说明" else "展开安全说明"
            setOnClickListener {
                ScrollPreserve.toggleInPlace(it) {
                    securityExpanded = !securityExpanded
                    it.contentDescription =
                        if (securityExpanded) "收起安全说明"
                        else "展开安全说明"
                    subtitleView?.text =
                        if (securityExpanded) "点按收起"
                        else "共 ${notes.size} 条 · 点开查看"
                    chevronView?.rotation =
                        if (securityExpanded) 180f else 0f
                    renderNotes()
                }
            }
            addView(
                CfWidgets.iconDisc(
                    activity, p, R.drawable.ic_lock, tint = 6,
                ),
            )
            addView(
                View(activity),
                LinearLayout.LayoutParams(
                    CfTheme.dp(activity, CfTheme.ICON_TEXT_GAP), 1,
                ),
            )
            addView(
                LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    addView(
                        CfTheme.text(
                            activity, "模板隔离说明", 15f,
                            color = p.onSurface,
                        ),
                    )
                    addView(
                        CfTheme.text(
                            activity,
                            if (securityExpanded) {
                                "点按收起"
                            } else {
                                "共 ${notes.size} 条 · 点开查看"
                            },
                            13f, color = p.onSurfaceVariant,
                        ).apply {
                            subtitleView = this
                            setPadding(0, CfTheme.dp(activity, 2), 0, 0)
                        },
                    )
                },
                LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f,
                ),
            )
            addView(
                CfWidgets.icon(
                    activity, R.drawable.ic_expand_more,
                    p.onSurfaceVariant, 20,
                ).apply {
                    chevronView = this
                    rotation = if (securityExpanded) 180f else 0f
                },
            )
        })
        block.addView(contentHost)
        renderNotes()
        return block
    }

    private fun noteBlock(p: CfTheme.Palette, text: String): TextView =
        CfTheme.text(activity, text, 13f, color = p.onSurfaceVariant)
            .apply {
                setPadding(
                    CfTheme.dp(activity, 16), CfTheme.dp(activity, 12),
                    CfTheme.dp(activity, 16), CfTheme.dp(activity, 12),
                )
            }

    private fun spacer(dp: Int): View = View(activity).apply {
        layoutParams = LinearLayout.LayoutParams(1, CfTheme.dp(activity, dp))
    }

    companion object {
        const val TAG_PREVIEW_WEBVIEW = "template-preview-webview"
        const val TAG_SECURITY_TOGGLE = "template-security-toggle"
        const val TAG_PLACEHOLDER_TOGGLE = "template-placeholder-toggle"

        /** SAF request codes; host forwards results to the page. */
        const val REQUEST_TEMPLATE_IMPORT = 0xCF06
        const val REQUEST_TEMPLATE_EXPORT = 0xCF07
        private const val PREVIEW_HEIGHT_DP = 240
        private val PIN_PATTERN = Regex("^[0-9a-fA-F]{64}$")

        private const val SECURITY_NOTE =
            "模板是纯 HTML+CSS、零 JavaScript，在隔离 WebView 中渲染：" +
                "无脚本、无桥接、不能联网、不能跳转，也读不到 Token、" +
                "Cookie 或密码。模板只能显示备注、邮箱、Account ID " +
                "与用量数字。脚本、表单、远程图片等会被净化剥离，" +
                "预览报告会列明。渲染失败时自动回退内置仪表盘。"

        /** Sample preview values for EVERY allowlisted key, so a
         *  sample/full template previews with no blank numbers. */
        fun sampleData(): TemplateData = TemplateData.from(
            TemplatePlaceholderCatalog.entries.associate {
                it.key to it.example
            },
        ).first

        /** Watchdog reason constant -> user copy (never raw detail). */
        fun previewFailText(reason: String?): String = when (reason) {
            TemplateWebViewFactory.FAIL_TIMEOUT -> "渲染超时"
            TemplateWebViewFactory.FAIL_RENDERER_GONE -> "渲染进程已退出"
            TemplateWebViewFactory.FAIL_LOAD_ERROR -> "页面加载错误"
            else -> "未知渲染错误"
        }

        /** Host only — never path/query/userinfo of the source URL. */
        fun sourceHost(sourceUrl: String?): String {
            if (sourceUrl.isNullOrBlank()) return "本地粘贴"
            val host = try {
                URI(sourceUrl).host
            } catch (e: Exception) {
                null
            }
            return host?.ifBlank { null } ?: "未知来源"
        }

        /** One-line provenance: id · origin · short hash · pin/sig. */
        fun candidateSummary(candidate: TemplateCandidate): String =
            buildString {
                append(candidate.id)
                val sample = sampleTemplateForSha(candidate.sha256)
                if (sample != null) {
                    append(" · 内置样例「").append(sample.label).append("」")
                } else {
                    append(" · 来源 ").append(sourceHost(candidate.sourceUrl))
                }
                append(" · SHA-256 ").append(candidate.sha256.take(12)).append("…")
                append(
                    if (candidate.pinnedSha256 != null) {
                        " · 已固定哈希"
                    } else {
                        " · 未固定哈希"
                    },
                )
                append(
                    if (candidate.signatureVerified) {
                        " · 签名已验证"
                    } else {
                        " · 签名未验证"
                    },
                )
            }

        /** Sanitizer report as user-facing lines (capped lists). */
        fun reportSummary(report: TemplateReport): String {
            if (report.isClean && report.droppedDataKeys.isEmpty()) {
                return "净化报告：未发现需剥离的标签、属性、样式" +
                    "或未知占位符。"
            }
            fun capped(items: List<String>): String =
                items.take(12).joinToString("、") +
                    if (items.size > 12) " 等 ${items.size} 项" else ""
            val lines = mutableListOf("净化报告（以下内容已被剥离或忽略）：")
            if (report.strippedTags.isNotEmpty()) {
                lines += "标签：${capped(report.strippedTags)}"
            }
            if (report.strippedAttrs.isNotEmpty()) {
                lines += "属性：${capped(report.strippedAttrs)}"
            }
            if (report.strippedCss.isNotEmpty()) {
                lines += "样式：${capped(report.strippedCss)}"
            }
            if (report.unknownPlaceholders.isNotEmpty()) {
                lines += "未知占位符（显示为空）：" +
                    capped(report.unknownPlaceholders)
            }
            if (report.droppedDataKeys.isNotEmpty()) {
                lines += "未提供的数据项：" +
                    capped(report.droppedDataKeys)
            }
            if (report.limits.isNotEmpty()) {
                lines += "超出上限被截断：" + capped(report.limits)
            }
            return lines.joinToString("\n")
        }

        /**
         * Map a fetcher rejection to redacted user copy. The raw
         * reason is matched by category only — it is never echoed,
         * so no URL, query, body or exception text can leak into
         * the UI (or a screenshot / log of it).
         */
        fun redactFetchError(reason: String): String = when {
            reason.contains("only https", ignoreCase = true) ->
                "只允许 https:// 模板地址"
            reason.contains("credentials", ignoreCase = true) ->
                "地址不能包含账号密码"
            reason.contains("fragment", ignoreCase = true) ->
                "地址不能包含 # 片段"
            reason.contains("no host", ignoreCase = true) ||
                reason.contains("unparseable", ignoreCase = true) ->
                "模板地址无效"
            reason.contains("redirect", ignoreCase = true) ->
                "模板地址重定向异常（次数过多或目标不安全），已拒绝"
            reason.contains("pin mismatch", ignoreCase = true) ->
                "SHA-256 与固定值不一致，已拒绝（内容可能已被替换）"
            reason.contains("signature", ignoreCase = true) ->
                "Ed25519 签名校验未通过，已拒绝"
            reason.contains("content-type", ignoreCase = true) ->
                "该地址返回的不是 HTML 文本，已拒绝"
            reason.contains("exceeds", ignoreCase = true) ->
                "模板超过 256KB 大小上限，已拒绝"
            reason.contains("empty", ignoreCase = true) ->
                "模板内容为空"
            reason.contains("UTF-8", ignoreCase = true) ->
                "模板不是有效的 UTF-8 文本，已拒绝"
            reason.contains("local template hosts", ignoreCase = true) ||
                reason.contains("non-public", ignoreCase = true) ->
                "模板地址指向本地/内网主机，已拒绝"
            reason.contains("control characters", ignoreCase = true) ||
                reason.contains("without BOM", ignoreCase = true) ||
                reason.contains("UTF-7", ignoreCase = true) ->
                "模板包含不允许的控制字符或编码标记，已拒绝"
            reason.contains("file type not allowed", ignoreCase = true) ->
                "所选文件不是模板文本文件（需 .html / .htm / .txt），已拒绝"
            reason.contains("file unreadable", ignoreCase = true) ->
                "无法读取所选模板文件，请重新选择"
            reason.contains("fetch failed", ignoreCase = true) ->
                "拉取失败，请检查地址与网络后重试（地址已保留）"
            reason.contains("update failed validation", ignoreCase = true) ->
                "新版本模板校验未通过，已拒绝（当前模板未改变）"
            reason.startsWith("HTTP ") ->
                "拉取失败（HTTP " +
                    reason.removePrefix("HTTP ").take(3)
                        .filter { it.isDigit() } +
                    "），请检查地址后重试"
            else -> "拉取失败，请检查地址与网络后重试"
        }
    }
}
