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
import io.github.anderewrey.dsmclient.Song
import kotlinx.coroutines.runBlocking
import java.io.File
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
    private val root = folder(ROOT, "NAS (Sillon TEST)").copy(id = ROOT)

    private val tree = NasTree(root, KEEP_MS, SystemClock::elapsedRealtime, NasLibrary::version) { parent ->
        if (parent === root) return@NasTree TOP
        SpikeLog.init(context!!)
        NasLibrary.refresh(context!!)
        // The key of a folder found in this list is empty: only its path counts.
        if (parent.id == FOLDERS_NAME || parent.id.startsWith("$FOLDERS_NAME/")) NasLibrary.catalog(context!!)?.let { songs ->
            val items = songs.children(parent.id.removePrefix(FOLDERS_NAME))
            SpikeLog.add("documents: ${items?.size} items from the phone for $callingPackage")
            return@NasTree items ?: throw FileNotFoundException("not on the NAS any more")
        }
        val start = SystemClock.elapsedRealtime()
        nas { list(it, parent.key) }.also {
            SpikeLog.add("documents: ${it.size} items in ${SystemClock.elapsedRealtime() - start} ms for $callingPackage")
            PlayerTrace.note { "the NAS lists \"${parent.id}\": ${it.joinToString(" | ") { item -> if (item.folder) item.name + "/" else item.name }}" }
        }
    }

    private val scan = ScanAhead(
        SharedNas.blocks, tree::listed, { SharedNas.unmetered(context!!) },
        ready = { NasLibrary.store(context!!)?.has(it) == true },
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
        PlayerTrace.call(callingPackage, { "type of \"$documentId\"" }, { it }) {
            noted(documentId, "type", { it }) { find(documentId).mime }
        }

    override fun queryDocument(documentId: String, projection: Array<out String>?): Cursor =
        PlayerTrace.call(callingPackage, { "about \"$documentId\", ${asked(projection)}" }, { "answered" }) {
            noted(documentId, "type", { it.mime }) { find(documentId) }.let { item -> MatrixCursor(projection ?: COLUMNS).apply { add(item) } }
        }

    override fun queryChildDocuments(parentDocumentId: String, projection: Array<out String>?, sortOrder: String?): Cursor =
        PlayerTrace.call(
            callingPackage, { "list \"$parentDocumentId\", ${asked(projection)}" },
            { "${it.count} items ${it.extras?.getString(DocumentsContract.EXTRA_ERROR).orEmpty()}" },
        ) {
            val cursor = MatrixCursor(projection ?: COLUMNS)
            try {
                noted(parentDocumentId, "list", { "${it.size}" }) { tree.children(find(parentDocumentId)) }.forEach { cursor.add(it) }
            } catch (e: IOException) {
                // Shown by Android's file picker.
                cursor.extras = Bundle().apply { putString(DocumentsContract.EXTRA_ERROR, e.message) }
            }
            cursor
        }

    /** Remembers for [ReportActivity] what a player asked. Not what that screen asks itself. */
    private fun <T> noted(id: String, what: String, answer: (T) -> String, work: () -> T): T {
        val player = callingPackage
        if (player == context!!.packageName) return work()
        try {
            return work().also { PlayerCalls.add(player, id, what, answer(it)) }
        } catch (e: IOException) {
            PlayerCalls.add(player, id, what, if (e is FileNotFoundException) "not found" else "failed")
            throw e
        }
    }

    private fun asked(projection: Array<out String>?) = "columns ${projection?.joinToString(",") ?: "by default"}"

    override fun openDocument(documentId: String, mode: String, signal: CancellationSignal?): ParcelFileDescriptor =
        PlayerTrace.call(callingPackage, { "open \"$documentId\", mode $mode" }, { "opened" }) {
            noted(documentId, "open", { "ok" }) { open(documentId, mode) }
        }

    private fun open(documentId: String, mode: String): ParcelFileDescriptor {
        if (mode != "r") throw FileNotFoundException("read only")
        val item = find(documentId)
        if (item.folder) throw FileNotFoundException("not a song")
        if (item.mime.startsWith("image/")) {
            SpikeLog.add("covers: $callingPackage opens folder #${ScanStore.hash(item.id.substringBeforeLast('/'))}, ${item.size} bytes")
            return ParcelFileDescriptor.open(File(item.key), ParcelFileDescriptor.MODE_READ_ONLY)
        }
        val song = item.key
        val caller = callingPackage
        val context = context!!
        SpikeLog.init(context)
        SpikeLog.add("documents: open $song for $callingPackage")
        ShareService.start(context)
        val opening = scan.opened(item)
        val store = NasLibrary.store(context)
        val kept = store?.open(item)
        val reader = RangeReader(SharedNas.http, BLOCK_SIZE, song = song, cache = SharedNas.blocks, kept = kept, log = { SpikeLog.add("documents: $song $it") }) { failed ->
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
                SharedNas.readAt = SystemClock.elapsedRealtime()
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
                    if (e is ChangedException) store?.drop(item)
                    SpikeLog.add("documents: $song failed, ${e::class.simpleName}")
                    throw ErrnoException("read", OsConstants.EIO)
                } finally {
                    val took = SystemClock.elapsedRealtime() - start
                    if (!asked || took > 1000) SpikeLog.add("documents: $song waited $took ms")
                    asked = true
                }
            }

            override fun onRelease() {
                SpikeLog.add("documents: close $song, $bytes bytes read, ${reader.downloaded} downloaded, blocks ${reader.places}, ${reader.remembered} from ${if (kept == null) "memory" else "the phone"}")
                val places = reader.runs().size
                opening.close(reader.downloaded, places)
                if (opening.wasScan(places)) runCatching { store?.scanned(item) }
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

    // -- What the NAS holds, by key: `folders`, `dir/<id>`, `albums`, `album/<name>/<artist>`, `mix`, or a song's id.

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
        cover(id) ?: throw e
    } catch (e: IOException) {
        throw FileNotFoundException(e.message)
    }

    // -- Trial: the cover of a folder, as the file that Musicolet looks for. It is in no listing.

    private val covers = FolderCovers(
        { NasLibrary.covers(context!!) }, SpikeLog::add,
        embedded = { song -> FolderCovers.embeddedIn(fetchBlock(SharedNas.http, nas { it.streamUrl(song) }, 0, BLOCK_SIZE).bytes) },
    ) { method, id, bare -> nas { SharedNas.cover(it, method, id, bare) } }
    private val folderIds = ConcurrentHashMap<String, String>()
    @Volatile private var coversOf = -1

    private fun cover(id: String): NasItem? {
        if (id.substringAfterLast('/') != COVER || !id.startsWith("$FOLDERS_NAME/")) return null
        // Another login, or a new list of songs.
        if (coversOf != NasLibrary.version) {
            coversOf = NasLibrary.version
            covers.forget()
            folderIds.clear()
        }
        val folder = id.substringBeforeLast('/')
        return try {
            val cover = covers.of(folder, { tree.children(tree.find(folder)).filterNot { it.folder } }, { folderId(folder) }) ?: return null
            NasItem(cover.file.path, COVER, cover.mime, size = cover.file.length(), id = id)
        } catch (e: IOException) {
            SpikeLog.add("covers: ${e::class.simpleName}")
            null
        }
    }

    /** The list on the phone has no ids for the folders: found from the top. */
    private fun folderId(path: String): String? {
        if (path == FOLDERS_NAME) return null
        folderIds[path]?.let { return it }
        val parent = path.substringBeforeLast('/')
        val above = if (parent == FOLDERS_NAME) null else folderId(parent) ?: return null
        nas { listFolder(it, above) }.filter { it.folder }.forEach { folderIds["$parent/${it.name}"] = it.key.removePrefix("dir/") }
        return folderIds[path]
    }

    private suspend fun list(dsm: DsmClient, id: String): List<NasItem> = when {
        id == FOLDERS -> listFolder(dsm, null)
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
            page.folders.forEach { add(folder("dir/${it.id}", it.name)) }
            page.songs.forEach { add(fileOf(it)) }
        } while (page.folders.size + page.songs.size > 0 && size < page.total.toInt())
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

    private companion object {
        const val ROOT = "root"
        const val FOLDERS_NAME = "Dossiers"
        const val COVER = "folder.jpg"
        const val FOLDERS = "folders"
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
