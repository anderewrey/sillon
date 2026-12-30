package io.github.inobody92.sillon

import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.util.TreeMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.Future

/**
 * Reads a song at any position, in blocks asked for one by one: a block that fails is asked for again, at the address
 * and with the session found then, so a player never sees the change. Reads a few blocks ahead.
 *
 * [url] gives the URL of the song; it is told when the last one failed. Called from the threads of this reader.
 */
class RangeReader(
    private val http: OkHttpClient,
    private val blockSize: Int = 256 * 1024,
    private val ahead: Int = 6,
    private val attempts: Int = 10,
    private val pauseMs: Long = 3000,
    private val log: (String) -> Unit = {},
    private val url: (failed: Boolean) -> String,
) : AutoCloseable {
    private class Block(val bytes: ByteArray, val total: Long)

    private val pool = Executors.newFixedThreadPool(2) { Thread(it, "nas-read").apply { isDaemon = true } }
    private val blocks = TreeMap<Long, Future<Block>>()
    @Volatile private var closed = false
    @Volatile private var known: Long = -1

    /** Size of the file. Asks for its first block if it is not known yet. */
    val size: Long get() = if (known >= 0) known else block(0).total

    /** Fills [data] from [position]. Less than [count] only at the end of the file. */
    fun read(position: Long, count: Int, data: ByteArray): Int {
        val end = minOf(position + count, size)
        var at = position
        while (at < end) {
            val index = at / blockSize
            val bytes = block(index).bytes
            val from = (at - index * blockSize).toInt()
            val length = minOf(bytes.size - from, (end - at).toInt())
            if (length <= 0) throw IOException("short block")
            bytes.copyInto(data, (at - position).toInt(), from, from + length)
            at += length
        }
        if (at > position) readAhead((at - 1) / blockSize)
        return (at - position).toInt().coerceAtLeast(0)
    }

    private fun readAhead(index: Long) {
        for (next in index + 1..index + ahead) if (next * blockSize < known) start(next)
    }

    private fun block(index: Long): Block {
        val future = start(index)
        try {
            return future.get()
        } catch (e: ExecutionException) {
            throw IOException(e.cause?.message ?: "read failed")
        }
    }

    private fun start(index: Long): Future<Block> = synchronized(blocks) {
        if (closed) throw IOException("closed")
        blocks[index]?.let { return it }
        val future = pool.submit<Block> { fetch(index) }
        blocks[index] = future
        while (blocks.size > ahead + 4) {
            val far = if (index - blocks.firstKey() > blocks.lastKey() - index) blocks.firstKey() else blocks.lastKey()
            blocks.remove(far)?.cancel(true)
        }
        future
    }

    private fun fetch(index: Long): Block {
        var failed = false
        for (attempt in 1..attempts) {
            if (closed) break
            try {
                return fetchOnce(index, failed).also {
                    known = it.total
                    if (failed) log("read: back at block $index, attempt $attempt")
                }
            } catch (e: IOException) {
                // The kind only: a message can quote the URL, which carries the session.
                log("read: block $index, attempt $attempt: ${e::class.simpleName}")
                failed = true
                if (attempt < attempts && !closed) Thread.sleep(if (attempt == 1) 0 else pauseMs)
            }
        }
        // Asked for again when it is needed: this failure may be the one of a block read ahead.
        synchronized(blocks) { blocks.remove(index) }
        throw IOException("no answer")
    }

    private fun fetchOnce(index: Long, failed: Boolean): Block {
        val first = index * blockSize
        val request = Request.Builder().url(url(failed))
            .header("Range", "bytes=$first-${first + blockSize - 1}").build()
        http.newCall(request).execute().use { response ->
            // An ended session answers 200 with a JSON error.
            if (response.code != 206) throw NotAudioException()
            val total = response.header("Content-Range")?.substringAfterLast('/')?.toLongOrNull() ?: throw NotAudioException()
            val bytes = response.body!!.bytes()
            if (bytes.size.toLong() != minOf(blockSize.toLong(), total - first)) throw NotAudioException()
            return Block(bytes, total)
        }
    }

    private class NotAudioException : IOException()

    override fun close() {
        closed = true
        pool.shutdownNow()
        synchronized(blocks) { blocks.clear() }
    }
}
