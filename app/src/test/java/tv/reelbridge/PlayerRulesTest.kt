package tv.reelbridge

import org.junit.Assert.*
import org.junit.Test
import kotlin.random.Random

class PlayerRulesTest {
    @Test fun defaultAndRestoredModes() {
        assertEquals(PlayMode.REPEAT_ONE, PlayMode.saved(null))
        assertEquals(PlayMode.REPEAT_ONE, PlayMode.saved("unknown"))
        for (mode in PlayMode.entries) assertEquals(mode, PlayMode.saved(mode.name))
    }

    @Test fun modeBoundaries() {
        assertEquals(1, PlayMode.REPEAT_ONE.afterEnd(1, 3))
        assertNull(PlayMode.ONCE.afterEnd(1, 3))
        assertEquals(2, PlayMode.IN_ORDER.afterEnd(1, 3))
        assertNull(PlayMode.IN_ORDER.afterEnd(2, 3))
        assertEquals(0, PlayMode.REPEAT_ALL.afterEnd(2, 3))
        assertEquals(0, PlayMode.RANDOM.afterEnd(0, 1))
        val random = Random(42)
        repeat(100) {
            val index = it % 4
            val next = requireNotNull(PlayMode.RANDOM.afterEnd(index, 4, random))
            assertTrue(next in 0..3 && next != index)
        }
    }

    @Test fun timing() {
        assertEquals(-1_000_000L, PlayerRules.delayMicros(-10))
        assertEquals(100_000L, PlayerRules.delayMicros(1))
        assertEquals("提前 0.1 秒", PlayerRules.delayLabel(-1))
        assertEquals("延后 1.5 秒", PlayerRules.delayLabel(15))
        assertEquals("1:01:05", PlayerRules.clock(3665000))
        assertEquals(0L, PlayerRules.seekTarget(5000, -10000, 60000))
        assertEquals(59999L, PlayerRules.seekTarget(59000, 10000, 60000))
        assertEquals(69000L, PlayerRules.seekTarget(59000, 10000, -1))
    }

    @Test fun chineseAndBinarySubtitles() {
        val text = "第一行字幕"
        val utf8 = text.toByteArray()
        val utf16 = text.toByteArray(Charsets.UTF_16)
        val gbk = text.toByteArray(charset("GBK"))
        val bitmap = byteArrayOf(0x00, 0x00, 0x01, 0xBA.toByte(), 0xA3.toByte())
        assertArrayEquals(utf8, PlayerRules.subtitleBytes(utf8, "vtt"))
        assertArrayEquals(utf8, PlayerRules.subtitleBytes(gbk, "srt"))
        assertArrayEquals(utf16, PlayerRules.subtitleBytes(utf16, "ass"))
        assertArrayEquals(bitmap, PlayerRules.subtitleBytes(bitmap, "sub"))
    }
}
