package com.mobilecomputeruse.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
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
        assertEquals(listOf("Mum", "(password field)", "Send a message", "btnSend"), s.elements.map { it.label })
        assertEquals(listOf(7, 8, 9, 10), s.elements.map { it.id })
        assertEquals("[9] field \"Send a message\" (focused) @240,1226", s.elements[2].line(s.scale))
        assertEquals("[10] button \"btnSend\" (no name) @528,1226", s.elements[3].line(s.scale))
        assertFalse("hunter2" in s.text())
        assertTrue(s.text().startsWith("App: com.chat\n[7] button \"Mum\" @288,53\n"))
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
        assertEquals(4, s.sensitiveAt(994, 2306)?.id)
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
        assertEquals(11, build(chatPane, firstId = 11).same(old.elements[0], old)?.id)
        val moved = Node(SIZE, children = listOf(button("Mum", box(0, 200, 1080, 400))))
        assertNull(build(Pane("com.chat", SIZE, Kind.APP, moved)).same(old.elements[0], old))
    }

    @Test fun onlyTheNumberOfAButtonChanged() {
        fun screen(vararg labels: String, top: Int = 0, pkg: String = "com.chat") = build(Pane(pkg, SIZE, Kind.APP, Node(SIZE, pkg = pkg,
            children = labels.mapIndexed { i, l -> button(l, box(0, top + i * 100, 1080, top + i * 100 + 100)) })))
        fun again(old: Screen, new: Screen, i: Int) = new.same(old.elements[i], old)?.label
        val old = screen("Filter", "View 108")
        assertEquals("View 30", again(old, screen("Filter", "View 30"), 1))
        assertEquals("View 1,030", again(old, screen("Filter", "View 1,030"), 1))
        assertNull(again(old, screen("Filter", "Buy 30"), 1))
        assertNull(again(old, screen("Filter", "View 30", top = 100), 1))
        assertNull(again(old, screen("Filter", "View 30", pkg = "com.other"), 1))
        // Rows that may have moved up instead.
        assertNull(again(screen("Chapter 1", "Chapter 2"), screen("Chapter 2", "Chapter 3"), 0))
        assertNull(again(screen("10"), screen("20"), 0))
        assertEquals("Walking mode: 26 minutes / 26 min", again(screen("Walking mode:"), screen("Walking mode: 26 minutes / 26 min"), 0))
        assertNull(again(screen("Walking mode:"), screen("Walking mode: off"), 0))
        assertEquals("Cheapest from 34 pounds", again(screen("Cheapest from Fetching results 38 pounds"), screen("Cheapest from 34 pounds"), 0))
        assertNull(again(screen("Loading..."), screen("Loading"), 0))
    }

    @Test fun typesOnAKeypad() {
        val labels = (0..9).map { "$it" } + listOf("divide", "multiply", "equals", "all clear", "point", "Delete")
        fun pad(labels: List<String>) = build(Pane("calc", SIZE, Kind.APP, Node(SIZE, children = labels.mapIndexed { i, l -> button(l, box(0, i * 100, 100, i * 100 + 100)) })))
        fun keys(text: String, clear: Boolean = false, enter: Boolean = false) = keypadKeys(pad(labels), text, clear, enter)?.map { it.label }
        assertEquals(listOf("all clear", "4", "1", "divide", "1", "point", "2", "multiply", "0", "equals"), keys("41 ÷ 1.2*0", clear = true, enter = true))
        assertEquals(listOf("1", "equals"), keys("1=", enter = true))
        assertThrows(PhoneError::class.java) { keys("4+1") }
        assertNull(keypadKeys(pad(labels.drop(1)), "1", false, false))
    }

    @Test fun loading() {
        fun loading(vararg nodes: Node) = build(Pane("a", SIZE, Kind.APP, Node(SIZE, children = nodes.toList()))).loading
        assertFalse(loading(Node(SIZE, text = "Hello")))
        assertTrue(loading(Node(SIZE, text = "Finding best route...")))
        assertFalse(loading(Node(SIZE, text = "Finding best route...", visible = false)))
        assertTrue(loading(Node(box(0, 0, 90, 90), spinner = true)))
        assertFalse(loading(Node(box(0, 2400, 90, 2490), spinner = true))) // below the screen
        val web = "android.webkit.WebView"
        assertTrue(loading(Node(SIZE, web, "Hacker News", children = listOf(Node(SIZE)))))
        assertFalse(loading(Node(SIZE, web, children = listOf(Node(SIZE, text = "A story")))))
        assertTrue("Still loading" in build(Pane("a", SIZE, Kind.APP, Node(SIZE, spinner = true))).text())
    }

    @Test fun hollow() {
        val bars = arrayOf(button("Back", box(0, 100, 1080, 250)), button("Tabs", box(0, 2200, 1080, 2400)))
        fun hollow(vararg nodes: Node) = build(Pane("a", SIZE, Kind.APP, Node(SIZE, children = nodes.toList()))).hollow
        assertTrue(hollow(*bars))
        assertFalse(hollow(*bars, button("Result", box(0, 1000, 1080, 1300))))
        assertFalse(hollow(*bars, button("Map", SIZE)))
    }

    private fun text(text: String, box: Box) = Node(box, "android.widget.TextView", text)
    private fun lines(vararg nodes: Node) = build(Pane("a", SIZE, Kind.APP, Node(SIZE, children = nodes.toList())))
        .text().lines().drop(1).map { it.replace(Regex("\\[\\d+] | @.*"), "") }

    @Test fun aRowIsNamedByItsOwnTextsAndHoldsItsButtons() {
        val row = Node(box(0, 400, 1080, 570), clickable = true, children = listOf(
            text("Mr. Tambourine Man", box(200, 420, 800, 480)), text("Song • Bob Dylan", box(200, 500, 800, 560)),
            button("Add to My Library", box(980, 440, 1060, 520)), button("More options", box(850, 440, 930, 520))))
        assertEquals(listOf("button \"Mr. Tambourine Man / Song • Bob Dylan\"", "  button \"More options\"", "  button \"Add to My Library\""), lines(row))
    }

    @Test fun sayEverythingOnce() {
        // WhatsApp: a picture in a picture, both to be tapped, and a tab whose text is also in its description.
        val picture = Node(box(30, 500, 160, 630), text = "Bonnie picture", clickable = true, children = listOf(button("Bonnie picture", box(30, 500, 160, 630))))
        val chat = Node(box(0, 480, 1080, 650), clickable = true, children = listOf(picture, text("Bonnie", box(190, 500, 500, 560)), text("Thank you", box(190, 570, 500, 640))))
        val tab = Node(box(0, 2200, 300, 2400), text = "Chats, 1 new notification", children = listOf(text("Chats", box(50, 2300, 250, 2350))))
        val calls = arrayOf(button("Calls", box(300, 2200, 600, 2400)), text("Calls", box(350, 2300, 550, 2350)))
        assertEquals(listOf("button \"Bonnie / Thank you\"", "  button \"Bonnie picture\"", "text \"Chats, 1 new notification\"", "button \"Calls\""), lines(chat, tab, *calls))
        val switch = Node(box(800, 0, 1000, 100), "android.widget.Switch", "Wi-Fi", clickable = true, checkable = true)
        assertEquals(listOf("button \"Wi-Fi / Home\"", "  switch \"Wi-Fi\" (unchecked)"),
            lines(Node(box(0, 0, 1080, 100), clickable = true, children = listOf(text("Wi-Fi", box(0, 0, 200, 50)), text("Home", box(0, 50, 200, 100)), switch))))
    }

    @Test fun aDialogInTheWindowOfItsPage() {
        // Chrome asks for a permission. (On the phone these two buttons are missing: Android lets apps hide them from services such as this one.)
        val name = "patatap.com wants to control your devices"
        val dialog = Node(box(0, 283, 1080, 2190), clickable = true, order = 33, children = listOf(Node(box(27, 1057, 1053, 1416), text = name, children = listOf(
            Node(box(27, 1057, 1053, 1206), order = 3, children = listOf(text(name, box(90, 1104, 990, 1206)))),
            Node(box(27, 1206, 1053, 1416), order = 6, children = listOf(button("Block", box(528, 1248, 759, 1374)), button("Allow", box(780, 1248, 1011, 1374))))))))
        val bar = Node(box(0, 136, 1080, 286), order = 16, children = listOf(button("Back", box(0, 136, 126, 283))))
        assertEquals(listOf("button \"Back\"", "button \"$name\"", "  button \"Block\"", "  button \"Allow\""), lines(Node(SIZE, children = listOf(bar, dialog))))
    }

    @Test fun wrappersWithoutANameAreLeftOut() {
        fun wrap(vararg inside: Node, id: String = "") = Node(box(0, 0, 1080, 1000), "android.view.View", resId = id, clickable = true, children = inside.toList())
        assertEquals(listOf("button \"Yes\"", "button \"No\""), lines(wrap(button("Yes", box(0, 0, 200, 100)), button("No", box(300, 0, 500, 100)))))
        assertEquals(listOf("button \"card_root\" (no name)"), lines(wrap(id = "x:id/card_root")))
        // Touching it might delete, so it must still be there to be refused.
        val s = build(Pane("a", SIZE, Kind.APP, wrap(button("Delete", box(0, 0, 200, 100)))))
        assertEquals("Delete", s.sensitiveAt(900, 900)?.label)
    }

    @Test fun whatIsUnderAPlayerIsLeftOut() {
        val list = Node(SIZE, order = 1, children = listOf(button("Song 1", box(0, 1700, 1080, 1900)), button("Song 2", box(0, 1950, 1080, 2150))))
        fun player(order: Int) = Node(box(0, 1940, 1080, 2160), text = "Player", clickable = true, order = order)
        assertEquals(listOf("button \"Song 1\"", "button \"Player\""), lines(list, player(2)))
        assertEquals(listOf("button \"Song 1\"", "button \"Player\"", "button \"Song 2\""), lines(list, player(1))) // not known what is on top
    }

    @Test fun tapsNextToWhatIsInTheWay() {
        // A floating bubble of another app over the middle of a row.
        val bubble = Pane("com.bubble", box(480, 950, 600, 1100), Kind.OTHER)
        val s = build(bubble, Pane("a", SIZE, Kind.APP, Node(SIZE, children = listOf(button("Row", box(0, 1000, 1080, 1100))))))
        val row = s.elements.single()
        assertFalse(bubble.box.contains(row.x, row.y))
        assertTrue(row.box.contains(row.x, row.y))
        // The row's own button in its middle.
        val play = Node(box(0, 0, 1080, 200), text = "Song", clickable = true, children = listOf(button("Play", box(400, 0, 700, 200))))
        val e = build(Pane("a", SIZE, Kind.APP, play)).elements[0]
        assertTrue(e.label == "Song" && e.x !in 400 until 700)
    }

    @Test fun followsAnElementThatMoved() {
        fun rows(vararg names: String, top: Int = 0) = build(Pane("a", SIZE, Kind.APP, Node(SIZE, children = names.mapIndexed { i, n ->
            Node(box(0, top + i * 200, 1080, top + i * 200 + 200), clickable = true, children = listOf(
                text(n, box(0, top + i * 200, 500, top + i * 200 + 200)), button("More", box(900, top + i * 200, 1000, top + i * 200 + 200))))
        })))
        val old = rows("A", "B", "C")
        val more = old.elements.last { it.label == "More" }
        val new = rows("A", "B", "C", top = 90)
        assertEquals(new.elements.last(), new.same(more, old))
        assertNull(rows("A", "B", "D").same(more, old)) // the same place, but the button of another row
        assertNull(rows("C", "X", "Y").same(more, old)) // another page
        assertNull(rows("A", "B", "C", "C", top = 90).same(more, rows("A", "B", "C", "C"))) // which one?
    }

    @Test fun asksForAPictureWhenLittleCanBeRead() {
        fun poor(vararg nodes: Node) = build(Pane("a", SIZE, Kind.APP, Node(SIZE, children = nodes.toList()))).poor
        assertTrue(poor())
        assertTrue(poor(Node(SIZE, "android.view.SurfaceView", clickable = true)))
        assertFalse(poor(*Array(12) { button("Row $it", box(0, it * 200, 1080, it * 200 + 200)) }))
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
        assertEquals(setOf("look", "tap", "tap_sensitive", "type_text", "scroll", "swipe", "press", "open_app", "open_url", "open_intent", "spotify_play", "spotify_queue", "spotify_add_to_playlist",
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
