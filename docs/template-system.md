# Template system (cf-multi v0.7.0 core, v0.7.2 host+hardening)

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

## Host wiring (v0.7.2)

- Settings > 外观 > 界面模板 opens `TemplateSettingsPage`: status
  (builtin/custom id, source host only, SHA-256 prefix, pin/signature
  state), https URL + optional SHA-256 pin + optional Ed25519 key/sig,
  paste-HTML import, stage -> isolated preview with report -> explicit
  hash-bound enable (`previewBound()` / `enableStaged(expectedSha256)`,
  preview and enable are the same bytes or enable refuses), discard,
  rollback to builtin. Fetch runs off the UI thread; errors are
  category-mapped, URL query/path/body never displayed or logged.
- Resources page: enabled custom template renders in a native-chrome
  主题模板 card above the quota dashboard (label + id/sha + 使用内置
  always reachable), data refilled on account switch / window change /
  new usage. Render failure or watchdog timeout hides the WebView and
  falls back to the built-in dashboard, which is always present.
- Renderer watchdog: 3s load timeout, main-frame error and
  render-process-gone are failures with constant reason codes;
  `shouldInterceptRequest` blocks all network — sole exception is
  sanitizer-allowed inline `data:image/(png|jpeg|gif|webp);base64`
  (no network; blocking it would remove template images).

## Hardening re-review (v0.7.2)

- Encoding: BOM (UTF-8/16/32), NUL/C0/DEL/C1, UTF-7 sequences rejected
  at validate; strict UTF-8 rejects overlong/surrogate; render strips
  bidi/control chars as depth defense.
- Entities/CSS escapes decoded/unescaped BEFORE checks (semicolon-less
  and legacy entities, `\75rl(`, `expr/**/ession`, `@\69mport`,
  escaped properties/position values); double-encoding decodes once and
  re-escapes; CSS values escaping to structural chars rejected.
- Placeholder second-injection inert: values never re-scanned, never in
  attributes/style.
- Fetch: private/loopback/link-local/reserved IP literal hosts rejected
  in all forms (dotted, short, decimal, hex, octal, IPv6 incl.
  v4-mapped/NAT64/6to4), localhost/.local rejected, redirect hops fully
  re-validated; transport resolves host pre-connect and rejects any
  non-public address (DNS rebinding). Residual TOCTOU: URLConnection
  re-resolves at connect; pinning the IP would break TLS SNI/cert
  validation, so TTL-0 rebinding between check and connect is not
  fully excluded — sanitizer + preview + explicit enable bound impact.
- DoS caps: nodes 5000, depth 64, attrs/tag 32, attr/style/data-image
  lengths, text, placeholders 512, CSS rules/declarations/selector,
  @media nesting 4; excess stripped/truncated into `TemplateReport.limits`.
- Storage: load/save fully re-validate (size/encoding/pin/sha/id/source
  URL), tamper fails closed to builtin; stored JSON size-capped.
- Compatibility notes: data:image base64 must be canonical (no folded
  whitespace); hrefs to credentialed/private-IP https are stripped;
  literal `+ADw`-like text may false-positive the UTF-7 guard.

## Completion slice (samples / reference / update / files)

Usability completion on top of the v0.7.2 host; **no security hard
line changed** (zero-JS allowlist sanitizer, isolated WebView with
JS/file off and no bridge, no secret placeholder keys,
preview/enable same-bytes hash-bound, https + SSRF fetch guards all
unchanged; stored format `templates.v1` unchanged).

- **Built-in samples** (`SAMPLE_TEMPLATES`, 简洁用量卡 / 深色仪表盘）:
  one tap stages + previews, explicit 启用此模板 still enables —
  samples run the exact fetch/paste path (`validateBody` → stage →
  preview → hash-bound enable) and must sanitize clean (test-pinned).
  Per-sample state is shown （已启用 / 预览中）. Enabling a sample then
  exporting it gives users a starting file for their own theme.
- **Placeholder reference** in settings: generated from
  `TemplatePlaceholderCatalog` (key + meaning + text/number), tap a
  row to copy `{{key}}`. A test pins catalog keys == 
  `TemplateData.ALLOWED_KEYS` exactly, so the list cannot drift or
  advertise a secret key.
- **Error states with retry**: fetch/paste/file/update failures keep
  all drafts (URL included) and the error card offers 重试 re-running
  the same action. Preview watchdog failures now surface the reason
  （渲染超时 / 页面加载错误 / 渲染进程已退出）, block enable, and offer
  重新渲染预览 in a fresh WebView. Rejection copy covers local/
  non-public hosts, control/BOM/UTF-7, file type/unreadable, network
  failure — still category-mapped, never echoing URL/body/exception.
- **Update check**: for a stored template with an https source,
  检查模板更新 re-fetches the same source through the same fetch
  policy and compares SHA-256 (`TemplateUpdateChecker`). Same bytes
  = 已是最新； different bytes are staged as a new preview and
  **never auto-enabled** — the enabled template is untouched until
  preview + explicit enable. The old pin/signature is not re-applied
  (changed bytes would always fail it); when the stored template was
  pinned/signed the UI warns the new bytes carry neither and shows
  the new hash. Local templates state plainly they have no update
  source.
- **File import/export (SAF)**: 从文件导入 picks `.html/.htm/.txt`
  (≤256KB; extension/MIME guards in `TemplateFileImport`, then the
  same `validateBody` + sanitize + preview + explicit enable;
  pin/signature drafts apply as with paste). 导出模板文件 writes the
  stored custom HTML byte-exact (`cf-template-<sha12>.html`), so
  re-import reproduces the identical SHA-256 (round-trip test).
  **Host requirement:** the settings page launches SAF itself and
  exposes `TemplateSettingsPage.onActivityResult(...)`; the host
  Activity must forward `onActivityResult` to it (VaultPage pattern)
  or picker results never arrive. Request codes `0xCF06/0xCF07`.
- **Enable/disable/rollback states**: status block distinguishes
  内置使用中 / 自定义已启用 / 已保存未启用； 使用内置模板（停用自定义）
  keeps the custom template stored, and 重新预览并启用 re-stages it
  through preview (no bypass of hash-bound enable).
- **Resources card**: native chrome now reads 主题模板 · 自定义已启用
  with `id · 来源host/内置样例「…」/本地导入 · SHA-256 … · 隔离渲染`
  (`templateSourceLabel`, host only) and the 使用内置 escape hatch
  unchanged.
