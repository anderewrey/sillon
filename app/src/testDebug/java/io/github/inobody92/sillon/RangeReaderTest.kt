package io.github.inobody92.sillon

import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlin.random.Random

class RangeReaderTest {
    private val song = Random(1).nextBytes(10_500)
    private var session = "good"
    @Volatile private var cut = false
    private val asked = CopyOnWriteArrayList<Int>()
    @Volatile private var slow = emptySet<Int>()

    private val server = MockWebServer().apply {
        dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (cut) return MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START)
                // What DSM does when the session is over.
                if (request.requestUrl!!.queryParameter("_sid") != session) {
                    return MockResponse().setHeader("Content-Type", "text/plain").setBody("""{"error":{"code":105},"success":false}""")
                }
                val (first, last) = request.getHeader("Range")!!.removePrefix("bytes=").split('-').map { it.toInt() }
                val end = minOf(last, song.size - 1)
                asked.add(first / 1000)
                return MockResponse().setResponseCode(206).setHeader("Content-Range", "bytes $first-$end/${song.size}")
                    .setBody(Buffer().write(song, first, end - first + 1))
                    .setHeadersDelay(if (first / 1000 in slow) 5 else 0, TimeUnit.SECONDS)
            }
        }
    }

    private fun reader(attempts: Int = 10, url: (Boolean) -> String) =
        RangeReader(OkHttpClient(), blockSize = 1000, ahead = 3, attempts = attempts, pauseMs = 20, url = url)

    private fun url(sid: String) = server.url("/stream?_sid=$sid").toString()

    @Test fun `reads from start to end, and anywhere`() = reader { url("good") }.use { reader ->
        assertEquals(10_500, reader.size)
        val whole = ByteArray(10_500)
        var at = 0
        while (at < whole.size) {
            val part = ByteArray(700)
            val n = reader.read(at.toLong(), 700, part)
            part.copyInto(whole, at, 0, n)
            at += n
        }
        assertArrayEquals(song, whole)
        for (from in listOf(10_400, 0, 5_999, 2_500)) {
            val data = ByteArray(2_500)
            val n = reader.read(from.toLong(), 2_500, data)
            assertEquals(minOf(2_500, song.size - from), n)
            assertArrayEquals(song.copyOfRange(from, from + n), data.copyOf(n))
        }
        assertEquals(0, reader.read(10_500, 10, ByteArray(10)))
    }

    @Test fun `downloads only what a scan of the tags reads`() = reader { url("good") }.use { reader ->
        for (at in listOf(0, 100, 900)) reader.read(at.toLong(), 100, ByteArray(100))
        reader.read(10_400, 100, ByteArray(100))
        Thread.sleep(200)
        assertEquals(listOf(0, 10), asked.toList())
        assertEquals(1_500, reader.downloaded)
        assertEquals("0, 10 of 11", reader.places)
    }

    @Test fun `downloads nothing more for a few blocks in a row, then the end`() = reader { url("good") }.use { reader ->
        for (at in 0 until 3_000 step 500) reader.read(at.toLong(), 500, ByteArray(500))
        reader.read(9_800, 700, ByteArray(700))
        Thread.sleep(200)
        assertEquals(listOf(0, 1, 2, 9, 10), asked.sorted())
        assertEquals("0-2, 9-10 of 11", reader.places)
    }

    @Test fun `reads ahead once the player reads on`() = reader { url("good") }.use { reader ->
        for (at in 0 until 5_000 step 500) reader.read(at.toLong(), 500, ByteArray(500))
        Thread.sleep(200)
        assertEquals((0..7).toList(), asked.sorted())
    }

    @Test fun `what the player waits for does not queue behind what is read ahead`() = reader { url("good") }.use { reader ->
        slow = setOf(5, 6, 7)
        for (at in 0 until 5_000 step 500) reader.read(at.toLong(), 500, ByteArray(500))
        val start = System.nanoTime()
        val data = ByteArray(100)
        assertEquals(100, reader.read(9_000, 100, data))
        assertArrayEquals(song.copyOfRange(9_000, 9_100), data)
        assert(System.nanoTime() - start < 2_000_000_000)
    }

    @Test fun `opening a song again downloads nothing again`() {
        val cache = BlockCache(100_000, 1000) { 0 }
        fun open(song: String) = RangeReader(OkHttpClient(), blockSize = 1000, ahead = 3, song = song, cache = cache) { url("good") }
        val data = ByteArray(1500)
        open("music_1").use { it.read(0, 1500, data) }
        open("music_1").use {
            assertEquals(10_500, it.size)
            assertEquals(1500, it.read(500, 1500, data))
            assertArrayEquals(song.copyOfRange(500, 2000), data)
            assertEquals(0, it.downloaded)
        }
        assertEquals(listOf(0, 1), asked.sorted())
        open("music_2").use { it.read(0, 100, data) }
        assertEquals(listOf(0, 0, 1), asked.sorted())
    }

    @Test fun `asks for a new url when the session is over`() {
        var asked = 0
        reader { failed -> if (failed) url("good").also { asked++ } else url("old") }.use { reader ->
            val data = ByteArray(100)
            assertEquals(100, reader.read(3_000, 100, data))
            assertArrayEquals(song.copyOfRange(3_000, 3_100), data)
        }
        assert(asked > 0)
    }

    @Test fun `waits for the network to come back`() = reader { url("good") }.use { reader ->
        reader.size
        cut = true
        Thread { Thread.sleep(100); cut = false }.start()
        val data = ByteArray(100)
        assertEquals(100, reader.read(9_000, 100, data))
        assertArrayEquals(song.copyOfRange(9_000, 9_100), data)
    }

    @Test fun `fails when nothing comes back, then works again`() = reader(attempts = 2) { url("good") }.use { reader ->
        reader.size
        cut = true
        assertThrows(IOException::class.java) { reader.read(9_000, 100, ByteArray(100)) }
        cut = false
        assertEquals(100, reader.read(9_000, 100, ByteArray(100)))
    }
}
