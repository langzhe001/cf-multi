package io.github.cfmulti.cf_multi.core

import android.content.Context

/**
 * Core account store: in-memory state machine + CRUD/search/sort, with
 * persistence through the injected [KvStore]. Faithful port of
 * `lib/core/account_store.dart` `AccountStore`.
 *
 * Like the Dart core, mutations here do NOT auto-save; call [save]
 * explicitly, or use [PersistentAccountStore], which persists before
 * notifying and rolls back on failure (the native_bridge.dart behavior
 * the UI actually ran on).
 *
 * Payload (storageKey `accounts.v1`):
 * `{"version":1,"accounts":[<Account.toJson>, ...]}` in manual order.
 */
class AccountStore(
    private val kv: KvStore,
    val storageKey: String = DEFAULT_STORAGE_KEY,
    private val nowMillis: () -> Long = { System.currentTimeMillis() },
    private val idGenerator: (() -> String)? = null,
) {
    constructor(context: Context) : this(EncryptedFileKvStore(context))

    private val accountsList = ArrayList<Account>()
    private var idCounter = 0

    /** Accounts in manual (user-arranged) order. Snapshot copy. */
    val accounts: List<Account>
        @Synchronized get() = sorted(AccountSort.MANUAL)

    /** Alias matching INTERFACES.md. */
    fun list(): List<Account> = accounts

    @Synchronized
    fun getById(id: String): Account? = accountsList.firstOrNull { it.id == id }

    fun byId(id: String): Account? = getById(id)

    private fun nextId(): String {
        idGenerator?.let { return it() }
        idCounter++
        // Dart: 'acct-${microsecondsSinceEpoch}-$counter'. Millis here;
        // the id is an opaque partition key, only uniqueness matters.
        return "acct-${nowMillis() * 1000}-$idCounter"
    }

    @Synchronized
    fun add(
        label: String,
        email: String? = null,
        cloudflareAccountId: String? = null,
        tags: List<String> = emptyList(),
        credentialKind: CredentialKind = CredentialKind.NONE,
        colorValue: Int? = null,
        note: String = "",
        openMode: OpenMode = OpenMode.HOME,
        customOpenUrl: String = "",
        lastUrl: String = "",
        group: String = "",
    ): Account {
        val cleanLabel = label.trim()
        require(cleanLabel.isNotEmpty()) { "label must not be empty" }
        val cleanEmail = email?.trim()?.lowercase()
        if (!cleanEmail.isNullOrEmpty()) {
            val dupe = accountsList.any {
                it.email?.lowercase() == cleanEmail &&
                    it.cloudflareAccountId == cloudflareAccountId
            }
            require(!dupe) {
                "an account with this email + Cloudflare account id exists"
            }
        }
        val id = nextId()
        check(getById(id) == null) { "id generator produced duplicate id: $id" }
        val now = nowMillis()
        val account = Account(
            id = id,
            label = cleanLabel,
            email = if (cleanEmail.isNullOrEmpty()) null else cleanEmail,
            cloudflareAccountId = cloudflareAccountId?.trim(),
            tags = tags.map { it.trim() }.filter { it.isNotEmpty() },
            credentialKind = credentialKind,
            colorValue = colorValue,
            sortOrder = accountsList.size,
            createdAtMillis = now,
            updatedAtMillis = now,
            note = Account.normalizeNote(note).ifBlank { null },
            openMode = openMode,
            customOpenUrl = customOpenUrl.trim().ifBlank { null },
            lastUrl = lastUrl.trim().ifBlank { null },
            group = Account.normalizeGroup(group).ifBlank { null },
        )
        accountsList.add(account)
        return account
    }

    /** UI-shaped add (`store.dart` add): name/colorValue/emailHint/cfAccountId. */
    fun addUi(
        name: String,
        colorValue: Int,
        emailHint: String? = null,
        cfAccountId: String? = null,
    ): Account = add(
        label = name,
        email = blankToNull(emailHint),
        cloudflareAccountId = blankToNull(cfAccountId),
        colorValue = colorValue,
    )

    @Synchronized
    fun rename(id: String, newLabel: String): Account {
        val clean = newLabel.trim()
        require(clean.isNotEmpty()) { "must not be empty" }
        return replace(id) { it.copy(label = clean, updatedAtMillis = nowMillis()) }
    }

    /**
     * UI edit write-back (`native_bridge.dart` _update): core-only fields
     * (tags, credentialKind, lastVerifiedAt) AND the core login state are
     * preserved from the stored record — a UI snapshot may be stale, and
     * login state only moves via [transitionLogin]/[applyLoginState].
     * Unknown id is a no-op (returns null); blank name throws.
     */
    @Synchronized
    fun update(edit: Account): Account? {
        val existing = getById(edit.id) ?: return null
        require(edit.label.trim().isNotEmpty()) { "name must not be empty" }
        val merged = existing.copy(
            label = edit.label.trim(),
            email = blankToNull(edit.email)?.lowercase(),
            cloudflareAccountId = blankToNull(edit.cloudflareAccountId),
            colorValue = edit.colorValue,
            sortOrder = existing.sortOrder, // order changes go through reorder()
            updatedAtMillis = nowMillis(),
            // Note/open-page fields are user-editable, so the edit wins.
            // lastUrl is passive state: keep the stored value unless the
            // edit carries a non-blank one, so a stale UI snapshot cannot
            // wipe the resume position.
            note = Account.normalizeNote(edit.note ?: "").ifBlank { null },
            openMode = edit.openMode,
            customOpenUrl = edit.customOpenUrl?.trim()?.ifBlank { null },
            lastUrl = edit.lastUrl?.trim()?.ifBlank { null } ?: existing.lastUrl,
            // Group is user-editable like note: the edit wins
            // (null/blank in the edit = ungrouped).
            group = Account.normalizeGroup(edit.group ?: "").ifBlank { null },
        )
        return replace(edit.id) { merged }
    }

    /** Set note + open-page prefs (items 6+2). Null = unknown id. */
    @Synchronized
    fun updateNoteAndOpen(
        id: String,
        note: String,
        openMode: OpenMode,
        customOpenUrl: String,
    ): Account? {
        if (getById(id) == null) return null
        return replace(id) {
            it.copy(
                note = Account.normalizeNote(note).ifBlank { null },
                openMode = openMode,
                customOpenUrl = customOpenUrl.trim().ifBlank { null },
                updatedAtMillis = nowMillis(),
            )
        }
    }

    /**
     * Record the last visited URL (item 2). Passive: does NOT bump
     * updatedAt, so UPDATED_DESC order is unaffected by browsing.
     * Caller validates the URL allowlist before storing. Null = unknown.
     */
    @Synchronized
    fun setLastUrl(id: String, lastUrl: String): Account? {
        if (getById(id) == null) return null
        return replace(id) { it.copy(lastUrl = lastUrl.trim()) }
    }

    @Synchronized
    fun delete(id: String): Boolean {
        val before = accountsList.size
        accountsList.removeAll { it.id == id }
        if (accountsList.size == before) return false
        renumber()
        return true
    }

    fun remove(id: String): Boolean = delete(id)

    /** Move [id] to [newIndex] in manual order (clamped). Renumbers. */
    @Synchronized
    fun reorder(id: String, newIndex: Int) {
        val ordered = sorted(AccountSort.MANUAL).toMutableList()
        val from = ordered.indexOfFirst { it.id == id }
        require(from >= 0) { "unknown account" }
        val item = ordered.removeAt(from)
        val to = newIndex.coerceIn(0, ordered.size)
        ordered.add(to, item)
        renumber(ordered)
    }

    /**
     * Persist a new display order from the full id list. Never drops
     * accounts the caller forgot to list, never duplicates on repeated
     * ids (`store.dart` / native_bridge.dart reorder contract).
     */
    @Synchronized
    fun reorder(orderedIds: List<String>) {
        val byId = LinkedHashMap<String, Account>()
        for (a in sorted(AccountSort.MANUAL)) byId[a.id] = a
        val ordered = ArrayList<Account>()
        for (id in orderedIds) {
            byId.remove(id)?.let { ordered.add(it) }
        }
        ordered.addAll(byId.values)
        renumber(ordered)
    }

    /**
     * Case-insensitive substring search, scored by field priority
     * (item 6): note > label > email > account id > group > tags.
     * Lower score first; ties keep manual order. Empty query = all,
     * manual order.
     */
    @Synchronized
    fun search(query: String): List<Account> {
        val q = query.trim().lowercase()
        val all = sorted(AccountSort.MANUAL)
        if (q.isEmpty()) return all
        fun score(a: Account): Int = when {
            (a.note ?: "").lowercase().contains(q) -> 0
            a.label.lowercase().contains(q) -> 1
            a.email?.lowercase()?.contains(q) == true -> 2
            a.cloudflareAccountId?.lowercase()?.contains(q) == true -> 3
            a.group?.lowercase()?.contains(q) == true -> 4
            a.tags.any { it.lowercase().contains(q) } -> 5
            else -> Int.MAX_VALUE
        }
        return all
            .map { it to score(it) }
            .filter { it.second != Int.MAX_VALUE }
            .sortedWith(compareBy({ it.second }, { it.first.sortOrder }))
            .map { it.first }
    }

    /** Non-mutating sorted view. */
    @Synchronized
    fun sorted(sort: AccountSort): List<Account> {
        val list = ArrayList(accountsList)
        when (sort) {
            AccountSort.MANUAL -> list.sortBy { it.sortOrder }
            // LABEL sorts follow the note-first display name (item 6);
            // stable sort over manual order keeps ties in manual order.
            AccountSort.LABEL_ASC -> {
                list.sortBy { it.sortOrder }
                list.sortBy { it.displayName.lowercase() }
            }
            AccountSort.LABEL_DESC -> {
                list.sortBy { it.sortOrder }
                list.sortByDescending { it.displayName.lowercase() }
            }
            AccountSort.UPDATED_DESC ->
                list.sortByDescending { it.updatedAtMillis }
            AccountSort.CREATED_ASC -> list.sortBy { it.createdAtMillis }
        }
        return list
    }

    /**
     * The only way login state changes directly. Throws
     * [IllegalStateException] on an illegal transition, and on claiming
     * LOGGED_IN without [verified].
     */
    @Synchronized
    fun transitionLogin(
        id: String,
        target: LoginState,
        verified: Boolean = false,
    ): Account {
        val current = getById(id)
            ?: throw IllegalArgumentException("unknown account")
        if (target == LoginState.LOGGED_IN && !verified) {
            throw IllegalStateException(
                "refusing to claim loggedIn without a verified check",
            )
        }
        val allowed = allowedLoginTransitions[current.loginState] ?: emptySet()
        if (target !in allowed) {
            throw IllegalStateException(
                "illegal login transition " +
                    "${current.loginState.wireName} -> ${target.wireName}",
            )
        }
        val now = nowMillis()
        return replace(id) { a ->
            a.copy(
                loginState = target,
                updatedAtMillis = now,
                lastVerifiedAtMillis =
                    if (target == LoginState.LOGGED_IN) now
                    else a.lastVerifiedAtMillis,
            )
        }
    }

    private fun replace(id: String, update: (Account) -> Account): Account {
        val i = accountsList.indexOfFirst { it.id == id }
        require(i >= 0) { "unknown account" }
        val updated = update(accountsList[i])
        accountsList[i] = updated
        return updated
    }

    /**
     * Renumber sortOrder 0..n-1. [ordered] is the desired manual order;
     * defaults to current manual order. Callers that just changed the
     * order MUST pass it explicitly, otherwise re-sorting by stale
     * sortOrder values would undo their change.
     */
    private fun renumber(ordered: List<Account>? = null) {
        val list = ordered ?: sorted(AccountSort.MANUAL)
        accountsList.clear()
        list.forEachIndexed { i, a -> accountsList.add(a.copy(sortOrder = i)) }
    }

    /**
     * Replace contents wholesale (metadata import / rollback). Validates
     * duplicate ids before mutating, and renumbers in the given order.
     */
    @Synchronized
    fun replaceAll(newAccounts: List<Account>) {
        val ids = HashSet<String>()
        for (a in newAccounts) {
            require(ids.add(a.id)) { "duplicate account id in import: ${a.id}" }
        }
        accountsList.clear()
        accountsList.addAll(newAccounts)
        // Pass the new order explicitly: renumber() without it re-sorts by
        // stale sortOrder and silently undoes the caller's reorder.
        renumber(ArrayList(newAccounts))
    }

    @Synchronized
    fun save() {
        val payload = MiniJson.stringify(
            linkedMapOf<String, Any?>(
                "version" to 1L,
                "accounts" to sorted(AccountSort.MANUAL).map { it.toJson() },
            ),
        )
        kv.write(storageKey, payload)
    }

    /**
     * Loads from the injected KV. Absent key = empty store. Corrupt
     * payload throws rather than silently wiping accounts. Persisted
     * loggedIn/loginPending downgrades to unknown inside
     * [Account.fromJson].
     */
    @Synchronized
    fun load() {
        val raw = kv.read(storageKey)
        if (raw == null) {
            accountsList.clear()
            return
        }
        val decoded = try {
            MiniJson.parse(raw)
        } catch (e: IllegalArgumentException) {
            throw IllegalArgumentException("stored accounts payload is malformed")
        }
        val map = decoded as? Map<*, *>
        val entries = map?.get("accounts") as? List<*>
            ?: throw IllegalArgumentException("stored accounts payload is malformed")
        val parsed = ArrayList<Account>()
        for (entry in entries) {
            @Suppress("UNCHECKED_CAST")
            val entryMap = entry as? Map<String, Any?>
                ?: throw IllegalArgumentException(
                    "stored account entry is malformed",
                )
            parsed.add(Account.fromJson(entryMap))
        }
        replaceAll(parsed)
    }

    companion object {
        const val DEFAULT_STORAGE_KEY = "accounts.v1"

        internal fun blankToNull(value: String?): String? {
            val trimmed = value?.trim()
            return if (trimmed.isNullOrEmpty()) null else trimmed
        }
    }
}

// ---------------------------------------------------------------------------
// Legal-path transition planning (adapter.dart)
// ---------------------------------------------------------------------------

/**
 * Plan the sequence of core states to walk from [current] to [target]
 * (excluding [current], including [target]; empty = already there).
 *
 *  - Only edges in [allowedLoginTransitions] are used; intermediate
 *    states (typically LOGIN_PENDING, sometimes ERROR on the way back to
 *    UNKNOWN) are walked explicitly, never skipped.
 *  - LOGGED_IN may only be *entered* as the final state and only when
 *    [verified] is true. Asking for LOGGED_IN without verification — or
 *    any target with no legal path — plans a walk to ERROR instead of
 *    throwing: an unverifiable claim is recorded as an error state,
 *    never as a login, and never as a crash in the UI.
 *  - LOGGED_IN is never used as a transient intermediate state.
 */
fun planCoreLoginTransition(
    current: LoginState,
    target: LoginState,
    verified: Boolean = false,
): List<LoginState> {
    val effectiveTarget =
        if (target == LoginState.LOGGED_IN && !verified) LoginState.ERROR
        else target
    shortestLegalPath(current, effectiveTarget, verified)?.let { return it }
    // No legal path: fall back to ERROR (reachable from every state in
    // the current table; if that ever changes, stay put).
    return shortestLegalPath(current, LoginState.ERROR, verified = false)
        ?: emptyList()
}

/** [planCoreLoginTransition] for a UI four-state target. */
fun planLoginTransition(
    current: LoginState,
    target: UiLoginState,
    navigationVerified: Boolean = false,
): List<LoginState> = planCoreLoginTransition(
    current,
    target.toCoreTarget(),
    verified = navigationVerified,
)

private fun shortestLegalPath(
    start: LoginState,
    goal: LoginState,
    verified: Boolean,
): List<LoginState>? {
    if (start == goal) return emptyList()
    val visited = HashSet<LoginState>()
    visited.add(start)
    val queue = ArrayDeque<Pair<LoginState, List<LoginState>>>()
    queue.addLast(start to emptyList())
    while (queue.isNotEmpty()) {
        val (state, path) = queue.removeFirst()
        val neighbors = allowedLoginTransitions[state] ?: emptySet()
        for (next in neighbors) {
            if (next in visited) continue
            // loggedIn: final state only, and only with verification.
            if (next == LoginState.LOGGED_IN && (next != goal || !verified)) {
                continue
            }
            val nextPath = path + next
            if (next == goal) return nextPath
            visited.add(next)
            queue.addLast(next to nextPath)
        }
    }
    return null
}

/**
 * Apply a core login-state target to [store] by walking the planned
 * legal path through [AccountStore.transitionLogin]. Returns the
 * updated account, or null when [id] is unknown (e.g. a late native
 * callback for a deleted account). Illegal or unverified requests end
 * in ERROR; see [planCoreLoginTransition]. Does not save.
 */
fun applyCoreLoginState(
    store: AccountStore,
    id: String,
    target: LoginState,
    verified: Boolean = false,
): Account? {
    val current = store.getById(id) ?: return null
    var account = current
    for (step in planCoreLoginTransition(current.loginState, target, verified)) {
        account = store.transitionLogin(
            id,
            step,
            verified = verified && step == LoginState.LOGGED_IN,
        )
    }
    return account
}

/** [applyCoreLoginState] for a UI four-state target. */
fun applyUiLoginState(
    store: AccountStore,
    id: String,
    target: UiLoginState,
    navigationVerified: Boolean = false,
): Account? = applyCoreLoginState(
    store,
    id,
    target.toCoreTarget(),
    verified = navigationVerified,
)

// ---------------------------------------------------------------------------
// Persistent facade (native_bridge.dart PersistentAccountStore)
// ---------------------------------------------------------------------------

/**
 * UI-facing store backed by [AccountStore] + [UiStateStore] over the
 * encrypted KV. Every mutation persists before returning; on a save
 * failure the in-memory state is rolled back and the error rethrown, so
 * the UI never shows a change that was not actually stored. All public
 * mutations are synchronized (the Dart original used a mutation queue
 * for the same reason).
 *
 * [onChanged] replaces ChangeNotifier: invoked after each committed
 * mutation, never on a no-op.
 */
class PersistentAccountStore(
    private val core: AccountStore,
    private val uiStateStore: UiStateStore,
    private val nowMillis: () -> Long = { System.currentTimeMillis() },
) {
    constructor(context: Context) : this(
        AccountStore(EncryptedFileKvStore(context)),
        UiStateStore(EncryptedFileKvStore(context)),
    )

    /** Construct sharing one KV (preferred: one envelope/files handle). */
    constructor(kv: KvStore) : this(AccountStore(kv), UiStateStore(kv))

    var onChanged: (() -> Unit)? = null

    /** Load core accounts + active-account id. Throws on corrupt data. */
    @Synchronized
    fun load() {
        core.load()
        uiStateStore.load { id -> core.getById(id) != null }
    }

    val accounts: List<Account> get() = core.accounts

    /** Core records, for metadata export. Treat as read-only. */
    val coreAccounts: List<Account> get() = core.accounts

    val activeAccountId: String? get() = uiStateStore.activeAccountId

    fun byId(id: String): Account? = core.getById(id)

    fun search(query: String): List<Account> = core.search(query)

    private fun commit(snapshot: List<Account>) {
        try {
            core.save()
        } catch (e: Exception) {
            core.replaceAll(snapshot)
            throw e
        }
        onChanged?.invoke()
    }

    @Synchronized
    fun add(
        name: String,
        colorValue: Int,
        emailHint: String? = null,
        cfAccountId: String? = null,
    ): Account {
        val snapshot = core.accounts
        val created = core.add(
            label = name,
            email = emailHint,
            cloudflareAccountId = cfAccountId,
            colorValue = colorValue,
        )
        commit(snapshot)
        return core.getById(created.id) ?: created
    }

    /** Core-shaped add (import paths that carry tags/credentialKind). */
    @Synchronized
    fun addCore(
        label: String,
        email: String? = null,
        cloudflareAccountId: String? = null,
        tags: List<String> = emptyList(),
        credentialKind: CredentialKind = CredentialKind.NONE,
        colorValue: Int? = null,
        note: String = "",
        openMode: OpenMode = OpenMode.HOME,
        customOpenUrl: String = "",
        lastUrl: String = "",
        group: String = "",
    ): Account {
        val snapshot = core.accounts
        val created = core.add(
            label = label,
            email = email,
            cloudflareAccountId = cloudflareAccountId,
            tags = tags,
            credentialKind = credentialKind,
            colorValue = colorValue,
            note = note,
            openMode = openMode,
            customOpenUrl = customOpenUrl,
            lastUrl = lastUrl,
            group = group,
        )
        commit(snapshot)
        return core.getById(created.id) ?: created
    }

    @Synchronized
    fun update(account: Account) {
        val snapshot = core.accounts
        core.update(account) ?: return
        commit(snapshot)
    }

    /** Persist note + open-page prefs. No-op on unknown id. */
    @Synchronized
    fun updateNoteAndOpen(
        id: String,
        note: String,
        openMode: OpenMode,
        customOpenUrl: String,
    ) {
        val snapshot = core.accounts
        core.updateNoteAndOpen(id, note, openMode, customOpenUrl) ?: return
        commit(snapshot)
    }

    /**
     * Persist lastUrl (debounced by caller). Deliberately does NOT fire
     * onChanged: browsing must not rebuild the account list. Rolls back
     * and rethrows on save failure, like every other mutation.
     */
    @Synchronized
    fun setLastUrl(id: String, lastUrl: String) {
        val existing = core.getById(id) ?: return
        if (existing.lastUrl == lastUrl.trim()) return
        val snapshot = core.accounts
        core.setLastUrl(id, lastUrl)
        try {
            core.save()
        } catch (e: Exception) {
            core.replaceAll(snapshot)
            throw e
        }
    }

    @Synchronized
    fun rename(id: String, newLabel: String): Account {
        val snapshot = core.accounts
        val renamed = core.rename(id, newLabel)
        commit(snapshot)
        return core.getById(id) ?: renamed
    }

    @Synchronized
    fun remove(id: String) {
        val snapshot = core.accounts
        val previousActive = uiStateStore.activeAccountId
        if (!core.delete(id)) return
        try {
            core.save()
            if (previousActive == id) uiStateStore.setActive(null)
        } catch (e: Exception) {
            core.replaceAll(snapshot)
            uiStateStore.restoreActive(previousActive)
            throw e
        }
        onChanged?.invoke()
    }

    @Synchronized
    fun reorder(orderedIds: List<String>) {
        val snapshot = core.accounts
        core.reorder(orderedIds)
        commit(snapshot)
    }

    @Synchronized
    fun reorder(id: String, newIndex: Int) {
        val snapshot = core.accounts
        core.reorder(id, newIndex)
        commit(snapshot)
    }

    @Synchronized
    fun setActive(id: String?) {
        val next = if (id != null && core.getById(id) != null) id else null
        if (uiStateStore.activeAccountId == next) return
        uiStateStore.setActive(next) // rolls itself back on failure
        onChanged?.invoke()
    }

    /**
     * Native-detection entry point: a LOGGED_IN arriving through this
     * method means the WebView layer observed a verified dashboard
     * navigation ([navigationVerified] must be set by that layer only).
     * Import code must NOT use this to claim a login — it uses
     * [markLoginPending] / [applyTokenPrefill], which can never produce
     * LOGGED_IN.
     */
    @Synchronized
    fun setLoginState(
        id: String,
        state: UiLoginState,
        navigationVerified: Boolean = state == UiLoginState.LOGGED_IN,
    ) {
        val existing = core.getById(id) ?: return
        // Native "unknown" means "no evidence either way" (it fires on
        // every dashboard page load). It must never wash out a verified
        // login or a pending-import state awaiting verification.
        if (state == UiLoginState.UNKNOWN &&
            (existing.loginState == LoginState.LOGGED_IN ||
                existing.loginState == LoginState.LOGIN_PENDING)
        ) {
            return
        }
        // No-op short-circuit: callbacks fire on every page load; without
        // this each one paid a full encrypted save + notify + rebuild.
        if (existing.loginState.toUiState() == state) return
        val snapshot = core.accounts
        applyUiLoginState(core, id, state, navigationVerified)
        commit(snapshot)
    }

    /**
     * Record that credentials were imported and the session still needs
     * navigation verification: core LOGIN_PENDING (renders as 未检测).
     * Optionally stamps which credential kind was imported.
     */
    @Synchronized
    fun markLoginPending(id: String, credentialKind: CredentialKind? = null) {
        val existing = core.getById(id)
            ?: throw IllegalArgumentException("unknown account")
        val snapshot = core.accounts
        if (credentialKind != null && existing.credentialKind != credentialKind) {
            core.replaceAll(
                core.accounts.map { a ->
                    if (a.id == id) {
                        a.copy(
                            credentialKind = credentialKind,
                            updatedAtMillis = nowMillis(),
                        )
                    } else {
                        a
                    }
                },
            )
        }
        applyCoreLoginState(core, id, LoginState.LOGIN_PENDING)
        commit(snapshot)
    }

    /**
     * Apply API-token metadata prefill (email / Cloudflare account id)
     * and record credentialKind=apiToken. Login state is deliberately
     * untouched: a verified API token is not a dashboard login, and it
     * does not invalidate an already-verified dashboard session.
     */
    @Synchronized
    fun applyTokenPrefill(
        id: String,
        email: String? = null,
        cloudflareAccountId: String? = null,
    ) {
        if (core.getById(id) == null) {
            throw IllegalArgumentException("unknown account")
        }
        val snapshot = core.accounts
        core.replaceAll(
            core.accounts.map { a ->
                if (a.id == id) {
                    a.copy(
                        email = if (email.isNullOrBlank()) a.email
                        else email.trim().lowercase(),
                        cloudflareAccountId =
                            if (cloudflareAccountId.isNullOrBlank()) {
                                a.cloudflareAccountId
                            } else {
                                cloudflareAccountId.trim()
                            },
                        credentialKind = CredentialKind.API_TOKEN,
                        updatedAtMillis = nowMillis(),
                    )
                } else {
                    a
                }
            },
        )
        commit(snapshot)
    }

    /**
     * Wholesale replace from a metadata import, then persist. Active id
     * is dropped if it no longer exists.
     */
    @Synchronized
    fun replaceAllFromImport(newAccounts: List<Account>) {
        val snapshot = core.accounts
        val previousActive = uiStateStore.activeAccountId
        core.replaceAll(newAccounts)
        try {
            core.save()
            if (previousActive != null && core.getById(previousActive) == null) {
                uiStateStore.setActive(null)
            }
        } catch (e: Exception) {
            core.replaceAll(snapshot)
            uiStateStore.restoreActive(previousActive)
            throw e
        }
        onChanged?.invoke()
    }
}
