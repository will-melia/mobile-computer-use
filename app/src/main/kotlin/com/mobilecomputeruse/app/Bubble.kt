package com.mobilecomputeruse.app

import android.accessibilityservice.AccessibilityService
import android.graphics.PixelFormat
import android.os.SystemClock
import android.view.Gravity
import android.view.WindowManager
import android.view.WindowManager.LayoutParams
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameMillis
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import kotlinx.coroutines.delay
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

private const val REDRAWN = 80L // until a change to the window has reached the screen

/** The window with the bubble. Create and close it on the main thread; the [Overlay] part is for the tools' thread. */
class Bubble(private val service: AccessibilityService, private val voice: Voice, retry: () -> Unit, end: () -> Unit) : Overlay {
    private val windows = service.getSystemService(WindowManager::class.java)
    private val density = service.resources.displayMetrics.density
    private val owner = Owner()
    private val params = LayoutParams(
        LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
        LayoutParams.FLAG_NOT_FOCUSABLE or LayoutParams.FLAG_KEEP_SCREEN_ON, PixelFormat.TRANSLUCENT,
    ).apply {
        gravity = Gravity.BOTTOM or Gravity.END
        x = (8 * density).toInt()
        y = (120 * density).toInt()
        title = "Talk"
    }
    private val view = ComposeView(service).apply {
        setViewTreeLifecycleOwner(owner)
        setViewTreeSavedStateRegistryOwner(owner)
        setContent {
            MaterialTheme(if (isSystemInDarkTheme()) dynamicDarkColorScheme(service) else dynamicLightColorScheme(service)) {
                BubbleContent(voice, retry, end, ::move)
            }
        }
    }
    private var open = true

    init {
        owner.lifecycle.currentState = Lifecycle.State.RESUMED
        windows.addView(view, params)
    }

    fun close() {
        if (!open) return
        open = false
        windows.removeViewImmediate(view)
        owner.lifecycle.currentState = Lifecycle.State.DESTROYED
    }

    private fun move(dx: Float, dy: Float) {
        val screen = windows.maximumWindowMetrics.bounds
        params.x = (params.x - dx.roundToInt()).coerceIn(0, maxOf(0, screen.width() - view.width))
        params.y = (params.y - dy.roundToInt()).coerceIn(0, maxOf(0, screen.height() - view.height))
        update()
    }

    private fun update() {
        if (open) windows.updateViewLayout(view, params)
    }

    /** Changes the window from the tools' thread, and puts it back after [block]. */
    private fun <T> changed(change: LayoutParams.() -> Unit, back: LayoutParams.() -> Unit, block: () -> T): T {
        fun apply(c: LayoutParams.() -> Unit) = onMain { params.c(); update() }
        apply(change).get(2, TimeUnit.SECONDS)
        try {
            SystemClock.sleep(REDRAWN)
            return block()
        } finally {
            apply(back)
        }
    }

    private fun <T> onMain(block: () -> T) = CompletableFuture<T>().also { done ->
        service.mainExecutor.execute { runCatching(block).onSuccess(done::complete).onFailure(done::completeExceptionally) }
    }

    override fun <T> touchThrough(from: Pair<Int, Int>, to: Pair<Int, Int>, block: () -> T): T {
        // Nobody but the user may press Allow, also not a computer that is using the phone at the same time.
        if (voice.state.value.ask != null) throw PhoneError("The user is being asked something on the phone. Try again in a moment.")
        val at = IntArray(2).also(view::getLocationOnScreen)
        val clear = maxOf(from.first, to.first) < at[0] || minOf(from.first, to.first) > at[0] + view.width ||
            maxOf(from.second, to.second) < at[1] || minOf(from.second, to.second) > at[1] + view.height
        if (clear) return block()
        return changed({ flags = flags or LayoutParams.FLAG_NOT_TOUCHABLE }, { flags = flags and LayoutParams.FLAG_NOT_TOUCHABLE.inv() }, block)
    }

    override fun <T> hidden(block: () -> T): T = changed({ alpha = 0f }, { alpha = 1f }, block)

    /** What Compose expects an activity to provide. */
    private class Owner : SavedStateRegistryOwner {
        private val saved = SavedStateRegistryController.create(this)
        override val lifecycle = LifecycleRegistry(this)
        override val savedStateRegistry get() = saved.savedStateRegistry
        init { saved.performRestore(null) }
    }
}

@Composable
private fun BubbleContent(voice: Voice, retry: () -> Unit, end: () -> Unit, move: (Float, Float) -> Unit) {
    val s by voice.state.collectAsState()
    var open by remember { mutableStateOf(true) }
    val idle = s.phase == Phase.LISTENING && !s.muted
    LaunchedEffect(s.phase, s.caption, s.muted) {
        if (s.caption.isNotEmpty() || !idle) open = true
        if (idle) {
            delay(5000)
            open = false
        }
    }
    Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(8.dp)) {
        if (open || s.ask != null) Surface(
            shape = RoundedCornerShape(20.dp), color = MaterialTheme.colorScheme.surfaceContainerHigh, shadowElevation = 4.dp,
            modifier = Modifier.width(280.dp),
        ) {
            Column(Modifier.padding(start = 16.dp, end = 8.dp, top = 12.dp, bottom = 4.dp)) {
                val ask = s.ask
                if (ask != null) AskCard(ask) else {
                    Text(s.problem ?: s.step ?: phaseLabel(s), Modifier.padding(end = 8.dp), maxLines = 4, overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.labelLarge,
                        color = if (s.problem != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary)
                    if (s.caption.isNotEmpty() && s.problem == null) {
                        Text(s.caption, Modifier.padding(top = 4.dp, end = 8.dp), maxLines = 6, overflow = TextOverflow.Ellipsis,
                            style = MaterialTheme.typography.bodyMedium)
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                        if (s.problem != null) TextButton(retry) { Text("Try again") }
                        else TextButton(voice::toggleMute) { Text(if (s.muted) "Unmute" else "Mute") }
                        TextButton(end) { Text("End") }
                    }
                }
            }
        }
        Orb(s, voice, Modifier.pointerInput(Unit) {
            detectDragGestures { change, by ->
                change.consume()
                move(by.x, by.y)
            }
        }) { open = !open }
    }
}

@Composable
private fun AskCard(ask: Ask) {
    // Not at once: a finger, or a tap by Claude, may already be on its way to what was here before.
    var ready by remember(ask) { mutableStateOf(false) }
    LaunchedEffect(ask) {
        delay(600)
        ready = true
    }
    Text("Tap “${ask.label}”?", Modifier.padding(end = 8.dp), style = MaterialTheme.typography.titleMedium, maxLines = 3, overflow = TextOverflow.Ellipsis)
    Text(ask.effect, Modifier.padding(top = 4.dp, end = 8.dp), style = MaterialTheme.typography.bodyMedium, maxLines = 8, overflow = TextOverflow.Ellipsis)
    Row(Modifier.fillMaxWidth().padding(top = 8.dp, bottom = 8.dp), horizontalArrangement = Arrangement.End) {
        TextButton({ ask.answer.complete(false) }) { Text("Don't") }
        Button({ ask.answer.complete(true) }, enabled = ready) { Text("Allow") }
    }
}

private fun phaseLabel(s: VoiceState) = when (s.phase) {
    Phase.CONNECTING -> "Connecting, but go ahead and talk"
    Phase.THINKING -> "Thinking"
    Phase.SPEAKING -> "Speaking"
    else -> if (s.muted) "Muted" else "Listening"
}

@Composable
private fun Orb(s: VoiceState, voice: Voice, modifier: Modifier, onClick: () -> Unit) {
    var level by remember { mutableFloatStateOf(0f) }
    LaunchedEffect(voice) {
        while (true) withFrameMillis { level += (voice.level - level) * 0.3f }
    }
    val colors = MaterialTheme.colorScheme
    val quiet = s.muted || s.phase == Phase.PROBLEM
    Box(modifier.size(76.dp), contentAlignment = Alignment.Center) {
        Box(Modifier.size(56.dp).graphicsLayer { scaleX = 1 + level * 0.35f; scaleY = scaleX }
            .background(colors.primary.copy(alpha = if (quiet) 0f else 0.35f), CircleShape))
        Box(
            Modifier.size(56.dp).clip(CircleShape).background(if (quiet) colors.surfaceContainerHighest else colors.primary)
                .clickable(onClickLabel = "Show or hide the controls", onClick = onClick),
            contentAlignment = Alignment.Center,
        ) {
            Icon(painterResource(if (s.muted) R.drawable.ic_mic_off else R.drawable.ic_mic), "Talk", Modifier.size(26.dp),
                tint = if (quiet) colors.onSurfaceVariant else colors.onPrimary)
        }
        if (s.phase in setOf(Phase.CONNECTING, Phase.THINKING, Phase.WORKING)) CircularProgressIndicator(Modifier.size(66.dp), strokeWidth = 3.dp)
    }
}
