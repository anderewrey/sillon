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
 * Trial: the image of a folder, which Audio Station does not list, asked for as the folder's cover. Kept in [dir]. A player
 * asks for `folder.jpg` by name, so nothing is asked of the NAS before that.
 *
 * For a folder without an image file, Audio Station may answer with the cover inside one of its songs. Taken as it is:
 * nothing in the answer tells.
 */
class FolderCovers(
    private val dir: () -> File?,
    private val log: (String) -> Unit,
    private val now: () -> Long = System::currentTimeMillis,
    /** The answer for the folder with this id. */
    private val ask: (id: String) -> CoverReply,
) {
    class Cover(val file: File, val mime: String)

    private class Look(val task: FutureTask<Cover?>, val at: Long)

    private val found = ConcurrentHashMap<String, Look>()

    fun forget() = found.clear()

    /** Null if there is none. [folder] is its path, [folderId] its id for Audio Station. */
    fun of(folder: String, folderId: () -> String?): Cover? {
        // The image may be added or replaced on the NAS.
        found[folder]?.let { if (now() - it.at > KEEP_MS) found.remove(folder, it) }
        val mine = Look(FutureTask { look(folder, folderId) }, now())
        val task = found.putIfAbsent(folder, mine) ?: mine.also { it.task.run() }
        return try {
            task.task.get()
        } catch (e: ExecutionException) {
            found.remove(folder, task) // Maybe the network: asked again next time.
            throw e.cause as? IOException ?: IOException(e.cause?.let { it::class.simpleName })
        }
    }

    private fun look(folder: String, folderId: () -> String?): Cover? {
        val home = dir() ?: return null
        val name = ScanStore.hash(folder)
        for ((mime, extension) in KINDS) File(home, "$name.$extension").let { if (it.length() > 0 && now() - it.lastModified() in 0..KEEP_FILE_MS) return Cover(it, mime) }
        val answer = folderId()?.let(ask)
        // No cover: 404, with a page.
        log("covers: folder #$name: ${answer ?: "no id"}")
        for (extension in KINDS.values) File(home, "$name.$extension").delete()
        val mime = answer?.mime ?: return null
        home.mkdirs()
        val new = File(home, "$name.new")
        new.writeBytes(answer.bytes)
        val file = File(home, "$name.${KINDS.getValue(mime)}")
        if (!new.renameTo(file)) throw FileNotFoundException("not saved")
        return Cover(file, mime)
    }

    private companion object {
        val KINDS = mapOf("image/jpeg" to "jpg", "image/png" to "png")
        const val KEEP_MS = 5 * 60_000L
        const val KEEP_FILE_MS = 24 * 3_600_000L
    }
}
