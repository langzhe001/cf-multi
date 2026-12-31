import 'dart:convert';

/// Cookie import parsers: JSON array, Netscape cookies.txt, Header string.
///
/// Domain binding is strict: only `cloudflare.com` and its subdomains
/// (which includes `dash.cloudflare.com`) are accepted. Everything else is
/// rejected with a reason. Expired cookies are reported separately and are
/// never in [CookieImportResult.accepted].
///
/// Redaction rule: summaries, rejections and `toString()` carry cookie
/// NAMES and DOMAINS only. Values never appear in logs or summaries; the
/// only value-bearing accessor is [CookieEntry.toHeaderPair], for building
/// the actual request header at use time.

class CookieEntry {
  const CookieEntry({
    required this.name,
    required this.value,
    required this.domain,
    this.path = '/',
    this.secure = true,
    this.httpOnly = false,
    this.expiresAt,
  });

  final String name;

  /// Secret. Never log this; see class doc.
  final String value;

  /// Normalized: lowercase, no leading dot.
  final String domain;
  final String path;
  final bool secure;
  final bool httpOnly;

  /// Null = session cookie (no expiry stated by the source).
  final DateTime? expiresAt;

  bool isExpiredAt(DateTime now) =>
      expiresAt != null && !expiresAt!.isAfter(now);

  /// `name=value` for a Cookie request header. Sensitive: do not log.
  String toHeaderPair() => '$name=$value';

  String get redactedLabel =>
      '$name@$domain$path${secure ? ' Secure' : ''}'
      '${httpOnly ? ' HttpOnly' : ''}'
      '${expiresAt == null ? ' session' : ' expires ${expiresAt!.toUtc().toIso8601String()}'}';

  @override
  String toString() => 'CookieEntry($redactedLabel, value: <redacted>)';
}

class CookieRejection {
  const CookieRejection({this.name, this.domain, required this.reason});
  final String? name;
  final String? domain;
  final String reason;
  @override
  String toString() => 'rejected ${name ?? '?'}@${domain ?? '?'}: $reason';
}

class CookieImportResult {
  const CookieImportResult({
    required this.accepted,
    required this.rejected,
    required this.expired,
    required this.duplicatesRemoved,
  });

  final List<CookieEntry> accepted;
  final List<CookieRejection> rejected;

  /// Well-formed, correctly-domained, but already expired. Not usable.
  final List<CookieEntry> expired;
  final int duplicatesRemoved;

  bool get hasUsable => accepted.isNotEmpty;

  /// Names/domains only — safe to show in UI and logs.
  String summary() {
    final lines = <String>[
      'accepted ${accepted.length}, rejected ${rejected.length}, '
          'expired ${expired.length}, duplicates removed $duplicatesRemoved',
      for (final c in accepted) '  ok ${c.redactedLabel}',
      for (final c in expired) '  expired ${c.redactedLabel}',
      for (final r in rejected) '  $r',
    ];
    return lines.join('\n');
  }
}

abstract final class CookieImport {
  static final RegExp _nameRe = RegExp(r"^[!#$%&'*+\-.^_`|~0-9A-Za-z]+$");

  /// `cloudflare.com` or any subdomain of it (incl. dash.cloudflare.com).
  /// Rejects lookalikes: evilcloudflare.com, cloudflare.com.evil.com.
  static bool isAllowedDomain(String rawDomain) {
    final d = normalizeDomain(rawDomain);
    return d == 'cloudflare.com' || d.endsWith('.cloudflare.com');
  }

  static String normalizeDomain(String raw) {
    var d = raw.trim().toLowerCase();
    if (d.startsWith('.')) d = d.substring(1);
    if (d.endsWith('.')) d = d.substring(0, d.length - 1);
    return d;
  }

  // --- Format 1: JSON -----------------------------------------------------
  /// Array of `{name, value, domain, path, secure, httpOnly,
  /// expirationDate}` (browser-export shape), or `{"cookies": [...]}`.
  /// `expirationDate` is epoch seconds (milliseconds tolerated).
  static CookieImportResult parseJson(String source, {DateTime? now}) {
    final at = now ?? DateTime.now();
    Object? decoded;
    try {
      decoded = jsonDecode(source);
    } on FormatException catch (e) {
      return _singleReject('invalid JSON: ${e.message}');
    }
    final List<Object?> items;
    if (decoded is List) {
      items = decoded;
    } else if (decoded is Map && decoded['cookies'] is List) {
      items = decoded['cookies'] as List;
    } else {
      return _singleReject('JSON must be an array of cookie objects');
    }
    final collector = _Collector(at);
    for (final item in items) {
      if (item is! Map) {
        collector.reject(null, null, 'entry is not an object');
        continue;
      }
      final m = item.cast<String, Object?>();
      collector.add(
        name: m['name']?.toString(),
        value: m['value']?.toString(),
        domain: m['domain']?.toString(),
        path: m['path']?.toString() ?? '/',
        secure: m['secure'] == true,
        httpOnly: m['httpOnly'] == true || m['httponly'] == true,
        expiresAt: _parseExpiry(m['expirationDate'] ?? m['expires']),
      );
    }
    return collector.finish();
  }

  // --- Format 2: Netscape cookies.txt -------------------------------------
  /// Tab-separated: domain, includeSubdomains, path, secure, expiry,
  /// name, value. `#HttpOnly_` prefix and `#` comments handled.
  /// Expiry `0` = session cookie.
  static CookieImportResult parseNetscape(String source, {DateTime? now}) {
    final at = now ?? DateTime.now();
    final collector = _Collector(at);
    for (final rawLine in const LineSplitter().convert(source)) {
      var line = rawLine.trimRight();
      if (line.trim().isEmpty) continue;
      var httpOnly = false;
      if (line.startsWith('#HttpOnly_')) {
        httpOnly = true;
        line = line.substring('#HttpOnly_'.length);
      } else if (line.startsWith('#')) {
        continue; // comment
      }
      final parts = line.split('\t');
      if (parts.length < 7) {
        collector.reject(
          null,
          null,
          'netscape line has ${parts.length} fields, expected 7',
        );
        continue;
      }
      final expirySecs = int.tryParse(parts[4].trim());
      collector.add(
        name: parts[5].trim(),
        // Value may itself contain '='; tabs beyond field 7 are rejoined.
        value: parts.sublist(6).join('\t').trim(),
        domain: parts[0].trim(),
        path: parts[2].trim().isEmpty ? '/' : parts[2].trim(),
        secure: parts[3].trim().toUpperCase() == 'TRUE',
        httpOnly: httpOnly,
        expiresAt: (expirySecs == null || expirySecs == 0)
            ? null
            : DateTime.fromMillisecondsSinceEpoch(
                expirySecs * 1000,
                isUtc: true,
              ),
      );
    }
    return collector.finish();
  }

  // --- Format 3: Header string --------------------------------------------
  /// `name=value; name2=value2` as copied from a Cookie request header.
  /// A header carries no domain/path/flags, so the caller states which
  /// domain these cookies belong to (default dash.cloudflare.com); it is
  /// validated against the same binding rule. Set-Cookie attributes pasted
  /// by mistake (Path, Expires, ...) are skipped, not imported as cookies.
  static CookieImportResult parseHeader(
    String source, {
    String domain = 'dash.cloudflare.com',
    String path = '/',
    bool secure = true,
    bool httpOnly = false,
    DateTime? now,
  }) {
    final at = now ?? DateTime.now();
    final collector = _Collector(at);
    const attributes = {
      'path',
      'domain',
      'expires',
      'max-age',
      'secure',
      'httponly',
      'samesite',
      'partitioned',
    };
    var text = source.trim();
    if (text.toLowerCase().startsWith('cookie:')) {
      text = text.substring('cookie:'.length).trim();
    }
    for (final pair in text.split(';')) {
      final trimmed = pair.trim();
      if (trimmed.isEmpty) continue;
      final eq = trimmed.indexOf('=');
      if (eq <= 0) {
        collector.reject(trimmed, domain, 'header pair has no "="');
        continue;
      }
      final name = trimmed.substring(0, eq).trim();
      if (attributes.contains(name.toLowerCase())) continue;
      collector.add(
        name: name,
        value: trimmed.substring(eq + 1).trim(),
        domain: domain,
        path: path,
        secure: secure,
        httpOnly: httpOnly,
        expiresAt: null,
      );
    }
    return collector.finish();
  }

  static DateTime? _parseExpiry(Object? raw) {
    if (raw == null) return null;
    if (raw is num) {
      if (raw == 0) return null;
      // Seconds vs milliseconds heuristic.
      final ms = raw > 100000000000 ? raw.toInt() : (raw * 1000).toInt();
      return DateTime.fromMillisecondsSinceEpoch(ms, isUtc: true);
    }
    if (raw is String) {
      final asNum = num.tryParse(raw);
      if (asNum != null) return _parseExpiry(asNum);
      return DateTime.tryParse(raw);
    }
    return null;
  }

  static CookieImportResult _singleReject(String reason) => CookieImportResult(
    accepted: const [],
    rejected: [CookieRejection(reason: reason)],
    expired: const [],
    duplicatesRemoved: 0,
  );
}

class _Collector {
  _Collector(this.now);
  final DateTime now;
  final List<CookieEntry> _candidates = [];
  final List<CookieRejection> _rejected = [];
  final List<CookieEntry> _expired = [];

  void reject(String? name, String? domain, String reason) {
    _rejected.add(
      CookieRejection(
        name: name,
        domain: domain == null ? null : CookieImport.normalizeDomain(domain),
        reason: reason,
      ),
    );
  }

  void add({
    required String? name,
    required String? value,
    required String? domain,
    required String path,
    required bool secure,
    required bool httpOnly,
    required DateTime? expiresAt,
  }) {
    final cleanName = name?.trim() ?? '';
    if (cleanName.isEmpty || !CookieImport._nameRe.hasMatch(cleanName)) {
      reject(name, domain, 'invalid cookie name');
      return;
    }
    if (value == null || value.isEmpty) {
      reject(cleanName, domain, 'empty cookie value');
      return;
    }
    if (value.contains(';') ||
        value.contains('\r') ||
        value.contains('\n') ||
        value.contains(' ')) {
      reject(cleanName, domain, 'cookie value contains illegal characters');
      return;
    }
    if (domain == null || domain.trim().isEmpty) {
      reject(cleanName, domain, 'missing domain');
      return;
    }
    final cleanDomain = CookieImport.normalizeDomain(domain);
    if (!CookieImport.isAllowedDomain(cleanDomain)) {
      reject(
        cleanName,
        cleanDomain,
        'domain not bound to cloudflare.com/dash.cloudflare.com',
      );
      return;
    }
    if (path.contains(';') ||
        path.contains('\r') ||
        path.contains('\n') ||
        path.contains(' ')) {
      reject(cleanName, cleanDomain, 'cookie path contains illegal characters');
      return;
    }
    final cleanPath = path.startsWith('/') ? path : '/$path';
    final entry = CookieEntry(
      name: cleanName,
      value: value,
      domain: cleanDomain,
      path: cleanPath,
      secure: secure,
      httpOnly: httpOnly,
      expiresAt: expiresAt,
    );
    if (entry.isExpiredAt(now)) {
      _expired.add(entry);
      return;
    }
    _candidates.add(entry);
  }

  CookieImportResult finish() {
    // Dedupe by name+domain+path; the last occurrence wins (freshest paste).
    final byKey = <String, CookieEntry>{};
    var dupes = 0;
    for (final c in _candidates) {
      final key = '${c.name}|${c.domain}|${c.path}';
      if (byKey.containsKey(key)) dupes++;
      byKey[key] = c;
    }
    return CookieImportResult(
      accepted: List.unmodifiable(byKey.values),
      rejected: List.unmodifiable(_rejected),
      expired: List.unmodifiable(_expired),
      duplicatesRemoved: dupes,
    );
  }
}
