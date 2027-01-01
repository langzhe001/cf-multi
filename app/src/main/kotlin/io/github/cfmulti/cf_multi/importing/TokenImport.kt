package io.github.cfmulti.cf_multi.importing

import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL

/**
 * Cloudflare API-token / Global API Key import: shape validation,
 * verify-request building, and pure parsing of verify / accounts / zones /
 * user responses. Port of Flutter v0.1.15 lib/core/token_import.dart plus
 * the Global Key route from docs/import-research.md §2 (metadata-only,
 * strong warning; the Flutter UI shipped the token route only).
 *
 * Honesty + secrecy rules:
 * - Shape validation proves NOTHING about validity; only the verify call
 *   does, and even a verified token/key is an API credential, NOT a
 *   dashboard login. [TokenVerification.isDashboardLogin] is always false
 *   and nothing here may be presented as "logged in to dashboard".
 * - The credential is never stored by this file (no persistence, no
 *   serialization), never appears in `toString()`/errors, and lives only
 *   in memory inside [TokenImportSession] until clear() is called.
 * - Outbound traffic: only GET https://api.cloudflare.com/client/v4/...
 *   (verify, /user, /accounts, /zones), enforced by
 *   [isAllowedCloudflareApiUri] before any credential header is attached,
 *   no redirects followed, 15s timeouts, 1 MiB response cap — exactly the
 *   Flutter NativeBridge.httpGet rules. No other host is ever contacted.
 */
class TokenShapeResult(
    val valid: Boolean,
    val reasons: List<String>,
    /** Length only — never a preview of the token itself. */
    val length: Int,
) {
    override fun toString(): String =
        "TokenShapeResult(valid: $valid, length: $length, reasons: $reasons)"
}

/**
 * Shape-only check: trimmed, no whitespace, URL-safe token charset,
 * plausible length. Deliberately permissive about exact length/prefix so
 * future Cloudflare token formats are not rejected by a stale constant;
 * the verify endpoint is the real authority.
 */
fun validateApiTokenShape(raw: String): TokenShapeResult {
    val token = raw.trim()
    val reasons = mutableListOf<String>()
    if (token.isEmpty()) reasons += "token is empty"
    if (token != raw) reasons += "token had surrounding whitespace (trimmed)"
    if (Regex("\\s").containsMatchIn(token)) reasons += "token contains whitespace"
    if (token.isNotEmpty() && !Regex("^[A-Za-z0-9_\\-]+$").matches(token)) {
        reasons += "token contains characters outside [A-Za-z0-9_-]"
    }
    if (token.length < 20) reasons += "token is shorter than 20 characters"
    if (token.length > 256) reasons += "token is longer than 256 characters"
    val hardFail = reasons.any { !it.contains("trimmed") }
    return TokenShapeResult(valid = !hardFail, reasons = reasons, length = token.length)
}

/**
 * Global API Key shape: same permissive charset/length rules as the token
 * (legacy keys are 37 hex chars, newer ones carry a cfk_ prefix — neither
 * is hard-required; GET /user is the authority). Full-access, unscoped:
 * the UI must warn prominently and steer to a scoped token.
 */
fun validateGlobalKeyShape(raw: String): TokenShapeResult = validateApiTokenShape(raw)

/** Which API credential the prefill route is verifying. */
enum class ApiCredentialKind { API_TOKEN, GLOBAL_KEY }

/**
 * In-memory holder so callers don't pass the raw credential around as a
 * bare string that might get logged. Not serializable by design.
 */
class TokenImportSession {
    private var token: String? = null

    fun setToken(raw: String) {
        val shape = validateApiTokenShape(raw)
        if (!shape.valid) {
            throw IllegalArgumentException("invalid API token shape: ${shape.reasons}")
        }
        token = raw.trim()
    }

    val hasToken: Boolean get() = token != null

    /** Hand the credential to exactly one request builder / storage call. */
    fun requireToken(): String =
        token ?: throw IllegalStateException("no API token in session")

    fun clear() {
        token = null
    }

    override fun toString(): String =
        "TokenImportSession(hasToken: $hasToken, token: <redacted>)"
}

class ApiRequestSpec(
    val method: String,
    val uri: URI,
    /** Contains the credential header(s). Sensitive: do not log headers. */
    val headers: Map<String, String>,
) {
    val redactedDescription: String
        get() = "$method $uri (Authorization: Bearer <redacted>)"

    override fun toString(): String = "ApiRequestSpec($redactedDescription)"
}

private const val API_BASE = "https://api.cloudflare.com/client/v4"

private fun authHeaders(token: String): Map<String, String> = mapOf(
    "Authorization" to "Bearer $token",
    "Accept" to "application/json",
)

private fun globalKeyHeaders(email: String, key: String): Map<String, String> = mapOf(
    "X-Auth-Email" to email.trim(),
    "X-Auth-Key" to key.trim(),
    "Accept" to "application/json",
)

private fun checkedToken(raw: String): String {
    val shape = validateApiTokenShape(raw)
    if (!shape.valid) {
        throw IllegalArgumentException("invalid API token shape: ${shape.reasons}")
    }
    return raw.trim()
}

/** GET /user/tokens/verify — the canonical token-validity check. */
fun buildTokenVerifyRequest(token: String): ApiRequestSpec = ApiRequestSpec(
    method = "GET",
    uri = URI.create("$API_BASE/user/tokens/verify"),
    headers = authHeaders(checkedToken(token)),
)

fun buildAccountsListRequest(
    token: String,
    page: Int = 1,
    perPage: Int = 50,
): ApiRequestSpec = ApiRequestSpec(
    method = "GET",
    uri = URI.create("$API_BASE/accounts?page=$page&per_page=$perPage"),
    headers = authHeaders(checkedToken(token)),
)

fun buildZonesListRequest(
    token: String,
    accountId: String? = null,
    page: Int = 1,
    perPage: Int = 50,
): ApiRequestSpec = ApiRequestSpec(
    method = "GET",
    uri = URI.create(
        "$API_BASE/zones?page=$page&per_page=$perPage" +
            if (accountId == null) "" else "&account.id=$accountId",
    ),
    headers = authHeaders(checkedToken(token)),
)

/** GET /user with a bearer token (email prefill; native_bridge parity). */
fun buildUserRequest(token: String): ApiRequestSpec = ApiRequestSpec(
    method = "GET",
    uri = URI.create("$API_BASE/user"),
    headers = authHeaders(checkedToken(token)),
)

/**
 * Global API Key verification/prefill: GET /user with X-Auth-Email +
 * X-Auth-Key (docs/import-research.md §2.2). There is no tokens/verify
 * surface for a global key; a 200 success envelope is the proof.
 */
fun buildGlobalKeyUserRequest(email: String, key: String): ApiRequestSpec {
    require(email.trim().isNotEmpty()) { "global key requires the account email" }
    return ApiRequestSpec(
        method = "GET",
        uri = URI.create("$API_BASE/user"),
        headers = globalKeyHeaders(email, checkedToken(key)),
    )
}

fun buildGlobalKeyAccountsRequest(
    email: String,
    key: String,
    page: Int = 1,
    perPage: Int = 50,
): ApiRequestSpec {
    require(email.trim().isNotEmpty()) { "global key requires the account email" }
    return ApiRequestSpec(
        method = "GET",
        uri = URI.create("$API_BASE/accounts?page=$page&per_page=$perPage"),
        headers = globalKeyHeaders(email, checkedToken(key)),
    )
}

class TokenHttpResponse(val statusCode: Int, val body: String)

/** Injected HTTP GET. The app supplies a real client; tests supply fakes. */
fun interface TokenHttpGet {
    fun get(request: ApiRequestSpec): TokenHttpResponse
}

/**
 * The token-verify HTTP client may only ever talk to the Cloudflare API
 * over HTTPS. Anything else (http, lookalike hosts, the dashboard host,
 * explicit ports, userinfo) is refused before a request — and before the
 * credential header — is sent. Port of adapter.dart.
 */
fun isAllowedCloudflareApiUri(uri: URI): Boolean =
    uri.scheme == "https" &&
        uri.host == "api.cloudflare.com" &&
        uri.port == -1 &&
        uri.userInfo.isNullOrEmpty()

/**
 * Real [TokenHttpGet] over HttpURLConnection: GET-only, allowlist-checked
 * before headers attach, redirects never followed with the credential
 * header attached, 15s connect/read timeouts, 1 MiB body cap, nothing
 * logged. Blocking — call off the main thread.
 */
object CloudflareApiHttpClient : TokenHttpGet {
    override fun get(request: ApiRequestSpec): TokenHttpResponse {
        if (request.method != "GET" || !isAllowedCloudflareApiUri(request.uri)) {
            throw IllegalArgumentException(
                "refusing non-GET or non-api.cloudflare.com request: " +
                    request.redactedDescription,
            )
        }
        val conn = URL(request.uri.toString()).openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "GET"
            conn.connectTimeout = 15_000
            conn.readTimeout = 15_000
            conn.instanceFollowRedirects = false
            request.headers.forEach { (k, v) -> conn.setRequestProperty(k, v) }
            val status = conn.responseCode
            val stream = if (status in 200..299) conn.inputStream else conn.errorStream
            val body = if (stream == null) "" else stream.use { input ->
                val buf = ByteArray(8192)
                val out = java.io.ByteArrayOutputStream()
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    if (out.size() > 1024 * 1024) {
                        throw IOException("Cloudflare API response too large")
                    }
                }
                String(out.toByteArray(), Charsets.UTF_8)
            }
            return TokenHttpResponse(status, body)
        } finally {
            conn.disconnect()
        }
    }
}

class TokenVerification(
    /** True only when Cloudflare says the token status is `active`. */
    val isActive: Boolean,
    val tokenId: String? = null,
    val status: String? = null,
    val errors: List<String> = emptyList(),
) {
    /** Constant, on purpose: an API credential is never a dashboard login. */
    val isDashboardLogin: Boolean get() = false

    override fun toString(): String =
        "TokenVerification(isActive: $isActive, status: $status, " +
            "tokenId: $tokenId, errors: $errors, isDashboardLogin: false)"
}

/** Pure parse of a verify response. Accepts the raw body string. */
fun parseTokenVerifyResponse(statusCode: Int, body: String): TokenVerification {
    val decoded: Map<*, *>
    try {
        val raw = JsonMini.parse(body)
        if (raw !is Map<*, *>) {
            return TokenVerification(
                isActive = false,
                errors = listOf("verify response is not a JSON object"),
            )
        }
        decoded = raw
    } catch (_: JsonMini.ParseException) {
        return TokenVerification(
            isActive = false,
            errors = listOf("verify response is not valid JSON (HTTP $statusCode)"),
        )
    }
    val errors = parseCfErrors(decoded)
    val result = decoded["result"]
    if (statusCode != 200 || decoded["success"] != true || result !is Map<*, *>) {
        return TokenVerification(
            isActive = false,
            errors = errors.ifEmpty { listOf("token verify failed (HTTP $statusCode)") },
        )
    }
    val status = result["status"]?.toString()
    return TokenVerification(
        isActive = status == "active",
        tokenId = result["id"]?.toString(),
        status = status,
        errors = errors,
    )
}

fun verifyApiToken(token: String, get: TokenHttpGet): TokenVerification {
    val response = get.get(buildTokenVerifyRequest(token))
    return parseTokenVerifyResponse(response.statusCode, response.body)
}

/**
 * Extract `result.email` from a `GET /client/v4/user` response body for
 * form prefill. Null on any non-success / malformed body (a scoped token
 * often cannot read /user; that degrades prefill, it is not a failure).
 * Port of adapter.dart parseCfUserEmail.
 */
fun parseCfUserEmail(statusCode: Int, body: String): String? {
    if (statusCode != 200) return null
    val decoded = try {
        JsonMini.parse(body)
    } catch (_: JsonMini.ParseException) {
        return null
    }
    if (decoded !is Map<*, *> || decoded["success"] != true) return null
    val result = decoded["result"] as? Map<*, *> ?: return null
    val email = result["email"] as? String ?: return null
    return email.trim().ifEmpty { null }
}

private fun parseCfErrors(decoded: Map<*, *>): List<String> {
    val raw = decoded["errors"] as? List<*> ?: return emptyList()
    return raw.mapNotNull { e ->
        if (e is Map<*, *> && e["message"] != null) e["message"].toString() else null
    }
}

class CfAccountRef(val id: String, val name: String) {
    override fun toString(): String = "CfAccountRef(id: $id, name: $name)"
}

class CfZoneRef(
    val id: String,
    val name: String,
    val accountId: String? = null,
    val status: String? = null,
) {
    override fun toString(): String =
        "CfZoneRef(id: $id, name: $name, accountId: $accountId, status: $status)"
}

private fun decodeEnvelope(source: Any?, what: String): Map<*, *> {
    val decoded = if (source is String) JsonMini.parse(source) else source
    if (decoded !is Map<*, *>) {
        throw IllegalArgumentException("$what response is not a JSON object")
    }
    if (decoded["success"] == false) {
        val errors = parseCfErrors(decoded)
        throw IllegalArgumentException(
            "$what request failed: " +
                errors.ifEmpty { listOf("unknown error") }.joinToString("; "),
        )
    }
    return decoded
}

/** Pure parse of GET /accounts, for pre-filling the account form. */
fun parseAccountsList(source: Any?): List<CfAccountRef> {
    val map = decodeEnvelope(source, "accounts list")
    val result = map["result"] as? List<*> ?: return emptyList()
    return result.mapNotNull { e ->
        if (e is Map<*, *> && e["id"] != null) {
            CfAccountRef(id = e["id"].toString(), name = e["name"]?.toString() ?: "")
        } else null
    }
}

/** Pure parse of GET /zones, for pre-filling zone hints. */
fun parseZonesList(source: Any?): List<CfZoneRef> {
    val map = decodeEnvelope(source, "zones list")
    val result = map["result"] as? List<*> ?: return emptyList()
    return result.mapNotNull { e ->
        if (e is Map<*, *> && e["id"] != null) {
            CfZoneRef(
                id = e["id"].toString(),
                name = e["name"]?.toString() ?: "",
                accountId = (e["account"] as? Map<*, *>)?.get("id")?.toString(),
                status = e["status"]?.toString(),
            )
        } else null
    }
}

/** Suggested form prefill from parsed accounts/zones. Metadata only. */
fun suggestPrefill(
    accounts: List<CfAccountRef>,
    zones: List<CfZoneRef>,
): Map<String, String?> {
    val first = accounts.firstOrNull()
    return mapOf(
        "label" to first?.name,
        "cloudflareAccountId" to first?.id,
        "firstZone" to zones.firstOrNull()?.name,
    )
}
