package io.github.inobody92.sillon

import java.io.FileNotFoundException
import java.util.concurrent.ConcurrentHashMap

/** A folder or a song as [NasDocuments] shows it. [key] is what to ask the NAS for, [id] what the players know. */
data class NasItem(
    val key: String,
    val name: String,
    val mime: String,
    val folder: Boolean = false,
    val size: Long? = null,
    val tags: Map<String, Any?> = emptyMap(),
    val id: String = "",
) {
    /** Names the song in [ScanStore]. Another one when the song changes. */
    val version: String by lazy {
        key + "-" + ScanStore.hash(listOf(name, size, tags["title"], tags["artist"], tags["album"]).joinToString("\n"))
    }
}

/**
 * Names what the NAS holds by its path: `Dossiers/Artist/song.mp3`. A player may show this id, look for the extension
 * in it, or keep it, whatever number Audio Station gives the song later. Finding an id again after a restart lists the
 * folders of its path.
 *
 * What was listed is forgotten when [version] changes.
 */
class NasTree(
    private val root: NasItem,
    private val keepMs: Long,
    private val now: () -> Long,
    private val version: () -> Int = { 0 },
    private val load: (NasItem) -> List<NasItem>,
) {
    private class Listing(val items: List<NasItem>, val at: Long)

    private val listings = ConcurrentHashMap<String, Listing>()

    // Kept for the life of the process, so that playing a song does not wait for a listing.
    private val known = ConcurrentHashMap<String, NasItem>()

    // Of what is in the two above.
    @Volatile private var seen = version()

    fun find(id: String): NasItem {
        if (id == root.id) return root
        check()
        known[id]?.let { return it }
        val parent = id.substringBeforeLast('/', "")
        return children(if (parent.isEmpty()) root else find(parent)).find { it.id == id }
            ?: throw FileNotFoundException("not on the NAS any more")
    }

    /** If [id] is [parent] itself, or in it at any depth. Told by the path alone. */
    fun contains(parent: String, id: String) = parent == root.id || id == parent || id.startsWith("$parent/")

    fun children(parent: NasItem): List<NasItem> {
        check()
        fresh(parent)?.let { return it }
        // One listing at a time: a player asks for a whole folder's songs one by one.
        synchronized(listings) {
            fresh(parent)?.let { return it }
            val items = distinct(load(parent)).map { it.copy(id = if (parent.id == root.id) it.name else "${parent.id}/${it.name}") }
            items.forEach { known[it.id] = it }
            listings[parent.id] = Listing(items, now())
            return items
        }
    }

    /** The last listing of a folder, without asking the NAS. */
    fun listed(id: String): List<NasItem>? = listings[id]?.items

    private fun check() {
        val now = version()
        if (now == seen) return
        synchronized(listings) {
            if (now == seen) return
            listings.clear()
            known.clear()
            seen = now
        }
    }

    private fun fresh(parent: NasItem) = listings[parent.id]?.takeIf { now() - it.at < keepMs }?.items

    /** No slash in a name, and no two alike in a folder. */
    private fun distinct(items: List<NasItem>): List<NasItem> {
        val seen = HashSet<String>()
        return items.map { item ->
            val plain = item.name.replace('/', '-')
            var name = plain
            var n = 2
            while (!seen.add(name)) {
                val dot = if (item.folder) -1 else plain.lastIndexOf('.')
                name = if (dot > 0) "${plain.take(dot)} (${n++})${plain.drop(dot)}" else "$plain (${n++})"
            }
            item.copy(name = name)
        }
    }
}
