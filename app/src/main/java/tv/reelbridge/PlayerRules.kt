package tv.reelbridge

import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.util.Locale
import kotlin.math.abs
import kotlin.random.Random

internal enum class AudioOutput(val title: String, val module: String) {
    STEREO("兼容双声道", "opensles"), SYSTEM("系统输出", "android_audiotrack");

    fun other() = if (this == STEREO) SYSTEM else STEREO

    companion object {
        fun saved(name: String?) = entries.firstOrNull { it.name == name } ?: STEREO
    }
}

/** The input queue is the browser's mixed, ordered list. Never sort by type here. */
internal enum class PlayMode(val label: String) {
    REPEAT_ONE("单个循环"), ONCE("单次播放"), IN_ORDER("顺序播放"), REPEAT_ALL("列表循环"), RANDOM("随机播放");

    fun afterEnd(current: Int, count: Int, random: Random = Random.Default): Int? {
        require(current in 0 until count)
        return when (this) {
            REPEAT_ONE -> current
            ONCE -> null
            IN_ORDER -> (current + 1).takeIf { it < count }
            REPEAT_ALL -> (current + 1) % count
            RANDOM -> if (count == 1) current else (current + random.nextInt(1, count)) % count
        }
    }

    companion object {
        fun saved(name: String?): PlayMode = entries.firstOrNull { it.name == name } ?: REPEAT_ONE
    }
}

internal object PlayerRules {
    // Do not infer silence from a quiet soundtrack or an unavailable statistics counter.
    fun outputFailed(decoded: Int, played: Int, lost: Int) =
        decoded >= 20 && played == 0 && lost >= 20

    fun clock(millis: Long): String {
        val seconds = millis.coerceAtLeast(0) / 1000
        val mmss = String.format(Locale.ROOT, "%02d:%02d", (seconds / 60) % 60, seconds % 60)
        return if (seconds >= 3600) "${seconds / 3600}:$mmss" else mmss
    }

    /** VLC expects microseconds. Negative values bring the subtitles forward. */
    fun delayMicros(tenths: Int) = tenths * 100_000L

    fun delayLabel(tenths: Int): String {
        if (tenths == 0) return "同步"
        val n = abs(tenths)
        return (if (tenths < 0) "提前 " else "延后 ") + "${n / 10}.${n % 10} 秒"
    }

    fun seekTarget(position: Long, delta: Long, length: Long): Long =
        (position + delta).coerceIn(0, if (length > 0) length - 1 else Long.MAX_VALUE)

    // Preserve UTF-8, UTF-16 with a BOM, and binary subtitle formats. Older Chinese text
    // subtitles often use GBK; GB18030 accepts that repertoire as well.
    fun subtitleBytes(bytes: ByteArray, extension: String): ByteArray {
        if (extension !in listOf("srt", "ass", "ssa", "vtt")) return bytes
        if (bytes.size >= 2 && (
                (bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte()) ||
                    (bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte())
                )) return bytes
        return try {
            Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes))
            bytes
        } catch (_: CharacterCodingException) {
            bytes.toString(Charset.forName("GB18030")).toByteArray(Charsets.UTF_8)
        }
    }
}
