package com.mobilecomputeruse.app

import android.accessibilityservice.AccessibilityService
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.drawable.Icon
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import org.json.JSONObject

/**
 * The system keeps this running for as long as it is switched on in Accessibility settings.
 * It runs the tools and the MCP server while the switch in the app is on too, and shows the bubble to talk to.
 */
class PhoneService : AccessibilityService() {
    private lateinit var store: Store
    private var tools: PhoneTools? = null
    private var server: PhoneServer? = null
    private var voice: Voice? = null
    @Volatile private var bubble: Bubble? = null
    private val onSetting = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == Store.ENABLED) apply()
    }

    override fun onServiceConnected() {
        if (::store.isInitialized) return // called again when the service's settings change
        store = Store(this)
        store.prefs.registerOnSharedPreferenceChangeListener(onSetting)
        notifications.createNotificationChannel(
            // Not IMPORTANCE_LOW: Android folds those away, and the Stop button with them. So default, but without a sound.
            NotificationChannel(CHANNEL, "Claude is using this phone", NotificationManager.IMPORTANCE_DEFAULT)
                .apply { setSound(null, null) }
        )
        apply()
        running = this
    }

    private fun apply() {
        if (!store.enabled) stop() else if (server == null) {
            val t = PhoneTools(this, store, BehindBubble())
            tools = t
            server = PhoneServer(this, store, Announced(t)).also { it.start() }
        }
    }

    /** Opens the bubble. Once there is one it does nothing. Main thread, like all of this. */
    fun talk() {
        val tools = tools ?: return hangUp()
        if (bubble != null) return
        val new = Voice(this, store.voiceKey, tools) { mine -> mainExecutor.execute { if (voice === mine) hangUp() } }
        voice = new
        bubble = Bubble(this, new, retry = { closeBubble(); talk() }, end = ::hangUp)
        new.start()
    }

    fun hangUp() {
        closeBubble()
        stopService(Intent(this, VoiceService::class.java))
    }

    private fun closeBubble() {
        voice?.close()
        bubble?.close()
        voice = null
        bubble = null
    }

    /** Keeps the tools clear of the bubble, if there is one. */
    private inner class BehindBubble : Overlay {
        override fun <T> touchThrough(from: Pair<Int, Int>, to: Pair<Int, Int>, block: () -> T) =
            bubble.let { if (it == null) block() else it.touchThrough(from, to, block) }

        override fun <T> hidden(block: () -> T) = bubble.let { if (it == null) block() else it.hidden(block) }
    }

    /** Also ends a tool call that is running. */
    private fun stop() {
        hangUp()
        tools?.close()
        server?.stop()
        tools = null
        server = null
        notifications.cancel(NOTE)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent) {
        tools?.onEvent(event)
    }

    override fun onInterrupt() {}

    override fun onDestroy() {
        running = null
        if (::store.isInitialized) {
            store.prefs.unregisterOnSharedPreferenceChangeListener(onSetting)
            stop()
        }
        super.onDestroy()
    }

    private val notifications get() = getSystemService(NotificationManager::class.java)

    /** Shows a notification with a Stop button while Claude is working. */
    private inner class Announced(private val inner: Tools) : Tools by inner {
        @Volatile private var shown = 0L

        override fun call(name: String, args: JSONObject): ToolResult {
            val now = SystemClock.elapsedRealtime()
            if (name == "release") {
                shown = 0
                notifications.cancel(NOTE)
            } else if (shown == 0L || now - shown > SHOWN_FOR / 2) {
                shown = now
                notifications.notify(NOTE, inUse())
            }
            return inner.call(name, args)
        }
    }

    private fun inUse(): Notification {
        val stop = PendingIntent.getBroadcast(
            this, 0, Intent(this, StopReceiver::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setContentTitle("Claude is using this phone")
            .setContentText("Tap for the off switch")
            .setContentIntent(open)
            .setOngoing(true)
            .setTimeoutAfter(SHOWN_FOR)
            .addAction(Notification.Action.Builder(null as Icon?, "Stop", stop).build())
            .build()
    }

    companion object {
        /** Null while it is off in Accessibility settings. */
        var running: PhoneService? = null
            private set

        fun canTalk(context: Context) = running != null && canHear(context) && Store(context).let { it.enabled && it.voiceKey.isNotEmpty() }

        private const val CHANNEL = "using"
        private const val NOTE = 1
        private const val SHOWN_FOR = 120_000L
    }
}

/** The Stop button: turns off the same switch as the one in the app. */
class StopReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        Store(context).enabled = false
    }
}
