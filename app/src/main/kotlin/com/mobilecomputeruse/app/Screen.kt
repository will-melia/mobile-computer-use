package com.mobilecomputeruse.app

import kotlin.math.max

// What Claude sees of the screen. Pure, so it is unit tested; PhoneReader fills it from the phone.

const val MAX_ELEMENTS = 150
const val SHOT_MAX = 1280 // longest side of a screenshot
const val GRID = 100      // between the lines drawn on it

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
    val spinner: Boolean = false,
    val checkable: Boolean = false,
    val selected: Boolean = false,
    /** Among its siblings: a higher one is drawn over a lower one. */
    val order: Int = 0,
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

/**
 * [window]: index of its window, 0 is the front one. [x], [y]: where to tap it, clear of whatever lies over it.
 * [row]: label of the control it is listed under, [depth] levels deep.
 */
class Element(
    val id: Int,
    val label: String,
    val box: Box,
    val resId: String = "",
    val flags: List<String> = emptyList(),
    val window: Int = 0,
    val x: Int = box.centerX,
    val y: Int = box.centerY,
    val depth: Int = 0,
    val row: String = "",
    val role: String = "text",
) {
    fun with(id: Int) = Element(id, label, box, resId, flags, window, x, y, depth, row, role)

    /** Such as: [12] switch "Bluetooth" (checked) @500,310 */
    fun line(scale: Double): String {
        val notes = flags - setOf("clickable", "input")
        return "  ".repeat(depth) + "[$id] $role \"$label\"" + (if (notes.isEmpty()) "" else notes.joinToString(", ", " (", ")")) +
            " @${(x / scale).toInt()},${(y / scale).toInt()}"
    }
}

class Shot(val jpeg: ByteArray, val width: Int, val height: Int, val black: Boolean = false, val grid: Boolean = false)

class Screen(
    val app: String,
    val elements: List<Element>,
    val size: Box,
    val blocked: Boolean = false,
    val keyboard: Box? = null,
    val shot: Shot? = null,
    val note: String? = null,
    val recents: Boolean = false,
    val loading: Boolean = false,
) {
    /** Screen pixels per screenshot pixel. The list and x,y use screenshot pixels, also when there is no screenshot. */
    val scale get() = max(1.0, max(size.width, size.height) / SHOT_MAX.toDouble())

    /** Too little could be read to work with, as in games, maps, videos and some web pages, so a picture is needed. */
    val poor get() = !blocked && (hollow || elements.count { "clickable" in it.flags && "no name" !in it.flags } < 2)

    fun with(shot: Shot?, note: String?) = Screen(app, elements, size, blocked, keyboard, shot, note, recents, loading)

    /** Nothing at all on nearly half of its height, as when an app shows its bars but not its content yet. */
    val hollow: Boolean
        get() {
            var end = size.top // of what is covered so far
            var gap = 0
            for (box in (elements.map { it.box } + listOfNotNull(keyboard)).sortedBy { it.top }) {
                gap = max(gap, box.top - end)
                end = max(end, box.bottom)
            }
            return !blocked && elements.isNotEmpty() && max(gap, size.bottom - end) > size.height * 45 / 100
        }

    /**
     * [e] of the screen [old] after the screen was read again. It may have moved if there is no doubt that it is the same
     * one, and its label may have got another number, such as "View 108" that became "View 30".
     */
    fun same(e: Element, old: Screen): Element? =
        elements.find { it.label == e.label && it.box == e.box && sameRow(it, e) } ?: moved(e, old) ?: recounted(e, old)

    private fun sameRow(a: Element, b: Element) = a.row == b.row || onlyNumberChanged(b.row, a.row)

    private fun moved(e: Element, old: Screen): Element? {
        if (app != old.app || "no name" in e.flags) return null
        fun alike(s: Screen) = s.elements.filter {
            it.window == e.window && it.label == e.label && it.resId == e.resId && it.role == e.role && sameRow(it, e)
        }
        // "Follow" on the page of someone else is another button, so most of what was around it must still be there.
        val labels = elements.filter { it.window == e.window }.map { it.label }.toSet()
        val before = old.elements.filter { it.window == e.window }.map { it.label }.toSet()
        if (alike(old).size != 1 || before.count { it in labels } * 2 <= before.size) return null
        return alike(this).singleOrNull()
    }

    private fun recounted(e: Element, old: Screen): Element? {
        if (app != old.app) return null
        fun alike(s: Screen) = s.elements.filter {
            it.window == e.window && it.resId == e.resId && ("clickable" in it.flags) == ("clickable" in e.flags) &&
                onlyNumberChanged(e.label, it.label)
        }
        // In a list of "Chapter 1", "Chapter 2" the rows may have moved instead, so it must be the only one of its kind.
        if (alike(old).size != 1) return null
        return alike(this).singleOrNull()?.takeIf {
            it.box.top == e.box.top && it.box.bottom == e.box.bottom && it.box.contains(e.box.centerX, e.box.centerY)
        }
    }

    /** Nothing in the list differs, not even a place or a state. */
    fun looksLike(s: Screen) = app == s.app && elements.isNotEmpty() && keyboard == s.keyboard && elements.map { it.with(0).line(1.0) } == s.elements.map { it.with(0).line(1.0) }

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
            val several = elements.map { it.window }.distinct().size > 1
            var window = -1
            for (e in elements.take(MAX_ELEMENTS)) {
                if (several && e.window != window) add(if (window < 0) "-- in front --" else "-- behind it --")
                window = e.window
                add(e.line(scale))
            }
            if (elements.isEmpty()) {
                add("(the elements of this screen could not be read" + if (shot != null) "; use the screenshot and x,y)" else ")")
            }
            if (elements.size > MAX_ELEMENTS) add("... ${elements.size - MAX_ELEMENTS} more not shown; scroll to reach them")
            if (loading) add("Still loading. If what you need is missing, call wait_for.")
            if (keyboard != null) add("The keyboard is open and covers part of the screen; press back to hide it.")
            if (shot != null) add("Screenshot is ${shot.width}x${shot.height} px." + if (!shot.grid) "" else " The grid on it is not part " +
                "of the app: its lines are $GRID px apart, and x,y is written where they cross. Read off x,y for tap from the nearest crossing.")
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

/** The keys 0 to 9 of a keypad, or nothing if they are not all there. */
fun digitKeys(elements: List<Element>) = elements
    .filter { it.label.length == 1 && it.label[0] in '0'..'9' && "clickable" in it.flags }
    .takeIf { keys -> keys.map { it.label }.toSet().size == 10 }.orEmpty()

private val KEY_NAMES = mapOf(
    '+' to listOf("plus", "add"), '-' to listOf("minus", "subtract"), '−' to listOf("minus", "subtract"),
    '*' to listOf("multiply", "times"), '×' to listOf("multiply", "times"),
    '/' to listOf("divide", "divided by"), '÷' to listOf("divide", "divided by"),
    '.' to listOf("point", "decimal point"), '%' to listOf("percent", "percentage"), '=' to listOf("equals", "equal"),
    '(' to listOf("left parenthesis", "left or right parenthesis"), ')' to listOf("right parenthesis", "left or right parenthesis"),
)

/**
 * The keys to tap to type [text] on a calculator, which shows its sum in a field that ignores other ways of typing.
 * Null if there is no keypad on the screen.
 */
fun keypadKeys(s: Screen, text: String, clear: Boolean, enter: Boolean): List<Element>? {
    if (digitKeys(s.elements).isEmpty()) return null
    fun key(vararg names: String) = s.elements.find { e -> "clickable" in e.flags && names.any { it.equals(e.label, ignoreCase = true) } }
    val wanted = text.filterNot { it.isWhitespace() } + if (enter && !text.trimEnd().endsWith("=")) "=" else ""
    return buildList {
        if (clear) add(key("all clear", "clear", "AC", "C") ?: throw PhoneError("Nothing was typed: no key to clear was found. Tap it yourself."))
        for (c in wanted) {
            add(key(c.toString(), *KEY_NAMES[c].orEmpty().toTypedArray())
                ?: throw PhoneError("Nothing was typed: there is no key for '$c'. Tap the keys yourself, all in one call with tap and ids."))
        }
    }
}

/** The recent apps view, whose thumbnails can show a blocked app. */
fun isRecents(panes: List<Pane>) = panes.any { p -> p.root?.all()?.any { it.visible && it.resId.endsWith("id/task_thumbnail") } == true }

private val LOADING = Regex("\\b(loading|fetching|searching|please wait|finding (the )?(best|cheapest))\\b", RegexOption.IGNORE_CASE)

/** Does it say that there is more to come: a spinner, "Loading...", or a web page without anything in it yet? */
fun isLoading(panes: List<Pane>, size: Box) = panes.any { p ->
    p.kind == Kind.APP && p.root?.all()?.any { n ->
        val box = n.box.clip(size)
        n.visible && !box.isEmpty && (n.spinner || (n.text.length <= 60 && !n.editable && LOADING.containsMatchIn(n.text)) ||
            (n.cls == "android.webkit.WebView" && box.area > size.area / 4 &&
                n.all().drop(1).none { it.visible && (it.text.isNotBlank() || it.clickable) }))
    } == true
}

private val NUMBER = Regex("\\d+([.,:]\\d+)*")
private val FETCHING = Regex("\\b(loading|fetching)( results)?\\b[.\u2026]* ?", RegexOption.IGNORE_CASE)

/** "View 108" and "View 30", or "Walking:" and "Walking: 26 minutes", or "From Fetching results £38" and "From £34". */
fun onlyNumberChanged(old: String, new: String): Boolean {
    fun shape(s: String) = NUMBER.replace(FETCHING.replace(s, ""), "#").trim()
    if (shape(old).none { it.isLetter() }) return false
    if (shape(old) == shape(new)) return true
    return old.endsWith(":") && new.startsWith(old) && new.drop(old.length).trimStart().firstOrNull()?.isDigit() == true
}

/** [panes] front to back. Ids start at [firstId]. */
fun buildScreen(panes: List<Pane>, size: Box, firstId: Int, isBlocked: (String) -> Boolean): Screen {
    // A window can embed views of another app, so look at every node's package.
    val packages = panes.flatMap { p -> listOfNotNull(p.pkg) + p.root?.all()?.map { it.pkg }.orEmpty() }.toSet()
    packages.firstOrNull(isBlocked)?.let { return Screen(it, emptyList(), size, blocked = true) }

    val out = mutableListOf<Element>()
    panes.forEachIndexed { i, pane ->
        pane.root?.let { elementsOf(it, size, i, panes.take(i).map(Pane::box)) }.orEmpty().mapTo(out) { it.with(firstId + out.size) }
    }
    val apps = panes.withIndex().filter { (i, p) -> p.kind == Kind.APP || out.any { it.window == i } }
    return Screen(
        apps.mapNotNull { it.value.pkg }.distinct().joinToString(", "), out, size,
        keyboard = panes.find { it.kind == Kind.KEYBOARD }?.box, recents = isRecents(panes), loading = isLoading(panes, size),
    )
}

private fun ownText(n: Node) = when {
    !n.visible -> ""
    n.password -> "(password field)"
    else -> n.text.split(Regex("[\\s\\p{Z}]+")).filter { it.isNotEmpty() }.joinToString(" ")
}

private const val LABEL_MAX = 200

/** Where in a box to tap: the middle, or else the free place that is nearest to it. */
private val PLACES = listOf(0.5, 0.35, 0.65, 0.2, 0.8, 0.1, 0.9).let { f -> f.flatMap { y -> f.map { x -> x to y } } }
    .sortedBy { (x, y) -> (x - 0.5) * (x - 0.5) + (y - 0.5) * (y - 0.5) }

private const val FINGER = 16 // keep this far from what lies over it

private fun freePoint(box: Box, covers: List<Box>): Pair<Int, Int>? {
    val near = covers.filter { !it.clip(box).isEmpty }.map { Box(it.left - FINGER, it.top - FINGER, it.right + FINGER, it.bottom + FINGER) }
    return PLACES.map { (x, y) -> (box.left + box.width * x).toInt() to (box.top + box.height * y).toInt() }
        .find { (x, y) -> box.contains(x, y) && near.none { it.contains(x, y) } }
}

/** Something to show. [covers] is what lies over it, [inside] what is listed under it, which only controls have. */
private class Item(val node: Node, val box: Box, val text: String, val covers: List<Box>, val control: Boolean, val inside: List<Item> = emptyList())

/** Is [part] in [whole] as whole words? "1" is not in "11 songs". */
private fun repeats(whole: String, part: String): Boolean {
    var at = whole.indexOf(part, ignoreCase = true)
    while (at >= 0) {
        val end = at + part.length
        if (!(at > 0 && whole[at - 1].isLetterOrDigit() && part.first().isLetterOrDigit()) &&
            !(end < whole.length && whole[end].isLetterOrDigit() && part.last().isLetterOrDigit())) return true
        at = whole.indexOf(part, at + 1, ignoreCase = true)
    }
    return false
}

/**
 * The useful nodes of one window, without ids: every control once, named by its own texts, with the controls inside it
 * listed under it, from top to bottom. [front]: what lies over the window. What cannot be touched is left out.
 */
fun elementsOf(root: Node, screen: Box, window: Int = 0, front: List<Box> = emptyList()): List<Element> {
    fun controls(n: Node): List<Box> = n.all().filter { it.visible && (it.clickable || it.editable) }.map { it.box.clip(screen) }
        // One over the whole screen may let touches through, so it does not count.
        .filter { !it.isEmpty && it.area < screen.area * 8 / 10 }.toList()

    fun items(n: Node, covers: List<Box>): List<Item> {
        val drawn = n.children.any { it.order != n.children[0].order } // web pages do not say what is on top
        val over = if (drawn) n.children.map { it.order to controls(it) }.filter { it.second.isNotEmpty() } else emptyList()
        val inner = n.children.flatMap { c -> items(c, covers + over.filter { it.first > c.order }.flatMap { it.second }) }
        val box = n.box.clip(screen)
        if (!n.visible || box.isEmpty) return inner
        val own = ownText(n)
        fun rest(name: String) = inner.filter { it.control || !repeats(name, it.text) }
        if (!n.clickable && !n.editable) {
            return if (own.isEmpty()) inner else listOf(Item(n, box, own, covers, false)) + rest(own)
        }
        fun control(text: String, inside: List<Item>) = listOf(Item(n, box, text, covers, true, inside))
        val nested = inner.filter { it.control }
        // Two controls on top of each other with the same name are one, and the inner one gets the touch.
        fun twin(name: String) = nested.singleOrNull()?.takeIf { it.box.contains(box.centerX, box.centerY) && it.text == name }
        if (own.isNotEmpty()) return twin(own)?.let { rest(own) } ?: control(own, rest(own))

        // A row usually holds its name in the texts inside it.
        val texts = inner.filter { !it.control }.map { it.text }.distinct()
        val name = texts.joinToString(" / ")
        if (name.length > LABEL_MAX) return control(name.take(80).trimEnd() + "…", inner)
        if (name.isNotEmpty()) return twin(name)?.let { nested } ?: control(name, nested)
        if (nested.isEmpty()) return control("", nested)
        // Only a wrapper around other controls, unless touching it might do what they say.
        val all = nested.map { it.text }.filter { it.isNotEmpty() }.distinct().joinToString(" / ").take(LABEL_MAX)
        val risky = isSensitive(Element(0, all, box, n.resId.substringAfterLast('/')))
        return if (risky && twin(all) == null) control(all, nested) else nested
    }

    val out = mutableListOf<Element>()
    fun add(items: List<Item>, depth: Int, row: String) {
        for (i in inReadingOrder(items)) {
            val n = i.node
            val inside = i.inside.filter { it.control }.map { it.box }
            val resId = n.resId.substringAfterLast('/')
            val label = i.text.take(LABEL_MAX).ifEmpty { resId }.ifEmpty { n.cls.substringAfterLast('.') }
            val at = freePoint(i.box, i.covers + inside) ?: freePoint(i.box, i.covers)
            if (at != null) {
                val flags = listOf(
                    "clickable" to n.clickable, "input" to n.editable, "password" to n.password,
                    "checked" to n.checked, "unchecked" to (n.checkable && !n.checked && roleOf(n) in setOf("switch", "checkbox", "radio")), "selected" to n.selected,
                    "focused" to n.focused, "disabled" to !n.enabled, "no name" to i.text.isEmpty(),
                ).filter { it.second }.map { it.first }
                out += Element(0, label, i.box, resId, flags, window, at.first, at.second, depth, row, roleOf(n))
            }
            add(i.inside, if (at != null) depth + 1 else depth, label)
        }
    }
    val all = items(root, front)
    // A text over a button that says the same.
    val names = all.flatMap { i -> sequenceOf(i).plus(i.inside) }.filter { it.control }
    add(all.filter { t -> t.control || names.none { it.text.equals(t.text, ignoreCase = true) && it.box.contains(t.box.centerX, t.box.centerY) } }, 0, "")
    return out
}

private fun roleOf(n: Node): String {
    val cls = n.cls.substringAfterLast('.')
    return when {
        n.editable -> "field"
        "Switch" in cls || "Toggle" in cls -> "switch"
        "Check" in cls -> "checkbox"
        "Radio" in cls -> "radio"
        n.clickable -> "button"
        else -> "text"
    }
}

/** From top to bottom, and from left to right what is side by side. */
private fun inReadingOrder(items: List<Item>): List<Item> {
    val lines = mutableListOf<MutableList<Item>>()
    for (i in items.sortedBy { it.box.top }) {
        val line = lines.lastOrNull()?.takeIf { l ->
            val b = l.first().box
            minOf(b.bottom, i.box.bottom) - maxOf(b.top, i.box.top) > minOf(b.height, i.box.height) / 2 &&
                l.all { it.box.right <= i.box.left || it.box.left >= i.box.right }
        }
        if (line != null) line += i else lines += mutableListOf(i)
    }
    return lines.flatMap { l -> l.sortedBy { it.box.left } }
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
