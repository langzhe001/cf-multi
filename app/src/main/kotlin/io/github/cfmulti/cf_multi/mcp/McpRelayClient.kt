package io.github.cfmulti.cf_multi.mcp

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.net.URI
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.security.MessageDigest
import java.security.SecureRandom
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * Pure-Kotlin WebSocket (RFC 6455) client for the MCP relay, zero
 * dependencies. `wss://` only: the socket is always an [SSLSocket]
 * with hostname verification, there is no plaintext path to fall back
 * to. Client frames are masked, server frames must not be, messages
 * are capped at 1 MiB, and the connection reconnects with exponential
 * backoff + jitter until [McpRelayClient.close]/[McpRelayClient.stop].
 *
 * Threading: one daemon reader thread per client. Listener callbacks
 * run on that thread — marshal to the UI thread in the listener.
 * [McpRelayClient.sendText] is safe from any thread.
 */

object WsOpcode {
    const val CONTINUATION = 0
    const val TEXT = 1
    const val BINARY = 2
    const val CLOSE = 8
    const val PING = 9
    const val PONG = 10
}

object WsCloseCode {
    const val NORMAL = 1000
    const val GOING_AWAY = 1001
    const val PROTOCOL_ERROR = 1002
    const val UNSUPPORTED_DATA = 1003
    const val INVALID_PAYLOAD = 1007
    const val MESSAGE_TOO_BIG = 1009
    const val INTERNAL_ERROR = 1011
}

class WsProtocolException(
    message: String,
    val closeCode: Int = WsCloseCode.PROTOCOL_ERROR,
) : IOException(message)

data class WsFrame(
    val fin: Boolean,
    val opcode: Int,
    val payload: ByteArray,
) {
    override fun equals(other: Any?): Boolean =
        other is WsFrame && fin == other.fin && opcode == other.opcode &&
            payload.contentEquals(other.payload)

    override fun hashCode(): Int =
        31 * (31 * fin.hashCode() + opcode) + payload.contentHashCode()
}

/**
 * Frame encode/decode. Encoding with a non-null [maskKey] produces a
 * masked client frame (the only kind this client ever sends);
 * maskKey=null exists so tests can simulate server frames. Decoding
 * rejects masked server frames, RSV bits, unknown opcodes, fragmented
 * or oversized control frames, non-minimal length encodings, and any
 * payload over the cap — before allocating for it.
 */
object WsFrameCodec {
    const val MAX_MESSAGE_BYTES = 1024 * 1024

    fun encode(frame: WsFrame, maskKey: ByteArray?): ByteArray {
        require(frame.opcode in KNOWN_OPCODES) { "unknown opcode ${frame.opcode}" }
        if (frame.opcode >= WsOpcode.CLOSE) {
            require(frame.fin) { "control frames must not be fragmented" }
            require(frame.payload.size <= 125) { "control frame payload > 125 bytes" }
        }
        require(maskKey == null || maskKey.size == 4) { "mask key must be 4 bytes" }
        val out = ByteArrayOutputStream(frame.payload.size + 14)
        out.write((if (frame.fin) 0x80 else 0) or frame.opcode)
        val maskBit = if (maskKey != null) 0x80 else 0
        val length = frame.payload.size
        when {
            length < 126 -> out.write(maskBit or length)
            length <= 0xFFFF -> {
                out.write(maskBit or 126)
                out.write(length ushr 8)
                out.write(length)
            }
            else -> {
                out.write(maskBit or 127)
                var shift = 56
                while (shift >= 0) {
                    out.write((length.toLong() ushr shift).toInt())
                    shift -= 8
                }
            }
        }
        if (maskKey != null) {
            out.write(maskKey)
            for (i in frame.payload.indices) {
                out.write(frame.payload[i].toInt() xor maskKey[i % 4].toInt())
            }
        } else {
            out.write(frame.payload)
        }
        return out.toByteArray()
    }

    /**
     * Read one frame. [allowMasked] is for tests decoding client
     * frames; the live client always passes false.
     * @throws EOFException on a clean end of stream between frames
     * @throws WsProtocolException on any RFC violation
     */
    fun decode(
        input: InputStream,
        maxPayloadBytes: Int = MAX_MESSAGE_BYTES,
        allowMasked: Boolean = false,
    ): WsFrame {
        val first = input.read()
        if (first < 0) throw EOFException("websocket stream closed")
        val second = readByte(input)
        val fin = first and 0x80 != 0
        if (first and 0x70 != 0) throw WsProtocolException("RSV bits set")
        val opcode = first and 0x0F
        if (opcode !in KNOWN_OPCODES) {
            throw WsProtocolException("unknown opcode $opcode")
        }
        val masked = second and 0x80 != 0
        if (masked && !allowMasked) {
            throw WsProtocolException("server frame must not be masked")
        }
        var length = (second and 0x7F).toLong()
        when (length) {
            126L -> {
                length = ((readByte(input) shl 8) or readByte(input)).toLong()
                if (length < 126) throw WsProtocolException("non-minimal length encoding")
            }
            127L -> {
                length = 0
                repeat(8) { length = (length shl 8) or readByte(input).toLong() }
                if (length < 0) throw WsProtocolException("invalid 64-bit length")
                if (length < 65_536) {
                    throw WsProtocolException("non-minimal length encoding")
                }
            }
        }
        if (opcode >= WsOpcode.CLOSE) {
            if (!fin) throw WsProtocolException("fragmented control frame")
            if (length > 125) throw WsProtocolException("control frame payload > 125 bytes")
        }
        if (length > maxPayloadBytes) {
            throw WsProtocolException(
                "frame payload $length exceeds cap $maxPayloadBytes",
                WsCloseCode.MESSAGE_TOO_BIG,
            )
        }
        val maskKey = if (masked) readFully(input, 4) else null
        val payload = readFully(input, length.toInt())
        if (maskKey != null) {
            for (i in payload.indices) {
                payload[i] = (payload[i].toInt() xor maskKey[i % 4].toInt()).toByte()
            }
        }
        return WsFrame(fin, opcode, payload)
    }

    private fun readByte(input: InputStream): Int {
        val value = input.read()
        if (value < 0) throw EOFException("websocket stream closed mid-frame")
        return value
    }

    private fun readFully(input: InputStream, count: Int): ByteArray {
        val bytes = ByteArray(count)
        var offset = 0
        while (offset < count) {
            val n = input.read(bytes, offset, count - offset)
            if (n < 0) throw EOFException("websocket stream closed mid-frame")
            offset += n
        }
        return bytes
    }

    private val KNOWN_OPCODES = setOf(
        WsOpcode.CONTINUATION, WsOpcode.TEXT, WsOpcode.BINARY,
        WsOpcode.CLOSE, WsOpcode.PING, WsOpcode.PONG,
    )
}

/** RFC 6455 opening handshake helpers (pure, unit-testable). */
object WsHandshake {
    private const val GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
    const val MAX_HEADER_BYTES = 16 * 1024

    fun acceptKey(clientKey: String): String {
        val digest = MessageDigest.getInstance("SHA-1")
            .digest((clientKey + GUID).toByteArray(Charsets.US_ASCII))
        return WsBase64.encode(digest)
    }

    fun newClientKey(random: SecureRandom): String =
        WsBase64.encode(ByteArray(16).also { random.nextBytes(it) })

    fun buildRequest(
        hostHeader: String,
        pathAndQuery: String,
        clientKey: String,
        extraHeaders: Map<String, String> = emptyMap(),
    ): String {
        val out = StringBuilder()
        out.append("GET ").append(pathAndQuery).append(" HTTP/1.1\r\n")
        out.append("Host: ").append(hostHeader).append("\r\n")
        out.append("Upgrade: websocket\r\n")
        out.append("Connection: Upgrade\r\n")
        out.append("Sec-WebSocket-Key: ").append(clientKey).append("\r\n")
        out.append("Sec-WebSocket-Version: 13\r\n")
        for ((name, value) in extraHeaders) {
            out.append(name).append(": ").append(value).append("\r\n")
        }
        out.append("\r\n")
        return out.toString()
    }

    /**
     * Verify a `101 Switching Protocols` response head (status line +
     * headers, without the trailing blank line). Any deviation —
     * wrong status, missing upgrade tokens, wrong accept key — is a
     * hard failure; there is no "probably fine" path.
     */
    fun verifyResponse(head: String, clientKey: String) {
        val lines = head.split("\r\n")
        val statusLine = lines.firstOrNull().orEmpty()
        val status = statusLine.split(' ').getOrNull(1)?.toIntOrNull()
        if (status != 101) {
            throw WsProtocolException("websocket upgrade refused: $statusLine")
        }
        val headers = HashMap<String, String>()
        for (line in lines.drop(1)) {
            val colon = line.indexOf(':')
            if (colon <= 0) continue
            val name = line.substring(0, colon).trim().lowercase()
            val value = line.substring(colon + 1).trim()
            headers[name] = if (headers.containsKey(name)) {
                headers[name] + "," + value
            } else {
                value
            }
        }
        fun hasToken(header: String, token: String): Boolean =
            headers[header]?.split(',')?.any { it.trim().equals(token, true) } == true
        if (!hasToken("upgrade", "websocket")) {
            throw WsProtocolException("missing Upgrade: websocket")
        }
        if (!hasToken("connection", "upgrade")) {
            throw WsProtocolException("missing Connection: Upgrade")
        }
        val accept = headers["sec-websocket-accept"]
            ?: throw WsProtocolException("missing Sec-WebSocket-Accept")
        if (accept != acceptKey(clientKey)) {
            throw WsProtocolException("Sec-WebSocket-Accept mismatch")
        }
    }
}

/** Minimal Base64 encoder (java.util.Base64 needs Android API 26). */
internal object WsBase64 {
    private const val ALPHABET =
        "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"

    fun encode(bytes: ByteArray): String {
        val out = StringBuilder((bytes.size + 2) / 3 * 4)
        var i = 0
        while (i < bytes.size) {
            val remaining = bytes.size - i
            val b0 = bytes[i].toInt() and 0xFF
            val b1 = if (remaining > 1) bytes[i + 1].toInt() and 0xFF else 0
            val b2 = if (remaining > 2) bytes[i + 2].toInt() and 0xFF else 0
            out.append(ALPHABET[b0 ushr 2])
            out.append(ALPHABET[((b0 and 0x03) shl 4) or (b1 ushr 4)])
            out.append(if (remaining > 1) ALPHABET[((b1 and 0x0F) shl 2) or (b2 ushr 6)] else '=')
            out.append(if (remaining > 2) ALPHABET[b2 and 0x3F] else '=')
            i += 3
        }
        return out.toString()
    }
}

/** Exponential reconnect backoff with symmetric jitter. */
object WsBackoff {
    fun delayMs(
        attempt: Int,
        initialMs: Long,
        maxMs: Long,
        jitterFraction: Double = 0.25,
        randomValue: Double = Math.random(),
    ): Long {
        require(attempt >= 0 && initialMs > 0 && maxMs >= initialMs)
        var delay = initialMs
        repeat(attempt) {
            delay = if (delay > maxMs / 2) maxMs else minOf(maxMs, delay * 2)
        }
        val jitter = (delay * jitterFraction * (randomValue * 2 - 1)).toLong()
        return (delay + jitter).coerceIn(0, maxMs)
    }
}

enum class McpRelayState { DISCONNECTED, CONNECTING, OPEN, RECONNECTING, CLOSED }

interface McpRelayListener {
    fun onOpen(reconnectAttempt: Int) {}
    fun onText(text: String) {}
    fun onBinary(bytes: ByteArray) {}
    fun onClosed(code: Int, reason: String, remote: Boolean) {}
    fun onError(error: Throwable) {}
    fun onReconnecting(attempt: Int, delayMs: Long) {}
}

data class McpRelayConfig(
    /** Must be wss:// — validated eagerly, plaintext is refused. */
    val url: String,
    /** Extra handshake headers (e.g. Authorization). Reserved
     *  handshake headers cannot be overridden. */
    val headers: Map<String, String> = emptyMap(),
    val connectTimeoutMs: Int = 15_000,
    val handshakeTimeoutMs: Int = 15_000,
    /** Send a ping after this much read silence; 0 disables. */
    val pingIntervalMs: Int = 30_000,
    /** Drop and reconnect if nothing arrives for this long. */
    val pongTimeoutMs: Int = 75_000,
    val maxMessageBytes: Int = WsFrameCodec.MAX_MESSAGE_BYTES,
    val reconnectInitialMs: Long = 1_000,
    val reconnectMaxMs: Long = 60_000,
    /** -1 = reconnect forever until closed. */
    val maxReconnectAttempts: Int = -1,
) {
    init {
        parseRelayUrl(url) // throws on anything but wss://host
        require(connectTimeoutMs > 0 && handshakeTimeoutMs > 0)
        require(pingIntervalMs >= 0 && pongTimeoutMs > 0)
        require(maxMessageBytes in 1..WsFrameCodec.MAX_MESSAGE_BYTES) {
            "maxMessageBytes must be within 1..1MiB"
        }
        require(reconnectInitialMs > 0 && reconnectMaxMs >= reconnectInitialMs)
        for ((name, value) in headers) {
            require(name.isNotBlank() && name.none { it == ':' || it == '\r' || it == '\n' }) {
                "bad header name"
            }
            require(value.none { it == '\r' || it == '\n' }) { "bad header value" }
            require(name.lowercase() !in RESERVED_HEADERS) {
                "header $name is managed by the handshake"
            }
        }
    }

    companion object {
        private val RESERVED_HEADERS = setOf(
            "host", "upgrade", "connection",
            "sec-websocket-key", "sec-websocket-version", "sec-websocket-accept",
        )

        /** Parse + validate a relay URL. wss only, no userinfo/fragment. */
        fun parseRelayUrl(url: String): URI {
            val uri = try {
                URI(url)
            } catch (e: Exception) {
                throw IllegalArgumentException("invalid relay URL", e)
            }
            require(uri.scheme?.lowercase() == "wss") {
                "relay URL must be wss:// (plaintext ws:// is refused)"
            }
            require(!uri.host.isNullOrEmpty()) { "relay URL has no host" }
            require(uri.userInfo.isNullOrEmpty()) { "relay URL must not carry userinfo" }
            require(uri.fragment.isNullOrEmpty()) { "relay URL must not carry a fragment" }
            require(uri.port == -1 || uri.port in 1..65535) { "relay URL port invalid" }
            return uri
        }
    }
}

class McpRelayClient(
    private val config: McpRelayConfig,
    private val listener: McpRelayListener,
) {
    @Volatile
    var state: McpRelayState = McpRelayState.DISCONNECTED
        private set

    val isOpen: Boolean get() = state == McpRelayState.OPEN

    private val random = SecureRandom()
    private val writeLock = Any()

    @Volatile
    private var running = false

    @Volatile
    private var userClosed = false

    @Volatile
    private var socket: SSLSocket? = null

    @Volatile
    private var output: OutputStream? = null

    private var thread: Thread? = null

    @Synchronized
    fun start() {
        if (running) return
        running = true
        userClosed = false
        thread = Thread({ runLoop() }, "mcp-relay").apply {
            isDaemon = true
            start()
        }
    }

    /** Graceful close: send a close frame, do not reconnect. */
    fun close(code: Int = WsCloseCode.NORMAL, reason: String = "") {
        userClosed = true
        running = false
        try {
            sendFrame(WsFrame(true, WsOpcode.CLOSE, closePayload(code, reason)))
        } catch (_: Exception) {
            // Socket already gone; closing locally is enough.
        }
        closeSocket()
        state = McpRelayState.CLOSED
    }

    /** Immediate teardown without a close frame; do not reconnect. */
    fun stop() {
        userClosed = true
        running = false
        closeSocket()
        thread?.interrupt()
        state = McpRelayState.CLOSED
    }

    /**
     * Send one text message (single frame, masked). Returns false when
     * not connected — the caller decides whether to queue or drop;
     * nothing is silently buffered here.
     */
    fun sendText(text: String): Boolean {
        val payload = text.toByteArray(Charsets.UTF_8)
        require(payload.size <= config.maxMessageBytes) {
            "message exceeds ${config.maxMessageBytes} byte cap"
        }
        if (!isOpen) return false
        return try {
            sendFrame(WsFrame(true, WsOpcode.TEXT, payload))
            true
        } catch (e: IOException) {
            listener.onError(e)
            closeSocket() // reader loop will reconnect
            false
        }
    }

    fun sendPing(payload: ByteArray = ByteArray(0)): Boolean {
        if (!isOpen) return false
        return try {
            sendFrame(WsFrame(true, WsOpcode.PING, payload.copyOf(minOf(payload.size, 125))))
            true
        } catch (_: IOException) {
            false
        }
    }

    private fun runLoop() {
        var attempt = 0
        while (running && !userClosed) {
            try {
                state = if (attempt == 0) McpRelayState.CONNECTING
                else McpRelayState.RECONNECTING
                connectAndRead(attempt)
                attempt = 0 // clean session; next drop starts backoff fresh
            } catch (e: Exception) {
                if (!running || userClosed) break
                listener.onError(e)
            } finally {
                closeSocket()
                if (state == McpRelayState.OPEN) state = McpRelayState.DISCONNECTED
            }
            if (!running || userClosed) break
            if (config.maxReconnectAttempts >= 0 && attempt >= config.maxReconnectAttempts) {
                state = McpRelayState.CLOSED
                listener.onClosed(WsCloseCode.GOING_AWAY, "reconnect attempts exhausted", false)
                break
            }
            val delay = WsBackoff.delayMs(
                attempt, config.reconnectInitialMs, config.reconnectMaxMs,
            )
            attempt++
            state = McpRelayState.RECONNECTING
            listener.onReconnecting(attempt, delay)
            if (!sleepInterruptibly(delay)) break
        }
        if (state != McpRelayState.CLOSED) state = McpRelayState.DISCONNECTED
    }

    private fun connectAndRead(attempt: Int) {
        val uri = McpRelayConfig.parseRelayUrl(config.url)
        val host = uri.host
        val port = if (uri.port == -1) 443 else uri.port
        val ssl = SSLSocketFactory.getDefault().createSocket() as SSLSocket
        socket = ssl
        ssl.connect(InetSocketAddress(host, port), config.connectTimeoutMs)
        ssl.startHandshake()
        // SSLSocket alone does not check the hostname matches the cert.
        val verifier = HttpsURLConnection.getDefaultHostnameVerifier()
        if (!verifier.verify(host, ssl.session)) {
            throw WsProtocolException("TLS hostname verification failed for $host")
        }
        val input = BufferedInputStream(ssl.inputStream)
        val out = BufferedOutputStream(ssl.outputStream)
        output = out

        ssl.soTimeout = config.handshakeTimeoutMs
        val clientKey = WsHandshake.newClientKey(random)
        val hostHeader = if (host.contains(':')) "[$host]:$port" else "$host:$port"
        val path = buildString {
            append(uri.rawPath?.takeIf { it.isNotEmpty() } ?: "/")
            uri.rawQuery?.let { append('?').append(it) }
        }
        val request = WsHandshake.buildRequest(hostHeader, path, clientKey, config.headers)
        synchronized(writeLock) {
            out.write(request.toByteArray(Charsets.US_ASCII))
            out.flush()
        }
        WsHandshake.verifyResponse(readHeaderHead(input), clientKey)

        state = McpRelayState.OPEN
        listener.onOpen(attempt)
        try {
            readLoop(ssl, input)
        } catch (e: WsProtocolException) {
            try {
                sendFrame(WsFrame(true, WsOpcode.CLOSE, closePayload(e.closeCode, e.message ?: "")))
            } catch (_: IOException) {
                // Peer is already gone.
            }
            throw e
        }
    }

    private fun readLoop(ssl: SSLSocket, input: InputStream) {
        var fragmentOpcode = -1
        val fragmentBuffer = ByteArrayOutputStream()
        var lastReadAt = System.currentTimeMillis()
        var lastPingAt = lastReadAt
        ssl.soTimeout = when {
            config.pingIntervalMs > 0 -> minOf(config.pingIntervalMs, config.pongTimeoutMs)
            else -> config.pongTimeoutMs
        }
        while (running && !userClosed) {
            val frame = try {
                WsFrameCodec.decode(input, config.maxMessageBytes)
            } catch (_: SocketTimeoutException) {
                val now = System.currentTimeMillis()
                if (now - lastReadAt > config.pongTimeoutMs) {
                    throw IOException("relay silent for >${config.pongTimeoutMs}ms; reconnecting")
                }
                if (config.pingIntervalMs > 0 && now - lastPingAt >= config.pingIntervalMs) {
                    lastPingAt = now
                    sendFrame(WsFrame(true, WsOpcode.PING, ByteArray(0)))
                }
                continue
            }
            lastReadAt = System.currentTimeMillis()
            when (frame.opcode) {
                WsOpcode.PING ->
                    sendFrame(WsFrame(true, WsOpcode.PONG, frame.payload))
                WsOpcode.PONG -> Unit // liveness already recorded
                WsOpcode.CLOSE -> {
                    val (code, reason) = parseClosePayload(frame.payload)
                    try {
                        sendFrame(WsFrame(true, WsOpcode.CLOSE, frame.payload))
                    } catch (_: IOException) {
                        // Peer is already gone.
                    }
                    state = McpRelayState.DISCONNECTED
                    listener.onClosed(code, reason, true)
                    return
                }
                WsOpcode.TEXT, WsOpcode.BINARY -> {
                    if (fragmentOpcode != -1) {
                        throw WsProtocolException("new message during fragmented message")
                    }
                    if (frame.fin) {
                        deliver(frame.opcode, frame.payload)
                    } else {
                        fragmentOpcode = frame.opcode
                        fragmentBuffer.reset()
                        fragmentBuffer.write(frame.payload)
                    }
                }
                WsOpcode.CONTINUATION -> {
                    if (fragmentOpcode == -1) {
                        throw WsProtocolException("continuation without a started message")
                    }
                    if (fragmentBuffer.size() + frame.payload.size > config.maxMessageBytes) {
                        throw WsProtocolException(
                            "fragmented message exceeds cap",
                            WsCloseCode.MESSAGE_TOO_BIG,
                        )
                    }
                    fragmentBuffer.write(frame.payload)
                    if (frame.fin) {
                        val opcode = fragmentOpcode
                        val payload = fragmentBuffer.toByteArray()
                        fragmentOpcode = -1
                        fragmentBuffer.reset()
                        deliver(opcode, payload)
                    }
                }
            }
        }
    }

    private fun deliver(opcode: Int, payload: ByteArray) {
        if (opcode == WsOpcode.TEXT) {
            val text = try {
                Charsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(payload)).toString()
            } catch (e: Exception) {
                throw WsProtocolException(
                    "text message is not valid UTF-8",
                    WsCloseCode.INVALID_PAYLOAD,
                )
            }
            listener.onText(text)
        } else {
            listener.onBinary(payload)
        }
    }

    private fun sendFrame(frame: WsFrame) {
        val out = output ?: throw IOException("relay not connected")
        val maskKey = ByteArray(4).also { random.nextBytes(it) }
        val encoded = WsFrameCodec.encode(frame, maskKey)
        synchronized(writeLock) {
            out.write(encoded)
            out.flush()
        }
    }

    /** Read until CRLFCRLF, capped; leaves frame bytes buffered. */
    private fun readHeaderHead(input: InputStream): String {
        val bytes = ByteArrayOutputStream()
        var matched = 0
        val terminator = byteArrayOf(13, 10, 13, 10)
        while (true) {
            val value = input.read()
            if (value < 0) throw EOFException("relay closed during handshake")
            bytes.write(value)
            if (bytes.size() > WsHandshake.MAX_HEADER_BYTES) {
                throw WsProtocolException("handshake response headers too large")
            }
            matched = if (value.toByte() == terminator[matched]) matched + 1
            else if (value == 13) 1 else 0
            if (matched == 4) break
        }
        val head = bytes.toByteArray()
        return String(head, 0, head.size - 4, Charsets.US_ASCII)
    }

    private fun closePayload(code: Int, reason: String): ByteArray {
        val fullReason = reason.toByteArray(Charsets.UTF_8)
        val reasonBytes = fullReason.copyOf(minOf(fullReason.size, 123))
        val payload = ByteArray(2 + reasonBytes.size)
        payload[0] = (code ushr 8).toByte()
        payload[1] = code.toByte()
        reasonBytes.copyInto(payload, 2)
        return payload
    }

    private fun parseClosePayload(payload: ByteArray): Pair<Int, String> {
        if (payload.size < 2) return WsCloseCode.NORMAL to ""
        val code = ((payload[0].toInt() and 0xFF) shl 8) or (payload[1].toInt() and 0xFF)
        val reason = if (payload.size > 2) {
            String(payload, 2, payload.size - 2, Charsets.UTF_8)
        } else {
            ""
        }
        return code to reason
    }

    private fun sleepInterruptibly(ms: Long): Boolean {
        var remaining = ms
        while (remaining > 0) {
            if (!running || userClosed) return false
            val slice = minOf(remaining, 100L)
            try {
                Thread.sleep(slice)
            } catch (_: InterruptedException) {
                return running && !userClosed
            }
            remaining -= slice
        }
        return running && !userClosed
    }

    private fun closeSocket() {
        output = null
        try {
            socket?.close()
        } catch (_: IOException) {
            // Already closed.
        }
        socket = null
    }
}
