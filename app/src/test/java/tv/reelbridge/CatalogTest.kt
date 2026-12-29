package tv.reelbridge

import org.junit.Assert.*
import org.junit.Test

class CatalogTest {
    private fun file(n: String, dir: Boolean = false) = RemoteFile("RBT_demo", n, n, dir)
    @Test fun mixedQueue() {
        val entries = listOf("第10集.MKV","第3集.ASS","第2集.mp4","第3集.Flac","笔记.txt","工具.ApK").map { file(it) } + file("片花.mp4",true)
        val sorted = sortedFiles(entries)
        assertTrue(sorted.first().directory)
        assertEquals(listOf("第2集.mp4","第3集.Flac","第10集.MKV"), sorted.filter { it.isMedia }.map { it.name })
        assertEquals("第3集.ASS", sorted.single { it.isSubtitle }.name)
        assertFalse(file("a.mkv.zip").isVideo)
    }
    @Test fun apkClassificationAndDefaultVisibility() {
        for (name in listOf("安装包.apk", "App.APK", "TV.v2.aPk")) {
            val apk = file(name)
            assertTrue(apk.isApk)
            assertTrue(apk.visibleByDefault)
            assertFalse(apk.isMedia)
            assertFalse(apk.isSubtitle)
        }
        for (name in listOf(".apk", "App.apks", "App.xapk", "App.apkm", "App.apk.zip", "字幕.srt", "笔记.txt")) {
            assertFalse(file(name).isApk)
            assertFalse(file(name).visibleByDefault)
        }
        val folder = file("目录.apk", true)
        assertTrue(folder.visibleByDefault)
        assertFalse(folder.isApk)
        assertTrue(file("短片.mkv").visibleByDefault)
        assertTrue(file("音乐.mp3").visibleByDefault)
    }
    @Test fun numericOrderingDoesNotOverflow() {
        assertTrue(naturalCompare("A12", "a12345678901234567890123") < 0)
        assertTrue(naturalCompare("v002.mkv","v10.mkv") < 0)
        assertEquals(0, naturalCompare("演出","演出"))
    }
}
