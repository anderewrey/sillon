package io.github.inobody92.sillon

import okhttp3.OkHttpClient
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread
import kotlin.random.Random

class ScanSyncTest {
    @get:Rule val temp = TemporaryFolder()

    // A tag of 300 KB, and 4 MB in all.
    private val file = Random(1).nextBytes(4_000_000).also {
        byteArrayOf(0x49, 0x44, 0x33, 4, 0, 0, 0, 18, 39, 86).copyInto(it)
    }
    private val songs = List(12) { NasItem("music_$it", "$it.mp3", "audio/mpeg", size = 4_000_000, tags = mapOf("title" to "Song $it")) }
    private val asked = CopyOnWriteArrayList<String>()
    @Volatile private var time = 1_000_000_000_000L
    @Volatile private var busy = false
    @Volatile private var cut = false
    private lateinit var store: ScanStore

    @Before fun open() {
        store = ScanStore(temp.root.resolve("scan"), keepMs = 1000) { time }
    }

    private fun sync(limit: Long = 1_000_000_000) = ScanSync(store, { limit }, { busy }, threads = 2, pauseMs = 5) { song, from, to ->
        if (cut) throw IOException()
        asked += song
        Block(file.copyOfRange(from.toInt(), minOf(to + 1, file.size.toLong()).toInt()), file.size.toLong())
    }

    private fun reader(song: NasItem) = RangeReader(OkHttpClient(), kept = store.open(song), attempts = 1, url = { throw IOException("nothing is left to download") })

    @Test fun `what a scan reads is then on the phone`() {
        assertEquals(ScanSync.End.DONE, sync().run(songs))
        val tag = ScanAhead.tagSize(file)
        reader(songs[3]).use { reader ->
            assertEquals(4_000_000, reader.size)
            val reads = listOf(0L to 131072, 120_000L to 131072, tag to 20_000) + (1..4).map { (tag + (file.size - tag) * it / 5) / 4096 * 4096 to 36 * 1024 }
            for ((at, count) in reads) {
                val data = ByteArray(count)
                assertEquals(count, reader.read(at, count, data))
                assertArrayEquals(file.copyOfRange(at.toInt(), at.toInt() + count), data)
            }
            assertTrue(reader.runs().size >= 4)
            assertThrows(IOException::class.java) { reader.read(3_990_000, 10_000, ByteArray(10_000)) }
        }
    }

    @Test fun `goes on where it was, even after a restart`() {
        sync().run(songs.take(5))
        asked.clear()
        open()
        assertTrue(store.used > 0)
        sync().run(songs)
        assertEquals(songs.drop(5).map { it.key }.toSet(), asked.toSet())
    }

    @Test fun `a changed song is prepared again, and one that is gone leaves`() {
        sync().run(songs)
        val changed = songs[0].copy(tags = mapOf("title" to "Another"))
        assertTrue(store.wants(changed))
        store.clean(listOf(changed, songs[1]))
        assertFalse(store.wants(songs[1]))
        assertTrue(store.wants(songs[2]) && store.wants(songs[0]))
        assertEquals(1, temp.root.resolve("scan").list()!!.size)
    }

    @Test fun `songs already scanned make room, and are not prepared again`() {
        sync().run(songs.take(6))
        val used = store.used
        val limit = used + 3 * 1024 * 1024 - 1
        assertEquals(ScanSync.End.FULL, sync(limit).run(songs))
        assertEquals(used, store.used)
        songs.take(6).forEach(store::scanned)
        asked.clear()
        assertEquals(ScanSync.End.DONE, sync(used + 6 * 1024 * 1024).run(songs))
        assertFalse(songs[0].key in asked)
        open()
        assertTrue(songs.none(store::wants))
        time += 2000
        songs.forEach(store::scanned)
        time += 2000
        store.clean(songs)
        assertEquals(0, store.used)
        assertTrue(songs.none(store::wants) && songs.all(store::wasScanned))
        store.forgetScans()
        assertTrue(songs.all(store::wants))
    }

    @Test fun `waits while a player reads, and stops when asked`() {
        busy = true
        val sync = sync()
        var end: ScanSync.End? = null
        val runs = thread { end = sync.run(songs) }
        val until = System.nanoTime() + 5_000_000_000
        while (!sync.waiting && System.nanoTime() < until) Thread.sleep(5)
        assertTrue(sync.waiting && asked.isEmpty())
        sync.stop()
        runs.join(5000)
        assertEquals(ScanSync.End.STOPPED, end)
        assertTrue(asked.isEmpty())
        busy = false
        assertEquals(ScanSync.End.DONE, sync().run(songs))
    }

    @Test fun `gives up when nothing answers`() {
        cut = true
        assertEquals(ScanSync.End.FAILED, sync().run(songs))
        assertNull(store.open(songs[0]))
    }

    @Test fun `does not mix a song with the one that replaced it`() {
        sync().run(songs.take(1))
        val server = okhttp3.mockwebserver.MockWebServer()
        server.enqueue(okhttp3.mockwebserver.MockResponse().setResponseCode(206).setHeader("Content-Range", "bytes 3932160-4063231/5000000").setBody("x".repeat(131072)))
        RangeReader(OkHttpClient(), kept = store.open(songs[0]), attempts = 1, url = { server.url("/").toString() }).use {
            assertThrows(ChangedException::class.java) { it.read(3_950_000, 1000, ByteArray(1000)) }
        }
        server.shutdown()
    }

    @Test fun `parts never lie over each other, and those that touch are one`() {
        fun start(total: Long) = Block(ByteArray(minOf(total, 131072).toInt()), total)
        for (total in listOf(1L, 100_000, 131_073, 200_000, 700_000, 9_000_000)) {
            var at = minOf(total, 131072)
            for (range in ScanSync.rest(start(total), 44 * 1024)) {
                assertTrue(range.first >= at && range.last < total && !range.isEmpty())
                at = range.last + 1
            }
        }
        val joined = ScanSync.join(listOf(Piece(0, byteArrayOf(1, 2)), Piece(2, byteArrayOf(3)), Piece(9, byteArrayOf(4))))
        assertEquals(listOf(0L to 3, 9L to 1), joined.map { it.at to it.bytes.size })
    }
}
