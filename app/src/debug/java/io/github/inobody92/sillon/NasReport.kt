package io.github.inobody92.sillon

import org.json.JSONObject

/** Something Audio Station tells of. [json] is its own words. */
class Told(val kind: Kind, val title: String, val json: JSONObject = JSONObject()) {
    enum class Kind { TOP, FOLDER, SONG, ALBUMS, ALBUM, ARTISTS, ARTIST, PLAYLISTS, PLAYLIST }

    val id: String = json.optString("id")
    val path: String = json.optString("path")

    /** The name that the mini-app gives it in its folder. */
    val name get() = if (path.isEmpty()) title else path.substringAfterLast('/')

    /** What to add to a call of `Cover`. Null if Audio Station has no cover for this kind. */
    val cover: Map<String, String>? = when (kind) {
        Kind.SONG -> mapOf("method" to "getsongcover", "id" to id)
        Kind.FOLDER -> if (id.isEmpty()) null else mapOf("method" to "getfoldercover", "id" to id)
        Kind.ALBUM -> mapOf("method" to "getcover", "album_name" to title, "album_artist_name" to json.optString("album_artist"))
        Kind.ARTIST -> mapOf("method" to "getcover", "artist_name" to title)
        else -> null
    }
}

/** An answer of the NAS, asked just now. */
class Answer(val items: List<Told>, val total: Int, val milliseconds: Long, val bytes: Long)

/** Asks Audio Station itself, never what the phone keeps. [call] gives the answer as it came. */
class NasReport(private val call: suspend (cgi: String, params: Map<String, String>) -> RawResponse) {
    suspend fun inside(of: Told): Answer = when (of.kind) {
        Told.Kind.FOLDER -> pages("Folder", "items", mapOf("id" to of.id, "additional" to TAGS, "sort_by" to "title", "sort_direction" to "ASC").filterValues { it.isNotEmpty() })
        Told.Kind.ALBUMS -> pages("Album", "albums", mapOf("sort_by" to "name", "sort_direction" to "ASC"))
        Told.Kind.ARTISTS -> pages("Artist", "artists", emptyMap())
        Told.Kind.ARTIST -> pages("Album", "albums", mapOf("artist" to of.title, "sort_by" to "name", "sort_direction" to "ASC"))
        Told.Kind.ALBUM -> pages("Song", "songs", mapOf("album" to of.title, "album_artist" to of.json.optString("album_artist"), "additional" to TAGS))
        Told.Kind.PLAYLISTS -> pages("Playlist", "playlists", emptyMap())
        Told.Kind.PLAYLIST -> playlist(of)
        Told.Kind.TOP, Told.Kind.SONG -> Answer(emptyList(), 0, 0, 0)
    }

    private suspend fun pages(api: String, field: String, params: Map<String, String>): Answer {
        val items = ArrayList<Told>()
        var total: Int
        var milliseconds = 0L
        var bytes = 0L
        do {
            val response = call(api.lowercase(), mapOf("api" to "SYNO.AudioStation.$api", "version" to "3", "method" to "list", "library" to "all", "offset" to "${items.size}", "limit" to "$PAGE") + params)
            val data = response.data()
            milliseconds += response.milliseconds
            bytes += response.size
            total = data.optInt("total")
            val page = data.optJSONArray(field).objects()
            page.mapTo(items) { told(field, it) }
        } while (page.isNotEmpty() && items.size < total)
        return Answer(items, total, milliseconds, bytes)
    }

    private suspend fun playlist(of: Told): Answer {
        val items = ArrayList<Told>()
        var total: Int
        var milliseconds = 0L
        var bytes = 0L
        do {
            val response = call(
                "playlist",
                mapOf(
                    "api" to "SYNO.AudioStation.Playlist", "version" to "3", "method" to "getinfo", "library" to of.json.optString("library", "all"), "id" to of.id,
                    "additional" to "songs,songs_song_tag,songs_song_audio,songs_total", "songs_offset" to "${items.size}", "songs_limit" to "$PAGE",
                ),
            )
            milliseconds += response.milliseconds
            bytes += response.size
            val more = response.data().optJSONArray("playlists").objects().firstOrNull()?.optJSONObject("additional") ?: JSONObject()
            val page = more.optJSONArray("songs").objects()
            page.mapTo(items) { told("songs", it) }
            total = more.optInt("songs_total", items.size)
        } while (page.isNotEmpty() && items.size < total)
        return Answer(items, total, milliseconds, bytes)
    }

    private fun told(field: String, json: JSONObject) = when (field) {
        "items" -> Told(if (json.optString("type") == "folder") Told.Kind.FOLDER else Told.Kind.SONG, json.optString("title"), json)
        "albums" -> Told(Told.Kind.ALBUM, json.optString("name"), json)
        "artists" -> Told(Told.Kind.ARTIST, json.optString("name"), json)
        "playlists" -> Told(Told.Kind.PLAYLIST, json.optString("name"), json)
        else -> Told(Told.Kind.SONG, json.optString("title"), json)
    }

    companion object {
        private const val TAGS = "song_tag,song_audio,song_rating"
        private const val PAGE = 1000

        /** Every field, one per line, with those of the tags at the same level. */
        fun fields(json: JSONObject): List<String> = json.keys().asSequence().toList().flatMap { key ->
            when (val value = json.get(key)) {
                is JSONObject -> fields(value)
                else -> listOf("$key: ${value.toString().ifEmpty { "–" }}")
            }
        }

        /** What one side has and the other does not. */
        fun differences(told: List<String>, offered: List<String>): Pair<List<String>, List<String>> {
            val left = offered.toMutableList()
            val missing = told.filterNot { left.remove(it) }
            return missing to left
        }
    }
}
