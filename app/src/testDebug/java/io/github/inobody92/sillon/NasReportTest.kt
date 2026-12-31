package io.github.inobody92.sillon

import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.IOException

class NasReportTest {
    private val asked = mutableListOf<Map<String, String>>()

    private fun report(vararg answers: String) = NasReport { _, params ->
        asked += params
        RawResponse(200, "text/plain", 10, JSONObject(answers[asked.size - 1]), 5)
    }

    @Test fun `reads a folder to its end, by the names of the files`() = runBlocking {
        val answer = report(
            """{"success":true,"data":{"total":2,"items":[{"id":"dir_2","type":"folder","title":"B","path":"/music/A/B"}]}}""",
            """{"success":true,"data":{"total":2,"items":[{"id":"music_1","type":"file","title":"Tag","path":"/music/A/01 x.mp3"}]}}""",
        ).inside(Told(Told.Kind.FOLDER, "A", JSONObject("""{"id":"dir_1","path":"/music/A"}""")))
        assertEquals(listOf("B", "01 x.mp3"), answer.items.map { it.name })
        assertEquals(listOf(Told.Kind.FOLDER, Told.Kind.SONG), answer.items.map { it.kind })
        assertEquals(listOf("0" to "dir_1", "1" to "dir_1"), asked.map { it["offset"] to it["id"] })
        assertEquals("getfoldercover", answer.items[0].cover!!["method"])
        assertEquals(10L, answer.milliseconds)
    }

    @Test fun `the top has no id, and a playlist no cover`() = runBlocking {
        report("""{"success":true,"data":{"total":0,"items":[]}}""").inside(Told(Told.Kind.FOLDER, "Folders"))
        assertNull(asked[0]["id"])
        assertNull(Told(Told.Kind.PLAYLIST, "x").cover)
    }

    @Test fun `reads the songs of a playlist`() = runBlocking {
        val answer = report("""{"success":true,"data":{"playlists":[{"additional":{"songs_total":1,"songs":[{"id":"music_1","title":"T","path":"/music/x.mp3"}]}}]}}""")
            .inside(Told(Told.Kind.PLAYLIST, "p", JSONObject("""{"id":"playlist_shared_normal/3","library":"shared"}""")))
        assertEquals("x.mp3", answer.items.single().name)
        assertEquals("shared", asked[0]["library"])
    }

    @Test fun `an error is told, not hidden`() {
        assertThrows(IOException::class.java) { runBlocking { report("""{"success":false,"error":{"code":105}}""").inside(Told(Told.Kind.ALBUMS, "")) } }
    }

    @Test fun `compares names, twice the same included`() =
        assertEquals(listOf("a", "c") to listOf("d"), NasReport.differences(listOf("a", "a", "b", "c"), listOf("b", "a", "d")))

    @Test fun `the last call of each kind for a folder and what is in it`() {
        PlayerCalls.clear()
        PlayerCalls.add("p", "D/x", "list", "3")
        PlayerCalls.add("p", "D/x/folder.jpg", "type", "not found")
        PlayerCalls.add("p", "D/x/folder.jpg", "type", "image/jpeg")
        PlayerCalls.add("p", "D/xy", "list", "9")
        PlayerCalls.add("p", "D/x/y/z.mp3", "open", "ok")
        assertEquals(listOf("image/jpeg", "3"), PlayerCalls.about("D/x").map { it.answer })
    }
}
