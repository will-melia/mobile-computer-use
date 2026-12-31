package com.mobilecomputeruse.app

import org.json.JSONArray
import org.json.JSONObject

/** A problem to report to Claude as the tool result, in words it can act on. */
class PhoneError(message: String) : Exception(message)

/** What one tool call returns: text, and sometimes a screenshot. */
class ToolResult(val text: String, val jpeg: ByteArray? = null)

/** The MCP tools. The server only knows this interface; PhoneTools implements it on the accessibility service. */
interface Tools {
    /** MCP server instructions, sent once per session. */
    val instructions: String

    /** The `tools` array of an MCP tools/list result. */
    val definitions: JSONArray

    /** Runs one tool. Throws PhoneError for anything Claude should be told. Safe to call from any thread. */
    fun call(name: String, args: JSONObject): ToolResult
}
