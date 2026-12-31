package io.github.inobody92.sillon

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.security.MessageDigest

/** A part of a song, from [at]. */
class Piece(val at: Long, val bytes: ByteArray)

/**
 * The parts of the songs that a player reads to scan them, kept on disk in [dir], one file per song. A song that was
 * scanned is remembered as such: its parts go when their room is needed, or after [keepMs].
 *
 * A song that changes on the NAS (size, name or tags) is another one here.
 */
class ScanStore(private val dir: File, private val keepMs: Long = 24 * 3_600_000L, private val now: () -> Long = System::currentTimeMillis) {
    private class Entry(val size: Long, val scannedAt: Long)

    // By name of file. Guarded by this.
    private val entries = HashMap<String, Entry>()

    /** Bytes on disk. */
    @get:Synchronized
    var used = 0L
        private set

    init {
        dir.mkdirs()
        for (file in dir.listFiles().orEmpty()) {
            val name = file.name.substringBeforeLast('.')
            when (file.extension) {
                DATA -> put(name, Entry(file.length(), entries[name]?.scannedAt ?: 0))
                SCANNED -> put(name, Entry(entries[name]?.size ?: 0, file.lastModified()))
                else -> file.delete() // Interrupted while writing.
            }
        }
    }

    /** Neither here nor scanned already. */
    @Synchronized
    fun wants(song: NasItem) = song.version !in entries

    @Synchronized
    fun wasScanned(song: NasItem) = (entries[song.version]?.scannedAt ?: 0) != 0L

    @Synchronized
    fun has(song: NasItem) = (entries[song.version]?.size ?: 0) > 0

    /** [total] is the size of the whole song. */
    fun add(song: NasItem, total: Long, pieces: List<Piece>) {
        val name = song.version
        val new = File(dir, "$name.new")
        DataOutputStream(new.outputStream().buffered()).use { out ->
            out.writeLong(total)
            out.writeInt(pieces.size)
            for (piece in pieces) {
                out.writeLong(piece.at)
                out.writeInt(piece.bytes.size)
            }
            for (piece in pieces) out.write(piece.bytes)
        }
        synchronized(this) {
            if (!new.renameTo(File(dir, "$name.$DATA"))) throw IOException("not saved")
            put(name, Entry(File(dir, "$name.$DATA").length(), entries[name]?.scannedAt ?: 0))
        }
    }

    /** The parts of a song, to read from; null if there are none. */
    fun open(song: NasItem): Kept? {
        if (!has(song)) return null
        return try {
            Kept(File(dir, "${song.version}.$DATA"))
        } catch (e: IOException) {
            null
        }
    }

    @Synchronized
    fun scanned(song: NasItem) {
        val name = song.version
        val mark = File(dir, "$name.$SCANNED")
        if (!mark.createNewFile()) mark.setLastModified(now())
        put(name, Entry(entries[name]?.size ?: 0, now()))
    }

    /** The song changed on the NAS under the same name. */
    @Synchronized
    fun drop(song: NasItem) = delete(song.version)

    /** Everything is to be prepared again. */
    @Synchronized
    fun forgetScans() {
        for ((name, entry) in entries.toMap()) if (entry.scannedAt != 0L) {
            File(dir, "$name.$SCANNED").delete()
            if (entry.size > 0) put(name, Entry(entry.size, 0)) else entries.remove(name)
        }
    }

    /** Forgets the songs that are not on the NAS any more, and the parts of those scanned long ago. */
    @Synchronized
    fun clean(songs: Collection<NasItem>) {
        val names = songs.mapTo(HashSet(), NasItem::version)
        for ((name, entry) in entries.toMap()) {
            if (name !in names) delete(name) else if (entry.scannedAt != 0L && now() - entry.scannedAt > keepMs) free(name)
        }
    }

    /** Whether [bytes] more stay within [limit], once the parts of songs already scanned are gone. */
    @Synchronized
    fun room(bytes: Long, limit: Long): Boolean {
        if (used + bytes <= limit) return true
        for ((name, _) in entries.filter { it.value.scannedAt != 0L && it.value.size > 0 }.toList().sortedBy { it.second.scannedAt }) {
            free(name)
            if (used + bytes <= limit) return true
        }
        return false
    }

    @Synchronized
    fun clear() {
        dir.deleteRecursively()
        entries.clear()
        used = 0
        dir.mkdirs()
    }

    private fun put(name: String, entry: Entry) {
        used += entry.size - (entries.put(name, entry)?.size ?: 0)
    }

    private fun free(name: String) {
        File(dir, "$name.$DATA").delete()
        put(name, Entry(0, entries.getValue(name).scannedAt))
    }

    private fun delete(name: String) {
        File(dir, "$name.$DATA").delete()
        File(dir, "$name.$SCANNED").delete()
        used -= entries.remove(name)?.size ?: 0
    }

    /** The parts of one song. Read by one thread at a time. */
    class Kept(file: File) : AutoCloseable {
        private class Part(val at: Long, val size: Int, val place: Long)

        private val from = RandomAccessFile(file, "r")
        private val parts: List<Part>

        /** Size of the whole song. */
        val total: Long

        init {
            try {
                val head = DataInputStream(from.channel.let { java.nio.channels.Channels.newInputStream(it) }.buffered())
                total = head.readLong()
                val sizes = List(head.readInt()) { head.readLong() to head.readInt() }
                var place = 12L + sizes.size * 12
                parts = sizes.map { (at, size) -> Part(at, size, place).also { place += size } }
            } catch (e: IOException) {
                from.close()
                throw e
            }
        }

        /** Fills [data] with [count] bytes from [position], or gives false if one of them is not here. */
        fun read(position: Long, count: Int, data: ByteArray): Boolean {
            val part = parts.find { position >= it.at && position + count <= it.at + it.size } ?: return false
            from.seek(part.place + position - part.at)
            from.readFully(data, 0, count)
            return true
        }

        override fun close() = from.close()
    }

    companion object {
        private const val DATA = "part"
        private const val SCANNED = "scanned"

        fun hash(text: String) = hash(text.toByteArray())

        fun hash(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).take(8).joinToString("") { "%02x".format(it) }
    }
}
