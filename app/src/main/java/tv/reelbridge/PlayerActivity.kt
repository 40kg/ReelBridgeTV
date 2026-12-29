package tv.reelbridge

import android.app.Activity
import android.content.Intent
import android.media.AudioManager
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.KeyEvent
import android.view.View
import android.widget.Toast
import org.videolan.libvlc.LibVLC
import org.videolan.libvlc.Media
import org.videolan.libvlc.MediaPlayer
import org.videolan.libvlc.interfaces.IMedia
import java.io.File
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class PlayerActivity : Activity() {
    private class Session(val files: List<RemoteFile>, var index: Int)

    companion object {
        // Keep even a large directory out of Binder transactions. The browser owns no Activity reference here.
        private var pending: Session? = null

        internal fun launch(activity: Activity, playlist: List<RemoteFile>, index: Int) {
            require(index in playlist.indices)
            pending = Session(playlist.toList(), index)
            activity.startActivity(Intent(activity, PlayerActivity::class.java))
        }
    }

    private lateinit var session: Session
    private val file get() = session.files[session.index]
    private lateinit var chrome: PlayerChrome
    private lateinit var vlc: LibVLC
    private lateinit var audio: PlayerAudio
    private val preferences by lazy { getSharedPreferences("playback", MODE_PRIVATE) }
    private var output = AudioOutput.STEREO
    private var preferredTrack: Int? = null
    private var resumeAfterFocus = false
    private var checkedTrack = false
    private var checkedOutput = false
    private var retriedOutput = false
    private var active: MediaPlayer? = null
    private val worker = Executors.newSingleThreadExecutor()
    // A blocked subtitle read must not delay stopping current audio or starting the next file.
    private val browser = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private val subtitleCache by lazy { File(cacheDir, "sub-${UUID.randomUUID()}") }
    private lateinit var captions: PlayerSubtitles
    private var generation = 0
    private var request = 0
    private var rate = 1f
    private var mode = PlayMode.REPEAT_ONE
    private var software = false
    private var paused = false
    private var menuHold = false
    private var endWhileChoosing = false
    private var ready = false
    private var terminal = false
    private var resumeAt = 0L
    private var quietRestart = false
    private var lastTime = 0L
    private var duration = 0L
    private var playingSince = 0L
    private var hasStream = false
    private var pendingSeek = -1L
    private var lastSeek = 0L
    private var backAction: (() -> Unit)? = null

    private val timeout = Runnable {
        fail(Remote.lastError ?: "等待数据超时。请检查电脑是否休眠、局域网是否稳定，以及 Windows 文件共享是否允许本机访问。")
    }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val queue = lastNonConfigurationInstance as? Session ?: pending
        pending = null
        if (queue == null) {
            Toast.makeText(this, "播放列表已失效，请重新选择文件。", Toast.LENGTH_LONG).show()
            finish()
            return
        }
        session = queue
        captions = PlayerSubtitles(subtitleCache)
        mode = PlayMode.saved(preferences.getString("mode", null))
        output = AudioOutput.saved(preferences.getString("audioOutput", null))
        volumeControlStream = AudioManager.STREAM_MUSIC
        try {
            audio = PlayerAudio(this, ::focusChanged)
            vlc = LibVLC(this, arrayListOf("--quiet", "--no-video-title-show"))
            chrome = PlayerChrome(this)
            setContentView(chrome)
        } catch (_: LinkageError) {
            incompatible()
        } catch (_: RuntimeException) {
            incompatible()
        }
    }

    private fun incompatible() {
        Toast.makeText(this, "播放器启动失败。请确认电视支持本安装包的处理器架构，并尝试重新安装。", Toast.LENGTH_LONG).show()
        finish()
    }

    @Deprecated("Use only for the in-memory media queue on legacy TVs")
    override fun onRetainNonConfigurationInstance(): Any? = if (::session.isInitialized) session else null

    @Suppress("DEPRECATION")
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) window.decorView.systemUiVisibility =
            View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or View.SYSTEM_UI_FLAG_FULLSCREEN or
                View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
    }

    override fun onStart() {
        super.onStart()
        if (!isFinishing && !terminal && ::chrome.isInitialized) {
            open(session.index, resumeAt, paused)
        }
    }

    override fun onStop() {
        if (::chrome.isInitialized) {
            active?.let { player -> resumeAt = player.time.coerceAtLeast(0) }
            if (menuHold || resumeAfterFocus) paused = false
            retire()
            audio.release()
        }
        super.onStop()
    }

    override fun onDestroy() {
        main.removeCallbacksAndMessages(null)
        browser.shutdownNow()
        worker.execute {
            if (::vlc.isInitialized) vlc.release()
            if (::captions.isInitialized) {
                browser.awaitTermination(30, TimeUnit.SECONDS)
                subtitleCache.listFiles()?.forEach { it.delete() }
                subtitleCache.delete()
            }
        }
        worker.shutdown()
        super.onDestroy()
    }

    /** A stale network reply or old EndReached event must never act on the next file. */
    private fun retire() {
        generation++
        resumeAfterFocus = false
        request++
        main.removeCallbacks(timeout)
        chrome.keepScreenOn = false
        ready = false
        menuHold = false
        endWhileChoosing = false
        val previous = active ?: return
        active = null
        previous.setEventListener(null)
        previous.detachViews()
        // Native stop can wait on a socket. Serialize it with preparing the next item off the UI thread.
        worker.execute {
            try {
                previous.stop()
            } finally {
                previous.release()
            }
        }
    }

    private fun open(index: Int, start: Long = 0, startPaused: Boolean = false, replay: Boolean = false) {
        retire()
        dismissMenu()
        if (index != session.index) {
            rate = 1f
            software = false
            preferredTrack = null
            retriedOutput = false
            captions = PlayerSubtitles(subtitleCache)
        }
        session.index = index
        paused = startPaused
        quietRestart = replay
        lastTime = start
        duration = 0
        hasStream = false
        checkedTrack = false
        checkedOutput = false
        playingSince = SystemClock.uptimeMillis()
        pendingSeek = -1L
        resumeAt = start
        terminal = false
        val item = file
        chrome.file(item, index, session.files.size)
        chrome.status(mode, rate, !paused)
        if (!replay) chrome.showBars(stay = true)
        chrome.keepScreenOn = true
        if (!replay) chrome.notify("正在打开文件…", stay = true)
        armTimeout()
        val id = generation
        worker.execute {
            Remote.lastError = null
            val url = runCatching { Remote.url(item) }
            main.post {
                if (id != generation || isFinishing) return@post
                val location = url.getOrElse { fail(Remote.explain(it)); return@post }
                try {
                    if (!audio.acquire()) {
                        fail("电视暂时不允许播放声音。请关闭其他正在播放的应用，再重试。")
                        return@post
                    }
                    val player = MediaPlayer(vlc)
                    active = player
                    output = audio.configure(player, output)
                    if (!item.isAudio) player.attachViews(chrome.surface, null, true, false)
                    player.setEventListener { event ->
                        if (active === player && id == generation && !isFinishing) onEvent(player, event)
                    }
                    val media = Media(vlc, Uri.parse(location))
                    try {
                        // Set this before the decoder helper can insert VLC's 1500 ms default.
                        media.addOption(":network-caching=500")
                        if (item.isAudio) media.addOption(":no-video")
                        media.setHWDecoderEnabled(!software && !item.isAudio, false)
                        media.addOption(":no-sub-autodetect-file")
                        player.setMedia(media)
                    } finally {
                        media.release()
                    }
                    player.play()
                } catch (_: RuntimeException) {
                    fail("无法初始化此媒体。可切换解码方式重试，或返回检查电脑上的文件是否可播放。")
                }
            }
        }
    }

    private fun armTimeout() {
        main.removeCallbacks(timeout)
        main.postDelayed(timeout, 30_000L)
    }

    private fun onEvent(player: MediaPlayer, event: MediaPlayer.Event) {
        if (endWhileChoosing) return
        when (event.type) {
            MediaPlayer.Event.Playing -> {
                armTimeout()
                chrome.notify("")
                val pauseOnStart = !ready && paused
                if (!ready) {
                    ready = true
                    player.setRate(rate)
                    restorePosition(player)
                    if (!captions.restore(player)) toast("字幕恢复失败，请从播放菜单重新选择字幕。")
                    if (!quietRestart && audio.muted()) toast("电视媒体音量为零或已静音，请用遥控器调节音量。")
                }
                if (pauseOnStart || resumeAfterFocus) player.pause() else paused = false
                if (!quietRestart) updateBars()
                quietRestart = false
            }
            MediaPlayer.Event.Paused -> {
                main.removeCallbacks(timeout)
                paused = true
                updateBars()
            }
            MediaPlayer.Event.Buffering -> {
                val buffering = event.buffering < 100f
                if (buffering && !paused && !chrome.menuShown && SystemClock.uptimeMillis() - playingSince > 800L) {
                    chrome.notify("正在缓冲  ${event.buffering.toInt()}%", stay = true)
                } else if (!buffering) {
                    chrome.notify("")
                }
            }
            MediaPlayer.Event.SeekableChanged -> if (ready) restorePosition(player)
            MediaPlayer.Event.TimeChanged -> {
                if (event.timeChanged != lastTime && !paused) armTimeout()
                lastTime = event.timeChanged
                chrome.time(lastTime, duration)
                if (ready && !paused && !chrome.menuShown) checkAudio(player)
                holdNearEnd(player)
            }
            MediaPlayer.Event.LengthChanged -> {
                duration = event.lengthChanged
                chrome.time(lastTime, duration)
            }
            MediaPlayer.Event.ESAdded, MediaPlayer.Event.ESSelected -> {
                if (event.esChangedType == IMedia.Track.Type.Audio || event.esChangedType == IMedia.Track.Type.Video) {
                    hasStream = true
                }
                if (event.esChangedType == IMedia.Track.Type.Audio && event.type == MediaPlayer.Event.ESAdded) {
                    checkedTrack = false
                }
                if (ready) captions.tracksChanged(player, event)
            }
            MediaPlayer.Event.EncounteredError -> fail(Remote.lastError
                ?: "请检查电脑上的文件是否可读。若其他文件可以播放，可能是文件损坏或编码不兼容，可切换解码方式重试。")
            MediaPlayer.Event.EndReached -> {
                val error = Remote.lastError
                // Some demuxers report EndReached instead of an error on a truncated network stream.
                // The player can already have cleared its native time and length at this point.
                val incomplete = duration <= 0 || lastTime + 3000 < duration
                when {
                    !ready || (!hasStream && lastTime <= 0 && duration <= 0) ->
                        fail(error ?: "未能读取有效的音视频数据。请检查共享权限与文件格式。")
                    incomplete && error != null -> fail(error)
                    // A short clip may finish before the last TimeChanged or have no duration.
                    chrome.menuShown -> {
                        main.removeCallbacks(timeout)
                        endWhileChoosing = true
                    }
                    else -> advance()
                }
            }
        }
    }

    private fun checkAudio(player: MediaPlayer) {
        if (!checkedTrack) {
            val tracks = player.audioTracks.orEmpty().filter { it.id >= 0 }
            val wanted = preferredTrack?.let { id -> tracks.find { it.id == id } }
                ?: tracks.firstOrNull()?.takeIf { player.audioTrack < 0 }
            if (wanted != null && player.audioTrack != wanted.id) player.setAudioTrack(wanted.id)
            checkedTrack = true
        }
        if (checkedOutput || retriedOutput || SystemClock.uptimeMillis() - playingSince < 3000L) return
        checkedOutput = true
        val media = player.media ?: return
        val stats = try { media.stats } finally { media.release() } ?: return
        if (PlayerRules.outputFailed(stats.decodedAudio, stats.playedAbuffers, stats.lostAbuffers)) {
            retriedOutput = true
            output = output.other()
            toast("未能正常输出声音，正在切换到${output.title}。")
            open(session.index, lastTime.coerceAtLeast(0))
        }
    }

    private fun focusChanged(change: Int) {
        val player = active ?: return
        when (change) {
            AudioManager.AUDIOFOCUS_GAIN -> {
                if (resumeAfterFocus) {
                    resumeAfterFocus = false
                    if (!menuHold && !endWhileChoosing) {
                        paused = false
                        player.play()
                    }
                }
            }
            AudioManager.AUDIOFOCUS_LOSS, AudioManager.AUDIOFOCUS_LOSS_TRANSIENT,
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                val permanent = change == AudioManager.AUDIOFOCUS_LOSS
                resumeAfterFocus = !permanent && (resumeAfterFocus || !paused || menuHold)
                menuHold = false
                paused = true
                if (ready) player.pause()
            }
        }
    }

    // Keep the decoder and tracks available while the user edits subtitle settings. Pause
    // only near the end, and never auto-resume a file the viewer paused themselves.
    private fun holdNearEnd(player: MediaPlayer) {
        if (!chrome.menuShown || paused || menuHold || duration <= 0 || duration - lastTime > 2_000L) return
        if (player.isPlaying) {
            menuHold = true
            player.pause()
        }
    }

    private fun advance() {
        val next = mode.afterEnd(session.index, session.files.size)
        if (next == null) completed() else open(next, replay = next == session.index)
    }

    private fun restorePosition(player: MediaPlayer) {
        if (resumeAt > 0 && player.isSeekable) {
            player.setTime(resumeAt)
            resumeAt = 0
        }
    }

    private fun updateBars() {
        chrome.status(mode, rate, !paused)
        chrome.keepScreenOn = !paused
        chrome.showBars(stay = paused)
    }

    private fun fail(reason: String) {
        retire()
        audio.release()
        terminal = true
        val options = mutableListOf("重新连接并播放", "改用${output.other().title}重试")
        if (!file.isAudio) options.add(if (software) "尝试硬件解码" else "尝试软件解码")
        options.add("返回目录")
        chrome.menu("播放失败", reason, options) {
            when (it) {
                0 -> open(session.index)
                1 -> { output = output.other(); retriedOutput = true; open(session.index) }
                options.lastIndex -> finish()
                else -> { software = !software; open(session.index) }
            }
        }
        backAction = ::finish
    }

    private fun completed() {
        retire()
        audio.release()
        terminal = true
        chrome.time(0, 0)
        chrome.menu("播放结束", file.name, listOf("重新播放", "返回目录")) {
            if (it == 0) open(session.index) else finish()
        }
        backAction = ::finish
    }

    private fun seek(direction: Int, repeat: Int) {
        val player = active ?: return
        if (!ready || !player.isSeekable) {
            chrome.notify("当前文件暂不支持跳转")
            return
        }
        val now = SystemClock.uptimeMillis()
        if (repeat > 0 && now - lastSeek < 180L) return
        val from = if (now - lastSeek < 750L && pendingSeek >= 0) pendingSeek else player.time
        lastSeek = now
        pendingSeek = PlayerRules.seekTarget(from, direction * (if (repeat > 8) 30_000L else 10_000L), player.length)
        player.setTime(pendingSeek, true)
        chrome.time(pendingSeek, player.length)
        chrome.showBars(stay = paused)
    }

    private fun toggle(play: Boolean? = null) {
        val player = active ?: return
        if (!ready) return
        resumeAfterFocus = false
        if (play ?: paused) {
            if (audio.acquire()) player.play() else toast("电视暂时不允许播放声音，请关闭其他播放应用后重试。")
        } else if (!paused) player.pause()
    }

    private fun step(direction: Int) {
        val count = session.files.size
        open((session.index + direction + count) % count)
    }

    @Deprecated("Android TV remote back button")
    override fun onBackPressed() {
        backAction?.invoke() ?: finish()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (!::chrome.isInitialized) return super.onKeyDown(keyCode, event)
        if (keyCode == KeyEvent.KEYCODE_BACK || keyCode == KeyEvent.KEYCODE_ESCAPE) {
            if (event.repeatCount == 0) backAction?.invoke() ?: finish()
            return true
        }
        if (chrome.menuShown) return super.onKeyDown(keyCode, event)
        when (keyCode) {
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_MEDIA_REWIND -> seek(-1, event.repeatCount)
            KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> seek(1, event.repeatCount)
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_MENU -> {
                if (event.repeatCount == 0 && ready) playbackMenu()
            }
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER,
            KeyEvent.KEYCODE_BUTTON_A, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> if (event.repeatCount == 0) toggle()
            KeyEvent.KEYCODE_MEDIA_PLAY -> if (event.repeatCount == 0) toggle(true)
            KeyEvent.KEYCODE_MEDIA_PAUSE -> if (event.repeatCount == 0) toggle(false)
            KeyEvent.KEYCODE_MEDIA_NEXT -> if (event.repeatCount == 0) step(1)
            KeyEvent.KEYCODE_MEDIA_PREVIOUS -> if (event.repeatCount == 0) step(-1)
            KeyEvent.KEYCODE_MEDIA_STOP -> finish()
            else -> return super.onKeyDown(keyCode, event)
        }
        return true
    }

    private fun toast(text: String) = Toast.makeText(this, text, Toast.LENGTH_LONG).show()

    private fun dismissMenu() {
        request++
        backAction = null
        chrome.closeMenu()
        if (!ready) return
        if (endWhileChoosing) {
            advance()
            return
        }
        if (menuHold) {
            menuHold = false
            active?.play()
        }
        updateBars()
    }

    private fun playbackMenu(focus: Int = 0) {
        val player = active ?: return
        val rows = mutableListOf(
            "播放模式     ${mode.label}",
            "播放速度     ${rate}×",
            "声音输出     ${output.title}",
            "字幕     ${captions.current(player)}",
            "字幕时间     ${PlayerRules.delayLabel(captions.tenths)}",
            "加载外挂字幕"
        )
        if (session.files.size > 1) rows.addAll(listOf("上一项", "下一项"))
        val decoderIndex = rows.size
        if (!file.isAudio) rows.add(if (software) "用硬件解码重试" else "用软件解码重试")
        backAction = ::dismissMenu
        chrome.menu("播放菜单", file.name, rows, focus) { index ->
            when (index) {
                0 -> modeMenu()
                1 -> speedMenu()
                2 -> audioMenu(player)
                3 -> trackMenu(player)
                4 -> delayMenu(player)
                5 -> browse(parent(file))
                decoderIndex -> {
                    val pos = player.time.coerceAtLeast(0)
                    software = !software
                    open(session.index, pos, paused && !menuHold)
                }
                6 -> step(-1)
                7 -> step(1)
            }
        }
        holdNearEnd(player)
    }

    private fun modeMenu() {
        backAction = { playbackMenu(0) }
        chrome.menu("播放模式", "下次打开文件时沿用本次选择", PlayMode.entries.map {
            if (it == mode) "✓   ${it.label}" else it.label
        }, mode.ordinal) {
            mode = PlayMode.entries[it]
            preferences.edit().putString("mode", mode.name).apply()
            dismissMenu()
        }
    }

    private fun speedMenu() {
        val rates = listOf(0.5f, 0.75f, 1f, 1.25f, 1.5f, 1.75f, 2f)
        backAction = { playbackMenu(1) }
        chrome.menu("播放速度", "单个循环保留倍速，切换文件时恢复正常速度", rates.map {
            if (rate == it) "✓   ${it}×" else "${it}×"
        }, rates.indexOf(rate)) {
            rate = rates[it]
            active?.setRate(rate)
            dismissMenu()
        }
    }

    private fun audioMenu(player: MediaPlayer) {
        backAction = { playbackMenu(2) }
        val tracks = player.audioTracks.orEmpty().filter { it.id >= 0 }
        val rows = AudioOutput.entries.map { if (it == output) "✓   ${it.title}" else it.title }
        val options = if (tracks.size > 1) tracks.map {
            val label = it.name ?: "音轨 ${it.id}"
            if (it.id == player.audioTrack) "✓   $label" else label
        } else emptyList()
        val hint = when {
            audio.muted() -> "电视已静音或媒体音量为零，请用遥控器调节。"
            tracks.isEmpty() -> "暂未检测到音轨，请检查文件是否包含声音。"
            else -> "听不到声音时，切换另一种输出试试。下次播放会沿用你的选择。"
        }
        chrome.menu("声音输出", hint, rows + options, output.ordinal) { index ->
            val selected = AudioOutput.entries.getOrNull(index)
            if (selected == null) {
                val track = tracks[index - rows.size]
                if (player.audioTrack == track.id || player.setAudioTrack(track.id)) {
                    preferredTrack = track.id
                    dismissMenu()
                } else toast("音轨切换失败，请选择其他音轨。")
            } else {
                preferences.edit().putString("audioOutput", selected.name).apply()
                if (selected == output) dismissMenu()
                else {
                    output = selected
                    retriedOutput = true
                    open(session.index, player.time.coerceAtLeast(0), paused && !menuHold)
                }
            }
        }
    }

    private fun trackMenu(player: MediaPlayer) {
        val tracks = player.spuTracks.orEmpty().filter { it.id >= 0 }
        val ids = listOf(-1) + tracks.map { it.id }
        val labels = listOf("关闭字幕") + tracks.map(captions::label)
        val selected = ids.indexOf(player.spuTrack).coerceAtLeast(0)
        val rows = labels.mapIndexed { index, label -> if (index == selected) "✓   $label" else label }
        backAction = { playbackMenu(3) }
        chrome.menu("字幕轨道", if (tracks.isEmpty()) "尚未发现字幕轨道" else file.name,
            rows + "加载外挂字幕", selected) {
            if (it == ids.size) {
                browse(parent(file))
            } else if (captions.select(player, ids[it])) {
                dismissMenu()
            } else {
                toast("字幕轨道切换失败，请选择其他轨道或外挂字幕。")
            }
        }
    }

    private fun delayMenu(player: MediaPlayer, focus: Int = 0) {
        val steps = listOf(-1, 1, -10, 10, 0)
        backAction = { playbackMenu(4) }
        chrome.menu("字幕时间", "当前   ${PlayerRules.delayLabel(captions.tenths)}",
            listOf("提前 0.1 秒", "延后 0.1 秒", "提前 1 秒", "延后 1 秒", "恢复同步"), focus) {
            val adjustment = steps[it]
            val value = if (adjustment == 0) 0 else captions.tenths + adjustment
            if (captions.applyDelay(player, value)) delayMenu(player, it)
            else toast("当前无法调整字幕时间，请先选择有效的字幕轨道。")
        }
    }

    private fun parent(entry: RemoteFile): RemoteFile? {
        if (entry.path.isEmpty()) return null
        val path = entry.path.substringBeforeLast('/', "")
        return RemoteFile(entry.share, path, path.substringAfterLast('/').ifEmpty { "当前共享目录" }, true)
    }

    private fun browse(dir: RemoteFile?) {
        val id = ++request
        val goBack = {
            if (dir == null) {
                request++
                playbackMenu(5)
            } else browse(parent(dir))
        }
        backAction = goBack
        chrome.menu("加载外挂字幕", "正在读取目录…", listOf("取消")) { goBack() }
        browser.execute {
            val result = runCatching {
                val all = if (dir == null) Remote.roots() else Remote.list(dir)
                sortedFiles(all.filter { it.directory || it.isSubtitle })
            }
            main.post {
                if (request != id || isFinishing) return@post
                val list = result.getOrElse { error ->
                    chrome.menu("无法访问目录", Remote.explain(error), listOf("重试", "返回")) {
                        if (it == 0) browse(dir) else goBack()
                    }
                    return@post
                }
                val rows = mutableListOf(if (dir == null) "返回播放菜单" else "↑    上一级")
                if (dir != null && dir.path.isNotEmpty()) rows += "所有共享目录"
                val count = rows.size
                rows.addAll(list.map { if (it.directory) "目录    ${it.name}" else it.name })
                val path = dir?.path?.ifEmpty { dir.name } ?: "所有共享目录"
                val hint = if (list.isEmpty()) "$path  ·  没有子目录或支持的字幕" else path
                val same = list.indexOfFirst {
                    !it.directory && it.name.substringBeforeLast('.').equals(file.name.substringBeforeLast('.'), true)
                }
                chrome.menu("加载外挂字幕", hint, rows, count + same.coerceAtLeast(0)) { selected ->
                    when {
                        selected == 0 -> goBack()
                        selected < count -> browse(null)
                        else -> {
                            val entry = list[selected - count]
                            if (entry.directory) browse(entry) else download(entry, dir)
                        }
                    }
                }
            }
        }
    }

    private fun download(entry: RemoteFile, dir: RemoteFile?) {
        val id = ++request
        val current = captions
        val cancel = { browse(dir) }
        backAction = cancel
        chrome.menu("正在加载字幕", entry.name, listOf("取消")) { cancel() }
        browser.execute {
            val result = runCatching { current.download(entry) }
            main.post {
                if (request != id || isFinishing) return@post
                val player = active ?: return@post
                val local = result.getOrNull()
                if (local != null && current.attach(player, local, entry.name)) {
                    dismissMenu()
                    chrome.notify("已添加字幕  ${entry.name}")
                } else {
                    val hint = result.exceptionOrNull()?.let(Remote::explain)
                        ?: "请确认文件是有效的 SRT、ASS 等字幕，或尝试切换为 UTF-8 编码。"
                    chrome.menu("字幕加载失败", hint, listOf("重新加载", "选择其他字幕")) {
                        if (it == 0) download(entry, dir) else cancel()
                    }
                }
            }
        }
    }
}
