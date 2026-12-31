package io.github.inobody92.sillon

import java.io.IOException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Downloads ahead, for every song that a player has not scanned yet, the parts that a scan reads: the start with the tags
 * and the cover, and four places of the sound (Musicolet, 1605 songs watched). What is done stays done: it can be stopped
 * at any time.
 *
 * [fetch] gives a part of a song. [busy] tells that a player reads from the NAS: it goes first.
 */
class ScanSync(
    private val store: ScanStore,
    private val limit: () -> Long,
    private val busy: () -> Boolean,
    private val log: (String) -> Unit = {},
    private val threads: Int = 4,
    private val pauseMs: Long = 1000,
    private val fetch: (song: String, from: Long, to: Long) -> Block,
) {
    enum class End { DONE, FULL, STOPPED, FAILED }

    @Volatile private var stopped = false

    /** A player is reading, so nothing is downloaded for now. */
    @Volatile var waiting = false
        private set

    fun stop() {
        stopped = true
    }

    /** Returns once every song of [songs] was tried, or when it cannot go on: no room, or no answer any more. */
    fun run(songs: List<NasItem>): End {
        val todo = songs.filter(store::wants)
        // The longer parts spare a scan more requests, when there is room for them all.
        val sound = if (store.used + todo.size * LONG_SONG <= limit()) LONG else SHORT
        val next = AtomicInteger()
        val lost = AtomicInteger() // In a row.
        val full = AtomicBoolean()
        val pool = Executors.newFixedThreadPool(threads) { Thread(it, "nas-sync").apply { isDaemon = true } }
        repeat(threads) {
            pool.execute {
                while (!stopped && !full.get() && lost.get() < MAX_LOST) {
                    if (busy()) {
                        waiting = true
                        Thread.sleep(pauseMs)
                        continue
                    }
                    waiting = false
                    val song = todo.getOrNull(next.getAndIncrement()) ?: break
                    if (!store.wants(song)) continue // Scanned meanwhile.
                    if (!store.room(MARGIN, limit())) {
                        full.set(true)
                        break
                    }
                    try {
                        prepare(song, sound)
                        lost.set(0)
                    } catch (e: Exception) {
                        // The kind only: a message can quote the URL, which carries the session.
                        log("sync: ${song.key} failed, ${e::class.simpleName}")
                        lost.incrementAndGet()
                    }
                }
            }
        }
        pool.shutdown()
        pool.awaitTermination(Long.MAX_VALUE, TimeUnit.DAYS)
        waiting = false
        return when {
            stopped -> End.STOPPED
            full.get() -> End.FULL
            lost.get() >= MAX_LOST -> End.FAILED
            else -> End.DONE
        }
    }

    private fun prepare(song: NasItem, sound: Int) {
        val start = fetch(song.key, 0, FIRST - 1L)
        val pieces = mutableListOf(Piece(0, start.bytes))
        for (range in rest(start, sound)) {
            if (stopped) return
            val block = fetch(song.key, range.first, range.last)
            if (block.total != start.total) throw IOException("changed")
            pieces += Piece(range.first, block.bytes)
        }
        store.add(song, start.total, join(pieces))
    }

    companion object {
        private const val FIRST = 128 * 1024
        private const val PAGE = 4096L
        private const val AFTER_TAG = 24 * 1024L
        private const val MAX_TAG = 2 * 1024 * 1024L
        private const val SHORT = 44 * 1024
        private const val LONG = 108 * 1024
        private const val LONG_SONG = 600 * 1024L
        private const val SHORT_SONG = 340 * 1024L
        private const val MARGIN = 3 * 1024 * 1024L // One song with a big cover.
        private const val MAX_LOST = 12

        /** About what [songs] more take on disk, given the room: measured on 1605 songs. */
        fun estimate(songs: Int, used: Long, limit: Long) = songs * (if (used + songs * LONG_SONG <= limit) LONG_SONG else SHORT_SONG)

        /** The parts to fetch once the [start] is there, without going over it. [sound] is the length of each one after the tag. */
        fun rest(start: Block, sound: Int): List<LongRange> {
            val total = start.total
            val tag = ScanAhead.tagSize(start.bytes).takeIf { it < total } ?: 0
            var from = start.bytes.size.toLong()
            val ranges = mutableListOf<LongRange>()
            fun add(first: Long, end: Long) {
                val range = maxOf(first, from)..minOf(end, total) - 1
                if (range.isEmpty()) return
                ranges += range
                from = range.last + 1
            }
            if (tag > 0) add(0, minOf(tag, MAX_TAG) + AFTER_TAG)
            for (part in 1..4) {
                val at = (tag + (total - tag) * part / 5) / PAGE * PAGE
                add(at - PAGE, at + sound)
            }
            return ranges
        }

        /** Those that touch as one: a read may lie over two. */
        fun join(pieces: List<Piece>): List<Piece> {
            val joined = mutableListOf<MutableList<Piece>>()
            for (piece in pieces) {
                val last = joined.lastOrNull()?.last()
                if (last != null && last.at + last.bytes.size == piece.at) joined.last() += piece else joined += mutableListOf(piece)
            }
            return joined.map { parts ->
                val bytes = ByteArray(parts.sumOf { it.bytes.size })
                var at = 0
                for (part in parts) { part.bytes.copyInto(bytes, at); at += part.bytes.size }
                Piece(parts[0].at, bytes)
            }
        }
    }
}
