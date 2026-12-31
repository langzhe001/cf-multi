// Plain-Dart core tests: no flutter_test, no package:test.
// Run: dart test/core_test.dart   (from cf-multi/)
import 'dart:convert';
import 'dart:io';

import '../lib/core/account_store.dart';
import '../lib/core/channel_store.dart';
import '../lib/core/cookie_import.dart';
import '../lib/core/crypto_contract.dart';
import '../lib/core/export_import.dart';
import '../lib/core/token_import.dart';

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

void checkThrows(void Function() body, String name) {
  try {
    body();
    check(false, '$name (expected throw, none happened)');
  } catch (_) {
    _pass++;
  }
}

Future<void> checkThrowsAsync(Future<void> Function() body, String name) async {
  try {
    await body();
    check(false, '$name (expected throw, none happened)');
  } catch (_) {
    _pass++;
  }
}

Future<void> main() async {
  if (await runCoreTests() > 0) exitCode = 1;
}

/// Returns the number of failed checks. Also driven by
/// test/suite_test.dart under `flutter test`.
Future<int> runCoreTests() async {
  final fixedNow = DateTime.utc(2026, 12, 31, 12);
  var idSeq = 0;
  AccountStore newStore(KvStore kv) => AccountStore(
    kv: kv,
    now: () => fixedNow,
    idGenerator: () => 'id-${++idSeq}',
  );

  // ---- Account store ops -------------------------------------------------
  final kv = InMemoryKvStore();
  final store = newStore(kv);
  final a = store.add(
    label: 'Main',
    email: 'A@Example.com',
    cloudflareAccountId: 'acc1',
    tags: ['prod'],
    credentialKind: CredentialKind.cookie,
  );
  final b = store.add(label: 'backup', tags: ['dev']);
  final c = store.add(label: 'Client X');
  checkEq(store.accounts.length, 3, 'store add x3');
  checkEq(a.email, 'a@example.com', 'email normalized lowercase');
  checkThrows(() => store.add(label: '  '), 'empty label rejected');
  checkThrows(
    () => store.add(
      label: 'dupe',
      email: 'a@example.com',
      cloudflareAccountId: 'acc1',
    ),
    'duplicate email+accountId rejected',
  );

  store.rename(b.id, 'Backup Renamed');
  checkEq(store.getById(b.id)?.label, 'Backup Renamed', 'rename');
  checkThrows(() => store.rename(b.id, ''), 'rename to empty rejected');

  store.reorder(c.id, 0);
  checkEq(store.accounts.first.id, c.id, 'reorder to front');
  checkEq(
    store.accounts.map((e) => e.sortOrder).join(','),
    '0,1,2',
    'reorder renumbers sortOrder',
  );
  store.reorder(c.id, 99); // clamped to end
  checkEq(store.accounts.last.id, c.id, 'reorder clamps index');

  checkEq(store.search('prod').single.id, a.id, 'search by tag');
  checkEq(store.search('BACKUP').single.id, b.id, 'search case-insensitive');
  checkEq(store.search('acc1').single.id, a.id, 'search by account id');
  checkEq(store.search('').length, 3, 'empty search returns all');
  checkEq(store.search('nope').length, 0, 'search no match');

  checkEq(
    store.sorted(AccountSort.labelAsc).first.label,
    'Backup Renamed',
    'sort labelAsc',
  );
  checkEq(
    store.sorted(AccountSort.labelDesc).first.label,
    'Main',
    'sort labelDesc',
  );

  check(store.delete(b.id), 'delete existing returns true');
  check(!store.delete(b.id), 'delete missing returns false');
  checkEq(store.accounts.length, 2, 'delete shrinks store');

  // Login-state honesty.
  checkThrows(
    () => store.transitionLogin(a.id, LoginState.loggedIn, verified: true),
    'unknown -> loggedIn illegal even if verified',
  );
  store.transitionLogin(a.id, LoginState.loginPending);
  checkThrows(
    () => store.transitionLogin(a.id, LoginState.loggedIn),
    'loggedIn without verified refused',
  );
  final loggedIn = store.transitionLogin(
    a.id,
    LoginState.loggedIn,
    verified: true,
  );
  checkEq(loggedIn.loginState, LoginState.loggedIn, 'verified login ok');
  check(loggedIn.lastVerifiedAt != null, 'lastVerifiedAt stamped');
  store.transitionLogin(a.id, LoginState.expired);
  checkEq(
    store.getById(a.id)?.loginState,
    LoginState.expired,
    'loggedIn -> expired ok',
  );

  // Persistence roundtrip + honest downgrade of a claimed live login.
  store.transitionLogin(c.id, LoginState.loginPending);
  store.transitionLogin(c.id, LoginState.loggedIn, verified: true);
  await store.save();
  final reloaded = newStore(kv);
  await reloaded.load();
  checkEq(reloaded.accounts.length, 2, 'persistence roundtrip count');
  checkEq(
    reloaded.getById(c.id)?.loginState,
    LoginState.unknown,
    'persisted loggedIn downgraded to unknown on load',
  );
  checkEq(
    reloaded.getById(a.id)?.loginState,
    LoginState.expired,
    'expired state survives load',
  );

  // ---- Channel store: fail closed, no plaintext fallback -----------------
  final files = <String, String>{};
  Future<Object?> fakeNative(String method, Map<String, Object?> args) async {
    switch (method) {
      case CryptoContract.methodCryptoAvailable:
        return true;
      case CryptoContract.methodEncrypt:
        return 'ENC(${base64Encode(utf8.encode(args['plaintext'] as String))})';
      case CryptoContract.methodDecrypt:
        final ct = args['ciphertext'] as String;
        return utf8.decode(base64Decode(ct.substring(4, ct.length - 1)));
      case CryptoContract.methodWriteFile:
        files[args['path'] as String] = args['contents'] as String;
        return true;
      case CryptoContract.methodReadFile:
        return files[args['path'] as String];
      case CryptoContract.methodDeleteFile:
        files.remove(args['path'] as String);
        return true;
    }
    return null;
  }

  final channelKv = ChannelKvStore(invoke: fakeNative);
  check(await channelKv.isCryptoAvailable(), 'cryptoAvailable true');
  await channelKv.write('accounts.v1', '{"secret":"payload"}');
  check(
    files.values.single.startsWith('ENC('),
    'file on disk holds ciphertext only',
  );
  check(
    !files.values.single.contains('payload'),
    'plaintext not present in stored file',
  );
  checkEq(
    await channelKv.read('accounts.v1'),
    '{"secret":"payload"}',
    'channel kv roundtrip',
  );
  checkEq(await channelKv.read('missing'), null, 'missing key reads null');
  await checkThrowsAsync(
    () => channelKv.write('../escape', 'x'),
    'path traversal key rejected',
  );

  // Native crypto unavailable: write must throw and write nothing.
  var wroteFile = false;
  Future<Object?> brokenNative(String method, Map<String, Object?> args) async {
    if (method == CryptoContract.methodWriteFile) wroteFile = true;
    if (method == CryptoContract.methodEncrypt) return null;
    throw StateError('keystore unavailable');
  }

  final brokenKv = ChannelKvStore(invoke: brokenNative);
  check(!await brokenKv.isCryptoAvailable(), 'cryptoAvailable false on error');
  await checkThrowsAsync(
    () => brokenKv.write('k', 'plaintext-secret'),
    'encrypt unavailable throws (no plaintext fallback)',
  );
  check(!wroteFile, 'nothing written when crypto unavailable');

  // Native echoing plaintext back is refused too.
  Future<Object?> echoNative(String method, Map<String, Object?> args) async {
    if (method == CryptoContract.methodEncrypt) return args['plaintext'];
    if (method == CryptoContract.methodWriteFile) wroteFile = true;
    return true;
  }

  wroteFile = false;
  await checkThrowsAsync(
    () => ChannelKvStore(invoke: echoNative).write('k', 'plaintext-secret'),
    'plaintext echo from encrypt refused',
  );
  check(!wroteFile, 'echoed plaintext never written');

  // ---- Cookie import: JSON ------------------------------------------------
  final future = fixedNow.add(const Duration(days: 30));
  final past = fixedNow.subtract(const Duration(days: 1));
  final jsonResult = CookieImport.parseJson(
    jsonEncode([
      {
        'name': 'cf_clearance',
        'value': 'SECRETVALUE1',
        'domain': '.dash.cloudflare.com',
        'path': '/',
        'secure': true,
        'httpOnly': true,
        'expirationDate': future.millisecondsSinceEpoch ~/ 1000,
      },
      {
        'name': 'evil',
        'value': 'SECRETVALUE2',
        'domain': 'example.com',
        'path': '/',
        'secure': true,
        'httpOnly': false,
      },
      {
        'name': 'lookalike',
        'value': 'SECRETVALUE3',
        'domain': 'cloudflare.com.evil.com',
        'path': '/',
      },
      {
        'name': 'old',
        'value': 'SECRETVALUE4',
        'domain': 'cloudflare.com',
        'path': '/',
        'expirationDate': past.millisecondsSinceEpoch ~/ 1000,
      },
      {
        'name': 'cf_clearance',
        'value': 'SECRETVALUE5',
        'domain': 'dash.cloudflare.com',
        'path': '/',
        'secure': true,
        'httpOnly': true,
        'expirationDate': future.millisecondsSinceEpoch ~/ 1000,
      },
    ]),
    now: fixedNow,
  );
  checkEq(jsonResult.accepted.length, 1, 'json: 1 accepted after dedupe');
  checkEq(
    jsonResult.accepted.single.value,
    'SECRETVALUE5',
    'json: dedupe keeps last value',
  );
  checkEq(jsonResult.duplicatesRemoved, 1, 'json: duplicate counted');
  checkEq(jsonResult.rejected.length, 2, 'json: foreign domains rejected');
  check(
    jsonResult.rejected.every((r) => r.reason.contains('not bound')),
    'json: rejection reasons name domain binding',
  );
  checkEq(jsonResult.expired.length, 1, 'json: expired separated');
  check(
    !jsonResult.summary().contains('SECRETVALUE'),
    'json: summary redacts values',
  );
  check(
    jsonResult.summary().contains('cf_clearance@dash.cloudflare.com'),
    'json: summary shows name@domain',
  );
  check(
    !jsonResult.accepted.single.toString().contains('SECRETVALUE'),
    'cookie toString redacts value',
  );
  checkEq(
    CookieImport.parseJson('not json').rejected.length,
    1,
    'json: malformed input rejected with reason',
  );

  // ---- Cookie import: Netscape --------------------------------------------
  final netscape = [
    '# Netscape HTTP Cookie File',
    '#HttpOnly_.cloudflare.com\tTRUE\t/\tTRUE\t'
        '${future.millisecondsSinceEpoch ~/ 1000}\t__cf_bm\tSECRETBM',
    'dash.cloudflare.com\tFALSE\t/\tTRUE\t0\tsession_cookie\tSECRETSESS',
    'example.com\tFALSE\t/\tFALSE\t0\tbad\tSECRETBAD',
    'cloudflare.com\tTRUE\t/\tTRUE\t'
        '${past.millisecondsSinceEpoch ~/ 1000}\tstale\tSECRETSTALE',
    'broken-line-without-tabs',
  ].join('\n');
  final nsResult = CookieImport.parseNetscape(netscape, now: fixedNow);
  checkEq(nsResult.accepted.length, 2, 'netscape: 2 accepted');
  check(nsResult.accepted.first.httpOnly, 'netscape: #HttpOnly_ honored');
  checkEq(
    nsResult.accepted.last.expiresAt,
    null,
    'netscape: expiry 0 = session cookie',
  );
  checkEq(
    nsResult.rejected.length,
    2,
    'netscape: foreign domain + broken line rejected',
  );
  checkEq(nsResult.expired.length, 1, 'netscape: expired separated');
  check(!nsResult.summary().contains('SECRET'), 'netscape: summary redacted');

  // ---- Cookie import: Header string ---------------------------------------
  final headerResult = CookieImport.parseHeader(
    'Cookie: cf_clearance=SECRETHDR; __cf_bm=SECRETBM2; Path=/; Secure',
    now: fixedNow,
  );
  checkEq(headerResult.accepted.length, 2, 'header: 2 accepted');
  checkEq(
    headerResult.accepted.first.domain,
    'dash.cloudflare.com',
    'header: default domain bound to dash',
  );
  checkEq(
    headerResult.accepted.first.toHeaderPair(),
    'cf_clearance=SECRETHDR',
    'header pair rebuilds for request use',
  );
  final badDomainHeader = CookieImport.parseHeader(
    'a=b',
    domain: 'example.com',
    now: fixedNow,
  );
  checkEq(
    badDomainHeader.accepted.length,
    0,
    'header: foreign caller domain rejected',
  );
  checkEq(badDomainHeader.rejected.length, 1, 'header: rejection reasoned');
  check(
    CookieImport.isAllowedDomain('.dash.cloudflare.com'),
    'domain: dash allowed',
  );
  check(
    !CookieImport.isAllowedDomain('evilcloudflare.com'),
    'domain: lookalike rejected',
  );

  // ---- Token import ---------------------------------------------------------
  const fakeToken = 'AbCdEfGhIjKlMnOpQrStUvWxYz0123456789_-AB';
  check(validateApiTokenShape(fakeToken).valid, 'token shape valid');
  check(!validateApiTokenShape('short').valid, 'token shape too short');
  check(
    !validateApiTokenShape('has space in it aaaaaaaaaaaaaaaaaaaa').valid,
    'token shape whitespace rejected',
  );
  check(
    !validateApiTokenShape('bad!chars!aaaaaaaaaaaaaaaaaaaaaaaaaa').valid,
    'token shape charset rejected',
  );
  check(
    !validateApiTokenShape(fakeToken).toString().contains(fakeToken),
    'token shape result does not echo token',
  );

  final verifyReq = buildTokenVerifyRequest(fakeToken);
  checkEq(verifyReq.method, 'GET', 'verify request method');
  checkEq(
    verifyReq.uri.toString(),
    'https://api.cloudflare.com/client/v4/user/tokens/verify',
    'verify request URL',
  );
  checkEq(
    verifyReq.headers['Authorization'],
    'Bearer $fakeToken',
    'verify request bearer header',
  );
  check(
    !verifyReq.toString().contains(fakeToken),
    'verify request toString redacted',
  );
  checkThrows(
    () => buildTokenVerifyRequest('nope'),
    'verify builder rejects bad shape',
  );

  final verified = await verifyApiToken(
    token: fakeToken,
    get: (req) async => const TokenHttpResponse(
      statusCode: 200,
      body: '{"success":true,"result":{"id":"tok123","status":"active"}}',
    ),
  );
  check(verified.isActive, 'verify parse: active');
  checkEq(verified.tokenId, 'tok123', 'verify parse: token id');
  check(!verified.isDashboardLogin, 'token is never a dashboard login');

  final inactive = parseTokenVerifyResponse(
    200,
    '{"success":true,"result":{"id":"tok123","status":"disabled"}}',
  );
  check(!inactive.isActive, 'verify parse: disabled not active');
  final failed = parseTokenVerifyResponse(
    401,
    '{"success":false,"errors":[{"code":1000,"message":"Invalid API Token"}]}',
  );
  check(
    !failed.isActive && failed.errors.single.contains('Invalid'),
    'verify parse: error surfaced',
  );

  final accounts = parseAccountsList(
    '{"success":true,"result":[{"id":"acc1","name":"Main Acct"}]}',
  );
  checkEq(accounts.single.name, 'Main Acct', 'accounts list parse');
  final zones = parseZonesList(
    '{"success":true,"result":[{"id":"z1","name":"example.com",'
    '"status":"active","account":{"id":"acc1"}}]}',
  );
  checkEq(zones.single.accountId, 'acc1', 'zones list parse');
  final prefill = suggestPrefill(accounts, zones);
  checkEq(prefill['cloudflareAccountId'], 'acc1', 'prefill account id');
  checkEq(prefill['firstZone'], 'example.com', 'prefill zone');
  checkThrows(
    () => parseAccountsList('{"success":false,"errors":[{"message":"nope"}]}'),
    'accounts list failure throws with message',
  );

  final session = TokenImportSession();
  session.setToken(fakeToken);
  check(session.hasToken, 'token session holds token in memory');
  check(!session.toString().contains(fakeToken), 'token session redacted');
  session.clear();
  check(!session.hasToken, 'token session cleared');

  // ---- Export / import ------------------------------------------------------
  check(!validatePassphrase('short').valid, 'passphrase <12 rejected');
  check(
    !validatePassphrase('aaaaaaaaaaaa').valid,
    'passphrase single repeated char rejected',
  );
  check(
    validatePassphrase('correct horse battery staple').valid,
    'long passphrase accepted',
  );

  final metadata = exportMetadata(reloaded.accounts, exportedAt: fixedNow);
  check(!metadata.contains('SECRET'), 'metadata export has no secrets');
  final imported = importMetadata(metadata);
  checkEq(imported.length, 2, 'metadata roundtrip count');
  checkEq(
    imported.first.label,
    reloaded.accounts.first.label,
    'metadata roundtrip label',
  );
  checkThrows(
    () => importMetadata(
      '{"format":"cf-multi.metadata","version":1,"accounts":'
      '[{"id":"x","label":"y","token":"abc"}]}',
    ),
    'metadata import rejects secret keys',
  );
  checkThrows(
    () => importMetadata('{"format":"other","version":1,"accounts":[]}'),
    'metadata import rejects wrong format',
  );
  checkThrows(
    () => importMetadata(
      '{"format":"cf-multi.metadata","version":99,"accounts":[]}',
    ),
    'metadata import rejects wrong version',
  );

  final envelope = buildCredentialsEnvelope(
    ciphertext: List<int>.generate(48, (i) => i),
    salt: List<int>.generate(16, (i) => i + 1),
    nonce: List<int>.generate(12, (i) => i + 2),
    passphrase: 'correct horse battery staple',
  );
  final encoded = envelope.encode();
  final decoded = decodeCredentialsEnvelope(encoded);
  checkEq(
    decoded.version,
    CryptoContract.envelopeVersion,
    'envelope roundtrip version',
  );
  checkEq(
    decoded.kdfAlgorithm,
    CryptoContract.kdfAlgorithm,
    'envelope roundtrip kdf',
  );
  checkEq(
    decoded.kdfIterations,
    CryptoContract.defaultKdfIterations,
    'envelope roundtrip iterations',
  );
  checkEq(decoded.ciphertextBytes.length, 48, 'envelope ciphertext bytes');
  checkEq(decoded.saltBytes.length, 16, 'envelope salt bytes');
  checkEq(decoded.nonceBytes.length, 12, 'envelope nonce bytes');
  check(!encoded.contains('correct horse'), 'passphrase never inside envelope');

  checkThrows(
    () => buildCredentialsEnvelope(
      ciphertext: [1],
      salt: List.filled(16, 0),
      nonce: List.filled(12, 0),
      passphrase: 'short',
    ),
    'envelope build enforces passphrase policy',
  );
  checkThrows(
    () => buildCredentialsEnvelope(
      ciphertext: [1],
      salt: List.filled(4, 0),
      nonce: List.filled(12, 0),
      passphrase: 'correct horse battery staple',
    ),
    'envelope build enforces salt length',
  );
  checkThrows(
    () => decodeCredentialsEnvelope(
      encoded.replaceAll('"version": 1', '"version": 99'),
    ),
    'envelope decode rejects unknown version',
  );
  checkThrows(
    () => decodeCredentialsEnvelope(
      encoded.replaceAll(CryptoContract.cipherAlgorithm, 'AES-128-CBC'),
    ),
    'envelope decode rejects unknown cipher',
  );
  checkThrows(
    () => decodeCredentialsEnvelope('{"format":"x"}'),
    'envelope decode rejects wrong format',
  );
  checkThrows(
    () => decodeCredentialsEnvelope(
      encoded.replaceAll(
        '"iterations": ${CryptoContract.defaultKdfIterations}',
        '"iterations": 1000',
      ),
    ),
    'envelope decode rejects weak kdf iterations',
  );

  print('---');
  print('PASS $_pass / FAIL $_fail');
  if (_fail > 0) {
    print('Failures: ${_failures.join('; ')}');
  }
  return _fail;
}
