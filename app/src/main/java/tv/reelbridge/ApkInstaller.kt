package tv.reelbridge

import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.text.format.Formatter
import java.io.File
import java.io.IOException
import java.util.concurrent.Executor

internal class ApkInstaller(private val host: MainActivity, private val io: Executor) {
    private val cache by lazy { ApkCache(File(host.cacheDir, "install")) }
    private val installer get() = host.packageManager.packageInstaller
    private var panel: InstallPanel? = null
    @Volatile private var target: File? = null
    private var awaitingSettings: ApkInfo? = null
    private var confirmation: Intent? = null
    private var resumed = false
    private var sessionId = -1

    fun restoreReview() {
        // Some TV systems terminate the requesting process as soon as the user grants permission.
        io.execute {
            val apk = cache.recover(System.currentTimeMillis()) ?: return@execute
            val info = runCatching { ApkInfo.inspect(host, apk) }.getOrNull()
            host.runOnUiThread {
                if (host.isFinishing || host.isDestroyed || panel != null || info == null) {
                    apk.delete()
                } else {
                    target = apk
                    panel = InstallPanel(host, ::close)
                    review(info, true)
                }
            }
        }
    }

    fun open(file: RemoteFile) {
        if (panel != null || !file.isApk) return
        val apk = cache.newFile()
        target = apk
        val view = InstallPanel(host, ::close)
        panel = view
        val size = Formatter.formatFileSize(host, file.size)
        view.show("正在读取安装包", "${ApkInfo.clean(file.name)}\n$size    ·    可按返回键取消", progress = true)
        io.execute {
            var lastPercent = -1
            try {
                if (!cache.directory.isDirectory && !cache.directory.mkdirs())
                    throw RemoteProblem("无法创建安装缓存。请检查电视可用存储空间。")
                Remote.downloadApk(file, apk, { target !== apk }) { done, total ->
                    val percent = (done * 100.0 / total).toInt()
                    if (lastPercent != percent) {
                        lastPercent = percent
                        host.runOnUiThread { if (target === apk) view.transfer(percent) }
                    }
                }
                val info = try { ApkInfo.inspect(host, apk) }
                    catch (problem: RemoteProblem) { throw problem }
                    catch (_: Exception) { throw RemoteProblem("无法读取应用信息，请确认文件是完整的独立 APK。") }
                host.runOnUiThread { if (target === apk) review(info) }
            } catch (error: Exception) {
                host.runOnUiThread { if (target === apk) failure(Remote.explain(error)) }
            } finally {
                if (target !== apk) apk.delete()
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun allowed() = if (Build.VERSION.SDK_INT >= 26) {
        runCatching { host.packageManager.canRequestPackageInstalls() }.getOrDefault(false)
    } else {
        runCatching {
            Settings.Secure.getInt(host.contentResolver, Settings.Secure.INSTALL_NON_MARKET_APPS, 1) != 0
        }.getOrDefault(false)
    }

    private fun review(info: ApkInfo, returned: Boolean = false) {
        val update = info.previous != null
        val title = if (info.sameApp) "更新 ReelBridge TV" else if (update) "更新应用" else "安装应用"
        val versions = if (update) "已安装 ${info.previous}    →    ${info.version}" else "版本 ${info.version}"
        val description = "${info.title.take(42)}\n${info.packageName}\n$versions"
        if (!allowed()) {
            val tip = when {
                returned -> "仍未获得授权。若设置中没有此选项，电视可能限制了第三方安装。"
                Build.VERSION.SDK_INT < 26 -> "请检查电视安全设置中的「未知来源」。仅安装可信应用，完成后可恢复原设置。"
                else -> "请允许 ReelBridge TV 安装未知应用，然后按返回键。若回到电视桌面，请重新打开本应用继续。"
            }
            panel?.show("需要安装权限", "$description\n\n$tip", action = "打开设置") {
                settings(info)
            }
        } else {
            val tip = if (info.sameApp) "签名检查通过。更新时应用会关闭，安装完成后请重新打开。"
                else "仅安装来源可信的应用。下一步请在系统安装界面确认。"
            panel?.show(title, "$description\n\n$tip", action = if (update) "继续更新" else "继续安装") {
                if (allowed()) stage(info) else review(info, true)
            }
        }
    }

    private fun settings(info: ApkInfo) {
        val choices = if (Build.VERSION.SDK_INT >= 26) listOf(
            Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${host.packageName}")),
            Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES),
            Intent(Settings.ACTION_SECURITY_SETTINGS),
        ) else listOf(Intent(Settings.ACTION_SECURITY_SETTINGS))
        target = cache.park(target ?: return)
        awaitingSettings = info
        for (intent in choices) {
            if (runCatching { host.startActivity(intent) }.isSuccess) return
        }
        awaitingSettings = null
        failure("电视无法打开安装来源设置。请在系统的安全设置中查找「安装未知应用」，确认此设备支持第三方安装。")
    }

    fun pause() { resumed = false }

    fun resume() {
        resumed = true
        awaitingSettings?.let {
            awaitingSettings = null
            target = target?.let(cache::unpark)
            review(it, true)
        }
        confirmIfVisible()
    }

    // Stage the exact private file reviewed above. The installer never gets network credentials,
    // an SMB URL, a shared storage path or access to any other file.
    private fun stage(info: ApkInfo) {
        val apk = target ?: return
        panel?.show("正在准备安装", info.title, progress = true)
        io.execute {
            var id = -1
            try {
                if (target !== apk) return@execute
                if (!apk.isFile) throw RemoteProblem("缓存已被电视清理，请重新选择安装包。")
                val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
                    setAppPackageName(info.packageName)
                    setSize(apk.length())
                    if (Build.VERSION.SDK_INT >= 31)
                        setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_REQUIRED)
                }
                id = installer.createSession(params)
                installer.openSession(id).use { session ->
                    session.openWrite("base.apk", 0, apk.length()).use { out ->
                        apk.inputStream().use { input ->
                            val buffer = ByteArray(128 * 1024)
                            while (target === apk) {
                                val count = input.read(buffer)
                                if (count < 0) break
                                out.write(buffer, 0, count)
                            }
                        }
                        if (target === apk) session.fsync(out)
                    }
                }
                host.runOnUiThread {
                    if (target !== apk) abandon(id)
                    else commit(id)
                }
            } catch (e: Exception) {
                if (id >= 0) abandon(id)
                host.runOnUiThread { if (target === apk) failure(installError(e)) }
            } finally {
                apk.delete()
            }
        }
    }

    private fun commit(id: Int) {
        sessionId = id
        try {
            installer.openSession(id).use { InstallResultReceiver.commit(host, this, id, it) }
            panel?.show("等待系统安装", "请在电视的系统安装界面确认。若没有出现安装界面，请检查电视的安装限制。", progress = true)
        } catch (e: Exception) {
            failure(installError(e))
        }
    }

    private fun installError(e: Exception) = when (e) {
        is RemoteProblem -> Remote.explain(e)
        is SecurityException -> ApkInfo.failure(PackageInstaller.STATUS_FAILURE_BLOCKED)
        is IOException -> "无法写入系统安装区。请检查电视剩余空间，并重新选择 APK。"
        else -> "无法启动系统安装程序。请检查电视是否支持安装 APK，以及系统安装程序是否启用。"
    }

    @Suppress("DEPRECATION")
    fun result(id: Int, status: Int, intent: Intent): Boolean {
        if (sessionId != id || panel == null) return false
        if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            confirmation = intent.getParcelableExtra(Intent.EXTRA_INTENT)
            if (confirmation == null) failure("电视没有提供安装确认界面，请检查系统安装程序。")
            else confirmIfVisible()
        } else {
            sessionId = -1
            when (status) {
                PackageInstaller.STATUS_SUCCESS -> panel?.show("安装完成", "可在电视的应用列表中查看。", "返回目录")
                PackageInstaller.STATUS_FAILURE_ABORTED -> close()
                else -> failure(ApkInfo.failure(status))
            }
        }
        return true
    }

    private fun confirmIfVisible() {
        if (!resumed) return
        val prompt = confirmation ?: return
        confirmation = null
        try { host.startActivity(prompt) }
        catch (_: RuntimeException) { failure("无法打开系统安装界面，请确认电视允许安装第三方应用。") }
    }

    private fun abandon(id: Int) {
        runCatching { installer.abandonSession(id) }
    }

    private fun discard() {
        val apk = target
        target = null
        apk?.delete()
        awaitingSettings = null
        confirmation = null
        if (sessionId >= 0) abandon(sessionId)
        sessionId = -1
    }

    private fun failure(reason: String) {
        discard()
        panel?.show("无法安装", reason, "返回目录")
    }

    private fun close() {
        discard()
        panel?.dismiss()
        panel = null
    }

    fun destroy() {
        if (awaitingSettings != null && !host.isFinishing) target = null
        close()
    }
}
