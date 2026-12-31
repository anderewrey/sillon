package io.github.inobody92.sillon

import android.content.Context
import android.os.SystemClock
import android.text.format.DateUtils
import android.text.format.Formatter
import io.github.anderewrey.dsmclient.Song
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger

/** What the phone keeps of the NAS of the last login: the list of its songs, and the parts that a scan reads. */
object NasLibrary {
    private const val GB = 1_000_000_000L
    private const val LEFT_FREE = 2 * GB
    private const val PAGE = 1000u
    private const val STALE_MS = 15 * 60_000L
    private const val STALE_METERED_MS = 24 * 3_600_000L // A list is some 4 MB for 7600 songs.
    private const val TRY_MS = 60_000L

    val limits = listOf(2, 4, 6, 8)

    private class Kept(val dir: File, var catalog: Catalog?, val store: ScanStore)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val updating = Mutex()
    private val versions = AtomicInteger()
    private var kept: Kept? = null
    private var triedAt = 0L

    /** Changes with what [catalog] gives. */
    val version get() = versions.get()

    /** The sync that runs now, for the screen. */
    @Volatile var sync: ScanSync? = null
    @Volatile var lastEnd: ScanSync.End? = null

    fun catalog(context: Context): Catalog? = kept(context)?.catalog

    fun store(context: Context): ScanStore? = kept(context)?.store

    /** The images of [FolderCovers]. */
    fun covers(context: Context): File? = kept(context)?.dir?.resolve("covers")

    /** Nothing is loaded before a login. */
    @Synchronized
    private fun kept(context: Context): Kept? {
        kept?.let { return it }
        val nas = SharedNas.saved(context)
        if (nas.isBlank()) return null
        val dir = File(home(context), ScanStore.hash(SharedNas.keyOf(nas)))
        // Of another NAS, or of an account that logged out.
        home(context).listFiles()?.filter { it != dir }?.forEach { it.deleteRecursively() }
        dir.mkdirs()
        val catalog = Catalog.load(File(dir, "songs"))
        if (catalog != null) SpikeLog.add("list: ${catalog.songs.size} songs from the phone")
        return Kept(dir, catalog, ScanStore(File(dir, "scan"))).also {
            kept = it
            versions.incrementAndGet()
        }
    }

    private fun home(context: Context) = File(context.noBackupFilesDir, "nas")

    /** After a login with another account or NAS, or a logout. */
    @Synchronized
    fun forget(context: Context) {
        SyncJob.cancel(context)
        kept = null
        lastEnd = null
        triedAt = 0
        home(context).deleteRecursively()
        versions.incrementAndGet()
    }

    /** Asks the NAS again in the background, if the list is old. */
    fun refresh(context: Context) {
        val app = context.applicationContext
        scope.launch {
            try {
                val old = System.currentTimeMillis() - (catalog(app)?.at ?: 0)
                if (old in 0..if (SharedNas.unmetered(app)) STALE_MS else STALE_METERED_MS) return@launch
                if (!turn()) return@launch
                update(app)
                if (Sync(app).on) SyncJob.start(app, shown = false)
            } catch (e: Exception) {
                SpikeLog.add("list: not updated, ${e::class.simpleName}")
            }
        }
    }

    /** Not again and again when the NAS does not answer. */
    @Synchronized
    private fun turn(): Boolean {
        val now = SystemClock.elapsedRealtime()
        if (triedAt != 0L && now - triedAt < TRY_MS) return false
        triedAt = now
        return true
    }

    suspend fun update(context: Context) = updating.withLock {
        val start = SystemClock.elapsedRealtime()
        val target = kept(context) ?: throw IOException("log in with the DSM spike screen first")
        val dsm = SharedNas.open(context)
        val tops = LinkedHashMap<String, String>()
        var offset = 0u
        do {
            val page = dsm.listFolder(null, offset, PAGE)
            page.folders.forEach { tops[it.path] = it.name }
            val count = (page.folders.size + page.songs.size).toUInt()
            offset += count
        } while (count > 0u && offset < page.total)
        val songs = LinkedHashMap<String, Song>()
        offset = 0u
        do {
            val page = dsm.listAllSongs(offset, PAGE)
            page.songs.forEach { songs[it.id] = Catalog.kept(it) }
            offset += page.songs.size.toUInt()
            // The NAS may be indexing: a part of the list would make players forget the rest.
            if (page.songs.isEmpty() && offset < page.total) throw IOException("incomplete")
        } while (offset < page.total)
        val new = Catalog(tops, songs.values.toList(), System.currentTimeMillis())
        synchronized(this) {
            if (kept !== target) return@withLock // Logged out meanwhile.
            val same = new.sameAs(target.catalog)
            new.save(File(target.dir, "songs"))
            target.catalog = new
            if (!same) versions.incrementAndGet()
            SpikeLog.add(
                "list: ${songs.size} songs from the NAS in ${SystemClock.elapsedRealtime() - start} ms, " +
                    (if (same) "no change" else "changed") + if (new.astray > 0) ", ${new.astray} in no folder" else "",
            )
        }
        target.store.clean(new.files)
    }

    /** What the parts may take on disk: the user's limit, or less when the phone is short of room. */
    fun limit(context: Context): Long {
        val store = store(context) ?: return 0
        return minOf(Sync(context).limitGb * GB, store.used + home(context).usableSpace - LEFT_FREE).coerceAtLeast(0)
    }

    class State(val text: String, val running: Boolean, val left: Int, val songs: Int = 0, val used: Long = 0, val limit: Long = 0)

    /** For the screen and the notification. Looks at every song: not for the main thread. */
    fun state(context: Context): State {
        val catalog = catalog(context) ?: return State(context.getString(R.string.sync_listing), false, 0)
        val store = store(context) ?: return State("", false, 0)
        val songs = catalog.files
        val left = songs.count(store::wants)
        val scanned = songs.count(store::wasScanned)
        val limit = limit(context)
        fun size(bytes: Long) = Formatter.formatShortFileSize(context, bytes)
        val now = sync
        val lines = mutableListOf(
            context.getString(R.string.sync_list, songs.size, DateUtils.getRelativeTimeSpanString(catalog.at).toString()),
        )
        if (now != null || store.used > 0 || scanned > 0) {
            lines += context.getString(R.string.sync_progress, songs.size - left, songs.size, size(store.used), scanned)
        }
        lines += when {
            now != null && now.waiting -> context.getString(R.string.sync_waiting)
            now != null -> context.getString(R.string.sync_running)
            left == 0 -> context.getString(R.string.sync_done)
            lastEnd == ScanSync.End.FULL -> context.getString(R.string.sync_full, size(limit))
            Sync(context).on && lastEnd != ScanSync.End.DONE -> context.getString(R.string.sync_later)
            else -> context.getString(R.string.sync_needs, left, size(minOf(ScanSync.estimate(left, store.used, limit), limit)), size(home(context).usableSpace))
        }
        return State(lines.joinToString("\n"), now != null, left, songs.size, store.used, limit)
    }

    /** The user's choices. */
    class Sync(context: Context) {
        private val prefs = context.applicationContext.getSharedPreferences("sync", Context.MODE_PRIVATE)

        /** Started by the user: new songs are then prepared by themselves. */
        var on: Boolean
            get() = prefs.getBoolean("on", false)
            set(value) = prefs.edit().putBoolean("on", value).apply()

        /** Or on any network, at the user's cost. */
        var wifiOnly: Boolean
            get() = prefs.getBoolean("wifi_only", true)
            set(value) = prefs.edit().putBoolean("wifi_only", value).apply()

        var limitGb: Int
            get() = prefs.getInt("limit_gb", 4)
            set(value) = prefs.edit().putInt("limit_gb", value).apply()
    }
}
