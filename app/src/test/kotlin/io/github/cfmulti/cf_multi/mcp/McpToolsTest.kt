package io.github.cfmulti.cf_multi.mcp

import java.io.ByteArrayInputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** Classification / redaction / audit / WS frame codec / official
 *  MCP client (fake transport) tests. No network. */
class McpToolsTest {

    private val classifier = McpToolClassifier()

    private fun risk(name: String, args: Map<String, Any?> = emptyMap()) =
        classifier.classify(McpToolCall(name, args)).risk

    // ---- classification: read allowlist ----

    @Test
    fun readAllowlistToolsAreRead() {
        for (name in listOf(
            "list_accounts", "whoami", "search", "docs", "search_docs",
            "list-accounts", "WhoAmI",
        )) {
            assertEquals(name, McpToolRisk.READ, risk(name))
        }
    }

    @Test
    fun searchQueryMentioningDangerStaysRead() {
        // Free-text args of allowlisted read tools are not scanned.
        assertEquals(
            McpToolRisk.READ,
            risk("search", mapOf("query" to "how to delete worker and dns records")),
        )
        assertEquals(
            McpToolRisk.READ,
            risk("docs", mapOf("topic" to "delete zone ssl firewall token")),
        )
    }

    @Test
    fun resourceQueriesAreRead() {
        assertEquals(McpToolRisk.READ, risk("get_dns_records"))
        assertEquals(McpToolRisk.READ, risk("list_workers"))
        assertEquals(
            McpToolRisk.READ,
            risk(
                "query_resource",
                mapOf("method" to "GET", "path" to "/zones/abc/dns_records"),
            ),
        )
        assertEquals(
            McpToolRisk.READ,
            risk("fetch_resource", mapOf("method" to "get")),
        )
    }

    // ---- classification: fail-closed writes ----

    @Test
    fun executeAndUnknownAreWrite() {
        assertEquals(McpToolRisk.WRITE, risk("execute", mapOf("code" to "1+1")))
        assertEquals(McpToolRisk.WRITE, risk("some_new_tool"))
        assertEquals(McpToolRisk.WRITE, risk(""))
        assertEquals(McpToolRisk.WRITE, risk("create_worker"))
        assertEquals(McpToolRisk.WRITE, risk("update_setting", mapOf("value" to "x")))
    }

    @Test
    fun readSoundingNameWithMutatingMethodIsNotRead() {
        assertEquals(
            McpToolRisk.WRITE,
            risk("get_thing", mapOf("method" to "POST", "path" to "/things")),
        )
        assertEquals(
            McpToolRisk.WRITE,
            risk("query_resource", mapOf("method" to "PUT")),
        )
    }

    // ---- classification: high-risk presets ----

    @Test
    fun highRiskPresetsMatch() {
        val cases = listOf(
            McpToolCall("delete_worker", mapOf("name" to "api")),
            McpToolCall("execute", mapOf("code" to "await deleteWorker('api')")),
            McpToolCall(
                "execute",
                mapOf("method" to "DELETE", "path" to "/accounts/x/workers/scripts/api"),
            ),
            McpToolCall("update_dns_record", mapOf("id" to "1")),
            McpToolCall(
                "execute",
                mapOf("method" to "PATCH", "path" to "/zones/z/dns_records/r"),
            ),
            McpToolCall("delete_zone", mapOf("zone_id" to "z")),
            McpToolCall("execute", mapOf("code" to "kv namespace delete --id x")),
            McpToolCall("drop_d1_database"),
            McpToolCall("delete_r2_bucket", mapOf("name" to "b")),
            McpToolCall("invite_member", mapOf("email" to "a@b.c")),
            McpToolCall("create_api_token"),
            McpToolCall("revoke_token", mapOf("id" to "t")),
            McpToolCall("update_firewall_rule"),
            McpToolCall("execute", mapOf("code" to "ssl setting set to off")),
            McpToolCall("disable_waf"),
            // Any DELETE is high-risk, even to an unlisted resource.
            McpToolCall("execute", mapOf("method" to "DELETE", "path" to "/things/1")),
            McpToolCall("get_thing", mapOf("method" to "DELETE")),
        )
        for (call in cases) {
            val result = classifier.classify(call)
            assertEquals(
                "${call.name} ${call.arguments} -> ${result.reason}",
                McpToolRisk.HIGH_RISK, result.risk,
            )
            assertTrue(result.matchedPatternId != null)
            assertTrue(result.requiresConfirmation)
        }
    }

    @Test
    fun editablePatternList() {
        val list = HighRiskPatternList()
        assertEquals(McpToolClassifier.PRESET_PATTERNS.size, list.snapshot().size)
        // Disable presets -> no longer high-risk (still a write).
        // delete-any is the catch-all, so both must go.
        assertTrue(list.setEnabled("delete-worker", false))
        assertTrue(list.setEnabled("delete-any", false))
        val relaxed = McpToolClassifier(list.snapshot())
        assertEquals(
            McpToolRisk.WRITE,
            relaxed.classify(McpToolCall("delete_worker")).risk,
        )
        // Add a custom rule.
        list.add(HighRiskPattern("purge-cache", "清理缓存", """\bpurge\b[^.]{0,40}\bcache\b"""))
        val custom = McpToolClassifier(list.snapshot())
        assertEquals(
            McpToolRisk.HIGH_RISK,
            custom.classify(McpToolCall("execute", mapOf("code" to "purge cache now"))).risk,
        )
        // JSON round-trip; malformed JSON falls back to presets.
        val restored = HighRiskPatternList.fromJson(list.toJson())
        assertEquals(list.snapshot(), restored.snapshot())
        assertEquals(
            McpToolClassifier.PRESET_PATTERNS.size,
            HighRiskPatternList.fromJson("not json").snapshot().size,
        )
        assertEquals(0, HighRiskPatternList.fromJson("[]").snapshot().size)
        // Invalid regex and duplicate ids are rejected at edit time.
        try {
            HighRiskPattern("bad", "bad", "[unclosed")
            fail("invalid regex accepted")
        } catch (_: IllegalArgumentException) {
        }
        try {
            list.add(HighRiskPattern("purge-cache", "dup", "x"))
            fail("duplicate id accepted")
        } catch (_: IllegalArgumentException) {
        }
        assertTrue(list.remove("purge-cache"))
        list.resetToPresets()
        assertEquals(McpToolClassifier.PRESET_PATTERNS, list.snapshot())
    }

    // ---- redaction ----

    @Test
    fun redactionMasksSensitiveFieldsAtAnyDepth() {
        val args = mapOf<String, Any?>(
            "name" to "api",
            "apiToken" to "cf-secret-value",
            "api_token" to "cf-secret-value",
            "password" to "hunter2",
            "nested" to mapOf(
                "secret_key" to "shh",
                "Authorization" to "Bearer abcdefghijklmnop",
                "zone_id" to "zone-1",
            ),
            "list" to listOf(mapOf("cookie" to "session=xyz"), "plain"),
            "monkey" to "visible",
            "keyboard" to "visible",
        )
        val redacted = McpRedactor.redactArguments(args)
        assertEquals("api", redacted["name"])
        assertEquals(McpRedactor.MASK, redacted["apiToken"])
        assertEquals(McpRedactor.MASK, redacted["api_token"])
        assertEquals(McpRedactor.MASK, redacted["password"])
        @Suppress("UNCHECKED_CAST")
        val nested = redacted["nested"] as Map<String, Any?>
        assertEquals(McpRedactor.MASK, nested["secret_key"])
        assertEquals(McpRedactor.MASK, nested["Authorization"])
        assertEquals("zone-1", nested["zone_id"])
        assertEquals("visible", redacted["monkey"])
        assertEquals("visible", redacted["keyboard"])
        val json = McpRedactor.redactToJson(args)
        assertFalse(json.contains("cf-secret-value"))
        assertFalse(json.contains("hunter2"))
        assertFalse(json.contains("session=xyz"))
    }

    @Test
    fun redactionMasksBearerInFreeText() {
        val text = McpRedactor.redactText(
            "failed with Bearer abcdefghij.klmnop and token=supersecretvalue",
        )
        assertFalse(text.contains("abcdefghij"))
        assertFalse(text.contains("supersecretvalue"))
        assertTrue(text.contains(McpRedactor.MASK))
    }

    // ---- audit ----

    @Test
    fun auditEntryRedactsAndExports() {
        val log = McpAuditLog(clock = { 1_700_000_000_000L })
        val call = McpToolCall(
            "delete_worker",
            mapOf("name" to "api", "api_token" to "cf-secret-value"),
        )
        val classification = classifier.classify(call)
        log.record(
            call, classification,
            McpAuditDecision.USER_CONFIRMED, McpAuditOutcome.SUCCESS,
            accountLabel = "main", resultText = "done\nforged line",
            durationMs = 42,
        )
        log.record(
            McpToolCall("search", mapOf("query" to "workers")),
            classifier.classify(McpToolCall("search")),
            McpAuditDecision.AUTO_ALLOWED, McpAuditOutcome.SUCCESS,
        )
        assertEquals(2, log.size())
        val entry = log.list()[0]
        assertEquals(McpToolRisk.HIGH_RISK, entry.risk)
        assertFalse(entry.redactedParamsJson.contains("cf-secret-value"))
        val exported = log.exportText()
        assertTrue(exported.contains("delete_worker"))
        assertTrue(exported.contains("risk=HIGH_RISK"))
        assertTrue(exported.contains("account=main"))
        assertFalse(exported.contains("cf-secret-value"))
        // Embedded newline is escaped, cannot forge a second entry.
        assertTrue(exported.contains("done\\nforged line"))
        // JSON round-trip.
        val restored = McpAuditLog.decode(log.encode(), clock = { 1_700_000_000_000L })
        assertEquals(log.list(), restored.list())
        assertEquals(0, McpAuditLog.decode("garbage").size())
    }

    @Test
    fun auditRetentionPrunesByAgeAndCount() {
        val now = 1_700_000_000_000L
        val retention = McpAuditRetention(maxEntries = 3, maxAgeMs = 10_000)
        fun entry(at: Long) = McpAuditEntry(
            id = "id-$at", timestampMs = at, toolName = "search",
            risk = McpToolRisk.READ, decision = McpAuditDecision.AUTO_ALLOWED,
            outcome = McpAuditOutcome.SUCCESS, redactedParamsJson = "{}",
        )
        val entries = listOf(
            entry(now - 20_000), // too old
            entry(now - 4_000), entry(now - 3_000),
            entry(now - 2_000), entry(now - 1_000), entry(now),
        )
        val kept = McpAuditLog.pruneEntries(entries, retention, now)
        assertEquals(listOf(now - 2_000, now - 1_000, now), kept.map { it.timestampMs })

        val log = McpAuditLog(retention, clock = { now })
        entries.forEach { log.add(it) }
        assertEquals(3, log.size())
        assertEquals(now, log.list().last().timestampMs)
    }

    // ---- WS frame codec ----

    @Test
    fun frameEncodeDecodeRoundTripMaskedAndUnmasked() {
        val payloads = listOf(
            ByteArray(0),
            "hello".toByteArray(),
            ByteArray(125) { it.toByte() },
            ByteArray(126) { (it % 251).toByte() },
            ByteArray(65_536) { (it % 251).toByte() },
            ByteArray(70_000) { (it % 251).toByte() },
        )
        for (payload in payloads) {
            val frame = WsFrame(true, WsOpcode.TEXT, payload)
            val masked = WsFrameCodec.encode(frame, byteArrayOf(1, 2, 3, 4))
            assertTrue("client frame must be masked", masked[1].toInt() and 0x80 != 0)
            assertEquals(
                frame,
                WsFrameCodec.decode(ByteArrayInputStream(masked), allowMasked = true),
            )
            val server = WsFrameCodec.encode(frame, null)
            assertEquals(frame, WsFrameCodec.decode(ByteArrayInputStream(server)))
        }
        // Ping/pong/close + fragmented text pieces.
        for (opcode in listOf(WsOpcode.PING, WsOpcode.PONG, WsOpcode.CLOSE)) {
            val frame = WsFrame(true, opcode, byteArrayOf(3, -24)) // 1000
            assertEquals(
                frame,
                WsFrameCodec.decode(
                    ByteArrayInputStream(WsFrameCodec.encode(frame, byteArrayOf(9, 9, 9, 9))),
                    allowMasked = true,
                ),
            )
        }
        val first = WsFrame(false, WsOpcode.TEXT, "hel".toByteArray())
        val rest = WsFrame(true, WsOpcode.CONTINUATION, "lo".toByteArray())
        val stream = ByteArrayInputStream(
            WsFrameCodec.encode(first, null) + WsFrameCodec.encode(rest, null),
        )
        assertEquals(first, WsFrameCodec.decode(stream))
        assertEquals(rest, WsFrameCodec.decode(stream))
    }

    @Test
    fun frameDecodeRejectsViolations() {
        fun expectProtocol(bytes: ByteArray, max: Int = WsFrameCodec.MAX_MESSAGE_BYTES) {
            try {
                WsFrameCodec.decode(ByteArrayInputStream(bytes), max)
                fail("accepted invalid frame: ${bytes.joinToString()}")
            } catch (_: WsProtocolException) {
            }
        }
        // Masked server frame.
        expectProtocol(WsFrameCodec.encode(WsFrame(true, WsOpcode.TEXT, "x".toByteArray()), byteArrayOf(1, 1, 1, 1)))
        // RSV bit set.
        expectProtocol(byteArrayOf(0xC1.toByte(), 0x00))
        // Unknown opcode.
        expectProtocol(byteArrayOf(0x83.toByte(), 0x00))
        // Fragmented control frame.
        expectProtocol(byteArrayOf(0x09, 0x00))
        // Oversized payload vs cap.
        expectProtocol(
            WsFrameCodec.encode(WsFrame(true, WsOpcode.TEXT, ByteArray(100)), null),
            max = 10,
        )
        // Non-minimal length: 126 marker carrying length 5.
        expectProtocol(byteArrayOf(0x81.toByte(), 126, 0, 5, 1, 2, 3, 4, 5))
        // Truncated payload.
        try {
            WsFrameCodec.decode(ByteArrayInputStream(byteArrayOf(0x81.toByte(), 5, 1, 2)))
            fail("accepted truncated frame")
        } catch (_: java.io.EOFException) {
        }
    }

    @Test
    fun handshakeAcceptKeyMatchesRfcExample() {
        // RFC 6455 §1.3 worked example.
        assertEquals(
            "s3pPLMBiTxaQ9kYGzzhZRbK+xOo=",
            WsHandshake.acceptKey("dGhlIHNhbXBsZSBub25jZQ=="),
        )
        val head = "HTTP/1.1 101 Switching Protocols\r\n" +
            "Upgrade: websocket\r\nConnection: Upgrade\r\n" +
            "Sec-WebSocket-Accept: s3pPLMBiTxaQ9kYGzzhZRbK+xOo="
        WsHandshake.verifyResponse(head, "dGhlIHNhbXBsZSBub25jZQ==")
        for (bad in listOf(
            head.replace("101", "200"),
            head.replace("s3pPLMBiTxaQ9kYGzzhZRbK+xOo=", "wrong"),
            head.replace("Upgrade: websocket", "Upgrade: h2c"),
        )) {
            try {
                WsHandshake.verifyResponse(bad, "dGhlIHNhbXBsZSBub25jZQ==")
                fail("accepted bad handshake")
            } catch (_: WsProtocolException) {
            }
        }
    }

    @Test
    fun relayConfigRefusesPlaintextAndBadUrls() {
        McpRelayConfig("wss://relay.example.com/mcp")
        McpRelayConfig("wss://relay.example.com:8443/mcp?x=1")
        for (bad in listOf(
            "ws://relay.example.com/mcp",
            "https://relay.example.com/mcp",
            "wss://user:pass@relay.example.com/mcp",
            "wss://relay.example.com/mcp#frag",
            "wss:///mcp",
        )) {
            try {
                McpRelayConfig(bad)
                fail("accepted bad relay url: $bad")
            } catch (_: IllegalArgumentException) {
            }
        }
        try {
            McpRelayConfig(
                "wss://relay.example.com",
                headers = mapOf("Sec-WebSocket-Key" to "x"),
            )
            fail("accepted reserved header override")
        } catch (_: IllegalArgumentException) {
        }
    }

    @Test
    fun backoffGrowsAndCaps() {
        assertEquals(1_000, WsBackoff.delayMs(0, 1_000, 60_000, 0.0, 0.5))
        assertEquals(2_000, WsBackoff.delayMs(1, 1_000, 60_000, 0.0, 0.5))
        assertEquals(4_000, WsBackoff.delayMs(2, 1_000, 60_000, 0.0, 0.5))
        assertEquals(60_000, WsBackoff.delayMs(20, 1_000, 60_000, 0.0, 0.5))
        val jittered = WsBackoff.delayMs(0, 1_000, 60_000, 0.25, 1.0)
        assertTrue(jittered in 1_000..1_250)
    }

    // ---- official MCP client (fake transport) ----

    private class FakeTransport(
        val handler: (String, Map<String, String>, String) -> McpHttpResponse,
    ) : McpHttpTransport {
        val urls = mutableListOf<String>()
        val bodies = mutableListOf<String>()
        val headersSeen = mutableListOf<Map<String, String>>()
        override fun post(
            url: String,
            headers: Map<String, String>,
            body: String,
        ): McpHttpResponse {
            urls += url
            bodies += body
            headersSeen += headers
            return handler(url, headers, body)
        }
    }

    @Test
    fun officialClientInitializeAndCallOverJson() {
        val transport = FakeTransport { _, _, body ->
            when {
                body.contains("\"initialize\"") -> McpHttpResponse(
                    200,
                    mapOf(
                        "Content-Type" to "application/json",
                        "Mcp-Session-Id" to "sess-1",
                    ),
                    """{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":"2025-03-26","capabilities":{}}}""",
                )
                body.contains("notifications/initialized") ->
                    McpHttpResponse(202, emptyMap(), "")
                body.contains("\"tools/call\"") -> McpHttpResponse(
                    200,
                    mapOf("Content-Type" to "application/json"),
                    """{"jsonrpc":"2.0","id":2,"result":{"content":[{"type":"text","text":"accounts: 2"}],"isError":false}}""",
                )
                else -> McpHttpResponse(400, emptyMap(), "{}")
            }
        }
        val client = CloudflareMcpClient({ "cf-token-value" }, transport)
        val result = client.callTool(McpToolCall("list_accounts"))
        assertFalse(result.isError)
        assertEquals("accounts: 2", result.text)
        assertTrue(transport.urls.all { it == "https://mcp.cloudflare.com/mcp" })
        assertTrue(
            transport.headersSeen.all { it["Authorization"] == "Bearer cf-token-value" },
        )
        // Session id from initialize is echoed afterwards.
        assertEquals("sess-1", transport.headersSeen.last()["Mcp-Session-Id"])
    }

    @Test
    fun officialClientParsesSseAndSkipsNotifications() {
        val transport = FakeTransport { _, _, body ->
            when {
                body.contains("\"initialize\"") -> McpHttpResponse(
                    200, mapOf("Content-Type" to "text/event-stream"),
                    "event: message\r\n" +
                        "data: {\"jsonrpc\":\"2.0\",\"method\":\"notifications/progress\",\"params\":{}}\r\n\r\n" +
                        ": heartbeat\r\n\r\n" +
                        "event: message\r\n" +
                        "data: {\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{\"protocolVersion\":\"2025-03-26\"}}\r\n\r\n",
                )
                body.contains("notifications/initialized") ->
                    McpHttpResponse(202, emptyMap(), "")
                else -> McpHttpResponse(
                    200, mapOf("Content-Type" to "text/event-stream"),
                    "data: {\"jsonrpc\":\"2.0\",\"id\":2,\"result\":" +
                        "{\"content\":[{\"type\":\"text\",\"text\":\"ok\"}],\"isError\":true}}\n\n",
                )
            }
        }
        val client = CloudflareMcpClient({ "tok" }, transport)
        val result = client.callTool(McpToolCall("search", mapOf("query" to "x")))
        assertTrue(result.isError)
        assertEquals("ok", result.text)
    }

    @Test
    fun officialClientSurfacesRpcAndAuthErrors() {
        val rpcError = FakeTransport { _, _, body ->
            if (body.contains("\"initialize\"")) {
                McpHttpResponse(
                    200, mapOf("Content-Type" to "application/json"),
                    """{"jsonrpc":"2.0","id":1,"error":{"code":-32602,"message":"bad params Bearer abcdefghijklmnop"}}""",
                )
            } else {
                McpHttpResponse(202, emptyMap(), "")
            }
        }
        try {
            CloudflareMcpClient({ "tok" }, rpcError).initialize()
            fail("rpc error not surfaced")
        } catch (e: McpRpcException) {
            assertEquals(-32602L, e.code)
            assertFalse(e.message!!.contains("abcdefghijklmnop"))
        }
        val unauthorized = FakeTransport { _, _, _ ->
            McpHttpResponse(401, emptyMap(), "nope")
        }
        try {
            CloudflareMcpClient({ "tok" }, unauthorized).initialize()
            fail("401 not surfaced")
        } catch (e: McpRpcException) {
            assertEquals(401L, e.code)
        }
        // No token -> refuse before any request.
        val neverCalled = FakeTransport { _, _, _ -> fail("transport called"); throw AssertionError() }
        try {
            CloudflareMcpClient({ null }, neverCalled).initialize()
            fail("missing token not refused")
        } catch (_: McpRpcException) {
        }
        assertTrue(neverCalled.urls.isEmpty())
    }
}
