package io.github.inobody92.sillon

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.FileNotFoundException

class NasTreeTest {
    private val nas = mutableMapOf(
        "root" to listOf(dir("folders", "Dossiers")),
        "folders" to listOf(dir("dir_1", "()Mix"), dir("dir_2", "AC/DC")),
        "dir_1" to listOf(song("music_1", "a.mp3"), song("music_2", "a.mp3"), song("music_3", "50% [live].flac")),
        "dir_2" to emptyList(),
    )
    private val asked = mutableListOf<String>()
    private var time = 0L

    private fun dir(key: String, name: String) = NasItem(key, name, "dir", folder = true)
    private fun song(key: String, name: String) = NasItem(key, name, "audio/mpeg")
    private fun tree() = NasTree(dir("root", "NAS").copy(id = "root"), 1000, { time }) { asked += it.key; nas.getValue(it.key) }

    @Test fun `ids are the path, with the extension`() {
        val tree = tree()
        val folders = tree.children(tree.find("Dossiers"))
        assertEquals(listOf("Dossiers/()Mix", "Dossiers/AC-DC"), folders.map { it.id })
        assertEquals(
            listOf("Dossiers/()Mix/a.mp3", "Dossiers/()Mix/a (2).mp3", "Dossiers/()Mix/50% [live].flac"),
            tree.children(folders[0]).map { it.id },
        )
    }

    @Test fun `finds an id again after a restart`() {
        assertEquals("music_2", tree().find("Dossiers/()Mix/a (2).mp3").key)
        assertEquals(listOf("root", "folders", "dir_1"), asked)
    }

    @Test fun `opening a known song asks for no listing, and an old one is listed again`() {
        val tree = tree()
        tree.find("Dossiers/()Mix/a.mp3")
        asked.clear()
        time = 5000
        assertEquals("music_1", tree.find("Dossiers/()Mix/a.mp3").key)
        assertEquals(emptyList<String>(), asked)
        nas["dir_1"] = listOf(song("music_9", "a.mp3"))
        tree.children(tree.find("Dossiers/()Mix"))
        assertEquals("music_9", tree.find("Dossiers/()Mix/a.mp3").key)
    }

    @Test fun `a folder contains what is under it, not its neighbours`() {
        val tree = tree()
        val mix = "Dossiers/()Mix"
        for (inside in listOf(mix, "$mix/a.mp3", "$mix/Live (2004)/b.mp3")) assertTrue(inside, tree.contains(mix, inside))
        for (outside in listOf("Dossiers/Chemical Brothers", "Dossiers/()Mix 2", "Dossiers/()Mix 2/a.mp3", "Dossiers/()Mi", "Dossiers", "root")) {
            assertFalse(outside, tree.contains(mix, outside))
        }
        assertFalse(tree.contains("Dossiers/Chemical Brothers", mix))
        assertTrue(tree.contains("root", mix))
        assertTrue(tree.contains("Dossiers", mix))
    }

    @Test fun `says so when a song is gone`() {
        assertThrows(FileNotFoundException::class.java) { tree().find("Dossiers/()Mix/b.mp3") }
        assertThrows(FileNotFoundException::class.java) { tree().find("dir/dir_378") }
    }
}
