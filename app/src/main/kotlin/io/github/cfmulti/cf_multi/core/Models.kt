package io.github.cfmulti.cf_multi.core

/**
 * Account / settings / UI-state models, ported from the Flutter build.
 *
 * The Flutter app had TWO account models and the native port keeps the
 * persisted one authoritative:
 *  - core model (`lib/core/account_store.dart`): six login states, fields
 *    id/label/email/cloudflareAccountId/tags/credentialKind/colorValue/
 *    loginState/sortOrder/createdAt/updatedAt/lastVerifiedAt. THIS is what
 *    is written to disk (encrypted `cf-multi/accounts.v1.enc`), so these
 *    JSON keys are byte-compat critical for install-over upgrades.
 *  - UI model (`lib/models.dart`): four login states, name/emailHint/
 *    cfAccountId. It was only ever a projection of the core model
 *    (`lib/adapter.dart`); here it survives as alias accessors on [Account]
 *    ([Account.name], [Account.emailHint], [Account.cfAccountId],
 *    [Account.initial], [Account.displayColorValue]) and as the
 *    [UiLoginState] projection. Nothing UI-shaped is persisted.
 *
 * Timestamps are epoch milliseconds ([Account.createdAtMillis] etc.) and
 * serialize as Dart `DateTime.toUtc().toIso8601String()` strings via
 * [IsoTime]. [Account.colorValue] is a signed ARGB [Int] (Android
 * convention) but serializes as the unsigned 32-bit value Dart wrote
 * (e.g. 0xFF4B67B4 -> 4283131828, not a negative number).
 */

/**
 * Core login state (six states, `lib/core/account_store.dart:12`).
 * [wireName] is the exact Dart enum name written to JSON.
 */
enum class LoginState(val wireName: String) {
    UNKNOWN("unknown"),
    LOGGED_OUT("loggedOut"),
    LOGIN_PENDING("loginPending"),
    LOGGED_IN("loggedIn"),
    EXPIRED("expired"),
    ERROR("error"),
    ;

    /** Chinese chip copy. loginPending/error project to 未检测 (adapter.dart). */
    val label: String
        get() = when (this) {
            UNKNOWN, LOGIN_PENDING, ERROR -> "未检测"
            LOGGED_OUT -> "未登录"
            LOGGED_IN -> "已登录"
            EXPIRED -> "失效需重登"
        }

    /** Four-state UI projection (`coreLoginStateToUi` in adapter.dart). */
    fun toUiState(): UiLoginState = when (this) {
        UNKNOWN, LOGIN_PENDING, ERROR -> UiLoginState.UNKNOWN
        LOGGED_OUT -> UiLoginState.LOGGED_OUT
        LOGGED_IN -> UiLoginState.LOGGED_IN
        EXPIRED -> UiLoginState.EXPIRED
    }

    companion object {
        fun fromWireName(name: String?): LoginState =
            entries.firstOrNull { it.wireName == name } ?: UNKNOWN
    }
}

/** UI four-state projection (`lib/models.dart:7-19`). Never persisted. */
enum class UiLoginState(val wireName: String) {
    UNKNOWN("unknown"),
    LOGGED_OUT("loggedOut"),
    LOGGED_IN("loggedIn"),
    EXPIRED("expired"),
    ;

    val label: String
        get() = when (this) {
            UNKNOWN -> "未检测"
            LOGGED_OUT -> "未登录"
            LOGGED_IN -> "已登录"
            EXPIRED -> "失效需重登"
        }

    /** The core state this UI state asks for (still walks the legal graph). */
    fun toCoreTarget(): LoginState = when (this) {
        UNKNOWN -> LoginState.UNKNOWN
        LOGGED_OUT -> LoginState.LOGGED_OUT
        LOGGED_IN -> LoginState.LOGGED_IN
        EXPIRED -> LoginState.EXPIRED
    }

    companion object {
        fun fromWireName(name: String?): UiLoginState =
            entries.firstOrNull { it.wireName == name } ?: UNKNOWN
    }
}

/** Which credential kind was imported; the secret itself is never stored here. */
enum class CredentialKind(val wireName: String) {
    NONE("none"),
    COOKIE("cookie"),
    API_TOKEN("apiToken"),
    ;

    companion object {
        fun fromWireName(name: String?): CredentialKind =
            entries.firstOrNull { it.wireName == name } ?: NONE
    }
}

enum class AccountSort {
    MANUAL,
    LABEL_ASC,
    LABEL_DESC,
    UPDATED_DESC,
    CREATED_ASC,
}

/**
 * Allowed login-state transitions (`allowedLoginTransitions`,
 * account_store.dart:28-57). Anything not listed is illegal and
 * [AccountStore.transitionLogin] throws instead of silently pretending.
 *
 * Honesty rules baked in:
 *  - LOGGED_IN is only reachable from LOGIN_PENDING, and only with
 *    `verified = true` (a real check happened, e.g. dashboard navigation).
 *    Importing a cookie/token never by itself means "logged in".
 *  - A persisted LOGGED_IN / LOGIN_PENDING is downgraded to UNKNOWN on
 *    load (see [Account.fromJson]): a session may have died while the app
 *    was closed, so we re-verify rather than claim a live login.
 */
val allowedLoginTransitions: Map<LoginState, Set<LoginState>> = mapOf(
    LoginState.UNKNOWN to setOf(
        LoginState.LOGIN_PENDING,
        LoginState.LOGGED_OUT,
        LoginState.ERROR,
    ),
    LoginState.LOGGED_OUT to setOf(LoginState.LOGIN_PENDING, LoginState.ERROR),
    LoginState.LOGIN_PENDING to setOf(
        LoginState.LOGGED_IN,
        LoginState.LOGGED_OUT,
        LoginState.EXPIRED,
        LoginState.ERROR,
    ),
    LoginState.LOGGED_IN to setOf(
        LoginState.EXPIRED,
        LoginState.LOGGED_OUT,
        LoginState.ERROR,
        LoginState.LOGIN_PENDING, // re-verification
    ),
    LoginState.EXPIRED to setOf(
        LoginState.LOGIN_PENDING,
        LoginState.LOGGED_OUT,
        LoginState.ERROR,
    ),
    LoginState.ERROR to setOf(
        LoginState.LOGIN_PENDING,
        LoginState.LOGGED_OUT,
        LoginState.UNKNOWN,
    ),
)

/** Avatar palette, mirroring `avatarPalette` in adapter.dart / theme.dart. */
val avatarPalette: List<Int> = listOf(
    0xFF4B67B4.toInt(),
    0xFF236185.toInt(),
    0xFF726291.toInt(),
    0xFF34766F.toInt(),
    0xFF97464F.toInt(),
    0xFF90561A.toInt(),
    0xFF336F43.toInt(),
    0xFF6A499B.toInt(),
)

/**
 * Deterministic fallback avatar color from the account id (FNV-1a over
 * UTF-16 code units, adapter.dart `stableColorForId`). Same id -> same
 * palette entry across restarts and across the Flutter/native builds.
 */
fun stableColorForId(id: String): Int {
    var hash = 0x811c9dc5L
    for (c in id) {
        hash = hash xor c.code.toLong()
        hash = (hash * 0x01000193L) and 0xFFFFFFFFL
    }
    return avatarPalette[(hash % avatarPalette.size).toInt()]
}

/** Per-account open-page mode (item 2); wire names are the JSON values. */
enum class OpenMode(val wireName: String) {
    HOME("home"), LAST("last"), CUSTOM("custom");
    companion object {
        fun fromWireName(raw: String?): OpenMode =
            entries.firstOrNull { it.wireName == raw?.trim()?.lowercase() } ?: HOME
    }
}

/**
 * One isolated Cloudflare account profile. Holds NO secrets: no cookie
 * values, no API token, no password — only which credential kind was
 * imported. [email] / [cloudflareAccountId] are display metadata.
 */
data class Account(
    val id: String,
    val label: String,
    val email: String? = null,
    val cloudflareAccountId: String? = null,
    val tags: List<String> = emptyList(),
    val credentialKind: CredentialKind = CredentialKind.NONE,
    /** User-picked avatar color (signed ARGB); null = derive from id. */
    val colorValue: Int? = null,
    val loginState: LoginState = LoginState.UNKNOWN,
    /** Ascending display order in the account list. */
    val sortOrder: Int = 0,
    val createdAtMillis: Long,
    val updatedAtMillis: Long,
    val lastVerifiedAtMillis: Long? = null,
    // --- Appended optional fields (items 6+2). JSON keys are appended
    // after the Flutter-compat keys; old payloads without them default,
    // old builds ignore the unknown keys. No secrets here either.
    /** User note (备注); display/search priority over [label]. Max 200 chars. */
    val note: String? = null,
    /** Open-page mode. Default HOME = old behavior. */
    val openMode: OpenMode = OpenMode.HOME,
    /** Custom open URL; raw stored, allowlist-validated at resolve time. */
    val customOpenUrl: String? = null,
    /** Last visited dashboard URL; raw stored, validated at resolve time. */
    val lastUrl: String? = null,
    /**
     * User group name (分组) for list grouping; null = ungrouped.
     * Stored normalized via [normalizeGroup]; blank means null.
     */
    val group: String? = null,
) {
    /** Note-first display name; every UI surface must use this, not label. */
    val displayName: String get() = note?.trim()?.ifBlank { label } ?: label

    /** First character (code point) of [displayName] for the avatar, or "". */
    val avatarInitial: String
        get() {
            val trimmed = displayName.trim()
            if (trimmed.isEmpty()) return ""
            val cp = Character.codePointAt(trimmed, 0)
            return String(Character.toChars(cp))
        }

    // --- UI-model aliases (lib/models.dart projection) -------------------
    val name: String get() = label
    val emailHint: String? get() = email
    val cfAccountId: String? get() = cloudflareAccountId

    /** Color to render: the picked color, else derived from the id. */
    val displayColorValue: Int get() = colorValue ?: stableColorForId(id)

    /** Legacy alias of [avatarInitial] (note-first since item 6). */
    val initial: String get() = avatarInitial

    val uiLoginState: UiLoginState get() = loginState.toUiState()

    /** Copy with UI-model field names; clear flags mirror models.dart. */
    fun copyUi(
        name: String? = null,
        colorValue: Int? = null,
        loginState: LoginState? = null,
        sortOrder: Int? = null,
        emailHint: String? = null,
        clearEmailHint: Boolean = false,
        cfAccountId: String? = null,
        clearCfAccountId: Boolean = false,
        note: String? = null,
        openMode: OpenMode? = null,
        customOpenUrl: String? = null,
        lastUrl: String? = null,
        group: String? = null,
        clearGroup: Boolean = false,
    ): Account = copy(
        label = name ?: label,
        colorValue = colorValue ?: this.colorValue,
        loginState = loginState ?: this.loginState,
        sortOrder = sortOrder ?: this.sortOrder,
        email = if (clearEmailHint) null else (emailHint ?: email),
        cloudflareAccountId =
            if (clearCfAccountId) null else (cfAccountId ?: cloudflareAccountId),
        note = note?.let { normalizeNote(it) } ?: this.note,
        openMode = openMode ?: this.openMode,
        customOpenUrl = customOpenUrl?.trim()?.ifBlank { null } ?: this.customOpenUrl,
        lastUrl = lastUrl?.trim()?.ifBlank { null } ?: this.lastUrl,
        // Explicit when: a non-null blank group clears, it must not
        // fall through to the stored value like the fields above.
        group = when {
            clearGroup -> null
            group != null -> normalizeGroup(group).ifBlank { null }
            else -> this.group
        },
    )

    /**
     * Metadata only, exact core JSON keys/order (account_store.dart:122-135).
     * colorValue is written unsigned to match Dart's 64-bit int.
     */
    fun toJson(): Map<String, Any?> = linkedMapOf(
        "id" to id,
        "label" to label,
        "email" to email,
        "cloudflareAccountId" to cloudflareAccountId,
        "tags" to tags,
        "credentialKind" to credentialKind.wireName,
        "colorValue" to colorValue?.let { it.toLong() and 0xFFFFFFFFL },
        "loginState" to loginState.wireName,
        "sortOrder" to sortOrder.toLong(),
        "createdAt" to IsoTime.formatUtc(createdAtMillis),
        "updatedAt" to IsoTime.formatUtc(updatedAtMillis),
        "lastVerifiedAt" to lastVerifiedAtMillis?.let { IsoTime.formatUtc(it) },
        // Appended optional keys (items 6+2); never reorder the keys above.
        "note" to normalizeNote(note ?: ""),
        "openMode" to openMode.wireName,
        "customOpenUrl" to (customOpenUrl?.trim() ?: ""),
        "lastUrl" to (lastUrl?.trim() ?: ""),
        // Appended group key; "" = ungrouped (like note above).
        "group" to normalizeGroup(group ?: ""),
    )

    // No label/email: toString ends up in logs/error text.
    override fun toString(): String =
        "Account(id: $id, loginState: ${loginState.wireName}, " +
            "credentialKind: ${credentialKind.wireName})"

    companion object {
        /**
         * Core `Account.fromJson` (account_store.dart:137-174), including
         * the honest-restore downgrade: persisted loggedIn/loginPending
         * becomes unknown. Throws [IllegalArgumentException] (the native
         * stand-in for Dart FormatException) on empty id/label.
         */
        fun fromJson(json: Map<String, Any?>): Account {
            val id = json["id"] as? String
            val label = json["label"] as? String
            if (id.isNullOrEmpty() || label.isNullOrEmpty()) {
                throw IllegalArgumentException("account requires non-empty id and label")
            }
            var state = LoginState.fromWireName(json["loginState"] as? String)
            if (state == LoginState.LOGGED_IN || state == LoginState.LOGIN_PENDING) {
                state = LoginState.UNKNOWN
            }
            return Account(
                id = id,
                label = label,
                email = json["email"] as? String,
                cloudflareAccountId = json["cloudflareAccountId"] as? String,
                tags = (json["tags"] as? List<*>)
                    ?.filterIsInstance<String>() ?: emptyList(),
                credentialKind =
                    CredentialKind.fromWireName(json["credentialKind"] as? String),
                // Dart: `is int ? value : null`. JSON integral numbers parse
                // as Long here; a Double (e.g. 1.0) is not an int, -> null.
                colorValue = (json["colorValue"] as? Long)?.toInt(),
                loginState = state,
                sortOrder = (json["sortOrder"] as? Long)?.toInt() ?: 0,
                createdAtMillis = parseDateOrEpoch(json["createdAt"]),
                updatedAtMillis = parseDateOrEpoch(json["updatedAt"]),
                lastVerifiedAtMillis = (json["lastVerifiedAt"] as? String)
                    ?.let { IsoTime.parseToMillis(it) },
                // Appended keys: missing/wrong-typed -> defaults; unknown
                // keys elsewhere in the map are ignored (old/new compat).
                // URLs are stored raw (trimmed only); the dashboard
                // allowlist is enforced by the caller at resolve time.
                note = normalizeNote(json["note"] as? String ?: "").ifBlank { null },
                openMode = OpenMode.fromWireName(json["openMode"] as? String),
                customOpenUrl = (json["customOpenUrl"] as? String)?.trim()?.ifBlank { null },
                lastUrl = (json["lastUrl"] as? String)?.trim()?.ifBlank { null },
                // Missing/wrong-typed group (old payloads) -> ungrouped.
                group = normalizeGroup(json["group"] as? String ?: "")
                    .ifBlank { null },
            )
        }

        const val OPEN_MODE_HOME = "home"
        const val OPEN_MODE_LAST = "last"
        const val OPEN_MODE_CUSTOM = "custom"
        val OPEN_MODES: Set<String> =
            setOf(OPEN_MODE_HOME, OPEN_MODE_LAST, OPEN_MODE_CUSTOM)
        const val MAX_NOTE_LENGTH = 200
        const val MAX_GROUP_LENGTH = 40

        /** Trim + cap at [MAX_NOTE_LENGTH] chars (never splits a surrogate pair). */
        fun normalizeNote(raw: String): String {
            val trimmed = raw.trim()
            if (trimmed.length <= MAX_NOTE_LENGTH) return trimmed
            var end = MAX_NOTE_LENGTH
            if (Character.isHighSurrogate(trimmed[end - 1])) end--
            return trimmed.substring(0, end)
        }

        /**
         * Normalize a group name: strip ISO control chars and all
         * Unicode format chars (category Cf — bidi controls, ZWJ/ZWNJ,
         * ZWSP, BOM, soft hyphen; a group header must not be able to
         * spoof another group or reorder surrounding text), collapse
         * every whitespace run (incl. tab/newline/NBSP) to one space,
         * trim, and cap at [MAX_GROUP_LENGTH] chars without splitting
         * a surrogate pair. Returns "" for blank/all-stripped input;
         * callers store that as null (ungrouped).
         */
        fun normalizeGroup(raw: String): String {
            val out = StringBuilder(raw.length)
            var pendingSpace = false
            var i = 0
            while (i < raw.length) {
                val cp = Character.codePointAt(raw, i)
                i += Character.charCount(cp)
                when {
                    // Real whitespace (incl. tab/newline/VT/FF/CR and
                    // Unicode space chars) collapses to one space.
                    // Other ISO controls Java calls whitespace
                    // (U+001C..U+001F separators) are stripped below.
                    cp in 0x09..0x0D ||
                        (!Character.isISOControl(cp) &&
                            (Character.isWhitespace(cp) ||
                                Character.isSpaceChar(cp))) ->
                        if (out.isNotEmpty()) pendingSpace = true
                    Character.isISOControl(cp) ||
                        Character.getType(cp) == Character.FORMAT.toInt() ->
                        Unit // stripped, not even a space
                    else -> {
                        if (pendingSpace) {
                            out.append(' ')
                            pendingSpace = false
                        }
                        out.appendCodePoint(cp)
                    }
                }
            }
            var result = out.toString()
            if (result.length > MAX_GROUP_LENGTH) {
                var end = MAX_GROUP_LENGTH
                if (Character.isHighSurrogate(result[end - 1])) end--
                result = result.substring(0, end).trimEnd()
            }
            return result
        }

        /** Whitelist open mode; anything else (incl. null) -> home. */
        fun normalizeOpenMode(raw: String?): String {
            val mode = raw?.trim()?.lowercase()
            return if (mode in OPEN_MODES) mode!! else OPEN_MODE_HOME
        }

        private fun parseDateOrEpoch(value: Any?): Long =
            (value as? String)?.let { IsoTime.parseToMillis(it) } ?: 0L
    }
}

/**
 * The dashboard entry point may only ever be an https Cloudflare host:
 * an editable arbitrary URL would let a lookalike page harvest the
 * credentials typed into an account's isolated WebView (store.dart:150-157).
 */
fun isAllowedDashboardUrl(url: String): Boolean {
    val trimmed = url.trim()
    val schemeEnd = trimmed.indexOf("://")
    if (schemeEnd <= 0) return false
    if (!trimmed.substring(0, schemeEnd).equals("https", ignoreCase = true)) return false
    val rest = trimmed.substring(schemeEnd + 3)
    val authority = rest.substringBefore('/').substringBefore('?').substringBefore('#')
    if (authority.isEmpty() || authority.contains('@')) return false // userInfo
    // Strip an optional :port; IPv6 literals are never cloudflare.com.
    val host = authority.substringBefore(':').lowercase()
    if (host.isEmpty() || host.contains('[')) return false
    return host == "cloudflare.com" || host.endsWith(".cloudflare.com")
}

/** User-configurable app settings (`CfSettings`, store.dart:160-223). */
data class CfSettings(
    val dashboardUrl: String = DEFAULT_DASHBOARD_URL,
    /** Empty = WebView default user agent. */
    val userAgentOverride: String = "",
    /** 0 system, 1 light, 2 dark. */
    val themeModeIndex: Int = 0,
    /** Resident WebView tab pool cap (item 1); clamped to 2..8. */
    val webViewPoolCap: Int = DEFAULT_WEB_VIEW_POOL_CAP,
    /**
     * Sensitive-operation second confirmation, URL layer (Phase 3
     * slice B). Default ON: entering a high-risk dash.cloudflare.com
     * path prompts first. See [SensitiveNavPolicy] for the honest
     * SPA limitation.
     */
    val sensitiveNavConfirmEnabled: Boolean = true,
    /**
     * User-customized sensitive path patterns; null = never
     * customized, use [SensitiveNavPolicy.DEFAULT_PATTERNS] (so a
     * future default update still applies). An empty list is a real
     * choice: no rules, nothing is intercepted.
     */
    val sensitiveNavPatterns: List<String>? = null,
    /**
     * Page-layer injection confirmation skeleton. Always false in
     * this slice: no script is injected and the settings row is
     * disabled (评估中未启用). Persisted so the shape is stable for a
     * future separately reviewed slice; [fromJson] forces false.
     */
    val sensitivePageLayerInjectionEnabled: Boolean = false,
) {
    /** [webViewPoolCap] clamped to the supported range; pool code uses this. */
    val effectiveWebViewPoolCap: Int
        get() = webViewPoolCap.coerceIn(MIN_WEB_VIEW_POOL_CAP, MAX_WEB_VIEW_POOL_CAP)

    /** Effective sensitive patterns: defaults until customized. */
    val effectiveSensitiveNavPatterns: List<String>
        get() = sensitiveNavPatterns
            ?.let { SensitiveNavPolicy.sanitizePatterns(it) }
            ?: SensitiveNavPolicy.DEFAULT_PATTERNS

    /** Live config for the navigation interception layer. */
    fun sensitiveNavConfig(): SensitiveNavConfig = SensitiveNavConfig(
        enabled = sensitiveNavConfirmEnabled,
        patterns = effectiveSensitiveNavPatterns,
        // Skeleton only; never true until injection actually exists.
        pageLayerInjectionEnabled = false,
    )

    fun toJson(): Map<String, Any?> = linkedMapOf(
        "dashboardUrl" to dashboardUrl,
        "userAgentOverride" to userAgentOverride,
        "themeModeIndex" to themeModeIndex.toLong(),
        // Appended key; old payloads without it default to 4.
        "webViewPoolCap" to effectiveWebViewPoolCap.toLong(),
        // Appended keys (Phase 3 slice B); old payloads without them
        // default to enabled + default patterns, old builds ignore
        // them. Patterns null = defaults, [] = user cleared all.
        "sensitiveNavConfirmEnabled" to sensitiveNavConfirmEnabled,
        "sensitiveNavPatterns" to sensitiveNavPatterns
            ?.let { SensitiveNavPolicy.sanitizePatterns(it) },
        "sensitivePageLayerInjectionEnabled" to false,
    )

    companion object {
        const val DEFAULT_DASHBOARD_URL = "https://dash.cloudflare.com/"
        const val DEFAULT_WEB_VIEW_POOL_CAP = 4
        const val MIN_WEB_VIEW_POOL_CAP = 2
        const val MAX_WEB_VIEW_POOL_CAP = 8

        /**
         * Stored data is untrusted input: wrong field types degrade to
         * defaults, a non-Cloudflare dashboard URL is reset, CR/LF in the
         * UA are blanked, and the theme index is clamped to 0..2.
         */
        fun fromJson(json: Map<String, Any?>): CfSettings {
            val url = json["dashboardUrl"] as? String
            val ua = json["userAgentOverride"] as? String
            val theme = json["themeModeIndex"] as? Number
            val poolCap = json["webViewPoolCap"] as? Number
            val sensitiveEnabled =
                json["sensitiveNavConfirmEnabled"] as? Boolean
            // Missing/null/wrong type = never customized (defaults);
            // a stored list is sanitized (invalid dropped, capped).
            val sensitivePatterns =
                (json["sensitiveNavPatterns"] as? List<*>)
                    ?.let { SensitiveNavPolicy.sanitizePatterns(it) }
            return CfSettings(
                dashboardUrl =
                    if (url != null && isAllowedDashboardUrl(url)) url
                    else DEFAULT_DASHBOARD_URL,
                userAgentOverride = ua
                    ?.replace(Regex("[\\r\\n]"), " ")?.trim() ?: "",
                themeModeIndex = theme?.toInt()?.coerceIn(0, 2) ?: 0,
                webViewPoolCap = poolCap?.toInt()?.coerceIn(
                    MIN_WEB_VIEW_POOL_CAP, MAX_WEB_VIEW_POOL_CAP,
                ) ?: DEFAULT_WEB_VIEW_POOL_CAP,
                sensitiveNavConfirmEnabled = sensitiveEnabled ?: true,
                sensitiveNavPatterns = sensitivePatterns,
                // Skeleton only: a stored true (hand-edited or from a
                // future build) must not enable injection that does
                // not exist in this build.
                sensitivePageLayerInjectionEnabled = false,
            )
        }
    }
}

/** Alias matching INTERFACES.md naming. */
typealias Settings = CfSettings

/**
 * Persisted UI state (`ui-state.v1`, native_bridge.dart:256-408):
 * `{"version":1,"activeAccountId":<id|null>}` plus appended keys
 * `sortByUsage` (account list sorted by quota usage) and
 * `collapsedGroups` (group names collapsed in the list). Old
 * payloads without the appended keys default; old builds ignore
 * them.
 */
data class UiState(
    val activeAccountId: String? = null,
    val sortByUsage: Boolean = false,
    val collapsedGroups: Set<String> = emptySet(),
) {
    fun toJson(): Map<String, Any?> = linkedMapOf(
        "version" to 1L,
        "activeAccountId" to activeAccountId,
        // Appended keys; never reorder the keys above. Collapsed
        // groups are written normalized + sorted for a stable payload.
        "sortByUsage" to sortByUsage,
        "collapsedGroups" to normalizeCollapsedGroups(collapsedGroups)
            .sorted(),
    )

    companion object {
        /** Cap on persisted collapsed-group names. */
        const val MAX_COLLAPSED_GROUPS = 200

        /**
         * Group names normalized like [Account.normalizeGroup],
         * blanks dropped, duplicates removed, capped at
         * [MAX_COLLAPSED_GROUPS] (first entries win).
         */
        fun normalizeCollapsedGroups(groups: Collection<String>): Set<String> =
            groups.asSequence()
                .map { Account.normalizeGroup(it) }
                .filter { it.isNotEmpty() }
                .distinct()
                .take(MAX_COLLAPSED_GROUPS)
                .toSet()

        /** Tolerant reader: wrong-typed fields degrade to defaults. */
        fun fromJson(json: Map<String, Any?>): UiState = UiState(
            activeAccountId = json["activeAccountId"] as? String,
            sortByUsage = json["sortByUsage"] as? Boolean ?: false,
            collapsedGroups = (json["collapsedGroups"] as? List<*>)
                ?.filterIsInstance<String>()
                ?.let { normalizeCollapsedGroups(it) }
                ?: emptySet(),
        )
    }
}

/**
 * Dart `DateTime.toUtc().toIso8601String()` formatting and
 * `DateTime.tryParse` parsing for the shapes Dart actually writes,
 * without java.time (API 26+ only; minSdk is the coordinator's call).
 *
 * Format: `YYYY-MM-DDTHH:MM:SS.mmmZ` (millis always present, matching
 * Dart for millisecond-precision values; Dart adds microsecond digits
 * only when microseconds are non-zero, which native timestamps — taken
 * from System.currentTimeMillis — never have).
 *
 * Parse accepts Dart's output plus offsets (`+08:00`, `+0800`, `+08`),
 * fractional seconds of any length (truncated to millis), a space
 * separator, and date-only forms. Returns null on anything malformed,
 * mirroring `DateTime.tryParse` returning null.
 */
object IsoTime {
    private const val MILLIS_PER_DAY = 86_400_000L

    fun formatUtc(epochMillis: Long): String {
        val days = Math.floorDiv(epochMillis, MILLIS_PER_DAY)
        var rem = Math.floorMod(epochMillis, MILLIS_PER_DAY)
        val (year, month, day) = civilFromDays(days)
        val hour = (rem / 3_600_000L).toInt(); rem %= 3_600_000L
        val minute = (rem / 60_000L).toInt(); rem %= 60_000L
        val second = (rem / 1_000L).toInt()
        val millis = (rem % 1_000L).toInt()
        val y = if (year in 0..9999) year.toString().padStart(4, '0') else year.toString()
        return buildString {
            append(y); append('-')
            append(month.toString().padStart(2, '0')); append('-')
            append(day.toString().padStart(2, '0')); append('T')
            append(hour.toString().padStart(2, '0')); append(':')
            append(minute.toString().padStart(2, '0')); append(':')
            append(second.toString().padStart(2, '0')); append('.')
            append(millis.toString().padStart(3, '0')); append('Z')
        }
    }

    fun parseToMillis(text: String): Long? {
        val s = text.trim()
        // Date part: YYYY-MM-DD (Dart also allows YYYYMMDD; not written by
        // toIso8601String, but cheap to accept).
        var pos = 0
        fun digits(n: Int): Int? {
            if (pos + n > s.length) return null
            var v = 0
            for (i in 0 until n) {
                val c = s[pos + i]
                if (!c.isDigit()) return null
                v = v * 10 + (c - '0')
            }
            pos += n
            return v
        }
        var sign = 1
        if (pos < s.length && (s[pos] == '-' || s[pos] == '+')) {
            if (s[pos] == '-') sign = -1
            pos++
        }
        val year = digits(4)?.times(sign) ?: return null
        var month = 1
        var day = 1
        if (pos < s.length && s[pos] == '-') {
            pos++
            month = digits(2) ?: return null
            if (pos >= s.length || s[pos] != '-') return null
            pos++
            day = digits(2) ?: return null
        } else if (pos + 4 <= s.length && s.substring(pos, pos + 4).all { it.isDigit() }) {
            month = digits(2) ?: return null
            day = digits(2) ?: return null
        }
        if (month !in 1..12 || day !in 1..31) return null

        var hour = 0
        var minute = 0
        var second = 0
        var millis = 0
        var offsetMillis = 0L
        var hasZone = false
        if (pos < s.length) {
            if (s[pos] != 'T' && s[pos] != ' ') return null
            pos++
            hour = digits(2) ?: return null
            if (pos < s.length && s[pos] == ':') {
                pos++
                minute = digits(2) ?: return null
                if (pos < s.length && s[pos] == ':') {
                    pos++
                    second = digits(2) ?: return null
                }
            } else {
                minute = digits(2) ?: return null
                if (pos + 2 <= s.length && s.substring(pos, pos + 2).all { it.isDigit() }) {
                    second = digits(2) ?: return null
                }
            }
            if (pos < s.length && (s[pos] == '.' || s[pos] == ',')) {
                pos++
                var frac = ""
                while (pos < s.length && s[pos].isDigit()) {
                    frac += s[pos]
                    pos++
                }
                if (frac.isEmpty()) return null
                millis = (frac + "000").substring(0, 3).toInt()
            }
            if (hour > 24 || minute > 59 || second > 60) return null
            if (pos < s.length) {
                when (s[pos]) {
                    'Z', 'z' -> {
                        hasZone = true
                        pos++
                    }
                    '+', '-' -> {
                        hasZone = true
                        val zoneSign = if (s[pos] == '-') -1 else 1
                        pos++
                        val zh = digits(2) ?: return null
                        var zm = 0
                        if (pos < s.length && s[pos] == ':') {
                            pos++
                            zm = digits(2) ?: return null
                        } else if (pos + 2 <= s.length &&
                            s.substring(pos, pos + 2).all { it.isDigit() }
                        ) {
                            zm = digits(2) ?: return null
                        }
                        if (zh > 23 || zm > 59) return null
                        offsetMillis = zoneSign * (zh * 3_600_000L + zm * 60_000L)
                    }
                    else -> return null
                }
            }
        }
        if (pos != s.length) return null
        // No zone designator: Dart treats the value as local time. Stored
        // payloads are always UTC ('Z'); for a zone-less string we treat
        // it as UTC rather than guessing a device zone in pure code.
        val days = daysFromCivil(year, month, day)
        val local = days * MILLIS_PER_DAY + hour * 3_600_000L +
            minute * 60_000L + second * 1_000L + millis
        return if (hasZone) local - offsetMillis else local
    }

    // Howard Hinnant's civil-date algorithms (public domain math).
    private fun daysFromCivil(y0: Int, m: Int, d: Int): Long {
        val y = if (m <= 2) y0 - 1 else y0
        val era = Math.floorDiv(y, 400)
        val yoe = y - era * 400 // [0, 399]
        val mp = if (m > 2) m - 3 else m + 9 // Mar=0 .. Feb=11
        val doy = (153 * mp + 2) / 5 + d - 1
        val doe = yoe * 365 + yoe / 4 - yoe / 100 + doy
        return era * 146097L + doe - 719468L
    }

    private fun civilFromDays(z0: Long): Triple<Int, Int, Int> {
        val z = z0 + 719468L
        val era = Math.floorDiv(z, 146097L)
        val doe = (z - era * 146097L).toInt() // [0, 146096]
        val yoe = (doe - doe / 1460 + doe / 36524 - doe / 146096) / 365
        val y = yoe + era.toInt() * 400
        val doy = doe - (365 * yoe + yoe / 4 - yoe / 100)
        val mp = (5 * doy + 2) / 153 // Mar=0 .. Feb=11
        val d = doy - (153 * mp + 2) / 5 + 1
        val m = if (mp < 10) mp + 3 else mp - 9
        return Triple(if (m <= 2) y + 1 else y, m, d)
    }
}
