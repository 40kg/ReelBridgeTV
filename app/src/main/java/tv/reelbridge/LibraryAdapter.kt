package tv.reelbridge

import android.graphics.*
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.media.MediaMetadataRetriever
import android.os.Build
import android.text.TextUtils
import android.util.LruCache
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.*
import java.util.concurrent.Executors
import java.util.concurrent.Future
import kotlin.math.min

/** Cache only in memory. File size + last-write time are part of the key. */
internal class Thumbnails {
    private val pool = Executors.newFixedThreadPool(2)
    private val cache = object : LruCache<RemoteFile, Bitmap>(min(Runtime.getRuntime().maxMemory()/10, 20L*1024*1024).toInt()) {
        override fun sizeOf(key: RemoteFile, value: Bitmap) = value.allocationByteCount
    }
    @Volatile private var generation = 0
    fun bind(view: ImageView, file: RemoteFile) {
        (view.tag as? Future<*>)?.cancel(false)
        view.tag = null
        view.setImageBitmap(null)
        if (!file.isVideo) return
        cache.get(file)?.let { view.setImageBitmap(it); return }
        val epoch = generation
        val job = java.util.concurrent.FutureTask<Unit> {
            if (generation == epoch) {
                val bitmap = cache.get(file) ?: load(file)
                if (bitmap != null && generation == epoch) {
                    cache.put(file,bitmap)
                    view.post {
                        if (generation == epoch && (view.parent as? Tile)?.file == file)
                            view.setImageBitmap(bitmap)
                    }
                }
            }
        }
        view.tag = job
        pool.execute(job)
    }
    private fun load(file: RemoteFile): Bitmap? {
        val reader = MediaMetadataRetriever()
        return try {
            reader.setDataSource(Remote.thumbnailUrl(file), emptyMap())
            val length = reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            val time = min(length * 100L,10_000_000L)
            if (Build.VERSION.SDK_INT >= 27)
                reader.getScaledFrameAtTime(time, MediaMetadataRetriever.OPTION_CLOSEST_SYNC,400,225)
            else reader.getFrameAtTime(time,MediaMetadataRetriever.OPTION_CLOSEST_SYNC)?.let { frame ->
                val ratio = min(400f/frame.width,225f/frame.height).coerceAtMost(1f)
                Bitmap.createScaledBitmap(frame,(frame.width*ratio).toInt().coerceAtLeast(1),
                    (frame.height*ratio).toInt().coerceAtLeast(1),true).also { if (it !== frame) frame.recycle() }
            }
        } catch (_: Exception) { null }
        catch (_: OutOfMemoryError) { cache.evictAll(); null }
        finally { runCatching { reader.release() } }
    }
    fun clear() { generation++; cache.evictAll() }
    fun shutdown() { clear(); pool.shutdownNow() }
}

internal class LibraryAdapter(
    private val activity: MainActivity,
    private val items: List<RemoteFile>,
    private val thumbnails: Thumbnails
) : BaseAdapter() {
    override fun getCount() = items.size
    override fun getItem(position: Int) = items[position]
    override fun getItemId(position: Int) = position.toLong()
    private var focused = false
    fun setFocus(value: Boolean) {
        if (focused != value) {
            focused = value
            notifyDataSetChanged()
        }
    }
    override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
        val tile = convertView as? Tile ?: Tile(activity)
        tile.bind(items[position], thumbnails, focused)
        return tile
    }
}

private class Tile(private val host: MainActivity) : FrameLayout(host) {
    private fun px(n:Int) = host.px(n)
    private val backdrop = FileIllustration(host)
    private val thumb = ImageView(host).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
    private val title = host.label("",20,Color.WHITE,true).apply {
        setSingleLine()
        ellipsize = TextUtils.TruncateAt.MIDDLE
    }
    private val badge = host.label("",14,Color.WHITE,true).apply {
        background=host.box(0xd5081726.toInt(),6)
        setPadding(px(8),px(3),px(8),px(3))
    }
    private val normal = host.box(0xff192738.toInt(),15)
    private val active = StateListDrawable().apply {
        addState(intArrayOf(android.R.attr.state_selected),host.box(0xff1d4246.toInt(),15,accent,3))
        addState(intArrayOf(android.R.attr.state_pressed),host.box(0xff1d4246.toInt(),15,accent,3))
        addState(intArrayOf(),host.box(0xff192738.toInt(),15))
    }
    var file: RemoteFile? = null
        private set
    init {
        layoutParams=AbsListView.LayoutParams(FILL_PARENT,px(212))
        for (layer in listOf(backdrop,thumb)) {
            layer.background = host.box(Color.TRANSPARENT,10)
            layer.clipToOutline=true
            addView(layer,LayoutParams(FILL_PARENT,px(149)).apply {
                setMargins(px(6),px(6),px(6),0)
            })
        }
        addView(title,LayoutParams(FILL_PARENT,px(52),Gravity.BOTTOM).apply {
            setMargins(px(15),0,px(15),px(2))
        })
        addView(badge,LayoutParams(FIT,FIT,Gravity.TOP or Gravity.END).apply {
            setMargins(0,px(15),px(15),0)
        })
    }

    fun bind(value: RemoteFile, thumbnails: Thumbnails, focused: Boolean) {
        background=if (focused) active else normal
        if (value == file) return
        file = value
        title.text = value.name
        badge.text = when {
            value.directory -> ""
            value.isApk -> "APK  安装包"
            else -> value.extension.take(7).uppercase()
        }
        badge.setTextColor(if (value.isApk) TileKind.APK.tint else Color.WHITE)
        badge.visibility=if (badge.text.isBlank()) GONE else VISIBLE
        backdrop.bind(value)
        thumbnails.bind(thumb,value)
    }
}

private enum class TileKind(val tint: Int, val shade: Int) {
    FOLDER(accent, 0xff1f4d52.toInt()),
    AUDIO(0xffc4adff.toInt(), 0xff433561.toInt()),
    VIDEO(0xff98c6ff.toInt(), 0xff2e4666.toInt()),
    APK(0xffffc675.toInt(), 0xff69402b.toInt()),
    OTHER(mutedText, 0xff293848.toInt())
}

private class FileIllustration(private val host: MainActivity) : View(host) {
    private val brush=Paint(Paint.ANTI_ALIAS_FLAG)
    private var kind = TileKind.FOLDER
    fun bind(file: RemoteFile) {
        kind = when {
            file.directory -> TileKind.FOLDER
            file.isAudio -> TileKind.AUDIO
            file.isVideo -> TileKind.VIDEO
            file.isApk -> TileKind.APK
            else -> TileKind.OTHER
        }
        background = GradientDrawable(GradientDrawable.Orientation.TL_BR,intArrayOf(
            kind.shade,
            0xff122131.toInt()
        )).apply {cornerRadius = host.px(10).toFloat()}
        invalidate()
    }
    override fun onDraw(c: Canvas) {
        super.onDraw(c)
        c.translate(width/2f,height/2f)
        c.scale(height/150f,height/150f)
        brush.color=kind.tint
        brush.alpha=15
        c.drawCircle(0f,0f,65f,brush)
        c.drawCircle(0f,0f,48f,brush)
        brush.alpha=255
        when(kind) {
            TileKind.FOLDER -> {
                c.drawRoundRect(-38f,-28f,-4f,-4f,7f,7f,brush)
                c.drawRoundRect(-38f,-20f,38f,28f,7f,7f,brush)
                brush.color=0xffb4f5df.toInt()
                c.drawRoundRect(-38f,-11f,38f,28f,7f,7f,brush)
            }
            TileKind.AUDIO -> {
                c.drawCircle(-20f,20f,11f,brush)
                c.drawCircle(17f,13f,11f,brush)
                c.drawPath(Path().apply {
                    moveTo(-16f,20f);lineTo(-16f,-23f);lineTo(28f,-31f);lineTo(28f,14f)
                    lineTo(21f,14f);lineTo(21f,-17f);lineTo(-9f,-11f);lineTo(-9f,20f);close()
                },brush)
            }
            TileKind.VIDEO -> c.drawPath(Path().apply {
                moveTo(-15f,-26f);lineTo(26f,0f);lineTo(-15f,26f);close()
            },brush)
            TileKind.APK -> {
                c.drawRoundRect(-31f, -31f, 31f, 31f, 15f, 15f, brush)
                brush.color = 0xff492b17.toInt()
                c.drawRoundRect(-4f, -20f, 4f, 3f, 3f, 3f, brush)
                c.drawPath(Path().apply {
                    moveTo(-15f, -2f)
                    lineTo(15f, -2f)
                    lineTo(0f, 12f)
                    close()
                }, brush)
                c.drawRoundRect(-17f, 15f, 17f, 20f, 3f, 3f, brush)
            }
            TileKind.OTHER -> {
                c.drawRoundRect(-21f,-26f,21f,26f,5f,5f,brush)
                brush.color=base
                for (i in -1..1) c.drawRect(-12f,i*9f,12f,i*9f+3,brush)
            }
        }
    }
}
