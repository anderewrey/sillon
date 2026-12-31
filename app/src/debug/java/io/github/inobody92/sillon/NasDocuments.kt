package io.github.inobody92.sillon

import android.content.Context
import android.content.res.AssetFileDescriptor
import android.database.Cursor
import android.database.MatrixCursor
import android.graphics.Point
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
import io.github.anderewrey.dsmclient.DsmException
import io.github.anderewrey.dsmclient.Song
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException

/**
 * Trial (step 4b, debug builds only): shows the NAS as a folder in Android's file picker, so that a music player can
 * browse it and play from it. Read only. The session never leaves this app: the player gets a file descriptor.
 *
 * Besides the columns of a document it answers the ones of MediaStore (title, artist…), which Fermata asks of it.
 */
class NasDocuments : DocumentsProvider() {
    private val root = folder(ROOT, "NAS (Sillon TEST)").copy(id = ROOT)

    private val tree = NasTree(root, KEEP_MS, SystemClock::elapsedRealtime) { parent ->
        if (parent === root) return@NasTree TOP
        SpikeLog.init(context!!)
        val start = SystemClock.elapsedRealtime()
        nas { list(it, parent) }.also {
            SpikeLog.add("documents: ${it.size} items in ${SystemClock.elapsedRealtime() - start} ms for $callingPackage")
            PlayerTrace.note { "the NAS lists \"${parent.id}\": ${it.joinToString(" | ") { item -> if (item.folder) item.name + "/" else item.name }}" }
        }
    }

    @Volatile private var noFilesUntil = 0L
    @Volatile private var filesAccepted = false

    private val scan = ScanAhead(
        SharedNas.blocks, { tree.listed(it)?.filterNot(PlaylistFiles::isOne) }, { SharedNas.unmetered(context!!) },
        fetch = { song, index -> fetchBlock(SharedNas.http, nas { it.streamUrl(song) }, index, BLOCK_SIZE) },
        log = SpikeLog::add, now = SystemClock::elapsedRealtime, blockSize = BLOCK_SIZE,
    )

    override fun onCreate() = true

    override fun onLowMemory() = SharedNas.blocks.clear()

    override fun queryRoots(projection: Array<out String>?): Cursor {
        val columns = projection ?: arrayOf(
            Root.COLUMN_ROOT_ID, Root.COLUMN_DOCUMENT_ID, Root.COLUMN_TITLE, Root.COLUMN_SUMMARY, Root.COLUMN_FLAGS, Root.COLUMN_ICON,
        )
        PlayerTrace.note { "$callingPackage asks for the roots" }
        return MatrixCursor(columns).apply {
            newRow().add(Root.COLUMN_ROOT_ID, "nas")
                .add(Root.COLUMN_DOCUMENT_ID, ROOT)
                .add(Root.COLUMN_TITLE, "NAS (Sillon TEST)")
                .add(Root.COLUMN_SUMMARY, "Audio Station")
                .add(Root.COLUMN_FLAGS, Root.FLAG_SUPPORTS_IS_CHILD)
                .add(Root.COLUMN_ICON, R.mipmap.ic_launcher)
        }
    }

    /** Android asks this before each access through a chosen folder, and a player to tell if two folders overlap. */
    override fun isChildDocument(parentDocumentId: String, documentId: String): Boolean =
        tree.contains(current(parentDocumentId), current(documentId)).also {
            if (!it) PlayerTrace.note { "$callingPackage: \"$documentId\" is not in \"$parentDocumentId\"" }
        }

    override fun getDocumentType(documentId: String): String =
        PlayerTrace.call(callingPackage, { "type of \"$documentId\"" }, { it }) { find(documentId).mime }

    override fun queryDocument(documentId: String, projection: Array<out String>?): Cursor =
        PlayerTrace.call(callingPackage, { "about \"$documentId\", ${asked(projection)}" }, { "answered" }) {
            MatrixCursor(projection ?: COLUMNS).apply { add(find(documentId)) }
        }

    override fun queryChildDocuments(parentDocumentId: String, projection: Array<out String>?, sortOrder: String?): Cursor =
        PlayerTrace.call(
            callingPackage, { "list \"$parentDocumentId\", ${asked(projection)}" },
            { "${it.count} items ${it.extras?.getString(DocumentsContract.EXTRA_ERROR).orEmpty()}" },
        ) {
            val cursor = MatrixCursor(projection ?: COLUMNS)
            try {
                tree.children(find(parentDocumentId)).forEach { cursor.add(it) }
            } catch (e: IOException) {
                // Shown by Android's file picker.
                cursor.extras = Bundle().apply { putString(DocumentsContract.EXTRA_ERROR, e.message) }
            }
            cursor
        }

    private fun asked(projection: Array<out String>?) = "columns ${projection?.joinToString(",") ?: "by default"}"

    override fun openDocument(documentId: String, mode: String, signal: CancellationSignal?): ParcelFileDescriptor =
        PlayerTrace.call(callingPackage, { "open \"$documentId\", mode $mode" }, { "opened" }) { open(documentId, mode) }

    private fun open(documentId: String, mode: String): ParcelFileDescriptor {
        if (mode != "r") throw FileNotFoundException("read only")
        val item = find(documentId)
        if (item.folder) throw FileNotFoundException("not a song")
        if (PlaylistFiles.isOne(item)) return openPlaylist(item)
        val song = item.key
        val caller = callingPackage
        val context = context!!
        SpikeLog.init(context)
        SpikeLog.add("documents: open $song for $callingPackage")
        ShareService.start(context)
        val opening = scan.opened(item)
        val reader = RangeReader(SharedNas.http, BLOCK_SIZE, song = song, cache = SharedNas.blocks, log = { SpikeLog.add("documents: $song $it") }) { failed ->
            nas { dsm ->
                if (failed) dsm.checkSession()
                dsm.streamUrl(song)
            }
        }
        val thread = HandlerThread("nas-$song").apply { start() }
        val callback = object : ProxyFileDescriptorCallback() {
            private var bytes = 0L
            private var asked = false
            private val reads = PlayerTrace.Reads()

            override fun onGetSize() = attempt { reader.size }

            override fun onRead(offset: Long, size: Int, data: ByteArray): Int = attempt {
                reader.read(offset, size, data).also {
                    bytes += it
                    reads.add(offset, it)
                }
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
                SpikeLog.add("documents: close $song, $bytes bytes read, ${reader.downloaded} downloaded, blocks ${reader.places}, ${reader.remembered} from memory")
                opening.close(reader.downloaded, reader.runs().size)
                PlayerTrace.note { "$caller closes \"$documentId\" ($song), ${item.size} bytes long, reads $reads" }
                reader.close()
                thread.quitSafely()
            }
        }
        try {
            return context.getSystemService(StorageManager::class.java)
                .openProxyFileDescriptor(ParcelFileDescriptor.MODE_READ_ONLY, callback, Handler(thread.looper))
        } catch (e: IOException) {
            opening.close(0, 0)
            reader.close()
            thread.quitSafely()
            throw FileNotFoundException("no file descriptor: ${e.message}")
        }
    }

    /** From a copy, deleted at once: it lives until the player closes it. */
    private fun openPlaylist(file: NasItem): ParcelFileDescriptor = try {
        val bytes = PlaylistFiles.read(SharedNas.http) { failed ->
            nas { dsm ->
                if (failed) dsm.checkSession()
                dsm.fileUrl(file.key)
            }
        }
        SpikeLog.add("playlist file: ${bytes.size} bytes read for $callingPackage")
        // How the file names its songs decides if a player finds them.
        PlayerTrace.note { "\"${file.id}\" begins with: ${bytes.decodeToString().lines().filter { it.isNotBlank() }.take(4).joinToString(" | ")}" }
        val copy = File.createTempFile("playlist", null, context!!.cacheDir)
        try {
            copy.writeBytes(bytes)
            ParcelFileDescriptor.open(copy, ParcelFileDescriptor.MODE_READ_ONLY)
        } finally {
            copy.delete()
        }
    } catch (e: IOException) {
        SpikeLog.add("playlist file: File Station does not give it, ${e.message}")
        throw FileNotFoundException("the NAS does not give this file")
    }

    // -- What this provider does not offer: only to see in the log that a player asks for it.

    override fun openDocumentThumbnail(documentId: String, sizeHint: Point?, signal: CancellationSignal?): AssetFileDescriptor? =
        PlayerTrace.call(callingPackage, { "cover of \"$documentId\", size $sizeHint" }, { "$it" }) {
            super.openDocumentThumbnail(documentId, sizeHint, signal)
        }

    override fun openTypedDocument(documentId: String, mimeTypeFilter: String, opts: Bundle?, signal: CancellationSignal?): AssetFileDescriptor =
        PlayerTrace.call(callingPackage, { "open \"$documentId\" as $mimeTypeFilter" }, { "opened" }) {
            super.openTypedDocument(documentId, mimeTypeFilter, opts, signal)
        }

    override fun findDocumentPath(parentDocumentId: String?, childDocumentId: String): DocumentsContract.Path =
        PlayerTrace.call(callingPackage, { "path of \"$childDocumentId\" under \"$parentDocumentId\"" }) {
            super.findDocumentPath(parentDocumentId, childDocumentId)
        }

    override fun querySearchDocuments(rootId: String, query: String, projection: Array<out String>?): Cursor =
        PlayerTrace.call(callingPackage, { "search \"$query\"" }) { super.querySearchDocuments(rootId, query, projection) }

    override fun queryRecentDocuments(rootId: String, projection: Array<out String>?): Cursor =
        PlayerTrace.call(callingPackage, { "recent documents" }) { super.queryRecentDocuments(rootId, projection) }

    override fun getDocumentMetadata(documentId: String): Bundle? =
        PlayerTrace.call(callingPackage, { "metadata of \"$documentId\"" }) { super.getDocumentMetadata(documentId) }

    override fun createDocument(parentDocumentId: String, mimeType: String, displayName: String): String =
        PlayerTrace.call(callingPackage, { "create \"$displayName\" in \"$parentDocumentId\"" }) {
            super.createDocument(parentDocumentId, mimeType, displayName)
        }

    override fun renameDocument(documentId: String, displayName: String): String? =
        PlayerTrace.call(callingPackage, { "rename \"$documentId\" to \"$displayName\"" }) { super.renameDocument(documentId, displayName) }

    override fun deleteDocument(documentId: String) =
        PlayerTrace.call(callingPackage, { "delete \"$documentId\"" }) { super.deleteDocument(documentId) }

    // -- What the NAS holds, by key: `folders`, `dir/<id>`, `albums`, `album/<name>/<artist>`, `mix`, `files`, a song's id, or the path of a playlist file.

    /** Calls the NAS from one of the provider's own threads. */
    private fun <T> nas(work: suspend (DsmClient) -> T): T = try {
        runBlocking { work(SharedNas.open(context!!)) }
    } catch (e: IOException) {
        throw e
    } catch (e: Exception) {
        SpikeLog.add("documents: ${e::class.simpleName} ${e.message.orEmpty()}")
        throw IOException(e::class.simpleName)
    }

    /** The folders had another id before v18: a player may have kept it. */
    private fun current(id: String) = if (id == "folders") FOLDERS_NAME else id

    private fun find(id: String): NasItem = try {
        tree.find(current(id))
    } catch (e: FileNotFoundException) {
        throw e
    } catch (e: IOException) {
        throw FileNotFoundException(e.message)
    }

    private suspend fun list(dsm: DsmClient, folder: NasItem): List<NasItem> = coroutineScope {
        if (folder.key == FOLDERS) return@coroutineScope topFolder(dsm)
        val files = async { if (folder.path.isEmpty()) emptyList() else playlistFiles(dsm, folder.path) }
        val music = if (folder.key == ONLY_FILES) emptyList() else list(dsm, folder.key)
        music + files.await()
    }

    private suspend fun topFolder(dsm: DsmClient): List<NasItem> {
        val music = listFolder(dsm, null)
        // Audio Station does not say where the top of the music is: where its folders are.
        val path = music.firstOrNull { it.folder && it.path.isNotEmpty() }?.path?.substringBeforeLast('/') ?: return music
        // Where Audio Station writes the group playlists made in it. It may not list this folder, since no song is there.
        val made = folder(ONLY_FILES, "playlists").copy(path = "$path/playlists")
        val listed = music.any { it.folder && it.name.equals(made.name, ignoreCase = true) }
        val files = if (listed) emptyList() else playlistFiles(dsm, made.path)
        SpikeLog.add("playlist files: folder \"playlists\" ${if (listed) "listed by Audio Station" else "not listed by Audio Station, ${files.size} playlist files in it"}")
        return music + (if (files.isEmpty()) emptyList() else listOf(made)) + playlistFiles(dsm, path)
    }

    /** None if File Station says no: the music does not depend on it. It is then left alone for a while. */
    private suspend fun playlistFiles(dsm: DsmClient, folder: String): List<NasItem> {
        if (SystemClock.elapsedRealtime() < noFilesUntil) return emptyList()
        return try {
            val files = dsm.listFiles(folder, PlaylistFiles.PATTERN)
            if (!filesAccepted) SpikeLog.add("playlist files: File Station ACCEPTED the session")
            filesAccepted = true
            if (files.isNotEmpty()) SpikeLog.add("playlist files: ${files.size} in this folder")
            files.map { NasItem(it.path, it.name, PlaylistFiles.mimeOf(it.name), size = it.size?.toLong()) }
        } catch (e: DsmException) {
            val reason = when (e) {
                is DsmException.PermissionDenied -> "REFUSED: the account may not use File Station, or DSM wants a session opened for it (error 105)"
                is DsmException.LoginRequired -> "REFUSED: DSM does not take this session, even renewed"
                is DsmException.ApiNotFound -> "is not on this NAS"
                is DsmException.Api -> if (e.code == 408L) "ACCEPTED the session, but this folder does not exist" else "answers error ${e.code}"
                else -> "gave no list: ${e::class.simpleName} ${e.message.orEmpty()}"
            }
            SpikeLog.add("playlist files: File Station $reason")
            if (e !is DsmException.Network && e !is DsmException.Api) noFilesUntil = SystemClock.elapsedRealtime() + KEEP_MS
            emptyList()
        }
    }

    private suspend fun list(dsm: DsmClient, id: String): List<NasItem> = when {
        id.startsWith("dir/") -> listFolder(dsm, id.removePrefix("dir/"))
        id == ALBUMS -> albums(dsm).map { folder("album/${encode(it.name)}/${encode(it.albumArtist)}", listOf(it.albumArtist, it.name).filter(String::isNotEmpty).joinToString(" - ")) }
        id == MIX -> albums(dsm, MIX_SIZE).mapNotNull { album ->
            dsm.listSongs(album.name, album.albumArtist, 0u, 1u).songs.firstOrNull()?.let { song(it, numbered = false) }
        }
        id.startsWith("album/") -> {
            val (name, artist) = id.removePrefix("album/").split('/').map(::decode)
            dsm.listSongs(name, artist, 0u, 1000u).songs.map { song(it, numbered = true) }
        }
        else -> throw FileNotFoundException("unknown folder")
    }

    private suspend fun albums(dsm: DsmClient, atMost: Int = Int.MAX_VALUE) = buildList {
        do {
            val page = dsm.listAlbums(size.toUInt(), minOf(500, atMost - size).toUInt())
            addAll(page.albums)
        } while (page.albums.isNotEmpty() && size < page.total.toInt() && size < atMost)
    }

    private suspend fun listFolder(dsm: DsmClient, dir: String?) = buildList {
        do {
            val page = dsm.listFolder(dir, size.toUInt(), 1000u)
            page.folders.forEach { add(folder("dir/${it.id}", it.name).copy(path = it.path)) }
            page.songs.forEach { add(fileOf(it)) }
        } while (page.folders.size + page.songs.size > 0 && size < page.total.toInt())
    }

    /** Under the name of its file. */
    private fun fileOf(song: Song): NasItem {
        val file = song.path.substringAfterLast('/').ifEmpty { "${song.id}.mp3" }
        val tags = tags(song.title, song.artist, song.album, song.albumArtist, song.durationSeconds.toLong())
        return NasItem(song.id, file, mimeOf(file.substringAfterLast('.', "mp3")), size = song.fileSize?.toLong(), tags = tags)
    }

    private fun song(song: Song, numbered: Boolean): NasItem {
        val extension = when (val codec = song.codec.lowercase()) {
            "aac", "alac", "" -> "m4a"
            "vorbis" -> "ogg"
            else -> codec
        }
        val number = song.track?.takeIf { numbered }?.let { "%02d ".format(it.toInt()) }.orEmpty()
        val title = song.title.ifEmpty { song.id }
        val tags = tags(title, song.artist, song.album, song.albumArtist, song.durationSeconds.toLong())
        return NasItem(song.id, "$number$title.$extension", mimeOf(extension), tags = tags)
    }

    private fun tags(title: String, artist: String, album: String, albumArtist: String, seconds: Long) = mapOf(
        "title" to title, "artist" to artist.ifEmpty { null }, "album" to album.ifEmpty { null },
        "album_artist" to albumArtist.ifEmpty { null }, "duration" to seconds * 1000,
    )

    private fun MatrixCursor.add(item: NasItem) {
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

    private companion object {
        const val ROOT = "root"
        const val FOLDERS_NAME = "Dossiers"
        const val FOLDERS = "folders"
        const val ONLY_FILES = "files"
        const val ALBUMS = "albums"
        const val MIX = "mix"
        const val MIX_SIZE = 15
        const val BLOCK_SIZE = 128 * 1024
        const val KEEP_MS = 10 * 60_000L
        val TOP = listOf(folder(FOLDERS, FOLDERS_NAME), folder(ALBUMS, "Albums"), folder(MIX, "Melange"))

        fun folder(key: String, name: String) = NasItem(key, name, Document.MIME_TYPE_DIR, folder = true)

        val COLUMNS = arrayOf(
            Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE,
            Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED, Document.COLUMN_FLAGS,
        )
    }
}
