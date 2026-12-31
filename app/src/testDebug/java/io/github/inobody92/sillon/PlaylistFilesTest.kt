package io.github.inobody92.sillon

import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class PlaylistFilesTest {
    // Not all in UTF-8: nothing may be rewritten on the way.
    private val file = "#EXTM3U\r\nMusic\\d\u00e9j\u00e0 vu {1}.mp3\r\n".toByteArray(Charsets.ISO_8859_1)
    private val error = MockResponse().setBody("""{"error":{"code":119},"success":false}""")
    private fun good() = MockResponse().setBody(Buffer().write(file))

    private fun read(vararg replies: MockResponse): Pair<ByteArray, List<Boolean>> = MockWebServer().use { server ->
        replies.forEach(server::enqueue)
        val asked = mutableListOf<Boolean>()
        PlaylistFiles.read(OkHttpClient()) { asked += it; server.url("/file").toString() } to asked
    }

    @Test fun `gives the bytes of the file, untouched`() {
        assertArrayEquals(file, read(good()).first)
        assertEquals(0, read(MockResponse()).first.size)
    }

    @Test fun `asks once more with a new address`() {
        for (failure in listOf(error, MockResponse().setResponseCode(404))) {
            val (bytes, asked) = read(failure, good())
            assertArrayEquals(file, bytes)
            assertEquals(listOf(false, true), asked)
        }
    }

    @Test fun `an error of DSM is never given as a playlist`() {
        assertThrows(IOException::class.java) { read(error, error) }
    }

    @Test fun `knows its kinds of files`() {
        assertEquals("audio/x-scpls", PlaylistFiles.mimeOf("A.PLS"))
        assertTrue(listOf("a.m3u", "a.m3u8", "a.pls").all { PlaylistFiles.isOne(NasItem("", it, PlaylistFiles.mimeOf(it))) })
        assertTrue(!PlaylistFiles.isOne(NasItem("", "a.mp3", "audio/mpeg")))
    }
}
