package com.mobilecomputeruse.app

import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.Principal
import java.security.PrivateKey
import java.security.cert.X509Certificate
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509ExtendedKeyManager

/** An HTTP status with a JSON body, or an empty one. */
class Reply(val status: Int, val json: String = "")

class Limits(
    val connections: Int = 16,
    val perPeer: Int = 8, // so that one stranger cannot use them all up
    val handshakeMs: Long = 10_000,
    val requestMs: Long = 10_000,
    val idleMs: Long = 30_000,
    val writeMs: Long = 30_000,
    val lingerMs: Long = 1_000,
)

/**
 * A small HTTP/1.1 server for POST /mcp and POST /pair, written to be left open on a network with strangers on it.
 * [secure] turns an accepted socket into a TLS one and does the handshake; tests can leave it plain.
 */
class HttpServer(
    private val server: ServerSocket,
    private val secure: (Socket) -> Socket,
    private val authorized: (token: String) -> Boolean,
    private val mcp: (body: String) -> String?,
    private val pair: (body: String) -> Reply,
    private val limits: Limits = Limits(),
    private val allowed: (InetAddress) -> Boolean = ::isLocalPeer,
) {
    private class Head(val method: String, val path: String, val headers: Map<String, String>)
    private class Refused(val reply: Reply) : Exception()

    private val open = ConcurrentHashMap.newKeySet<Socket>()
    private val workers = ThreadPoolExecutor(0, limits.connections, 5, TimeUnit.SECONDS, SynchronousQueue()) { Thread(it, "phone-http") }

    // Socket timeouts only limit a single read, and never a write. One alarm per phase stops slow senders and readers alike.
    private val alarms = ScheduledThreadPoolExecutor(1) { Thread(it, "phone-http-alarm") }.apply { removeOnCancelPolicy = true }

    fun start() = Thread(::accept, "phone-http-accept").start()

    /** Closes everything, and interrupts tool calls that are still running. */
    fun stop() {
        runCatching { server.close() }
        workers.shutdownNow()
        alarms.shutdownNow()
        open.forEach(::cut) // after shutdownNow, so a socket accepted just now is either seen here or refused by the pool
    }

    private fun accept() {
        while (!server.isClosed) {
            val socket = try {
                server.accept()
            } catch (_: IOException) {
                if (!server.isClosed) Thread.sleep(100) // out of file descriptors, or the peer already left
                continue
            }
            if (!allowed(socket.inetAddress) || open.count { it.inetAddress == socket.inetAddress } >= limits.perPeer) {
                runCatching { socket.close() }
                continue
            }
            open += socket
            try {
                workers.execute { serve(socket) }
            } catch (_: Throwable) { // too many connections, stopped, or no memory for a thread
                open -= socket
                runCatching { socket.close() }
            }
        }
    }

    private fun serve(raw: Socket) {
        var socket = raw
        try {
            raw.tcpNoDelay = true
            socket = within(raw, limits.handshakeMs) { secure(raw) }
            val input = BufferedInputStream(socket.getInputStream())
            val output = socket.getOutputStream()
            var wait = limits.requestMs
            while (true) {
                within(raw, wait) { // until the first byte of the next request
                    input.mark(1)
                    if (input.read() < 0) return
                    input.reset()
                }
                if (!exchange(raw, input, output)) return
                wait = limits.idleMs
            }
        } catch (_: Throwable) {
            // A broken connection must never take the app down. Nothing is logged: it could hold secrets.
        } finally {
            runCatching { within(raw, limits.lingerMs) { socket.close() } } // TLS says goodbye, which can block
            runCatching { raw.close() }
            open -= raw
        }
    }

    /** One request and its reply. Returns whether the connection can be used again. */
    private fun exchange(raw: Socket, input: InputStream, output: OutputStream): Boolean {
        val (head, body) = try {
            within(raw, limits.requestMs) { readHead(input).let { it to readBody(input, admit(it)) } }
        } catch (e: Refused) {
            within(raw, limits.writeMs) { send(output, e.reply, close = true) }
            // Closing with unread data resets the connection, and the peer could lose the reply. So let it finish first.
            within(raw, limits.lingerMs) {
                val scrap = ByteArray(8192)
                var left = MAX_BODY
                while (left > 0) left -= input.read(scrap).also { if (it < 0) return false }
            }
            return false
        }
        // No time limit here: a tool may take a minute.
        val reply = try {
            if (head.path == "/pair") pair(body) else mcp(body)?.let { Reply(200, it) } ?: Reply(202)
        } catch (e: Exception) {
            refusal(500, "Unexpected error (${e.javaClass.simpleName})").reply
        }
        val close = head.headers["connection"].orEmpty().contains("close", ignoreCase = true)
        within(raw, limits.writeMs) { send(output, reply, close) }
        return !close
    }

    /** Decides from the head alone whether the body is wanted, and returns its length. */
    private fun admit(head: Head): Int {
        val headers = head.headers
        if ("origin" in headers) throw refusal(403, "Web pages may not use this server")
        val pairing = head.path == "/pair"
        if (!pairing) {
            val token = BEARER.matchEntire(headers["authorization"].orEmpty())?.groupValues?.get(1)
            if (token == null || !authorized(token)) throw refusal(401, "This computer is not paired with the phone")
            if (head.path != "/mcp") throw refusal(404, "Not found")
        }
        if (head.method != "POST") throw refusal(405, "Use POST")
        if ("transfer-encoding" in headers) throw refusal(501, "Transfer-Encoding is not supported")
        val length = headers["content-length"] ?: throw refusal(411, "Content-Length is required")
        if (!length.matches(DIGITS)) throw refusal(400, "Bad Content-Length") // repeated headers fail here too
        val max = if (pairing) MAX_PAIR_BODY else MAX_BODY
        return length.toBigInteger().takeIf { it <= max.toBigInteger() }?.toInt() ?: throw refusal(413, "Body too large")
    }

    private fun readHead(input: InputStream): Head {
        val text = StringBuilder()
        while (!text.endsWith("\r\n\r\n")) {
            if (text.length >= MAX_HEAD) throw refusal(431, "Headers too large")
            val byte = input.read()
            if (byte < 0) throw EOFException()
            text.append(byte.toChar())
        }
        val lines = text.dropLast(4).split("\r\n")
        if (lines.any { line -> line.any { (it < ' ' && it != '\t') || it == '\u007f' } }) throw refusal(400, "Bad request")
        if (lines.size - 1 > MAX_HEADERS) throw refusal(431, "Too many headers")
        val (method, path) = REQUEST_LINE.matchEntire(lines[0])?.destructured ?: throw refusal(400, "Bad request line")
        val headers = HashMap<String, String>()
        for (line in lines.drop(1)) {
            val name = line.substringBefore(':', "").lowercase()
            if (!name.matches(HEADER_NAME)) throw refusal(400, "Bad header")
            // Repeats are joined, which makes a second Content-Length or Authorization invalid.
            headers.merge(name, line.substringAfter(':').trim()) { a, b -> "$a, $b" }
        }
        return Head(method, path, headers)
    }

    private fun readBody(input: InputStream, length: Int): String {
        val body = ByteArray(length)
        var got = 0
        while (got < length) got += input.read(body, got, length - got).also { if (it < 0) throw EOFException() }
        return String(body)
    }

    private fun send(output: OutputStream, reply: Reply, close: Boolean) {
        val body = reply.json.toByteArray()
        val head = buildString {
            append("HTTP/1.1 ${reply.status} \r\nContent-Length: ${body.size}\r\n")
            if (body.isNotEmpty()) append("Content-Type: application/json\r\n")
            if (reply.status == 401) append("WWW-Authenticate: Bearer\r\n")
            if (reply.status == 405) append("Allow: POST\r\n")
            if (close) append("Connection: close\r\n")
            append("\r\n")
        }
        output.write(head.toByteArray() + body)
        output.flush()
    }

    private fun refusal(status: Int, message: String) = Refused(Reply(status, JSONObject().put("error", message).toString()))

    /** Runs [block], and breaks the connection if it takes too long, which makes any blocked read or write fail. */
    private inline fun <T> within(raw: Socket, ms: Long, block: () -> T): T {
        val alarm = alarms.schedule({ cut(raw) }, ms, TimeUnit.MILLISECONDS)
        try {
            return block()
        } finally {
            alarm.cancel(false)
        }
    }

    /** Ends all traffic but leaves closing to the worker, so the descriptor is not reused under its feet. */
    private fun cut(raw: Socket) {
        runCatching { raw.shutdownInput() }
        runCatching { raw.shutdownOutput() }
    }

    private companion object {
        const val MAX_HEAD = 16 * 1024
        const val MAX_HEADERS = 64
        const val MAX_BODY = 1024 * 1024
        const val MAX_PAIR_BODY = 4 * 1024 // strangers can send these
        val REQUEST_LINE = Regex("([A-Z]{1,16}) (/[!-~]{0,255}) HTTP/1\\.1")
        val HEADER_NAME = Regex("[!#$%&'*+.^_`|~0-9a-z-]+")
        val BEARER = Regex("(?i)Bearer +([!-~]+)")
        val DIGITS = Regex("[0-9]+")
    }
}

/** Listens on all addresses. The old socket may still be in TIME_WAIT when the service restarts, hence reuseAddress. */
fun listen(port: Int) = ServerSocket().apply {
    try {
        reuseAddress = true
        bind(InetSocketAddress(port))
    } catch (e: IOException) {
        close()
        throw e
    }
}

/** Home network addresses only: on mobile data the phone can have an IPv6 address the whole internet can reach. */
fun isLocalPeer(address: InetAddress): Boolean {
    var b = address.address.map { it.toInt() and 0xff }
    if (b.size == 16 && b.take(10).all { it == 0 } && b[10] == 0xff && b[11] == 0xff) b = b.drop(12) // IPv4 in IPv6
    return if (b.size == 4) {
        b[0] == 127 || b[0] == 10 || (b[0] == 172 && b[1] in 16..31) || (b[0] == 192 && b[1] == 168) || (b[0] == 169 && b[1] == 254)
    } else {
        address.isLoopbackAddress || (b[0] == 0xfe && b[1] and 0xc0 == 0x80) || (b[0] and 0xfe == 0xfc)
    }
}

/** The [HttpServer] `secure` step for one EC key and certificate. */
fun tls(key: PrivateKey, certificate: X509Certificate): (Socket) -> Socket {
    // Not KeyManagerFactory: Android's skips keys it cannot load, leaving a server that fails every handshake.
    val keys = object : X509ExtendedKeyManager() {
        override fun chooseServerAlias(type: String?, issuers: Array<Principal>?, socket: Socket?) = alias(type)
        override fun chooseEngineServerAlias(type: String?, issuers: Array<Principal>?, engine: SSLEngine?) = alias(type)
        override fun getServerAliases(type: String?, issuers: Array<Principal>?) = alias(type)?.let { arrayOf(it) }
        override fun getCertificateChain(alias: String?) = arrayOf(certificate)
        override fun getPrivateKey(alias: String?) = key
        override fun chooseClientAlias(types: Array<String>?, issuers: Array<Principal>?, socket: Socket?) = null
        override fun getClientAliases(type: String?, issuers: Array<Principal>?) = null
        private fun alias(type: String?) = "phone".takeIf { type == "EC" }
    }
    val context = SSLContext.getInstance("TLS").apply { init(arrayOf(keys), null, null) }
    return { raw ->
        val socket = context.socketFactory.createSocket(raw, raw.inetAddress.hostAddress, raw.port, true) as SSLSocket
        socket.useClientMode = false
        socket.enabledProtocols = arrayOf("TLSv1.3", "TLSv1.2")
        socket.startHandshake()
        socket
    }
}
