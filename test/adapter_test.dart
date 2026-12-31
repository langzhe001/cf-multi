// Plain-Dart adapter tests: no flutter_test, no package:test.
// Run: dart test/adapter_test.dart   (from cf-multi/)
import 'dart:io';

import '../lib/adapter.dart';
import '../lib/core/account_store.dart' as core;
import '../lib/core/cookie_import.dart';
import '../lib/models.dart' as ui;

int _pass = 0;
int _fail = 0;
final List<String> _failures = [];

void check(bool condition, String name) {
  if (condition) {
    _pass++;
  } else {
    _fail++;
    _failures.add(name);
    print('FAIL: $name');
  }
}

void checkEq(Object? actual, Object? expected, String name) {
  check(actual == expected, '$name (expected <$expected>, got <$actual>)');
}

void checkPath(
  List<core.LoginState> actual,
  List<core.LoginState> expected,
  String name,
) {
  checkEq(
    actual.map((s) => s.name).join('>'),
    expected.map((s) => s.name).join('>'),
    name,
  );
}

Future<void> main() async {
  if (await runAdapterTests() > 0) exitCode = 1;
}

/// Returns the number of failed checks. Also driven by
/// test/suite_test.dart under `flutter test`.
Future<int> runAdapterTests() async {
  // ---- core(6) -> UI(4) mapping -------------------------------------------
  checkEq(
    coreLoginStateToUi(core.LoginState.unknown),
    ui.LoginState.unknown,
    'map unknown->unknown',
  );
  checkEq(
    coreLoginStateToUi(core.LoginState.loggedOut),
    ui.LoginState.loggedOut,
    'map loggedOut->loggedOut',
  );
  // Pending is not verified yet: 未检测, never 未登录 (which asserts a
  // checked no-session) and never 已登录.
  checkEq(
    coreLoginStateToUi(core.LoginState.loginPending),
    ui.LoginState.unknown,
    'map loginPending->unknown (unverified, not loggedOut)',
  );
  checkEq(
    coreLoginStateToUi(core.LoginState.loggedIn),
    ui.LoginState.loggedIn,
    'map loggedIn->loggedIn',
  );
  checkEq(
    coreLoginStateToUi(core.LoginState.expired),
    ui.LoginState.expired,
    'map expired->expired',
  );
  checkEq(
    coreLoginStateToUi(core.LoginState.error),
    ui.LoginState.unknown,
    'map error->unknown (UI has no error state)',
  );

  // ---- transition planning --------------------------------------------------
  checkPath(
    planLoginTransition(core.LoginState.unknown, ui.LoginState.unknown),
    const [],
    'plan unknown->unknown is no-op',
  );
  checkPath(
    planLoginTransition(core.LoginState.unknown, ui.LoginState.loggedOut),
    const [core.LoginState.loggedOut],
    'plan unknown->loggedOut direct',
  );
  // Unverified loggedIn claim -> error, not a login, not a crash.
  checkPath(
    planLoginTransition(core.LoginState.unknown, ui.LoginState.loggedIn),
    const [core.LoginState.error],
    'plan unknown->loggedIn unverified lands in error',
  );
  checkPath(
    planLoginTransition(
      core.LoginState.unknown,
      ui.LoginState.loggedIn,
      navigationVerified: true,
    ),
    const [core.LoginState.loginPending, core.LoginState.loggedIn],
    'plan unknown->loggedIn verified walks loginPending',
  );
  checkPath(
    planLoginTransition(
      core.LoginState.loginPending,
      ui.LoginState.loggedIn,
      navigationVerified: true,
    ),
    const [core.LoginState.loggedIn],
    'plan loginPending->loggedIn verified direct',
  );
  checkPath(
    planLoginTransition(core.LoginState.loginPending, ui.LoginState.loggedIn),
    const [core.LoginState.error],
    'plan loginPending->loggedIn unverified lands in error',
  );
  checkPath(
    planLoginTransition(
      core.LoginState.loggedOut,
      ui.LoginState.loggedIn,
      navigationVerified: true,
    ),
    const [core.LoginState.loginPending, core.LoginState.loggedIn],
    'plan loggedOut->loggedIn verified walks loginPending',
  );
  checkPath(
    planLoginTransition(
      core.LoginState.loggedIn,
      ui.LoginState.loggedIn,
      navigationVerified: true,
    ),
    const [],
    'plan loggedIn->loggedIn verified is no-op',
  );
  // Back to unknown has no direct edge from loggedIn: via error.
  checkPath(
    planLoginTransition(core.LoginState.loggedIn, ui.LoginState.unknown),
    const [core.LoginState.error, core.LoginState.unknown],
    'plan loggedIn->unknown walks error',
  );
  checkPath(
    planLoginTransition(core.LoginState.expired, ui.LoginState.loggedOut),
    const [core.LoginState.loggedOut],
    'plan expired->loggedOut direct',
  );
  checkPath(
    planLoginTransition(core.LoginState.unknown, ui.LoginState.expired),
    const [core.LoginState.loginPending, core.LoginState.expired],
    'plan unknown->expired walks loginPending',
  );
  checkPath(
    planLoginTransition(core.LoginState.error, ui.LoginState.loggedIn),
    const [],
    'plan error->loggedIn unverified stays in error',
  );
  checkPath(
    planLoginTransition(core.LoginState.error, ui.LoginState.unknown),
    const [core.LoginState.unknown],
    'plan error->unknown direct',
  );
  checkPath(
    planLoginTransition(core.LoginState.loginPending, ui.LoginState.loggedOut),
    const [core.LoginState.loggedOut],
    'plan loginPending->loggedOut direct (login page reached)',
  );
  // Core-target planning used by cookie import: any state -> loginPending.
  for (final from in core.LoginState.values) {
    final path = planCoreLoginTransition(from, core.LoginState.loginPending);
    check(
      from == core.LoginState.loginPending
          ? path.isEmpty
          : path.length == 1 && path.single == core.LoginState.loginPending,
      'plan $from->loginPending is direct/no-op',
    );
  }

  // ---- applying transitions on a real core store ----------------------------
  final fixedNow = DateTime.utc(2026, 12, 31, 12);
  var idSeq = 0;
  final store = core.AccountStore(
    kv: core.InMemoryKvStore(),
    now: () => fixedNow,
    idGenerator: () => 'id-${++idSeq}',
  );
  final a = store.add(label: '主账号', email: 'a@example.com');

  var result = applyUiLoginState(store, a.id, ui.LoginState.loggedIn);
  checkEq(
    result?.loginState,
    core.LoginState.error,
    'apply unverified loggedIn -> error state, no crash',
  );
  checkEq(
    coreLoginStateToUi(store.getById(a.id)!.loginState),
    ui.LoginState.unknown,
    'error renders as 未检测 in UI',
  );

  result = applyUiLoginState(
    store,
    a.id,
    ui.LoginState.loggedIn,
    navigationVerified: true,
  );
  checkEq(
    result?.loginState,
    core.LoginState.loggedIn,
    'apply verified loggedIn -> loggedIn',
  );
  checkEq(
    result?.lastVerifiedAt,
    fixedNow,
    'verified loggedIn stamps lastVerifiedAt',
  );

  result = applyUiLoginState(store, a.id, ui.LoginState.expired);
  checkEq(result?.loginState, core.LoginState.expired, 'apply expired');

  result = applyCoreLoginState(store, a.id, core.LoginState.loginPending);
  checkEq(
    result?.loginState,
    core.LoginState.loginPending,
    'apply core loginPending (cookie import)',
  );
  checkEq(
    coreLoginStateToUi(result!.loginState),
    ui.LoginState.unknown,
    'loginPending renders as 未检测 pending navigation verify',
  );

  checkEq(
    applyUiLoginState(store, 'no-such-id', ui.LoginState.loggedOut),
    null,
    'apply to unknown id returns null, no crash',
  );

  // ---- account conversion ---------------------------------------------------
  final created = DateTime.utc(2026, 1, 2, 3, 4, 5);
  final updated = DateTime.utc(2026, 2, 3, 4, 5, 6);
  final coreAccount = core.Account(
    id: 'acct-42',
    label: '客户 A',
    email: 'client@example.com',
    cloudflareAccountId: 'cf-id-123',
    tags: const ['prod'],
    credentialKind: core.CredentialKind.cookie,
    loginState: core.LoginState.loginPending,
    sortOrder: 3,
    createdAt: created,
    updatedAt: updated,
    lastVerifiedAt: updated,
  );
  final uiAccount = coreToUiAccount(coreAccount);
  checkEq(uiAccount.id, 'acct-42', 'core->ui id');
  checkEq(uiAccount.name, '客户 A', 'core->ui label->name');
  checkEq(
    uiAccount.emailHint,
    'client@example.com',
    'core->ui email->emailHint',
  );
  checkEq(
    uiAccount.cfAccountId,
    'cf-id-123',
    'core->ui cloudflareAccountId->cfAccountId',
  );
  checkEq(uiAccount.sortOrder, 3, 'core->ui sortOrder');
  checkEq(uiAccount.createdAt, created, 'core->ui createdAt');
  checkEq(
    uiAccount.loginState,
    ui.LoginState.unknown,
    'core->ui loginPending renders unknown',
  );
  check(
    avatarPalette.contains(uiAccount.colorValue),
    'core->ui colorValue comes from avatar palette',
  );
  checkEq(
    stableColorForId('acct-42'),
    uiAccount.colorValue,
    'color derivation is stable for same id',
  );
  checkEq(
    avatarPalette.join(','),
    '0xff4b67b4,0xff236185,0xff726291,0xff34766f,'
            '0xff97464f,0xff90561a,0xff336f43,0xff6a499b'
        .split(',')
        .map((h) => int.parse(h).toString())
        .join(','),
    'palette mirrors CfTokens.avatarChoices values',
  );

  // UI edit write-back preserves core-only fields and core login state,
  // even if the UI snapshot claims loggedIn.
  final edited = uiAccount.copyWith(
    name: '客户 A 改名',
    emailHint: 'New@Example.com',
    loginState: ui.LoginState.loggedIn,
  );
  final merged = uiToCoreAccount(edited, existing: coreAccount, now: fixedNow);
  checkEq(merged.label, '客户 A 改名', 'ui->core name->label');
  checkEq(
    merged.email,
    'new@example.com',
    'ui->core emailHint->email lowercased',
  );
  checkEq(
    merged.cloudflareAccountId,
    'cf-id-123',
    'ui->core cfAccountId preserved',
  );
  checkEq(merged.tags.join(','), 'prod', 'ui->core preserves core tags');
  checkEq(
    merged.credentialKind,
    core.CredentialKind.cookie,
    'ui->core preserves credentialKind',
  );
  checkEq(
    merged.loginState,
    core.LoginState.loginPending,
    'ui->core preserves core login state over stale UI snapshot',
  );
  checkEq(merged.lastVerifiedAt, updated, 'ui->core preserves lastVerifiedAt');
  checkEq(merged.updatedAt, fixedNow, 'ui->core stamps updatedAt');
  checkEq(merged.createdAt, created, 'ui->core createdAt');

  // Standalone conversion: unverified UI loggedIn downgrades to pending.
  final standalone = uiToCoreAccount(
    ui.Account(
      id: 'x1',
      name: 'X',
      colorValue: 0xFF000000,
      loginState: ui.LoginState.loggedIn,
      createdAt: created,
    ),
  );
  checkEq(
    standalone.loginState,
    core.LoginState.loginPending,
    'ui->core unverified loggedIn downgrades to loginPending',
  );
  final standaloneVerified = uiToCoreAccount(
    ui.Account(
      id: 'x1',
      name: 'X',
      colorValue: 0xFF000000,
      loginState: ui.LoginState.loggedIn,
      createdAt: created,
    ),
    navigationVerified: true,
  );
  checkEq(
    standaloneVerified.loginState,
    core.LoginState.loggedIn,
    'ui->core verified loggedIn stays loggedIn',
  );
  final blanked = uiToCoreAccount(
    ui.Account(
      id: 'x2',
      name: '  Y  ',
      colorValue: 0,
      emailHint: '  ',
      cfAccountId: '',
      createdAt: created,
    ),
  );
  checkEq(blanked.label, 'Y', 'ui->core trims label');
  checkEq(blanked.email, null, 'ui->core blank emailHint -> null');
  checkEq(
    blanked.cloudflareAccountId,
    null,
    'ui->core blank cfAccountId -> null',
  );

  // ---- cookie channel map ---------------------------------------------------
  final cookieMap = cookieToChannelMap(
    CookieEntry(
      name: 'session',
      value: 'secret-value',
      domain: 'dash.cloudflare.com',
      path: '/',
      secure: true,
      httpOnly: true,
      expiresAt: DateTime.utc(2027, 1, 1),
    ),
  );
  checkEq(cookieMap['name'], 'session', 'cookie map name');
  checkEq(
    cookieMap['value'],
    'secret-value',
    'cookie map value (channel only)',
  );
  checkEq(cookieMap['domain'], 'dash.cloudflare.com', 'cookie map domain');
  checkEq(cookieMap['path'], '/', 'cookie map path');
  checkEq(cookieMap['secure'], true, 'cookie map secure');
  checkEq(cookieMap['httpOnly'], true, 'cookie map httpOnly');
  checkEq(
    cookieMap['expiresAt'],
    DateTime.utc(2027, 1, 1).millisecondsSinceEpoch,
    'cookie map expiresAt epoch millis (Kotlin Number)',
  );

  // ---- token HTTP guard + /user email parse ---------------------------------
  check(
    isAllowedCloudflareApiUri(
      Uri.parse('https://api.cloudflare.com/client/v4/user/tokens/verify'),
    ),
    'api uri: https api.cloudflare.com allowed',
  );
  check(
    !isAllowedCloudflareApiUri(
      Uri.parse('http://api.cloudflare.com/client/v4'),
    ),
    'api uri: plain http refused',
  );
  check(
    !isAllowedCloudflareApiUri(Uri.parse('https://dash.cloudflare.com/')),
    'api uri: dashboard host refused',
  );
  check(
    !isAllowedCloudflareApiUri(
      Uri.parse('https://api.cloudflare.com.evil.example/client/v4'),
    ),
    'api uri: lookalike host refused',
  );
  checkEq(
    parseCfUserEmail(
      200,
      '{"success":true,"result":{"email":"me@example.com"}}',
    ),
    'me@example.com',
    'parse /user email',
  );
  checkEq(
    parseCfUserEmail(403, '{"success":false,"errors":[{"message":"no"}]}'),
    null,
    'parse /user email 403 degrades to null',
  );
  checkEq(
    parseCfUserEmail(200, 'not json'),
    null,
    'parse /user malformed null',
  );
  checkEq(
    parseCfUserEmail(200, '{"success":true,"result":{}}'),
    null,
    'parse /user missing email null',
  );

  print('PASS $_pass / FAIL $_fail');
  if (_fail > 0) {
    print('Failures: ${_failures.join('; ')}');
  }
  return _fail;
}
