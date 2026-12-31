package com.mobilecomputeruse.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

private const val ID = "com.spotify.music:id/"
private val FULL = Box(0, 0, 1080, 2400)

private fun node(box: Box, text: String = "", id: String = "", clickable: Boolean = false, editable: Boolean = false, children: List<Node> = emptyList()) =
    Node(box, text = text, resId = if (id.isEmpty()) "" else ID + id, pkg = SPOTIFY, clickable = clickable, editable = editable, focused = editable, children = children)

private fun result(title: String, subtitle: String, top: Int) = node(Box(0, top, 1080, top + 168), id = "row_root", clickable = true, children = listOf(
    node(Box(200, top + 30, 828, top + 88), title, "title"), node(Box(200, top + 93, 828, top + 139), subtitle, "subtitle"),
    node(Box(828, top + 21, 954, top + 147), "More options for song $title", "context_menu_button", clickable = true),
))

private fun button(label: String, box: Box) = node(box, clickable = true, children = listOf(node(box, label)))

/** Spotify's screens as they were seen on the phone, working on lists instead of music. */
private class FakeSpotify(val results: List<Pair<String, String>>) : Hands {
    val queue = mutableListOf<String>()
    val playlists = linkedMapOf("Brecon" to mutableListOf<String>(), "dylan" to mutableListOf("Lungs"), "Hidden" to mutableListOf<String>())
    var page = "home"
    var query = ""
    var chosen = "" // the song whose menu is open
    var playing = ""
    var snackbar = 0L
    var time = 0L
    var wrongMenu = false
    var slow = 0L
    val ticks = mutableSetOf<String>()
    var filter: String? = null

    override fun open(uri: String) {
        time += slow
        page = if (uri == "spotify:queue") "queue" else "search"
        query = java.net.URLDecoder.decode(uri.substringAfterLast('/'), "UTF-8")
    }

    private fun shown() = playlists.keys.filter { filter?.let { f -> it.equals(f, true) } ?: (it != "Hidden") }

    override fun window(): Node = node(FULL, children = when (page) {
        "search" -> listOf(node(Box(126, 136, 930, 262), query, clickable = true, editable = true)) +
            node(Box(0, 388, 1080, 2400), id = "search_content_recyclerview", children = results.mapIndexed { i, (t, s) -> result(t, s, 388 + 168 * i) }) +
            (if (time < snackbar) listOf(node(Box(40, 1900, 800, 2000), "Added to Queue")) else emptyList()) +
            node(Box(21, 2041, 1059, 2209), id = "now_playing_view_container", children = listOf(node(Box(200, 2060, 700, 2110), playing), node(Box(900, 2060, 1000, 2180), "Pause")))
        "menu" -> listOf(node(Box(200, 1000, 800, 1060), if (wrongMenu) "Other" else chosen), button("Add to playlist", Box(0, 1500, 1080, 1640)),
            button("Add to Queue", Box(0, 1640, 1080, 1780)), button("Go to Queue", Box(0, 1780, 1080, 1920)))
        "picker" -> shown().mapIndexed { i, name ->
            val top = 631 + 168 * i
            node(Box(0, top, 1080, top + 168), clickable = true, children = listOf(node(Box(32, top + 21, 158, top + 147), "Artwork"),
                node(Box(190, top, 300, top + 47), "Default"), node(Box(190, top + 50, 500, top + 108), name)))
        } + button("Done", Box(435, 2169, 646, 2295)) + button("Cancel", Box(0, 189, 190, 315)) +
            if (filter == null) button("Find playlist", Box(42, 474, 853, 600)) else node(Box(126, 474, 853, 600), filter!!, editable = true)
        else -> listOf(node(Box(42, 800, 300, 860), "Queue"))
    })

    override fun tap(n: Node) {
        time += 100
        val label = n.all().map { it.text }.filter { it.isNotEmpty() }.toList()
        when {
            page == "search" && n.resId == ID + "row_root" -> playing = label[0]
            page == "search" -> { chosen = label[0].removePrefix("More options for song "); page = "menu" }
            "Add to Queue" in label -> { queue += chosen; snackbar = time + 3000; page = "search" }
            "Add to playlist" in label -> { page = "picker"; filter = null; ticks.clear(); ticks += playlists.filter { chosen in it.value }.keys }
            "Cancel" in label -> page = "search"
            "Find playlist" in label -> filter = ""
            "Done" in label -> { playlists.forEach { (name, songs) -> songs.remove(chosen); if (name in ticks) songs += chosen }; page = "search" }
            page == "picker" -> label.last().let { if (!ticks.remove(it)) ticks += it }
            else -> error("Tapped $label on $page")
        }
    }

    override fun back() { page = "search" }
    override fun type(text: String) { filter = text }
    override fun green(box: Box) = if (shown()[(box.top - 631) / 168] in ticks) 0.13 else 0.0
    override fun pause(ms: Long) { time += ms }
    override fun now() = time
}

class SpotifyTest {
    private val phone = FakeSpotify(listOf(
        "Queen" to "Artist", "Lungs" to "Song • Townes Van Zandt", "Lungs" to "Album • Florence + The Machine",
        "Don't Stop Believin' - 2022 Remaster" to "Song • Journey", "Lungs - Live" to "Song • Townes Van Zandt", "Highway to Hell" to "Song • AC/DC",
    ))
    private val spotify = Spotify(phone)
    private val lungs = Song("Lungs", "Townes Van Zandt")

    @Test fun plays() {
        assertEquals("Playing 'Lungs' by Townes Van Zandt", spotify.play(lungs))
        assertEquals("Lungs", phone.playing)
    }

    @Test fun queuesInOrder() {
        val songs = listOf(Song("Highway to Hell", "AC/DC"), lungs, Song("Don’t stop believing", "journey"))
        val done = spotify.queue(songs)
        assertEquals(listOf("Highway to Hell", "Lungs", "Don't Stop Believin' - 2022 Remaster"), phone.queue)
        assertTrue(done, done.startsWith("Added to the queue: 'Highway to Hell' by AC/DC, 'Lungs' by") && "Not added" !in done)
        assertEquals("queue", phone.page)
    }

    @Test fun onlyShowsTheQueue() {
        assertEquals("Opened the queue", spotify.queue(emptyList()))
        assertTrue(phone.page == "queue" && phone.queue.isEmpty())
    }

    @Test fun tellsWhichSongsFailed() {
        val done = spotify.queue(listOf(Song("Nope", "Nobody"), lungs))
        assertEquals(listOf("Lungs"), phone.queue)
        assertTrue(done, "Not added:\n- 'Nope' by Nobody: it is not among" in done && "'Highway to Hell' by AC/DC" in done)
        assertThrows(PhoneError::class.java) { spotify.queue(listOf(Song("Nope"))) }
        assertThrows(PhoneError::class.java) { spotify.play(Song("Lungs", "Florence")) } // that is an album
    }

    @Test fun stopsBeforeTheMacGivesUp() {
        phone.slow = 30_000
        val done = spotify.queue(listOf(lungs, lungs, lungs))
        assertEquals(2, phone.queue.size)
        assertTrue(done, "no time left" in done)
    }

    @Test fun wrongMenuIsNotUsed() {
        phone.wrongMenu = true
        assertThrows(PhoneError::class.java) { spotify.queue(listOf(lungs)) }
        assertTrue(phone.queue.isEmpty())
    }

    @Test fun playlists() {
        assertEquals("In the playlist 'brecon': 'Lungs' by Townes Van Zandt", spotify.addToPlaylist(listOf(lungs), "brecon"))
        assertEquals(listOf("Lungs"), phone.playlists["Brecon"])
        // Tapping one that has it already would take the song out.
        assertTrue("was already in it" in spotify.addToPlaylist(listOf(lungs), "dylan"))
        assertEquals(listOf("Lungs"), phone.playlists["dylan"])
        spotify.addToPlaylist(listOf(lungs), "Hidden") // only found by searching
        assertEquals(listOf("Lungs"), phone.playlists["Hidden"])
        val e = assertThrows(PhoneError::class.java) { spotify.addToPlaylist(listOf(lungs), "Nope") }
        assertTrue(e.message!!, "Brecon, dylan" in e.message!!)
        assertEquals("search", phone.page)
    }

    @Test fun rowsUnderThePlayerAreLeftOut() {
        val many = FakeSpotify(List(12) { "Song $it" to "Song • X" }).apply { open("https://x/search/a") }
        assertEquals(10, songRows(many.window()).size)
    }

    @Test fun closestSong() {
        fun best(asked: Song, vararg found: Song) =
            bestMatch(found.map { SongRow(it, node(FULL), node(FULL)) }, asked)?.song
        val studio = Song("Heroes - 2017 Remaster", "David Bowie")
        val live = Song("Heroes - Live", "David Bowie")
        assertEquals(studio, best(Song("\"Heroes\"", "david bowie"), live, studio))
        assertEquals(live, best(Song("Heroes (Live)", "David Bowie"), studio, live))
        assertNull(best(Song("Heroes (Live)", "David Bowie"), studio))
        assertNull(best(Song("Heroes", "Peter Gabriel"), studio))
        assertNull(best(Song("Symphony No 5"), Song("Symphony No 6", "Beethoven")))
        assertNull(best(Song("Money", "Pink Floyd"), Song("Money for Nothing", "Pink Floyd")))
        assertEquals("Under Pressure", best(Song("Under Pressure", "Queen & David Bowie"), Song("Under Pressure", "Queen, David Bowie"))?.title)
        assertEquals("Déjà Vu", best(Song("deja vu", "Beyonce"), Song("Déjà Vu", "Beyoncé, JAY-Z"))?.title)
        assertEquals("東京", best(Song("東京", "The The"), Song("東京", "The The"))?.title)
    }

    @Test fun wholeArtists() {
        for ((credited, asked) in listOf("Journey" to "journey", "Queen, David Bowie" to "Queen", "Queen, David Bowie" to "David Bowie & Queen",
            "Earth, Wind & Fire" to "Earth Wind and Fire", "The Beatles" to "Beatles", "AC/DC" to "ACDC", "Guns N' Roses" to "Guns and Roses",
            "The The" to "The The")) assertTrue("$credited, $asked", isBy(credited, asked))
        for ((credited, asked) in listOf("A Foreigners Journey" to "Journey", "Queen" to "Queen Latifah", "Queen" to "Queen & David Bowie",
            "The Beatles Tribute" to "The Beatles")) assertFalse("$credited, $asked", isBy(credited, asked))
        assertEquals("Journey", bestMatch(listOf(
            SongRow(Song("Don't Stop Believing", "A Foreigners Journey"), node(FULL), node(FULL)),
            SongRow(Song("Don't Stop Believin'", "Journey"), node(FULL), node(FULL)),
        ), Song("Dont Stop Believing", "Journey"))?.song?.artist)
    }

    @Test fun songsFilter() {
        val rows = FakeSpotify(listOf("Nevermore" to "Queen", "Killer Queen" to "Music video • Queen", "Queen" to "Album • Queen"))
        assertEquals(listOf(Song("Nevermore", "Queen")), songRows(rows.apply { open("https://x/search/a") }.window()).map { it.song })
    }

    @Test fun playerNotResults() {
        phone.open("https://x/search/lungs")
        assertFalse(isPlaying(phone.window(), "Lungs"))
        phone.playing = "Lungs"
        assertTrue(isPlaying(phone.window(), "Lungs"))
    }
}
