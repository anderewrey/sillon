package io.github.inobody92.sillon

import org.json.JSONArray
import org.json.JSONObject

/**
 * What dsm-client's `tools/capture/capture.py --folders` does, from the phone: how Audio Station answers about folders,
 * without any name, address or session.
 */
class FolderCapture(private val call: suspend (cgi: String, params: Map<String, String>) -> RawResponse) {
    private val redactor = Redactor()
    private val fixtures = JSONObject()

    suspend fun run(): JSONObject {
        captureFolder("as_folder_root", null)
        val songs = ArrayList<JSONObject>()
        val pages = JSONArray()
        var total: Int
        var bytes = 0L
        do {
            val response = call("song", song(songs.size, PAGE))
            pages.put(response.milliseconds / 1000.0)
            bytes += response.size
            val data = response.data()
            total = data.optInt("total")
            val page = data.optJSONArray("songs").objects()
            songs += page
        } while (page.isNotEmpty() && songs.size < total)

        val byDir = songs.filter { it.optString("path").isNotEmpty() }.groupBy { it.getString("path").substringBeforeLast('/') }
        val parents = byDir.keys.flatMapTo(HashSet()) { path -> generateSequence(path.parent()) { it.parent() } }
        val order = byDir.keys.sortedWith(compareBy({ byDir.getValue(it).size }, { it }))
        val leaves = order.filter { it !in parents }
        fun albums(path: String) = byDir.getValue(path).mapTo(HashSet()) { it.optJSONObject("additional")?.optJSONObject("song_tag")?.optString("album") }
        val choices = mapOf(
            "plain" to leaves.filter { byDir.getValue(it).size >= 4 && albums(it).size == 1 }.ifEmpty { leaves },
            "various" to leaves.filter { albums(it).size >= 2 },
            "mixed" to order.filter { it in parents },
        )

        val folders = JSONObject()
        var paged: Pair<String, Int>? = null
        for ((label, candidates) in choices) {
            var found: Pair<String, String>? = null
            for (path in candidates.take(3)) {
                found = findFolder(path)?.let { path to it }
                if (found != null) break
            }
            val about = JSONObject().put("candidates", candidates.size).put("captured", found != null)
            folders.put(label, about)
            val (path, id) = found ?: continue
            val count = captureFolder("as_folder_$label", id)
            val listed = listAll(id).filter { !isFolder(it) }.mapTo(HashSet()) { it.optString("id") }
            about.put("songs_match_song_listing", listed == byDir.getValue(path).mapTo(HashSet()) { it.optString("id") })
            if (paged == null) paged = id to count
        }
        paged?.let { (id, count) ->
            capture("as_folder_page_2", "folder", list(id, 3, 3))
            capture("as_folder_past_end", "folder", list(id, count, 3))
            capture("as_folder_getinfo", "folder", mapOf("api" to FOLDER, "version" to "3", "method" to "getinfo", "id" to id))
            capture("as_cover_folder", "cover", mapOf("api" to "SYNO.AudioStation.Cover", "version" to "3", "method" to "getfoldercover", "id" to id))
        }
        capture("as_folder_unknown_id", "folder", list("dir_999999999", 0, 3))

        val listing = JSONObject().put("total", total).put("received", songs.size)
            .put("distinct_ids", songs.distinctBy { it.optString("id") }.size)
            .put("with_path", byDir.values.sumOf { it.size }).put("folders_with_songs", byDir.size)
            .put("page_size", PAGE).put("seconds_per_page", pages).put("bytes", bytes)
        return JSONObject()
            .put("folders_profile", JSONObject().put("mode", "folders").put("captured_from", "the test app").put("song_listing", listing).put("folders", folders))
            .put("fixtures", fixtures)
    }

    private suspend fun captureFolder(label: String, id: String?): Int {
        val data = capture(label, "folder", list(id, 0, 3))?.optJSONObject("data") ?: return 0
        val folders = data.optInt("folder_total")
        val total = data.optInt("total")
        // Where the folders end and the songs start.
        if (folders in 1 until total) capture("${label}_boundary", "folder", list(id, folders - 1, 3))
        return total
    }

    private suspend fun capture(label: String, cgi: String, params: Map<String, String>): JSONObject? {
        val response = call(cgi, params)
        val query = JSONObject(params + ("_sid" to "REDACTED-SID-1"))
        val body = response.json?.let { redactor.redact(it) }
            ?: JSONObject().put("_binary_bytes_read", response.size)
        fixtures.put(
            label,
            JSONObject()
                .put("request", JSONObject().put("method", "GET").put("path", "/webapi/AudioStation/$cgi.cgi").put("query", query).put("form", JSONObject.NULL))
                .put(
                    "response",
                    JSONObject().put("status", response.status)
                        .put("headers", JSONArray().put(JSONArray().put("Content-Type").put(response.contentType)))
                        .put("body", body),
                ),
        )
        return response.json
    }

    /** Walks down from the root. */
    private suspend fun findFolder(target: String): String? {
        var id: String? = null
        repeat(20) {
            val next = listAll(id).firstOrNull {
                val path = it.optString("path").trimEnd('/')
                isFolder(it) && path.isNotEmpty() && (target == path || target.startsWith("$path/"))
            } ?: return null
            if (next.optString("id") == id) return null
            id = next.optString("id")
            if (next.optString("path").trimEnd('/') == target) return id
        }
        return null
    }

    private suspend fun listAll(id: String?): List<JSONObject> = buildList {
        do {
            val data = call("folder", list(id, size, PAGE)).data()
            val page = data.optJSONArray("items").objects()
            addAll(page)
        } while (page.isNotEmpty() && size < data.optInt("total"))
    }

    private fun isFolder(item: JSONObject) = item.optString("type") == "folder" || item.optString("id").startsWith("dir_")


    private fun String.parent() = substringBeforeLast('/', "").ifEmpty { null }

    companion object {
        private const val FOLDER = "SYNO.AudioStation.Folder"
        private const val PAGE = 1000

        fun list(id: String?, offset: Int, limit: Int) = buildMap {
            put("api", FOLDER)
            put("version", "3")
            put("method", "list")
            if (id != null) put("id", id)
            put("library", "all")
            put("additional", "song_tag,song_audio,song_rating")
            put("sort_by", "title")
            put("sort_direction", "ASC")
            put("offset", "$offset")
            put("limit", "$limit")
        }

        private fun song(offset: Int, limit: Int) = mapOf(
            "api" to "SYNO.AudioStation.Song", "version" to "3", "method" to "list", "library" to "all",
            "additional" to "song_tag,song_audio", "offset" to "$offset", "limit" to "$limit",
        )
    }
}

fun JSONArray?.objects(): List<JSONObject> = if (this == null) emptyList() else (0 until length()).map { getJSONObject(it) }
