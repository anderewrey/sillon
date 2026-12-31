package io.github.inobody92.sillon

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException

class FolderCoversTest {
    @get:Rule val temp = TemporaryFolder()

    private val image = CoverReply(200, "image/jpeg", byteArrayOf(-1, -40, -1, 3))
    private val none = CoverReply(404, "text/html", "<html></html>".toByteArray())
    private val refused = CoverReply(200, "text/plain", """{"error":{"code":105},"success":false}""".toByteArray())
    private var answer = image
    private val asked = mutableListOf<String>()
    private var time = System.currentTimeMillis() + 60_000 // Files are never newer.

    private fun covers() = FolderCovers({ temp.root }, {}, { time }) { id -> asked += id; answer }
    private fun FolderCovers.look() = of("D/x") { "dir_1" }

    @Test fun `the cover of the folder, kept after a restart`() {
        assertArrayEquals(image.bytes, covers().look()!!.file.readBytes())
        assertEquals("image/jpeg", covers().look()!!.mime)
        assertEquals(listOf("dir_1"), asked)
    }

    @Test fun `nothing for an answer that is not an image, asked again later`() {
        for (no in listOf(none, refused)) {
            asked.clear()
            answer = no
            val covers = covers()
            repeat(3) { assertNull(covers.look()) }
            assertEquals(1, asked.size)
            assertTrue(temp.root.list()!!.isEmpty())
            time += 6 * 60_000
            covers.look()
            assertEquals(2, asked.size)
        }
        answer = image
        assertTrue(covers().look() != null)
    }

    @Test fun `nothing asked for a folder without an id`() {
        assertNull(covers().of("D/x") { null })
        assertTrue(asked.isEmpty())
    }

    @Test fun `asks again after a failure`() {
        var cut = true
        val covers = FolderCovers({ temp.root }, {}) { if (cut) throw IOException() else image }
        assertThrows(IOException::class.java) { covers.look() }
        cut = false
        assertTrue(covers.look() != null)
    }
}
