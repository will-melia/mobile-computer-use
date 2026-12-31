package com.mobilecomputeruse.app

import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.Socket
import java.security.KeyStore
import java.security.PrivateKey
import java.security.cert.X509Certificate
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509TrustManager

class HttpServerTest {
    private val sockets = ArrayList<Socket>()
    private var server: HttpServer? = null
    private var port = 0
    @Volatile private var token = "good"
    @Volatile private var handler: (String) -> String? = { "echo $it" }

    private fun start(
        limits: Limits = Limits(),
        secure: (Socket) -> Socket = { it },
        allowed: (InetAddress) -> Boolean = ::isLocalPeer,
    ) {
        val listener = listen(0)
        port = listener.localPort
        server = HttpServer(listener, secure, { it == token }, { handler(it) }, { Reply(403, "pair $it") }, limits, allowed).also { it.start() }
    }

    @After fun stop() {
        sockets.forEach { it.close() }
        server?.stop()
    }

    private fun connect() = Socket(InetAddress.getLoopbackAddress(), port).also { it.soTimeout = 8_000; sockets += it }

    private fun Socket.send(text: String) = apply { getOutputStream().run { write(text.toByteArray()); flush() } }

    private fun Socket.line(): String {
        val line = StringBuilder()
        while (!line.endsWith("\r\n")) line.append(getInputStream().read().also { if (it < 0) throw IOException("closed") }.toChar())
        return line.dropLast(2).toString()
    }

    /** Status and body of the next reply. */
    private fun Socket.reply(): Pair<Int, String> {
        val status = line().split(" ")[1].toInt()
        val head = generateSequence { line().ifEmpty { null } }.toList()
        val length = head.first { it.startsWith("Content-Length: ") }.substringAfter(": ").toInt()
        return status to String(getInputStream().readNBytes(length))
    }

    private fun Socket.closedByServer() = try {
        getInputStream().read() == -1
    } catch (e: java.net.SocketTimeoutException) {
        false
    } catch (_: IOException) {
        true
    }

    private fun post(body: String, path: String = "/mcp", auth: String = "Bearer good", extra: String = "") =
        "POST $path HTTP/1.1\r\nHost: x\r\nAuthorization: $auth\r\n${extra}Content-Length: ${body.toByteArray().size}\r\n\r\n$body"

    private fun status(raw: String) = connect().send(raw).run { reply().first.also { assertTrue("kept open: $raw", closedByServer()) } }

    @Test fun keepAliveAndUtf8() {
        start()
        val socket = connect().send(post("héllo") + post("two")) // pipelined
        assertEquals(200 to "echo héllo", socket.reply())
        assertEquals(200 to "echo two", socket.reply())
        handler = { null }
        assertEquals(202 to "", socket.send(post("note")).reply())
        handler = { error("boom") }
        assertEquals(500, socket.send(post("x")).reply().first)
        handler = { "still here" }
        assertEquals(200 to "still here", socket.send(post("x", extra = "Connection: close\r\n")).reply())
        assertTrue(socket.closedByServer())
    }

    @Test fun authComesFirstAndTakesEffectAtOnce() {
        start(Limits(lingerMs = 50))
        val called = AtomicBoolean()
        handler = { called.set(true); "" }
        assertEquals(401, status(post("x", auth = "Bearer bad")))
        assertEquals(401, status(post("x", auth = "Basic good")))
        assertEquals(401, status("GET /mcp HTTP/1.1\r\n\r\n"))
        assertEquals(401, status("GET /other HTTP/1.1\r\n\r\n"))
        assertEquals(401, status(post("x", extra = "Authorization: Bearer good\r\n")))
        // The answer comes before the body does.
        assertEquals(401, connect().send("POST /mcp HTTP/1.1\r\nContent-Length: 1000\r\n\r\n").reply().first)
        assertFalse(called.get())
        val socket = connect().send(post("x"))
        assertEquals(200, socket.reply().first)
        token = "changed"
        assertEquals(401, socket.send(post("x")).reply().first)
    }

    @Test fun refusalSurvivesALargeUnreadBody() {
        start()
        repeat(20) {
            connect().use { assertEquals(401, it.send(post("x".repeat(900_000), auth = "Bearer bad")).reply().first) }
        }
    }

    @Test fun routes() {
        start(Limits(lingerMs = 50))
        val auth = "Authorization: bearer good\r\n"
        assertEquals(405, status("GET /mcp HTTP/1.1\r\n$auth\r\n"))
        assertEquals(405, status("DELETE /mcp HTTP/1.1\r\n$auth\r\n"))
        assertEquals(405, status("GET /pair HTTP/1.1\r\n\r\n"))
        assertEquals(404, status(post("x", path = "/other")))
        assertEquals(403, status(post("x", extra = "Origin: https://evil.example\r\n")))
        assertEquals(403, status(post("x", path = "/pair", extra = "Origin: null\r\n")))
        assertEquals(403 to "pair code", connect().send(post("code", path = "/pair", auth = "none")).reply())
    }

    @Test fun badRequests() {
        start(Limits(lingerMs = 50))
        val start = "POST /mcp HTTP/1.1\r\nAuthorization: Bearer good\r\n"
        assertEquals(501, status(start + "Transfer-Encoding: chunked\r\n\r\n0\r\n\r\n"))
        assertEquals(501, status(start + "Content-Length: 1\r\nTransfer-Encoding: chunked\r\n\r\nx"))
        assertEquals(411, status(start + "\r\n"))
        for (length in listOf("-1", "+1", "1x", "", "0x1", "1, 1", "1\r\nContent-Length: 1", "1\r\ncontent-length: 2")) {
            assertEquals(length, 400, status(start + "Content-Length: $length\r\n\r\nx"))
        }
        assertEquals(413, status(start + "Content-Length: 1048577\r\n\r\n"))
        assertEquals(413, status(start + "Content-Length: 99999999999999999999\r\n\r\n"))
        assertEquals(413, status(post("x".repeat(5000), path = "/pair")))
        val lines = listOf("GET", "GET /mcp", "GET /mcp HTTP/1.0", "GET  /mcp HTTP/1.1", "get /mcp HTTP/1.1", "GET http://x/ HTTP/1.1", "", "GET /mcp HTTP/1.1\nA: b")
        for (line in lines) assertEquals(line, 400, status("$line\r\nHost: x\r\n\r\n"))
        for (header in listOf("no colon", ": empty", "Space : x", " folded: x", "A: b\u0000c")) {
            assertEquals(header, 400, status("$start$header\r\n\r\n"))
        }
        assertEquals(431, status(start + "A: ${"x".repeat(20_000)}\r\n\r\n"))
        assertEquals(431, status(start + (1..70).joinToString("") { "A$it: x\r\n" } + "\r\n"))
        assertEquals(200, connect().send(post("x".repeat(1024 * 1024))).reply().first)
    }

    @Test fun slowPeersAreCutButSlowToolsAreNot() {
        start(Limits(requestMs = 400, idleMs = 700))
        assertTrue(connect().closedByServer()) // says nothing
        val dripping = connect() // each byte arrives in time, the whole request does not
        val began = System.nanoTime()
        try {
            while (true) { dripping.send("P"); Thread.sleep(50) }
        } catch (_: IOException) {
        }
        assertTrue(System.nanoTime() - began < 5e9)
        assertTrue(connect().send("POST /mcp HTTP/1.1\r\nAuthorization: Bearer good\r\nContent-Length: 9\r\n\r\nx").closedByServer())

        handler = { if (it == "slow") Thread.sleep(1_500); it }
        val slow = connect().send(post("slow"))
        assertEquals(200 to "ping", connect().send(post("ping")).reply())
        assertEquals(200 to "slow", slow.reply())
        assertTrue(slow.closedByServer()) // idle
    }

    @Test fun peerThatNeverReadsIsCut() {
        start(Limits(writeMs = 300))
        handler = { "x".repeat(30_000_000) }
        val socket = connect().send(post("x"))
        Thread.sleep(1_000)
        assertTrue(try { socket.getInputStream().readAllBytes().size < 30_000_000 } catch (_: IOException) { true })
        assertEquals(0, workersLeft())
    }

    @Test fun connectionLimit() {
        start(Limits(connections = 2))
        val held = List(2) { connect().send(post("x")).also { it.reply() } }
        assertTrue(connect().closedByServer())
        held[0].close()
        val deadline = System.nanoTime() + 3e9.toLong()
        var ok = false
        while (!ok && System.nanoTime() < deadline) ok = runCatching { connect().send(post("x")).reply().first == 200 }.getOrDefault(false)
        assertTrue(ok)
    }

    @Test fun strangersAreCut() {
        start(allowed = { false })
        assertTrue(connect().closedByServer())
    }

    @Test fun peerFilter() {
        val yes = listOf("127.0.0.1", "10.1.2.3", "172.16.0.1", "172.31.9.9", "192.168.1.5", "169.254.1.1", "::1", "fe80::1", "fd12::1", "fc00::1")
        val no = listOf("8.8.8.8", "172.15.0.1", "172.32.0.1", "192.169.0.1", "100.64.0.1", "0.0.0.0", "2001:db8::1", "fec0::1", "::", "::10.0.0.1")
        for (a in yes) assertTrue(a, isLocalPeer(InetAddress.getByName(a)))
        for (a in no) assertFalse(a, isLocalPeer(InetAddress.getByName(a)))
        assertTrue(isLocalPeer(mapped(192, 168, 1, 5)))
        assertFalse(isLocalPeer(mapped(8, 8, 8, 8)))
    }

    /** Java turns ::ffff:a.b.c.d into an Inet4Address itself, except through this call. */
    private fun mapped(vararg v4: Int) = java.net.Inet6Address.getByAddress(
        null, ByteArray(10) + byteArrayOf(-1, -1) + v4.map { it.toByte() }.toByteArray(), 0
    ).also { assertEquals(16, it.address.size) }

    private fun workersLeft(prefix: String = "phone-http"): Int {
        fun count() = Thread.getAllStackTraces().keys.count { it.name == prefix && it.isAlive && it.stackTrace.any { f -> f.methodName == "serve" } }
        val deadline = System.nanoTime() + 5e9.toLong()
        while (count() > 0 && System.nanoTime() < deadline) Thread.sleep(20)
        return count()
    }

    @Test fun stopEndsEverythingAndThePortCanBeUsedAgain() {
        start()
        val running = CountDownLatch(1)
        val interrupted = CountDownLatch(1)
        handler = {
            if (it == "slow") try {
                running.countDown()
                Thread.sleep(60_000)
            } catch (e: InterruptedException) {
                interrupted.countDown()
                throw e
            }
            "ok"
        }
        val idle = connect().send(post("x")).also { it.reply() }
        val slow = connect().send(post("slow"))
        assertTrue(running.await(3, TimeUnit.SECONDS))
        server!!.stop()
        server!!.stop()
        assertTrue(interrupted.await(3, TimeUnit.SECONDS))
        assertTrue(idle.closedByServer())
        assertTrue(slow.closedByServer())
        val deadline = System.nanoTime() + 5e9.toLong()
        fun threads() = Thread.getAllStackTraces().keys.filter { it.name.startsWith("phone-http") }
        while (threads().isNotEmpty() && System.nanoTime() < deadline) Thread.sleep(20)
        assertEquals(emptyList<Thread>(), threads())
        listen(port).close()
    }

    @Test fun realTls() {
        val file = File.createTempFile("server", ".p12").also { it.delete() }
        val keytool = File(System.getProperty("java.home"), "bin/keytool").path
        val made = ProcessBuilder(
            keytool, "-genkeypair", "-alias", "a", "-keyalg", "EC", "-groupname", "secp256r1", "-dname", "CN=test",
            "-storetype", "PKCS12", "-keystore", file.path, "-storepass", "secret"
        ).redirectErrorStream(true).start()
        val log = made.inputStream.bufferedReader().readText()
        assertEquals(log, 0, made.waitFor())
        val store = KeyStore.getInstance("PKCS12").apply { load(ByteArrayInputStream(file.readBytes()), "secret".toCharArray()) }
        file.delete()
        val certificate = store.getCertificate("a") as X509Certificate
        start(Limits(handshakeMs = 500), secure = tls(store.getKey("a", "secret".toCharArray()) as PrivateKey, certificate))

        val trustAll = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<X509Certificate>, type: String) {}
            override fun checkServerTrusted(chain: Array<X509Certificate>, type: String) {}
            override fun getAcceptedIssuers() = emptyArray<X509Certificate>()
        }
        val context = SSLContext.getInstance("TLS").apply { init(null, arrayOf(trustAll), null) }
        for (version in listOf("TLSv1.3", "TLSv1.2")) {
            val socket = (context.socketFactory.createSocket(InetAddress.getLoopbackAddress(), port) as SSLSocket).also { sockets += it }
            socket.enabledProtocols = arrayOf(version)
            socket.startHandshake()
            assertEquals(version, socket.session.protocol)
            assertArrayEquals(certificate.encoded, socket.session.peerCertificates.single().encoded)
            repeat(2) { assertEquals(200 to "echo hi", socket.send(post("hi")).reply()) }
            assertEquals(401, socket.send(post("x".repeat(500_000), auth = "Bearer bad")).reply().first)
        }
        assertTrue(connect().closedByServer()) // never starts the handshake
        assertTrue(connect().send("GET / HTTP/1.1\r\n\r\n").run { getInputStream().readAllBytes().let { "HTTP" !in String(it) } })
        assertEquals(0, workersLeft())
    }
}
