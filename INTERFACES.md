# cf-multi native interfaces (all shards obey)

Package io.github.cfmulti.cf_multi. Pure Kotlin Views, zero third-party deps except androidx.webkit (MULTI_PROFILE). No Compose/appcompat/material.
Source reference (read-only): ../cf-native-src/cf-multi (Flutter v0.1.15). Match copy/behavior/storage exactly.
Project root: cf-multi-native/. Single Activity app: MainActivity hosts pages via view swapping.

## Ownership (disjoint, do not edit others' files)
- Shard A data: app/src/main/kotlin/.../core/*.kt (models, stores, crypto envelope, safe paths, json), docs/data-compat.md
- Shard B ui: app/src/main/kotlin/.../ui/*.kt (theme tokens, widgets, MainActivity, account list, settings page), res/values, res/drawable icons
- Shard C web: app/src/main/kotlin/.../web/*.kt (profile WebView factory, dashboard page, login-state), 
- Shard D import: app/src/main/kotlin/.../importing/*.kt (import page, cookie/token/export logic port), 
- Coordinator: gradle files, Manifest, CI, tooling parse gate, tests integration, README/SPEC, summary, tarball.

## Shared contracts (define in core, others import)
core/Models.kt: data class Account(id,label,email?,colorIndex,loginState,createdAt,sortOrder,note?,...match models.dart), enum LoginState{UNKNOWN,LOGGED_IN,LOGGED_OUT,EXPIRED...match source}, data class Settings(...match store.dart/settings), data class UiState(...)
core/AccountStore.kt: class AccountStore(context) load/save/list/add/update/delete/reorder/search, encrypted file same path/format as Flutter (evidence in docs/data-compat.md)
core/SettingsStore.kt, core/UiStateStore.kt similarly.
core/KeystoreEnvelope.kt + PassphraseEnvelope.kt: port from Flutter android kotlin, same alias/format constants.
web/ProfileWebView.kt: object/class create(context, accountId): WebView fail-closed if MULTI_PROFILE unsupported; profile name identical to CfWebViewPlugin.kt; clearProfile(accountId), deleteProfile, importCookies(accountId, cookies), loginState probe callback.
ui/Theme.kt: object CfTheme tokens from lib/theme.dart (mist-blue, light/dark), helpers dp(), card(), row(), chip(), switch blue capsule, sectionTitle(), pageHeader(), bottomBar().
ui/MainActivity.kt in package root (coordinator may move): navigation enum Page{ACCOUNTS,DASHBOARD,IMPORT,SETTINGS}, fun show(page, accountId?).

All user-visible copy: copy exact Chinese strings from Dart pages. No emoji. Vector drawables only.
Tests: each shard adds JVM tests under app/src/test/... for its logic + Robolectric path tests where UI (testImplementation only, coordinator gradle).
Report back: files written, parity items implemented/residual, constants evidence, tests added (not run locally).
