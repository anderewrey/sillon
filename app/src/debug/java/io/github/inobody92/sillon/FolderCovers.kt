package io.github.inobody92.sillon

import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask

/** What Audio Station answers when asked for a cover. */
class CoverReply(val status: Int, val type: String, val bytes: ByteArray) {
    val hash by lazy { ScanStore.hash(bytes) }

    /** From the bytes: DSM may label an error as it likes. */
    val mime = when {
        status != 200 || bytes.size < 4 -> null
        bytes[0] == 0xff.toByte() && bytes[1] == 0xd8.toByte() -> "image/jpeg"
        bytes[0] == 0x89.toByte() && bytes[1] == 'P'.code.toByte() -> "image/png"
        else -> null
    }

    override fun toString() = "$status ${type.substringBefore(';')} ${bytes.size} bytes" + if (mime != null) " #$hash" else ""
}

/**
 * Trial: the image of a folder, which Audio Station does not list, asked for as the cover of its songs or of the folder.
 * Kept in [dir]. A player asks for `folder.jpg` by name, so nothing is asked of the NAS before that.
 *
 * Songs of a folder may have covers of their own: theirs is the folder's only if they all have the same one.
 */
class FolderCovers(
    private val dir: () -> File?,
    private val log: (String) -> Unit,
    /** Whether a song has a cover of its own in its file, for the log: then the answer does not come from the folder. */
    private val embedded: (id: String) -> String = { "" },
    private val now: () -> Long = System::currentTimeMillis,
    /** [method] and id. With [bare], as in the first capture, where DSM may answer with an image of its own. */
    private val ask: (method: String, id: String, bare: Boolean) -> CoverReply,
) {
    class Cover(val file: File, val mime: String)

    private class Look(val task: FutureTask<Cover?>, val at: Long)

    private val found = ConcurrentHashMap<String, Look>()
    @Volatile private var logged = 0

    // The image DSM gives for want of a cover.
    @Volatile private var standIn: String? = null

    fun forget() = found.clear()

    /** Null if there is none. [folder] is its path, [folderId] its id for Audio Station. */
    fun of(folder: String, songs: () -> List<NasItem>, folderId: () -> String?): Cover? {
        // The image may be added or replaced on the NAS.
        found[folder]?.let { if (now() - it.at > KEEP_MS) found.remove(folder, it) }
        val mine = Look(FutureTask { look(folder, songs(), folderId) }, now())
        val task = found.putIfAbsent(folder, mine) ?: mine.also { it.task.run() }
        return try {
            task.task.get()
        } catch (e: ExecutionException) {
            found.remove(folder, task) // Maybe the network: asked again next time.
            throw e.cause as? IOException ?: IOException(e.cause?.let { it::class.simpleName })
        }
    }

    private fun look(folder: String, songs: List<NasItem>, folderId: () -> String?): Cover? {
        val home = dir() ?: return null
        val name = ScanStore.hash(folder)
        for ((mime, extension) in KINDS) File(home, "$name.$extension").let { if (it.length() > 0 && now() - it.lastModified() in 0..KEEP_FILE_MS) return Cover(it, mime) }
        if (songs.isEmpty()) return null
        if (standIn == null) standIn = ask("getsongcover", "music_999999999", true).let {
            log("covers: a song that does not exist: $it")
            if (it.mime == null) "" else it.hash
        }
        val asked = listOf(songs.first(), songs[songs.size / 2], songs.last()).distinctBy { it.key }.map { it.key }
        val answers = asked.map { ask("getsongcover", it, false) }
        val covers = answers.map { it.takeIf { it.mime != null && it.hash != standIn } }
        val shared = covers[0]?.takeIf { first -> covers.all { it?.hash == first.hash } }
        var ofFolder: CoverReply? = null
        val detail = synchronized(this) { logged++ } < DETAILED
        if (shared == null && covers.all { it == null } || detail) ofFolder = folderId()?.let { ask("getfoldercover", it, false) }
        val best = ofFolder?.takeIf { it.mime != null && it.hash != standIn } ?: shared
        log("covers: folder #$name, songs ${asked.zip(answers).joinToString { (song, answer) -> "$song: $answer" }}; folder: ${ofFolder ?: "not asked"}; shown: ${best?.let { "#" + it.hash } ?: "nothing"}")
        if (detail) {
            log("covers: folder #$name, in the files: ${asked.joinToString { "$it ${runCatching { embedded(it) }.getOrDefault("not read")}" }}")
            // To learn what the parameters change.
            log("covers: folder #$name, plain answers, song: ${ask("getsongcover", asked[0], true)}; folder: ${folderId()?.let { ask("getfoldercover", it, true) } ?: "no id"}")
        }
        for (extension in KINDS.values) File(home, "$name.$extension").delete()
        if (best == null) return null
        home.mkdirs()
        val new = File(home, "$name.new")
        new.writeBytes(best.bytes)
        val file = File(home, "$name.${KINDS.getValue(best.mime!!)}")
        if (!new.renameTo(file)) throw FileNotFoundException("not saved")
        return Cover(file, best.mime)
    }

    companion object {
        /** Tells if an MP3 that begins with [start] holds an image in its tag. */
        fun embeddedIn(start: ByteArray): String {
            val size = ScanAhead.tagSize(start)
            if (size == 0L) return "has no ID3 tag at its start"
            val tag = String(start, 0, minOf(size, start.size.toLong()).toInt(), Charsets.ISO_8859_1)
            // Named PIC in the oldest version of the tags.
            val image = "APIC" in tag || start[3] == 2.toByte() && "PIC" in tag
            return if (image) "has a cover" else if (size > start.size) "has no cover in its first ${start.size / 1024} KB" else "has no cover"
        }

        private val KINDS = mapOf("image/jpeg" to "jpg", "image/png" to "png")
        private const val KEEP_MS = 5 * 60_000L
        private const val KEEP_FILE_MS = 24 * 3_600_000L
        private const val DETAILED = 10
    }
}
