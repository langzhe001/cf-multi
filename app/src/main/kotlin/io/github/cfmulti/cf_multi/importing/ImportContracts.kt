package io.github.cfmulti.cf_multi.importing

/**
 * Narrow contracts the import page needs from the other shards. Defined
 * here so shard D compiles without guessing shard A/B/C signatures; the
 * coordinator adapts core.AccountStore / web.ProfileWebView /
 * core.PassphraseEnvelope to these (each is a 1:1 forward).
 *
 * Coordinator wiring sketch:
 * ```
 * val page = ImportPage(
 *     activity = activity,
 *     accountStore = object : ImportAccountStore { ... core store ... },
 *     profileSink = object : ProfileCookieSink {
 *         override fun multiProfileSupported() = ProfileWebView.isSupported()
 *         override fun importCookies(id, cookies) =
 *             ProfileWebView.importCookies(id, cookies)
 *         override fun deleteProfile(id) = ProfileWebView.deleteProfile(id)
 *     },
 *     passphraseCrypto = object : PassphraseCrypto {
 *         override fun encrypt(p, pass) = PassphraseEnvelope.encrypt(p, pass)
 *         override fun decrypt(e, pass) = PassphraseEnvelope.decrypt(e, pass)
 *     },
 *     onDone = { show(Page.ACCOUNTS) },
 *     onOpenLogin = { accountId -> show(Page.DASHBOARD, accountId) },
 * )
 * ```
 * All methods may block (network / disk / KDF): ImportPage calls them on
 * a background thread, never the main thread.
 */

/** Account row the import page renders in the target-account picker. */
class ImportAccountRef(
    val id: String,
    /** Display name (core label). */
    val name: String,
    /** Chinese login-state chip copy, e.g. 未检测 / 已登录. */
    val loginStateLabel: String,
)

interface ImportAccountStore {
    fun accounts(): List<ImportAccountRef>
    fun activeAccountId(): String?

    /**
     * Token/global-key metadata prefill ONLY: fill email / Cloudflare
     * account id hints. Must never mark the account logged in and never
     * persist the credential itself.
     */
    fun applyTokenPrefill(accountId: String, email: String?, cloudflareAccountId: String?)

    /**
     * Cookie import landed in the profile: mark loginPending （未检测，
     * awaiting navigation verification). Never claims loggedIn.
     * [credentialKind] is a core CredentialKind name ("cookie").
     */
    fun markLoginPending(accountId: String, credentialKind: String)

    /** Current accounts as metadata records, for encrypted export. */
    fun metadataAccounts(): List<MetadataAccount>

    /** Wholesale replace from a validated metadata import + persist. */
    fun replaceAllFromImport(accounts: List<MetadataAccount>)
}

/**
 * Per-account WebView profile cookie sink (web.ProfileWebView contract).
 * Fail-closed: when MULTI_PROFILE is unsupported, cookies must not land
 * in a shared jar — [multiProfileSupported] false refuses the import.
 */
interface ProfileCookieSink {
    fun multiProfileSupported(): Boolean

    /**
     * Write [cookies] via that account's own profile CookieManager and
     * flush. Cookie values travel only inside this call; never log them.
     * Throw on failure.
     */
    fun importCookies(accountId: String, cookies: List<CookieEntry>)

    /** Delete the account's isolated profile (cookies included). Throw on failure. */
    fun deleteProfile(accountId: String)
}

/** core.PassphraseEnvelope forward: envelope v1 string in/out. */
interface PassphraseCrypto {
    fun encrypt(plaintext: String, passphrase: String): String
    fun decrypt(envelope: String, passphrase: String): String
}
