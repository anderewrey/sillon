package io.github.inobody92.sillon

/** What the players asked of [NasDocuments] last, and what they were told. In memory only, for [ReportActivity]. */
object PlayerCalls {
    class Call(val at: Long, val player: String, val id: String, val what: String, val answer: String)

    private const val MAX = 10_000
    private val calls = ArrayDeque<Call>()

    /** Nothing is known from before. */
    val since = System.currentTimeMillis()

    @Synchronized
    fun add(player: String?, id: String, what: String, answer: String) {
        if (calls.size == MAX) calls.removeFirst()
        calls += Call(System.currentTimeMillis(), player ?: "?", id, what, answer)
    }

    /** About a song or a folder, and what is directly in the folder. Newest first: the last of each kind for each name. */
    @Synchronized
    fun about(id: String): List<Call> = calls.asReversed()
        .filter { it.id == id || it.id.substringBeforeLast('/', "") == id }
        .distinctBy { Triple(it.player, it.id, it.what) }

    @Synchronized
    fun clear() = calls.clear()
}
