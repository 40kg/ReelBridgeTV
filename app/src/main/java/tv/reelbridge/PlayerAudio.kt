package tv.reelbridge

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import org.videolan.libvlc.MediaPlayer

/** Use the media stream and leave the system's volume, mute and device routing alone. */
internal class PlayerAudio(context: Context, onChange: (Int) -> Unit) {
    private val manager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private var requested = false
    private var held = false
    private val listener = AudioManager.OnAudioFocusChangeListener { change ->
        if (requested) {
            held = change == AudioManager.AUDIOFOCUS_GAIN
            if (change == AudioManager.AUDIOFOCUS_LOSS) release()
            onChange(change)
        }
    }
    private val request = if (Build.VERSION.SDK_INT >= 26) {
        AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                .build())
            .setWillPauseWhenDucked(true)
            .setOnAudioFocusChangeListener(listener)
            .build()
    } else null

    @Suppress("DEPRECATION")
    fun acquire(): Boolean {
        if (held) return true
        val result = if (Build.VERSION.SDK_INT >= 26) manager.requestAudioFocus(checkNotNull(request))
            else manager.requestAudioFocus(listener, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN)
        held = result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        if (held) requested = true
        return held
    }

    @Suppress("DEPRECATION")
    fun release() {
        if (!requested) return
        requested = false
        held = false
        if (Build.VERSION.SDK_INT >= 26) manager.abandonAudioFocusRequest(checkNotNull(request))
        else manager.abandonAudioFocus(listener)
    }

    fun muted() = manager.isStreamMute(AudioManager.STREAM_MUSIC) ||
        manager.getStreamVolume(AudioManager.STREAM_MUSIC) == 0

    // Configure the output before play. OpenSL ES in our VLC build mixes to 16-bit
    // stereo, including sources which AudioTrack would send as single-channel PCM.
    fun configure(player: MediaPlayer, preferred: AudioOutput): AudioOutput {
        for (output in listOf(preferred, preferred.other())) {
            if (!player.setAudioOutput(output.module)) continue
            if (output == AudioOutput.SYSTEM) {
                player.setAudioDigitalOutputEnabled(false)
                player.setAudioOutputDevice("stereo")
            }
            return output
        }
        throw IllegalStateException("No supported audio output")
    }
}
