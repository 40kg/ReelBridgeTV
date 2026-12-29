package tv.reelbridge

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.os.Bundle
import android.text.InputFilter
import android.text.InputType
import android.text.TextUtils
import android.text.method.DigitsKeyListener
import android.util.TypedValue
import android.view.*
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.*
import java.util.concurrent.Executors
import kotlin.math.min
import kotlin.math.roundToInt

internal const val FILL_PARENT = ViewGroup.LayoutParams.MATCH_PARENT
internal const val FIT = ViewGroup.LayoutParams.WRAP_CONTENT
internal val accent = 0xff55e4c2.toInt()
internal val mutedText = 0xffacbed1.toInt()
internal val base = 0xff0b1220.toInt()

class MainActivity : Activity() {
    private val io = Executors.newSingleThreadExecutor()
    private val login by lazy { SavedConnection(this) }
    private val thumbnails by lazy { Thumbnails() }
    private val apkInstaller = ApkInstaller(this, io)
    private var request = 0
    private var address = ""
    private var inLibrary = false
    private var revealAll = false
    private var pending = false
    private var returnToLibrary = false
    private var lastTile: RemoteFile? = null
    private val stack = mutableListOf<RemoteFile>()
    private var entries = emptyList<RemoteFile>()
    private var grid: GridView? = null
    private val scale by lazy { resources.displayMetrics.run { min(widthPixels / 1280f, heightPixels / 720f) } }
    internal fun px(n: Int) = (n * scale).roundToInt()
    private fun frame(w: Int, h: Int, x: Int = 0, y: Int = 0, gravity: Int = Gravity.TOP or Gravity.START) =
        FrameLayout.LayoutParams(if (w < 0) w else px(w), if (h < 0) h else px(h), gravity).apply {
            leftMargin = px(x)
            topMargin = px(y)
        }
    internal fun box(color: Int, radius: Int, line: Int = Color.TRANSPARENT, thickness: Int = 1) =
        GradientDrawable().apply {
            setColor(color)
            cornerRadius = px(radius).toFloat()
            setStroke(px(thickness).coerceAtLeast(1), line)
        }

    internal fun label(value: String, size: Int, tint: Int = Color.WHITE, bold: Boolean = false) =
        TextView(this).apply {
            text = value
            setTextColor(tint)
            setTextSize(TypedValue.COMPLEX_UNIT_PX, size * scale)
            if (bold) typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER_VERTICAL
            includeFontPadding = false
        }

    internal fun action(title: String, primary: Boolean = false, click: () -> Unit) =
        label(title, if (primary) 22 else 19, if (primary) base else Color.WHITE, primary).apply {
            isFocusable = true
            isClickable = true
            gravity = Gravity.CENTER
            background = StateListDrawable().apply {
                addState(intArrayOf(android.R.attr.state_pressed), box(0xff38b79f.toInt(), 12))
                addState(intArrayOf(android.R.attr.state_focused), box(if (primary) Color.WHITE else 0xff204b50.toInt(),12,accent,3))
                addState(intArrayOf(), box(if (primary) accent else 0xff1a2a3c.toInt(),12))
            }
            setOnClickListener { click() }
        }

    private fun brand(view: FrameLayout, x: Int, y: Int) {
        view.addView(ImageView(this).apply { setImageResource(R.drawable.icon) },frame(47,47,x,y))
        view.addView(label("ReelBridge",30,Color.WHITE,true),frame(166,46,x+59,y))
        view.addView(label("TV",15,accent,true).apply {
            gravity = Gravity.CENTER
            background = box(0xff163637.toInt(),7)
        },frame(39,26,x+217,y+10))
        view.addView(label("v${BuildConfig.VERSION_NAME}",18,mutedText),frame(160,46,x+269,y+1))
    }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        apkInstaller.restoreReview()
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_PAN or WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN)
        address = login.host
        if (address.isBlank()) connectionForm() else connect(address, null)
    }

    override fun onResume() {
        super.onResume()
        if (thumbnails.resume()) (grid?.adapter as? LibraryAdapter)?.notifyDataSetChanged()
        apkInstaller.resume()
    }

    override fun onPause() {
        apkInstaller.pause()
        super.onPause()
    }

    @Suppress("DEPRECATION")
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_FULLSCREEN or
            View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
    }

    private fun field(hintText: String, initial: String, password: Boolean) = EditText(this).apply {
        isSaveEnabled = false
        setSingleLine()
        inputType = if (password) InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            else InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
        if (!password) keyListener = DigitsKeyListener.getInstance("0123456789.")
        filters = arrayOf(InputFilter.LengthFilter(if (password) 128 else 15))
        setTextSize(TypedValue.COMPLEX_UNIT_PX, 22 * scale)
        setTextColor(Color.WHITE)
        setHintTextColor(0xff839bb2.toInt())
        setPadding(px(17),0,px(17),0)
        hint = hintText
        setText(initial)
        setSelection(text.length)
        background = StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused),box(0xff0c1c29.toInt(),12,accent,2))
            addState(intArrayOf(),box(0xff0b1725.toInt(),12,0xff34475b.toInt()))
        }
        imeOptions = if (password) EditorInfo.IME_ACTION_DONE else EditorInfo.IME_ACTION_NEXT
        id = View.generateViewId()
    }

    private fun connectionForm(message: String = "", ip: String = address, secret: String = "") {
        pending = false
        if (inLibrary) {
            returnToLibrary = true
            lastTile = grid?.selectedItem as? RemoteFile
        }
        inLibrary = false
        request++
        grid = null
        if (!returnToLibrary) {
            entries = emptyList()
            stack.clear()
            thumbnails.clear()
        }
        val page = FrameLayout(this)
        page.addView(BridgeScene(this), frame(FILL_PARENT,FILL_PARENT))
        val panel = FrameLayout(this)
        page.addView(panel,frame(1280,720,gravity=Gravity.CENTER))
        brand(panel,65,56)
        panel.addView(label("家庭影音库",48,Color.WHITE,true),frame(515,72,68,158))
        panel.addView(label("通过局域网，播放电脑里的视频与音乐。",21,0xffcae2eb.toInt()),frame(565,40,69,236))
        panel.addView(label("首次连接",18,accent,true),frame(490,29,70,589))
        panel.addView(label("在电脑上打开 ReelBridge 设置工具，选择共享目录。\n让电视和电脑接入同一局域网，再填写右侧信息。",19,0xffbdd0df.toInt()).apply {
            setLineSpacing(px(5).toFloat(),1f)
        },frame(590,67,70,623))
        val card = FrameLayout(this).apply { background=box(0xf2132031.toInt(),26,0xff2b4054.toInt()) }
        panel.addView(card,frame(545,612,669,54))
        card.addView(label("连接电脑",34,Color.WHITE,true),frame(463,54,41,29))
        card.addView(label("首次验证后，打开应用会自动连接。",19,mutedText),frame(463,34,42,89))
        val ipField=field("例如 192.168.1.20",ip,false)
        val savedHost = login.host
        val canRetry = savedHost.isNotEmpty() && savedHost == ip && message != Remote.CREDENTIALS
        val pwField=field(if (canRetry) "留空使用此 IP 已保存的密码" else "输入电脑端显示的专用密码",secret,true)
        card.addView(label("电脑 IP 地址",19),frame(463,33,42,145))
        card.addView(ipField,frame(463,60,41,184))
        card.addView(label("专用密码",19),frame(463,33,42,258))
        card.addView(pwField,frame(463,60,41,297))
        val info=label(message,17,0xffffc38e.toInt()).apply { setLineSpacing(px(3).toFloat(),1f) }
        card.addView(info,frame(465,105,42,422))
        val submit = action("连 接",true) {
            val host = ipField.text.toString().trim()
            val password = pwField.text.toString()
            when {
                !Remote.isLanIp(host) -> {
                    info.text = "请填写电脑端显示的局域网 IPv4 地址，例如 192.168.1.20。"
                    ipField.requestFocus()
                }
                password.isEmpty() && !(canRetry && host == savedHost) -> {
                    info.text = "请填写专用密码，可在电脑端设置工具中查看或重置。"
                    pwField.requestFocus()
                }
                else -> {
                    (getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager)
                        .hideSoftInputFromWindow(ipField.windowToken,0)
                    connect(host,password.ifEmpty { null })
                }
            }
        }
        card.addView(submit,frame(463,59,41,527))
        val reveal = action("显示密码") {}
        reveal.setOnClickListener {
            val visible = pwField.transformationMethod != null
            pwField.transformationMethod = if (visible) null else android.text.method.PasswordTransformationMethod.getInstance()
            reveal.text = if (visible) "隐藏密码" else "显示密码"
            pwField.setSelection(pwField.text.length)
        }
        card.addView(reveal,frame(150,45,41,373))
        if (login.host.isNotEmpty()) {
            card.addView(action("忘记此电脑") {
                AlertDialog.Builder(this).setTitle("忘记此电脑？")
                    .setMessage("清除电视保存的连接信息和缩略图，电脑中的文件和共享保持不变。")
                    .setNegativeButton("取消",null).setPositiveButton("清除") { _,_ ->
                        io.execute {
                            Remote.close()
                            val ok = runCatching { login.forget() }.isSuccess
                            runOnUiThread {
                                if (!isDestroyed) {
                                    address = ""
                                    returnToLibrary = false
                                    lastTile = null
                                    connectionForm(if (ok) "" else "无法清除凭据，请在系统设置中清除应用数据。")
                                }
                            }
                        }
                    }.show()
            },frame(170,45,334,373))
        }
        ipField.nextFocusDownId=pwField.id
        ipField.setOnEditorActionListener { _, _, _ -> pwField.requestFocus(); true }
        pwField.setOnEditorActionListener { _, _, _ -> submit.performClick(); true }
        setContentView(page)
        when {
            ip.isEmpty() -> ipField.requestFocus()
            canRetry -> submit.requestFocus()
            secret.isEmpty() -> pwField.requestFocus()
            else -> submit.requestFocus()
        }
    }

    private fun loading(title: String) {
        pending = true
        grid=null
        val view=FrameLayout(this).apply { setBackgroundColor(base) }
        view.addView(ProgressBar(this),frame(54,54,gravity=Gravity.CENTER).apply {bottomMargin=px(66)})
        view.addView(label(title,24).apply { gravity=Gravity.CENTER },frame(FILL_PARENT,54,y=84,gravity=Gravity.CENTER))
        setContentView(view)
    }

    private fun connect(ip: String, password: String?) {
        inLibrary = false
        val ticket=++request
        loading("正在连接  $ip")
        io.execute {
            val pass = password ?: runCatching { login.read() }.getOrNull()
            val response = runCatching {
                if (pass == null) throw RemoteProblem("电视保存的凭据已失效，请重新输入专用密码。")
                sortedFiles(Remote.connect(ip,pass))
            }
            val saved = password == null || response.isFailure || runCatching { login.save(ip,password) }.isSuccess
            runOnUiThread {
                if (request != ticket || isDestroyed) return@runOnUiThread
                response.fold({ roots ->
                    address = ip
                    stack.clear()
                    returnToLibrary = false
                    lastTile = null
                    thumbnails.clear()
                    revealAll = false
                    inLibrary = true
                    entries = roots
                    library()
                    if (!saved) message("已连接，未能记住密码","电视安全存储不可用。下次连接时请重新输入专用密码。")
                }, { error -> connectionForm(Remote.explain(error),ip,password.orEmpty()) })
            }
        }
    }

    private fun message(title: String, body: String) {
        AlertDialog.Builder(this).setTitle(title).setMessage(body).setPositiveButton("知道了",null).show()
    }

    private fun load(target: List<RemoteFile>, selected: RemoteFile? = null) {
        val ticket=++request
        val dir=target.lastOrNull()
        loading("正在读取  " + (dir?.name ?: "共享目录"))
        io.execute {
            val result=runCatching { sortedFiles(if (dir == null) Remote.roots() else Remote.list(dir)) }
            runOnUiThread {
                if (ticket != request || isDestroyed) return@runOnUiThread
                result.fold({
                    entries=it
                    stack.clear()
                    stack.addAll(target)
                    library(selected)
                }, { error ->
                    library(dir)
                    AlertDialog.Builder(this).setTitle("无法读取 · " + (dir?.name ?: "共享目录"))
                        .setMessage(Remote.explain(error))
                        .setPositiveButton("重试") { _,_ -> load(target,selected) }
                        .setNegativeButton("返回",null)
                        .setNeutralButton("连接设置") { _,_ -> connectionForm() }.show()
                })
            }
        }
    }

    private fun library(selected: RemoteFile? = null) {
        pending=false
        val page = FrameLayout(this).apply { setBackgroundColor(base) }
        val panel = FrameLayout(this)
        page.addView(panel,frame(1280,720,gravity=Gravity.CENTER))
        brand(panel,46,32)
        panel.addView(action(address) { connectionForm() },frame(207,46,1027,33))
        val refresh = action("刷新") { load(stack.toList(),grid?.selectedItem as? RemoteFile) }
        panel.addView(refresh,frame(99,46,914,33))
        if (stack.isNotEmpty()) {
            panel.addView(action(if (revealAll) "影音和 APK" else "全部文件") {
                revealAll=!revealAll
                library(grid?.selectedItem as? RemoteFile)
            },frame(135,46,766,33))
        }
        val title = stack.lastOrNull()?.name ?: "共享目录"
        val files = if (revealAll) entries else entries.filter { it.visibleByDefault }
        val trail = if (stack.isEmpty()) "我的电脑  /  ${files.size} 个目录" else
            "共享目录  /  " + stack.joinToString("  /  ") { it.name }
        panel.addView(label(trail,18,mutedText).apply {setSingleLine(); ellipsize=TextUtils.TruncateAt.START},frame(1180,30,48,105))
        panel.addView(label(title,34,Color.WHITE,true).apply {setSingleLine(); ellipsize=TextUtils.TruncateAt.END},frame(1170,55,47,137))
        panel.addView(label("方向键选择     ·     确认键打开     ·     返回键上一级",17,mutedText),frame(1040,34,48,668))
        panel.addView(label("${files.size} 项",17,accent).apply {gravity=Gravity.CENTER_VERTICAL or Gravity.END},frame(130,34,1103,668))
        val adapter = LibraryAdapter(this, files,thumbnails)
        val shelf=GridView(this).apply {
            numColumns=4
            horizontalSpacing=px(14)
            verticalSpacing=px(14)
            stretchMode=GridView.STRETCH_COLUMN_WIDTH
            clipToPadding=false
            setPadding(px(4),px(4),px(4),px(4))
            selector=ColorDrawable(Color.TRANSPARENT)
            this.adapter=adapter
            onItemClickListener=AdapterView.OnItemClickListener { _,_,pos,_ ->
                val item = files[pos]
                when {
                    item.directory -> load(stack + item)
                    item.isApk -> apkInstaller.open(item)
                    item.isMedia -> {
                        val playlist=files.filter { it.isMedia }
                        thumbnails.pause()
                        PlayerActivity.launch(this@MainActivity,playlist,playlist.indexOf(item))
                    }
                    item.isSubtitle -> message("字幕文件","播放视频时，按上下键打开菜单，选择加载外置字幕。")
                    else -> message("暂不支持此文件","请选择视频、音频或独立的 APK 安装包。")
                }
            }
        }
        grid=shelf
        shelf.setOnFocusChangeListener { _,focused -> adapter.setFocus(focused) }
        panel.addView(shelf,frame(1196,457,42,200))
        if (files.isEmpty()) {
            val hint = when {
                stack.isEmpty() -> "电脑还没有共享目录，请用 Windows 设置工具添加后刷新。"
                entries.isNotEmpty() -> "此处没有影音或 APK 安装包，可选择「全部文件」查看。"
                else -> "这里还没有文件。请在电脑上添加后刷新。"
            }
            panel.addView(label(hint,23,mutedText).apply { gravity=Gravity.CENTER },frame(1180,180,50,300))
        }
        setContentView(page)
        if (files.isNotEmpty()) {
            shelf.requestFocus()
            val index=files.indexOfFirst { it.share == selected?.share && it.path == selected.path }
            shelf.setSelection(index.coerceAtLeast(0))
        } else refresh.requestFocus()
    }

    @Deprecated("TV back key")
    override fun onBackPressed() {
        when {
            pending -> {
                request++
                if (inLibrary) library() else connectionForm()
            }
            inLibrary && stack.isNotEmpty() -> load(stack.dropLast(1),stack.last())
            returnToLibrary -> {
                returnToLibrary = false
                inLibrary = true
                library(lastTile)
            }
            else -> finish()
        }
    }

    override fun onDestroy() {
        request++
        apkInstaller.destroy()
        thumbnails.shutdown()
        io.execute { Remote.close() }
        io.shutdown()
        super.onDestroy()
    }
}
