package io.github.inobody92.sillon

import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import java.util.TreeMap
import java.util.TreeSet
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.FutureTask
import java.util.concurrent.atomic.AtomicLong

/**
 * Reads a song at any position, in blocks asked for one by one: a block that fails is asked for again, at the address
 * and with the session found then, so a player never sees the change.
 *
 * Reads up to [ahead] blocks ahead, but only once a player reads on: one that scans the tags of a song reads a few
 * places of it, and the blocks between would be downloaded for nothing. Blocks are small for the same reason; several
 * are fetched at once, so that playing stays ahead on a slow network. A block the player waits for never queues behind
 * those read ahead.
 *
 * A block of [song] that [cache] holds is not downloaded again, nor what [kept] holds on disk.
 *
 * [url] gives the URL of the song; it is told when the last one failed. Called from any thread.
 */
class RangeReader(
    private val http: OkHttpClient,
    private val blockSize: Int = 128 * 1024,
    private val ahead: Int = 12,
    private val attempts: Int = 10,
    private val pauseMs: Long = 3000,
    private val song: String = "",
    private val cache: BlockCache = BlockCache(0, 0) { 0 },
    private val kept: ScanStore.Kept? = null,
    private val log: (String) -> Unit = {},
    private val url: (failed: Boolean) -> String,
) : AutoCloseable {
    private val pool = Executors.newFixedThreadPool(4) { Thread(it, "nas-read").apply { isDaemon = true } }
    private val blocks = TreeMap<Long, FutureTask<Block>>()
    @Volatile private var closed = false
    @Volatile private var known: Long = kept?.total ?: -1
    private val received = AtomicLong()

    // The last block read, and how many were read in a row up to it. Guarded by [blocks].
    private var last = -1L
    private var row = 0
    private val asked = TreeSet<Long>()
    private val fetched = HashSet<Long>()

    /** Bytes downloaded so far by this reader, whether they were read or not. */
    val downloaded: Long get() = received.get()

    /** How many of the blocks that were read came from [cache]. */
    val remembered: Int get() = synchronized(blocks) { asked.count { it !in fetched } }

    /** The blocks that were read, for the log: `0-2, 17 of 18`. */
    val places: String get() =
        runs().joinToString { if (it.first == it.last) "${it.first}" else "${it.first}-${it.last}" } + " of ${(known + blockSize - 1) / blockSize}"

    /** The blocks that were read, those in a row together. */
    fun runs(): List<LongRange> = synchronized(blocks) {
        val runs = mutableListOf<LongRange>()
        for (index in asked) {
            if (runs.isNotEmpty() && runs.last().last == index - 1) runs[runs.lastIndex] = runs.last().first..index else runs += index..index
        }
        runs
    }

    /** Size of the file. Asks for its first block if it is not known yet. */
    val size: Long get() = if (known >= 0) known else block(0).total

    /** Fills [data] from [position]. Less than [count] only at the end of the file. */
    fun read(position: Long, count: Int, data: ByteArray): Int {
        val end = minOf(position + count, size)
        var at = position
        if (at < end && kept?.read(at, (end - at).toInt(), data) == true) {
            for (index in at / blockSize..(end - 1) / blockSize) follow(index)
            return (end - at).toInt()
        }
        if (at < end) {
            follow(at / blockSize)
            // A read may lie over two blocks: both at once.
            for (index in at / blockSize + 1..(end - 1) / blockSize) start(index, ahead = true)
        }
        while (at < end) {
            val index = at / blockSize
            follow(index)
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

    /** Notes that block [index] is read: on from the last one, or somewhere else. The system may swap two reads. */
    private fun follow(index: Long) = synchronized(blocks) {
        if (index !in last - 1..last + 1) {
            row = 0
            // What was read ahead for the place left is not needed any more.
            blocks.entries.removeAll { (at, block) -> at != index && block.cancel(true) }
        }
        asked += index
        if (row == 0 || index > last) {
            row++
            last = index
        }
    }

    /** None ahead of the first three blocks in a row, then 2, 4, 8... up to [ahead]. */
    private fun readAhead(index: Long) {
        val count = synchronized(blocks) { if (row < 4) 0 else minOf(ahead, 1 shl minOf(row - 3, 10)) }
        for (next in index + 1..index + count) if (next * blockSize < known) start(next, ahead = true)
    }

    private fun block(index: Long): Block {
        val block = start(index, ahead = false)
        // Here and now, unless a thread of the pool is already at it.
        block.run()
        try {
            return block.get()
        } catch (e: ExecutionException) {
            throw e.cause as? ChangedException ?: IOException(e.cause?.message ?: "read failed")
        }
    }

    private fun start(index: Long, ahead: Boolean): FutureTask<Block> = synchronized(blocks) {
        if (closed) throw IOException("closed")
        blocks[index]?.let { return it }
        val block = FutureTask { cache.get(song, index) { fetch(index) }.also {
            // Nothing of the two files must mix: the player opens the song again.
            if (kept != null && it.total != kept.total) throw ChangedException()
            known = it.total
        } }
        blocks[index] = block
        while (blocks.size > this.ahead + 4) {
            val far = if (index - blocks.firstKey() > blocks.lastKey() - index) blocks.firstKey() else blocks.lastKey()
            blocks.remove(far)?.cancel(true)
        }
        if (ahead) pool.execute(block)
        block
    }

    private fun fetch(index: Long): Block {
        var failed = false
        for (attempt in 1..attempts) {
            if (closed) break
            try {
                return fetchBlock(http, url(failed), index, blockSize).also {
                    received.addAndGet(it.bytes.size.toLong())
                    synchronized(blocks) { fetched += index }
                    if (failed) log("read: back at block $index, attempt $attempt")
                }
            } catch (e: IOException) {
                // Not wanted any more. A timeout is of the same kind, but is a failure.
                if (e is InterruptedIOException && e !is SocketTimeoutException && Thread.currentThread().isInterrupted) throw e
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

    override fun close() {
        closed = true
        pool.shutdownNow()
        synchronized(blocks) { blocks.clear() }
        kept?.close()
    }
}

/** Asks once for block [index] of the song at [url]. */
fun fetchBlock(http: OkHttpClient, url: String, index: Long, blockSize: Int) =
    fetchRange(http, url, index * blockSize, (index + 1) * blockSize - 1)

/** Asks once for the bytes [first] to [last] of the song at [url]. Less only at its end. */
fun fetchRange(http: OkHttpClient, url: String, first: Long, last: Long): Block {
    val request = Request.Builder().url(url).header("Range", "bytes=$first-$last").build()
    http.newCall(request).execute().use { response ->
        // An ended session answers 200 with a JSON error.
        if (response.code != 206) throw NotAudioException()
        val total = response.header("Content-Range")?.substringAfterLast('/')?.toLongOrNull() ?: throw NotAudioException()
        val bytes = response.body!!.bytes()
        if (bytes.size.toLong() != minOf(last + 1, total) - first) throw NotAudioException()
        return Block(bytes, total)
    }
}

private class NotAudioException : IOException()

/** The song is not the one whose parts are on disk any more. */
class ChangedException : IOException()
