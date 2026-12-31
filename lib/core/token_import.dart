import 'dart:convert';

/// Cloudflare API-token import: shape validation, verify-request building,
/// and pure parsing of verify / accounts / zones responses.
///
/// Honesty + secrecy rules:
/// - Shape validation proves NOTHING about validity; only the verify call
///   does, and even a verified token is an API credential, NOT a dashboard
///   login. Nothing here may be presented as "logged in to dashboard".
/// - The token is never stored by this file (no persistence, no toJson),
///   never appears in `toString()`/errors, and lives only in memory inside
///   [TokenImportSession] until [TokenImportSession.clear] is called.
///   Persisting it, if the app chooses to, must go through encrypted
///   storage (channel_store.dart) outside this module.
/// - HTTP is injected ([TokenHttpGet]); this file does no IO itself.

class TokenShapeResult {
  const TokenShapeResult({
    required this.valid,
    required this.reasons,
    required this.length,
  });
  final bool valid;
  final List<String> reasons;

  /// Length only — never a preview of the token itself.
  final int length;
  @override
  String toString() =>
      'TokenShapeResult(valid: $valid, length: $length, reasons: $reasons)';
}

/// Shape-only check: trimmed, no whitespace, URL-safe token charset,
/// plausible length. Deliberately permissive about exact length/prefix so
/// future Cloudflare token formats are not rejected by a stale constant;
/// the verify endpoint is the real authority.
TokenShapeResult validateApiTokenShape(String raw) {
  final token = raw.trim();
  final reasons = <String>[];
  if (token.isEmpty) reasons.add('token is empty');
  if (token != raw) reasons.add('token had surrounding whitespace (trimmed)');
  if (RegExp(r'\s').hasMatch(token)) {
    reasons.add('token contains whitespace');
  }
  if (token.isNotEmpty && !RegExp(r'^[A-Za-z0-9_\-]+$').hasMatch(token)) {
    reasons.add('token contains characters outside [A-Za-z0-9_-]');
  }
  if (token.length < 20) reasons.add('token is shorter than 20 characters');
  if (token.length > 256) reasons.add('token is longer than 256 characters');
  final hardFail = reasons.any((r) => !r.contains('trimmed'));
  return TokenShapeResult(
    valid: !hardFail,
    reasons: reasons,
    length: token.length,
  );
}

/// In-memory holder so callers don't pass the raw token around as a bare
/// string that might get logged. Not serializable by design.
class TokenImportSession {
  String? _token;

  void setToken(String raw) {
    final shape = validateApiTokenShape(raw);
    if (!shape.valid) {
      throw ArgumentError('invalid API token shape: ${shape.reasons}');
    }
    _token = raw.trim();
  }

  bool get hasToken => _token != null;

  /// Hand the token to exactly one request builder / storage call.
  String requireToken() {
    final t = _token;
    if (t == null) throw StateError('no API token in session');
    return t;
  }

  void clear() => _token = null;

  @override
  String toString() =>
      'TokenImportSession(hasToken: $hasToken, token: <redacted>)';
}

class ApiRequestSpec {
  const ApiRequestSpec({
    required this.method,
    required this.uri,
    required this.headers,
  });
  final String method;
  final Uri uri;

  /// Contains the Authorization header. Sensitive: do not log headers.
  final Map<String, String> headers;

  String get redactedDescription =>
      '$method $uri (Authorization: Bearer <redacted>)';
  @override
  String toString() => 'ApiRequestSpec($redactedDescription)';
}

const String _apiBase = 'https://api.cloudflare.com/client/v4';

Map<String, String> _authHeaders(String token) => {
  'Authorization': 'Bearer $token',
  'Accept': 'application/json',
};

String _checkedToken(String raw) {
  final shape = validateApiTokenShape(raw);
  if (!shape.valid) {
    throw ArgumentError('invalid API token shape: ${shape.reasons}');
  }
  return raw.trim();
}

/// GET /user/tokens/verify — the canonical token-validity check.
ApiRequestSpec buildTokenVerifyRequest(String token) => ApiRequestSpec(
  method: 'GET',
  uri: Uri.parse('$_apiBase/user/tokens/verify'),
  headers: _authHeaders(_checkedToken(token)),
);

ApiRequestSpec buildAccountsListRequest(
  String token, {
  int page = 1,
  int perPage = 50,
}) => ApiRequestSpec(
  method: 'GET',
  uri: Uri.parse('$_apiBase/accounts?page=$page&per_page=$perPage'),
  headers: _authHeaders(_checkedToken(token)),
);

ApiRequestSpec buildZonesListRequest(
  String token, {
  String? accountId,
  int page = 1,
  int perPage = 50,
}) => ApiRequestSpec(
  method: 'GET',
  uri: Uri.parse(
    '$_apiBase/zones?page=$page&per_page=$perPage'
    '${accountId == null ? '' : '&account.id=$accountId'}',
  ),
  headers: _authHeaders(_checkedToken(token)),
);

class TokenHttpResponse {
  const TokenHttpResponse({required this.statusCode, required this.body});
  final int statusCode;
  final String body;
}

/// Injected HTTP GET. The app supplies a real client; tests supply fakes.
typedef TokenHttpGet = Future<TokenHttpResponse> Function(
  ApiRequestSpec request,
);

class TokenVerification {
  const TokenVerification({
    required this.isActive,
    this.tokenId,
    this.status,
    this.errors = const [],
  });

  /// True only when Cloudflare says the token status is `active`.
  final bool isActive;
  final String? tokenId;
  final String? status;
  final List<String> errors;

  /// Constant, on purpose: an API token is never a dashboard login.
  bool get isDashboardLogin => false;

  @override
  String toString() =>
      'TokenVerification(isActive: $isActive, status: $status, '
      'tokenId: $tokenId, errors: $errors, isDashboardLogin: false)';
}

/// Pure parse of a verify response. Accepts the raw body string.
TokenVerification parseTokenVerifyResponse(int statusCode, String body) {
  Map<String, Object?> decoded;
  try {
    final raw = jsonDecode(body);
    if (raw is! Map) {
      return const TokenVerification(
        isActive: false,
        errors: ['verify response is not a JSON object'],
      );
    }
    decoded = raw.cast<String, Object?>();
  } on FormatException {
    return TokenVerification(
      isActive: false,
      errors: ['verify response is not valid JSON (HTTP $statusCode)'],
    );
  }
  final errors = _parseCfErrors(decoded);
  final result = decoded['result'];
  if (statusCode != 200 || decoded['success'] != true || result is! Map) {
    return TokenVerification(
      isActive: false,
      errors: errors.isEmpty
          ? ['token verify failed (HTTP $statusCode)']
          : errors,
    );
  }
  final r = result.cast<String, Object?>();
  final status = r['status']?.toString();
  return TokenVerification(
    isActive: status == 'active',
    tokenId: r['id']?.toString(),
    status: status,
    errors: errors,
  );
}

Future<TokenVerification> verifyApiToken({
  required String token,
  required TokenHttpGet get,
}) async {
  final response = await get(buildTokenVerifyRequest(token));
  return parseTokenVerifyResponse(response.statusCode, response.body);
}

List<String> _parseCfErrors(Map<String, Object?> decoded) {
  final raw = decoded['errors'];
  if (raw is! List) return const [];
  return [
    for (final e in raw)
      if (e is Map && e['message'] != null) e['message'].toString(),
  ];
}

class CfAccountRef {
  const CfAccountRef({required this.id, required this.name});
  final String id;
  final String name;
  @override
  String toString() => 'CfAccountRef(id: $id, name: $name)';
}

class CfZoneRef {
  const CfZoneRef({
    required this.id,
    required this.name,
    this.accountId,
    this.status,
  });
  final String id;
  final String name;
  final String? accountId;
  final String? status;
  @override
  String toString() =>
      'CfZoneRef(id: $id, name: $name, accountId: $accountId, status: $status)';
}

Map<String, Object?> _decodeEnvelope(Object? source, String what) {
  final Object? decoded = source is String ? jsonDecode(source) : source;
  if (decoded is! Map) {
    throw FormatException('$what response is not a JSON object');
  }
  final map = decoded.cast<String, Object?>();
  if (map['success'] == false) {
    final errors = _parseCfErrors(map);
    throw FormatException(
      '$what request failed: ${errors.isEmpty ? 'unknown error' : errors.join('; ')}',
    );
  }
  return map;
}

/// Pure parse of GET /accounts, for pre-filling the account form.
/// [source] may be the raw body string or an already-decoded JSON map.
List<CfAccountRef> parseAccountsList(Object? source) {
  final map = _decodeEnvelope(source, 'accounts list');
  final result = map['result'];
  if (result is! List) return const [];
  return [
    for (final e in result)
      if (e is Map && e['id'] != null)
        CfAccountRef(id: e['id'].toString(), name: e['name']?.toString() ?? ''),
  ];
}

/// Pure parse of GET /zones, for pre-filling zone hints.
List<CfZoneRef> parseZonesList(Object? source) {
  final map = _decodeEnvelope(source, 'zones list');
  final result = map['result'];
  if (result is! List) return const [];
  return [
    for (final e in result)
      if (e is Map && e['id'] != null)
        CfZoneRef(
          id: e['id'].toString(),
          name: e['name']?.toString() ?? '',
          accountId: e['account'] is Map
              ? (e['account'] as Map)['id']?.toString()
              : null,
          status: e['status']?.toString(),
        ),
  ];
}

/// Suggested form prefill from parsed accounts/zones. Metadata only.
Map<String, String?> suggestPrefill(
  List<CfAccountRef> accounts,
  List<CfZoneRef> zones,
) {
  final first = accounts.isEmpty ? null : accounts.first;
  return {
    'label': first?.name,
    'cloudflareAccountId': first?.id,
    'firstZone': zones.isEmpty ? null : zones.first.name,
  };
}
