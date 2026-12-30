package io.github.inobody92.sillon

/** Nothing: see the one of `src/traceOn`. The messages are not even compiled in, since these functions are inlined. */
object PlayerTrace {
    @Suppress("UNUSED_PARAMETER")
    inline fun <T> call(who: String?, what: () -> String, result: (T) -> String = { "" }, work: () -> T): T = work()

    @Suppress("UNUSED_PARAMETER")
    inline fun note(what: () -> String) = Unit

    class Reads {
        @Suppress("UNUSED_PARAMETER")
        fun add(from: Long, bytes: Int) = Unit
    }
}
