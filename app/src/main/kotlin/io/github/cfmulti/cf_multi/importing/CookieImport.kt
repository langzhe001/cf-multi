package io.github.cfmulti.cf_multi.importing

import java.time.Instant

/**
 * Cookie import parsers: JSON array, Netscape cookies.txt, Header string.
 * Port of Flutter v0.1.15 lib/core/cookie_import.dart, behavior-identical.
 *
 * Domain binding is strict: only `cloudflare.com` and its subdomains
 * (which includes `dash.cloudflare.com`) are accepted. Everything else is
 * rejected with a reason. Expired cookies are reported separately and are
 * never in [CookieImportResult.accepted].
 *
 * Redaction rule: summaries, rejections and `toString()` carry cookie
 * NAMES and DOMAINS only. Values never appear in logs or summaries; the
 * only value-bearing accessor is [CookieEntry.toHeaderPair], for building
 * the actual request header / profile CookieManager write at use time.
 */
class CookieEntry(
    val name: String,
    /** Secret. Never log this; see class doc. */
    val value: String,
    /** Normalized: lowercase, no leading dot. */
    val domain: String,
    val path: String = "/",
    val secure: Boolean = true,
    val httpOnly: Boolean = false,
    /** Epoch millis; null = session cookie (no expiry stated). */
    val expiresAtMs: Long? = null,
) {
    fun isExpiredAt(nowMs: Long): Boolean =
        expiresAtMs != null && expiresAtMs <= nowMs

    /** `name=value` for a Cookie request header. Sensitive: do not log. */
    fun toHeaderPair(): String = "$name=$value"

    val redactedLabel: String
        get() = "$name@$domain$path" +
            (if (secure) " Secure" else "") +
            (if (httpOnly) " HttpOnly" else "") +
            (if (expiresAtMs == null) " session"
            else " expires ${isoUtc(expiresAtMs)}")

    override fun toString(): String = "CookieEntry($redactedLabel, value: <redacted>)"
}

class CookieRejection(
    val name: String? = null,
    val domain: String? = null,
    val reason: String,
) {
    override fun toString(): String = "rejected ${name ?: "?"}@${domain ?: "?"}: $reason"
}

class CookieImportResult(
    val accepted: List<CookieEntry>,
    val rejected: List<CookieRejection>,
    /** Well-formed, correctly-domained, but already expired. Not usable. */
    val expired: List<CookieEntry>,
    val duplicatesRemoved: Int,
) {
    val hasUsable: Boolean get() = accepted.isNotEmpty()

    /** Names/domains only — safe to show in UI and logs. */
    fun summary(): String {
        val lines = mutableListOf(
            "accepted ${accepted.size}, rejected ${rejected.size}, " +
                "expired ${expired.size}, duplicates removed $duplicatesRemoved",
        )
        accepted.forEach { lines += "  ok ${it.redactedLabel}" }
        expired.forEach { lines += "  expired ${it.redactedLabel}" }
        rejected.forEach { lines += "  $it" }
        return lines.joinToString("\n")
    }
}

/** Cookie paste formats the import route understands (import_page.dart). */
enum class CookieFormat(val label: String) {
    AUTO("自动识别"),
    JSON("JSON"),
    NETSCAPE("Netscape"),
    HEADER("Header"),
}

/**
 * Best-effort format sniffing for pasted cookies. Pure and testable:
 * JSON array/object, Netscape tab-separated lines, otherwise a
 * `name=value; name2=value2` Cookie header. Port of detectCookieFormat.
 */
fun detectCookieFormat(raw: String): CookieFormat {
    val text = raw.trim()
    if (text.isEmpty()) return CookieFormat.AUTO
    if (text.startsWith("[") || text.startsWith("{")) {
        try {
            JsonMini.parse(text)
            return CookieFormat.JSON
        } catch (_: JsonMini.ParseException) {
            // Fall through to the other shapes.
        }
    }
    for (line in text.split("\n")) {
        val trimmed = line.trim()
        // '#HttpOnly_' prefixed lines are Netscape data rows, not comments.
        if (trimmed.isEmpty() ||
            (trimmed.startsWith("#") && !trimmed.startsWith("#HttpOnly_"))
        ) continue
        if (trimmed.split("\t").size >= 7) return CookieFormat.NETSCAPE
        break
    }
    if (text.contains("=")) return CookieFormat.HEADER
    return CookieFormat.AUTO
}

object CookieImport {
    private val NAME_RE = Regex("^[!#\$%&'*+\\-.^_`|~0-9A-Za-z]+$")

    /**
     * `cloudflare.com` or any subdomain of it (incl. dash.cloudflare.com).
     * Rejects lookalikes: evilcloudflare.com, cloudflare.com.evil.com.
     */
    fun isAllowedDomain(rawDomain: String): Boolean {
        val d = normalizeDomain(rawDomain)
        return d == "cloudflare.com" || d.endsWith(".cloudflare.com")
    }

    fun normalizeDomain(raw: String): String {
        var d = raw.trim().lowercase()
        if (d.startsWith(".")) d = d.substring(1)
        if (d.endsWith(".")) d = d.substring(0, d.length - 1)
        return d
    }

    // --- Format 1: JSON -----------------------------------------------------
    /**
     * Array of `{name, value, domain, path, secure, httpOnly,
     * expirationDate}` (browser-export shape), or `{"cookies": [...]}`.
     * `expirationDate` is epoch seconds (milliseconds tolerated).
     */
    fun parseJson(source: String, nowMs: Long = System.currentTimeMillis()): CookieImportResult {
        val decoded: Any?
        try {
            decoded = JsonMini.parse(source)
        } catch (e: JsonMini.ParseException) {
            return singleReject("invalid JSON: ${e.message}")
        }
        val items: List<*> = when {
            decoded is List<*> -> decoded
            decoded is Map<*, *> && decoded["cookies"] is List<*> ->
                decoded["cookies"] as List<*>
            else -> return singleReject("JSON must be an array of cookie objects")
        }
        val collector = Collector(nowMs)
        for (item in items) {
            if (item !is Map<*, *>) {
                collector.reject(null, null, "entry is not an object")
                continue
            }
            collector.add(
                name = item["name"]?.dartToString(),
                value = item["value"]?.dartToString(),
                domain = item["domain"]?.dartToString(),
                path = item["path"]?.dartToString() ?: "/",
                secure = item["secure"] == true,
                httpOnly = item["httpOnly"] == true || item["httponly"] == true,
                expiresAtMs = parseExpiry(item["expirationDate"] ?: item["expires"]),
            )
        }
        return collector.finish()
    }

    // --- Format 2: Netscape cookies.txt ------------------------------------
    /**
     * Tab-separated: domain, includeSubdomains, path, secure, expiry,
     * name, value. `#HttpOnly_` prefix and `#` comments handled.
     * Expiry `0` = session cookie.
     */
    fun parseNetscape(source: String, nowMs: Long = System.currentTimeMillis()): CookieImportResult {
        val collector = Collector(nowMs)
        for (rawLine in source.split(Regex("\r\n|\r|\n"))) {
            var line = rawLine.trimEnd()
            if (line.trim().isEmpty()) continue
            var httpOnly = false
            if (line.startsWith("#HttpOnly_")) {
                httpOnly = true
                line = line.substring("#HttpOnly_".length)
            } else if (line.startsWith("#")) {
                continue // comment
            }
            val parts = line.split("\t")
            if (parts.size < 7) {
                collector.reject(
                    null, null,
                    "netscape line has ${parts.size} fields, expected 7",
                )
                continue
            }
            val expirySecs = parts[4].trim().toLongOrNull()
            collector.add(
                name = parts[5].trim(),
                // Value may itself contain '='; tabs beyond field 7 rejoined.
                value = parts.subList(6, parts.size).joinToString("\t").trim(),
                domain = parts[0].trim(),
                path = parts[2].trim().ifEmpty { "/" },
                secure = parts[3].trim().uppercase() == "TRUE",
                httpOnly = httpOnly,
                expiresAtMs = if (expirySecs == null || expirySecs == 0L) null
                else expirySecs * 1000,
            )
        }
        return collector.finish()
    }

    // --- Format 3: Header string --------------------------------------------
    /**
     * `name=value; name2=value2` as copied from a Cookie request header.
     * A header carries no domain/path/flags, so the caller states which
     * domain these cookies belong to (default dash.cloudflare.com); it is
     * validated against the same binding rule. Set-Cookie attributes pasted
     * by mistake (Path, Expires, ...) are skipped, not imported as cookies.
     */
    fun parseHeader(
        source: String,
        domain: String = "dash.cloudflare.com",
        path: String = "/",
        secure: Boolean = true,
        httpOnly: Boolean = false,
        nowMs: Long = System.currentTimeMillis(),
    ): CookieImportResult {
        val collector = Collector(nowMs)
        val attributes = setOf(
            "path", "domain", "expires", "max-age",
            "secure", "httponly", "samesite", "partitioned",
        )
        var text = source.trim()
        if (text.lowercase().startsWith("cookie:")) {
            text = text.substring("cookie:".length).trim()
        }
        for (pair in text.split(";")) {
            val trimmed = pair.trim()
            if (trimmed.isEmpty()) continue
            val eq = trimmed.indexOf('=')
            if (eq <= 0) {
                collector.reject(trimmed, domain, "header pair has no \"=\"")
                continue
            }
            val name = trimmed.substring(0, eq).trim()
            if (name.lowercase() in attributes) continue
            collector.add(
                name = name,
                value = trimmed.substring(eq + 1).trim(),
                domain = domain,
                path = path,
                secure = secure,
                httpOnly = httpOnly,
                expiresAtMs = null,
            )
        }
        return collector.finish()
    }

    private fun parseExpiry(raw: Any?): Long? = when (raw) {
        null -> null
        is Double -> {
            if (raw == 0.0) null
            // Seconds vs milliseconds heuristic (source threshold).
            else if (raw > 100_000_000_000.0) raw.toLong()
            else (raw * 1000).toLong()
        }
        is String -> {
            val asNum = raw.toDoubleOrNull()
            if (asNum != null) parseExpiry(asNum)
            else try {
                Instant.parse(raw).toEpochMilli()
            } catch (_: Exception) {
                // Dart DateTime.tryParse also accepts offsets without colon
                // etc.; java.time OffsetDateTime covers the common shapes.
                try {
                    java.time.OffsetDateTime.parse(raw).toInstant().toEpochMilli()
                } catch (_: Exception) {
                    null
                }
            }
        }
        else -> null
    }

    /** Dart `Object.toString()` parity for JSON scalars (1.0 -> "1.0"). */
    private fun Any.dartToString(): String = when (this) {
        is Double -> if (this == Math.floor(this) && !isInfinite()) {
            // Dart prints integral doubles as e.g. "1.0".
            "${toLong()}.0"
        } else toString()
        else -> toString()
    }

    private fun singleReject(reason: String) = CookieImportResult(
        accepted = emptyList(),
        rejected = listOf(CookieRejection(reason = reason)),
        expired = emptyList(),
        duplicatesRemoved = 0,
    )

    private class Collector(private val nowMs: Long) {
        private val candidates = mutableListOf<CookieEntry>()
        private val rejected = mutableListOf<CookieRejection>()
        private val expired = mutableListOf<CookieEntry>()

        fun reject(name: String?, domain: String?, reason: String) {
            rejected += CookieRejection(
                name = name,
                domain = domain?.let { normalizeDomain(it) },
                reason = reason,
            )
        }

        fun add(
            name: String?,
            value: String?,
            domain: String?,
            path: String,
            secure: Boolean,
            httpOnly: Boolean,
            expiresAtMs: Long?,
        ) {
            val cleanName = name?.trim() ?: ""
            if (cleanName.isEmpty() || !NAME_RE.matches(cleanName)) {
                reject(name, domain, "invalid cookie name")
                return
            }
            if (value.isNullOrEmpty()) {
                reject(cleanName, domain, "empty cookie value")
                return
            }
            if (value.contains(';') || value.contains('\r') ||
                value.contains('\n') || value.contains(' ')
            ) {
                reject(cleanName, domain, "cookie value contains illegal characters")
                return
            }
            if (domain.isNullOrBlank()) {
                reject(cleanName, domain, "missing domain")
                return
            }
            val cleanDomain = normalizeDomain(domain)
            if (!isAllowedDomain(cleanDomain)) {
                reject(
                    cleanName, cleanDomain,
                    "domain not bound to cloudflare.com/dash.cloudflare.com",
                )
                return
            }
            if (path.contains(';') || path.contains('\r') ||
                path.contains('\n') || path.contains(' ')
            ) {
                reject(cleanName, cleanDomain, "cookie path contains illegal characters")
                return
            }
            val cleanPath = if (path.startsWith("/")) path else "/$path"
            val entry = CookieEntry(
                name = cleanName,
                value = value,
                domain = cleanDomain,
                path = cleanPath,
                secure = secure,
                httpOnly = httpOnly,
                expiresAtMs = expiresAtMs,
            )
            if (entry.isExpiredAt(nowMs)) {
                expired += entry
                return
            }
            candidates += entry
        }

        fun finish(): CookieImportResult {
            // Dedupe by name+domain+path; last occurrence wins.
            val byKey = LinkedHashMap<String, CookieEntry>()
            var dupes = 0
            for (c in candidates) {
                val key = "${c.name}|${c.domain}|${c.path}"
                if (byKey.containsKey(key)) dupes++
                byKey[key] = c
            }
            return CookieImportResult(
                accepted = byKey.values.toList(),
                rejected = rejected.toList(),
                expired = expired.toList(),
                duplicatesRemoved = dupes,
            )
        }
    }
}

/** Dart DateTime.toUtc().toIso8601String() shape: millis + Z. */
internal fun isoUtc(epochMs: Long): String =
    java.time.format.DateTimeFormatter
        .ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'")
        .withZone(java.time.ZoneOffset.UTC)
        .format(Instant.ofEpochMilli(epochMs))
