# Template system (Slice D, cf-multi v0.7.0)

WordPress-style swappable UI templates: **pure HTML+CSS, zero JavaScript**,
fetchable over https, previewed before enabling, with a built-in fallback.
Code: `ui/template/TemplateSystem.kt` (pure JVM logic) +
`ui/template/TemplateWebView.kt` (isolated renderer). Tests:
`app/src/test/.../ui/TemplateSystemTest.kt` (28 attack-vector cases).

## Architecture

```
URL / paste ──> TemplateFetcher ──> TemplateCandidate ──> TemplateManager.stage()
 https only     size cap 256KB       id, sha256,            │
 redirects      content-type         pin/sig status         ├─ preview(data)  (no state change)
 re-validated   SHA-256 pin?                                └─ enableStaged() (explicit user action)
 Ed25519 sig?                                                     │ persist templates.v1 (encrypted KV)
                                                                  v
TemplateData (allowlist) ──> TemplateSanitizer.render() ──> TemplateWebViewFactory
 note/email/cfId/numbers     allowlist re-emit + CSP          JS off, no bridge,
 escaped, text nodes only    + TemplateReport                nav blocked, no file access
```

Lifecycle rule: **staging and previewing never change the enabled
template.** Only `enableStaged()` (wired to an explicit user tap) persists.
`rollbackToBuiltin()` disables the custom template but keeps it stored.
Any render failure of the enabled custom template falls back to the
built-in template for that render and reports `usedFallback=true`.

## Trust boundaries

| Input | Trust | Handling |
|---|---|---|
| Template HTML/CSS (even user-supplied URL) | **Untrusted** — third-party theme galleries are the point | Allowlist re-emission; raw source never reaches the WebView |
| Placeholder values (note/email/…) | Semi-trusted local data | HTML-escaped, text nodes only, single-pass (values containing `{{…}}` are inert) |
| Template host | Untrusted network | https only, no credentials/cookies/headers sent, redirect hops re-validated, 5s/10s timeouts |
| Stored state `templates.v1` | Encrypted KV, still verified | Body must re-hash to stored SHA-256; corrupt/tampered → built-in (fail closed) |

There is **no placeholder key** for tokens, cookies, passwords, file paths
or native bridges. `{{token}}` renders empty and appears in the preview
report as an unknown placeholder. Quota keys must be plain numbers or the
value is dropped before rendering.

## Sanitizer decisions

- **Allowlist, not blocklist.** Tags/attributes/CSS properties not listed
  are stripped. `script/iframe/object/embed/form/input/svg/math/video/…`
  drop with their subtree; unknown tags unwrap (children kept).
- `<style>` is kept only after CSS sanitization; blocks merge into one.
  `<link>`, `<meta>` (incl. refresh), `<base>`, `<title>` are dropped —
  the emitted document supplies its own head and
  `Content-Security-Policy: default-src 'none'; img-src data:;
  style-src 'unsafe-inline'; base-uri 'none'; form-action 'none'`.
- Event attributes (`on*`), `srcdoc`, `formaction`, `xlink:href`, `xmlns`,
  `data-*`, `srcset`: never allowlisted, always stripped. Attribute values
  are entity-decoded **before** checks, so `java&#115;cript:` and
  `java&Tab;script:` cannot slip past the scheme check.
- `<a href>`: `https://` and `#fragment` only, `rel="noopener noreferrer"`
  added; navigation is blocked in the WebView regardless.
- `<img src>` / CSS `url()`: **`data:image/(png|jpeg|gif|webp);base64,…`
  only.** Remote images are banned — they are a tracking/exfiltration
  channel (placeholder values could be encoded into a request URL) and
  templates must render deterministically offline. SVG data URIs are
  banned (script-capable in some contexts).
- Placeholders substitute in **text nodes only**, never inside attribute
  values (an attribute containing `{{` is stripped whole), so a value can
  never break out into an attribute or URL.
- Output is re-nested by construction; malformed templates still produce
  well-formed documents.

## CSS decisions

- Property allowlist (~70 visual properties). `z-index` dropped;
  `position:fixed/sticky` rewritten to `static` (UI-redress mitigation —
  a template must not overlay app chrome or fake native UI).
- At-rules: only `@media` survives (query charset-checked, inner rules
  sanitized recursively). `@import`, `@font-face` (external font fetch),
  `@charset`, `@namespace`, `@keyframes` are stripped. Keyframes are a
  deliberate v1 omission: animation is cosmetic, and keyframe bodies
  complicate the allowlist; revisit if themes need it.
- Values rejected on `expression(`, `javascript:`/`vbscript:`, `behavior`,
  `-moz-binding`, any non-data-image `url(`, or markup breakouts.
  `!important` is allowed (themes legitimately override) but stripped
  before value checks so it cannot hide constructs.

## Fetch, pinning, signatures

- https only — initial URL **and every redirect hop** (max 3); URLs with
  embedded credentials or fragments rejected; content-type must be
  `text/html` / `text/plain` / `application/xhtml+xml` when present;
  body capped at 256KB while streaming; strict UTF-8 decode.
- **SHA-256 pin (optional):** if the user supplies a pin, mismatch rejects
  the candidate before staging. The candidate's own hash is always
  computed, shown at preview, and re-verified on enable and on every load
  from storage.
- **Ed25519 signature (optional):** base64 X.509 public key + base64
  signature over the raw body bytes, verified with `java.security`.
  Tradeoff: optional means a compromised host can serve a *different*
  template to a user who neither pinned nor verified — but that template
  still passes through the sanitizer, preview, and explicit enable, and
  can only restyle its own sandboxed surface. Pinning/signature protect
  *identity of the theme*, not app safety; app safety does not depend on
  them. Making them mandatory would kill the theme-gallery use case.
- The fetch sends **no cookies, no Authorization, no account headers**.

## Renderer tradeoff: isolated WebView vs native parser

Chosen: sanitizer → safe HTML string → dedicated WebView with JavaScript
off, file/content access off, DOM storage off, no JS bridge, all
navigation blocked, network loads blocked, null base URL.

A native HTML/CSS parser would remove the WebView attack surface but
cannot realistically cover theme-grade CSS (flex/grid/media queries);
themes would break unpredictably. With JS off and no bridge, the WebView
is a layout engine for inert markup; residual risk is parser/layout CVEs
in the WebView itself (see below), mitigated by CSP + network-off +
no-origin (null base) so even a renderer bug has nothing to reach:
no cookies for this WebView, no file access, no app data in scope beyond
the allowlisted display values already visible on screen.

## Threat model / residuals

- **Script execution:** no JS in templates (sanitizer), JS disabled in
  WebView, CSP `default-src 'none'`. Three independent layers.
- **Data exfiltration:** no remote subresources (sanitizer + CSP +
  `blockNetworkLoads`), placeholders text-only, no secret keys exist.
  CSS-based exfiltration (attribute-selector + background URL) needs a
  remote URL — banned; data-image URLs cannot leave the device.
- **UI redress / phishing lookalike:** template paints only inside its
  own WebView bounds; `position:fixed`/`z-index` neutralized; forms and
  inputs are stripped so a template cannot collect credentials; links
  cannot navigate. Residual: a template can still *draw* a fake-looking
  card inside its area — preview-before-enable and the report are the
  user-facing mitigation; hosts should frame the template area with
  native chrome identifying it as a theme surface.
- **WebView parser CVEs:** accepted residual (see tradeoff). Keep
  `safeBrowsingEnabled`, rely on system WebView updates.
- **Resource exhaustion:** 256KB source cap, 128KB CSS cap, value length
  caps. Residual: pathological CSS layout cost is bounded by the cap;
  host should render preview off the critical path.
- **Theme identity:** unpinned fetch trusts TLS + host at fetch time;
  stored copy is hash-verified thereafter, so later host compromise does
  not silently change an enabled theme (no auto-update path exists).

## Wiring TODO (integration slices)

Not wired in Slice D to avoid conflicts with in-progress
ResourcesPage/MainActivity/AccountList work. To integrate:

1. Settings entry (new isolated file or SettingsPage edit by owner):
   URL field + optional SHA-256 pin field → `TemplateFetcher.fetch(url,
   HttpsTemplateTransport(), pin)` → `manager.stage(candidate)` →
   preview screen (`TemplateWebViewFactory` + `manager.preview(sample)`)
   showing `TemplateReport` (stripped items, unknown placeholders, hash,
   signature status) → Enable / Discard buttons →
   `enableStaged()` / `discardStaged()`; "Use built-in" →
   `rollbackToBuiltin()`.
2. Resources/account surface: build `TemplateData.from(mapOf("note" to …,
   "email" to …, "cfId" to …, "workersUsed" to …, …))`, render via
   `manager.renderEnabled(data)`, host the WebView from
   `TemplateWebViewFactory.create(context)` inside native chrome that
   labels it as a theme surface. Surface `usedFallback` in logs/UI.
3. Fetch must run off the UI thread (transport is blocking).
4. Paste/import path (optional): `TemplateFetcher.validateBody(bytes, null,
   pin, key, sig)` then same stage/preview/enable flow.
5. Do **not** add placeholder keys for secrets or bridges; extending
   `TemplateData.ALLOWED_KEYS` requires a security review note here.
