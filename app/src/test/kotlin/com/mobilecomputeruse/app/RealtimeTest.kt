package com.mobilecomputeruse.app

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

class RealtimeTest {
    private val sent = mutableListOf<JSONObject>()
    private val ran = mutableListOf<ToolCall>()
    private val played = mutableListOf<String>()
    private var cut = emptyList<Heard>()
    private var stops = 0
    private var bye = false
    private var trouble: String? = null
    private var caption = ""
    private var time = 0L

    private val r = Realtime("Be brief.", JSONArray("""[{"name":"tap","description":"d","inputSchema":{"type":"object"}}]"""), object : Hearing {
        override fun send(event: JSONObject) { sent += event }
        override fun play(itemId: String, pcm: ByteArray) { played += itemId }
        override fun hush() = cut
        override fun run(call: ToolCall) { ran += call }
        override fun stopWork() { stops++ }
        override fun caption(text: String) { caption = text }
        override fun goodbye() { bye = true }
        override fun problem(message: String) { trouble = message }
    }, { time })

    private fun on(type: String, more: String = "") = r.on("""{"type":"$type"${if (more.isEmpty()) "" else ",$more"}}""")
    private fun turn(id: String) { // the user says something and the model starts to answer
        on("input_audio_buffer.speech_started")
        on("input_audio_buffer.speech_stopped")
        on("response.created", """"response":{"id":"$id"}""")
    }
    private fun call(response: String, id: String, name: String = "tap") =
        on("response.function_call_arguments.done", """"response_id":"$response","item_id":"item_$id","call_id":"$id","name":"$name","arguments":"{}"""")
    private fun done(id: String, status: String = "completed", tokens: Int = 100) =
        on("response.done", """"response":{"id":"$id","status":"$status","usage":{"input_tokens":$tokens}}""")
    private fun types() = sent.map { it.getString("type") }
    private fun asks() = types().count { it == "response.create" }
    private fun outputs() = sent.mapNotNull { it.optJSONObject("item") }.filter { it.optString("type") == "function_call_output" }
    private fun confirm() = outputs().forEach { on("conversation.item.added", """"item":{"id":"${it.getString("id")}"}""") }

    @Test fun settings() {
        r.open()
        val tools = sent.single().getJSONObject("session").getJSONArray("tools")
        assertEquals("function", tools.getJSONObject(0).getString("type"))
        assertTrue(tools.getJSONObject(0).has("parameters"))
        assertEquals(4, tools.length())
        assertFalse(r.ready)
        on("session.updated")
        assertTrue(r.ready)
    }

    @Test fun `a tool runs after the reply, and its result asks for the next one`() {
        turn("a")
        call("a", "1")
        assertTrue(ran.isEmpty()) // the reply may still be cancelled
        done("a")
        assertEquals("1", ran.single().id)
        assertEquals(0, asks())
        r.toolDone("1", "Tapped")
        assertEquals("Tapped", outputs().single().getString("output"))
        assertEquals(1, asks())
        r.tick()
        assertEquals(1, asks())
    }

    @Test fun `waits for all tools of a reply`() {
        turn("a")
        call("a", "1")
        call("a", "2")
        done("a")
        r.toolDone("1", "x")
        assertEquals(0, asks())
        r.toolDone("2", "x")
        assertEquals(1, asks())
    }

    @Test fun `talking during the work, and the work goes on afterwards`() {
        turn("a")
        call("a", "1")
        done("a")
        on("input_audio_buffer.speech_started")
        r.toolDone("1", "x")
        assertEquals(0, asks()) // the user is talking
        on("input_audio_buffer.speech_stopped")
        r.tick()
        assertEquals(0, asks()) // the model answers a turn by itself
        confirm()
        on("response.created", """"response":{"id":"b"}""")
        done("b")
        assertEquals(0, asks()) // that reply knew the result
    }

    @Test fun `a result that just missed a reply gets another`() {
        turn("a")
        call("a", "1")
        done("a")
        on("input_audio_buffer.speech_started")
        on("input_audio_buffer.speech_stopped")
        r.toolDone("1", "x")
        on("response.created", """"response":{"id":"b"}""") // and the result was not confirmed before it
        done("b")
        assertEquals(1, asks())
    }

    @Test fun `noise does not end the work`() {
        turn("a")
        call("a", "1")
        done("a")
        on("input_audio_buffer.speech_started")
        r.toolDone("1", "x")
        confirm()
        on("input_audio_buffer.speech_stopped")
        on("response.created", """"response":{"id":"b"}""")
        call("b", "2", Realtime.WAIT)
        done("b")
        assertEquals(1, ran.size)
        assertEquals(1, asks())
    }

    @Test fun `noise without work gets no answer`() {
        turn("a")
        call("a", "1", Realtime.WAIT)
        done("a")
        r.tick()
        assertEquals(0, asks())
        assertEquals(1, outputs().size)
    }

    @Test fun `interrupted reply is cut short and its tools are not run`() {
        turn("a")
        call("a", "1")
        cut = listOf(Heard("i", 1200))
        on("input_audio_buffer.speech_started")
        val t = sent.single()
        assertEquals("conversation.item.truncate", t.getString("type"))
        assertEquals(1200, t.getInt("audio_end_ms"))
        on("response.output_audio.delta", """"response_id":"a","item_id":"i","delta":"${Base64.getEncoder().encodeToString(ByteArray(4))}"""")
        assertTrue(played.isEmpty())
        done("a", "cancelled")
        assertTrue(ran.isEmpty())
        assertTrue(outputs().single().getString("output").startsWith("Not done"))
        assertEquals(0, asks())
    }

    @Test fun `stop does not wait in line`() {
        turn("a")
        call("a", "1")
        done("a")
        turn("b")
        call("b", "2", Realtime.STOP)
        done("b")
        assertEquals(1, stops)
        assertEquals(0, asks())
        r.toolDone("1", "Stopped by the user.")
        assertEquals(1, asks())
    }

    @Test fun goodbye() {
        turn("a")
        call("a", "1", Realtime.END)
        assertFalse(bye)
        done("a")
        assertTrue(bye)
        assertEquals(0, asks())
    }

    @Test fun `a failed reply is reported, not repeated`() {
        turn("a")
        call("a", "1")
        on("response.done", """"response":{"id":"a","status":"failed","status_details":{"error":{"message":"Too much."}}}""")
        assertTrue(trouble!!.contains("Too much."))
        r.tick()
        assertEquals(0, asks())
    }

    @Test fun `a turn without an answer does not hold up the work for ever`() {
        turn("a")
        call("a", "1")
        done("a")
        on("input_audio_buffer.speech_started")
        on("input_audio_buffer.speech_stopped")
        r.toolDone("1", "x")
        r.tick()
        assertEquals(0, asks())
        time += 10_000
        r.tick()
        assertEquals(1, asks())
    }

    @Test fun `old screens go when the conversation gets long`() {
        for (i in 1..6) {
            turn("r$i")
            call("r$i", "$i")
            done("r$i", tokens = if (i == 6) 50_000 else 100)
            r.toolDone("$i", "screen", if (i == 1) ByteArray(3) else null)
        }
        val gone = sent.filter { it.getString("type") == "conversation.item.delete" }.map { it.getString("item_id") }
        assertEquals(listOf("result_1", "shot_1", "item_1"), gone)
    }

    @Test fun `caption and labels`() {
        turn("a")
        on("response.output_audio_transcript.delta", """"response_id":"a","delta":"Opening """")
        on("response.output_audio_transcript.delta", """"response_id":"a","delta":"Maps"""")
        assertEquals("Opening Maps", caption)
        assertEquals("Opening bbc.com", stepLabel("open_url", JSONObject("""{"url":"https://www.bbc.com/weather?x=1"}""")))
        assertEquals("Opening bluetooth", stepLabel("open_intent", JSONObject("""{"action":"android.settings.BLUETOOTH_SETTINGS"}""")))
        assertEquals("Queueing A, B", stepLabel("spotify_queue", JSONObject("""{"songs":[{"title":"A"},{"title":"B"}]}""")))
        assertEquals("Checking the queue", stepLabel("spotify_queue", JSONObject()))
    }
}
