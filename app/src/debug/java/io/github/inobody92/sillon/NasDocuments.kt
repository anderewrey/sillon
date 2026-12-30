package io.github.inobody92.sillon

import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.os.Bundle
import android.os.CancellationSignal
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.os.ProxyFileDescriptorCallback
import android.os.SystemClock
import android.os.storage.StorageManager
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.provider.DocumentsContract.Root
import android.provider.DocumentsProvider
import android.system.ErrnoException
import android.system.OsConstants
import io.github.anderewrey.dsmclient.DsmClient
import io.github.anderewrey.dsmclient.Song
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import java.io.FileNotFoundException
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

/**
 * Trial (step 4b, debug builds only): shows the NAS as a folder in Android's file picker, so that a music player can
 * browse it and play from it. Read only. The session never leaves this app: the player gets a file descriptor.
 *
 * Besides the columns of a document it answers the ones of MediaStore (title, artist…), which Fermata asks of it.
 */
class NasDocuments : DocumentsProvider() {
    private class Item(
        val id: String,
        val name: String,
        val mime: String,
        val size: Long? = null,
        val tags: Map<String, Any?> = emptyMap(),
    )

    private class Listing(val items: List<Item>, val at: Long)

    private val listings = ConcurrentHashMap<String, Listing>()

    override fun onCreate() = true

    override fun queryRoots(projection: Array<out String>?): Cursor {
        val columns = projection ?: arrayOf(
            Root.COLUMN_ROOT_ID, Root.COLUMN_DOCUMENT_ID, Root.COLUMN_TITLE, Root.COLUMN_SUMMARY, Root.COLUMN_FLAGS, Root.COLUMN_ICON,
        )
        return MatrixCursor(columns).apply {
            newRow().add(Root.COLUMN_ROOT_ID, "nas")
                .add(Root.COLUMN_DOCUMENT_ID, ROOT)
                .add(Root.COLUMN_TITLE, "NAS (Sillon TEST)")
                .add(Root.COLUMN_SUMMARY, "Audio Station")
                .add(Root.COLUMN_FLAGS, Root.FLAG_SUPPORTS_IS_CHILD)
                .add(Root.COLUMN_ICON, R.mipmap.ic_launcher)
        }
    }

    // Trial: whoever may open one folder may open them all, read only.
    override fun isChildDocument(parentDocumentId: String, documentId: String) = true

    override fun getDocumentType(documentId: String) = find(documentId).mime

    override fun queryDocument(documentId: String, projection: Array<out String>?): Cursor =
        MatrixCursor(projection ?: COLUMNS).apply { add(find(documentId)) }

    override fun queryChildDocuments(parentDocumentId: String, projection: Array<out String>?, sortOrder: String?): Cursor {
        val cursor = MatrixCursor(projection ?: COLUMNS)
        try {
            children(parentDocumentId).forEach { cursor.add(it) }
        } catch (e: IOException) {
            // Shown by Android's file picker.
            cursor.extras = Bundle().apply { putString(DocumentsContract.EXTRA_ERROR, e.message) }
        }
        return cursor
    }

    override fun openDocument(documentId: String, mode: String, signal: CancellationSignal?): ParcelFileDescriptor {
        if (mode != "r") throw FileNotFoundException("read only")
        val song = documentId.removePrefix("song/").substringBefore('/')
        if (!documentId.startsWith("song/")) throw FileNotFoundException("not a song")
        val context = context!!
        SpikeLog.init(context)
        SpikeLog.add("documents: open $song for $callingPackage")
        ShareService.start(context)
        val reader = RangeReader(SharedNas.http, log = { SpikeLog.add("documents: $song $it") }) { failed ->
            nas { dsm ->
                if (failed) dsm.checkSession()
                dsm.streamUrl(song)
            }
        }
        val thread = HandlerThread("nas-$song").apply { start() }
        val callback = object : ProxyFileDescriptorCallback() {
            private var bytes = 0L
            private var asked = false

            override fun onGetSize() = attempt { reader.size }

            override fun onRead(offset: Long, size: Int, data: ByteArray): Int = attempt {
                reader.read(offset, size, data).also { bytes += it }
            }

            private fun <T> attempt(work: () -> T): T {
                val start = SystemClock.elapsedRealtime()
                try {
                    return work()
                } catch (e: Exception) {
                    SpikeLog.add("documents: $song failed, ${e::class.simpleName}")
                    throw ErrnoException("read", OsConstants.EIO)
                } finally {
                    val took = SystemClock.elapsedRealtime() - start
                    if (!asked || took > 1000) SpikeLog.add("documents: $song waited $took ms")
                    asked = true
                }
            }

            override fun onRelease() {
                SpikeLog.add("documents: close $song, $bytes bytes read")
                reader.close()
                thread.quitSafely()
            }
        }
        try {
            return context.getSystemService(StorageManager::class.java)
                .openProxyFileDescriptor(ParcelFileDescriptor.MODE_READ_ONLY, callback, Handler(thread.looper))
        } catch (e: IOException) {
            reader.close()
            thread.quitSafely()
            throw FileNotFoundException("no file descriptor: ${e.message}")
        }
    }

    // -- What the NAS holds. An id tells how to list or find again, since Android may stop this process at any time.

    /** Calls the NAS from one of the provider's own threads. */
    private fun <T> nas(work: suspend (DsmClient) -> T): T = try {
        runBlocking { work(SharedNas.open(context!!)) }
    } catch (e: IOException) {
        throw e
    } catch (e: Exception) {
        SpikeLog.add("documents: ${e::class.simpleName} ${e.message.orEmpty()}")
        throw IOException(e::class.simpleName)
    }

    private fun find(id: String): Item = when {
        id == ROOT -> folder(ROOT, "NAS (Sillon TEST)")
        else -> top.find { it.id == id } ?: run {
            val parent = when {
                id.startsWith("song/") -> id.substringAfter('/').substringAfter('/')
                id.startsWith("album/") -> ALBUMS
                // Its parent is not in the id. Only the name is missing.
                else -> return listings.values.firstNotNullOfOrNull { l -> l.items.find { it.id == id } } ?: folder(id, "Dossier")
            }
            try {
                children(parent).find { it.id == id }
            } catch (e: IOException) {
                throw FileNotFoundException(e.message)
            } ?: throw FileNotFoundException("not on the NAS any more")
        }
    }

    private fun children(id: String): List<Item> {
        if (id == ROOT) return top
        listings[id]?.takeIf { SystemClock.elapsedRealtime() - it.at < KEEP_MS }?.let { return it.items }
        // One listing at a time: a player asks for a whole folder's songs one by one.
        synchronized(listings) {
            listings[id]?.takeIf { SystemClock.elapsedRealtime() - it.at < KEEP_MS }?.let { return it.items }
            SpikeLog.init(context!!)
            val start = SystemClock.elapsedRealtime()
            val items = distinct(nas { list(it, id) })
            SpikeLog.add("documents: ${items.size} items in ${SystemClock.elapsedRealtime() - start} ms for $callingPackage")
            listings[id] = Listing(items, SystemClock.elapsedRealtime())
            return items
        }
    }

    private suspend fun list(dsm: DsmClient, id: String): List<Item> = when {
        id == FOLDERS -> listFolder(dsm, null, id)
        id.startsWith("dir/") -> listFolder(dsm, id.removePrefix("dir/"), id)
        id == ALBUMS -> albums(dsm).map { folder("album/${encode(it.name)}/${encode(it.albumArtist)}", listOf(it.albumArtist, it.name).filter(String::isNotEmpty).joinToString(" - ")) }
        id == MIX -> albums(dsm, MIX_SIZE).mapNotNull { album ->
            dsm.listSongs(album.name, album.albumArtist, 0u, 1u).songs.firstOrNull()?.let { song(it, id, numbered = false) }
        }
        id.startsWith("album/") -> {
            val (name, artist) = id.removePrefix("album/").split('/').map(::decode)
            dsm.listSongs(name, artist, 0u, 1000u).songs.map { song(it, id, numbered = true) }
        }
        else -> throw FileNotFoundException("unknown folder")
    }

    private suspend fun albums(dsm: DsmClient, atMost: Int = Int.MAX_VALUE) = buildList {
        do {
            val page = dsm.listAlbums(size.toUInt(), minOf(500, atMost - size).toUInt())
            addAll(page.albums)
        } while (page.albums.isNotEmpty() && size < page.total.toInt() && size < atMost)
    }

    private suspend fun listFolder(dsm: DsmClient, dir: String?, id: String) = buildList {
        do {
            val data = SharedNas.rawCall(dsm, "folder", FolderCapture.list(dir, size, 1000)).data()
            val page = data.optJSONArray("items") ?: break
            for (i in 0 until page.length()) add(folderItem(page.getJSONObject(i), id))
        } while (page.length() > 0 && size < data.optInt("total"))
    }

    private fun folderItem(json: JSONObject, parent: String): Item {
        val id = json.getString("id")
        val file = json.optString("path").trimEnd('/').substringAfterLast('/')
        if (json.optString("type") == "folder" || id.startsWith("dir_")) return folder("dir/$id", file.ifEmpty { json.optString("title", id) })
        val more = json.optJSONObject("additional")
        val tag = more?.optJSONObject("song_tag") ?: JSONObject()
        val audio = more?.optJSONObject("song_audio") ?: JSONObject()
        return Item(
            id = "song/$id/$parent",
            name = file.ifEmpty { "$id.mp3" },
            mime = mimeOf(file.substringAfterLast('.', "mp3")),
            size = audio.optLong("filesize").takeIf { it > 0 },
            tags = tags(
                json.optString("title").ifEmpty { file.substringBeforeLast('.') }, tag.optString("artist"),
                tag.optString("album"), tag.optString("album_artist"), audio.optLong("duration"),
            ),
        )
    }

    private fun song(song: Song, parent: String, numbered: Boolean): Item {
        val extension = when (val codec = song.codec.lowercase()) {
            "aac", "alac", "" -> "m4a"
            "vorbis" -> "ogg"
            else -> codec
        }
        val number = song.track?.takeIf { numbered }?.let { "%02d ".format(it.toInt()) }.orEmpty()
        val title = song.title.ifEmpty { song.id }
        val tags = tags(title, song.artist, song.album, song.albumArtist, song.durationSeconds.toLong())
        return Item("song/${song.id}/$parent", "$number$title.$extension", mimeOf(extension), tags = tags)
    }

    private fun tags(title: String, artist: String, album: String, albumArtist: String, seconds: Long) = mapOf(
        "title" to title, "artist" to artist.ifEmpty { null }, "album" to album.ifEmpty { null },
        "album_artist" to albumArtist.ifEmpty { null }, "duration" to seconds * 1000,
    )

    private fun folder(id: String, name: String) = Item(id, name, Document.MIME_TYPE_DIR)

    /** A player may use names as identifiers: no slash, and no two alike in a folder. */
    private fun distinct(items: List<Item>): List<Item> {
        val seen = HashSet<String>()
        return items.map { item ->
            val plain = item.name.replace('/', '-')
            var name = plain
            var n = 2
            while (!seen.add(name)) {
                val dot = if (item.mime == Document.MIME_TYPE_DIR) -1 else plain.lastIndexOf('.')
                name = if (dot > 0) "${plain.take(dot)} (${n++})${plain.drop(dot)}" else "$plain (${n++})"
            }
            Item(item.id, name, item.mime, item.size, item.tags)
        }
    }

    private fun MatrixCursor.add(item: Item) {
        val row = newRow()
        row.add(Document.COLUMN_DOCUMENT_ID, item.id)
            .add(Document.COLUMN_DISPLAY_NAME, item.name)
            .add(Document.COLUMN_MIME_TYPE, item.mime)
            .add(Document.COLUMN_SIZE, item.size)
            .add(Document.COLUMN_FLAGS, 0)
        item.tags.forEach { (column, value) -> row.add(column, value) }
    }

    private fun encode(text: String) = java.net.URLEncoder.encode(text, "UTF-8")

    private fun decode(text: String) = java.net.URLDecoder.decode(text, "UTF-8")

    private fun mimeOf(extension: String) = when (extension.lowercase()) {
        "mp3" -> "audio/mpeg"
        "m4a", "m4b", "mp4", "aac" -> "audio/mp4"
        "ogg", "oga", "opus" -> "audio/ogg"
        "wma" -> "audio/x-ms-wma"
        else -> "audio/${extension.lowercase()}"
    }

    private val top = listOf(folder(FOLDERS, "Dossiers"), folder(ALBUMS, "Albums"), folder(MIX, "Melange"))

    private companion object {
        const val ROOT = "root"
        const val FOLDERS = "folders"
        const val ALBUMS = "albums"
        const val MIX = "mix"
        const val MIX_SIZE = 15
        const val KEEP_MS = 10 * 60_000L
        val COLUMNS = arrayOf(
            Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE,
            Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED, Document.COLUMN_FLAGS,
        )
    }
}
