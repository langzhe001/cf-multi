# MCP relay protocol (main side <-> phone, E2E over a relay)

Status: **protocol design + phone-side settings UI landed; relay Worker,
main-side connector, E2E crypto counterpart, and relay client are
main-side TODO** (see §9). Nothing in this document claims those pieces
exist yet. The phone-side settings page is
`app/src/main/kotlin/io/github/cfmulti/cf_multi/mcp/McpSettingsPage.kt`;
its seams (`McpConnectionStateUi` provider, pairing provider,
`McpAuditLogGateway`, `McpFingerprintConfirm`, `showWriteConfirm`) are
the contract the remaining slices plug into.

## 1. Purpose and actors

The main side (lz's Muse / connector) needs Cloudflare operations
executed with the per-account credentials that live only on the phone
in CF Multi. The phone therefore acts as the execution endpoint: it
receives an end-to-end-encrypted request through an untrusted relay,
asks the user to confirm writes, calls the official Cloudflare MCP
server with the selected account's token, and returns the result
end-to-end-encrypted. Tokens never leave the phone.

| Actor | Role | Trusted with |
|---|---|---|
| Phone (CF Multi) | Holds account tokens (vault), confirms writes, executes, audits | Everything |
| Main side (connector / Muse) | Originates requests, holds its own E2E identity key | Request contents it creates; results |
| Relay (Worker) | Store-and-forward mailbox between the two | Ciphertext + connection metadata only |
| Official Cloudflare MCP | Executes the actual Cloudflare API operation | The one operation + the account token presented to it |

## 2. Official Cloudflare MCP (verified facts)

Verified 2027-01-01 against `github.com/cloudflare/mcp`:

- Endpoint: `https://mcp.cloudflare.com/mcp`
- Auth: bearer token (`Authorization: Bearer <token>`), i.e. the
  selected account's Cloudflare API token, presented by the phone at
  call time and never relayed.
- Code-mode tools: `docs`, `search`, `execute`, `whoami`.
  `docs`/`search`/`whoami` are read-only. `execute` runs code that
  calls the Cloudflare API and is therefore a write-capable tool:
  every `execute` request goes through §7 confirmation, and an
  `execute` request with no declared operation is treated as
  high-risk (fail closed, implemented in `McpHighRiskMatcher`).

The phone must not run arbitrary main-side-supplied code through
`execute`. The request carries a **structured declared operation**
(method, path, body); the phone generates the `execute` code itself
from that declaration. This is what makes high-risk classification
and the confirmation dialog meaningful: what the user confirms is
exactly what runs. (Code generation itself is a TODO slice, §9.)

## 3. Transport and relay envelope

Transport: HTTPS long-poll or WSS to the user-configured relay
address. The settings UI accepts only `https://` / `wss://` URLs
without userinfo (`McpSettingsValidation.isValidRelayUrl`); plain
http/ws are refused because they would expose the relay key and
metadata.

Relay authentication is a bearer relay key, entered on the phone and
stored only inside the encrypted `mcp.v1` KV payload (§8). The relay
key authenticates a mailbox; it is **not** an E2E key and knowing it
must not decrypt anything.

Each relay message is a JSON envelope; the relay routes and expires
it without being able to read `ciphertext`:

```json
{
  "v": 1,
  "id": "01J...ULID-or-uuid",
  "from": "main",
  "to": "phone",
  "ts": 1798765432000,
  "ttlSeconds": 300,
  "nonce": "<base64, unique per message>",
  "ciphertext": "<base64, E2E-encrypted inner message>"
}
```

Relay rules (Worker TODO, §9):

- Authenticate every poll/post with the relay key; separate mailboxes
  per direction (`main->phone`, `phone->main`).
- Enforce `ttlSeconds` (drop expired, cap at e.g. 900), a per-mailbox
  size/count cap, and rate limits; return `429` rather than queueing
  unboundedly.
- Never log ciphertext bodies beyond size/timing needed for abuse
  control. Metadata (timing, sizes, IPs) is visible to the relay by
  design — see §6.
- Delivery is at-least-once; both endpoints deduplicate by `id`.

## 4. End-to-end encryption and pairing

Pairing is out-of-band and manual, mirroring the settings UI:

1. Each side generates a long-term identity keypair. The phone's
   private key never leaves the phone (Keystore-backed where the
   platform allows; exact primitive choice is §9 TODO).
2. The user copies the phone's public key to the main side and pastes
   the main side's public key into the phone
   (设置 → MCP 中继 → 主号公钥； stored in `mcp.v1` as pasted, base64
   or hex).
3. Both sides display the **fingerprint**: SHA-256 of the raw
   public-key bytes, uppercase hex in 4-character groups
   (`McpKeyFingerprint`, e.g. `9F2A 41C0 …`). The user compares both
   strings character-for-character before enabling the relay. A
   mismatch means the wrong key was pasted or substituted — do not
   enable.
4. Re-pasting a different main key re-pins it and must be treated as
   a new pairing (fingerprint re-check, audit entry). Clearing the
   main key disables the relay immediately (implemented in the UI).

Session/message crypto (to be pinned down by the crypto slice, §9;
the shape both sides must implement):

- X25519 ECDH between the two identity keys (or ephemeral keys signed
  by the identity keys if forward secrecy is added), HKDF-SHA256 with
  a protocol label (`cf-multi/mcp-relay/v1`) and both public keys as
  context, then AES-256-GCM (Android-native) or ChaCha20-Poly1305 —
  one AEAD, chosen once, no negotiation/downgrade.
- Per-message random nonce, never reused under the same key; the
  envelope fields `v/id/from/to/ts` are AEAD associated data so a
  relay cannot re-route, replay into the other direction, or extend
  timestamps undetected.
- Replay defence: reject messages older than the TTL window, reject
  duplicate `id`s, and require monotonically increasing per-direction
  sequence numbers inside the plaintext.
- Algorithm agility is by envelope `v` only; unknown `v` is rejected,
  never best-effort parsed.

## 5. Inner messages (plaintext, inside the AEAD)

```json
{ "type": "request",  "seq": 42, "requestId": "...",
  "accountRef": "<phone-local account id or label>",
  "tool": "execute",
  "operation": { "method": "PUT",
                 "path": "/zones/<zone-id>/dns_records/<record-id>",
                 "body": { } },
  "summary": "更新 example.com 的 A 记录" }
{ "type": "response", "seq": 7, "requestId": "...",
  "ok": true, "result": { } }
{ "type": "error",    "seq": 8, "requestId": "...",
  "code": "rejected_by_user | high_risk_unconfirmed | unknown_account |
           tool_error | expired | malformed",
  "message": "<secret-free, user-presentable>" }
{ "type": "ping" }  { "type": "pong", "state": "connected" }
```

Rules:

- `accountRef` names a phone-local account; the main side never sees
  tokens, cookies, or vault contents. Unknown account → `error`,
  never a guess at a "default" account.
- `summary` is shown verbatim in the confirmation dialog and audit
  log: secret-free, no request bodies with credentials, ≤500 chars
  displayed.
- Read tools (`docs`/`search`/`whoami`) may execute without a dialog.
  `execute` always confirms (§7). A request whose declared operation
  does not match what would run is `malformed` — by construction the
  phone generates the code from the declaration (§2), so there is no
  second, undeclared operation.
- Responses carry the MCP result (or a redacted projection of it);
  error messages must not echo tokens or Authorization headers.

## 6. Security model

Assets: per-account Cloudflare tokens and cookies (phone vault),
request/result contents, the fact/timing of operations.

| Threat | Mitigation |
|---|---|
| Relay compromise / curious relay operator | E2E AEAD (§4); relay sees ciphertext + metadata only. Relay key ≠ decryption key. |
| Network attacker | https/wss only (UI-enforced); AEAD + associated data; replay window + dedup + sequence numbers. |
| Main-side compromise | Phone-side confirmation for every write; high-risk needs fingerprint; default OFF; audit log on the phone. A compromised main side can *ask*, it cannot silently *do*. |
| Wrong/substituted pairing key | Manual paste + fingerprint comparison on both sides before enabling; re-pin = new pairing. |
| Phone theft | Existing vault lock / device credential; high-risk fingerprint gate; relay toggle can be left off. |
| Token exfiltration via `execute` | Phone generates execute code from the structured declaration; arbitrary code is never accepted (§2). Token is presented only to `mcp.cloudflare.com`. |
| Downgrade / version confusion | Single AEAD per `v`; unknown `v` rejected; no plaintext fallback anywhere (storage or wire). |
| Metadata leakage | Accepted residual: relay sees timing/sizes/IPs. Mitigation is operational (self-host the relay, leave the toggle off when unused). |

Fail-closed defaults, all implemented phone-side today: relay toggle
default **off**; enabling is blocked until relay address + relay key
+ main public key are all present; clearing the relay key or main
public key disables the relay; unreadable `mcp.v1` settings show an
error and are never overwritten with defaults; high-risk confirmation
without a wired fingerprint gate cannot be approved; dismissing a
confirmation dialog rejects the request.

## 7. Write confirmation and high-risk policy

Every `execute` (write) request shows a confirmation dialog on the
phone (`McpWriteConfirmDialog`): account, tool, declared
method + path, and summary. Cancel, dismiss, or timeout = reject.

High-risk writes additionally get a red banner, a red confirm button
（指纹确认后执行）, and must pass the fingerprint / device-credential
gate (`McpFingerprintConfirm`, adapted by the coordinator from the
vault unlock gate). Fingerprint failure rejects.

Classification (`McpHighRiskMatcher`, user-editable list in settings):

- Pattern format `METHOD /path/glob` (`*` = any characters, `?` = one;
  bare `/path/glob` matches any method; query strings ignored).
- Built-in floor, not removable: **every DELETE is high-risk**, and
  `execute` with no declared method/path is high-risk.
- Defaults cover cache purge, DNS record changes, API-token
  create/update, Worker script/route changes, KV value writes, D1
  queries, and R2 bucket writes (see
  `McpSettings.DEFAULT_HIGH_RISK_PATTERNS`).
- The relay/crypto slice may flag a request high-risk explicitly;
  that can raise the level, never lower it below the floor/list.

## 8. Phone-side storage

All relay settings live in one encrypted KV value, key **`mcp.v1`**
(`cf-multi/mcp.v1.enc`, same Keystore envelope and fail-closed
`EncryptedFileKvStore` as accounts/settings/vault; no plaintext
fallback). Payload (`McpSettings.toJson`):

```json
{ "version": 1, "enabled": false, "relayUrl": "", "relayKey": "",
  "mainPublicKey": "", "highRiskPatterns": ["POST /zones/*/purge_cache"],
  "auditRetentionDays": 30 }
```

The relay key is never rendered back (the row shows only
已设置（加密保存，不显示明文）), never copied, and never appears in
snackbars, dialogs, exports, or exception text. Audit entries
(timestamp, account label, tool, summary, outcome, high-risk flag)
are owned by the audit slice behind `McpAuditLogGateway`; the page
views the latest 50, exports tab-separated text
(`McpAuditExport`), and offers 7/30/90/180-day retention (default
30), pruning on change. Audit summaries follow the same secret-free
rule as §5.

## 9. Main-side TODO (not yet built)

1. **Relay Worker**: mailbox store-and-forward per §3 (relay-key auth,
   TTL, caps, rate limits, no body logging), plus deployment docs so
   the user can self-host and paste the address/key into the phone.
2. **Main-side connector + E2E counterpart**: identity keypair,
   pairing UI showing its public key + fingerprint, paste/pin of the
   phone key, AEAD per §4 (primitive choice pinned jointly with the
   phone crypto slice), request origination with structured declared
   operations, response/error handling, dedup/sequence tracking.
3. **Phone relay client + crypto slice**: long-poll/WSS client feeding
   `McpConnectionStateUi`, identity key generation/storage feeding
   the pairing provider, decrypt → `showWriteConfirm` → execute →
   encrypt response; audit-log storage behind `McpAuditLogGateway`.
4. **Structured operation → `execute` code generation** on the phone
   (§2), including result redaction and `whoami` account sanity
   checks before writes.
5. **Coordinator wiring**: Settings entry row → `McpSettingsPage`,
   SAF export for the audit log, fingerprint-gate adapter, and
   start/stop of the relay client on toggle/config changes (sketch in
   the `McpSettingsPage.kt` header).
6. **Interop tests**: fixed test vectors for fingerprint, HKDF, and
   AEAD envelope shared by both sides; replay/expiry negative tests;
   high-risk classification table tests against §7.
