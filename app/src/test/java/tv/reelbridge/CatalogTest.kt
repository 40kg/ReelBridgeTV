package tv.reelbridge

import org.junit.Assert.*
import org.junit.Test

class CatalogTest {
    private fun file(n: String, dir: Boolean = false) = RemoteFile("RBT_demo", n, n, dir)
    @Test fun mixedQueue() {
        val entries = listOf("第10集.MKV","第3集.ASS","第2集.mp4","第3集.Flac","笔记.txt").map { file(it) } + file("片花.mp4",true)
        val sorted = sortedFiles(entries)
        assertTrue(sorted.first().directory)
        assertEquals(listOf("第2集.mp4","第3集.Flac","第10集.MKV"), sorted.filter { it.isMedia }.map { it.name })
        assertEquals("第3集.ASS", sorted.single { it.isSubtitle }.name)
        assertFalse(file("a.mkv.zip").isVideo)
    }
    @Test fun numericOrderingDoesNotOverflow() {
        assertTrue(naturalCompare("A12", "a12345678901234567890123") < 0)
        assertTrue(naturalCompare("v002.mkv","v10.mkv") < 0)
        assertEquals(0, naturalCompare("演出","演出"))
    }
}
