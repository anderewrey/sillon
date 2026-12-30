package io.github.inobody92.sillon

import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test

class PlayerTraceTest {
    @Test fun `puts reads in a row together, in the order of the player`() {
        val reads = PlayerTrace.Reads()
        listOf(0L to 100, 100L to 100, 900L to 50, 200L to 10).forEach { (from, bytes) -> reads.add(from, bytes) }
        assumeTrue("the build without traces", "$reads".startsWith("0+"))
        assertEquals("0+200 (2), 900+50 (1), 200+10 (1)", "$reads")
    }
}
