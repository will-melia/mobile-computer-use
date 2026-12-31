package com.mobilecomputeruse.app

import java.net.URLEncoder
import java.text.Normalizer
import kotlin.math.min

// Plays, queues and saves songs in the Spotify app, by the ids and texts of its screens. Knows nothing about Android.

const val SPOTIFY = "com.spotify.music"
const val MAX_SONGS = 8 // each takes 6 to 7 s
private const val TICK = 0.05 // a tick fills 0.13 of the box around it, the plus sign nothing
private const val ENOUGH = 50_000L // ms: start no more songs after this, because the Mac waits 90 s for an answer

data class Song(val title: String, val artist: String = "") {
    override fun toString() = "'$title'" + if (artist.isBlank()) "" else " by $artist"
}

/** What Spotify needs of the phone. */
interface Hands {
    /** Opens a link in the Spotify app. */
    fun open(uri: String)
    /** Spotify's front window as it is now, or null when it is not on the screen, or not yet. */
    fun window(): Node?
    fun tap(n: Node)
    fun back()
    fun type(text: String)
    /** How much of this part of the screen is Spotify's green, 0 to 1. */
    fun green(box: Box): Double
    fun pause(ms: Long)
    fun now(): Long
}

class Spotify(private val phone: Hands) {
    fun play(song: Song): String {
        val row = search(song)
        phone.tap(row.root)
        until(6000) { w -> w.takeIf { isPlaying(it, row.song.title) } }
            ?: return "Tapped ${row.song}, but Spotify does not show that it is playing. Check the screen."
        return "Playing ${row.song}"
    }

    fun queue(songs: List<Song>): String {
        val done = if (songs.isEmpty()) "Opened the queue" else each(songs, "Added to the queue") { song ->
            val row = openMenu(song)
            phone.tap(menuItem("Add to Queue"))
            until(5000) { it.text(ADDED_TO_QUEUE) }
                ?: throw PhoneError("Spotify did not confirm that ${row.song} was added, so check the queue before trying again.")
            row.song.toString()
        }
        try {
            phone.open("spotify:queue")
            until(4000) { it.text("Queue") }
        } catch (e: PhoneError) {
            return "$done\nThe queue could not be opened: ${e.message}"
        }
        return done
    }

    fun addToPlaylist(songs: List<Song>, playlist: String): String = each(songs, "In the playlist '$playlist'") { song ->
        val row = openMenu(song)
        phone.tap(menuItem("Add to playlist"))
        try {
            if (save(row.song, playlist)) "${row.song}" else "${row.song} (was already in it)"
        } catch (e: PhoneError) {
            // Leave without saving, or the next song would start on this page.
            try { phone.window()?.text("Cancel")?.let(phone::tap) } catch (_: PhoneError) {}
            throw e
        }
    }

    /** Does [add] for every song, and tells which ones failed: those that were added must not be added again. */
    private fun each(songs: List<Song>, what: String, add: (Song) -> String): String {
        val start = phone.now()
        val done = mutableListOf<String>()
        val failed = mutableListOf<String>()
        for (song in songs) {
            if (phone.now() - start > ENOUGH) {
                failed += "$song: there was no time left for it. Call this again with only the songs that are left."
                continue
            }
            try {
                done += add(song)
            } catch (e: PhoneError) {
                failed += "$song: ${e.message}"
            }
        }
        val problems = if (failed.isEmpty()) "" else "Not added:\n" + failed.joinToString("\n") { "- $it" }
        if (done.isEmpty()) throw PhoneError(problems)
        return "$what: ${done.joinToString(", ")}" + if (failed.isEmpty()) "" else "\n$problems"
    }

    // --- finding a song ---

    private fun search(song: Song): SongRow {
        // Spotify takes the last part of the path, so a slash, as in AC/DC, must go.
        val query = "${song.title} ${song.artist}".replace(Regex("[/\\s]+"), " ").trim()
        phone.open("https://open.spotify.com/search/" + URLEncoder.encode(query, "UTF-8").replace("+", "%20"))
        var seen = emptyList<SongRow>()
        fun find(ms: Long) = until(ms) { w ->
            if (w.all().none { it.editable && it.visible && plain(it.text) == plain(query) }) return@until null
            seen = songRows(w)
            bestMatch(seen, song)
        }
        find(8000)?.let { return it }
        // Albums, videos and podcasts can push the song off the screen.
        val all = seen
        phone.window()?.text("Songs", clickableOnly = true)?.let {
            phone.tap(it)
            find(4000)?.let { row -> return row }
        }
        val found = (all + seen).map { it.song }.distinct()
        throw PhoneError(
            if (found.isEmpty()) "Spotify did not show any songs for it. Call look to see why."
            else "it is not among the songs that Spotify found: ${found.take(10).joinToString("; ")}. If one of them is meant, use its exact title and artist.",
        )
    }

    private fun openMenu(song: Song): SongRow {
        val row = search(song)
        // What the last song said must be gone, or it would pass for the answer to this one.
        until(6000) { w -> w.takeIf { it.text(ADDED_TO_QUEUE) == null } }
        // Results move while pictures load, so take the place where the row is now.
        val now = phone.window()?.let { w -> songRows(w).find { it.song == row.song } } ?: row
        phone.tap(now.menu)
        // The menu of the wrong song would be a silent mistake, so it must name this one.
        until(4000) { w -> w.takeIf { it.text("Go to Queue") != null && songRows(it).isEmpty() } }?.let { menu ->
            if (menu.text(row.song.title) != null) return row
            phone.back()
        }
        throw PhoneError("the menu of ${row.song} did not open.")
    }

    private fun menuItem(label: String): Node = phone.window()?.text(label) ?: run {
        phone.back()
        throw PhoneError("Spotify does not offer '$label' for it.")
    }

    // --- playlists ---

    /** On the page to pick playlists. False if the song was in it already: tapping it then would take the song out. */
    private fun save(song: Song, playlist: String): Boolean {
        until(5000) { w -> playlistRows(w).ifEmpty { null } } ?: throw PhoneError("the list of playlists did not open.")
        var rows = emptyList<PlaylistRow>()
        val row = until(1500) { w -> // they come in a few at a time
            rows = playlistRows(w)
            pick(rows, playlist)
        } ?: run {
            phone.window()?.text("Find playlist")?.let(phone::tap)
            until(3000) { w -> w.all().find { it.editable && it.focused && it.visible } } ?: throw noPlaylist(playlist, rows)
            phone.type(playlist)
            until(4000) { w -> pick(playlistRows(w), playlist) } ?: throw noPlaylist(playlist, rows)
        }
        if (ticked(row, settled = true)) {
            phone.window()?.text("Cancel")?.let(phone::tap)
            return false
        }
        val same = phone.window()?.let { pick(playlistRows(it), playlist) }
        if (same?.root?.box != row.root.box) throw PhoneError("the list of playlists moved, so nothing was saved. Try again.")
        phone.tap(row.root)
        phone.pause(500)
        if (!ticked(row, settled = false) && !ticked(row, settled = true)) {
            throw PhoneError("Spotify did not tick the playlist '${row.name}', so nothing was saved.")
        }
        phone.tap(phone.window()?.text("Done") ?: throw PhoneError("there was no Done button, so nothing was saved."))
        until(4000) { w -> w.takeIf { playlistRows(it).isEmpty() } }
            ?: throw PhoneError("Spotify did not close the list of playlists, so $song may not have been saved. Check the playlist.")
        return true
    }

    /** The tick is only a picture. With [settled] it must stay the same for a moment, because it is filled in late. */
    private fun ticked(row: PlaylistRow, settled: Boolean): Boolean {
        var last = phone.green(row.tick) > TICK
        if (!settled) return last
        repeat(5) {
            phone.pause(400)
            val now = phone.green(row.tick) > TICK
            if (now == last) return now
            last = now
        }
        throw PhoneError("it was not clear whether '${row.name}' has it already, so nothing was saved.")
    }

    private fun noPlaylist(name: String, rows: List<PlaylistRow>) =
        PhoneError("there is no playlist called '$name'. The first ones: ${rows.joinToString(", ") { it.name }}")

    private fun <T : Any> until(ms: Long, find: (Node) -> T?): T? {
        val end = phone.now() + ms
        while (true) {
            phone.window()?.let(find)?.let { return it }
            if (phone.now() >= end) return null
            phone.pause(200)
        }
    }
}

private val ADDED_TO_QUEUE = Regex("Added to (your )?queue", RegexOption.IGNORE_CASE)

// --- reading its screens ---

class SongRow(val song: Song, val root: Node, val menu: Node)
class PlaylistRow(val name: String, val root: Node, val tick: Box)

private fun Node.id(name: String) = resId.endsWith("id/$name")
private fun Node.child(name: String) = all().find { it.id(name) && it.visible }
private fun Node.text(pattern: Regex) = all().find { it.visible && pattern.matches(it.text.trim()) }
private fun Node.text(label: String) = all().find { it.visible && it.text.trim().equals(label, ignoreCase = true) }

/** The button or chip with this label, which is on a child of what can be tapped. */
private fun Node.text(label: String, clickableOnly: Boolean): Node? =
    all().filter { it.visible && (it.clickable || !clickableOnly) && it.text(label) != null }.minByOrNull { it.box.area }

/** The songs among the search results, without those under the player at the bottom. */
fun songRows(window: Node): List<SongRow> {
    val bottom = window.all().filter { it.visible && (it.id("now_playing_view_container") || it.id("navigation_bar")) }
        .minOfOrNull { it.box.top } ?: Int.MAX_VALUE
    return window.all().filter { it.visible && it.id("row_root") && it.box.centerY < bottom }.mapNotNull { row ->
        val title = row.child("title")?.text ?: return@mapNotNull null
        // "Song • Queen", or only "Queen" when just songs are shown. Others say "Music video • Queen" and so on.
        val artist = row.child("subtitle")?.text?.trim()?.removePrefix("Song • ")
        if (artist.isNullOrEmpty() || "•" in artist) return@mapNotNull null
        val menu = row.child("context_menu_button")?.takeIf { it.box.centerY < bottom } ?: return@mapNotNull null
        SongRow(Song(title.trim(), artist), row, menu)
    }.toList()
}

/** The playlists that can be tapped on the page to add a song to one. */
fun playlistRows(window: Node): List<PlaylistRow> {
    val done = window.text("Done", clickableOnly = true) ?: return emptyList()
    return window.all().filter { row ->
        row.visible && row.clickable && row.box.centerY < done.box.top && row.children.any { it.text == "Artwork" }
    }.mapNotNull { row ->
        // Next to the name there can be "Default" or "342 songs", in smaller letters.
        val name = row.all().filter { it.visible && it.text.isNotBlank() && it.text != "Artwork" }.maxByOrNull { it.box.height }
        if (name == null || name.text == "New playlist") return@mapNotNull null
        val b = row.box
        PlaylistRow(name.text.trim(), row, Box(b.right - b.height * 3 / 4, b.top + b.height / 8, b.right, b.bottom - b.height / 8))
    }.toList()
}

fun pick(rows: List<PlaylistRow>, name: String): PlaylistRow? {
    val hits = rows.filter { it.name.equals(name.trim(), ignoreCase = true) }.ifEmpty { rows.filter { plain(it.name) == plain(name) } }
    if (hits.size > 1) throw PhoneError("there are several playlists called '$name'.")
    return hits.firstOrNull()
}

/** Does the player, so not the search results, show this title and a Pause button? */
fun isPlaying(window: Node, title: String): Boolean {
    fun Node.outside(): Sequence<Node> = if (id("search_content_recyclerview")) emptySequence() else sequence {
        yield(this@outside)
        for (c in children) yieldAll(c.outside())
    }
    val shown = window.outside().filter { it.visible && !it.editable }.map { it.text.trim() }.toSet()
    return "Pause" in shown && shown.any { plain(it) == plain(title) }
}

// --- which song is meant ---

/** For comparing: lower case, without accents and punctuation. */
fun plain(s: String): String {
    val simple = Normalizer.normalize(s, Normalizer.Form.NFD).replace(Regex("\\p{M}+"), "").lowercase()
        .replace("&", " and ").replace(Regex("['’‘`]"), "").replace(Regex("[^\\p{L}\\p{N}]+"), " ").trim()
    return simple.ifEmpty { s.trim().lowercase() } // a name of only symbols
}

private fun words(s: String) = plain(s).split(" ").toSet()

private val JOINING = setOf("the", "and", "n", "feat", "ft", "featuring", "with")
private val VARIANTS = setOf("live", "karaoke", "instrumental", "acoustic", "remix", "mix", "cover", "demo", "sped", "slowed", "tribute")

/** "Heroes - 2017 Remaster" and "Heroes (feat. X)" without what follows the name. */
private fun core(title: String) = plain(title.replace(Regex("\\s[-–—]\\s.*$|\\s[(\\[].*$"), ""))

/** The first of the closest songs, or null if none is really the one that was asked for. */
fun bestMatch(rows: List<SongRow>, song: Song): SongRow? =
    rows.mapNotNull { r -> closeness(r.song, song)?.let { r to it } }.minByOrNull { it.second }?.first

/**
 * Is [asked] one or more of the artists in [credited], such as "Queen, David Bowie"? By whole names, because the song
 * by Journey is not the one by "A Foreigners Journey".
 */
fun isBy(credited: String, asked: String): Boolean {
    fun name(s: String) = words(s).let { all -> (all - JOINING).ifEmpty { all } }
    val wanted = name(asked)
    val names = credited.split(", ")
    return names.map(::name).filter(wanted::containsAll).flatten().toSet() == wanted ||
        names.any { plain(it).replace(" ", "") == plain(asked).replace(" ", "") } // "ACDC"
}

/** 0 is the best; null is another song. */
private fun closeness(found: Song, asked: Song): Int? {
    if (asked.artist.isNotBlank() && !isBy(found.artist, asked.artist)) return null
    val a = plain(asked.title)
    val f = plain(found.title)
    if (a == f) return 0
    val variants = VARIANTS intersect words(asked.title)
    if (!words(found.title).containsAll(variants)) return null // asked for the live one
    val base = when {
        core(found.title) == a || core(found.title) == core(asked.title) -> 1
        nearly(core(found.title), a) -> 2 // "Believing" and "Believin'"
        else -> return null
    }
    return if ((VARIANTS intersect words(found.title)) == variants) base else base + 2
}

private fun nearly(a: String, b: String): Boolean {
    fun digits(s: String) = s.filter { it.isDigit() }
    return digits(a) == digits(b) && distance(a, b) <= min(a.length, b.length) / 8
}

/** Letters to add, drop or change to get from [a] to [b]. */
private fun distance(a: String, b: String): Int {
    var row = IntArray(b.length + 1) { it }
    for (i in 1..a.length) {
        val next = IntArray(b.length + 1)
        next[0] = i
        for (j in 1..b.length) next[j] = minOf(row[j] + 1, next[j - 1] + 1, row[j - 1] + if (a[i - 1] == b[j - 1]) 0 else 1)
        row = next
    }
    return row[b.length]
}
