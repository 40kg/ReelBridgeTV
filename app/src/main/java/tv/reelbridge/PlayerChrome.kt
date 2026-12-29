package tv.reelbridge

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import org.videolan.libvlc.util.VLCVideoLayout
import kotlin.math.min
import kotlin.math.roundToInt

private const val FILL = ViewGroup.LayoutParams.MATCH_PARENT
private const val AUTO = ViewGroup.LayoutParams.WRAP_CONTENT
private val mint = 0xFF55E4C2.toInt()
private val ink = 0xFF0B1220.toInt()
private val muted = 0xFFC3D1E0.toInt()

internal class PlayerChrome(context: Context) : FrameLayout(context) {
    private val metrics = resources.displayMetrics
    private val scale = min(metrics.widthPixels / 1280f, metrics.heightPixels / 720f)
    private val handler = Handler(Looper.getMainLooper())
    private fun px(v: Int) = (v * scale).roundToInt()
    private fun text(size: Int, tint: Int = Color.WHITE, bold: Boolean = false) = TextView(context).apply {
        setTextSize(TypedValue.COMPLEX_UNIT_PX, size * scale)
        setTextColor(tint)
        if (bold) typeface = Typeface.DEFAULT_BOLD
        ellipsize = TextUtils.TruncateAt.END
        maxLines = 1
        gravity = Gravity.CENTER_VERTICAL
    }
    private fun block(color: Int, radius: Int = 12) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = px(radius).toFloat()
    }
    private fun fade(top: Boolean) = GradientDrawable(
        if (top) GradientDrawable.Orientation.TOP_BOTTOM else GradientDrawable.Orientation.BOTTOM_TOP,
        intArrayOf(0xEC020712.toInt(), 0xAE020712.toInt(), 0x00020712)
    )

    val surface = VLCVideoLayout(context)
    private val audio = LinearLayout(context)
    private val audioTitle = text(37, bold = true)
    private val audioDetail = text(20, muted)
    private val top = LinearLayout(context)
    private val title = text(26, bold = true)
    private val summary = text(19, mint, bold = true)
    private val bottom = LinearLayout(context)
    private val shortcutGuide = text(17, muted)
    private val currentTime = text(19, bold = true)
    private val duration = text(19, muted)
    private val progress = View(context)
    private val notice = text(22, bold = true)
    private val shade = FrameLayout(context)
    private val heading = text(28, bold = true)
    private val detail = text(18, muted)
    private val options = ListView(context)
    private var isAudio = false
    private var compactTimeline = false
    private val hideBars = Runnable {
        if (!isAudio) {
            top.visibility = GONE
            bottom.visibility = GONE
        }
    }
    private val hideNotice = Runnable { notice.visibility = GONE }
    val menuShown get() = shade.visibility == VISIBLE
    val selection get() = options.selectedItemPosition.coerceAtLeast(0)

    init {
        setBackgroundColor(Color.BLACK)
        addView(surface, LayoutParams(FILL, FILL))
        audio.apply {
            gravity = Gravity.CENTER
            setPadding(px(100), 0, px(100), px(40))
            background = GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                intArrayOf(0xFF173546.toInt(), ink, 0xFF0C1728.toInt())
            )
            addView(Record(context), LinearLayout.LayoutParams(px(295), px(295)))
            addView(LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(px(68), 0, 0, 0)
                addView(text(17, mint, true).apply { text = "正 在 聆 听" })
                addView(audioTitle.apply {
                    maxLines = 3
                    setPadding(0, px(12), 0, px(18))
                })
                addView(audioDetail)
            }, LinearLayout.LayoutParams(px(680), AUTO))
        }
        addView(audio, LayoutParams(FILL, FILL))
        top.apply {
            setPadding(px(54), px(35), px(54), 0)
            background = fade(true)
            addView(title, LinearLayout.LayoutParams(0, px(42), 1f))
            addView(summary.apply { setPadding(px(28), 0, 0, 0) }, LinearLayout.LayoutParams(AUTO, px(42)))
        }
        addView(top, LayoutParams(FILL, px(162), Gravity.TOP))
        bottom.apply {
            orientation = LinearLayout.VERTICAL
            background = fade(false)
            setPadding(px(54), px(80), px(54), px(28))
            addView(LinearLayout(context).apply {
                gravity = Gravity.CENTER_VERTICAL
                addView(currentTime)
                addView(FrameLayout(context).apply {
                    background = block(0x50FFFFFF, 3)
                    progress.background = block(mint, 3)
                    progress.pivotX = 0f
                    addView(progress, LayoutParams(FILL, FILL))
                }, LinearLayout.LayoutParams(0, px(6), 1f).apply { setMargins(px(18), 0, px(18), 0) })
                addView(duration)
            })
            addView(shortcutGuide.apply {
                setPadding(0, px(14), 0, 0)
                text = "确认  暂停 / 继续        左右  快退 / 快进        上下  播放菜单        返回  退出"
                gravity = Gravity.CENTER
            })
        }
        addView(bottom, LayoutParams(FILL, AUTO, Gravity.BOTTOM))
        notice.apply {
            visibility = GONE
            background = block(0xE7101B2B.toInt(), 26)
            setPadding(px(26), px(11), px(26), px(11))
            maxWidth = px(900)
            maxLines = 3
        }
        addView(notice, LayoutParams(AUTO, AUTO, Gravity.CENTER))
        shade.visibility = GONE
        shade.setBackgroundColor(0x49000000)
        val panel = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xFA0B1220.toInt())
            setPadding(px(30), px(38), px(30), px(24))
            addView(text(16, mint, true).apply { text = "REELBRIDGE  /  TV     v${BuildConfig.VERSION_NAME}" })
            addView(heading.apply { setPadding(0, px(8), 0, px(10)) })
            addView(detail.apply {
                maxLines = 7
                setPadding(0, 0, 0, px(18))
            })
            addView(options.apply {
                divider = ColorDrawable(Color.TRANSPARENT)
                dividerHeight = px(6)
                selector = ColorDrawable(Color.TRANSPARENT)
                isVerticalScrollBarEnabled = false
                isFocusable = true
                isFocusableInTouchMode = true
            }, LinearLayout.LayoutParams(FILL, 0, 1f))
            addView(text(16, muted).apply {
                text = "上下选择      确认应用      返回上一级"
                setPadding(0, px(18), 0, 0)
            })
        }
        shade.addView(panel, LayoutParams(px(485), FILL, Gravity.END))
        addView(shade, LayoutParams(FILL, FILL))
    }

    fun file(item: RemoteFile, index: Int, count: Int) {
        isAudio = item.isAudio
        audio.visibility = if (isAudio) VISIBLE else GONE
        title.text = if (isAudio) "ReelBridge TV" else item.name
        audioTitle.text = item.name.substringBeforeLast('.')
        audioDetail.text = "${item.name.substringAfterLast('.', "").uppercase()}     ·     第 ${index + 1} 项  /  共 $count 项"
        time(0, 0)
    }

    fun status(mode: PlayMode, rate: Float, playing: Boolean) {
        val state = if (playing) "" else "已暂停     ·     "
        summary.text = "$state${mode.label}     ·     ${rate}×"
        // On a paused picture the timeline stays up. Place it below the title instead of
        // drawing a permanent bar across the part of the frame used by subtitles.
        val compact = !isAudio && !playing
        if (compact != compactTimeline) {
            compactTimeline = compact
            shortcutGuide.visibility = if (compact) GONE else VISIBLE
            bottom.background = if (compact) null else fade(false)
            bottom.setPadding(px(54), if (compact) 0 else px(80), px(54), if (compact) 0 else px(28))
            bottom.layoutParams = LayoutParams(FILL, AUTO, if (compact) Gravity.TOP else Gravity.BOTTOM).apply {
                topMargin = if (compact) px(83) else 0
            }
        }
    }

    fun time(position: Long, length: Long) {
        currentTime.text = PlayerRules.clock(position)
        duration.text = if (length > 0) PlayerRules.clock(length) else "--:--"
        progress.scaleX = if (length > 0) (position.toFloat() / length).coerceIn(0f, 1f) else 0f
    }

    fun showBars(stay: Boolean = false) {
        handler.removeCallbacks(hideBars)
        top.visibility = VISIBLE
        bottom.visibility = VISIBLE
        if (!stay) handler.postDelayed(hideBars, 3500L)
    }

    fun notify(message: String = "", stay: Boolean = false) {
        handler.removeCallbacks(hideNotice)
        notice.text = message
        notice.visibility = if (message.isBlank()) GONE else VISIBLE
        if (!stay && message.isNotEmpty()) handler.postDelayed(hideNotice, 2100L)
    }

    fun menu(name: String, hint: String, rows: List<String>, focus: Int = 0, action: (Int) -> Unit) {
        notify("")
        heading.text = name
        detail.text = hint
        detail.visibility = if (hint.isEmpty()) GONE else VISIBLE
        shade.visibility = VISIBLE
        options.adapter = object : BaseAdapter() {
            override fun getCount() = rows.size
            override fun getItem(position: Int) = rows[position]
            override fun getItemId(position: Int) = position.toLong()
            override fun getView(position: Int, recycled: View?, parent: ViewGroup): View {
                return (recycled as? TextView ?: text(20, bold = true).apply {
                    minHeight = px(54)
                    maxLines = 2
                    setPadding(px(17), px(10), px(17), px(10))
                    val selected = intArrayOf(android.R.attr.state_selected)
                    val pressed = intArrayOf(android.R.attr.state_pressed)
                    background = StateListDrawable().apply {
                        addState(selected, block(mint))
                        addState(pressed, block(mint))
                        addState(intArrayOf(), block(0xFF182537.toInt()))
                    }
                    setTextColor(android.content.res.ColorStateList(
                        arrayOf(selected, pressed, intArrayOf()), intArrayOf(ink, ink, Color.WHITE)
                    ))
                }).apply { text = getItem(position) }
            }
        }
        options.setOnItemClickListener { _, _, index, _ -> action(index) }
        options.requestFocus()
        options.setSelection(focus.coerceIn(0, rows.lastIndex))
    }

    fun closeMenu() {
        shade.visibility = GONE
        options.onItemClickListener = null
        options.adapter = null
    }

    override fun onDetachedFromWindow() {
        handler.removeCallbacksAndMessages(null)
        super.onDetachedFromWindow()
    }

    /** Record artwork for files without embedded cover art. */
    private class Record(context: Context) : View(context) {
        private val brush = Paint(Paint.ANTI_ALIAS_FLAG)
        override fun onDraw(canvas: Canvas) {
            val r = min(width, height) / 2f
            canvas.translate(width / 2f, height / 2f)
            brush.color = 0xFF030912.toInt()
            canvas.drawCircle(0f, 0f, r, brush)
            brush.style = Paint.Style.STROKE
            brush.strokeWidth = r * 0.008f
            repeat(20) {
                brush.color = if (it % 5 == 0) 0x45498F9F else 0x1D8DC3D3
                canvas.drawCircle(0f, 0f, (0.44f + 0.027f * it) * r, brush)
            }
            brush.style = Paint.Style.FILL
            brush.color = mint
            canvas.drawCircle(0f, 0f, 0.39f * r, brush)
            brush.color = ink
            canvas.drawCircle(0f, 0f, 0.055f * r, brush)
        }
    }
}
