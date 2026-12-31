package io.github.inobody92.sillon

import io.github.anderewrey.dsmclient.Song
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class CatalogTest {
    @get:Rule val temp = TemporaryFolder()

    private fun song(id: Int, path: String) = Song("music_$id", "Title $id", "Artist", "", "", null, null, 200u, "", path, 5000u)

    private val catalog = Catalog(
        mapOf("/music/B" to "B", "/music/a" to "a", "/music/empty" to "empty"),
        listOf(
            song(1, "/music/B/2.mp3"), song(2, "/music/B/live/x.flac"), song(3, "/music/B/1.mp3"),
            song(4, "/music/top.mp3"), song(5, "/music/a/deep/er/y.ogg"), song(6, "/other/z.mp3"),
        ),
        at = 7,
    )

    private fun names(folder: String) = catalog.children(folder)?.map { if (it.folder) it.name + "/" else it.name }

    @Test fun `builds the folders from the paths`() {
        assertEquals(listOf("a/", "B/", "top.mp3"), names(""))
        assertEquals(listOf("live/", "1.mp3", "2.mp3"), names("/B"))
        assertEquals(listOf("er/"), names("/a/deep"))
        assertEquals("music_5" to "audio/ogg", catalog.children("/a/deep/er")!!.single().run { key to mime })
        assertNull(names("/empty"))
        assertEquals(1, catalog.astray)
    }

    @Test fun `gives the songs in the order of the folders`() =
        assertEquals(listOf("y.ogg", "x.flac", "1.mp3", "2.mp3", "top.mp3"), catalog.files.map { it.name })

    @Test fun `comes back the same from the disk`() {
        val file = temp.root.resolve("songs")
        assertNull(Catalog.load(file))
        catalog.save(file)
        val again = Catalog.load(file)!!
        assertTrue(again.sameAs(catalog))
        assertEquals(7, again.at)
        file.writeBytes(file.readBytes().copyOf(100))
        assertNull(Catalog.load(file))
    }

    @Test fun `ids are those of the listings of the NAS`() {
        val tree = NasTree(NasItem("root", "", "dir", folder = true, id = "root"), 1000, { 0 }) {
            if (it.id == "root") listOf(NasItem("folders", "Dossiers", "dir", folder = true)) else catalog.children(it.id.removePrefix("Dossiers"))!!
        }
        assertEquals("music_2", tree.find("Dossiers/B/live/x.flac").key)
        assertEquals("music_4", tree.find("Dossiers/top.mp3").key)
    }
}
