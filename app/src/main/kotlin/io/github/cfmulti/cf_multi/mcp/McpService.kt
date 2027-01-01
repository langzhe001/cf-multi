package io.github.cfmulti.cf_multi.mcp

import io.github.cfmulti.cf_multi.core.Account
import io.github.cfmulti.cf_multi.core.KvStore
import io.github.cfmulti.cf_multi.core.MiniJson
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

/**
 * Coordinator glue: relay WS -> E2E open -> classify -> confirm
 * (writes) -> local official MCP call -> audit -> E2E seal -> relay.
 * Relay only ever sees the sealed envelope JSON. Credentials are read
 * from tokens.v1 at call time and never enter payloads, audit or logs.
 */
class McpService(
    private val kv: KvStore,
    private val settingsStore: McpSettingsStore,
    private val accounts: () -> List<Account>,
    private val tokenFor: (String) -> String?,
    private val confirmWrite: (McpToolCall, McpClassification, (Boolean) -> Unit) -> Unit,
    private val onStateChanged: () -> Unit = {},
) {
    @Volatile var state: McpConnectionStateUi = McpConnectionStateUi.DISCONNECTED
        private set
    private var client: McpRelayClient? = null
    private val executor = Executors.newSingleThreadExecutor()
    private val identity = McpKeystoreIdentity()
    private var sessionKey: ByteArray? = null
    private val outCounter = AtomicLong(loadCounter("mcp.outCounter"))
    private val replay = ReplayGuard(initialCounter = loadCounter("mcp.inCounter"))
    val audit: McpAuditLog = McpAuditLog().also { log ->
        kv.read(AUDIT_KEY)?.let { runCatching {
            McpAuditLog.decode(it).list().forEach(log::add) } }
    }
    @Volatile private var defaultAccountId: String? = null

    private fun loadCounter(k: String): Long =
        kv.read(k)?.toLongOrNull() ?: -1L

    fun pairingInfo(): McpPairingInfoUi = try {
        if (identity.isAvailable()) McpPairingInfoUi(
            localPublicKey = identity.pairingCode(),
            localFingerprint = identity.fingerprint())
        else McpPairingInfoUi()
    } catch (e: Exception) { McpPairingInfoUi() }

    @Synchronized fun start() {
        stop()
        val s = settingsStore.settings
        if (!s.enabled || !s.isConfigured) { setState(
            if (s.enabled) McpConnectionStateUi.NOT_CONFIGURED
            else McpConnectionStateUi.DISABLED); return }
        try {
            val peer = McpCrypto.decodePairingCode(s.mainPublicKey)
            val secret = identity.ecdh(peer)
            sessionKey = McpCrypto.deriveSessionKey(secret)
            McpCrypto.wipe(secret)
        } catch (e: Exception) { setState(McpConnectionStateUi.ERROR); return }
        val url = if (s.relayUrl.startsWith("https://"))
            "wss://" + s.relayUrl.removePrefix("https://") else s.relayUrl
        setState(McpConnectionStateUi.CONNECTING)
        client = McpRelayClient(
            McpRelayConfig(url, mapOf("Authorization" to "Bearer ${s.relayKey}")),
            object : McpRelayListener {
                override fun onOpen(a: Int) = setState(McpConnectionStateUi.CONNECTED)
                override fun onText(text: String) { executor.execute { handle(text) } }
                override fun onClosed(c: Int, r: String, remote: Boolean) =
                    setState(McpConnectionStateUi.DISCONNECTED)
                override fun onError(e: Throwable) = setState(McpConnectionStateUi.ERROR)
            }).also { it.start() }
    }

    @Synchronized fun stop() {
        client?.stop(); client = null
        sessionKey?.let { McpCrypto.wipe(it) }; sessionKey = null
        if (state != McpConnectionStateUi.DISABLED)
            setState(McpConnectionStateUi.DISCONNECTED)
    }

    private fun setState(s: McpConnectionStateUi) { state = s; onStateChanged() }

    private fun handle(envelopeJson: String) {
        val key = sessionKey ?: return
        val plain = try {
            val m = MiniJson.parseObject(envelopeJson)
            val msg = SealedMessage(
                m["routingId"] as String,
                (m["counter"] as Number).toLong(),
                (m["ts"] as Number).toLong(),
                b64decode(m["nonce"] as String),
                b64decode(m["ciphertext"] as String))
            McpCrypto.open(key, msg, replay, System.currentTimeMillis())
        } catch (e: Exception) { return } // fail closed, no oracle reply
        kv.write("mcp.inCounter", replay.lastAcceptedCounter.toString())
        val req = try { MiniJson.parseObject(String(plain, Charsets.UTF_8)) }
            catch (e: Exception) { return }
        val id = req["id"]?.toString() ?: return
        val tool = req["tool"] as? String ?: return
        @Suppress("UNCHECKED_CAST")
        val args = (req["arguments"] as? Map<String, Any?>) ?: emptyMap()
        dispatch(id, McpToolCall(tool, args))
    }

    private fun dispatch(id: String, call: McpToolCall) {
        val started = System.currentTimeMillis()
        val classification = McpToolClassifier().classify(call)
        fun finish(decision: McpAuditDecision, outcome: McpAuditOutcome,
                   result: Any?, label: String? = null) {
            audit.add(McpAuditEntry.fromCall(call, classification, decision,
                outcome, label, result?.toString(), null,
                System.currentTimeMillis() - started))
            kv.write(AUDIT_KEY, audit.encode())
            reply(id, outcome == McpAuditOutcome.SUCCESS, result)
        }
        when (call.name) {
            "list_accounts" -> finish(McpAuditDecision.AUTO_ALLOWED,
                McpAuditOutcome.SUCCESS, accounts().map { linkedMapOf(
                    "account" to it.id, "note" to it.displayName,
                    "cloudflareAccountId" to it.cloudflareAccountId,
                    "emailHint" to it.email?.let { e ->
                        e.substringBefore('@').take(2) + "***@" +
                            e.substringAfter('@', "") }) })
            "switch_default" -> {
                val target = call.arguments["account"] as? String
                if (accounts().any { it.id == target }) {
                    defaultAccountId = target
                    finish(McpAuditDecision.AUTO_ALLOWED,
                        McpAuditOutcome.SUCCESS, mapOf("default" to target))
                } else finish(McpAuditDecision.AUTO_ALLOWED,
                    McpAuditOutcome.ERROR, mapOf("error" to "unknown account"))
            }
            else -> {
                val accountId = (call.arguments["account"] as? String)
                    ?: defaultAccountId
                val account = accounts().firstOrNull { it.id == accountId }
                if (account == null) {
                    finish(McpAuditDecision.AUTO_ALLOWED,
                        McpAuditOutcome.ERROR,
                        mapOf("error" to "account required/unknown")); return
                }
                val run = {
                    val token = tokenFor(account.id)
                    if (token == null) finish(McpAuditDecision.USER_CONFIRMED,
                        McpAuditOutcome.ERROR,
                        mapOf("error" to "no saved token for account"),
                        account.displayName)
                    else try {
                        val client = CloudflareMcpClient({ token })
                        client.initialize()
                        val r = client.callTool(call)
                        finish(if (classification.isReadOnly)
                            McpAuditDecision.AUTO_ALLOWED
                            else McpAuditDecision.USER_CONFIRMED,
                            if (r.isError) McpAuditOutcome.ERROR
                            else McpAuditOutcome.SUCCESS,
                            mapOf("text" to r.text, "truncated" to r.truncated),
                            account.displayName)
                    } catch (e: Exception) {
                        finish(McpAuditDecision.USER_CONFIRMED,
                            McpAuditOutcome.ERROR,
                            mapOf("error" to McpRedactor.redactText(
                                e.message ?: e.javaClass.simpleName)),
                            account.displayName)
                    }
                }
                if (classification.isReadOnly) executor.execute { run() }
                else confirmWrite(call, classification) { approved ->
                    if (approved) executor.execute { run() }
                    else finish(McpAuditDecision.DENIED,
                        McpAuditOutcome.NOT_RUN,
                        mapOf("error" to "rejected on device"),
                        account.displayName)
                }
            }
        }
    }

    private fun reply(id: String, ok: Boolean, result: Any?) {
        val key = sessionKey ?: return
        val counter = outCounter.incrementAndGet()
        kv.write("mcp.outCounter", counter.toString())
        val plain = MiniJson.stringify(linkedMapOf(
            "id" to id, "ok" to ok, "result" to result))
        val sealed = McpCrypto.seal(key, plain.toByteArray(Charsets.UTF_8),
            ROUTING_ID, counter, System.currentTimeMillis())
        client?.sendText(MiniJson.stringify(linkedMapOf(
            "v" to 1L, "routingId" to sealed.routingId,
            "counter" to sealed.counter, "ts" to sealed.timestampMillis,
            "nonce" to b64encode(sealed.nonce),
            "ciphertext" to b64encode(sealed.ciphertext))))
    }

    companion object {
        const val AUDIT_KEY = "mcp-audit.v1"
        const val ROUTING_ID = "app"
    }
}

private const val B64 = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"
fun b64encode(bytes: ByteArray): String {
    val out = StringBuilder()
    var i = 0
    while (i < bytes.size) {
        val b0 = bytes[i].toInt() and 0xFF
        val b1 = if (i + 1 < bytes.size) bytes[i + 1].toInt() and 0xFF else 0
        val b2 = if (i + 2 < bytes.size) bytes[i + 2].toInt() and 0xFF else 0
        out.append(B64[b0 shr 2]); out.append(B64[((b0 and 3) shl 4) or (b1 shr 4)])
        if (i + 1 < bytes.size) out.append(B64[((b1 and 15) shl 2) or (b2 shr 6)])
        if (i + 2 < bytes.size) out.append(B64[b2 and 63])
        i += 3
    }
    return out.toString()
}
fun b64decode(text: String): ByteArray {
    val rev = IntArray(128) { -1 }
    B64.forEachIndexed { idx, c -> rev[c.code] = idx }
    val out = ArrayList<Byte>()
    var acc = 0; var bits = 0
    for (c in text) {
        require(c.code < 128 && rev[c.code] >= 0) { "bad base64url" }
        acc = (acc shl 6) or rev[c.code]; bits += 6
        if (bits >= 8) { bits -= 8; out.add((acc shr bits).toByte()) }
    }
    return ByteArray(out.size) { out[it] }
}
