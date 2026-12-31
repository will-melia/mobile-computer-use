package com.mobilecomputeruse.app

import android.content.Context
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.util.Base64
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

private const val MODEL = "openai/gpt-realtime-2.1" // -mini costs about a third
private const val URL = "https://openrouter.ai/api/alpha/realtime?model=$MODEL"
private const val EARLY = 250             // chunks of 40 ms: what is said while still connecting is kept, up to 10 s
private const val IDLE = 3 * 60_000L      // nothing said or done for this long: close, so it does not listen on for nothing
private const val ASK_FOR = 60L           // seconds to wait for Allow

enum class Phase { CONNECTING, LISTENING, THINKING, WORKING, SPEAKING, PROBLEM }

/** A sensitive tap the user has to allow on the screen. */
class Ask(val label: String, val effect: String) {
    val answer = CompletableFuture<Boolean>()
}

data class VoiceState(
    val phase: Phase = Phase.CONNECTING,
    val caption: String = "",
    val step: String? = null,
    val ask: Ask? = null,
    val muted: Boolean = false,
    val problem: String? = null,
)

/** One spoken conversation, from opening the bubble to closing it. [onEnd] is called when it ends by itself. */
class Voice(context: Context, private val key: String, private val tools: PhoneTools, private val onEnd: (Voice) -> Unit) {
    private val mutable = MutableStateFlow(VoiceState())
    val state: StateFlow<VoiceState> = mutable.asStateFlow()
    val level get() = if (mutable.value.muted && !audio.sounding) 0f else audio.level

    private val loop = Executors.newSingleThreadScheduledExecutor { Thread(it, "voice") } // everything about the conversation
    private val worker = Executors.newSingleThreadExecutor { Thread(it, "voice-tools") }
    private val client = OkHttpClient.Builder().pingInterval(15, TimeUnit.SECONDS).build()
    private val audio = VoiceAudio(context, ::hear) { inLoop { fail("The microphone could not be used. Another app may be using it.") } }
    private val conversation = Realtime(VOICE_INSTRUCTIONS, voiceTools(), Hands(), SystemClock::elapsedRealtime)

    @Volatile private var socket: WebSocket? = null
    @Volatile private var listening = false
    @Volatile private var closed = false
    @Volatile private var job = 0 // work with a lower number is to be dropped
    private val early = ArrayDeque<ByteArray>()
    private var leaving = false
    private var lastActive = SystemClock.elapsedRealtime()

    fun start() {
        audio.start()
        socket = client.newWebSocket(Request.Builder().url(URL).header("Authorization", "Bearer $key").build(), Events())
        loop.scheduleWithFixedDelay(::tick, 200, 200, TimeUnit.MILLISECONDS)
    }

    /** Ends it at once, also what it is doing on the phone. */
    fun close() {
        if (closed) return
        closed = true
        dropWork()
        socket?.close(1000, null)
        audio.close()
        loop.shutdownNow()
        runCatching { worker.execute { runCatching { tools.call("release", JSONObject()) } } }
        worker.shutdown()
        client.dispatcher.executorService.shutdown()
    }

    fun toggleMute() = mutable.update { it.copy(muted = !it.muted) }

    private fun inLoop(block: () -> Unit) {
        try {
            loop.execute { if (!closed) block() }
        } catch (_: RejectedExecutionException) { // closed just now
        }
    }

    private fun fail(problem: String) {
        if (closed || mutable.value.problem != null) return
        dropWork()
        listening = false
        socket?.cancel()
        audio.close()
        mutable.update { it.copy(phase = Phase.PROBLEM, problem = problem, step = null, ask = null) }
    }

    private fun tick() {
        val s = mutable.value
        if (closed) return
        val time = SystemClock.elapsedRealtime()
        if (s.problem == null) {
            conversation.tick()
            val sounding = audio.sounding
            val phase = when {
                !conversation.ready -> Phase.CONNECTING
                s.step != null -> Phase.WORKING
                sounding -> Phase.SPEAKING
                conversation.thinking || conversation.working -> Phase.THINKING
                else -> Phase.LISTENING
            }
            if (conversation.userTalking || phase !in setOf(Phase.CONNECTING, Phase.LISTENING)) lastActive = time
            mutable.update { it.copy(phase = phase, caption = if (conversation.userTalking) "" else it.caption) }
            if (leaving && !sounding) onEnd(this)
        }
        if (time - lastActive > IDLE) onEnd(this)
    }

    // --- sound going out ---

    private fun hear(pcm: ByteArray) {
        val sound = if (mutable.value.muted) ByteArray(pcm.size) else pcm // silence, so that the last sentence still ends
        if (!listening) {
            if (early.size >= EARLY) early.removeFirst()
            early.addLast(sound)
            return
        }
        while (early.isNotEmpty()) append(early.removeFirst())
        append(sound)
    }

    private fun append(pcm: ByteArray) {
        socket?.send("""{"type":"input_audio_buffer.append","audio":"${Base64.getEncoder().encodeToString(pcm)}"}""")
    }

    // --- events coming in ---

    private inner class Events : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) = inLoop { conversation.open() }

        override fun onMessage(webSocket: WebSocket, text: String) = inLoop {
            conversation.on(text)
            if (conversation.ready) listening = true
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(1000, null)
            Log.i("Voice", "Closed by the service: $code $reason")
            inLoop { fail(if (reason == "budget_exhausted") NO_CREDIT else "The conversation was ended by the voice service.") }
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            Log.w("Voice", "Connection failed, HTTP ${response?.code}", t)
            inLoop {
                fail(when (response?.code) {
                    401 -> "OpenRouter does not accept the key. Change it in the Mobile Computer Use app."
                    402 -> NO_CREDIT
                    403 -> "This OpenRouter key may not use realtime voice."
                    429, 502, 503, 504 -> "The voice service is busy. Try again in a moment."
                    else -> "No connection to the voice service."
                })
            }
        }
    }

    // --- what the conversation asks for ---

    private inner class Hands : Hearing {
        override fun send(event: JSONObject) { socket?.send(event.toString()) }
        override fun play(itemId: String, pcm: ByteArray) = audio.play(itemId, pcm)
        override fun hush() = audio.hush()
        override fun stopWork() = dropWork()
        override fun caption(text: String) = mutable.update { it.copy(caption = text) }
        override fun goodbye() { leaving = true }
        override fun problem(message: String) = fail(message)

        override fun run(call: ToolCall) {
            val mine = job
            worker.execute {
                val result = work(call) { closed || job != mine }
                mutable.update { it.copy(step = null, ask = null) }
                inLoop { conversation.toolDone(call.id, result.text, result.jpeg) }
            }
        }
    }

    private fun dropWork() {
        job++
        mutable.value.ask?.answer?.complete(false)
    }

    /** On the tools thread. */
    private fun work(call: ToolCall, dropped: () -> Boolean): ToolResult = try {
        if (dropped()) throw PhoneError("Stopped by the user.")
        if (call.name == "tap_sensitive") ask(call.args, dropped)
        mutable.update { it.copy(step = stepLabel(call.name, call.args)) }
        tools.call(call.name, call.args, dropped)
    } catch (e: PhoneError) {
        ToolResult(e.message.orEmpty())
    } catch (e: Throwable) { // it must always get an answer
        Log.w("Voice", "${call.name} failed", e)
        ToolResult("The phone app hit an unexpected error (${e.javaClass.simpleName}).")
    }

    private fun ask(args: JSONObject, dropped: () -> Boolean) {
        val ask = Ask(args.optString("label"), args.optString("effect"))
        mutable.update { it.copy(ask = ask) }
        if (dropped()) ask.answer.complete(false)
        val allowed = try {
            ask.answer.get(ASK_FOR, TimeUnit.SECONDS)
        } catch (_: TimeoutException) {
            null
        }
        mutable.update { it.copy(ask = null) } // it could cover the button
        if (allowed != true) throw PhoneError(if (allowed == null) "Not tapped: the user did not answer." else "Not tapped: the user did not allow it.")
    }

    /** All but release, which happens when the bubble closes. */
    private fun voiceTools() = JSONArray().apply {
        val all = toolDefinitions()
        for (i in 0 until all.length()) all.getJSONObject(i).let { if (it.getString("name") != "release") put(it) }
    }

    private companion object {
        const val NO_CREDIT = "There is not enough OpenRouter credit left to talk. It needs at least \$1."
    }
}
