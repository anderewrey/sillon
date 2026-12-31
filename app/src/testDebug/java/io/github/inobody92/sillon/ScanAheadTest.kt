package io.github.inobody92.sillon

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

class ScanAheadTest {
    private val songs = List(20) { NasItem("music_$it", "$it.mp3", "audio/mpeg", id = "D/$it.mp3") }
    private val cache = BlockCache(100_000_000, 600_000) { time }
    private val fetched = CopyOnWriteArrayList<Pair<String, Long>>()
    private val logs = CopyOnWriteArrayList<String>()
    @Volatile private var time = 10_000L
    private var wifi = true

    private val scan = ScanAhead(
        cache, { if (it == "D") listOf(NasItem("dir_1", "x", "dir", folder = true, id = "D/x")) + songs else null }, { wifi },
        fetch = { song, index -> fetched += song to index; Block(ByteArray(100), 6983680) },
        log = { logs += it }, now = { time }, blockSize = 131072, idleMs = 300, playingMs = 3000,
    )

    private fun open(vararg places: Int, close: Boolean = true, read: Int = 5) = places.map { scan.opened(songs[it]).also { o -> if (close) o.close(100, read) } }
    private fun prepared() = Thread.sleep(150).let { fetched.map { it.first }.toSet() }

    @Test fun `prepares the next songs once a few were opened in a row`() {
        open(0, 1)
        assertEquals(emptySet<String>(), prepared())
        open(2, close = false)
        assertEquals((2..6).map { "music_$it" }.toSet(), prepared())
        assertEquals(setOf(0L, 10L, 21L, 31L, 32L, 42L, 53L), fetched.filter { it.first == "music_4" }.map { it.second }.toSet())
        open(3)
        assertTrue("music_7" in prepared() && "music_8" !in prepared())
        assertEquals("each block once", fetched.size, fetched.toSet().size)
    }

    @Test fun `songs opened for their covers are not a scan`() {
        open(0, 1, 2, 3, 4, read = 2)
        assertEquals(emptySet<String>(), prepared())
        assertEquals(emptyList<String>(), logs.toList())
        // A scan may follow at once.
        open(5)
        open(6)
        assertTrue("music_7" in prepared())
    }

    @Test fun `two songs at a time may swap places`() {
        open(1, 0, 3, 2)
        assertTrue(prepared().isNotEmpty())
    }

    @Test fun `prepares nothing on mobile data, for songs here and there, or one after the other slowly`() {
        wifi = false
        open(0, 1, 2, 3)
        wifi = true
        open(9, 4, 15, 7)
        for (place in 10..14) { open(place); time += 60_000 }
        assertEquals(emptySet<String>(), prepared())
    }

    @Test fun `prepares nothing while a song plays`() {
        open(10, close = false)
        time += 5000
        open(0, 1, 2, 3)
        assertEquals(emptySet<String>(), prepared())
    }

    @Test fun `tells how the scan went`() {
        open(0, 1, 2)
        time += 200
        scan.opened(songs[3]).close(0, 5)
        time += 400
        Thread.sleep(500)
        assertEquals("scan: starts", logs.first())
        assertTrue(logs.last(), logs.last().startsWith("scan: ends, 4 songs in 0.2 s"))
    }

    @Test fun `knows the places from the size of the tag`() {
        fun start(tag: Int, total: Long) = Block(ByteArray(131072).also {
            "ID3".forEachIndexed { i, c -> it[i] = c.code.toByte() }
            for (i in 0..3) it[6 + i] = ((tag - 10) shr (7 * (3 - i)) and 0x7f).toByte()
        }, total)
        // The sizes of a song of a real scan, with a cover.
        assertEquals(setOf(0L, 1L, 2L, 3L, 7L, 12L, 16L, 21L, 25L), ScanAhead.places(start(376832, 3366912), 131072))
        // Without a tag: the start only, then the same places.
        assertEquals(setOf(0L, 10L, 21L, 31L, 32L, 42L, 53L), ScanAhead.places(Block(ByteArray(131072), 6983680), 131072))
    }
}
