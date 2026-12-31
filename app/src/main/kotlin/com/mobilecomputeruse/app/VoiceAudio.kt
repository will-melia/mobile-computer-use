package com.mobilecomputeruse.app

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.os.SystemClock
import android.util.Log
import kotlin.concurrent.thread
import kotlin.math.sqrt

private const val RATE = Realtime.SAMPLE_RATE
private const val CHUNK = RATE * 2 * 40 / 1000 // 40 ms of 16-bit mono

private val HEADSETS = setOf(
    AudioDeviceInfo.TYPE_BLE_HEADSET, AudioDeviceInfo.TYPE_BLUETOOTH_SCO, AudioDeviceInfo.TYPE_HEARING_AID,
    AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_USB_HEADSET,
)

/** Microphone and loudspeaker as in a phone call, so that the phone does not hear itself. [onMic] gets 16-bit mono at 24 kHz. */
class VoiceAudio(context: Context, private val onMic: (ByteArray) -> Unit, private val onFailure: () -> Unit) {
    private class Piece(val item: String, val pcm: ByteArray, var done: Int = 0)
    private class Written(val item: String, val start: Long, var frames: Long)

    private val manager = context.getSystemService(AudioManager::class.java)
    private val lock = Object()
    private val queue = ArrayDeque<Piece>()
    private val written = mutableListOf<Written>() // what the track has been given since it was last flushed
    private var frames = 0L
    @Volatile private var closed = false

    /** 0 to 1: how loud the phone is speaking, or else the user. */
    @Volatile var level = 0f
        private set

    private val voice = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
    private val track = AudioTrack.Builder()
        .setAudioAttributes(voice)
        .setAudioFormat(format(AudioFormat.CHANNEL_OUT_MONO))
        .setBufferSizeInBytes(maxOf(CHUNK * 5, AudioTrack.getMinBufferSize(RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)))
        .build()
    // Only while it speaks: music gets quieter, and Spotify can still be told to play.
    private val quieter = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK).setAudioAttributes(voice).build()

    private fun format(channels: Int) =
        AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(RATE).setChannelMask(channels).build()

    fun start() {
        manager.mode = AudioManager.MODE_IN_COMMUNICATION
        val devices = manager.availableCommunicationDevices
        (devices.find { it.type in HEADSETS } ?: devices.find { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER })
            ?.let(manager::setCommunicationDevice)
        track.setStartThresholdInFrames(CHUNK / 2) // or a short "OK" would wait for more
        track.play()
        thread(name = "voice-speaker") { speak() }
        thread(name = "voice-mic") { listen() }
    }

    fun close() {
        synchronized(lock) {
            closed = true
            queue.clear()
            lock.notifyAll()
        }
        manager.clearCommunicationDevice()
        manager.mode = AudioManager.MODE_NORMAL
    }

    // --- microphone ---

    @SuppressLint("MissingPermission") // checked before the bubble opens
    private fun listen() {
        val mic = try {
            AudioRecord.Builder()
                .setAudioSource(MediaRecorder.AudioSource.VOICE_COMMUNICATION) // without the phone's own sound
                .setAudioFormat(format(AudioFormat.CHANNEL_IN_MONO))
                .setBufferSizeInBytes(CHUNK * 10)
                .build().apply { startRecording() }
        } catch (e: Exception) {
            Log.w("Voice", "No microphone", e)
            return onFailure()
        }
        try {
            while (!closed) {
                val chunk = ByteArray(CHUNK)
                val n = mic.read(chunk, 0, CHUNK)
                if (n < 0) return if (closed) Unit else onFailure()
                if (!sounding) level = loudness(chunk, 0, n)
                if (n > 0) onMic(if (n == CHUNK) chunk else chunk.copyOf(n))
            }
        } finally {
            mic.release()
        }
    }

    // --- loudspeaker ---

    val sounding: Boolean get() = synchronized(lock) { !closed && (queue.isNotEmpty() || head() < frames) }

    private fun head() = track.playbackHeadPosition.toLong() and 0xFFFFFFFFL

    fun play(item: String, pcm: ByteArray) = synchronized(lock) {
        queue.addLast(Piece(item, pcm))
        lock.notifyAll()
    }

    /** Falls silent at once. Returns what was cut short. */
    fun hush(): List<Heard> = synchronized(lock) {
        if (closed) return emptyList()
        val head = head()
        val cut = LinkedHashMap<String, Long>()
        for (w in written) {
            val heard = (head - w.start).coerceIn(0, w.frames)
            if (heard < w.frames || queue.any { it.item == w.item }) cut[w.item] = heard * 1000 / RATE
        }
        for (p in queue) cut.putIfAbsent(p.item, 0)
        queue.clear()
        written.clear()
        frames = 0
        track.pause()
        track.flush()
        track.play()
        cut.map { Heard(it.key, it.value) }
    }

    private fun speak() {
        var quietSince = 0L
        var focused = false
        while (true) {
            synchronized(lock) {
                if (closed) {
                    track.release()
                    if (focused) manager.abandonAudioFocusRequest(quieter)
                    return
                }
                val p = queue.firstOrNull()
                if (p == null) {
                    if (head() < frames) quietSince = SystemClock.uptimeMillis()
                    else if (focused && SystemClock.uptimeMillis() - quietSince > 700) {
                        manager.abandonAudioFocusRequest(quieter)
                        focused = false
                    }
                    if (focused || head() < frames) lock.wait(100) else lock.wait()
                    return@synchronized
                }
                if (!focused) focused = manager.requestAudioFocus(quieter) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
                val n = track.write(p.pcm, p.done, minOf(CHUNK, p.pcm.size - p.done), AudioTrack.WRITE_NON_BLOCKING)
                if (n <= 0) {
                    if (n < 0) queue.removeFirst()
                    lock.wait(20)
                    return@synchronized
                }
                level = loudness(p.pcm, p.done, n)
                written.lastOrNull()?.takeIf { it.item == p.item }?.let { it.frames += n / 2 } ?: written.add(Written(p.item, frames, n / 2L))
                frames += n / 2
                p.done += n
                if (p.done >= p.pcm.size - 1) queue.removeFirst()
            }
        }
    }

    private fun loudness(pcm: ByteArray, from: Int, n: Int): Float {
        var sum = 0.0
        for (i in from until from + n - 1 step 2) {
            val s = (pcm[i].toInt() and 0xFF) or (pcm[i + 1].toInt() shl 8)
            sum += s.toDouble() * s
        }
        return (sqrt(sum / maxOf(1, n / 2)) / 6000).toFloat().coerceAtMost(1f)
    }
}
