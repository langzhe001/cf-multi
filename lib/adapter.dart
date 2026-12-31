/// Adapter between the core model (lib/core, six-state, strict state
/// machine) and the UI model (lib/models.dart, four-state). Core wins:
/// every login-state change goes through core's
/// [core.AccountStore.transitionLogin] legal-transition table, and the UI
/// only ever renders a projection of the core state.
///
/// Pure Dart on purpose (no Flutter imports) so mapping / transition /
/// conversion logic is testable with plain `dart test/adapter_test.dart`.
/// The Flutter-backed persistent store lives in native_bridge.dart.
library;

import 'dart:convert';

import 'core/account_store.dart' as core;
import 'core/cookie_import.dart';
import 'models.dart' as ui;

// ---------------------------------------------------------------------------
// Login-state mapping core(6) -> UI(4)
// ---------------------------------------------------------------------------

/// Project a core login state onto the UI's four states.
///
/// - `loginPending -> unknown` （未检测）: a check/import is in flight but
///   nothing has been verified yet. Mapping it to `loggedOut` （未登录）
///   would assert "checked, no session", which is exactly what we do not
///   know yet — so 未检测 is the honest projection.
/// - `error -> unknown` （未检测）: the UI has no error state; 未检测 says
///   "state not established" without claiming the user is logged out.
/// - The remaining four states map to themselves.
ui.LoginState coreLoginStateToUi(core.LoginState state) => switch (state) {
  core.LoginState.unknown => ui.LoginState.unknown,
  core.LoginState.loggedOut => ui.LoginState.loggedOut,
  core.LoginState.loginPending => ui.LoginState.unknown,
  core.LoginState.loggedIn => ui.LoginState.loggedIn,
  core.LoginState.expired => ui.LoginState.expired,
  core.LoginState.error => ui.LoginState.unknown,
};

/// The core state a UI state *asks for*. Reaching it still has to walk the
/// legal-transition graph (see [planCoreLoginTransition]); in particular
/// UI `loggedIn` only lands in core `loggedIn` with a navigation-verified
/// check, otherwise it lands in core `error`.
core.LoginState uiLoginStateToCoreTarget(ui.LoginState state) =>
    switch (state) {
      ui.LoginState.unknown => core.LoginState.unknown,
      ui.LoginState.loggedOut => core.LoginState.loggedOut,
      ui.LoginState.loggedIn => core.LoginState.loggedIn,
      ui.LoginState.expired => core.LoginState.expired,
    };

// ---------------------------------------------------------------------------
// Legal-path transition planning
// ---------------------------------------------------------------------------

/// Plan the sequence of core states to walk from [current] to [target]
/// (excluding [current], including [target]; empty = already there).
///
/// Rules:
/// - Only edges in [core.allowedLoginTransitions] are used; intermediate
///   states (typically `loginPending`, sometimes `error` on the way back
///   to `unknown`) are walked explicitly, never skipped.
/// - `loggedIn` may only be *entered* as the final state and only when
///   [verified] is true (a real navigation check happened). Asking for
///   `loggedIn` without verification — or any target with no legal path —
///   plans a walk to core `error` instead of throwing: an unverifiable
///   claim is recorded as an error state, never as a login, and never as
///   a crash in the UI.
/// - `loggedIn` is never used as a transient intermediate state.
List<core.LoginState> planCoreLoginTransition(
  core.LoginState current,
  core.LoginState target, {
  bool verified = false,
}) {
  final effectiveTarget = (target == core.LoginState.loggedIn && !verified)
      ? core.LoginState.error
      : target;
  final path = _shortestLegalPath(current, effectiveTarget, verified: verified);
  if (path != null) return path;
  // No legal path to the target: fall back to error (reachable from every
  // state in the current table; if that ever changes, stay put rather
  // than crash — the state simply does not move).
  return _shortestLegalPath(current, core.LoginState.error, verified: false) ??
      const [];
}

/// [planCoreLoginTransition] for a UI four-state target.
/// [navigationVerified] must be true only when the native WebView layer
/// actually verified the session by navigation (e.g. landed on the
/// dashboard, not the login page). Importing a token/cookie is NOT
/// verification.
List<core.LoginState> planLoginTransition(
  core.LoginState current,
  ui.LoginState target, {
  bool navigationVerified = false,
}) => planCoreLoginTransition(
  current,
  uiLoginStateToCoreTarget(target),
  verified: navigationVerified,
);

List<core.LoginState>? _shortestLegalPath(
  core.LoginState start,
  core.LoginState goal, {
  required bool verified,
}) {
  if (start == goal) return const [];
  // BFS over the allowed-transition graph.
  final visited = <core.LoginState>{start};
  final queue = <(core.LoginState, List<core.LoginState>)>[(start, const [])];
  while (queue.isNotEmpty) {
    final (state, path) = queue.removeAt(0);
    final neighbors =
        core.allowedLoginTransitions[state] ?? const <core.LoginState>{};
    for (final next in neighbors) {
      if (visited.contains(next)) continue;
      // loggedIn: final state only, and only with verification.
      if (next == core.LoginState.loggedIn && (next != goal || !verified)) {
        continue;
      }
      final nextPath = <core.LoginState>[...path, next];
      if (next == goal) return nextPath;
      visited.add(next);
      queue.add((next, nextPath));
    }
  }
  return null;
}

/// Apply a core login-state target to [store] by walking the planned legal
/// path through [core.AccountStore.transitionLogin]. Returns the updated
/// account, or null when [id] is unknown (e.g. a late native callback for
/// a deleted account — not an error worth crashing over). Illegal or
/// unverified requests end in core `error`; see [planCoreLoginTransition].
core.Account? applyCoreLoginState(
  core.AccountStore store,
  String id,
  core.LoginState target, {
  bool verified = false,
}) {
  final current = store.getById(id);
  if (current == null) return null;
  var account = current;
  for (final step in planCoreLoginTransition(
    current.loginState,
    target,
    verified: verified,
  )) {
    account = store.transitionLogin(
      id,
      step,
      verified: verified && step == core.LoginState.loggedIn,
    );
  }
  return account;
}

/// [applyCoreLoginState] for a UI four-state target. See
/// [planLoginTransition] for when [navigationVerified] may be true.
core.Account? applyUiLoginState(
  core.AccountStore store,
  String id,
  ui.LoginState target, {
  bool navigationVerified = false,
}) => applyCoreLoginState(
  store,
  id,
  uiLoginStateToCoreTarget(target),
  verified: navigationVerified,
);

// ---------------------------------------------------------------------------
// Account conversion core <-> UI
// ---------------------------------------------------------------------------

/// Avatar palette, mirroring `CfTokens.avatarChoices` in lib/theme.dart
/// (kept as plain ints so this file stays Flutter-free; keep in sync).
const List<int> avatarPalette = <int>[
  0xFF4B67B4,
  0xFF236185,
  0xFF726291,
  0xFF34766F,
  0xFF97464F,
  0xFF90561A,
  0xFF336F43,
  0xFF6A499B,
];

/// Fallback UI color when the user never picked one (core colorValue is
/// null, e.g. records created before color persistence): derived
/// deterministically from the account id, same id -> same palette entry,
/// across restarts. FNV-1a over the id's code units (String.hashCode is
/// not stable across runs, so it must not be used for anything persisted
/// or displayed long-term).
int stableColorForId(String id) {
  var hash = 0x811c9dc5;
  for (final unit in id.codeUnits) {
    hash ^= unit;
    hash = (hash * 0x01000193) & 0xFFFFFFFF;
  }
  return avatarPalette[hash % avatarPalette.length];
}

/// Core -> UI projection. `label -> name`, `email -> emailHint`,
/// `cloudflareAccountId -> cfAccountId`; core-only fields (tags,
/// credentialKind, updatedAt, lastVerifiedAt) stay in core.
ui.Account coreToUiAccount(core.Account account) => ui.Account(
  id: account.id,
  name: account.label,
  colorValue: account.colorValue ?? stableColorForId(account.id),
  loginState: coreLoginStateToUi(account.loginState),
  sortOrder: account.sortOrder,
  emailHint: account.email,
  cfAccountId: account.cloudflareAccountId,
  createdAt: account.createdAt,
);

/// UI -> core conversion for edits.
///
/// When [existing] (the current core record) is given, core-only fields
/// AND the core login state are preserved from it: a UI snapshot may be
/// stale, and login state may only move via [applyUiLoginState] /
/// [applyCoreLoginState], never by writing back a rendered projection
/// (which cannot even represent loginPending/error).
///
/// Without [existing], a UI `loggedIn` claim is downgraded to core
/// `loginPending` unless [navigationVerified] is true — conversion alone
/// is not verification. [now] stamps `updatedAt` (defaults to the
/// existing record's, else `createdAt`).
core.Account uiToCoreAccount(
  ui.Account account, {
  core.Account? existing,
  bool navigationVerified = false,
  DateTime? now,
}) {
  final core.LoginState loginState;
  if (existing != null) {
    loginState = existing.loginState;
  } else if (account.loginState == ui.LoginState.loggedIn &&
      !navigationVerified) {
    loginState = core.LoginState.loginPending;
  } else {
    loginState = uiLoginStateToCoreTarget(account.loginState);
  }
  return core.Account(
    id: account.id,
    label: account.name.trim(),
    email: _blankToNull(account.emailHint)?.toLowerCase(),
    cloudflareAccountId: _blankToNull(account.cfAccountId),
    tags: existing?.tags ?? const [],
    credentialKind: existing?.credentialKind ?? core.CredentialKind.none,
    colorValue: account.colorValue,
    loginState: loginState,
    sortOrder: account.sortOrder,
    createdAt: account.createdAt,
    updatedAt: now ?? existing?.updatedAt ?? account.createdAt,
    lastVerifiedAt: existing?.lastVerifiedAt,
  );
}

String? _blankToNull(String? value) {
  final trimmed = value?.trim();
  return (trimmed == null || trimmed.isEmpty) ? null : trimmed;
}

// ---------------------------------------------------------------------------
// Import helpers (pure parts; IO / channels live in native_bridge.dart)
// ---------------------------------------------------------------------------

/// Channel-map shape for one cookie handed to the native WebView layer
/// (`cf-multi/webview` `importCookies`). Contains the cookie VALUE:
/// never log this map. `httpOnly` / `expiresAt` are extra optional fields
/// beyond the agreed {name,value,domain,path,secure} core; native code
/// that does not know them may ignore them. `expiresAt` is epoch
/// milliseconds (int) — the Kotlin side reads it as a Number.
Map<String, Object?> cookieToChannelMap(CookieEntry cookie) =>
    <String, Object?>{
      'name': cookie.name,
      'value': cookie.value,
      'domain': cookie.domain,
      'path': cookie.path,
      'secure': cookie.secure,
      'httpOnly': cookie.httpOnly,
      'expiresAt': cookie.expiresAt?.millisecondsSinceEpoch,
    };

/// The token-verify HTTP client may only ever talk to the Cloudflare API
/// over HTTPS. Anything else (http, lookalike hosts, the dashboard host)
/// is refused before a request — and before the token header — is sent.
bool isAllowedCloudflareApiUri(Uri uri) =>
    uri.scheme == 'https' &&
    uri.host == 'api.cloudflare.com' &&
    !uri.hasPort &&
    uri.userInfo.isEmpty;

/// Extract `result.email` from a `GET /client/v4/user` response body for
/// form prefill. Returns null on any non-success / malformed body (a
/// scoped token often cannot read /user; that degrades prefill, it is not
/// an import failure).
String? parseCfUserEmail(int statusCode, String body) {
  if (statusCode != 200) return null;
  final Object? decoded;
  try {
    decoded = jsonDecode(body);
  } on FormatException {
    return null;
  }
  if (decoded is! Map || decoded['success'] != true) return null;
  final result = decoded['result'];
  if (result is! Map) return null;
  final email = result['email'];
  if (email is! String || email.trim().isEmpty) return null;
  return email.trim();
}
