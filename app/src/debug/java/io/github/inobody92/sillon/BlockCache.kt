package io.github.inobody92.sillon

import java.io.InterruptedIOException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException

/** A part of a song, and the size of the whole file. */
class Block(val bytes: ByteArray, val total: Long)

/**
 * The blocks read last, in memory only: a player opens the same song several times in a row, for its tags, its cover
 * and to play it. Holds [maxBytes] at most and forgets the least used first, or what is older than [keepMs]: the file
 * may change on the NAS.
 */
class BlockCache(private val maxBytes: Long, private val keepMs: Long, private val now: () -> Long) {
    private data class Key(val song: String, val index: Long)
    private class Kept(val block: Block, val at: Long)

    private val kept = LinkedHashMap<Key, Kept>(16, 0.75f, true) // Least used first.
    private val coming = HashMap<Key, CompletableFuture<Block>>()
    private var bytes = 0L

    /** The block kept, or the one that another opening of the song is fetching, or else what [fetch] gives. */
    fun get(song: String, index: Long, fetch: () -> Block): Block {
        val key = Key(song, index)
        val mine = CompletableFuture<Block>()
        while (true) {
            val other = synchronized(this) {
                kept[key]?.let { if (now() - it.at < keepMs) return it.block else drop(key) }
                coming[key].also { if (it == null) coming[key] = mine }
            } ?: break
            try {
                return other.get()
            } catch (e: ExecutionException) {
                // That opening gave up, maybe because it was closed. Its turn is over: try here.
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                throw InterruptedIOException()
            }
        }
        try {
            val block = fetch()
            synchronized(this) { if (coming.remove(key, mine)) keep(key, block) }
            mine.complete(block)
            return block
        } catch (e: Throwable) {
            synchronized(this) { coming.remove(key, mine) }
            mine.completeExceptionally(e)
            throw e
        }
    }

    /** For another NAS: the same ids are other songs there. What is on its way is not kept either. */
    @Synchronized
    fun clear() {
        kept.clear()
        coming.clear()
        bytes = 0
    }

    private fun keep(key: Key, block: Block) {
        drop(key)
        kept[key] = Kept(block, now())
        bytes += block.bytes.size
        while (bytes > maxBytes) drop(kept.keys.first())
    }

    private fun drop(key: Key) {
        kept.remove(key)?.let { bytes -= it.block.bytes.size }
    }
}
