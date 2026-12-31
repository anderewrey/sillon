package io.github.inobody92.sillon

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SessionRetryTest {
    private var sid = "dead"
    private var checks = 0
    private var asked = 0

    private fun run(code: Int?, renews: Boolean) = runBlocking {
        withSession({ sid }, { checks++; if (renews) sid = "alive" }, { it: String -> if (it == "dead") code else null }) { asked++; sid }
    }

    @Test fun `asks again with the new session`() {
        for (code in listOf(105, 106, 107, 119, 150)) {
            sid = "dead"; checks = 0; asked = 0
            assertEquals("alive", run(code, renews = true))
            assertEquals(1 to 2, checks to asked)
        }
    }

    @Test fun `a missing permission is told, without another try`() {
        assertEquals("dead", run(105, renews = false))
        assertEquals(1 to 1, checks to asked)
    }

    @Test fun `another answer needs no check`() {
        run(null, renews = true)
        run(408, renews = true)
        assertEquals(0 to 2, checks to asked)
    }

    @Test fun `an error in place of an image is not a cover`() =
        assertNull(CoverReply(200, "text/plain", """{"error":{"code":105},"success":false}""".toByteArray()).mime)
}
