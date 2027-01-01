# cf-multi data compatibility (Flutter v0.1.15 -> native Kotlin)

Shard A (DATA). Goal: install-over upgrade from the Flutter build
(same package, v0.2.0) reads existing data with zero migration. Every
persisted byte format below is identical; evidence cites `file:line`
on both sides. Flutter paths are relative to `../cf-native-src/cf-multi/`,
native paths relative to `cf-multi-native/app/src/main/kotlin/io/github/cfmulti/cf_multi/`.

## Where the data lives

The Flutter build persisted exactly three encrypted files. Dart held
plaintext JSON, `ChannelKvStore` encrypted it over the `cf-multi/native`
channel, and `CfNativePlugin` wrote the ciphertext under `filesDir`.
The native build collapses that into `EncryptedFileKvStore` calling
`KeystoreEnvelope` + `AtomicFiles` directly — same files, same bytes.

| Item | Flutter evidence | Native evidence |
|---|---|---|
| KV directory `cf-multi` | `lib/core/channel_store.dart:30` (`directory = 'cf-multi'`) | `core/KvStore.kt:159` (`DEFAULT_DIRECTORY = "cf-multi"`) |
| Key -> path `$directory/$key.enc` | `lib/core/channel_store.dart:39-46` | `core/KvStore.kt:79-82` |
| Key charset `^[A-Za-z0-9._-]+$`, no `..`, non-empty | `lib/core/channel_store.dart:40-43` | `core/KvStore.kt:79,160` |
| Base dir = app `filesDir` | `android/.../CfNativePlugin.kt:149` (`appContext.filesDir`) | `core/KvStore.kt:75` (`applicationContext.filesDir`) |
| Accounts key `accounts.v1` -> `cf-multi/accounts.v1.enc` | `lib/core/account_store.dart:208` | `core/AccountStore.kt:323` |
| Settings key `settings.v1` -> `cf-multi/settings.v1.enc` | `lib/native_bridge.dart:554` | `core/SettingsStore.kt:56` |
| UI-state key `ui-state.v1` -> `cf-multi/ui-state.v1.enc` | `lib/native_bridge.dart:256` | `core/UiStateStore.kt:79` |
| File contents = base64 envelope, UTF-8, no newline | `KeystoreEnvelope.kt:86` (`Base64.NO_WRAP`), `CfNativePlugin.kt:384` | `core/KeystoreEnvelope.kt:86` (`Base64Codec.encode`), `core/SafePaths.kt` `AtomicFiles.write` |
| Atomic write: `<name>.tmp` + fsync + rename | `android/.../CfNativePlugin.kt:177-193` | `core/SafePaths.kt:78-92` |
| Read cap 16 MiB, absent -> null, delete absent -> true | `android/.../CfNativePlugin.kt:155-202,210` | `core/SafePaths.kt:58-104,116` |
| Safe relative path: charset, ≤512, no `..`/`.`/empty segments, canonical inside base | `android/.../CfNativePlugin.kt:21-49` | `core/SafePaths.kt:15-48` (verbatim port) |
| Encrypt-before-write; empty/echo ciphertext refused, nothing written | `lib/core/channel_store.dart:73-96` | `core/KvStore.kt` `EncryptedFileKvStore.write` |
| Empty stored file = malformed; decrypt failure = fail closed | `lib/core/channel_store.dart:99-115` | `core/KvStore.kt` `EncryptedFileKvStore.read` |

## Keystore envelope (local storage encryption)

Single master key, never deleted/recreated: an existing-but-unusable
key fails closed instead of orphaning every stored credential. There
is no `deleteEntry` call anywhere in `core/KeystoreEnvelope.kt`
(verified by grep), same as the Flutter original.

| Constant / behavior | Flutter evidence | Native evidence |
|---|---|---|
| Key alias `cf-multi.master.v1` | `android/.../KeystoreEnvelope.kt:195` | `core/KeystoreEnvelope.kt:195` |
| Provider `AndroidKeyStore`, AES, GCM, NoPadding, 256-bit | `KeystoreEnvelope.kt:159-171,197` | `core/KeystoreEnvelope.kt:159-171,197` (verbatim) |
| Randomized encryption required (Keystore IV) | `KeystoreEnvelope.kt:170` | `core/KeystoreEnvelope.kt:170` |
| Frame `[version=1][ivLength][iv][ciphertext+tag]`, IV 12-16 B, tag 16 B | `KeystoreEnvelope.kt:19-54` | `core/KeystoreEnvelope.kt:19-54` (verbatim) |
| Get-or-create under lock; existing key reused, wrong type -> unavailable | `KeystoreEnvelope.kt:149-182` | `core/KeystoreEnvelope.kt:149-182` (verbatim) |
| Probe round-trip `cf-multi-crypto-probe` for availability | `KeystoreEnvelope.kt:142-147` | `core/KeystoreEnvelope.kt:142-147` (verbatim) |
| Base64 standard alphabet, padded, NO_WRAP | `KeystoreEnvelope.kt:86,102` (android.util.Base64) | `core/KeystoreEnvelope.kt:86,102` via `Base64Codec` (`core/PassphraseEnvelope.kt`) — byte-identical output; decode is stricter (rejects whitespace/non-canonical), which only affects corrupt files, fail-closed |

## Plaintext payloads (inside the envelope)

JSON is written by a hand-rolled writer (`core/Json.kt` `MiniJson`),
NOT org.json: org.json is an Android stub that throws in host JVM unit
tests, and the Flutter build already shipped a hand-rolled parser for
exactly this reason (`PassphraseEnvelope.kt` `MiniJson`, now promoted
to shared `core/Json.kt` + a writer). Writer escaping matches Dart
`jsonEncode`: `\"`, `\\`, `\b\f\n\r\t`, `\u00XX` for other controls,
`/` unescaped, non-ASCII raw UTF-8, no spaces. Parser is strict:
duplicate keys / trailing content / leading zeros / raw controls /
depth > 256 rejected; integral numbers parse as `Long`.

### Accounts: `{"version":1,"accounts":[...]}`

| Item | Flutter evidence | Native evidence |
|---|---|---|
| Wrapper `version:1` + `accounts` list, manual order | `lib/core/account_store.dart:420-426` | `core/AccountStore.kt:279-288` |
| Account keys, in order: `id,label,email,cloudflareAccountId,tags,credentialKind,colorValue,loginState,sortOrder,createdAt,updatedAt,lastVerifiedAt` | `lib/core/account_store.dart:122-135` | `core/Models.kt:248-262` |
| Login-state wire names `unknown,loggedOut,loginPending,loggedIn,expired,error` | `lib/core/account_store.dart:12` | `core/Models.kt:31-37` |
| Credential-kind wire names `none,cookie,apiToken` | `lib/core/account_store.dart:14` | `core/Models.kt:94-97` |
| Persisted `loggedIn`/`loginPending` downgraded to `unknown` on load | `lib/core/account_store.dart:143-148` | `core/Models.kt:280-284` |
| Empty id/label = corrupt, throw | `lib/core/account_store.dart:138-142` | `core/Models.kt:275-279` |
| `colorValue` unsigned 32-bit (Dart 64-bit int; 0xFF4B67B4 -> 4283131828), null when absent/non-int | `lib/core/account_store.dart:129,165` | `core/Models.kt:255` (write `and 0xFFFFFFFF`), `core/Models.kt:296` (read `Long.toInt()`) |
| Timestamps ISO-8601 UTC `...T...ss.mmmZ`, epoch fallback, `lastVerifiedAt` nullable | `lib/core/account_store.dart:132-134,149-172` | `core/Models.kt` `IsoTime` + `Account.fromJson` |
| Unknown enum names degrade (`unknown` / `none`), wrong types degrade | `lib/core/account_store.dart:143-167` | `core/Models.kt` `fromWireName`, `Account.fromJson` |

Note the two-model split: `lib/models.dart` (UI: `name/emailHint/
cfAccountId`, 4 login states) was never persisted — it is a projection
of the core model via `lib/adapter.dart:31-50,207-216`. Native keeps
the core model authoritative and exposes the UI names as alias
accessors (`Account.name/emailHint/cfAccountId/initial/
displayColorValue`, `UiLoginState` + `LoginState.toUiState()`,
`core/Models.kt`). Avatar palette + FNV-1a `stableColorForId` ported
from `lib/adapter.dart:178-202`.

### Settings: `{"dashboardUrl":...,"userAgentOverride":...,"themeModeIndex":...}` (no version wrapper)

| Item | Flutter evidence | Native evidence |
|---|---|---|
| Keys + defaults `https://dash.cloudflare.com/`, `""`, `0` | `lib/store.dart:160-200` | `core/Models.kt:330-345` |
| Non-Cloudflare/https dashboard URL reset to default on load | `lib/store.dart:150-157,202-222` | `core/Models.kt` `isAllowedDashboardUrl`, `CfSettings.fromJson` |
| UA CR/LF blanked + trimmed; theme index clamped 0..2; wrong types -> defaults | `lib/store.dart:202-217` | `core/Models.kt` `CfSettings.fromJson` |
| Persist-first, visible state only after successful write | `lib/native_bridge.dart:583-590` | `core/SettingsStore.kt` `update` |

### UI state: `{"version":1,"activeAccountId":<id|null>}`

| Item | Flutter evidence | Native evidence |
|---|---|---|
| Payload shape | `lib/native_bridge.dart:405-408` | `core/Models.kt:378-381` |
| Stored active id dropped if account no longer exists | `lib/native_bridge.dart:262-270` | `core/UiStateStore.kt` `load(accountExists)` |
| Set-active validates existence, rolls back on write failure | `lib/native_bridge.dart:391-403` | `core/AccountStore.kt` `PersistentAccountStore.setActive`, `core/UiStateStore.kt` `setActive` |

## Login-state machine

| Rule | Flutter evidence | Native evidence |
|---|---|---|
| Transition table (6 states) | `lib/core/account_store.dart:28-57` | `core/Models.kt` `allowedLoginTransitions` |
| `loggedIn` only from `loginPending` + `verified=true`, stamps `lastVerifiedAt` | `lib/core/account_store.dart:353-379` | `core/AccountStore.kt` `transitionLogin` |
| Illegal transition throws | `lib/core/account_store.dart:363-368` | `core/AccountStore.kt` `transitionLogin` |
| Legal-path planner: unverified `loggedIn` claim -> `error`, never faked; `loggedIn` never intermediate | `lib/adapter.dart:70-128` | `core/AccountStore.kt` `planCoreLoginTransition` |
| Native `unknown` never washes out verified/pending; no-op callbacks don't save | `lib/native_bridge.dart:419-443` | `core/AccountStore.kt` `PersistentAccountStore.setLoginState` |
| Import -> `loginPending` (+credentialKind), token prefill leaves login state untouched | `lib/native_bridge.dart:449-522` | `core/AccountStore.kt` `markLoginPending` / `applyTokenPrefill` |
| Mutations persist-then-notify, rollback on save failure, serialized | `lib/native_bridge.dart:243-297` | `core/AccountStore.kt` `PersistentAccountStore` (synchronized + snapshot rollback, `onChanged` callback) |
| CRUD/search/reorder semantics (trim, email lowercase, dupe email+cfId, clamp, never-drop reorder, renumber) | `lib/core/account_store.dart:239-418` | `core/AccountStore.kt` `AccountStore` |

## Passphrase envelope (credentials export/import)

Ported verbatim from the Flutter tree's Kotlin (only package changed,
`NativeCryptoException`/`MiniJson` moved to shared core files).

| Constant / behavior | Flutter evidence | Native evidence |
|---|---|---|
| Format `cf-multi.credentials`, version 1 | `lib/core/crypto_contract.dart:36-37`; `PassphraseEnvelope.kt:130-131` | `core/CryptoContract.kt`; `core/PassphraseEnvelope.kt:115-116` |
| Metadata format `cf-multi.metadata` (export shard) | `lib/core/crypto_contract.dart:38` | `core/CryptoContract.kt` `METADATA_FORMAT` |
| KDF `PBKDF2-HMAC-SHA256`, default 310000, min 100000, max 2000000 | `crypto_contract.dart:44-46`; `PassphraseEnvelope.kt:132,134-140` | `core/PassphraseEnvelope.kt:117,119-125` |
| Cipher `AES-256-GCM`, salt 16 B (max 64), nonce 12 B, key 32 B, tag 128 bit | `crypto_contract.dart:48-51`; `PassphraseEnvelope.kt:133,141-147` | `core/PassphraseEnvelope.kt:118,126-131` |
| Envelope JSON `{"format","version","kdf":{"algorithm","iterations","salt"},"cipher":{"algorithm","nonce"},"ciphertext"}`, base64 fields | `PassphraseEnvelope.kt:260-274` | `core/PassphraseEnvelope.kt` `encodeEnvelope` (verbatim) |
| PBKDF2 over HMAC-SHA256, passphrase UTF-8, single block dkLen=32 | `PassphraseEnvelope.kt:233-258` | `core/PassphraseEnvelope.kt` `deriveKey` (verbatim; RFC 7914 vectors in tests) |
| Passphrase policy ≥12 chars, not single repeated char, both directions | `PassphraseEnvelope.kt:145,213-226` | `core/PassphraseEnvelope.kt:130` + `enforcePassphrasePolicy` |
| Strict envelope validation (format/version/algorithms/iteration bounds/salt+nonce sizes) | `PassphraseEnvelope.kt:289-324` | `core/PassphraseEnvelope.kt` `parseEnvelope` (verbatim) |
| Error codes `CRYPTO_UNAVAILABLE/CRYPTO_FAILED/BAD_ARGS/INVALID_PATH/FILE_FAILED` | `PassphraseEnvelope.kt:15-23` | `core/CryptoContract.kt` `NativeCryptoException` |
| Channel name `cf-multi/native` (legacy contract id) | `lib/core/crypto_contract.dart:13` | `core/CryptoContract.kt` `CHANNEL_NAME` |

## Deliberate deviations (non-format)

1. **Account id generation**: Dart `acct-<microseconds>-<counter>`
   (`account_store.dart:232-237`); native uses
   `acct-<millis*1000>-<counter>`. Ids are opaque partition keys;
   existing ids are read as-is, uniqueness is what matters.
2. **Base64 decode strictness** (above): corrupt files fail closed
   slightly earlier; files written by either build decode identically.
3. **JSON parser** rejects leading-zero numbers and depth > 256
   (Dart `jsonDecode` also rejects leading zeros; depth cap is a
   stack-overflow guard — real payloads are ~4 deep).
4. **Zone-less timestamps** parse as UTC (Dart used local time).
   Stored payloads always carry `Z`; this only affects hand-edited data.
5. **Synchronous API**: Dart `Future`s + mutation queue become
   synchronized calls + snapshot rollback. Callers should still keep
   load/save off the UI thread for large payloads; PBKDF2 (310k) must
   run on a background thread (import shard's responsibility).
6. **Exception types**: Dart `FormatException`/`ArgumentError`/
   `StateError` map to `IllegalArgumentException`/
   `IllegalStateException` with the same messages; crypto failures keep
   `CryptoUnavailableException`/`CryptoOperationException`/
   `NativeCryptoException` names and codes.

## Tests

`app/src/test/kotlin/io/github/cfmulti/cf_multi/Core*Test.kt`
(JUnit4): state machine (verified-only login, illegal transitions,
planner, downgrade), CRUD/search/reorder, exact JSON keys + unsigned
colorValue, settings/UI-state payloads, JSON parser/writer vs Dart
escaping, ISO time, envelope framing, base64, passphrase round-trip/
tamper/policy/iteration bounds, PBKDF2 published vectors, safe paths,
atomic files, encrypted-KV paths + fail-closed behavior.

Run locally 2027-01-01 with a scratch kotlinc + JDK17 (Android
`Context`/Keystore stubbed, JUnit stubbed): core compiles clean,
**39/39 tests pass**. Not run: Android Keystore on-device, Gradle/AGP
build, install-over against a real Flutter-written data dir — those
need the coordinator's build + a device.
