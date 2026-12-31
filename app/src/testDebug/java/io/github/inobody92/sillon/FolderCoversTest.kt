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

    private fun image(n: Int) = CoverReply(200, "image/jpeg", byteArrayOf(-1, -40, -1, n.toByte()))
    private val none = CoverReply(200, "text/plain", """{"error":{"code":500},"success":false}""".toByteArray())
    private val songs = List(5) { NasItem("music_$it", "$it.mp3", "audio/mpeg") }
    private val answers = HashMap<String, CoverReply>()
    private val asked = mutableListOf<String>()
    private val logs = mutableListOf<String>()

    private fun covers() = FolderCovers({ temp.root }, { logs += it }) { _, id, _ -> asked += id; answers[id] ?: none }
    private fun FolderCovers.look() = of("D/x", { songs }, { "dir_1" })

    @Test fun `the cover that all the songs share, kept after a restart`() {
        for (n in 0..4) answers["music_$n"] = image(7)
        assertArrayEquals(image(7).bytes, covers().look()!!.file.readBytes())
        asked.clear()
        assertEquals("image/jpeg", covers().look()!!.mime)
        assertTrue(asked.isEmpty())
    }

    @Test fun `not the cover of one song for all, nor the image DSM gives for want of one`() {
        for (n in 0..4) answers["music_$n"] = image(n)
        assertNull(covers().look())
        for (n in 0..4) answers["music_$n"] = image(9)
        answers["music_999999999"] = image(9)
        val covers = covers()
        assertNull(covers.look())
        asked.clear()
        assertNull(covers.look())
        assertTrue(asked.isEmpty())
    }

    @Test fun `the one of the folder, when DSM has it`() {
        answers["dir_1"] = image(3)
        assertArrayEquals(image(3).bytes, covers().look()!!.file.readBytes())
        assertTrue(logs.any { "folder: 200 image/jpeg 4 bytes" in it })
    }

    @Test fun `asks again after a failure`() {
        var cut = true
        val covers = FolderCovers({ temp.root }, {}) { _, _, _ -> if (cut) throw IOException() else image(1).takeIf { asked.size > 0 } ?: none.also { asked += "" } }
        assertThrows(IOException::class.java) { covers.look() }
        cut = false
        assertTrue(covers.look() != null)
    }

    @Test fun `knows an embedded cover`() {
        fun tag(text: String) = byteArrayOf(0x49, 0x44, 0x33, 3, 0, 0, 0, 0, 0, 100) + text.toByteArray().copyOf(200)
        assertEquals("has a cover", FolderCovers.embeddedIn(tag("TIT2 x APIC")))
        assertEquals("has no cover", FolderCovers.embeddedIn(tag("TIT2 x")))
        assertEquals("has no ID3 tag at its start", FolderCovers.embeddedIn(ByteArray(300)))
    }
}
