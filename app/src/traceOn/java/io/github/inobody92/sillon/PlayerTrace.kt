package io.github.inobody92.sillon

import android.os.SystemClock

/**
 * SENSITIVE: writes in the log every call a player makes to [NasDocuments], with the real names of folders and files.
 * For trials only. `tracePlayers=false` in gradle.properties compiles `src/traceOff` instead, where none of this
 * exists. Never the password, the OTP, or an address that carries the session.
 */
object PlayerTrace {
    /** Runs [work], then logs who asked for [what], and what came of it. */
    inline fun <T> call(who: String?, what: () -> String, result: (T) -> String = { "" }, work: () -> T): T {
        val start = SystemClock.elapsedRealtime()
        try {
            return work().also { log(who, what(), "${result(it)} in ${SystemClock.elapsedRealtime() - start} ms") }
        } catch (e: Exception) {
            log(who, what(), "${e::class.simpleName} in ${SystemClock.elapsedRealtime() - start} ms")
            throw e
        }
    }

    inline fun note(what: () -> String) = SpikeLog.add("trace: ${what()}")

    fun log(who: String?, what: String, result: String) = SpikeLog.add("trace: ${who ?: "?"} $what -> ${result.trim()}")

    /** What a player reads of one file, in its order: `0+393216 (3), 5111808+120302 (1)`, reads in a row put together. */
    class Reads {
        private class Run(val from: Long, var to: Long, var count: Int)

        private val runs = ArrayList<Run>()

        fun add(from: Long, bytes: Int) {
            val last = runs.lastOrNull()
            if (last != null && last.to == from) {
                last.to += bytes
                last.count++
            } else if (runs.size < MAX_RUNS) {
                runs += Run(from, from + bytes, 1)
            }
        }

        override fun toString() = runs.joinToString { "${it.from}+${it.to - it.from} (${it.count})" } + if (runs.size == MAX_RUNS) "…" else ""
    }

    private const val MAX_RUNS = 200
}
