package tv.reelbridge

import android.app.Dialog
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.Window
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView

/** One remote-control friendly dialog throughout transfer, review and system hand-off. */
internal class InstallPanel(private val host: MainActivity, onCancel: () -> Unit) {
    private val dialog = Dialog(host, android.R.style.Theme_Material_Dialog_NoActionBar)
    private val body = LinearLayout(host)
    private val title = host.label("", 30, Color.WHITE, true)
    private val detail = host.label("", 20, mutedText)
    private val bar = ProgressBar(host, null, android.R.attr.progressBarStyleHorizontal)
    private val actions = LinearLayout(host)
    private fun px(n: Int) = host.px(n)
    private fun row(height: Int, margin: Int = 0) =
        LinearLayout.LayoutParams(FILL_PARENT, if (height < 0) height else px(height)).apply { topMargin = px(margin) }

    init {
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.setCanceledOnTouchOutside(false)
        dialog.setOnCancelListener { onCancel() }
        body.orientation = LinearLayout.VERTICAL
        body.setPadding(px(36), px(28), px(36), px(32))
        body.background = host.box(0xff132131.toInt(), 24, 0xff324456.toInt())
        body.addView(host.label("REELBRIDGE   /   APK", 16, accent, true), row(24))
        title.oneLine()
        body.addView(title, row(54, 6))
        detail.setLineSpacing(px(5).toFloat(), 1f)
        body.addView(detail, row(FIT, 12))
        body.addView(bar, row(16, 14))
        actions.gravity = Gravity.END
        body.addView(actions, row(54, 28))
        dialog.setContentView(body)
        dialog.show()
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setLayout(px(720), FIT)
            setDimAmount(0.68f)
            addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    private fun TextView.oneLine() {
        setSingleLine()
        ellipsize = TextUtils.TruncateAt.MIDDLE
    }

    fun show(
        heading: String, description: String, back: String = "取消",
        progress: Boolean = false, action: String? = null, proceed: (() -> Unit)? = null,
    ) {
        title.text = heading
        detail.text = description
        bar.visibility = if (progress) ProgressBar.VISIBLE else ProgressBar.GONE
        bar.isIndeterminate = progress
        actions.removeAllViews()
        val cancel = host.action(back) { dialog.cancel() }
        actions.addView(cancel, LinearLayout.LayoutParams(px(154), FILL_PARENT))
        if (action != null && proceed != null) {
            val button = host.action(action, true) { proceed() }
            actions.addView(button, LinearLayout.LayoutParams(px(196), FILL_PARENT).apply { leftMargin = px(16) })
            button.requestFocus()
        } else cancel.requestFocus()
    }

    fun transfer(percent: Int) {
        title.text = if (percent == 100) "正在核验安装包" else "正在读取安装包    $percent%"
        bar.isIndeterminate = percent == 100
        bar.progress = percent
    }

    fun dismiss() = dialog.dismiss()
}
