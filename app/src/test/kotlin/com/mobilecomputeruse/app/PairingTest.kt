package com.mobilecomputeruse.app

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.Executors

class PairingTest {
    private var time = 0L
    private val pairing = Pairing { time }
    private val saved = java.util.Collections.synchronizedMap(HashMap<String, String>())
    private val fp = "ab".repeat(32)
    private val nonce = "0123456789abcdef".repeat(2)

    private fun request(code: String, seenFp: String = fp, name: String = "Mac") = JSONObject()
        .put("name", name).put("nonce", nonce)
        .put("proof", hmacHex(code.replace("-", ""), "client|$seenFp|$nonce")).toString()

    private fun send(body: String) = pairing.answer(body, fp, "Pixel 7") { hash, name -> saved[hash] = name }

    @Test fun hmacMatchesTheRfcVector() = assertEquals(
        "5bdcc146bf60754e6a042426089575c75a003f089d2739839dec58b964ec3843", hmacHex("Jefe", "what do ya want for nothing?")
    )

    @Test fun rightCodeGivesATokenOnce() {
        val code = pairing.open()
        assertTrue(code, code.matches(Regex("([0-9A-HJKMNP-TV-Z]{4}-){2}[0-9A-HJKMNP-TV-Z]{4}")))
        assertEquals(PairingState.Open(code), pairing.state.value)
        val reply = send(request(code, name = "  Will's\n\u202EMac "))
        assertEquals(200, reply.status)
        val json = JSONObject(reply.json)
        val token = json.getString("token")
        assertTrue(token.matches(Regex("[0-9a-f]{64}")))
        assertEquals(hmacHex(code.replace("-", ""), "server|$fp|$nonce|$token"), json.get("proof"))
        assertEquals("Pixel 7", json.get("device"))
        assertEquals(mapOf(sha256Hex(token.toByteArray()) to "Will'sMac"), saved)
        assertEquals(PairingState.Paired("Will'sMac"), pairing.state.value)
        assertTrue(knownToken(token, saved.keys + "0".repeat(64)))
        assertFalse(knownToken(token.reversed(), saved.keys))

        assertEquals(403, send(request(code)).status)
        assertEquals(1, saved.size)
    }

    @Test fun manInTheMiddleFails() {
        val code = pairing.open()
        assertEquals(403, send(request(code, seenFp = "cd".repeat(32))).status)
        assertTrue(saved.isEmpty())
        assertEquals(200, send(request(code)).status)
    }

    @Test fun fiveWrongTriesDropTheCode() {
        val code = pairing.open()
        repeat(4) { assertEquals(403, send(request("WRONG")).status) }
        assertEquals(PairingState.Open(code), pairing.state.value)
        assertEquals(403, send(request("WRONG")).status)
        assertEquals(PairingState.TooManyTries, pairing.state.value)
        assertEquals(403, send(request(code)).status)
        assertTrue(saved.isEmpty())
        val next = pairing.open()
        assertNotEquals(code, next)
        assertEquals(200, send(request(next)).status)
    }

    @Test fun codeExpires() {
        val code = pairing.open()
        assertEquals(300, pairing.secondsLeft())
        time = 299_999
        assertEquals(1, pairing.secondsLeft())
        time = 300_000
        assertEquals(403, send(request(code)).status)
        assertEquals(PairingState.Expired, pairing.state.value)
        assertEquals(0, pairing.secondsLeft())
    }

    @Test fun closedAndMalformed() {
        assertEquals(403, send("{}").status)
        val code = pairing.open()
        val bad = listOf("", "[]", "{", "{}", "{\"a\":".repeat(800), """{"nonce":"x","proof":"y"}""", """{"nonce":1,"proof":2}""")
        for (body in bad) assertEquals(403, send(body).status)
        assertEquals(200, send(request(code)).status) // junk does not use up tries
        val second = pairing.open()
        pairing.close()
        assertEquals(PairingState.Closed, pairing.state.value)
        assertEquals(403, send(request(second)).status)
    }

    @Test fun onlyOneOfManyAtOnceWins() {
        val body = request(pairing.open())
        val pool = Executors.newFixedThreadPool(8)
        val replies = (1..50).map { pool.submit<Reply> { send(body) } }.map { it.get().status }
        pool.shutdown()
        assertEquals(1, replies.count { it == 200 })
        assertEquals(1, saved.size)
    }
}
