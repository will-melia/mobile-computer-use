package com.mobilecomputeruse.app

import java.time.ZoneId
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class IntentsTest {
    @Test fun allowed() {
        for ((action, data) in listOf(
            "android.settings.INTERNAL_STORAGE_SETTINGS" to "",
            "android.settings.APPLICATION_DETAILS_SETTINGS" to "package:com.whatsapp",
            "android.intent.action.SET_ALARM" to "",
            "android.intent.action.VIEW" to "geo:0,0?q=Rijksmuseum",
            "android.intent.action.VIEW" to "https://example.com",
            "android.intent.action.DIAL" to "tel:+44123456",
            "android.intent.action.SENDTO" to "smsto:+44123456",
            "android.intent.action.INSERT" to "content://com.android.calendar/events",
        )) assertNull("$action $data", intentProblem(action, data))
    }

    @Test fun refused() {
        for ((action, data) in listOf(
            "android.intent.action.CALL" to "tel:123", // calls at once
            "android.intent.action.DELETE" to "package:com.whatsapp",
            "android.intent.action.MASTER_CLEAR" to "",
            "android.settings.VOICE_CONTROL_AIRPLANE_MODE" to "",
            "android.settings.WIFI_SETTINGS" to "https://example.com",
            "android.intent.action.DIAL" to "tel:*%2306%23",
            "android.intent.action.DIAL" to "tel:**21*123#",
            "android.intent.action.VIEW" to "",
            "android.intent.action.VIEW" to "intent://x#Intent;end",
            "android.intent.action.VIEW" to "content://com.android.contacts/contacts/1",
            "android.intent.action.VIEW" to "upi://pay?pa=x",
            "android.intent.action.SEND" to "file:///sdcard/a",
        )) assertNotNull("$action $data", intentProblem(action, data))
    }

    @Test fun extras() {
        val zone = ZoneId.of("Europe/Amsterdam")
        assertEquals(1802268000000L, extraValue("beginTime", "2027-02-10T15:00", zone))
        assertEquals(5L, extraValue("endTime", 5, zone))
        assertEquals(7, extraValue("android.intent.extra.alarm.HOUR", 7))
        assertEquals(listOf(2, 3), (extraValue("android.intent.extra.alarm.DAYS", JSONArray("[2,3]")) as IntList).values)
        assertEquals(listOf("a@b.c"), (extraValue("android.intent.extra.EMAIL", JSONArray("[\"a@b.c\"]")) as StringList).values)
        assertThrows(PhoneError::class.java) { extraValue("beginTime", "tomorrow") }
        assertThrows(PhoneError::class.java) { extraValue(":settings:show_fragment", "x") }
    }
}
