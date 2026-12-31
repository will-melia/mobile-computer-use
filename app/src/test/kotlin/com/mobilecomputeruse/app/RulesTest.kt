package com.mobilecomputeruse.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RulesTest {
    private fun el(label: String, resId: String = "", flags: List<String> = listOf("clickable")) =
        Element(1, label, Box(0, 0, 10, 10), resId, flags)

    @Test fun sensitive() {
        for (e in listOf(
            el("Send"), el("Pay £12.00"), el("Delete"), el("Place order"), el("LOG OUT"), el("btnSend", "btnSend"),
            el("Pay £1,200.00 to John Smith Ltd today, arriving by 5pm"), el("Go", "checkout_button"),
            el("Password for me@example.com saved for https://example.com, 1 of 9."),
        )) assertTrue(e.label, isSensitive(e))
        for (e in listOf(
            el("Send a message", flags = listOf("clickable", "input")), el("Settings"), el("Calls"), el("Display & touch"),
            el("Mum / I will send you the photos from the weekend later on"), el("Sender", "sender_name"),
        )) assertFalse(e.label, isSensitive(e))
    }

    @Test fun calculatorDeleteKey() {
        fun key(label: String, i: Int, w: Int = 200) = Element(i, label, Box(i % 4 * 250, i / 4 * 200, i % 4 * 250 + w, i / 4 * 200 + 180), "", listOf("clickable"))
        val digits = (0..9).map { key("$it", it) }
        assertFalse(isSensitive(key("Delete", 11), digits))
        assertTrue(isSensitive(key("Delete", 11), digits.drop(1)))
        assertTrue(isSensitive(key("Delete", 12, w = 1000), digits)) // a wide button under the keys
        assertTrue(isSensitive(key("Delete contact", 11), digits))
        assertTrue(isSensitive(key("Delete", 11)))
    }

    @Test fun genericYesDependsOnDialog() {
        assertTrue(isSensitive(el("OK"), listOf(el("Delete this chat?"))))
        assertFalse(isSensitive(el("OK"), listOf(el("Welcome"))))
        assertFalse(isSensitive(el("OK"), List(16) { el("Delete this chat?") }))
    }

    @Test fun blockedApps() {
        val parts = Store.DEFAULT_BLOCKED.split(" ")
        fun blocked(p: String) = isBlocked(p, parts, "com.mobilecomputeruse.app")
        for (p in listOf(
            "com.starlingbank.android", "uk.co.hsbc.hsbcukmobilebanking", "com.avuscapital.trading212", "com.x.BANK",
            "com.google.android.apps.authenticator2", "com.google.android.apps.walletnfcrel", "com.mobilecomputeruse.app",
        )) assertTrue(p, blocked(p))
        for (p in listOf("com.whatsapp", "com.android.settings", "com.google.android.gm")) assertFalse(p, blocked(p))
        assertTrue(isBlocked("com.mobilecomputeruse.app", emptyList(), "com.mobilecomputeruse.app"))
    }

    @Test fun textFields() {
        for (t in listOf(0x81, 0x91, 0xE1, 0x12)) assertTrue(isSecretField(t))
        for (t in listOf(0, 1, 0x300001, 0x21, 2, 3)) assertFalse(isSecretField(t))
        assertEquals(3, safeEnterAction(0x10000003))
        assertEquals(6, safeEnterAction(6))
        for (o in listOf(0, 1, 4, 0x40000004)) assertNull(safeEnterAction(o)) // 4 is "send"
    }

    @Test fun webUrls() {
        for (u in listOf("https://example.com", "http://example.com/a?b=c#d", "HTTPS://example.com")) assertTrue(u, isWebUrl(u))
        for (u in listOf("intent://x#Intent;end", "tel:123", "javascript:alert(1)", "file:///sdcard", "https://", "https:///x",
            "example.com", " https://example.com", "https://example.com\nx")) assertFalse(u, isWebUrl(u))
    }
}
