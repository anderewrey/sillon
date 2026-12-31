package io.github.inobody92.sillon

import io.github.anderewrey.dsmclient.Song
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException

/** A song under the name of its file. The key is its Audio Station id. */
fun fileOf(song: Song): NasItem {
    val file = song.path.substringAfterLast('/').ifEmpty { "${song.id}.mp3" }
    val tags = mapOf(
        "title" to song.title, "artist" to song.artist.ifEmpty { null }, "album" to song.album.ifEmpty { null },
        "album_artist" to song.albumArtist.ifEmpty { null }, "duration" to song.durationSeconds.toLong() * 1000,
    )
    return NasItem(song.id, file, mimeOf(file.substringAfterLast('.', "mp3")), size = song.fileSize?.toLong(), tags = tags)
}

fun mimeOf(extension: String) = when (extension.lowercase()) {
    "mp3" -> "audio/mpeg"
    "m4a", "m4b", "mp4", "aac" -> "audio/mp4"
    "ogg", "oga", "opus" -> "audio/ogg"
    "wma" -> "audio/x-ms-wma"
    else -> "audio/${extension.lowercase()}"
}

/**
 * Every song of the NAS, kept on the phone so that a folder is listed at once, even right after a restart. The folders
 * come from the paths of the songs: one without any song is not there.
 *
 * [tops] are the folders at the top of the library, by path: what a player sees begins there. [at] is when the NAS was
 * asked, in the time of day.
 */
class Catalog(val tops: Map<String, String>, val songs: List<Song>, val at: Long) {
    private val folders = HashMap<String, List<NasItem>>()

    /** The songs in the order of the folders, which is the one in which a player scans them. */
    val files: List<NasItem>

    /** Songs in no folder of the library, which should not happen. */
    var astray = 0
        private set

    init {
        val children = HashMap<String, LinkedHashMap<String, NasItem>>()
        val top = tops.keys.map { it.substringBeforeLast('/') }.toSet().ifEmpty { songs.map { it.path.substringBeforeLast('/') }.toSet() }
        for (song in songs) {
            var folder = pathOf(song.path, top)
            if (folder == null) {
                astray++
                continue
            }
            children.getOrPut(folder) { LinkedHashMap() }["song/${song.id}"] = fileOf(song)
            while (folder!!.isNotEmpty()) {
                val name = folder.substringAfterLast('/')
                folder = folder.substringBeforeLast('/')
                val known = children.getOrPut(folder) { LinkedHashMap() }
                    .putIfAbsent("folder/$name", NasItem("", name, "vnd.android.document/directory", folder = true))
                if (known != null) break
            }
        }
        val byName = compareBy(String.CASE_INSENSITIVE_ORDER, NasItem::name)
        children.forEach { (path, items) -> folders[path] = items.values.sortedWith(compareBy<NasItem> { !it.folder }.then(byName)) }
        files = buildList { walk("", this) }
    }

    private fun walk(folder: String, into: MutableList<NasItem>) {
        for (item in folders[folder].orEmpty()) if (item.folder) walk("$folder/${item.name}", into) else into += item
    }

    /** The folder of a song as the players see it: `/Artist/Album`, or nothing for the top. */
    private fun pathOf(song: String, top: Set<String>): String? {
        val folder = song.substringBeforeLast('/')
        if (folder in top) return ""
        var path = folder
        while (path.isNotEmpty()) {
            tops[path]?.let { return "/$it${folder.removePrefix(path)}" }
            path = path.substringBeforeLast('/', "")
        }
        return null
    }

    /** What is in a folder: `/Artist/Album`, or nothing for the top. */
    fun children(folder: String): List<NasItem>? = folders[folder] ?: if (folder.isEmpty()) emptyList() else null

    fun sameAs(other: Catalog?) = other != null && tops == other.tops && songs == other.songs

    fun save(file: File) {
        val new = File(file.path + ".new")
        DataOutputStream(new.outputStream().buffered()).use { out ->
            out.writeInt(FORMAT)
            out.writeLong(at)
            out.writeInt(tops.size)
            tops.forEach { (path, name) -> out.writeUTF(path); out.writeUTF(name) }
            out.writeInt(songs.size)
            for (song in songs) {
                for (text in listOf(song.id, song.path, song.title, song.artist, song.album, song.albumArtist)) out.writeUTF(text.take(MAX_TEXT))
                out.writeInt(song.durationSeconds.toInt())
                out.writeLong(song.fileSize?.toLong() ?: -1)
            }
        }
        if (!new.renameTo(file)) throw IOException("not saved")
    }

    companion object {
        private const val FORMAT = 1
        private const val MAX_TEXT = 20_000 // writeUTF takes 65535 bytes.

        /** Null if there is none, or not one that this version can read. */
        fun load(file: File): Catalog? = try {
            DataInputStream(file.inputStream().buffered()).use { from ->
                if (from.readInt() != FORMAT) return null
                val at = from.readLong()
                val tops = LinkedHashMap<String, String>()
                repeat(from.readInt()) { tops[from.readUTF()] = from.readUTF() }
                val songs = List(from.readInt()) {
                    Song(
                        id = from.readUTF(), path = from.readUTF(), title = from.readUTF(), artist = from.readUTF(),
                        album = from.readUTF(), albumArtist = from.readUTF(), disc = null, track = null,
                        durationSeconds = from.readInt().toUInt(), codec = "",
                        fileSize = from.readLong().takeIf { it >= 0 }?.toULong(),
                    )
                }
                Catalog(tops, songs, at)
            }
        } catch (e: IOException) {
            null
        }

        /** What the NAS says of a song, less what is not saved: to compare with a catalog that was loaded. */
        fun kept(song: Song) = song.copy(disc = null, track = null, codec = "")
    }
}
