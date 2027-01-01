package io.github.cfmulti.cf_multi.core

/**
 * Resource/quota snapshot model + opt-in token storage (plan item 5,
 * P1 slice B). Endpoint/permission verification record:
 * docs/resources-endpoints.md — nothing here invents an endpoint or a
 * quota number.
 *
 * Storage contract:
 *  - `tokens.v1`: ONLY API tokens the user explicitly opted in to save
 *    ("加密保存 Token 以便刷新"), keyed by local account id, inside the
 *    existing [EncryptedFileKvStore] single-master-key envelope,
 *    physically separate from `accounts.v1`. Default is NOT saved:
 *    one-shot fetch keeps the token in memory only.
 *  - Global API Key is NEVER saved: [ResourcesStore.saveToken] hard-
 *    rejects [StoredCredentialKind.GLOBAL_KEY] and `cfk_`-prefixed
 *    values (the newer global-key shape noted in TokenImport). A
 *    global key is unscoped/full-access; it may only be used one-shot
 *    elsewhere, never persisted here.
 *  - `resources.v1`: encrypted snapshot (zone/DNS/Worker/KV/D1/R2
 *    lists + per-section errors + fetch timestamp) per local account
 *    id. Contains domain/resource names, so it is treated as sensitive
 *    and encrypted like everything else; offline viewing shows the
 *    timestamp and a stale mark, never pretends to be live.
 *  - The token value never appears in toString()/errors/logs.
 */

enum class StoredCredentialKind { API_TOKEN, GLOBAL_KEY }

enum class ResourceSectionErrorKind {
    PERMISSION, RATE_LIMITED, HTTP, PARSE, NETWORK, REDIRECT, TRUNCATED,
}

data class ResourceSectionError(
    val kind: ResourceSectionErrorKind,
    val message: String,
    val httpStatus: Int? = null,
)

/** One section's outcome: items XOR/AND an isolated error. A permission
 *  failure in one section never fails the whole page. */
data class ResourceSection<T>(
    val items: List<T> = emptyList(),
    val error: ResourceSectionError? = null,
    /** True when pagination stopped early (page cap / unknown cursor). */
    val truncated: Boolean = false,
) {
    val isPermissionError: Boolean
        get() = error?.kind == ResourceSectionErrorKind.PERMISSION
}

data class ResourceZone(
    val id: String,
    val name: String,
    val status: String? = null,
    val accountId: String? = null,
    val planName: String? = null,
)

data class ResourceDnsRecord(
    val id: String,
    val type: String,
    val name: String,
    val content: String,
    val ttl: Long? = null,
    val proxied: Boolean? = null,
    val priority: Long? = null,
)

data class ResourceWorkerScript(
    /** Script name (the API's `id` for classic scripts). */
    val name: String,
    val tag: String? = null,
    val createdOn: String? = null,
    val modifiedOn: String? = null,
    val compatibilityDate: String? = null,
)

data class ResourceKvNamespace(
    val id: String,
    val title: String,
    val jurisdiction: String? = null,
)

data class ResourceD1Database(
    val uuid: String,
    val name: String,
    /** Raw `file_size` value as returned; unit not asserted (docs). */
    val fileSize: Long? = null,
    val createdAt: String? = null,
    val jurisdiction: String? = null,
)

data class ResourceR2Bucket(
    val name: String,
    val creationDate: String? = null,
    val location: String? = null,
    val jurisdiction: String? = null,
)

data class ResourceUser(val id: String? = null, val email: String? = null)

data class ResourceAccountRef(val id: String, val name: String)

/**
 * One quota/usage line. [value] is only ever a local aggregate of a
 * verified GET list (counts, D1 file_size raw sum); official usage
 * (Workers requests, KV/D1/R2 operations) has no GET interface inside
 * this slice's GET-only boundary — GraphQL Analytics is POST — so
 * those lines carry [value] = null and an explicit no-interface
 * [note] with its source. Never a fabricated number.
 */
data class ResourceQuotaEntry(
    val label: String,
    val value: String?,
    val note: String,
    val source: String,
)

data class ResourcesSnapshot(
    val localAccountId: String,
    val cloudflareAccountId: String?,
    val fetchedAtMillis: Long,
    val user: ResourceUser? = null,
    val userError: ResourceSectionError? = null,
    val accounts: ResourceSection<ResourceAccountRef> = ResourceSection(),
    val zones: ResourceSection<ResourceZone> = ResourceSection(),
    /** zoneId -> DNS records section (isolated per zone). */
    val dnsByZone: Map<String, ResourceSection<ResourceDnsRecord>> = emptyMap(),
    val workers: ResourceSection<ResourceWorkerScript> = ResourceSection(),
    val kvNamespaces: ResourceSection<ResourceKvNamespace> = ResourceSection(),
    val d1Databases: ResourceSection<ResourceD1Database> = ResourceSection(),
    val r2Buckets: ResourceSection<ResourceR2Bucket> = ResourceSection(),
    val quota: List<ResourceQuotaEntry> = emptyList(),
) {
    fun isStale(nowMillis: Long, staleAfterMillis: Long = STALE_AFTER_MILLIS): Boolean =
        nowMillis - fetchedAtMillis > staleAfterMillis

    companion object {
        /** Older than this, the UI marks the snapshot 过期/stale. */
        const val STALE_AFTER_MILLIS: Long = 60 * 60 * 1000L
    }
}

class ResourcesStore(private val kv: KvStore) {

    // ---- opt-in token storage (tokens.v1) ---------------------------

    /**
     * Save an API token for [localAccountId]. Requires explicit
     * [optIn] = true (the UI checkbox); without it this throws and
     * writes nothing — the default remains one-shot, memory-only.
     * Global API Keys are refused unconditionally.
     */
    @Synchronized
    fun saveToken(
        localAccountId: String,
        kind: StoredCredentialKind,
        token: String,
        optIn: Boolean,
        nowMillis: Long = System.currentTimeMillis(),
    ) {
        require(localAccountId.isNotBlank()) { "local account id required" }
        require(optIn) {
            "token save requires explicit opt-in; default is not saved"
        }
        require(kind == StoredCredentialKind.API_TOKEN) {
            "Global API Key must never be saved; use a scoped API token"
        }
        val value = token.trim()
        require(value.isNotEmpty() && !value.any { it.isWhitespace() }) {
            "invalid API token shape"
        }
        require(!value.startsWith("cfk_")) {
            "Global API Key must never be saved; use a scoped API token"
        }
        val all = readTokenMap().toMutableMap()
        all[localAccountId] = linkedMapOf<String, Any?>(
            "kind" to kind.name,
            "token" to value,
            "savedAtMillis" to nowMillis,
        )
        kv.write(TOKENS_KEY, MiniJson.stringify(linkedMapOf("v" to 1L, "byAccount" to all)))
    }

    /** Saved token for refresh, or null. Caller must not log it. */
    @Synchronized
    fun loadToken(localAccountId: String): String? {
        val entry = readTokenMap()[localAccountId] as? Map<*, *> ?: return null
        if (entry["kind"] != StoredCredentialKind.API_TOKEN.name) return null
        return (entry["token"] as? String)?.trim()?.ifEmpty { null }
    }

    @Synchronized
    fun hasSavedToken(localAccountId: String): Boolean =
        loadToken(localAccountId) != null

    /** Delete the saved token; afterwards refresh needs re-entry. */
    @Synchronized
    fun deleteToken(localAccountId: String) {
        val all = readTokenMap().toMutableMap()
        if (all.remove(localAccountId) == null) return
        if (all.isEmpty()) {
            kv.delete(TOKENS_KEY)
        } else {
            kv.write(
                TOKENS_KEY,
                MiniJson.stringify(linkedMapOf("v" to 1L, "byAccount" to all)),
            )
        }
    }

    private fun readTokenMap(): Map<String, Any?> {
        val raw = kv.read(TOKENS_KEY) ?: return emptyMap()
        val root = try {
            MiniJson.parseObject(raw)
        } catch (_: IllegalArgumentException) {
            // Corrupt secret store: fail closed, surface nothing.
            throw IllegalStateException("saved token store is unreadable")
        }
        @Suppress("UNCHECKED_CAST")
        return (root["byAccount"] as? Map<String, Any?>) ?: emptyMap()
    }

    // ---- encrypted snapshot (resources.v1) --------------------------

    @Synchronized
    fun saveSnapshot(snapshot: ResourcesSnapshot) {
        val all = readSnapshotMap().toMutableMap()
        all[snapshot.localAccountId] = snapshotToJson(snapshot)
        kv.write(
            RESOURCES_KEY,
            MiniJson.stringify(linkedMapOf("v" to 1L, "byAccount" to all)),
        )
    }

    @Synchronized
    fun loadSnapshot(localAccountId: String): ResourcesSnapshot? {
        val entry = readSnapshotMap()[localAccountId] as? Map<*, *> ?: return null
        return snapshotFromJson(localAccountId, entry)
    }

    @Synchronized
    fun deleteSnapshot(localAccountId: String) {
        val all = readSnapshotMap().toMutableMap()
        if (all.remove(localAccountId) == null) return
        if (all.isEmpty()) {
            kv.delete(RESOURCES_KEY)
        } else {
            kv.write(
                RESOURCES_KEY,
                MiniJson.stringify(linkedMapOf("v" to 1L, "byAccount" to all)),
            )
        }
    }

    /** Account deletion cleanup: token + snapshot both go. */
    @Synchronized
    fun deleteAllForAccount(localAccountId: String) {
        deleteToken(localAccountId)
        deleteSnapshot(localAccountId)
    }

    private fun readSnapshotMap(): Map<String, Any?> {
        val raw = kv.read(RESOURCES_KEY) ?: return emptyMap()
        val root = try {
            MiniJson.parseObject(raw)
        } catch (_: IllegalArgumentException) {
            return emptyMap() // snapshot is a cache; corrupt = absent
        }
        @Suppress("UNCHECKED_CAST")
        return (root["byAccount"] as? Map<String, Any?>) ?: emptyMap()
    }

    companion object {
        const val TOKENS_KEY = "tokens.v1"
        const val RESOURCES_KEY = "resources.v1"
    }
}

// ---- snapshot JSON (tolerant reader: unknown/missing keys default) --

private fun errorToJson(e: ResourceSectionError?): Any? = e?.let {
    linkedMapOf<String, Any?>(
        "kind" to it.kind.name, "message" to it.message,
        "httpStatus" to it.httpStatus?.toLong(),
    )
}

private fun errorFromJson(v: Any?): ResourceSectionError? {
    val m = v as? Map<*, *> ?: return null
    val kind = ResourceSectionErrorKind.entries
        .firstOrNull { it.name == m["kind"] } ?: ResourceSectionErrorKind.HTTP
    return ResourceSectionError(
        kind = kind,
        message = m["message"]?.toString() ?: "",
        httpStatus = (m["httpStatus"] as? Number)?.toInt(),
    )
}

private fun <T> sectionToJson(
    s: ResourceSection<T>,
    item: (T) -> Map<String, Any?>,
): Map<String, Any?> = linkedMapOf(
    "items" to s.items.map(item),
    "error" to errorToJson(s.error),
    "truncated" to s.truncated,
)

private fun <T> sectionFromJson(
    v: Any?,
    item: (Map<*, *>) -> T?,
): ResourceSection<T> {
    val m = v as? Map<*, *> ?: return ResourceSection()
    val items = (m["items"] as? List<*>)
        ?.mapNotNull { (it as? Map<*, *>)?.let(item) } ?: emptyList()
    return ResourceSection(
        items = items,
        error = errorFromJson(m["error"]),
        truncated = m["truncated"] == true,
    )
}

private fun snapshotToJson(s: ResourcesSnapshot): Map<String, Any?> = linkedMapOf(
    "cloudflareAccountId" to s.cloudflareAccountId,
    "fetchedAtMillis" to s.fetchedAtMillis,
    "user" to s.user?.let {
        linkedMapOf<String, Any?>("id" to it.id, "email" to it.email)
    },
    "userError" to errorToJson(s.userError),
    "accounts" to sectionToJson(s.accounts) {
        linkedMapOf("id" to it.id, "name" to it.name)
    },
    "zones" to sectionToJson(s.zones) {
        linkedMapOf<String, Any?>(
            "id" to it.id, "name" to it.name, "status" to it.status,
            "accountId" to it.accountId, "planName" to it.planName,
        )
    },
    "dnsByZone" to s.dnsByZone.mapValues { (_, sec) ->
        sectionToJson(sec) {
            linkedMapOf<String, Any?>(
                "id" to it.id, "type" to it.type, "name" to it.name,
                "content" to it.content, "ttl" to it.ttl,
                "proxied" to it.proxied, "priority" to it.priority,
            )
        }
    },
    "workers" to sectionToJson(s.workers) {
        linkedMapOf<String, Any?>(
            "name" to it.name, "tag" to it.tag,
            "createdOn" to it.createdOn, "modifiedOn" to it.modifiedOn,
            "compatibilityDate" to it.compatibilityDate,
        )
    },
    "kvNamespaces" to sectionToJson(s.kvNamespaces) {
        linkedMapOf<String, Any?>(
            "id" to it.id, "title" to it.title,
            "jurisdiction" to it.jurisdiction,
        )
    },
    "d1Databases" to sectionToJson(s.d1Databases) {
        linkedMapOf<String, Any?>(
            "uuid" to it.uuid, "name" to it.name,
            "fileSize" to it.fileSize, "createdAt" to it.createdAt,
            "jurisdiction" to it.jurisdiction,
        )
    },
    "r2Buckets" to sectionToJson(s.r2Buckets) {
        linkedMapOf<String, Any?>(
            "name" to it.name, "creationDate" to it.creationDate,
            "location" to it.location, "jurisdiction" to it.jurisdiction,
        )
    },
    "quota" to s.quota.map {
        linkedMapOf<String, Any?>(
            "label" to it.label, "value" to it.value,
            "note" to it.note, "source" to it.source,
        )
    },
)

private fun snapshotFromJson(
    localAccountId: String,
    m: Map<*, *>,
): ResourcesSnapshot = ResourcesSnapshot(
    localAccountId = localAccountId,
    cloudflareAccountId = m["cloudflareAccountId"] as? String,
    fetchedAtMillis = (m["fetchedAtMillis"] as? Number)?.toLong() ?: 0L,
    user = (m["user"] as? Map<*, *>)?.let {
        ResourceUser(it["id"] as? String, it["email"] as? String)
    },
    userError = errorFromJson(m["userError"]),
    accounts = sectionFromJson(m["accounts"]) {
        val id = it["id"] as? String ?: return@sectionFromJson null
        ResourceAccountRef(id, it["name"]?.toString() ?: "")
    },
    zones = sectionFromJson(m["zones"]) {
        val id = it["id"] as? String ?: return@sectionFromJson null
        ResourceZone(
            id, it["name"]?.toString() ?: "", it["status"] as? String,
            it["accountId"] as? String, it["planName"] as? String,
        )
    },
    dnsByZone = ((m["dnsByZone"] as? Map<*, *>) ?: emptyMap<Any, Any>())
        .entries.mapNotNull { (k, v) ->
            val zoneId = k as? String ?: return@mapNotNull null
            zoneId to sectionFromJson(v) {
                val id = it["id"] as? String ?: return@sectionFromJson null
                ResourceDnsRecord(
                    id, it["type"]?.toString() ?: "",
                    it["name"]?.toString() ?: "",
                    it["content"]?.toString() ?: "",
                    (it["ttl"] as? Number)?.toLong(),
                    it["proxied"] as? Boolean,
                    (it["priority"] as? Number)?.toLong(),
                )
            }
        }.toMap(),
    workers = sectionFromJson(m["workers"]) {
        val name = it["name"] as? String ?: return@sectionFromJson null
        ResourceWorkerScript(
            name, it["tag"] as? String, it["createdOn"] as? String,
            it["modifiedOn"] as? String, it["compatibilityDate"] as? String,
        )
    },
    kvNamespaces = sectionFromJson(m["kvNamespaces"]) {
        val id = it["id"] as? String ?: return@sectionFromJson null
        ResourceKvNamespace(
            id, it["title"]?.toString() ?: "", it["jurisdiction"] as? String,
        )
    },
    d1Databases = sectionFromJson(m["d1Databases"]) {
        val uuid = it["uuid"] as? String ?: return@sectionFromJson null
        ResourceD1Database(
            uuid, it["name"]?.toString() ?: "",
            (it["fileSize"] as? Number)?.toLong(),
            it["createdAt"] as? String, it["jurisdiction"] as? String,
        )
    },
    r2Buckets = sectionFromJson(m["r2Buckets"]) {
        val name = it["name"] as? String ?: return@sectionFromJson null
        ResourceR2Bucket(
            name, it["creationDate"] as? String,
            it["location"] as? String, it["jurisdiction"] as? String,
        )
    },
    quota = ((m["quota"] as? List<*>) ?: emptyList<Any>()).mapNotNull {
        val q = it as? Map<*, *> ?: return@mapNotNull null
        ResourceQuotaEntry(
            label = q["label"]?.toString() ?: return@mapNotNull null,
            value = q["value"] as? String,
            note = q["note"]?.toString() ?: "",
            source = q["source"]?.toString() ?: "",
        )
    },
)
