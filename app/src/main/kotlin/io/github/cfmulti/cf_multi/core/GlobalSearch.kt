package io.github.cfmulti.cf_multi.core

import java.util.Locale

/**
 * Global search (Phase2 slice B): pure, cache-only search across
 * every account and its cached [ResourcesSnapshot]
 * (zone / DNS / Worker / KV / D1 / R2 names). ZERO network: this
 * file has no I/O, no clock of its own (callers pass `nowMillis`),
 * and never triggers a fetch — an account without a cached
 * snapshot simply contributes its account fields, and the outcome
 * says so via [GlobalSearchOutcome.hasCache] so the UI can show an
 * honest no-cache state instead of pretending coverage.
 *
 * Ranking: field class first (primary name > secondary detail >
 * tertiary id/group/tag), then match class (exact > prefix >
 * word-boundary substring > substring > multi-token). Ties break
 * deterministically (shorter name, account display, kind order,
 * name, account id) so results never shuffle between keystrokes.
 *
 * Caps: query [MAX_QUERY_LENGTH] chars, at most [MAX_RESULTS]
 * results returned ([GlobalSearchOutcome.totalMatches] /
 * [GlobalSearchOutcome.truncated] report the overflow), indexed
 * entries capped at [MAX_INDEX_ENTRIES] with
 * [GlobalSearchOutcome.indexTruncated] set rather than silently
 * dropping the tail.
 *
 * Tap contract for the coordinator: a result carries
 * ([GlobalSearchResult.accountId], [GlobalSearchResult.section])
 * where [GlobalSearchSection.key] matches the ResourcesPage
 * collapsible-section keys ("workers" / "kv" / "d1" / "r2";
 * "zones" for zone+DNS, whose accordion expands per-zone via
 * [GlobalSearchResult.zoneId]; "account" for the account itself).
 * The coordinator opens that account's resources page and expands
 * the section; this slice does not touch ResourcesPage.
 */

/** ResourcesPage section a result jumps to. [key] is the page's
 *  existing collapsed-section key where one exists. */
enum class GlobalSearchSection(val key: String, val label: String) {
    ACCOUNT("account", "账号"),
    ZONES("zones", "域名与 DNS"),
    WORKERS("workers", "Workers"),
    KV("kv", "KV 命名空间"),
    D1("d1", "D1 数据库"),
    R2("r2", "R2 桶"),
}

/** What a result is. [section] is where tapping it lands. */
enum class GlobalSearchKind(
    val label: String,
    val section: GlobalSearchSection,
) {
    ACCOUNT("账号", GlobalSearchSection.ACCOUNT),
    ZONE("域名", GlobalSearchSection.ZONES),
    DNS("DNS 记录", GlobalSearchSection.ZONES),
    WORKER("Worker", GlobalSearchSection.WORKERS),
    KV("KV 命名空间", GlobalSearchSection.KV),
    D1("D1 数据库", GlobalSearchSection.D1),
    R2("R2 桶", GlobalSearchSection.R2),
}

data class GlobalSearchResult(
    val accountId: String,
    /** Note-first account display name (Account.displayName). */
    val accountDisplay: String,
    val kind: GlobalSearchKind,
    /** Resource/account name as displayed (length-capped). */
    val name: String,
    /** Secondary line (email/group, DNS type+content, id tail…),
     *  null when there is nothing honest to add. */
    val detail: String?,
    /** Snapshot fetch time; null for account results (local data,
     *  not a cache) and only then. */
    val fetchedAtMillis: Long?,
    /** True when the snapshot is older than
     *  [ResourcesSnapshot.STALE_AFTER_MILLIS] or its fetch time is
     *  unknown (<= 0). Always false for account results. */
    val stale: Boolean,
    /** Zone id for ZONE/DNS results (per-zone accordion expand). */
    val zoneId: String? = null,
    /** Resource identity (zone/KV/D1 id, worker/R2 name, DNS id)
     *  when the snapshot carries one. */
    val resourceId: String? = null,
    /** Lower is better; exposed for tests/diagnostics, not UI. */
    val score: Int = 0,
) {
    val section: GlobalSearchSection get() = kind.section

    /** "5分钟前 · 已过期"-style cache age, or null for account
     *  results. Wording mirrors ResourcesPage's section time. */
    fun staleLabel(nowMillis: Long): String? =
        fetchedAtMillis?.let { GlobalSearchLogic.staleLabel(it, nowMillis) }
}

/** One kind-group of results, in [GlobalSearchKind] order. */
data class GlobalSearchGroup(
    val kind: GlobalSearchKind,
    val results: List<GlobalSearchResult>,
)

data class GlobalSearchOutcome(
    /** Normalized query actually searched ("" = nothing searched). */
    val query: String,
    val results: List<GlobalSearchResult>,
    /** Matches before the [GlobalSearchLogic.MAX_RESULTS] cap. */
    val totalMatches: Int,
    val truncated: Boolean,
    /** Any searched account had a cached snapshot at all. */
    val hasCache: Boolean,
    val cachedAccountCount: Int,
    val accountCount: Int,
    /** Resource entries indexed (excludes account entries). */
    val indexedResourceCount: Int,
    val indexTruncated: Boolean,
    val searchedAtMillis: Long,
) {
    /** Results grouped by kind (fixed kind order, rank order kept
     *  inside each group) for the grouped list UI. */
    fun grouped(): List<GlobalSearchGroup> =
        GlobalSearchKind.entries.mapNotNull { kind ->
            val inKind = results.filter { it.kind == kind }
            if (inKind.isEmpty()) null else GlobalSearchGroup(kind, inKind)
        }
}

object GlobalSearchLogic {
    const val MAX_QUERY_LENGTH = 64
    const val MAX_RESULTS = 100
    const val MAX_INDEX_ENTRIES = 20_000
    private const val MAX_FIELD_LENGTH = 512
    private const val MAX_NAME_LENGTH = 256

    // Match classes (lower is better), combined as
    // score = fieldClass * 10 + matchClass.
    private const val MATCH_EXACT = 0
    private const val MATCH_PREFIX = 1
    private const val MATCH_BOUNDARY = 2
    private const val MATCH_SUBSTRING = 3
    private const val MATCH_TOKEN = 4
    private const val FIELD_PRIMARY = 0
    private const val FIELD_SECONDARY = 1
    private const val FIELD_TERTIARY = 2
    /** Tokens spread across different fields of one entry. */
    private const val FIELD_SPREAD = 3

    /**
     * Normalize a query (or, with a bigger cap, a searchable
     * field): strip ISO controls and Unicode format chars (bidi
     * spoofing, ZWSP/BOM — same rule as Account.normalizeGroup),
     * collapse every whitespace run to one space, trim, lowercase
     * (root locale), cap length without splitting a surrogate
     * pair. Blank/control-only input normalizes to "".
     */
    fun normalizeQuery(raw: String): String =
        normalize(raw, MAX_QUERY_LENGTH)

    private fun normalize(raw: String, maxLength: Int): String {
        val out = StringBuilder(minOf(raw.length, maxLength))
        var pendingSpace = false
        var i = 0
        while (i < raw.length) {
            val cp = Character.codePointAt(raw, i)
            i += Character.charCount(cp)
            when {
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
            if (out.length > maxLength) break
        }
        var result = out.toString().lowercase(Locale.ROOT)
        if (result.length > maxLength) {
            var end = maxLength
            if (Character.isHighSurrogate(result[end - 1])) end--
            result = result.substring(0, end).trimEnd()
        }
        return result
    }

    /** Cache-age label mirroring ResourcesPage wording; unknown
     *  (<= 0) fetch times say so and count as stale, future times
     *  (clock skew) read as 刚刚， never negative. */
    fun staleLabel(fetchedAtMillis: Long, nowMillis: Long): String {
        if (fetchedAtMillis <= 0L) return "缓存时间未知 · 已过期"
        val diff = nowMillis - fetchedAtMillis
        val base = when {
            diff < 60_000L -> "刚刚"
            diff < 60 * 60_000L -> "${diff / 60_000L}分钟前"
            diff < 24 * 60 * 60_000L -> "${diff / (60 * 60_000L)}小时前"
            else -> "${diff / (24 * 60 * 60_000L)}天前"
        }
        return if (isStale(fetchedAtMillis, nowMillis)) {
            "$base · 已过期"
        } else {
            base
        }
    }

    fun isStale(fetchedAtMillis: Long, nowMillis: Long): Boolean =
        fetchedAtMillis <= 0L ||
            nowMillis - fetchedAtMillis >
            ResourcesSnapshot.STALE_AFTER_MILLIS

    /**
     * One-shot convenience: build an index and search it. The UI
     * builds a [GlobalSearchIndex] once per cache load and reuses
     * it per keystroke instead.
     */
    fun search(
        accounts: List<Account>,
        snapshotsByAccountId: Map<String, ResourcesSnapshot?>,
        rawQuery: String,
        nowMillis: Long,
        limit: Int = MAX_RESULTS,
    ): GlobalSearchOutcome =
        GlobalSearchIndex(accounts, snapshotsByAccountId)
            .search(rawQuery, nowMillis, limit)

    // ---- index construction (internal entry model) ----------------

    internal class Entry(
        val accountId: String,
        val accountDisplay: String,
        val kind: GlobalSearchKind,
        val name: String,
        val detail: String?,
        val fetchedAtMillis: Long?,
        val zoneId: String?,
        val resourceId: String?,
        /** (normalized value, field class) pairs, best first. */
        val fields: List<Pair<String, Int>>,
        val dedupeKey: String,
    )

    internal fun buildEntries(
        accounts: List<Account>,
        snapshotsByAccountId: Map<String, ResourcesSnapshot?>,
    ): Triple<List<Entry>, Int, Boolean> {
        val entries = mutableListOf<Entry>()
        val seenKeys = HashSet<String>()
        var cachedAccounts = 0
        var truncated = false

        fun add(entry: Entry) {
            if (truncated) return
            if (!seenKeys.add(entry.dedupeKey)) return
            if (entries.size >= MAX_INDEX_ENTRIES) {
                truncated = true
                return
            }
            entries += entry
        }

        fun field(value: String?, fieldClass: Int): Pair<String, Int>? {
            val normalized = value
                ?.let { normalize(it, MAX_FIELD_LENGTH) }
                ?.ifEmpty { null } ?: return null
            return normalized to fieldClass
        }

        fun capName(raw: String): String {
            val trimmed = raw.trim()
            if (trimmed.length <= MAX_NAME_LENGTH) return trimmed
            var end = MAX_NAME_LENGTH
            if (Character.isHighSurrogate(trimmed[end - 1])) end--
            return trimmed.substring(0, end)
        }

        // Duplicate account ids: first record wins (the store's
        // list should never contain dupes; a corrupt one must not
        // double every result).
        val seenAccounts = HashSet<String>()
        for (account in accounts) {
            if (account.id.isBlank() || !seenAccounts.add(account.id)) {
                continue
            }
            val display = capName(account.displayName)
            val hasNote = !account.note.isNullOrBlank()
            add(
                Entry(
                    accountId = account.id,
                    accountDisplay = display,
                    kind = GlobalSearchKind.ACCOUNT,
                    name = display,
                    detail = listOfNotNull(
                        account.label.trim()
                            .takeIf { hasNote && it.isNotEmpty() },
                        account.email?.trim()?.ifEmpty { null },
                        account.group?.trim()?.ifEmpty { null }
                            ?.let { "分组 $it" },
                    ).joinToString(" · ").ifEmpty { null },
                    fetchedAtMillis = null,
                    zoneId = null,
                    resourceId = account.id,
                    fields = listOfNotNull(
                        field(account.note, FIELD_PRIMARY),
                        field(account.label, FIELD_PRIMARY),
                        field(account.email, FIELD_SECONDARY),
                        field(account.group, FIELD_TERTIARY),
                        field(account.cloudflareAccountId, FIELD_TERTIARY),
                    ) + account.tags.mapNotNull {
                        field(it, FIELD_TERTIARY)
                    },
                    dedupeKey = "account|${account.id}",
                ),
            )

            // A snapshot keyed to another account (stale map entry
            // after a delete/re-add) is never attributed here.
            val snap = snapshotsByAccountId[account.id]
                ?.takeIf { it.localAccountId == account.id }
                ?: continue
            cachedAccounts++
            val fetchedAt = snap.fetchedAtMillis
            val zoneNameById = snap.zones.items
                .associate { it.id to it.name }

            for (zone in snap.zones.items) {
                val name = capName(zone.name.ifEmpty { zone.id })
                if (name.isEmpty()) continue
                add(
                    Entry(
                        account.id, display, GlobalSearchKind.ZONE,
                        name,
                        listOfNotNull(
                            zone.status?.trim()?.ifEmpty { null },
                            zone.planName?.trim()?.ifEmpty { null },
                        ).joinToString(" · ").ifEmpty { null },
                        fetchedAt, zone.id, zone.id,
                        listOfNotNull(
                            field(zone.name.ifEmpty { zone.id }, FIELD_PRIMARY),
                            field(zone.id, FIELD_TERTIARY),
                        ),
                        "zone|${account.id}|${zone.id}",
                    ),
                )
            }
            for ((zoneId, section) in snap.dnsByZone) {
                for (rec in section.items) {
                    val name = capName(rec.name)
                    if (name.isEmpty()) continue
                    add(
                        Entry(
                            account.id, display, GlobalSearchKind.DNS,
                            name,
                            listOfNotNull(
                                rec.type.trim().ifEmpty { null },
                                rec.content.trim().ifEmpty { null },
                                zoneNameById[zoneId]
                                    ?.trim()?.ifEmpty { null },
                            ).joinToString(" · ").ifEmpty { null },
                            fetchedAt, zoneId, rec.id.ifEmpty { null },
                            listOfNotNull(
                                field(rec.name, FIELD_PRIMARY),
                                field(rec.content, FIELD_SECONDARY),
                                field(rec.type, FIELD_TERTIARY),
                            ),
                            // Same record listed twice (or re-fetched
                            // under a new id) is one result; distinct
                            // type/content stays distinct.
                            "dns|${account.id}|$zoneId|" +
                                "${normalize(rec.name, MAX_FIELD_LENGTH)}|" +
                                "${rec.type.trim().lowercase(Locale.ROOT)}|" +
                                normalize(rec.content, MAX_FIELD_LENGTH),
                        ),
                    )
                }
            }
            for (worker in snap.workers.items) {
                val name = capName(worker.name)
                if (name.isEmpty()) continue
                add(
                    Entry(
                        account.id, display, GlobalSearchKind.WORKER,
                        name,
                        listOfNotNull(
                            worker.modifiedOn?.trim()
                                ?.ifEmpty { null }?.let { "修改 $it" },
                            worker.compatibilityDate?.trim()
                                ?.ifEmpty { null }
                                ?.let { "compat $it" },
                        ).joinToString(" · ").ifEmpty { null },
                        fetchedAt, null, worker.name,
                        listOfNotNull(field(worker.name, FIELD_PRIMARY)),
                        "worker|${account.id}|" +
                            normalize(worker.name, MAX_FIELD_LENGTH),
                    ),
                )
            }
            for (ns in snap.kvNamespaces.items) {
                val name = capName(ns.title.ifEmpty { ns.id })
                if (name.isEmpty()) continue
                add(
                    Entry(
                        account.id, display, GlobalSearchKind.KV,
                        name,
                        listOfNotNull(
                            ns.jurisdiction?.trim()?.ifEmpty { null },
                            ns.id.trim().ifEmpty { null }
                                ?.let { "ID ${it.take(8)}" },
                        ).joinToString(" · ").ifEmpty { null },
                        fetchedAt, null, ns.id,
                        listOfNotNull(
                            field(ns.title.ifEmpty { ns.id }, FIELD_PRIMARY),
                            field(ns.id, FIELD_TERTIARY),
                        ),
                        "kv|${account.id}|${ns.id}",
                    ),
                )
            }
            for (db in snap.d1Databases.items) {
                val name = capName(db.name.ifEmpty { db.uuid })
                if (name.isEmpty()) continue
                add(
                    Entry(
                        account.id, display, GlobalSearchKind.D1,
                        name,
                        listOfNotNull(
                            db.fileSize?.let { "file_size $it（接口原值）" },
                            db.uuid.trim().ifEmpty { null }
                                ?.let { "ID ${it.take(8)}" },
                        ).joinToString(" · ").ifEmpty { null },
                        fetchedAt, null, db.uuid,
                        listOfNotNull(
                            field(db.name.ifEmpty { db.uuid }, FIELD_PRIMARY),
                            field(db.uuid, FIELD_TERTIARY),
                        ),
                        "d1|${account.id}|${db.uuid}",
                    ),
                )
            }
            for (bucket in snap.r2Buckets.items) {
                val name = capName(bucket.name)
                if (name.isEmpty()) continue
                add(
                    Entry(
                        account.id, display, GlobalSearchKind.R2,
                        name,
                        listOfNotNull(
                            bucket.location?.trim()?.ifEmpty { null },
                            bucket.jurisdiction?.trim()?.ifEmpty { null },
                        ).joinToString(" · ").ifEmpty { null },
                        fetchedAt, null, bucket.name,
                        listOfNotNull(
                            field(bucket.name, FIELD_PRIMARY),
                            field(bucket.location, FIELD_SECONDARY),
                            field(bucket.jurisdiction, FIELD_SECONDARY),
                        ),
                        "r2|${account.id}|" +
                            normalize(bucket.name, MAX_FIELD_LENGTH),
                    ),
                )
            }
        }
        return Triple(entries, cachedAccounts, truncated)
    }

    // ---- matching ---------------------------------------------------

    /** Best score for [entry] against [query]/[tokens], or null
     *  when not every token matches somewhere in the entry. */
    internal fun score(
        entry: Entry,
        query: String,
        tokens: List<String>,
    ): Int? {
        var best: Int? = null
        for ((value, fieldClass) in entry.fields) {
            val matchClass = matchClass(value, query)
            if (matchClass != null) {
                val candidate = fieldClass * 10 + matchClass
                if (best == null || candidate < best) best = candidate
            }
        }
        if (best != null) return best
        if (tokens.size < 2) return null
        // Multi-token AND: every token must hit some field. All
        // tokens inside one field ranks by that field; spread
        // across fields ranks below any single-field hit.
        val tokenFieldClasses = tokens.map { token ->
            entry.fields
                .filter { (value, _) -> value.contains(token) }
                .minOfOrNull { it.second }
                ?: return null
        }
        val singleField = entry.fields
            .filter { (value, _) -> tokens.all { value.contains(it) } }
            .minOfOrNull { it.second }
        return if (singleField != null) {
            singleField * 10 + MATCH_TOKEN
        } else {
            FIELD_SPREAD * 10 + MATCH_TOKEN +
                (tokenFieldClasses.max() - FIELD_TERTIARY)
                    .coerceAtLeast(0)
        }
    }

    private fun matchClass(value: String, query: String): Int? {
        if (value == query) return MATCH_EXACT
        val index = value.indexOf(query)
        if (index < 0) return null
        if (index == 0) return MATCH_PREFIX
        val before = Character.codePointBefore(value, index)
        return if (!Character.isLetterOrDigit(before)) {
            MATCH_BOUNDARY
        } else {
            MATCH_SUBSTRING
        }
    }
}

/**
 * Prebuilt search index over accounts + cached snapshots. Build
 * once when the cache is (re)loaded; [search] is then a pure scan
 * per keystroke. Immutable and safe to reuse across queries.
 */
class GlobalSearchIndex(
    accounts: List<Account>,
    snapshotsByAccountId: Map<String, ResourcesSnapshot?>,
) {
    private val entries: List<GlobalSearchLogic.Entry>
    private val cachedAccountCount: Int
    private val indexTruncated: Boolean
    val accountCount: Int
    val indexedResourceCount: Int
    val hasCache: Boolean get() = cachedAccountCount > 0

    init {
        val (built, cached, truncated) =
            GlobalSearchLogic.buildEntries(accounts, snapshotsByAccountId)
        entries = built
        cachedAccountCount = cached
        indexTruncated = truncated
        accountCount = entries.count {
            it.kind == GlobalSearchKind.ACCOUNT
        }
        indexedResourceCount = entries.size - accountCount
    }

    fun search(
        rawQuery: String,
        nowMillis: Long,
        limit: Int = GlobalSearchLogic.MAX_RESULTS,
    ): GlobalSearchOutcome {
        val query = GlobalSearchLogic.normalizeQuery(rawQuery)
        val cap = limit.coerceIn(1, GlobalSearchLogic.MAX_RESULTS)
        if (query.isEmpty()) {
            return outcome(query, emptyList(), 0, nowMillis)
        }
        val tokens = query.split(' ').filter { it.isNotEmpty() }
        val matches = entries.mapNotNull { entry ->
            GlobalSearchLogic.score(entry, query, tokens)
                ?.let { entry to it }
        }.sortedWith(
            compareBy<Pair<GlobalSearchLogic.Entry, Int>> { it.second }
                .thenBy { it.first.name.length }
                .thenBy { it.first.accountDisplay.lowercase(Locale.ROOT) }
                .thenBy { it.first.kind.ordinal }
                .thenBy { it.first.name.lowercase(Locale.ROOT) }
                .thenBy { it.first.accountId },
        )
        val results = matches.take(cap).map { (entry, score) ->
            GlobalSearchResult(
                accountId = entry.accountId,
                accountDisplay = entry.accountDisplay,
                kind = entry.kind,
                name = entry.name,
                detail = entry.detail,
                fetchedAtMillis = entry.fetchedAtMillis,
                stale = entry.fetchedAtMillis?.let {
                    GlobalSearchLogic.isStale(it, nowMillis)
                } ?: false,
                zoneId = entry.zoneId,
                resourceId = entry.resourceId,
                score = score,
            )
        }
        return outcome(query, results, matches.size, nowMillis)
    }

    private fun outcome(
        query: String,
        results: List<GlobalSearchResult>,
        totalMatches: Int,
        nowMillis: Long,
    ): GlobalSearchOutcome = GlobalSearchOutcome(
        query = query,
        results = results,
        totalMatches = totalMatches,
        truncated = totalMatches > results.size,
        hasCache = hasCache,
        cachedAccountCount = cachedAccountCount,
        accountCount = accountCount,
        indexedResourceCount = indexedResourceCount,
        indexTruncated = indexTruncated,
        searchedAtMillis = nowMillis,
    )
}
