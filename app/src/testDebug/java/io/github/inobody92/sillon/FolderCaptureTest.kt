package io.github.inobody92.sillon

import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FolderCaptureTest {
    /** path -> (title, album) */
    private val files = (1..6).associate { "/music/Rock/Zorglub/Best Of/0$it - Chanson$it.mp3" to ("Chanson$it" to "Zalbum") } + mapOf(
        "/music/Compil/Melange/aaa.mp3" to ("aaa" to "Alb1"),
        "/music/Compil/Melange/bbb.flac" to ("Vrai titre" to "Alb2"),
        "/music/Compil/perdue.mp3" to ("Perdue" to "Alb3"),
        "/homes/zeuser/music/Perso/p1.mp3" to ("p1" to ""),
    )
    private val dirs = files.keys.flatMap { f -> generateSequence(f.substringBeforeLast('/')) { it.substringBeforeLast('/') }.takeWhile { it.isNotEmpty() } }
        .distinct().filter { it !in setOf("/music", "/homes", "/homes/zeuser", "/homes/zeuser/music") }.sorted()

    private fun song(path: String) = JSONObject().put("id", "music_${files.keys.indexOf(path) + 1}").put("path", path).put("type", "file")
        .put("title", files.getValue(path).first)
        .put("additional", JSONObject().put("song_tag", JSONObject().put("album", files.getValue(path).second).put("artist", "Zartiste").put("secret_new_key", "Zinconnu")).put("song_audio", JSONObject().put("codec", "mp3").put("duration", 12)))

    private fun dir(path: String) = JSONObject().put("id", "dir_${dirs.indexOf(path) + 1}").put("path", path).put("type", "folder").put("title", path.substringAfterLast('/'))

    private fun answer(cgi: String, params: Map<String, String>): RawResponse {
        val offset = params["offset"]?.toInt() ?: 0
        val limit = params["limit"]?.toInt() ?: 0
        val data = JSONObject()
        when {
            cgi == "cover" -> return RawResponse(200, "image/jpeg", 99, null, 1)
            params["method"] == "getinfo" -> data.put("folder", JSONObject().put("title", "Zorglub"))
            cgi == "song" -> data.put("total", files.size).put("songs", JSONArray(files.keys.drop(offset).take(limit).map(::song)))
            else -> {
                val id = params["id"]
                val path = dirs.getOrNull((id?.removePrefix("dir_")?.toInt() ?: 0) - 1)
                if (id != null && path == null) return RawResponse(200, "text/plain", 9, JSONObject("""{"success":false,"error":{"code":500}}"""), 1)
                val folders = dirs.filter { if (path == null) it.substringBeforeLast('/') !in dirs else it.substringBeforeLast('/') == path }.map(::dir)
                val all = folders + files.keys.filter { it.substringBeforeLast('/') == path }.map(::song)
                data.put("folder_total", folders.size).put("total", all.size).put("offset", offset).put("id", id ?: "").put("items", JSONArray(all.drop(offset).take(limit)))
            }
        }
        return RawResponse(200, "text/plain", 9, JSONObject().put("success", true).put("data", data), 1)
    }

    @Test fun `captures every kind of folder and no name`() = runTest {
        val result = FolderCapture(::answer).run()
        val fixtures = result.getJSONObject("fixtures")
        val labels = listOf(
            "root", "plain", "various", "mixed", "mixed_boundary", "page_2", "past_end", "getinfo", "unknown_id",
        ).map { "as_folder_$it" } + "as_cover_folder"
        assertEquals(labels.toSet(), fixtures.keys().asSequence().toSet())
        val text = result.toString().lowercase()
        for (name in listOf("zorglub", "chanson", "zalbum", "melange", "compil", "aaa", "bbb", "vrai", "alb", "perdue", "zeuser", "perso", "zartiste", "zinconnu", "rock", "p1", "best")) {
            // "alb" is also in the key `album` and its placeholder.
            val left = text.replace("album", "")
            assertFalse(name, name in left)
        }
        val folders = result.getJSONObject("folders_profile").getJSONObject("folders")
        for (kind in listOf("plain", "various", "mixed")) assertTrue(kind, folders.getJSONObject(kind).getBoolean("songs_match_song_listing"))

        val items = fixtures.getJSONObject("as_folder_various").getJSONObject("response").getJSONObject("body").getJSONObject("data").getJSONArray("items")
        val first = items.getJSONObject(0)
        assertTrue(first.getString("path"), Regex("/music/REDACTED-LIB_DIR-\\d+/REDACTED-LIB_DIR-\\d+/REDACTED-LIB_FILE-\\d+\\.mp3").matches(first.getString("path")))
        // A title that is only the file's name.
        assertEquals(first.getString("path").substringAfterLast('/').removeSuffix(".mp3"), first.getString("title"))
        assertTrue(items.getJSONObject(1).getString("title").startsWith("REDACTED-LIB_TITLE"))
    }
}
