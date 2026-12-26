package com.mobileskydive.app

import android.Manifest
import android.content.ComponentName
import android.content.Intent
import android.content.SharedPreferences
import android.os.Bundle
import android.provider.Settings
import android.view.accessibility.AccessibilityManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay

class MainActivity : ComponentActivity() {
    private lateinit var store: Store
    private var serviceOn by mutableStateOf(false)
    private val askNotifications = registerForActivityResult(ActivityResultContracts.RequestPermission()) {}

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = Store(this)
        setRecentsScreenshotEnabled(false)  // it could show the pairing code
        enableEdgeToEdge()
        setContent {
            val dark = isSystemInDarkTheme()
            MaterialTheme(if (dark) dynamicDarkColorScheme(this) else dynamicLightColorScheme(this)) {
                HomeScreen(store, serviceOn)
            }
        }
        askNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
    }

    override fun onStop() {
        super.onStop()
        if (!isChangingConfigurations) PhoneServer.pairing.close() // a code only works while it can be seen
    }

    override fun onResume() {
        super.onResume()
        serviceOn = getSystemService(AccessibilityManager::class.java)
            .getEnabledAccessibilityServiceList(-1)
            .any { it.resolveInfo.serviceInfo.let { s -> s.packageName == packageName } }
    }
}

@Composable
fun HomeScreen(store: Store, serviceOn: Boolean) {
    val context = LocalContext.current
    val server by PhoneServer.state.collectAsState()
    var enabled by remember { mutableStateOf(store.enabled) }
    // The notification's Stop button changes it from outside.
    var computers by remember { mutableStateOf(store.computers) }
    DisposableEffect(store) {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
            enabled = store.enabled
            computers = store.computers
        }
        store.prefs.registerOnSharedPreferenceChangeListener(listener)
        onDispose { store.prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }

    Scaffold { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text("mobileSkydive", style = MaterialTheme.typography.headlineMedium)

            if (!serviceOn) Section("One more step: turn on phone control") {
                Text("Claude cannot use this phone yet. In the next screen choose mobileSkydive and switch it on.")
                Button({
                    val name = ComponentName(context, PhoneService::class.java).flattenToString()
                    context.startActivity(
                        Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                            // Settings scrolls to and highlights this entry.
                            .putExtra(":settings:fragment_args_key", name)
                            .putExtra(":settings:show_fragment_args", Bundle().apply { putString(":settings:fragment_args_key", name) })
                    )
                }) { Text("Open Accessibility settings") }
            }

            // Hidden until then: a switch that is on would look as if everything worked.
            if (serviceOn) Section("Claude can control this phone") {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        when {
                            !enabled -> "Off"
                            server.error != null -> server.error!!
                            server.running -> "On, at ${server.address ?: "(not on Wi-Fi)"}"
                            else -> "Starting"
                        },
                        Modifier.weight(1f),
                    )
                    Switch(enabled, { store.enabled = it })
                }
                Text("Only paired computers on the same Wi-Fi can connect.", style = MaterialTheme.typography.bodySmall)
            }

            if (serviceOn && enabled) Computers(store, computers)
            BlockedApps(store)
        }
    }
}

@Composable
private fun Computers(store: Store, computers: Map<String, String>) = Section("Computers") {
    if (computers.isEmpty()) Text("No computer is paired yet.")
    computers.forEach { (hash, name) ->
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(name, Modifier.weight(1f))
            TextButton({ store.removeComputer(hash) }) { Text("Remove") }
        }
    }

    val pairing = PhoneServer.pairing
    val state by pairing.state.collectAsState()
    when (val s = state) {
        is PairingState.Open -> {
            var left by remember(s) { mutableIntStateOf(pairing.secondsLeft()) }
            LaunchedEffect(s) {
                while (true) {
                    left = pairing.secondsLeft() // this also ends it when the time is up
                    delay(1000)
                }
            }
            Text("On your Mac run ./scripts/pair.sh and type this code:")
            Text(s.code, style = MaterialTheme.typography.headlineSmall, fontFamily = FontFamily.Monospace)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Works for ${left / 60}:${"%02d".format(left % 60)}", Modifier.weight(1f))
                TextButton({ pairing.close() }) { Text("Cancel") }
            }
        }
        else -> {
            when (s) {
                is PairingState.Paired -> Text("Paired with ${s.name}.")
                PairingState.Expired -> Text("The code ran out.")
                PairingState.TooManyTries -> Text("Too many wrong codes. Try again with a new one.")
                else -> {}
            }
            Button({ pairing.open() }) { Text("Pair a computer") }
        }
    }
}

@Composable
private fun BlockedApps(store: Store) = Section("Apps Claude can never see") {
    var text by remember { mutableStateOf(store.blockedApps.joinToString(" ")) }
    var saved by remember { mutableStateOf(text) }
    Text("Any app whose package name contains one of these words.", style = MaterialTheme.typography.bodySmall)
    OutlinedTextField(text, { text = it }, Modifier.fillMaxWidth(), maxLines = 6)
    if (text != saved) TextButton({
        store.blockedApps = text.lowercase().split(Regex("[\\s,]+")).filter { it.isNotEmpty() }
        saved = text
    }) { Text("Save") }
}

@Composable
fun Section(title: String, content: @Composable ColumnScope.() -> Unit) = Card(Modifier.fillMaxWidth()) {
    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(title, style = MaterialTheme.typography.titleMedium)
        content()
    }
}
