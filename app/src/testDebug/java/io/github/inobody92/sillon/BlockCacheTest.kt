package io.github.inobody92.sillon

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

class BlockCacheTest {
    private var time = 0L
    private val cache = BlockCache(maxBytes = 300, keepMs = 1000) { time }
    private val fetched = mutableListOf<Long>()

    private fun read(index: Long, song: String = "music_1") = cache.get(song, index) { fetched += index; Block(ByteArray(100), 1000) }

    @Test fun `forgets the least used first, past its size`() {
        for (index in listOf(1L, 2L, 3L, 1L, 4L)) read(index) // 4 takes the place of 2.
        assertEquals(listOf(1L, 2L, 3L, 4L), fetched)
        for (index in listOf(1L, 3L, 4L, 2L)) read(index)
        assertEquals(listOf(1L, 2L, 3L, 4L, 2L), fetched)
    }

    @Test fun `forgets what is old, and everything for another NAS`() {
        read(1)
        time = 999
        read(1)
        time = 1000
        read(1)
        cache.clear()
        read(1)
        assertEquals(listOf(1L, 1L, 1L), fetched)
    }

    @Test fun `openings at the same time fetch once`() {
        val started = CountDownLatch(1)
        val count = AtomicInteger()
        val pool = Executors.newFixedThreadPool(4)
        val all = List(4) { pool.submit<Block> { cache.get("music_1", 0) { count.incrementAndGet(); started.await(); Block(ByteArray(10), 10) } } }
        Thread.sleep(100)
        started.countDown()
        assertEquals(1, all.map { it.get() }.toSet().size)
        assertEquals(1, count.get())
        pool.shutdown()
    }

    @Test fun `an opening that gives up leaves its turn to another`() {
        val waiting = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(2)
        val first = pool.submit<Block> { cache.get("music_1", 0) { waiting.await(); throw IOException("closed") } }
        Thread.sleep(50)
        val second = pool.submit<Block> { read(0) }
        Thread.sleep(50)
        waiting.countDown()
        assertThrows(Exception::class.java) { first.get() }
        assertEquals(100, second.get().bytes.size)
        assertEquals(listOf(0L), fetched)
        pool.shutdown()
    }

    @Test fun `what is on its way for the last NAS is not kept`() {
        cache.get("music_1", 0) { cache.clear(); Block(ByteArray(100), 1000) }
        read(0)
        assertEquals(listOf(0L), fetched)
    }
}
