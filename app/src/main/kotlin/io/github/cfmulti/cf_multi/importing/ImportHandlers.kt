package io.github.cfmulti.cf_multi.importing

/**
 * Import route handlers, port of Flutter lib/native_bridge.dart
 * CfImportHandlers (blocking versions; call off the main thread).
 * User-facing error copy is copied exactly from the source.
 */
class ImportHandlers(
    private val store: ImportAccountStore,
    private val profileSink: ProfileCookieSink,
    private val passphraseCrypto: PassphraseCrypto,
    private val httpGet: TokenHttpGet = CloudflareApiHttpClient,
) {

    /**
     * API token route: verify + metadata prefill ONLY. The token is held
     * in memory for these calls and then cleared; it is never persisted
     * and never marks the account logged in (token != dashboard session,
     * [TokenVerification.isDashboardLogin] is always false).
     * Throws with a user-readable message on verify failure.
     */
    fun applyToken(accountId: String, token: String) {
        val session = TokenImportSession().apply { setToken(token) }
        try {
            val verification = verifyApiToken(session.requireToken(), httpGet)
            if (!verification.isActive) {
                val detail = verification.errors.ifEmpty {
                    listOf("status=${verification.status ?: "unknown"}")
                }.joinToString("; ")
                throw IllegalStateException("API Token 验证未通过：$detail")
            }
            // Prefill is best-effort: a scoped token may not read
            // /accounts or /user (403) — that degrades prefill, not the
            // verification.
            var cloudflareAccountId: String? = null
            try {
                val response = httpGet.get(
                    buildAccountsListRequest(session.requireToken()),
                )
                if (response.statusCode == 200) {
                    val accounts = parseAccountsList(response.body)
                    if (accounts.isNotEmpty()) {
                        cloudflareAccountId = accounts.first().id
                    }
                }
            } catch (_: Exception) {
                cloudflareAccountId = null
            }
            var email: String? = null
            try {
                val response = httpGet.get(buildUserRequest(session.requireToken()))
                email = parseCfUserEmail(response.statusCode, response.body)
            } catch (_: Exception) {
                email = null
            }
            store.applyTokenPrefill(accountId, email, cloudflareAccountId)
        } finally {
            session.clear()
        }
    }

    /**
     * Global API Key route: same metadata-prefill-only contract as the
     * token route, via X-Auth-Email + X-Auth-Key against GET /user
     * (docs/import-research.md §2; no tokens/verify surface exists for a
     * global key). The key is full-access and unscoped — held in memory
     * only, cleared after, never persisted, never a dashboard login.
     */
    fun applyGlobalKey(accountId: String, email: String, key: String) {
        val session = TokenImportSession().apply { setToken(key) }
        try {
            val userResponse = httpGet.get(
                buildGlobalKeyUserRequest(email, session.requireToken()),
            )
            val verifiedEmail = parseCfUserEmail(
                userResponse.statusCode, userResponse.body,
            ) ?: throw IllegalStateException(
                "Global API Key 验证未通过（HTTP ${userResponse.statusCode}）",
            )
            var cloudflareAccountId: String? = null
            try {
                val response = httpGet.get(
                    buildGlobalKeyAccountsRequest(email, session.requireToken()),
                )
                if (response.statusCode == 200) {
                    val accounts = parseAccountsList(response.body)
                    if (accounts.isNotEmpty()) {
                        cloudflareAccountId = accounts.first().id
                    }
                }
            } catch (_: Exception) {
                cloudflareAccountId = null
            }
            store.applyTokenPrefill(accountId, verifiedEmail, cloudflareAccountId)
        } finally {
            session.clear()
        }
    }

    /**
     * Cookie route: parse (domain-bound, expired separated) -> profile
     * import -> loginPending （未检测， awaiting navigation verification).
     * Never claims loggedIn. Fails closed when the device WebView lacks
     * MULTI_PROFILE: cookies must not land in a shared jar.
     */
    fun applyCookies(accountId: String, raw: String, format: CookieFormat) {
        val result = when (format) {
            CookieFormat.JSON -> CookieImport.parseJson(raw)
            CookieFormat.NETSCAPE -> CookieImport.parseNetscape(raw)
            CookieFormat.HEADER -> CookieImport.parseHeader(raw)
            CookieFormat.AUTO -> throw IllegalArgumentException(
                "cookie format was not resolved before import",
            )
        }
        if (!result.hasUsable) {
            // summary() carries names/domains only — safe to show.
            throw IllegalArgumentException("没有可导入的 Cookie。\n${result.summary()}")
        }
        if (!profileSink.multiProfileSupported()) {
            throw IllegalStateException(
                "设备 WebView 不支持 MULTI_PROFILE 隔离，已拒绝导入 Cookie" +
                    "（不会写入共享 profile）。请更新 Android System WebView 后重试。",
            )
        }
        profileSink.importCookies(accountId, result.accepted)
        store.markLoginPending(accountId, credentialKind = "cookie")
    }

    /**
     * Encrypted metadata export: metadata JSON (no secrets) -> passphrase
     * encryption. Returns the envelope string for the page to copy.
     */
    fun exportMetadataEncrypted(passphrase: String): String {
        val policy = validatePassphrase(passphrase)
        if (!policy.valid) {
            throw ExportImportException(
                "口令不符合要求：${policy.errors.joinToString("; ")}",
            )
        }
        val plaintext = exportMetadata(store.metadataAccounts())
        val envelope = passphraseCrypto.encrypt(plaintext, passphrase)
        if (envelope.isEmpty() || envelope == plaintext) {
            // No plaintext fallback, ever.
            throw IllegalStateException("加密导出失败，未生成内容")
        }
        // Full structural validation of what we are about to hand out.
        decodeCredentialsEnvelope(envelope)
        return envelope
    }

    /**
     * Encrypted metadata import: envelope validation -> decrypt -> core
     * validation (format/version, secret-key rejection, duplicate ids,
     * login-state downgrade) -> replaceAll + persist. An empty account
     * list is refused so a stray payload cannot wipe every account.
     */
    fun importMetadataEncrypted(payload: String, passphrase: String) {
        // Validate structure before any KDF work on hostile input.
        decodeCredentialsEnvelope(payload)
        val plaintext = passphraseCrypto.decrypt(payload, passphrase)
        val accounts = importMetadata(plaintext)
        if (accounts.isEmpty()) {
            throw ExportImportException("导入内容里没有账号，未做任何更改")
        }
        // No orphan profiles: accounts removed by the wholesale replace
        // lose their isolated WebView profile (cookies included) BEFORE
        // the list changes. Any deletion failure aborts the import
        // untouched, rather than leaving unreachable session data behind.
        val incomingIds = accounts.map { it.id }.toSet()
        val removedIds = store.metadataAccounts()
            .map { it.id }
            .filter { it !in incomingIds }
        for (id in removedIds) {
            profileSink.deleteProfile(id)
        }
        try {
            store.replaceAllFromImport(accounts)
        } catch (error: Exception) {
            // Profile deletion already happened and is irreversible; say
            // so instead of implying the import simply did not run.
            throw IllegalStateException(
                "导入落盘失败（$error）。注意：不在导入清单里的账号，其隔离浏览器空间已先行删除，无法恢复；账号清单本身未被替换。",
            )
        }
    }
}
