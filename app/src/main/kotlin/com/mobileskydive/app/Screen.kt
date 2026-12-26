package com.mobileskydive.app

import kotlin.math.max

// What Claude sees of the screen. Pure, so it is unit tested; PhoneReader fills it from the phone.

const val MAX_ELEMENTS = 150

/** In screen pixels; right and bottom are just outside. */
data class Box(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    val width get() = right - left
    val height get() = bottom - top
    val centerX get() = (left + right) / 2
    val centerY get() = (top + bottom) / 2
    val area get() = width.toLong() * height
    val isEmpty get() = width <= 0 || height <= 0
    fun contains(x: Int, y: Int) = x in left until right && y in top until bottom
    fun clip(b: Box) = Box(maxOf(left, b.left), maxOf(top, b.top), minOf(right, b.right), minOf(bottom, b.bottom))
}

/** The parts of an AccessibilityNodeInfo that matter. Not a data class: nodes are compared by identity. */
class Node(
    val box: Box,
    val cls: String = "",
    val text: String = "",
    val resId: String = "",
    val pkg: String = "",
    val clickable: Boolean = false,
    val editable: Boolean = false,
    val password: Boolean = false,
    val checked: Boolean = false,
    val focused: Boolean = false,
    val enabled: Boolean = true,
    val visible: Boolean = true,
    val children: List<Node> = emptyList(),
) {
    /** This node and everything in it, in document order. */
    fun all(): Sequence<Node> = sequence {
        yield(this@Node)
        for (c in children) yieldAll(c.all())
    }
}

enum class Kind { APP, KEYBOARD, OTHER }

/** One window. [pkg] is null when the phone would not say whose it is. */
class Pane(val pkg: String?, val box: Box, val kind: Kind, val root: Node? = null)

/** [window]: index of its window, 0 is the front one. */
class Element(
    val id: Int,
    val label: String,
    val box: Box,
    val resId: String = "",
    val flags: List<String> = emptyList(),
    val window: Int = 0,
) {
    override fun toString() = "[$id] $label" + if (flags.isEmpty()) "" else flags.joinToString(", ", " (", ")")
}

class Shot(val jpeg: ByteArray, val width: Int, val height: Int, val black: Boolean = false)

class Screen(
    val app: String,
    val elements: List<Element>,
    val size: Box,
    val blocked: Boolean = false,
    val keyboard: Box? = null,
    val shot: Shot? = null,
    val note: String? = null,
    val recents: Boolean = false,
) {
    fun with(shot: Shot?, note: String?) = Screen(app, elements, size, blocked, keyboard, shot, note, recents)

    /** The same element after the screen was read again, if it has not moved or changed. */
    fun same(e: Element) = elements.find { it.label == e.label && it.box == e.box }

    /** For an approved tap: "Send" in the same place of another app or chat is not what the user approved. */
    fun sameWindow(old: Screen, e: Element): Boolean {
        fun around(s: Screen) = s.elements.filter { it.window == e.window }.map { it.label }
        return app == old.app && around(this) == around(old)
    }

    /** What a touch at this point lands on. */
    fun top(x: Int, y: Int) = elements.filter { it.box.contains(x, y) }.minWithOrNull(compareBy({ it.window }, { it.box.area }))

    /** The sensitive thing a touch at this point would hit, if any. [target] is the element meant, if known. */
    fun sensitiveAt(x: Int, y: Int, target: Element? = null): Element? {
        val hit = elements.filter { it.box.contains(x, y) }
        val front = hit.minOfOrNull { it.window }
        // Whatever else sits under the finger counts too, such as the button around a text.
        val under = hit.filter { it.window == front }.sortedBy { it.box.area }
        return listOfNotNull(target, under.firstOrNull(), under.find { "clickable" in it.flags })
            .find { e -> isSensitive(e, elements.filter { it.window == e.window }) }
    }

    fun text(): String {
        if (blocked) {
            return "App: $app\nThis app is on the blocked list (banking, passwords, codes, or this remote control " +
                "itself), so its screen is not shown and cannot be used. Press home or back, or open another app."
        }
        return buildList {
            add("App: ${app.ifEmpty { "unknown" }}")
            elements.take(MAX_ELEMENTS).forEach { add(it.toString()) }
            if (elements.isEmpty()) {
                add("(the elements of this screen could not be read" + if (shot != null) "; use the screenshot and x,y)" else ")")
            }
            if (elements.size > MAX_ELEMENTS) add("... ${elements.size - MAX_ELEMENTS} more not shown; scroll to reach them")
            if (keyboard != null) add("The keyboard is open and covers part of the screen; press back to hide it.")
            if (shot != null) add("Screenshot is ${shot.width}x${shot.height} px.")
            if (note != null) add(note)
        }.joinToString("\n")
    }
}

/** The status and navigation bars: a system window along a whole edge, but thin. */
fun isBar(box: Box, size: Box): Boolean {
    val thin = max(size.width, size.height) / 16
    return (box.height <= thin && box.width >= size.width * 0.9) || (box.width <= thin && box.height >= size.height * 0.9)
}

/** Could something in here be a blocked app that we failed to recognise? Then no screenshot. */
fun hasUnknownApp(panes: List<Pane>, size: Box) =
    panes.none { it.kind == Kind.APP || it.box.area >= size.area / 2 } ||
        panes.any { it.pkg == null && (it.kind == Kind.APP || it.box.area >= size.area / 2) }

/** The recent apps view, whose thumbnails can show a blocked app. */
fun isRecents(panes: List<Pane>) = panes.any { p -> p.root?.all()?.any { it.visible && it.resId.endsWith("id/task_thumbnail") } == true }

/** [panes] front to back. Ids start at [firstId]. */
fun buildScreen(panes: List<Pane>, size: Box, firstId: Int, isBlocked: (String) -> Boolean): Screen {
    // A window can embed views of another app, so look at every node's package.
    val packages = panes.flatMap { p -> listOfNotNull(p.pkg) + p.root?.all()?.map { it.pkg }.orEmpty() }.toSet()
    packages.firstOrNull(isBlocked)?.let { return Screen(it, emptyList(), size, blocked = true) }

    val out = mutableListOf<Element>()
    panes.forEachIndexed { i, pane ->
        val front = panes.take(i)
        pane.root?.let { elementsOf(it, size, i) }.orEmpty()
            // A tap goes to the centre, so an element whose centre is covered cannot be used.
            .filterNot { e -> front.any { it.box.contains(e.box.centerX, e.box.centerY) } }
            .mapTo(out) { Element(firstId + out.size, it.label, it.box, it.resId, it.flags, i) }
    }
    val apps = panes.withIndex().filter { (i, p) -> p.kind == Kind.APP || out.any { it.window == i } }
    return Screen(
        apps.mapNotNull { it.value.pkg }.distinct().joinToString(", "), out, size,
        keyboard = panes.find { it.kind == Kind.KEYBOARD }?.box, recents = isRecents(panes),
    )
}

private fun ownText(n: Node) = when {
    !n.visible -> ""
    n.password -> "(password field)"
    else -> n.text.split(Regex("[\\s\\p{Z}]+")).filter { it.isNotEmpty() }.joinToString(" ")
}

/** The useful nodes of one window, without ids. */
fun elementsOf(root: Node, screen: Box, window: Int = 0): List<Element> {
    val out = mutableListOf<Element>()
    val named = HashSet<Node>() // nodes whose text is already part of a row's label
    for (n in root.all()) {
        val control = n.clickable || n.editable
        var text = ownText(n)
        if (!n.visible || (text.isEmpty() && !control) || (n in named && !control)) continue
        val box = n.box.clip(screen)
        if (box.isEmpty) continue
        if (text.isEmpty()) { // a clickable row usually holds its label in a child
            text = n.all().map(::ownText).filter { it.isNotEmpty() }.joinToString(" / ")
            if (text.length <= 200) named += n.all()
        }
        val resId = n.resId.substringAfterLast('/')
        val flags = listOf(
            "clickable" to n.clickable, "input" to n.editable, "password" to n.password,
            "checked" to n.checked, "focused" to n.focused, "disabled" to !n.enabled,
        ).filter { it.second }.map { it.first }
        val label = text.take(200).ifEmpty { resId }.ifEmpty { n.cls.substringAfterLast('.') }
        out += Element(0, label, box, resId, flags, window)
    }
    return out
}

data class App(val label: String, val pkg: String, val activity: String = "") {
    override fun toString() = "$label ($pkg)"
}

/** Apps meant by [name]: exact package, else exact label, else part of either. */
fun matchApps(apps: List<App>, name: String): List<App> {
    fun squash(s: String) = s.lowercase().filterNot { it.isWhitespace() }
    val q = squash(name)
    if (q.isEmpty()) return emptyList()
    return apps.filter { it.pkg.lowercase() == q }.take(1) // several icons, one app: its main one is opened
        .ifEmpty { apps.filter { squash(it.label) == q } }
        .ifEmpty { apps.filter { q in squash(it.label) || q in it.pkg.lowercase() } }
}
