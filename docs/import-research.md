# Cloudflare multi-account import routes — research

Date: 2026-12-31. Scope: research only, no code. Sources are official/primary where
available (Cloudflare Developers, Android Developers, Google Developers Blog, curl).
Every claim is tagged **[verified]** (stated in a cited primary source),
**[inferred]** (engineering conclusion from verified facts), or **[unverified]**
(public/secondary observation or absence of official documentation — do not hardcode).

## Executive summary

- **[inferred]** The only route that reliably creates a *Dashboard web session*
  inside an isolated Android WebView profile is letting the user log in
  interactively on the real Dashboard login page in that profile, or importing
  a live Dashboard cookie set into that profile and validating it by navigation.
- **[verified]** Cloudflare documents three Dashboard sign-in families:
  email+password, SSO, and social login (Apple/Google/GitHub).
  https://developers.cloudflare.com:8443/fundamentals/account/login/
- **[verified]** Google OAuth is blocked in embedded WebViews
  (`disallowed_useragent`), and WebAuthn/passkey in embedded WebView only works
  for first-party domains the app controls via Digital Asset Links — which a
  third-party app does **not** control for `dash.cloudflare.com`. So Google
  social login and passkey/security-key 2FA must be expected to fail in-app.
  https://developers.googleblog.com/upcoming-security-changes-to-googles-oauth-20-authorization-endpoint-in-embedded-webviews/
  https://developer.android.com/identity/passkeys/architecture
- **[inferred]** API Token / Global API Key can **never** be exchanged for a
  Dashboard web session through any documented endpoint. They are API
  credentials only. Their v1 value is metadata prefill/validation, not login.
- **[inferred]** Programmatic email+password login (replaying the login POST)
  has no documented/stable endpoint and will collide with Turnstile/bot checks
  and 2FA. Do not implement.
- **[verified]** AndroidX WebKit multi-profile gives real per-account isolation
  (own CookieManager/WebStorage/etc.), gated at runtime by
  `WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)`. There is no
  officially published minimum WebView version number to quote.
  https://developer.android.com/reference/androidx/webkit/ProfileStore
  https://developer.android.com/jetpack/androidx/releases/webkit

---

## 1. Web direct login in isolated Android WebView

### 1.1 What Cloudflare offers

- **[verified]** Email and password: enter email + password on Dashboard.
  https://developers.cloudflare.com:8443/fundamentals/account/login/
- **[verified]** SSO: if admin enabled SSO, enter email; Dashboard SSO is free
  on all plans, requires controlling a custom email domain (TXT verification)
  and a Zero Trust organization; enforced for every user in that domain; does
  not support plus-addressed emails.
  https://developers.cloudflare.com/fundamentals/manage-members/dashboard-sso/
- **[verified]** Social login: Apple, Google, GitHub; only for verified-email
  accounts or accounts that signed up via social login; Cloudflare 2FA, if
  configured, is presented *in addition to* the provider's own auth.
  https://developers.cloudflare.com:8443/fundamentals/account/login/
- **[verified]** Google caveat: if a Cloudflare account already exists with the
  Google email, Sign in with Google linking is "unavailable at this time";
  otherwise it creates a new account. GitHub uses the GitHub primary email;
  changing it breaks GitHub social login. Apple with a different email creates
  a new account; hidden-email Apple accounts cannot password-reset.
  https://developers.cloudflare.com:8443/fundamentals/account/login/
- **[inferred]** Product implication: warn users that picking the "wrong"
  social button can silently create/enter a *different* Cloudflare account.
  After login, confirm identity from the Dashboard UI/account list before
  labelling the imported account.

### 1.2 Feasibility per method inside embedded WebView

| Method | Feasibility | Basis |
|---|---|---|
| Email + password | **[inferred] Works** — plain web form in WebView, subject to bot check (§1.4) and 2FA (§1.3) | Verified login option; no WebView-specific block documented |
| SSO (SAML/OIDC via Zero Trust IdP) | **[inferred] Usually works if IdP allows embedded WebView** — redirect chain stays in WebView; IdPs that block embedded user-agents or require WebAuthn will fail the same way Google/passkey do | Verified SSO exists; IdP behaviour is per-IdP **[unverified]** |
| Sign in with Google | **[verified] Blocked** — Google prohibits OAuth in embedded webviews since 2021-09-30; error `disallowed_useragent` | Google Developers Blog (below) |
| Sign in with Apple / GitHub | **[unverified]** No primary source found stating a blanket embedded-WebView block equivalent to Google's; may work, may break on provider policy/2FA/passkey prompts. Test on device; do not promise | Absence of official block ≠ guarantee |
| TOTP / email-code / backup-code 2FA | **[inferred] Works** — user types a code into the web page | Verified 2FA methods (below) |
| Security-key / passkey (WebAuthn) 2FA | **[verified] Effectively unavailable** for a third-party app (see §1.3) | Android Developers |

- **[verified]** Google: "all embedded webviews will be blocked" for Google
  OAuth; Android WebView / WKWebView do not comply with the secure-browser
  policy; blocked flow shows `disallowed_useragent`. Spoofing a desktop UA to
  evade this would violate Google policy — do not do it.
  https://developers.googleblog.com/upcoming-security-changes-to-googles-oauth-20-authorization-endpoint-in-embedded-webviews/
- **[inferred]** Workaround for Google-only accounts is *outside* the WebView:
  user sets a Cloudflare password (forgot-password flow where eligible), uses
  cookie import from a desktop browser where they already logged in, or logs
  in via system browser and imports cookies. A Custom Tab/Auth Tab session
  does **not** transfer cookies into the app's WebView profile
  (**[verified]** WebView isolates cookies/sessions from Chrome:
  https://developer.android.com/identity/passkeys/architecture), so "log in in
  Custom Tab then reuse in WebView" is not a route.

### 1.3 2FA: TOTP vs passkey/WebAuthn in WebView

- **[verified]** Cloudflare 2FA options: Mobile App Authentication (TOTP,
  e.g. Google/Microsoft Authenticator), Security Key Authentication (built-in
  authenticator such as Android fingerprint / Touch ID / Windows Hello, or
  external key such as YubiKey over USB/NFC/Bluetooth), Email Authentication,
  plus backup codes. 2FA requires a verified email.
  https://developers.cloudflare.com/fundamentals/user-profiles/2fa/?cf_page=you-can-now-use-google-authenticator%2F
- **[verified]** Android WebView WebAuthn: requires AndroidX WebKit ≥1.12.0 +
  Credential Manager deps, runtime check
  `WebViewFeature.WEB_AUTHENTICATION`, explicit opt-in via
  `WebSettingsCompat.setWebAuthenticationSupport(..., WEB_AUTHENTICATION_SUPPORT_FOR_APP)`,
  and a Digital Asset Links `assetlinks.json` on the *relying-party domain*
  associating that domain with the app's signing certificate. It "works only
  when you control the relying party web domain (first-party web sign-in)";
  for external/third-party IdPs Google says use Auth Tab instead. Conditional
  UI (passkey autofill) is not supported in WebView.
  https://developer.android.com/identity/passkeys/architecture
- **[inferred]** Therefore a third-party multi-account app cannot make
  Cloudflare security-key/passkey 2FA work in its WebView: it cannot publish
  `assetlinks.json` on `dash.cloudflare.com`, and the privileged
  `WEB_AUTHENTICATION_SUPPORT_FOR_BROWSER` mode is for browser apps, not a
  general app entitlement. Enabling the FOR_APP opt-in anyway is harmless but
  will not unlock Cloudflare passkeys; do not advertise it.
- **[inferred]** UX requirement: before/during login, tell users with only
  security-key 2FA to also enable TOTP/email/backup codes, or use cookie
  import. Detect a stuck WebAuthn prompt only heuristically (page URL/timeout)
  — **[unverified]** no documented Dashboard signal for this.

### 1.4 Turnstile / bot-check behaviour

- **[verified]** Turnstile examines client/browser signals to distinguish
  humans from bots, complementing WAF/Bot Management; the widget is loaded
  from `challenges.cloudflare.com` and validated server-side.
  https://developers.cloudflare.com/turnstile/tutorials/integrating-turnstile-waf-and-bot-management/
- **[verified]** Cloudflare's bot/challenge cookies on protected sites include
  `__cf_bm` (Bot Management, expires after 30 min inactivity) and
  `cf_clearance` (proof of challenge passed, `SameSite=None; Secure;
  Partitioned`). These are challenge state, not account session.
  https://developers.cloudflare.com/fundamentals/reference/policies-compliances/cloudflare-cookies/?__hstc=230861184.05b1c26761c5da0b5d0ce9ba8c0bc3af.1496406325284.1496406325284.1496406325284.1&__hssc=230861184.1.1496406325285&__hsfp=80863953&initial_interest=salesforce&course_format=part-time&dci_friends_promotion_source=topbanner&dci_friends_promotion_medium=unpaid&dci_friends_promotion_campaign=referral-2024&dci_friends_promotion_content=german&dci_friends_promotion_term=blank
- **[unverified]** Whether/when the Dashboard login page itself presents
  Turnstile or a managed challenge to a given WebView (IP reputation, UA,
  automation signals, repeated failures) is not documented officially.
  **[inferred]** Expect intermittent, risk-based challenges; an interactive
  human in a real WebView can usually pass a managed challenge, whereas
  scripted form-filling/autofill injection and headless replay raise bot
  scores. Keep JS/DOM storage/cookies enabled, use the default WebView UA,
  do not auto-submit credentials, and let the user solve any challenge
  manually. Repeated failed logins also risk account lock/rate-limit
  (**[unverified]** exact thresholds not published).

---

## 2. API Token / Global API Key

### 2.1 Can they exchange for a Dashboard web session?

- **[inferred — strong]** No. No documented endpoint converts an API token or
  Global API Key into Dashboard session cookies, and the credential model is
  explicitly API-scoped: user tokens (`cfut_…`), account tokens (`cfat_…`),
  Global API Key (`cfk_…`, full user access) are API credentials with
  permission policies, not web-login credentials.
  https://developers.cloudflare.com/fundamentals/api/get-started/token-formats/
  https://developers.cloudflare.com/fundamentals/api/get-started/create-token/
- **[inferred]** Never implement "token-as-login": do not inject a token into
  Dashboard pages, do not fabricate session cookies from it, and do not label
  a token-only import as "logged in". If a future official OAuth/session
  exchange appears, revisit (§6).

### 2.2 Exact capabilities useful for prefill/validation

Base: `https://api.cloudflare.com/client/v4` **[verified via endpoints below]**.
Auth: `Authorization: Bearer <token>` for API tokens; `X-Auth-Email` +
`X-Auth-Key` for Global API Key (**[verified]**, and Cloudflare says prefer
tokens over Global keys).

| Purpose | Endpoint | Notes |
|---|---|---|
| Verify user token | `GET /user/tokens/verify` | **[verified]** Returns token `id` + `status` (`active`); proves validity/expiry, **not** permissions for other endpoints. https://developers.cloudflare.com/fundamentals/api/get-started/token-formats/ |
| Verify account token | `GET /accounts/{account_id}/tokens/verify` | **[verified]** Account-owned tokens verify under the account path and need the account ID up front; using the wrong verify path returns invalid even for a good token **[inferred from the two distinct documented verify surfaces]**. https://developers.cloudflare.com/api/typescript/resources/accounts/subresources/tokens/methods/verify |
| Who am I | `GET /user` | **[verified]** Email, name, memberships/organizations, 2FA-enabled flag; requires `User Details Read` (or Write) for tokens; Global key also accepted. Account tokens cannot use user endpoints **[inferred: user-scoped permission model]**. https://developers.cloudflare.com/api/user/methods/get/ https://developers.cloudflare.com/fundamentals/api/reference/permissions/ |
| Accounts | `GET /accounts` | **[verified]** Accounts the caller owns/has verified access to: `id`, `name`; paginated (`page`, `per_page` ≤50). https://developers.cloudflare.com/api/python/resources/accounts/methods/list |
| Zones | `GET /zones` | **[verified]** Lists/searches zones; requires `Zone Zone Read`; filter by `account.id`/`name`; paginated; >500-account listing not allowed. https://developers.cloudflare.com/api/python/resources/zones/methods/list |
| Memberships | `GET /memberships` | **[verified]** User permission `Memberships Read` exists for a user's account memberships. https://developers.cloudflare.com/fundamentals/api/reference/permissions/ |

- **[verified]** Token creation: user tokens under My Profile > API Tokens,
  account tokens under Manage account > Account API tokens; policies scope
  Account/Zone/User permissions (Read vs Edit); secret shown once.
  https://developers.cloudflare.com/fundamentals/api/get-started/create-token/
- **[inferred]** Prefill flow that is safe for v1: verify → (user token/global
  key) `GET /user` for email/name → `GET /accounts` → optionally
  `GET /zones?account.id=…` for zone names/count. Treat every step as
  best-effort: a narrowly-scoped token may verify `active` yet 403 on
  `/user`, `/accounts`, or `/zones`; surface "token valid, metadata not
  permitted" instead of failing the import. For an account token without a
  known account ID, you cannot even pick the verify URL — ask for account ID
  or fall back to `GET /accounts`/`GET /zones` probing.
- **[inferred]** Security: Global API Key = full user access with no scoping;
  if accepted at all, warn prominently, store in Keystore-backed storage,
  never log, and prefer nudging users to a read-only scoped token
  (`User Details Read` + `Memberships Read` + `Zone Read` is enough for
  prefill). Token import must be clearly separated from WebView session state:
  an account can have token metadata, a web session, both, or neither.

---

## 3. Cookie / session import

### 3.1 Formats to accept

- **[verified]** Netscape `cookies.txt`: one cookie per line, seven
  TAB-separated fields — domain, include-subdomains (TRUE/FALSE), path,
  secure (TRUE/FALSE), expiry (Unix seconds, `0` = session), name, value;
  `#` lines are comments except `#HttpOnly_` prefix marking HttpOnly cookies.
  It has **no** SameSite/Partitioned field, so those attributes are lost.
  https://curl.se/docs/http-cookies.html
- **[inferred]** JSON (Cookie-Editor/EditThisCookie-style array): objects with
  `name`, `value`, `domain`, `path`, `secure`, `httpOnly`, `sameSite`,
  `expirationDate`/`session`, `hostOnly`. No single official schema exists —
  **[unverified]** field spellings vary by exporter; parse leniently, accept
  both `expirationDate` (seconds; some exporters emit ms) and `expires`.
- **[inferred]** Header string: `name=value; name2=value2` (a `Cookie:` header
  value, optionally pasted with the `Cookie:` prefix). Carries no
  domain/path/expiry/flags at all — assume `dash.cloudflare.com`, path `/`,
  Secure, session-or-long expiry chosen by the app, and warn that validity
  can only be proven by navigation.
- **[inferred]** Normalisation for all formats: strip leading dot for host
  matching but preserve domain-cookie vs host-only intent when writing;
  drop already-expired cookies and report the count; keep only
  `cloudflare.com` / `dash.cloudflare.com` (and, for SSO, the IdP/team
  domains present in the file) — importing unrelated domains into the profile
  is a privacy footgun. Preserve `Secure`, `HttpOnly`, `SameSite`, path and
  expiry where the format carries them.

### 3.2 Cloudflare Dashboard key cookies — what is actually known

- **[verified]** Officially documented Cloudflare cookies are product cookies,
  not Dashboard session cookies: `__cf_bm`, `cf_clearance`, `__cflb`, etc.
  (challenge/bot/load-balancer state). Importing only these does **not** log
  anyone in. (URL in §1.4.)
- **[verified]** `CF_Authorization` / `CF_Session` / `CF_AppSession` are
  Cloudflare **Access** cookies (JWT session on `*.cloudflareaccess.com` team
  domain / Access-protected app domain; `CF_Session` is a CSRF token, 4h;
  `CF_AppSession` 24h) — relevant to Dashboard **SSO** flows that pass through
  Access, not proof of a plain email/password Dashboard session.
  https://developers.cloudflare.com/cloudflare-one/access-controls/applications/http-apps/authorization-cookie
- **[unverified]** The actual Dashboard (`dash.cloudflare.com`) authenticated
  session cookie name(s)/domain(s)/lifetime are **not** documented in any
  official source found. Secondary site-scan data shows assorted
  `dash.cloudflare.com` / `.dash.cloudflare.com` cookies (including
  `cf_clearance`, `__cf_bm` on `.dash.cloudflare.com`) but does not identify
  the session cookie authoritatively.
  https://xpaling.com/host/docs.spinhub.okita.dev
- **[inferred]** Design consequence: do **not** hardcode a session-cookie
  allowlist or "required cookie" check. Import the full
  `*.cloudflare.com` set from the file into the target profile, then validate
  empirically (§3.3). Any future hardcoded name must be re-verified on a real
  logged-in browser export and treated as brittle.

### 3.3 Expiry / invalid detection

- **[inferred]** Three layers, in order:
  1. *Static*: parse expiry; all-expired or no `dash.cloudflare.com` cookies
     ⇒ reject with a clear message before touching the profile.
  2. *Write-then-read*: write via the profile's CookieManager (§3.4), `flush()`,
     then read back for the Dashboard URL; missing cookies after write usually
     means domain/path/Secure mismatch.
  3. *Navigation probe*: load the Dashboard account-home URL in that profile;
     landing on a login page (URL contains the login route / login form
     present) ⇒ session invalid/expired/revoked; landing in the account UI ⇒
     valid, and capture displayed email/account name for labelling.
     **[unverified]** Exact redirect URLs/selectors are undocumented and will
     change; keep detection loose (final URL + presence of login form) and
     always offer "open anyway / re-login in this profile".
- **[inferred]** Also handle: session bound to IP/UA/device signals
  (**[unverified]** for Dashboard specifically), server-side revocation
  (password change, "log out everywhere", SSO policy change), and
  challenge cookies (`cf_clearance`) not transferring across devices — a
  fresh bot challenge on first load does not by itself mean the session is
  dead; let the user pass it, then re-probe.
- **[inferred]** Treat imported cookie files as passwords: encrypt at rest,
  never log values, wipe the import buffer, and warn users not to share them.

### 3.4 AndroidX WebKit per-profile CookieManager reality

- **[verified]** Naming correction: the API is `androidx.webkit.Profile`
  (task said "WebViewProfile" — no such public class) managed by
  `ProfileStore`; a WebView is bound with `WebViewCompat.setProfile`.
  https://developer.android.com/reference/androidx/webkit/Profile?authuser=002
  https://developer.android.com/reference/androidx/webkit/ProfileStore
- **[verified]** Each `Profile` has its own `getCookieManager()`,
  `getWebStorage()`, `getGeolocationPermissions()`,
  `getServiceWorkerController()`; data is not shared between profiles.
  Existing `CookieManager.getInstance()` keeps operating on the **Default**
  profile — using it for a named account profile silently writes to the wrong
  jar. Multi-profile API arrived in AndroidX WebKit 1.9.0.
  https://developer.android.com/jetpack/androidx/releases/webkit
- **[verified]** `android.webkit.CookieManager` represents cookies as
  HTTP `Cookie`/`Set-Cookie`-format strings; `setCookie(url, value)` sets a
  single cookie for a URL (same host/path/name replaces), `getCookie(url)`
  returns all cookies for a URL as one string, `flush()` persists to storage.
  https://Developer.android.com/reference/kotlin/android/webkit/CookieManager
- **[inferred]** Import mechanics: obtain the *profile's* CookieManager,
  `setCookie` once per cookie with a URL matching its domain/path and a
  Set-Cookie-style value carrying the preserved attributes, then `flush()`.
  `getCookie` cannot enumerate attributes (no expiry/HttpOnly readback), so
  the app must keep its own import metadata if it wants expiry display.
  HttpOnly cookies can be *written* via CookieManager even though page JS
  cannot read them **[inferred from CookieManager being the native jar API]**.
- **[inferred]** Bind the profile to the WebView **before** first load, and
  use a fresh WebView per account switch; rebinding a live WebView that has
  already loaded Dashboard content risks mixing state.

---

## 4. Email+password programmatic login

- **[unverified]** No official/public documentation of a Dashboard login POST
  endpoint, request schema, CSRF/Turnstile token requirements, or 2FA
  continuation flow was found. Any endpoint observed by inspecting network
  traffic is an internal, undocumented surface.
- **[inferred]** Even if reverse-engineered, it is fragile and hostile to
  automation: Turnstile/bot scoring (§1.4), TOTP/email/security-key 2FA
  branching (§1.3), SSO/social-only accounts with no password, saved-login
  profile changes, and lockout/rate-limit risk from repeated or
  distributed-looking attempts. It also forces the app to handle/store raw
  passwords — a major security and store-policy liability versus letting the
  real login page handle them.
- **Recommendation: do not implement** programmatic credential replay in v1
  or later, unless Cloudflare publishes a supported auth API for this.
  The supported equivalent is interactive WebView login (§1) where the user
  types credentials into Cloudflare's own page; optional *user-triggered*
  autofill from the system credential manager is fine, silent submission is
  not.

---

## 5. AndroidX WebKit MULTI_PROFILE compatibility floor

- **[verified]** Gate everything on
  `WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)`; every
  `ProfileStore`/`Profile` method is `@RequiresFeature(MULTI_PROFILE)` and
  throws `UnsupportedOperationException` if unsupported.
  https://developer.android.com/reference/androidx/webkit/ProfileStore
- **[verified]** Library floor: multi-profile API added in AndroidX WebKit
  **1.9.0**; WebView passkey APIs need **1.12.0+** (moot here, §1.3). Use a
  current 1.x; the library itself works on Android 5+.
  https://developer.android.com/jetpack/androidx/releases/webkit
- **[unverified]** Minimum *WebView APK* version: no official milestone is
  published in the reference docs found; support depends on the device's
  installed WebView provider, independent of Android OS version. Secondary
  reports conflict (e.g. WebView 113 emulator image reportedly lacks it;
  another project claims 119+), so **do not gate on a version number** —
  runtime feature check only, and log the WebView package/version in
  diagnostics.
  https://github.com/theoden8/webspace_app/blob/HEAD/openspec/specs/per-site-containers/spec.md
- **[verified]** Profile lifecycle: `ProfileStore.getInstance()`,
  `getOrCreateProfile(name)`, `getProfile(name)` (null if absent/deleted),
  `getAllProfileNames()` (includes Default), `deleteProfile(name)`.
  https://developer.android.com/reference/androidx/webkit/ProfileStore
- **[verified]** Deletion traps: `deleteProfile` throws
  `IllegalStateException` if living WebViews use the profile **or the profile
  was loaded into memory via `getOrCreateProfile`/`getProfile`** in this
  process; `IllegalArgumentException` for the Default profile; returns
  `false` if it doesn't exist; some data deletion is async/not guaranteed
  flushed to disk on return.
  https://developer.android.com/reference/androidx/webkit/ProfileStore
- **[inferred]** Consequences: (a) account removal often cannot complete
  in-process after the profile was opened — mark "pending deletion", destroy
  WebViews, and retry `deleteProfile` early on next process start before
  loading that profile; (b) never call `getOrCreateProfile` just to check
  existence (it loads/creates and blocks deletion) — use
  `getAllProfileNames()`; (c) profile names are app-chosen strings — use a
  stable opaque ID per account, not the email (PII, rename collisions).
- **[inferred]** Fallback when `MULTI_PROFILE` is unsupported: there is no
  equivalent isolation in a single default jar. Options in order: (1) refuse
  multi-account WebView sessions with a clear "update Android System WebView"
  message while still allowing token-metadata accounts; (2) single-account
  mode on the Default profile. Cookie swap-in/swap-out on the shared jar is
  **[inferred]** unsafe (localStorage/IndexedDB/service workers/cache are not
  swapped) — do not ship it as "isolation".

---

## 6. v1 route decisions

| Route | Decision | Reasons | Later conditions |
|---|---|---|---|
| Interactive WebView login — email+password | **Implement (primary)** | Only documented path to a real Dashboard session in-profile; TOTP/email/backup 2FA work by typing | Keep; monitor Dashboard login changes |
| Interactive WebView login — SSO | **Implement (same WebView, no special code)** | Redirect flow generally stays in WebView; free on all plans | Add IdP-specific guidance only from real failure reports; WebAuthn-only IdPs will fail like §1.3 |
| Social: Google | **Skip / explicitly warn blocked** | **[verified]** Google blocks OAuth in embedded WebView (`disallowed_useragent`); UA spoofing violates policy | Revisit only if Google policy changes; offer password-set + cookie-import alternatives |
| Social: Apple / GitHub | **Allow attempt, no promise** | No verified blanket block; unverified in WebView | Promote/demote based on on-device test matrix |
| 2FA TOTP/email/backup | **Implement via web page** | User-typed codes work in WebView | — |
| 2FA passkey/security-key | **Skip / warn + fallback** | **[verified]** WebView WebAuthn is first-party-domain-only via Digital Asset Links; app doesn't control `dash.cloudflare.com` | Revisit only if Android offers a browser-entitlement path usable by general apps, or Cloudflare changes 2FA |
| Turnstile/bot challenge | **Let user solve manually** | Interactive human in real WebView; automation raises bot score | Never add challenge-solving automation |
| API Token import (user/account) | **Implement as metadata-only** | Verify + `/user` + `/accounts` + `/zones` prefill; **[inferred]** cannot create web session | If Cloudflare ships an official session/OAuth exchange, re-evaluate as login |
| Global API Key import | **Implement metadata-only, with strong warning** (or defer) | Same prefill via `X-Auth-Email`/`X-Auth-Key`, but full-access, unscoped | Prefer steering to scoped read-only token; consider dropping Global key if abuse/support cost appears |
| Token-as-login / cookie fabrication | **Never implement** | No documented exchange; misleading security posture | Only with an official Cloudflare mechanism |
| Cookie import — JSON | **Implement** | Richest attributes (SameSite/HttpOnly/expiry); common exporter format | Lenient schema handling; validate by navigation |
| Cookie import — Netscape `cookies.txt` | **Implement** | Standard curl/yt-dlp format, 7 tab fields + `#HttpOnly_` | Note SameSite loss in UI copy |
| Cookie import — Header string | **Implement (last-resort)** | Easy paste, but no domain/expiry/flags | Assume Dashboard host; navigation probe decides |
| Hardcoded Dashboard session-cookie names | **Skip** | **[unverified]** not officially documented; brittle | Only after verifying on real exports, and keep navigation probe as source of truth |
| Programmatic email+password POST | **Skip** | Undocumented endpoint, Turnstile, 2FA branching, lock risk, raw-password liability | Only if Cloudflare publishes a supported auth API |
| MULTI_PROFILE isolation | **Implement, runtime-gated** | Real per-profile CookieManager/storage; no published WebView version floor | Fallback = token-only + update-WebView prompt; no cookie-swap fake isolation |
| Profile deletion | **Implement with pending-deletion retry** | **[verified]** loaded/live profiles can't be deleted in-process | Retry at next cold start before loading profile |

### Suggested v1 account model (consequence of the above)

- **[inferred]** Each account = one WebView profile (opaque ID) + optional
  token metadata + optional imported-cookie provenance. Session state is
  *probed*, not assumed: `unknown / valid / login-required / challenge`.
- **[inferred]** Onboarding order: (1) WebView login, (2) cookie import,
  (3) token-only (labelled "API only — not logged into Dashboard").

## Key sources (verbatim URLs)

- https://developers.cloudflare.com:8443/fundamentals/account/login/
- https://developers.cloudflare.com/fundamentals/manage-members/dashboard-sso/
- https://developers.cloudflare.com/fundamentals/user-profiles/2fa/?cf_page=you-can-now-use-google-authenticator%2F
- https://developers.cloudflare.com/fundamentals/api/get-started/create-token/
- https://developers.cloudflare.com/fundamentals/api/get-started/token-formats/
- https://developers.cloudflare.com/fundamentals/api/reference/permissions/
- https://developers.cloudflare.com/api/user/methods/get/
- https://developers.cloudflare.com/api/python/resources/accounts/methods/list
- https://developers.cloudflare.com/api/python/resources/zones/methods/list
- https://developers.cloudflare.com/api/typescript/resources/accounts/subresources/tokens/methods/verify
- https://developers.cloudflare.com/cloudflare-one/access-controls/applications/http-apps/authorization-cookie
- https://developers.cloudflare.com/turnstile/tutorials/integrating-turnstile-waf-and-bot-management/
- https://developer.android.com/identity/passkeys/architecture
- https://developers.googleblog.com/upcoming-security-changes-to-googles-oauth-20-authorization-endpoint-in-embedded-webviews/
- https://developer.android.com/reference/androidx/webkit/ProfileStore
- https://developer.android.com/reference/androidx/webkit/Profile?authuser=002
- https://developer.android.com/jetpack/androidx/releases/webkit
- https://Developer.android.com/reference/kotlin/android/webkit/CookieManager
- https://curl.se/docs/http-cookies.html
