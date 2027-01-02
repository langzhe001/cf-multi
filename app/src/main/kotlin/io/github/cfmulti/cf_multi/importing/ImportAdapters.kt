package io.github.cfmulti.cf_multi.importing

import android.app.Activity
import android.content.Context
import io.github.cfmulti.cf_multi.core.Account
import io.github.cfmulti.cf_multi.core.AccountSort
import io.github.cfmulti.cf_multi.core.AccountStore
import io.github.cfmulti.cf_multi.core.CredentialKind
import io.github.cfmulti.cf_multi.core.IsoTime
import io.github.cfmulti.cf_multi.core.LoginState
import io.github.cfmulti.cf_multi.core.PassphraseEnvelope
import io.github.cfmulti.cf_multi.core.UiStateStore
import io.github.cfmulti.cf_multi.web.ImportCookie
import io.github.cfmulti.cf_multi.web.ProfileWebView

/**
 * Concrete adapters from the import shard's narrow contracts to shard A
 * (core) and shard C (web), so the coordinator only has to construct:
 * ```
 * val page = createImportPage(activity, accountStore, uiStateStore,
 *     onDone = { ... }, onOpenLogin = { accountId -> ... })
 * ```
 * Semantics port lib/native_bridge.dart PersistentAccountStore import
 * methods: persist-before-return with in-memory rollback on save failure.
 */
class CoreImportAccountStore(
    private val store: AccountStore,
    private val uiStateStore: UiStateStore,
) : ImportAccountStore {

    override fun accounts(): List<ImportAccountRef> =
        store.sorted(AccountSort.MANUAL).map {
            ImportAccountRef(it.id, it.label, it.loginState.label)
        }

    override fun activeAccountId(): String? = uiStateStore.activeAccountId

    override fun applyTokenPrefill(
        accountId: String,
        email: String?,
        cloudflareAccountId: String?,
    ) {
        val existing = store.getById(accountId)
            ?: throw IllegalArgumentException("unknown account")
        val snapshot = store.accounts
        // Login state deliberately untouched: a verified API token is not
        // a dashboard login, nor does it invalidate a verified session.
        store.replaceAll(store.accounts.map { a ->
            if (a.id != accountId) a else a.copy(
                email = if (email.isNullOrBlank()) a.email
                else email.trim().lowercase(),
                cloudflareAccountId = if (cloudflareAccountId.isNullOrBlank()) {
                    a.cloudflareAccountId
                } else cloudflareAccountId.trim(),
                credentialKind = CredentialKind.API_TOKEN,
                updatedAtMillis = System.currentTimeMillis(),
            )
        })
        commitOrRollback(snapshot)
        check(existing.id == accountId)
    }

    override fun markLoginPending(accountId: String, credentialKind: String) {
        val existing = store.getById(accountId)
            ?: throw IllegalArgumentException("unknown account")
        val snapshot = store.accounts
        val kind = CredentialKind.fromWireName(credentialKind)
        if (existing.credentialKind != kind) {
            store.replaceAll(store.accounts.map { a ->
                if (a.id != accountId) a else a.copy(
                    credentialKind = kind,
                    updatedAtMillis = System.currentTimeMillis(),
                )
            })
        }
        // loginPending renders as 未检测, awaiting navigation verification.
        // Already-pending is a no-op (no self-transition in the graph).
        if (store.getById(accountId)?.loginState != LoginState.LOGIN_PENDING) {
            store.transitionLogin(accountId, LoginState.LOGIN_PENDING)
        }
        commitOrRollback(snapshot)
    }

    override fun metadataAccounts(): List<MetadataAccount> =
        store.sorted(AccountSort.MANUAL).map { it.toMetadata() }

    override fun replaceAllFromImport(accounts: List<MetadataAccount>) {
        val snapshot = store.accounts
        val previousActive = uiStateStore.activeAccountId
        store.replaceAll(accounts.map { it.toCoreAccount() })
        if (previousActive != null && store.getById(previousActive) == null) {
            uiStateStore.setActive(null)
        }
        try {
            store.save()
        } catch (e: Exception) {
            store.replaceAll(snapshot)
            if (uiStateStore.activeAccountId != previousActive) {
                uiStateStore.setActive(previousActive)
            }
            throw e
        }
    }

    private fun commitOrRollback(snapshot: List<Account>) {
        try {
            store.save()
        } catch (e: Exception) {
            store.replaceAll(snapshot)
            throw e
        }
    }
}

private fun Account.toMetadata(): MetadataAccount = MetadataAccount(
    id = id,
    label = label,
    email = email,
    cloudflareAccountId = cloudflareAccountId,
    tags = tags,
    credentialKind = credentialKind.wireName,
    colorValue = colorValue?.let { it.toLong() and 0xFFFFFFFFL },
    loginState = loginState.wireName,
    sortOrder = sortOrder,
    createdAt = IsoTime.formatUtc(createdAtMillis),
    updatedAt = IsoTime.formatUtc(updatedAtMillis),
    lastVerifiedAt = lastVerifiedAtMillis?.let { IsoTime.formatUtc(it) },
    note = note ?: "", openMode = openMode.wireName,
    customOpenUrl = customOpenUrl ?: "", lastUrl = lastUrl ?: "",
    group = group ?: "",
)

private fun MetadataAccount.toCoreAccount(): Account = Account(
    id = id,
    label = label,
    email = email,
    cloudflareAccountId = cloudflareAccountId,
    tags = tags,
    credentialKind = CredentialKind.fromWireName(credentialKind),
    colorValue = colorValue?.toInt(),
    loginState = LoginState.fromWireName(loginState),
    sortOrder = sortOrder,
    createdAtMillis = IsoTime.parseToMillis(createdAt) ?: 0L,
    updatedAtMillis = IsoTime.parseToMillis(updatedAt) ?: 0L,
    lastVerifiedAtMillis = lastVerifiedAt?.let { IsoTime.parseToMillis(it) },
    note = note.ifBlank { null },
    openMode = io.github.cfmulti.cf_multi.core.OpenMode.fromWireName(openMode),
    customOpenUrl = customOpenUrl.ifBlank { null },
    lastUrl = lastUrl.ifBlank { null },
    group = group.ifBlank { null },
)

/** web.ProfileWebView forward; fail-closed on MULTI_PROFILE. */
class WebProfileCookieSink(private val context: Context) : ProfileCookieSink {
    override fun multiProfileSupported(): Boolean =
        ProfileWebView.isMultiProfileSupported()

    override fun importCookies(accountId: String, cookies: List<CookieEntry>) {
        val written = ProfileWebView.importCookies(
            context,
            accountId,
            cookies.map {
                ImportCookie(
                    name = it.name,
                    value = it.value,
                    domain = it.domain,
                    path = it.path,
                    httpOnly = it.httpOnly,
                    expiresAtMs = it.expiresAtMs,
                )
            },
        )
        if (written == 0) {
            throw IllegalStateException("原生层拒绝了 Cookie 导入（未写入任何 Cookie）")
        }
    }

    override fun deleteProfile(accountId: String) {
        if (!ProfileWebView.deleteProfile(context, accountId)) {
            throw IllegalStateException(
                "原生层未能删除该账号的隔离 profile（deleteProfile 返回 false）",
            )
        }
    }
}

/** core.PassphraseEnvelope forward (envelope v1, no plaintext fallback). */
object CorePassphraseCrypto : PassphraseCrypto {
    override fun encrypt(plaintext: String, passphrase: String): String =
        PassphraseEnvelope.encrypt(plaintext, passphrase)

    override fun decrypt(envelope: String, passphrase: String): String =
        PassphraseEnvelope.decrypt(envelope, passphrase)
}

/** Fully wired import page for MainActivity. */
fun createImportPage(
    activity: Activity,
    accountStore: AccountStore,
    uiStateStore: UiStateStore,
    onDone: () -> Unit,
    onOpenLogin: (accountId: String) -> Unit,
): ImportPage = ImportPage(
    activity = activity,
    accountStore = CoreImportAccountStore(accountStore, uiStateStore),
    onDone = onDone,
    onOpenLogin = onOpenLogin,
    profileSink = WebProfileCookieSink(activity.applicationContext),
    passphraseCrypto = CorePassphraseCrypto,
)
