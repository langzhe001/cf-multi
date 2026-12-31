/// Flutter/native wiring for cf-multi: method channels, the persistent
/// UI stores backed by the core store, and the import handlers.
///
/// Channel contract (must match the native slices):
/// - `cf-multi/webview`: `importCookies` {accountId, cookies:
///   [{name,value,domain,path,secure,httpOnly,expiresAt}]},
///   `multiProfileSupported` {} -> bool, `deleteProfile` {accountId},
///   `clearAccountData` {accountId} (SPEC).
/// - `cf-multi/native`: crypto/file methods from
///   lib/core/crypto_contract.dart (encrypt/decrypt/readFile/writeFile/
///   deleteFile/cryptoAvailable) plus `encryptWithPassphrase`
///   {plaintext, passphrase} -> String envelope and
///   `decryptWithPassphrase` {ciphertext, passphrase} -> String plaintext.
///
/// Fail-closed rules: persistence is encrypted via [ChannelKvStore] only.
/// If native crypto is unavailable or a load fails, main.dart shows a
/// fatal error screen — there is NO silent in-memory fallback pretending
/// data was saved. Secrets (token, cookie values, passphrase) are never
/// logged and never written to disk by this file; the API token lives
/// only in a [TokenImportSession] for the duration of one verify call.
library;

import 'dart:convert';
import 'dart:io';

import 'package:flutter/services.dart';

import 'adapter.dart';
import 'core/account_store.dart' as core;
import 'core/channel_store.dart';
import 'core/cookie_import.dart';
import 'core/crypto_contract.dart';
import 'core/export_import.dart';
import 'core/token_import.dart';
import 'models.dart' as ui;
import 'pages/import_page.dart' show CookieFormat;
import 'store.dart' as ui_store;

/// Thin wrapper over the two method channels + the token-verify HTTP GET.
class NativeBridge {
  NativeBridge({
    MethodChannel webviewChannel = const MethodChannel('cf-multi/webview'),
    MethodChannel nativeChannel = const MethodChannel(
      CryptoContract.channelName,
    ),
  }) : _webviewChannel = webviewChannel,
       _nativeChannel = nativeChannel;

  final MethodChannel _webviewChannel;
  final MethodChannel _nativeChannel;

  /// Encrypted KV over `cf-multi/native`, for core [core.AccountStore],
  /// settings, and UI state. Throws (fail closed) when crypto is missing.
  late final ChannelKvStore kvStore = ChannelKvStore(
    invoke: (method, args) =>
        _nativeChannel.invokeMethod<Object?>(method, args),
  );

  /// True only when native positively reports MULTI_PROFILE support.
  /// Missing plugin / platform error / non-true answer all mean
  /// unsupported: callers must not open a shared-profile dashboard or
  /// import cookies (SPEC hard line).
  Future<bool> multiProfileSupported() async {
    try {
      return await _webviewChannel.invokeMethod<Object?>(
            'multiProfileSupported',
            const <String, Object?>{},
          ) ==
          true;
    } catch (_) {
      return false;
    }
  }

  /// Hand parsed cookies to the account's own WebView profile. The native
  /// side must write them via that profile's CookieManager and flush.
  /// Cookie values travel only inside this channel call; never log them.
  Future<void> importCookies(
    String accountId,
    List<CookieEntry> cookies,
  ) async {
    final result = await _webviewChannel.invokeMethod<Object?>(
      'importCookies',
      <String, Object?>{
        'accountId': accountId,
        'cookies': [for (final c in cookies) cookieToChannelMap(c)],
      },
    );
    if (result == false) {
      throw StateError('原生层拒绝了 Cookie 导入（importCookies 返回 false）');
    }
  }

  /// Delete the account's isolated WebView profile. Native may throw for
  /// a live profile (pending-deletion is handled natively / on cold
  /// start); the error propagates so the UI does not claim the data is
  /// gone when it is not.
  Future<void> deleteProfile(String accountId) async {
    final result = await _webviewChannel.invokeMethod<Object?>(
      'deleteProfile',
      <String, Object?>{'accountId': accountId},
    );
    if (result == false) {
      throw StateError('原生层未能删除该账号的隔离 profile（deleteProfile 返回 false）');
    }
  }

  /// Clear one account's WebView data (cookies/cache/storage), keeping
  /// the account record and its profile.
  Future<void> clearAccountData(String accountId) async {
    final result = await _webviewChannel.invokeMethod<Object?>(
      'clearAccountData',
      <String, Object?>{'accountId': accountId},
    );
    if (result == false) {
      throw StateError('原生层未能清除该账号数据（clearAccountData 返回 false）');
    }
  }

  /// Clear WebView caches for [accountIds] only; cookies/storage and
  /// login state are untouched.
  Future<void> clearCache(List<String> accountIds) async {
    final result = await _webviewChannel.invokeMethod<Object?>(
      'clearCache',
      <String, Object?>{'accountIds': accountIds},
    );
    if (result == false) {
      throw StateError('原生层未能清除网页缓存（clearCache 返回 false）');
    }
  }

  /// Passphrase-encrypt [plaintext] natively (envelope v1: PBKDF2-HMAC-
  /// SHA256 + AES-256-GCM, see crypto_contract.dart). Refuses an empty
  /// result or a plaintext echo — no plaintext fallback.
  Future<String> encryptWithPassphrase(
    String plaintext,
    String passphrase,
  ) async {
    final result = await _nativeChannel.invokeMethod<Object?>(
      'encryptWithPassphrase',
      <String, Object?>{'plaintext': plaintext, 'passphrase': passphrase},
    );
    if (result is! String || result.isEmpty) {
      throw CryptoUnavailableException(
        'native encryptWithPassphrase returned no ciphertext; '
        'refusing plaintext fallback',
      );
    }
    if (result == plaintext) {
      throw CryptoUnavailableException(
        'native encryptWithPassphrase echoed plaintext; refusing to use it',
      );
    }
    return result;
  }

  /// Inverse of [encryptWithPassphrase]. Wrong passphrase / tampered
  /// ciphertext must throw natively (PlatformException) or return
  /// null/empty here — both surface as an import failure, never as a
  /// partial import.
  Future<String> decryptWithPassphrase(
    String ciphertext,
    String passphrase,
  ) async {
    final result = await _nativeChannel.invokeMethod<Object?>(
      'decryptWithPassphrase',
      <String, Object?>{'ciphertext': ciphertext, 'passphrase': passphrase},
    );
    if (result is! String || result.isEmpty) {
      throw CryptoOperationException(
        'native decryptWithPassphrase returned no plaintext '
        '(wrong passphrase or damaged payload?)',
      );
    }
    return result;
  }

  /// [TokenHttpGet] over dart:io. Only https://api.cloudflare.com is ever
  /// contacted (checked before headers are attached); the Authorization
  /// header exists only in this in-memory request. Response body is
  /// capped at 1 MiB. Nothing is logged.
  Future<TokenHttpResponse> httpGet(ApiRequestSpec request) async {
    if (request.method != 'GET' || !isAllowedCloudflareApiUri(request.uri)) {
      throw ArgumentError(
        'refusing non-GET or non-api.cloudflare.com request: '
        '${request.redactedDescription}',
      );
    }
    final client = HttpClient()
      ..connectionTimeout = const Duration(seconds: 15);
    try {
      final httpRequest = await client
          .getUrl(request.uri)
          .timeout(const Duration(seconds: 15));
      // Never follow redirects with the Authorization header attached
      // (a same-host https->http downgrade would leak it in cleartext).
      httpRequest.followRedirects = false;
      request.headers.forEach(httpRequest.headers.set);
      final response = await httpRequest.close().timeout(
        const Duration(seconds: 15),
      );
      final bytes = <int>[];
      await for (final chunk in response.timeout(const Duration(seconds: 15))) {
        bytes.addAll(chunk);
        if (bytes.length > 1024 * 1024) {
          throw const HttpException('Cloudflare API response too large');
        }
      }
      return TokenHttpResponse(
        statusCode: response.statusCode,
        body: utf8.decode(bytes, allowMalformed: true),
      );
    } finally {
      client.close(force: true);
    }
  }
}

// ---------------------------------------------------------------------------
// Persistent UI stores
// ---------------------------------------------------------------------------

/// UI [ui_store.AccountStore] backed by core [core.AccountStore] over the
/// encrypted [ChannelKvStore]. Core wins: login state moves only through
/// the adapter's legal-path walker, and the UI color is derived from the
/// account id (core stores no color — a color picked in the dialog is
/// therefore not persisted; the derived color is what renders).
///
/// Every mutation persists before notifying; on a save failure the
/// in-memory core state is rolled back and the error rethrown, so the UI
/// never shows a change that was not actually stored.
class PersistentAccountStore extends ui_store.AccountStore {
  PersistentAccountStore({
    required core.AccountStore coreStore,
    required core.KvStore kv,
  }) : _core = coreStore,
       _kv = kv;

  final core.AccountStore _core;
  final core.KvStore _kv;
  String? _activeAccountId;

  /// Serializes mutations. Each mutation snapshots, edits, awaits an
  /// encrypted save and rolls back on failure; two overlapping
  /// mutations (native login-state callback vs user delete) would
  /// snapshot each other's uncommitted edits and a rollback would
  /// erase the other. All public mutations run through this queue.
  Future<void> _mutationQueue = Future<void>.value();

  Future<T> _enqueue<T>(Future<T> Function() action) {
    final result = _mutationQueue.then((_) => action());
    _mutationQueue = result.then<void>((_) {}, onError: (_) {});
    return result;
  }

  static const String _uiStateKey = 'ui-state.v1';

  /// Load core accounts + active-account id. Throws on crypto/corrupt
  /// data; main.dart turns that into the fatal screen (no fallback).
  Future<void> load() async {
    await _core.load();
    final raw = await _kv.read(_uiStateKey);
    _activeAccountId = null;
    if (raw != null) {
      final decoded = jsonDecode(raw);
      if (decoded is Map && decoded['activeAccountId'] is String) {
        final id = decoded['activeAccountId'] as String;
        if (_core.getById(id) != null) _activeAccountId = id;
      }
    }
  }

  /// Core records, for metadata export. Treat as read-only.
  List<core.Account> get coreAccounts => _core.accounts;

  @override
  List<ui.Account> get accounts =>
      List.unmodifiable(_core.accounts.map(coreToUiAccount));

  @override
  String? get activeAccountId => _activeAccountId;

  @override
  ui.Account? byId(String id) {
    final account = _core.getById(id);
    return account == null ? null : coreToUiAccount(account);
  }

  Future<void> _commit(List<core.Account> snapshot) async {
    try {
      await _core.save();
    } catch (_) {
      _core.replaceAll(snapshot);
      rethrow;
    }
    notifyListeners();
  }

  @override
  Future<ui.Account> add({
    required String name,
    required int colorValue,
    String? emailHint,
    String? cfAccountId,
  }) => _enqueue(
    () => _add(
      name: name,
      colorValue: colorValue,
      emailHint: emailHint,
      cfAccountId: cfAccountId,
    ),
  );

  Future<ui.Account> _add({
    required String name,
    required int colorValue,
    String? emailHint,
    String? cfAccountId,
  }) async {
    final snapshot = _core.accounts;
    final created = _core.add(
      label: name,
      email: emailHint,
      cloudflareAccountId: cfAccountId,
      colorValue: colorValue,
    );
    await _commit(snapshot);
    return coreToUiAccount(_core.getById(created.id) ?? created);
  }

  @override
  Future<void> update(ui.Account account) => _enqueue(() => _update(account));

  Future<void> _update(ui.Account account) async {
    final existing = _core.getById(account.id);
    if (existing == null) return;
    if (account.name.trim().isEmpty) {
      throw ArgumentError.value(account.name, 'name', 'name must not be empty');
    }
    final snapshot = _core.accounts;
    final merged = uiToCoreAccount(
      account,
      existing: existing,
      now: DateTime.now(),
    );
    // Keep list position; display order changes go through reorder().
    _core.replaceAll([
      for (final a in _core.accounts) a.id == account.id ? merged : a,
    ]);
    await _commit(snapshot);
  }

  @override
  Future<void> remove(String id) => _enqueue(() => _remove(id));

  Future<void> _remove(String id) async {
    final snapshot = _core.accounts;
    final previousActive = _activeAccountId;
    if (!_core.delete(id)) return;
    if (_activeAccountId == id) _activeAccountId = null;
    try {
      await _core.save();
      if (_activeAccountId != previousActive) await _persistActive();
    } catch (_) {
      _core.replaceAll(snapshot);
      _activeAccountId = previousActive;
      rethrow;
    }
    notifyListeners();
  }

  @override
  Future<void> reorder(List<String> orderedIds) => _enqueue(() => _reorder(orderedIds));

  Future<void> _reorder(List<String> orderedIds) async {
    final byId = {for (final a in _core.accounts) a.id: a};
    final ordered = <core.Account>[
      for (final id in orderedIds)
        if (byId.remove(id) != null) _core.getById(id)!,
      // Never drop accounts the caller forgot to list.
      ...byId.values,
    ];
    final snapshot = _core.accounts;
    _core.replaceAll(ordered);
    await _commit(snapshot);
  }

  @override
  Future<void> setActive(String? id) => _enqueue(() => _setActive(id));

  Future<void> _setActive(String? id) async {
    final next = (id != null && _core.getById(id) != null) ? id : null;
    if (_activeAccountId == next) return;
    final previous = _activeAccountId;
    _activeAccountId = next;
    try {
      await _persistActive();
    } catch (_) {
      _activeAccountId = previous;
      rethrow;
    }
    notifyListeners();
  }

  Future<void> _persistActive() => _kv.write(
    _uiStateKey,
    jsonEncode({'version': 1, 'activeAccountId': _activeAccountId}),
  );

  /// Native-detection entry point: the dashboard page forwards the native
  /// WebView's `onLoginState` callback here, i.e. a `loggedIn` arriving
  /// through this method means the native layer observed a verified
  /// dashboard navigation. Import code must NOT use this to claim a
  /// login — it uses [markLoginPending] / [applyTokenPrefill] instead,
  /// which can never produce `loggedIn`.
  @override
  Future<void> setLoginState(String id, ui.LoginState state) => _enqueue(() => _setLoginState(id, state));

  Future<void> _setLoginState(String id, ui.LoginState state) async {
    final existing = _core.getById(id);
    if (existing == null) return;
    // Native "unknown" means "no evidence either way" (it fires on every
    // dashboard page load). It must never wash out a verified login or a
    // pending-import state awaiting verification.
    if (state == ui.LoginState.unknown &&
        (existing.loginState == core.LoginState.loggedIn ||
            existing.loginState == core.LoginState.loginPending)) {
      return;
    }
    // No-op short-circuit (ChangeNotifier contract: notify only on
    // change). Native callbacks fire on every page load; without this,
    // unknown->unknown / loggedIn->loggedIn each paid a full encrypted
    // save + notify + whole-list rebuild.
    if (coreLoginStateToUi(existing.loginState) == state) return;
    final snapshot = _core.accounts;
    applyUiLoginState(
      _core,
      id,
      state,
      navigationVerified: state == ui.LoginState.loggedIn,
    );
    await _commit(snapshot);
  }

  /// Record that credentials were imported and the session still needs
  /// navigation verification: core `loginPending` (renders as 未检测）.
  /// Optionally stamps which credential kind was imported (never the
  /// secret itself).
  Future<void> markLoginPending(
    String id, {
    core.CredentialKind? credentialKind,
  }) => _enqueue(() => _markLoginPending(id, credentialKind: credentialKind));

  Future<void> _markLoginPending(
    String id, {
    core.CredentialKind? credentialKind,
  }) async {
    final existing = _core.getById(id);
    if (existing == null) {
      throw ArgumentError.value(id, 'id', 'unknown account');
    }
    final snapshot = _core.accounts;
    if (credentialKind != null && existing.credentialKind != credentialKind) {
      _core.replaceAll([
        for (final a in _core.accounts)
          a.id == id
              ? a.copyWith(
                  credentialKind: credentialKind,
                  updatedAt: DateTime.now(),
                )
              : a,
      ]);
    }
    applyCoreLoginState(_core, id, core.LoginState.loginPending);
    await _commit(snapshot);
  }

  /// Apply API-token metadata prefill (email / Cloudflare account id) and
  /// record credentialKind=apiToken. Login state is deliberately left
  /// untouched: a verified API token is not a dashboard login, and it
  /// also does not invalidate an already-verified dashboard session.
  Future<void> applyTokenPrefill(
    String id, {
    String? email,
    String? cloudflareAccountId,
  }) => _enqueue(
    () => _applyTokenPrefill(
      id,
      email: email,
      cloudflareAccountId: cloudflareAccountId,
    ),
  );

  Future<void> _applyTokenPrefill(
    String id, {
    String? email,
    String? cloudflareAccountId,
  }) async {
    final existing = _core.getById(id);
    if (existing == null) {
      throw ArgumentError.value(id, 'id', 'unknown account');
    }
    final snapshot = _core.accounts;
    _core.replaceAll([
      for (final a in _core.accounts)
        a.id == id
            ? a.copyWith(
                email: (email == null || email.trim().isEmpty)
                    ? a.email
                    : email.trim().toLowerCase(),
                cloudflareAccountId:
                    (cloudflareAccountId == null ||
                        cloudflareAccountId.trim().isEmpty)
                    ? a.cloudflareAccountId
                    : cloudflareAccountId.trim(),
                credentialKind: core.CredentialKind.apiToken,
                updatedAt: DateTime.now(),
              )
            : a,
    ]);
    await _commit(snapshot);
  }

  /// Wholesale replace from a metadata import, then persist. Active id
  /// is dropped if it no longer exists.
  Future<void> replaceAllFromImport(List<core.Account> accounts) => _enqueue(() => _replaceAllFromImport(accounts));

  Future<void> _replaceAllFromImport(List<core.Account> accounts) async {
    final snapshot = _core.accounts;
    final previousActive = _activeAccountId;
    _core.replaceAll(accounts);
    if (_activeAccountId != null && _core.getById(_activeAccountId!) == null) {
      _activeAccountId = null;
    }
    try {
      await _core.save();
      if (_activeAccountId != previousActive) await _persistActive();
    } catch (_) {
      _core.replaceAll(snapshot);
      _activeAccountId = previousActive;
      rethrow;
    }
    notifyListeners();
  }
}

/// UI [ui_store.SettingsStore] persisted in the same encrypted KV.
class PersistentSettingsStore extends ui_store.SettingsStore {
  PersistentSettingsStore({required core.KvStore kv}) : _kv = kv;

  final core.KvStore _kv;
  ui_store.CfSettings _settings = const ui_store.CfSettings();

  static const String _settingsKey = 'settings.v1';

  Future<void> load() async {
    final raw = await _kv.read(_settingsKey);
    if (raw == null) {
      _settings = const ui_store.CfSettings();
      return;
    }
    final decoded = jsonDecode(raw);
    if (decoded is! Map) {
      throw const FormatException('stored settings payload is malformed');
    }
    _settings = ui_store.CfSettings.fromJson(decoded.cast<String, Object?>());
  }

  @override
  ui_store.CfSettings get settings => _settings;

  Future<void> _updateQueue = Future<void>.value();

  @override
  Future<void> update(ui_store.CfSettings settings) {
    // Serialize: a slow earlier write must not land after a newer one
    // and resurrect stale settings in memory vs disk.
    final result = _updateQueue.then((_) => _update(settings));
    _updateQueue = result.then<void>((_) {}, onError: (_) {});
    return result;
  }

  Future<void> _update(ui_store.CfSettings settings) async {
    if (settings == _settings) return;
    // Persist first; only then render. A failed write throws and the
    // visible settings stay at the last actually-stored values.
    await _kv.write(_settingsKey, jsonEncode(settings.toJson()));
    _settings = settings;
    notifyListeners();
  }
}

// ---------------------------------------------------------------------------
// Import handlers (wired into ImportPage by main.dart)
// ---------------------------------------------------------------------------

class CfImportHandlers {
  CfImportHandlers({
    required NativeBridge bridge,
    required PersistentAccountStore store,
  }) : _bridge = bridge,
       _store = store;

  final NativeBridge _bridge;
  final PersistentAccountStore _store;

  /// API token route: verify + metadata prefill ONLY. The token is held
  /// in memory for these calls and then cleared; it is never persisted
  /// and never marks the account logged in (SPEC: token != dashboard
  /// session). Throws with a user-readable message on verify failure.
  Future<void> applyToken(ui.Account account, String token) async {
    final session = TokenImportSession()..setToken(token);
    try {
      final verification = await verifyApiToken(
        token: session.requireToken(),
        get: _bridge.httpGet,
      );
      if (!verification.isActive) {
        final detail = verification.errors.isEmpty
            ? 'status=${verification.status ?? 'unknown'}'
            : verification.errors.join('; ');
        throw StateError('API Token 验证未通过：$detail');
      }
      // Prefill is best-effort: a scoped token may not read /accounts or
      // /user (403) — that degrades prefill, not the verification.
      String? cloudflareAccountId;
      try {
        final response = await _bridge.httpGet(
          buildAccountsListRequest(session.requireToken()),
        );
        if (response.statusCode == 200) {
          final accounts = parseAccountsList(response.body);
          if (accounts.isNotEmpty) cloudflareAccountId = accounts.first.id;
        }
      } catch (_) {
        cloudflareAccountId = null;
      }
      String? email;
      try {
        final response = await _bridge.httpGet(
          ApiRequestSpec(
            method: 'GET',
            uri: Uri.parse('https://api.cloudflare.com/client/v4/user'),
            headers: {
              'Authorization': 'Bearer ${session.requireToken()}',
              'Accept': 'application/json',
            },
          ),
        );
        email = parseCfUserEmail(response.statusCode, response.body);
      } catch (_) {
        email = null;
      }
      await _store.applyTokenPrefill(
        account.id,
        email: email,
        cloudflareAccountId: cloudflareAccountId,
      );
    } finally {
      session.clear();
    }
  }

  /// Cookie route: parse (domain-bound, expired separated) -> native
  /// profile import -> core `loginPending` （未检测， awaiting navigation
  /// verification). Never claims loggedIn. Fails closed when the device
  /// WebView lacks MULTI_PROFILE: cookies must not land in a shared jar.
  Future<void> applyCookies(
    ui.Account account,
    String raw,
    CookieFormat format,
  ) async {
    final result = switch (format) {
      CookieFormat.json => CookieImport.parseJson(raw),
      CookieFormat.netscape => CookieImport.parseNetscape(raw),
      CookieFormat.header => CookieImport.parseHeader(raw),
      CookieFormat.auto => throw ArgumentError(
        'cookie format was not resolved before import',
      ),
    };
    if (!result.hasUsable) {
      // summary() carries names/domains only — safe to show.
      throw FormatException('没有可导入的 Cookie。\n${result.summary()}');
    }
    if (!await _bridge.multiProfileSupported()) {
      throw StateError(
        '设备 WebView 不支持 MULTI_PROFILE 隔离，已拒绝导入 Cookie'
        '（不会写入共享 profile）。请更新 Android System WebView 后重试。',
      );
    }
    await _bridge.importCookies(account.id, result.accepted);
    await _store.markLoginPending(
      account.id,
      credentialKind: core.CredentialKind.cookie,
    );
  }

  /// Encrypted metadata export: core metadata JSON (no secrets) ->
  /// native passphrase encryption. Returns the envelope string for the
  /// page to copy to the clipboard.
  Future<String?> exportMetadataEncrypted(String passphrase) async {
    final policy = validatePassphrase(passphrase);
    if (!policy.valid) {
      throw ExportImportException('口令不符合要求：${policy.errors.join('; ')}');
    }
    final plaintext = exportMetadata(_store.coreAccounts);
    return _bridge.encryptWithPassphrase(plaintext, passphrase);
  }

  /// Encrypted metadata import: native decrypt -> core validation
  /// (format/version, secret-key rejection, duplicate ids, login-state
  /// downgrade) -> replaceAll + persist. An empty account list is
  /// refused so a stray payload cannot wipe every account.
  Future<void> importMetadataEncrypted(
    String payload,
    String passphrase,
  ) async {
    final plaintext = await _bridge.decryptWithPassphrase(payload, passphrase);
    final accounts = importMetadata(plaintext);
    if (accounts.isEmpty) {
      throw ExportImportException('导入内容里没有账号，未做任何更改');
    }
    // No orphan profiles: accounts removed by the wholesale replace lose
    // their isolated WebView profile (cookies included) BEFORE the list
    // changes. Any deletion failure aborts the import untouched, rather
    // than leaving unreachable session data behind.
    final incomingIds = accounts.map((a) => a.id).toSet();
    final removedIds = _store.coreAccounts
        .map((a) => a.id)
        .where((id) => !incomingIds.contains(id))
        .toList();
    for (final id in removedIds) {
      await _bridge.deleteProfile(id);
    }
    try {
      await _store.replaceAllFromImport(accounts);
    } catch (error) {
      // Profile deletion already happened and is irreversible; say so
      // instead of implying the import simply did not run.
      throw StateError(
        '导入落盘失败（$error）。注意：不在导入清单里的账号，其隔离浏览器空间已先行删除，无法恢复；账号清单本身未被替换。',
      );
    }
  }
}
