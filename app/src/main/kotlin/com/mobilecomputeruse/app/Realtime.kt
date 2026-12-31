package com.mobilecomputeruse.app

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.util.Base64

// The conversation with the voice model, in the events of the OpenAI Realtime API. Pure, so it is unit tested;
// Voice does the sound, the network and the tools.

private const val PRUNE_AT = 40_000    // tokens: from here on the oldest screens are taken out, as every reply pays for them again
private const val KEEP_SCREENS = 4
private const val REPLY_WAIT = 6_000L  // the model always answers a turn; if not within this, carry on without

/** A tool the model wants to use. */
class ToolCall(val id: String, val name: String, val args: JSONObject)

/** A spoken item that was cut short, and how much of it the user heard. */
data class Heard(val itemId: String, val ms: Long)

/** What the conversation needs from the outside. Nothing here may block. */
interface Hearing {
    fun send(event: JSONObject)
    fun play(itemId: String, pcm: ByteArray)

    /** Stops at once, and says what was still to be heard. */
    fun hush(): List<Heard>

    /** Does it in the background, one after another, and hands the result to [Realtime.toolDone]. */
    fun run(call: ToolCall)

    /** Ends what [run] is doing, and everything after it. Each still gets its toolDone. */
    fun stopWork()

    /** What the model is saying, so far. */
    fun caption(text: String)

    /** The user is done: close when the last words have been heard. */
    fun goodbye()
    fun problem(message: String)
}

/** Not thread safe: call it from one thread. */
class Realtime(private val instructions: String, tools: JSONArray, private val out: Hearing, private val now: () -> Long) {
    private val tools = JSONArray().apply {
        for (i in 0 until tools.length()) tools.getJSONObject(i).let { t ->
            put(function(t.getString("name"), t.getString("description"), t.getJSONObject("inputSchema")))
        }
        val nothing = JSONObject().put("type", "object").put("properties", JSONObject())
        put(function(STOP, "Stop the work on the phone at once, when the user says stop, wait or never mind.", nothing))
        put(function(WAIT, "Say nothing. For sound that was not meant for you: noise, a TV, music, other people, or the user thinking aloud.", nothing))
        put(function(END, "Close the conversation, when the user says goodbye or that this was all. Say at most a word of goodbye with it.", nothing))
    }

    /** The microphone may only be sent from here on. */
    var ready = false
        private set

    /** Is there a reply under way, or about to be? */
    val thinking get() = active != null || asked || awaited
    var userTalking = false
        private set
    val working get() = running.isNotEmpty()

    private var active: String? = null      // the reply being made
    private var muted: String? = null       // a reply the user talked over: what still arrives of it is not played
    private var asked = false               // response.create was sent, and no reply has started yet
    private var awaited = false             // the user finished a turn, which the model answers by itself
    private var awaitedAt = 0L
    private var unanswered = false          // there are results the model has not reacted to
    private val unconfirmed = mutableSetOf<String>() // results the server has not said it has yet
    private var carried = false             // the reply being made is the first to know about some results
    private var ending = false
    private var caption = StringBuilder()
    private val calls = mutableListOf<Pair<String, ToolCall>>() // of the reply being made, by its id
    private val running = mutableSetOf<String>()
    private val callItems = mutableMapOf<String, String>()      // call id -> the item that holds the call
    private val screens = ArrayDeque<List<String>>()            // items of finished calls, oldest first
    private var count = 0

    fun open() = out.send(event("session.update").put("session", JSONObject()
        .put("type", "realtime")
        .put("instructions", instructions)
        .put("output_modalities", JSONArray(listOf("audio")))
        .put("tools", tools)
        .put("tool_choice", "auto")
        .put("audio", JSONObject()
            .put("input", JSONObject()
                .put("format", pcm())
                .put("noise_reduction", JSONObject().put("type", "far_field"))
                .put("turn_detection", JSONObject().put("type", "semantic_vad")))
            .put("output", JSONObject().put("format", pcm()).put("voice", "marin")))))

    fun on(message: String) {
        val e = try {
            JSONObject(message)
        } catch (_: JSONException) {
            return
        }
        when (e.optString("type")) {
            "session.updated" -> ready = true
            "input_audio_buffer.speech_started" -> {
                userTalking = true
                muted = active
                for (h in out.hush()) {
                    out.send(event("conversation.item.truncate").put("item_id", h.itemId).put("content_index", 0).put("audio_end_ms", h.ms))
                }
            }
            "input_audio_buffer.speech_stopped" -> {
                userTalking = false
                awaited = true
                awaitedAt = now()
            }
            "response.created" -> {
                active = e.optJSONObject("response")?.optString("id")
                asked = false
                if (!userTalking) awaited = false
                carried = unanswered
                unanswered = unconfirmed.isNotEmpty() // sent just now, too late for this reply
                unconfirmed.clear()
                caption = StringBuilder()
            }
            "response.output_audio.delta" -> if (e.optString("response_id") != muted) {
                out.play(e.optString("item_id"), Base64.getDecoder().decode(e.optString("delta")))
            }
            "response.output_audio_transcript.delta" -> if (e.optString("response_id") != muted) {
                out.caption(caption.append(e.optString("delta")).toString())
            }
            "response.function_call_arguments.done" -> {
                val id = e.optString("call_id")
                callItems[id] = e.optString("item_id")
                val args = runCatching { JSONObject(e.optString("arguments")) }.getOrDefault(JSONObject())
                calls += e.optString("response_id") to ToolCall(id, e.optString("name"), args)
            }
            "conversation.item.added" -> unconfirmed.remove(e.optJSONObject("item")?.optString("id"))
            "response.done" -> done(e.optJSONObject("response") ?: JSONObject())
            "error" -> e.optJSONObject("error")?.let(::error)
        }
    }

    private fun done(response: JSONObject) {
        val id = response.optString("id")
        val mine = calls.filter { it.first == id }.map { it.second }
        calls.removeAll { it.first == id }
        if (active == id) active = null
        when (response.optString("status")) {
            "completed" -> mine.forEach(::start)
            "cancelled" -> { // the user talked over it
                mine.forEach { answer(it.id, "Not done, because the user started to talk. Call it again if it is still wanted.") }
                if (carried) unanswered = true
            }
            else -> {
                mine.forEach { answer(it.id, "Not done.") }
                unanswered = false // or it would fail again, and again
                val why = response.optJSONObject("status_details")?.optJSONObject("error")?.optString("message").orEmpty()
                out.problem("The voice service could not answer. $why".trim())
            }
        }
        if ((response.optJSONObject("usage")?.optInt("input_tokens") ?: 0) > PRUNE_AT) prune()
        if (ending) out.goodbye() else proceed()
    }

    private fun start(call: ToolCall) {
        when (call.name) {
            // It must not wait in line behind the very thing it is to stop.
            STOP -> {
                out.stopWork()
                answer(call.id, "Stopped.")
            }
            WAIT -> {
                val before = unanswered || carried
                answer(call.id, "OK")
                unanswered = before // nothing to say, but work that was going on goes on
            }
            END -> {
                ending = true
                out.stopWork()
            }
            else -> {
                running += call.id
                out.run(call)
            }
        }
    }

    fun toolDone(id: String, text: String, jpeg: ByteArray? = null) {
        if (!running.remove(id)) return
        answer(id, text, jpeg)
        proceed()
    }

    private fun answer(callId: String, text: String, jpeg: ByteArray? = null) {
        val n = ++count
        val items = mutableListOf("result_$n")
        out.send(create(JSONObject().put("id", items[0]).put("type", "function_call_output").put("call_id", callId).put("output", text)))
        if (jpeg != null) {
            items += "shot_$n"
            val image = JSONObject().put("type", "input_image")
                .put("image_url", "data:image/jpeg;base64," + Base64.getEncoder().encodeToString(jpeg))
            out.send(create(JSONObject().put("id", items[1]).put("type", "message").put("role", "user").put("content", JSONArray().put(image))))
        }
        callItems.remove(callId)?.let { items += it }
        unconfirmed += items[0]
        screens.addLast(items)
        unanswered = true
    }

    /** Lets the model react to the results, but not while the user talks or it is answering them: that comes first. */
    private fun proceed() {
        if (!unanswered || working || userTalking || awaited || active != null || asked || ending) return
        asked = true
        out.send(event("response.create"))
    }

    /** Old screens are the bulk of the conversation, and no longer true anyway. */
    private fun prune() {
        while (screens.size > KEEP_SCREENS) for (id in screens.removeFirst()) out.send(event("conversation.item.delete").put("item_id", id))
    }

    private fun error(e: JSONObject) {
        if (e.optString("code") == "session_option_ignored") return
        if (!ready) return out.problem("The voice service did not accept the settings: ${e.optString("message")}")
        // Others are about a single event, such as cutting short something that had just ended. If it was our request
        // for a reply, tick asks again.
        if (asked) {
            asked = false
            awaited = true
            awaitedAt = now()
        }
    }

    /** Call it about once a second. */
    fun tick() {
        if (awaited && !userTalking && active == null && now() - awaitedAt > REPLY_WAIT) awaited = false
        proceed()
    }

    private fun event(type: String) = JSONObject().put("type", type)
    private fun create(item: JSONObject) = event("conversation.item.create").put("item", item)
    private fun pcm() = JSONObject().put("type", "audio/pcm").put("rate", SAMPLE_RATE)
    private fun function(name: String, description: String, parameters: JSONObject) = JSONObject()
        .put("type", "function").put("name", name).put("description", description).put("parameters", parameters)

    companion object {
        const val SAMPLE_RATE = 24_000
        const val STOP = "stop_work"
        const val WAIT = "wait_for_user"
        const val END = "end_conversation"
    }
}

/** What a tool call does, in a few words for the bubble. */
fun stepLabel(name: String, args: JSONObject): String {
    fun arg(key: String) = if (args.isNull(key)) "" else args.optString(key).trim().let { if (it.length > 40) it.take(39) + "…" else it }
    fun titles() = args.optJSONArray("songs").let { a -> (0 until (a?.length() ?: 0)).mapNotNull { a!!.optJSONObject(it)?.optString("title") } }
    return when (name) {
        "look" -> "Looking at the screen"
        "tap", "tap_sensitive" -> "Tapping"
        "type_text" -> if (arg("text").isEmpty()) "Clearing the text" else "Typing “${arg("text")}”"
        "scroll", "swipe" -> "Scrolling"
        "press" -> "Pressing ${arg("key").replace('_', ' ')}"
        "open_app" -> "Opening ${arg("name")}"
        "open_url" -> "Opening ${arg("url").substringAfter("://").removePrefix("www.").substringBefore('/')}"
        "open_intent" -> "Opening ${arg("action").substringAfterLast('.').removeSuffix("_SETTINGS").replace('_', ' ').lowercase()}"
        "spotify_play" -> "Playing ${arg("title")}"
        "spotify_queue" -> titles().let { if (it.isEmpty()) "Checking the queue" else "Queueing ${it.joinToString(", ")}" }
        "spotify_add_to_playlist" -> "Adding ${titles().joinToString(", ")} to ${arg("playlist")}"
        "list_apps" -> "Checking your apps"
        "wait_for" -> "Waiting for the screen"
        else -> "Working"
    }
}
