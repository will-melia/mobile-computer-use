package com.mobilecomputeruse.app

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import org.json.JSONObject
import java.io.File

/** Everything the app remembers. App-private, and excluded from backup in the manifest. */
class Store(context: Context) {
    val prefs: SharedPreferences = context.applicationContext.getSharedPreferences("phone", Context.MODE_PRIVATE)

    /** The user's on/off switch for the MCP server. */
    var enabled: Boolean
        get() = prefs.getBoolean(ENABLED, true)
        set(v) = prefs.edit { putBoolean(ENABLED, v) }

    /** Parts of package names Claude may never see or open. */
    var blockedApps: List<String>
        get() = (prefs.getString(BLOCKED, null) ?: DEFAULT_BLOCKED).split(Regex("\\s+")).filter { it.isNotEmpty() }
        set(v) = prefs.edit { putString(BLOCKED, v.joinToString(" ")) }

    /** Paired computers: SHA-256 of the token (hex) -> name. The tokens themselves are never stored. */
    @get:Synchronized
    val computers: Map<String, String>
        get() = JSONObject(prefs.getString(COMPUTERS, null) ?: "{}").let { o ->
            o.keys().asSequence().associateWith { o.getString(it) }
        }

    @Synchronized
    fun addComputer(tokenHash: String, name: String) = saveComputers(computers + (tokenHash to name))

    @Synchronized
    fun removeComputer(tokenHash: String) = saveComputers(computers - tokenHash)

    /** The OpenRouter key for talking to the phone, or "". In a file of its own, so that scripts/voice-key.sh can put it there. */
    var voiceKey: String
        get() = runCatching { keyFile.readText().trim() }.getOrDefault("")
        set(v) = keyFile.writeText(v.trim())
    private val keyFile = File(context.applicationContext.filesDir, "openrouter-key")

    private fun saveComputers(all: Map<String, String>) =
        prefs.edit(commit = true) { putString(COMPUTERS, JSONObject(all).toString()) }

    companion object {
        const val ENABLED = "enabled"
        const val BLOCKED = "blocked"
        const val COMPUTERS = "computers"
        const val DEFAULT_BLOCKED =
            "bank monzo starling revolut barclays hsbc natwest lloyds halifax santander nationwide co.tsb chase.sig " +
                "transferwise paypal klarna clearpay amex americanexpress walletnfc coinbase binance kraken trading212 " +
                "authenticator authy bitwarden onepassword agilebits lastpass dashlane keepass protonpass nordpass"
    }
}
