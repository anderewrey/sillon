package io.github.inobody92.sillon

/**
 * For the calls that do not go through dsm-client: asks again once, if [check] opened another session. dsm-client alone
 * logs in, and only when the session is over: the same code (105) for a missing permission leads to no login.
 */
suspend fun <T> withSession(sid: () -> String?, check: suspend () -> Unit, code: (T) -> Int?, ask: () -> T): T {
    val used = sid()
    val first = ask()
    if (code(first) !in SESSION_CODES) return first
    check()
    return if (sid() == used) first else ask()
}

/** 105 is what a closed session answers, HTTP 200, for lists, songs and covers. 150: the phone changed network. */
private val SESSION_CODES = setOf(105, 106, 107, 119, 150)
