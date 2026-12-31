package com.mobilecomputeruse.app

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.json.JSONTokener
import java.util.Base64

/** Stateless MCP over JSON-RPC: one message in, one reply out. Knows nothing about HTTP or Android. */
class Mcp(private val tools: Tools, private val version: String) {
    private class RpcError(val code: Int, message: String) : Exception(message)

    /** The reply, or null when the message was a notification or a response and gets none. */
    fun handle(body: String): String? {
        val message = try {
            JSONTokener(body).nextValue()
        } catch (_: JSONException) {
            return error(null, -32700, "Parse error")
        } catch (_: StackOverflowError) { // the parser recurses, so deep nesting ends here
            return error(null, -32700, "Parse error")
        }
        if (message !is JSONObject) return error(null, -32600, "Expected one JSON-RPC message")
        val method = message.opt("method") as? String
        val id = message.opt("id")
        if (method == null && (message.has("result") || message.has("error"))) return null
        if (method != null && !message.has("id")) return null
        if (method == null || (id !is String && id !is Number)) return error(null, -32600, "Invalid request")
        return try {
            val params = message.optJSONObject("params") ?: JSONObject()
            reply(id).put("result", result(method, params)).toString()
        } catch (e: RpcError) {
            error(id, e.code, e.message)
        }
    }

    private fun result(method: String, params: JSONObject): JSONObject = when (method) {
        "initialize" -> JSONObject()
            .put("protocolVersion", (params.opt("protocolVersion") as? String).takeIf { it in VERSIONS } ?: VERSIONS[0])
            .put("capabilities", JSONObject().put("tools", JSONObject()))
            .put("serverInfo", JSONObject().put("name", "phone").put("version", version))
            .put("instructions", tools.instructions)
        "ping" -> JSONObject()
        "tools/list" -> JSONObject().put("tools", tools.definitions)
        "tools/call" -> call(params)
        else -> throw RpcError(-32601, "Method not found: $method")
    }

    private fun call(params: JSONObject): JSONObject {
        val name = params.opt("name") as? String ?: throw RpcError(-32602, "Missing tool name")
        val known = tools.definitions.let { all -> (0 until all.length()).any { all.getJSONObject(it).opt("name") == name } }
        if (!known) throw RpcError(-32602, "Unknown tool: $name")
        val args = if (params.isNull("arguments")) JSONObject()
        else params.optJSONObject("arguments") ?: throw RpcError(-32602, "arguments must be an object")

        val content = JSONArray()
        val failed = try {
            val result = tools.call(name, args)
            content.put(text(result.text))
            result.jpeg?.let {
                content.put(
                    JSONObject().put("type", "image").put("mimeType", "image/jpeg")
                        .put("data", Base64.getEncoder().encodeToString(it))
                )
            }
            false
        } catch (e: PhoneError) {
            content.put(text(e.message.orEmpty()))
            true
        } catch (e: Throwable) { // also OutOfMemoryError and the like: Claude must always get an answer
            content.put(text("The phone app hit an unexpected error (${e.javaClass.simpleName})."))
            true
        }
        return JSONObject().put("content", content).put("isError", failed)
    }

    private fun text(s: String) = JSONObject().put("type", "text").put("text", s)

    private fun reply(id: Any?) = JSONObject().put("jsonrpc", "2.0").put("id", id ?: JSONObject.NULL)

    private fun error(id: Any?, code: Int, message: String?) =
        reply(id).put("error", JSONObject().put("code", code).put("message", message)).toString()

    private companion object {
        val VERSIONS = listOf("2025-11-25", "2025-06-18", "2025-03-26", "2024-11-05")
    }
}
