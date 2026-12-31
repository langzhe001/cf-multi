import 'dart:convert';

/// Account model + store logic. Pure Dart: persistence goes through the
/// injected [KvStore] interface, so the encrypted platform-channel
/// implementation lives in channel_store.dart and tests use [InMemoryKvStore].
///
/// The model deliberately holds NO secrets: no cookie values, no API token,
/// no password. It only records which credential kind the user imported
/// ([CredentialKind]); the secret itself lives in encrypted storage handled
/// outside this metadata model.

enum LoginState { unknown, loggedOut, loginPending, loggedIn, expired, error }

enum CredentialKind { none, cookie, apiToken }

enum AccountSort { manual, labelAsc, labelDesc, updatedDesc, createdAsc }

/// Allowed login-state transitions. Anything not listed is illegal and
/// [AccountStore.transitionLogin] throws instead of silently pretending.
///
/// Honesty rules baked in:
/// - `loggedIn` is only reachable from `loginPending`, and only with
///   `verified: true` (a real check happened, e.g. dashboard whoami).
///   Importing a cookie/token never by itself means "logged in".
/// - A persisted `loggedIn`/`loginPending` is downgraded to `unknown` on
///   load (see [Account.fromJson]): a session may have died while the app
///   was closed, so we re-verify rather than claim a live login.
const Map<LoginState, Set<LoginState>> allowedLoginTransitions = {
  LoginState.unknown: {
    LoginState.loginPending,
    LoginState.loggedOut,
    LoginState.error,
  },
  LoginState.loggedOut: {LoginState.loginPending, LoginState.error},
  LoginState.loginPending: {
    LoginState.loggedIn,
    LoginState.loggedOut,
    LoginState.expired,
    LoginState.error,
  },
  LoginState.loggedIn: {
    LoginState.expired,
    LoginState.loggedOut,
    LoginState.error,
    LoginState.loginPending, // re-verification
  },
  LoginState.expired: {
    LoginState.loginPending,
    LoginState.loggedOut,
    LoginState.error,
  },
  LoginState.error: {
    LoginState.loginPending,
    LoginState.loggedOut,
    LoginState.unknown,
  },
};

class Account {
  const Account({
    required this.id,
    required this.label,
    this.email,
    this.cloudflareAccountId,
    this.tags = const [],
    this.credentialKind = CredentialKind.none,
    this.colorValue,
    this.loginState = LoginState.unknown,
    this.sortOrder = 0,
    required this.createdAt,
    required this.updatedAt,
    this.lastVerifiedAt,
  });

  final String id;
  final String label;

  /// User-supplied metadata only; never a credential.
  final String? email;
  final String? cloudflareAccountId;
  final List<String> tags;
  final CredentialKind credentialKind;

  /// User-picked avatar color (ARGB int); null = derive from id in UI.
  final int? colorValue;
  final LoginState loginState;
  final int sortOrder;
  final DateTime createdAt;
  final DateTime updatedAt;
  final DateTime? lastVerifiedAt;

  Account copyWith({
    String? label,
    String? email,
    String? cloudflareAccountId,
    List<String>? tags,
    CredentialKind? credentialKind,
    int? colorValue,
    LoginState? loginState,
    int? sortOrder,
    DateTime? updatedAt,
    DateTime? lastVerifiedAt,
  }) {
    return Account(
      id: id,
      label: label ?? this.label,
      email: email ?? this.email,
      cloudflareAccountId: cloudflareAccountId ?? this.cloudflareAccountId,
      tags: tags ?? this.tags,
      credentialKind: credentialKind ?? this.credentialKind,
      colorValue: colorValue ?? this.colorValue,
      loginState: loginState ?? this.loginState,
      sortOrder: sortOrder ?? this.sortOrder,
      createdAt: createdAt,
      updatedAt: updatedAt ?? this.updatedAt,
      lastVerifiedAt: lastVerifiedAt ?? this.lastVerifiedAt,
    );
  }

  /// Metadata only. No secret fields exist on this model, so none can leak
  /// into an export or a log line through here.
  Map<String, Object?> toJson() => {
    'id': id,
    'label': label,
    'email': email,
    'cloudflareAccountId': cloudflareAccountId,
    'tags': tags,
    'credentialKind': credentialKind.name,
    'colorValue': colorValue,
    'loginState': loginState.name,
    'sortOrder': sortOrder,
    'createdAt': createdAt.toUtc().toIso8601String(),
    'updatedAt': updatedAt.toUtc().toIso8601String(),
    'lastVerifiedAt': lastVerifiedAt?.toUtc().toIso8601String(),
  };

  factory Account.fromJson(Map<String, Object?> json) {
    final id = json['id'];
    final label = json['label'];
    if (id is! String || id.isEmpty || label is! String || label.isEmpty) {
      throw const FormatException('account requires non-empty id and label');
    }
    var state =
        LoginState.values.asNameMap()[json['loginState']] ?? LoginState.unknown;
    // Honest restore: never resurrect a claimed live/pending login.
    if (state == LoginState.loggedIn || state == LoginState.loginPending) {
      state = LoginState.unknown;
    }
    DateTime parseDate(Object? v, DateTime fallback) =>
        v is String ? (DateTime.tryParse(v) ?? fallback) : fallback;
    final epoch = DateTime.fromMillisecondsSinceEpoch(0, isUtc: true);
    return Account(
      id: id,
      label: label,
      email: json['email'] is String ? json['email'] as String : null,
      cloudflareAccountId: json['cloudflareAccountId'] is String
          ? json['cloudflareAccountId'] as String
          : null,
      tags: json['tags'] is List
          ? (json['tags'] as List).whereType<String>().toList()
          : const [],
      credentialKind:
          CredentialKind.values.asNameMap()[json['credentialKind']] ??
          CredentialKind.none,
      colorValue: json['colorValue'] is int ? json['colorValue'] as int : null,
      loginState: state,
      sortOrder: json['sortOrder'] is int ? json['sortOrder'] as int : 0,
      createdAt: parseDate(json['createdAt'], epoch),
      updatedAt: parseDate(json['updatedAt'], epoch),
      lastVerifiedAt: json['lastVerifiedAt'] is String
          ? DateTime.tryParse(json['lastVerifiedAt'] as String)
          : null,
    );
  }

  @override
  bool operator ==(Object other) => other is Account && other.id == id;
  @override
  int get hashCode => id.hashCode;
  @override
  String toString() =>
      'Account(id: $id, label: $label, loginState: ${loginState.name}, '
      'credentialKind: ${credentialKind.name})';
}

/// Injected persistence. Implementations that touch disk MUST encrypt
/// (channel_store.dart); this interface only moves opaque strings.
abstract interface class KvStore {
  Future<String?> read(String key);
  Future<void> write(String key, String value);
  Future<void> delete(String key);
}

/// Test/dev only. Never use for real credentials on device.
class InMemoryKvStore implements KvStore {
  final Map<String, String> _data = {};
  @override
  Future<String?> read(String key) async => _data[key];
  @override
  Future<void> write(String key, String value) async => _data[key] = value;
  @override
  Future<void> delete(String key) async => _data.remove(key);
}

class AccountStore {
  AccountStore({
    required KvStore kv,
    this.storageKey = 'accounts.v1',
    DateTime Function()? now,
    String Function()? idGenerator,
  }) : _kv = kv,
       _now = now ?? DateTime.now,
       _idGenerator = idGenerator;

  final KvStore _kv;
  final String storageKey;
  final DateTime Function() _now;
  final String Function()? _idGenerator;
  final List<Account> _accounts = [];
  int _idCounter = 0;

  /// Accounts in manual (user-arranged) order. Unmodifiable.
  List<Account> get accounts => List.unmodifiable(sorted(AccountSort.manual));

  Account? getById(String id) {
    for (final a in _accounts) {
      if (a.id == id) return a;
    }
    return null;
  }

  String _nextId() {
    final gen = _idGenerator;
    if (gen != null) return gen();
    _idCounter++;
    return 'acct-${_now().microsecondsSinceEpoch}-$_idCounter';
  }

  Account add({
    required String label,
    String? email,
    String? cloudflareAccountId,
    List<String> tags = const [],
    CredentialKind credentialKind = CredentialKind.none,
    int? colorValue,
  }) {
    final cleanLabel = label.trim();
    if (cleanLabel.isEmpty) {
      throw ArgumentError.value(label, 'label', 'label must not be empty');
    }
    final cleanEmail = email?.trim().toLowerCase();
    if (cleanEmail != null && cleanEmail.isNotEmpty) {
      final dupe = _accounts.any(
        (a) =>
            a.email?.toLowerCase() == cleanEmail &&
            a.cloudflareAccountId == cloudflareAccountId,
      );
      if (dupe) {
        throw ArgumentError(
          'an account with this email + Cloudflare account id exists',
        );
      }
    }
    final id = _nextId();
    if (getById(id) != null) {
      throw StateError('id generator produced duplicate id: $id');
    }
    final now = _now();
    final account = Account(
      id: id,
      label: cleanLabel,
      email: (cleanEmail == null || cleanEmail.isEmpty) ? null : cleanEmail,
      cloudflareAccountId: cloudflareAccountId?.trim(),
      tags: List.unmodifiable(
        tags.map((t) => t.trim()).where((t) => t.isNotEmpty),
      ),
      credentialKind: credentialKind,
      colorValue: colorValue,
      sortOrder: _accounts.length,
      createdAt: now,
      updatedAt: now,
    );
    _accounts.add(account);
    return account;
  }

  Account rename(String id, String newLabel) {
    final clean = newLabel.trim();
    if (clean.isEmpty) {
      throw ArgumentError.value(newLabel, 'newLabel', 'must not be empty');
    }
    return _replace(id, (a) => a.copyWith(label: clean, updatedAt: _now()));
  }

  bool delete(String id) {
    final before = _accounts.length;
    _accounts.removeWhere((a) => a.id == id);
    if (_accounts.length == before) return false;
    _renumber();
    return true;
  }

  /// Move [id] to [newIndex] in manual order (clamped). Renumbers sortOrder.
  void reorder(String id, int newIndex) {
    final ordered = sorted(AccountSort.manual).toList();
    final from = ordered.indexWhere((a) => a.id == id);
    if (from < 0) throw ArgumentError.value(id, 'id', 'unknown account');
    final item = ordered.removeAt(from);
    final to = newIndex.clamp(0, ordered.length);
    ordered.insert(to, item);
    _renumber(ordered);
  }

  /// Case-insensitive substring search over label/email/account id/tags.
  /// Empty query returns everything in manual order.
  List<Account> search(String query) {
    final q = query.trim().toLowerCase();
    final all = sorted(AccountSort.manual);
    if (q.isEmpty) return all;
    return all
        .where(
          (a) =>
              a.label.toLowerCase().contains(q) ||
              (a.email?.toLowerCase().contains(q) ?? false) ||
              (a.cloudflareAccountId?.toLowerCase().contains(q) ?? false) ||
              a.tags.any((t) => t.toLowerCase().contains(q)),
        )
        .toList();
  }

  /// Non-mutating sorted view.
  List<Account> sorted(AccountSort sort) {
    final list = List<Account>.of(_accounts);
    int byLabel(Account a, Account b) =>
        a.label.toLowerCase().compareTo(b.label.toLowerCase());
    switch (sort) {
      case AccountSort.manual:
        list.sort((a, b) => a.sortOrder.compareTo(b.sortOrder));
      case AccountSort.labelAsc:
        list.sort(byLabel);
      case AccountSort.labelDesc:
        list.sort((a, b) => byLabel(b, a));
      case AccountSort.updatedDesc:
        list.sort((a, b) => b.updatedAt.compareTo(a.updatedAt));
      case AccountSort.createdAsc:
        list.sort((a, b) => a.createdAt.compareTo(b.createdAt));
    }
    return List.unmodifiable(list);
  }

  /// The only way login state changes. Throws [StateError] on an illegal
  /// transition, and on claiming `loggedIn` without [verified].
  Account transitionLogin(
    String id,
    LoginState target, {
    bool verified = false,
  }) {
    final current = getById(id);
    if (current == null) throw ArgumentError.value(id, 'id', 'unknown account');
    if (target == LoginState.loggedIn && !verified) {
      throw StateError('refusing to claim loggedIn without a verified check');
    }
    final allowed = allowedLoginTransitions[current.loginState] ?? const {};
    if (!allowed.contains(target)) {
      throw StateError(
        'illegal login transition ${current.loginState.name} -> ${target.name}',
      );
    }
    return _replace(
      id,
      (a) => a.copyWith(
        loginState: target,
        updatedAt: _now(),
        lastVerifiedAt: target == LoginState.loggedIn
            ? _now()
            : a.lastVerifiedAt,
      ),
    );
  }

  Account _replace(String id, Account Function(Account) update) {
    final i = _accounts.indexWhere((a) => a.id == id);
    if (i < 0) throw ArgumentError.value(id, 'id', 'unknown account');
    final updated = update(_accounts[i]);
    _accounts[i] = updated;
    return updated;
  }

  /// Renumber sortOrder 0..n-1. [ordered] is the desired manual order;
  /// defaults to current manual order. Callers that just changed the order
  /// (reorder) MUST pass it explicitly, otherwise re-sorting by the stale
  /// sortOrder values would undo their change.
  void _renumber([List<Account>? ordered]) {
    final list = ordered ?? sorted(AccountSort.manual);
    _accounts
      ..clear()
      ..addAll([
        for (var i = 0; i < list.length; i++) list[i].copyWith(sortOrder: i),
      ]);
  }

  /// Replace contents wholesale (used by metadata import). Validates
  /// duplicate ids before mutating.
  void replaceAll(List<Account> accounts) {
    final ids = <String>{};
    for (final a in accounts) {
      if (!ids.add(a.id)) {
        throw ArgumentError('duplicate account id in import: ${a.id}');
      }
    }
    _accounts
      ..clear()
      ..addAll(accounts);
    // Pass the new order explicitly: _renumber() without it re-sorts by
    // stale sortOrder and silently undoes the caller's reorder
    // (path test CI runs 11-15: move/drag never swapped).
    _renumber(List<Account>.of(accounts));
  }

  Future<void> save() async {
    final payload = jsonEncode({
      'version': 1,
      'accounts': sorted(AccountSort.manual).map((a) => a.toJson()).toList(),
    });
    await _kv.write(storageKey, payload);
  }

  /// Loads from the injected KV. Absent key = empty store. Corrupt payload
  /// throws [FormatException] rather than silently wiping accounts.
  Future<void> load() async {
    final raw = await _kv.read(storageKey);
    if (raw == null) {
      _accounts.clear();
      return;
    }
    final decoded = jsonDecode(raw);
    if (decoded is! Map || decoded['accounts'] is! List) {
      throw const FormatException('stored accounts payload is malformed');
    }
    final parsed = <Account>[];
    for (final entry in decoded['accounts'] as List) {
      if (entry is! Map) {
        throw const FormatException('stored account entry is malformed');
      }
      parsed.add(Account.fromJson(entry.cast<String, Object?>()));
    }
    replaceAll(parsed);
  }
}
