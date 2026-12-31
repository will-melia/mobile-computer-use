package com.mobilecomputeruse.app

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class McpTest {
    private val tools = object : Tools {
        override val instructions = "Be nice"
        override val definitions = JSONArray(
            """[{"name":"look","inputSchema":{"type":"object"},"_meta":{"anthropic/alwaysLoad":true}},{"name":"bad"},{"name":"crash"}]"""
        )

        override fun call(name: String, args: JSONObject) = when (name) {
            "look" -> ToolResult("args $args", byteArrayOf(1, 2, 3))
            "bad" -> throw PhoneError("No such button")
            else -> throw IllegalStateException("private detail")
        }
    }
    private val mcp = Mcp(tools, "0.1")

    private fun ask(method: String, params: String = "{}") =
        JSONObject(mcp.handle("""{"jsonrpc":"2.0","id":"a","method":"$method","params":$params}""")!!)
            .also { assertEquals("a", it.get("id")); assertEquals("2.0", it.get("jsonrpc")) }

    private fun errorCode(body: String) = JSONObject(mcp.handle(body)!!).getJSONObject("error").getInt("code")

    @Test fun initializeEchoesAKnownVersionAndElseOffersTheNewest() {
        val known = ask("initialize", """{"protocolVersion":"2025-03-26"}""").getJSONObject("result")
        assertEquals("2025-03-26", known.get("protocolVersion"))
        assertEquals("Be nice", known.get("instructions"))
        assertEquals("phone", known.getJSONObject("serverInfo").get("name"))
        assertEquals("0.1", known.getJSONObject("serverInfo").get("version"))
        assertTrue(known.getJSONObject("capabilities").has("tools"))
        assertEquals("2025-11-25", ask("initialize", """{"protocolVersion":"1999-01-01"}""").getJSONObject("result").get("protocolVersion"))
        assertEquals("2025-11-25", ask("initialize").getJSONObject("result").get("protocolVersion"))
    }

    @Test fun pingAndNumericIds() {
        val reply = JSONObject(mcp.handle("""{"jsonrpc":"2.0","id":7,"method":"ping"}""")!!)
        assertEquals(7, reply.get("id"))
        assertEquals(0, reply.getJSONObject("result").length())
    }

    @Test fun toolDefinitionsPassThroughWithMeta() {
        val list = ask("tools/list").getJSONObject("result").getJSONArray("tools")
        assertEquals(tools.definitions.toString(), list.toString())
        assertTrue(list.getJSONObject(0).getJSONObject("_meta").getBoolean("anthropic/alwaysLoad"))
    }

    @Test fun toolResultWithImage() {
        val result = ask("tools/call", """{"name":"look","arguments":{"x":1}}""").getJSONObject("result")
        assertFalse(result.getBoolean("isError"))
        val content = result.getJSONArray("content")
        assertEquals("""args {"x":1}""", content.getJSONObject(0).get("text"))
        val image = content.getJSONObject(1)
        assertEquals("image", image.get("type"))
        assertEquals("image/jpeg", image.get("mimeType"))
        assertEquals("AQID", image.get("data"))
    }

    @Test fun toolFailuresAreResultsNotProtocolErrors() {
        val bad = ask("tools/call", """{"name":"bad"}""").getJSONObject("result")
        assertTrue(bad.getBoolean("isError"))
        assertEquals("No such button", bad.getJSONArray("content").getJSONObject(0).get("text"))
        val crash = ask("tools/call", """{"name":"crash","arguments":null}""").getJSONObject("result")
        assertTrue(crash.getBoolean("isError"))
        val text = crash.getJSONArray("content").getJSONObject(0).getString("text")
        assertTrue(text, "IllegalStateException" in text && "private detail" !in text)
    }

    @Test fun protocolErrors() {
        assertEquals(-32602, ask("tools/call", """{"name":"nope"}""").getJSONObject("error").get("code"))
        assertEquals(-32602, ask("tools/call", """{"name":"look","arguments":[1]}""").getJSONObject("error").get("code"))
        assertEquals(-32601, ask("resources/list").getJSONObject("error").get("code"))
        assertEquals(-32700, errorCode("{nope"))
        assertEquals(-32700, errorCode("[".repeat(500_000)))
        assertEquals(-32600, errorCode("[]"))
        assertEquals(-32600, errorCode("{}"))
        assertEquals(-32600, errorCode("""{"id":null,"method":"ping"}"""))
    }

    @Test fun notificationsAndResponsesGetNoReply() {
        assertNull(mcp.handle("""{"jsonrpc":"2.0","method":"notifications/initialized"}"""))
        assertNull(mcp.handle("""{"jsonrpc":"2.0","id":1,"result":{}}"""))
    }
}
