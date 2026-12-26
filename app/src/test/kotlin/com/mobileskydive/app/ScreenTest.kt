package com.mobileskydive.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private val SIZE = Box(0, 0, 1080, 2400)

class ScreenTest {
    private fun box(l: Int, t: Int, r: Int, b: Int) = Box(l, t, r, b)
    private fun button(text: String, box: Box, id: String = "") = Node(box, "android.widget.Button", text, id, "com.chat", clickable = true)

    private val chat = Node(SIZE, "android.widget.FrameLayout", pkg = "com.chat", children = listOf(
        Node(box(0, 0, 1080, 200), "android.widget.LinearLayout", clickable = true, children = listOf(
            Node(box(0, 0, 500, 100), "android.widget.TextView", "Mum"))),
        Node(box(0, 2200, 900, 2400), "android.widget.EditText", "Send a message", clickable = true, editable = true, focused = true),
        Node(box(900, 2200, 1080, 2400), "android.widget.ImageButton", resId = "com.chat:id/btnSend", clickable = true),
        Node(box(0, 300, 900, 400), "android.widget.EditText", "hunter2", editable = true, password = true),
    ))
    private val chatPane = Pane("com.chat", SIZE, Kind.APP, chat)

    private fun build(vararg panes: Pane, firstId: Int = 1) = buildScreen(panes.toList(), SIZE, firstId) { it == "com.bank" }

    @Test fun readsElements() {
        val s = build(chatPane, firstId = 7)
        assertEquals(listOf("Mum", "Send a message", "btnSend", "(password field)"), s.elements.map { it.label })
        assertEquals(listOf(7, 8, 9, 10), s.elements.map { it.id })
        assertEquals("[8] Send a message (clickable, input, focused)", s.elements[1].toString())
        assertFalse("hunter2" in s.text())
        assertTrue(s.text().startsWith("App: com.chat\n[7] Mum (clickable)\n"))
    }

    @Test fun passwordInsideARowStaysHidden() {
        val row = Node(box(0, 0, 100, 100), clickable = true, children = listOf(
            Node(box(0, 0, 50, 50), text = "PIN"), Node(box(50, 0, 100, 50), text = "1234", password = true)))
        assertEquals(listOf("PIN / (password field)"), elementsOf(row, SIZE).map { it.label })
    }

    @Test fun skipsInvisibleAndOffScreen() {
        val root = Node(SIZE, visible = false, children = listOf(
            Node(box(0, 0, 100, 100), text = "seen  \n twice"),
            Node(box(0, 0, 100, 100), text = "hidden", visible = false),
            Node(box(0, 2400, 100, 2500), text = "below"),
            Node(box(-50, 2300, 100, 2500), text = "partly"),
        ))
        val els = elementsOf(root, SIZE)
        assertEquals(listOf("seen twice", "partly"), els.map { it.label })
        assertEquals(box(0, 2300, 100, 2400), els[1].box)
    }

    @Test fun windowsInFrontHideWhatIsUnderThem() {
        val keyboard = Pane("com.keys", box(0, 1500, 1080, 2400), Kind.KEYBOARD)
        val s = build(keyboard, chatPane)
        assertEquals(listOf("Mum", "(password field)"), s.elements.map { it.label })
        assertTrue("keyboard is open" in s.text())
        assertEquals("com.chat", s.app)

        val dialog = Pane("android", box(100, 120, 980, 500), Kind.APP, Node(box(100, 120, 980, 500), text = "Hello", pkg = "android"))
        assertEquals(listOf("Hello", "Mum", "Send a message", "btnSend"), build(dialog, chatPane).elements.map { it.label })
    }

    @Test fun anyBlockedWindowBlocksEverything() {
        val bank = Pane("com.bank", box(0, 1200, 1080, 2400), Kind.APP, Node(SIZE, text = "£100", pkg = "com.bank"))
        for (s in listOf(
            build(chatPane, bank), build(bank, chatPane),
            build(Pane("com.chat", SIZE, Kind.APP, Node(SIZE, pkg = "com.chat", children = listOf(Node(SIZE, text = "£100", pkg = "com.bank"))))),
        )) {
            assertTrue(s.blocked && s.elements.isEmpty())
            assertTrue("not shown" in s.text() && "£100" !in s.text() && "Mum" !in s.text())
        }
    }

    @Test fun unknownAppsStopScreenshots() {
        val bubble = Pane(null, box(0, 0, 200, 200), Kind.OTHER)
        assertFalse(hasUnknownApp(listOf(bubble, chatPane), SIZE))
        assertTrue(hasUnknownApp(listOf(Pane(null, box(0, 0, 200, 200), Kind.APP), chatPane), SIZE))
        assertTrue(hasUnknownApp(listOf(Pane(null, SIZE, Kind.OTHER), chatPane), SIZE))
        assertTrue(hasUnknownApp(emptyList(), SIZE))
    }

    @Test fun sensitiveTouches() {
        val s = build(chatPane)
        assertNull(s.sensitiveAt(540, 100, s.elements[0]))
        assertEquals(3, s.sensitiveAt(994, 2306)?.id)
        assertNull(s.sensitiveAt(400, 2300)) // the message field

        // A harmless text inside a "Delete" button, and a harmless window behind a dialog.
        val card = Node(box(0, 0, 400, 400), text = "Delete account", clickable = true, children = listOf(Node(box(100, 100, 200, 200), text = "Icon")))
        assertEquals("Delete account", build(Pane("a", SIZE, Kind.APP, card)).sensitiveAt(150, 150)?.label)
        val list = Node(SIZE, children = List(30) { Node(box(0, it * 80, 1080, it * 80 + 80), text = "Row $it") })
        val dialog = Node(box(100, 1000, 900, 1400), children = listOf(
            Node(box(100, 1000, 900, 1100), text = "Delete this chat?"), button("OK", box(700, 1300, 900, 1400))))
        val both = build(Pane("a", dialog.box, Kind.APP, dialog), Pane("a", SIZE, Kind.APP, list))
        assertEquals("OK", both.sensitiveAt(800, 1350)?.label)
    }

    @Test fun sameElementAfterRereading() {
        val old = build(chatPane)
        assertEquals(11, build(chatPane, firstId = 11).same(old.elements[0])?.id)
        val moved = Node(SIZE, children = listOf(button("Mum", box(0, 200, 1080, 400))))
        assertNull(build(Pane("com.chat", SIZE, Kind.APP, moved)).same(old.elements[0]))
    }

    @Test fun longListsAreCut() {
        val list = Node(SIZE, children = List(MAX_ELEMENTS + 5) { Node(box(0, it, 10, it + 1), text = "Row $it") })
        val text = build(Pane("a", SIZE, Kind.APP, list)).text()
        assertTrue("Row 149" in text && "Row 150" !in text && "5 more not shown" in text)
        assertTrue("could not be read" in build().text())
    }

    @Test fun bars() {
        assertTrue(isBar(box(0, 0, 1080, 118), SIZE))
        assertTrue(isBar(box(0, 2274, 1080, 2400), SIZE))
        assertTrue(isBar(box(2274, 0, 2400, 1080), box(0, 0, 2400, 1080)))
        assertFalse(isBar(box(0, 0, 1080, 300), SIZE)) // a notification banner
        assertFalse(isBar(box(900, 500, 1050, 650), SIZE)) // a bubble
    }

    @Test fun appNames() {
        val apps = listOf(
            App("Maps", "com.google.android.apps.maps"), App("Maps Go", "com.google.android.apps.mapslite"),
            App("Phone", "com.google.android.dialer"), App("Phone Info", "phone"), App("Google Mail", "com.google.android.gm"),
        )
        fun match(name: String) = matchApps(apps, name).map { it.label }
        assertEquals(listOf("Maps"), match("maps"))
        assertEquals(listOf("Phone Info"), match("phone")) // exact package beats the exact label
        assertEquals(listOf("Google Mail"), match("googlemail"))
        assertEquals(listOf("Phone"), match("dialer"))
        assertEquals(listOf("Maps", "Maps Go"), match("map"))
        assertEquals(emptyList<String>(), match("nothing"))
        assertEquals(emptyList<String>(), match(" "))
    }

    @Test fun toolList() {
        val tools = toolDefinitions().let { a -> (0 until a.length()).map(a::getJSONObject) }.associateBy { it.getString("name") }
        assertEquals(setOf("look", "tap", "tap_sensitive", "type_text", "scroll", "swipe", "press", "open_app", "open_url",
            "list_apps", "wait_for", "release"), tools.keys)
        for (t in tools.values) {
            val schema = t.getJSONObject("inputSchema")
            val required = schema.getJSONArray("required")
            for (i in 0 until required.length()) assertTrue(schema.getJSONObject("properties").has(required.getString(i)))
        }
        val sensitive = tools.getValue("tap_sensitive")
        assertTrue(sensitive.getJSONObject("_meta").getBoolean("anthropic/requiresUserInteraction"))
        assertTrue(sensitive.getJSONObject("annotations").getBoolean("destructiveHint"))
        assertTrue(tools.getValue("look").getJSONObject("annotations").getBoolean("readOnlyHint"))
    }
}

class ReviewFixesTest {
    private val size = Box(0, 0, 1080, 2400)
    private fun chat(name: String, app: String = "com.chat") = buildScreen(
        listOf(Pane(app, size, Kind.APP, Node(size, pkg = app, children = listOf(
            Node(Box(0, 0, 1080, 200), text = name), Node(Box(900, 2200, 1080, 2400), text = "Send", clickable = true),
        )))), size, 1) { false }

    @Test fun approvedTapNeedsTheSameChat() {
        val alice = chat("Alice")
        val send = alice.elements[1]
        assertTrue(chat("Alice").sameWindow(alice, send))
        assertFalse(chat("Bob").sameWindow(alice, send))
        assertFalse(chat("Alice", "com.other").sameWindow(alice, send))
    }

    @Test fun topIsWhatATouchLandsOn() {
        assertEquals("Send", chat("Alice").top(1000, 2300)?.label)
        assertNull(chat("Alice").top(500, 1000))
    }

    @Test fun recentsIsRecognised() {
        val thumb = Node(size, resId = "com.launcher:id/task_thumbnail")
        assertTrue(isRecents(listOf(Pane("com.launcher", size, Kind.APP, Node(size, children = listOf(thumb))))))
        assertFalse(isRecents(listOf(Pane("com.launcher", size, Kind.APP, Node(size)))))
    }
}
