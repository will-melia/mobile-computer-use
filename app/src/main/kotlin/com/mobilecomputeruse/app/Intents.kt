package com.mobilecomputeruse.app

import java.time.DateTimeException
import java.time.LocalDateTime
import java.time.ZoneId
import org.json.JSONArray

// Which intents Claude may start: only those that open a screen, or set an alarm. Pure, so it is unit tested.

private const val ACTION = "android.intent.action."
private const val SETTINGS = "android.settings."

/** The data each action may have. "" means none. */
private val ALLOWED = mapOf(
    ACTION + "VIEW" to Regex("(https?://|geo:|google\\.navigation:|market://)\\S+"),
    ACTION + "DIAL" to Regex("tel:[+0-9().,-]+"), // no * and #: some dialers run such codes at once
    ACTION + "SENDTO" to Regex("(smsto|sms|mailto):\\S*"),
    ACTION + "SEND" to Regex(""),
    ACTION + "INSERT" to Regex("content://com\\.android\\.(calendar/events|contacts/contacts)"),
    ACTION + "WEB_SEARCH" to Regex(""),
    ACTION + "SET_ALARM" to Regex(""),
    ACTION + "SET_TIMER" to Regex(""),
    ACTION + "SHOW_ALARMS" to Regex(""),
    ACTION + "SHOW_TIMERS" to Regex(""),
    "android.media.action.MEDIA_PLAY_FROM_SEARCH" to Regex(""),
)
private val SETTINGS_DATA = Regex("(package:[A-Za-z0-9_.]+)?")

/** Why this intent may not be started, or null if it may. */
fun intentProblem(action: String, data: String): String? {
    val rule = ALLOWED[action] ?: SETTINGS_DATA.takeIf {
        // The VOICE_CONTROL ones change a setting without showing it.
        Regex("android\\.settings\\.[A-Za-z0-9_.]+").matches(action) && "VOICE_CONTROL" !in action
    } ?: return "The action '$action' is not allowed. Allowed: $SETTINGS*, ${ALLOWED.keys.joinToString(", ")}"
    return if (rule.matches(data)) null else "The data '$data' is not allowed with $action. Spaces must be written as %20."
}

class IntList(val values: List<Int>)
class StringList(val values: List<String>)

private val TIMES = setOf("beginTime", "endTime")

/** A JSON value as the type that Android apps expect: String, Int, Long, Double, Boolean, IntList or StringList. */
fun extraValue(key: String, value: Any, zone: ZoneId = ZoneId.systemDefault()): Any {
    if (!Regex("[A-Za-z0-9_.]+").matches(key)) throw PhoneError("'$key' is not an allowed extra.")
    if (key in TIMES) return when (value) {
        is Number -> value.toLong()
        else -> try {
            LocalDateTime.parse(value.toString()).atZone(zone).toInstant().toEpochMilli()
        } catch (_: DateTimeException) {
            throw PhoneError("$key must look like 2027-02-10T15:00, in the phone's own time.")
        }
    }
    return when (value) {
        is String, is Int, is Long, is Double, is Boolean -> value
        is JSONArray -> {
            val items = (0 until value.length()).map(value::get)
            if (items.isNotEmpty() && items.all { it is Int }) IntList(items.map { it as Int }) else StringList(items.map { it.toString() })
        }
        else -> throw PhoneError("The extra '$key' must be a string, number, boolean or list.")
    }
}
