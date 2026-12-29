package tv.reelbridge

import org.videolan.libvlc.MediaPlayer
import org.videolan.libvlc.interfaces.IMedia
import java.io.File
import java.io.IOException

/** An embedded stream ID is stable for one file; external streams must be attached on each replay. */
internal class PlayerSubtitles(private val cache: File) {
    private var selected: Int? = null
    private data class External(val file: File, val name: String)
    private val imported = mutableMapOf<Int, External>()
    private var external: External? = null
    private var awaitingId = false
    var tenths = 0
        private set

    fun label(track: MediaPlayer.TrackDescription): String =
        imported[track.id]?.name ?: track.name ?: "字幕 ${track.id}"

    fun current(player: MediaPlayer): String {
        external?.let { return it.name }
        val id = player.spuTrack
        if (id < 0) return "关闭"
        return player.spuTracks?.firstOrNull { it.id == id }?.let(::label) ?: "字幕 $id"
    }

    fun select(player: MediaPlayer, id: Int): Boolean {
        if (!player.setSpuTrack(id) && player.spuTrack != id) return false
        external = imported[id]
        selected = id.takeIf { external == null }
        awaitingId = false
        applyDelay(player, tenths)
        return true
    }

    fun applyDelay(player: MediaPlayer, value: Int): Boolean {
        if (!player.setSpuDelay(PlayerRules.delayMicros(value))) return false
        tenths = value
        return true
    }

    fun restore(player: MediaPlayer): Boolean {
        imported.clear()
        val subtitle = external
        if (subtitle != null) {
            if (!add(player, subtitle.file)) return false
            awaitingId = true
        } else {
            // Some demuxers publish subtitle tracks shortly after the Playing event.
            selected?.let { player.setSpuTrack(it) }
        }
        return tenths == 0 || applyDelay(player, tenths)
    }

    fun tracksChanged(player: MediaPlayer, event: MediaPlayer.Event) {
        if (event.esChangedType != IMedia.Track.Type.Text) return
        if (awaitingId && event.type == MediaPlayer.Event.ESAdded) {
            external?.let { imported[event.esChangedID] = it }
            awaitingId = false
        }
        if (external == null) {
            selected?.let { id ->
                if (id != player.spuTrack && (id < 0 || player.spuTracks?.any { it.id == id } == true)) {
                    player.setSpuTrack(id)
                }
            }
        }
        if (tenths != 0 && player.spuDelay != PlayerRules.delayMicros(tenths)) {
            applyDelay(player, tenths)
        }
    }

    fun attach(player: MediaPlayer, file: File, name: String): Boolean {
        if (!add(player, file)) return false
        selected = null
        external = External(file, name)
        awaitingId = true
        applyDelay(player, tenths)
        return true
    }

    private fun add(player: MediaPlayer, file: File) =
        player.addSlave(IMedia.Slave.Type.Subtitle, file.absolutePath, true)

    /** Worker only. Never use a user-controlled path component as a local filename. */
    fun download(remote: RemoteFile): File {
        val bytes = Remote.read(remote, 8 * 1024 * 1024)
        if (bytes.isEmpty()) throw RemoteProblem("字幕文件为空，请选择其他文件。")
        val ext = remote.name.substringAfterLast('.', "").lowercase()
        require(ext.matches(Regex("[a-z0-9]{1,10}")))
        val output = PlayerRules.subtitleBytes(bytes, ext)
        try {
            if (!cache.isDirectory && !cache.mkdirs()) throw IOException()
            return File.createTempFile("captions-", ".$ext", cache).also { it.writeBytes(output) }
        } catch (_: IOException) {
            throw RemoteProblem("无法在电视上缓存字幕，请检查存储空间后重试。")
        }
    }
}
