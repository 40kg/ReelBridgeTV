package tv.reelbridge

import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.os.Build
import java.io.File

internal data class ApkInfo(
    val packageName: String,
    val title: String,
    val version: String,
    val previous: String?,
    val sameApp: Boolean,
) {
    @Suppress("DEPRECATION")
    companion object {
        private fun PackageInfo.code() = if (Build.VERSION.SDK_INT >= 28) longVersionCode else versionCode.toLong()
        private fun PackageInfo.version() = clean(versionName).take(32).ifBlank { code().toString() }

        // Only display one line of text supplied by the selected package.
        fun clean(value: CharSequence?): String = value?.take(96)?.toString()
            ?.replace(Regex("[\\p{Cc}\\p{Cf}\\p{Zl}\\p{Zp}]"), " ")?.trim().orEmpty()

        private fun PackageInfo.signers() = if (Build.VERSION.SDK_INT >= 28)
            signingInfo?.apkContentsSigners?.toSet().orEmpty() else signatures?.toSet().orEmpty()

        private fun PackageInfo.canReplace(old: PackageInfo): Boolean {
            val prior = old.signers()
            if (prior.isEmpty()) return false
            if (prior == signers()) return true
            // A legitimate signing-key rotation has a platform-verified signing lineage.
            return Build.VERSION.SDK_INT >= 28 && prior.size == 1 &&
                signingInfo?.signingCertificateHistory?.contains(prior.first()) == true
        }

        fun inspect(host: MainActivity, apk: File): ApkInfo {
            val pm = host.packageManager
            val flags = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES
                else PackageManager.GET_SIGNATURES
            val info = pm.getPackageArchiveInfo(apk.path, flags)
                ?: throw RemoteProblem("无法识别安装包或签名。请重新复制完整的 APK，再刷新目录。")
            if (info.signers().isEmpty()) throw RemoteProblem("安装包缺少有效签名。请选择来源可信的完整 APK 文件。")
            val app = info.applicationInfo ?: throw RemoteProblem("缺少应用信息，请确认安装包完整。")
            if (Build.VERSION.SDK_INT >= 24 && app.minSdkVersion > Build.VERSION.SDK_INT)
                throw RemoteProblem("这个应用需要 Android API ${app.minSdkVersion} 或更高版本。当前电视为 API ${Build.VERSION.SDK_INT}。")
            val own = info.packageName == host.packageName
            // Android can hide unrelated installed packages. The installer always makes the final decision.
            val installed = try { pm.getPackageInfo(info.packageName, flags) }
                catch (_: PackageManager.NameNotFoundException) { null }
            if (own && installed == null)
                throw RemoteProblem("无法核验当前 ReelBridge TV 的签名，请重新打开应用后重试。")
            if (installed != null) {
                if (!info.canReplace(installed))
                    throw RemoteProblem("签名不一致，无法覆盖更新。请使用原发布者签名的安装包。")
                if (info.code() < installed.code())
                    throw RemoteProblem("所选版本 ${info.version()} 低于已安装的 ${installed.version()}。请选择更新的 APK。")
            }
            app.sourceDir = apk.path
            app.publicSourceDir = apk.path
            val name = if (own) "ReelBridge TV" else runCatching { clean(app.loadLabel(pm)) }
                .getOrDefault("").ifBlank { info.packageName }
            return ApkInfo(info.packageName, name, info.version(), installed?.version(), own)
        }

        fun failure(status: Int) = when (status) {
            PackageInstaller.STATUS_FAILURE_BLOCKED ->
                "系统阻止了安装。请检查电视的安装来源授权、家长控制或设备管理限制。"
            PackageInstaller.STATUS_FAILURE_CONFLICT ->
                "与已安装应用冲突。请核对签名是否一致，确认所选版本不低于已安装版本。"
            PackageInstaller.STATUS_FAILURE_INCOMPATIBLE ->
                "此安装包与电视不兼容。请检查 Android 版本、处理器架构和应用要求。"
            PackageInstaller.STATUS_FAILURE_INVALID ->
                "安装包或签名无效。请使用完整的独立 APK，分包中的单个文件无法单独安装。"
            PackageInstaller.STATUS_FAILURE_STORAGE ->
                "电视存储空间不足。请清理空间，再重新选择 APK。"
            PackageInstaller.STATUS_FAILURE_TIMEOUT ->
                "系统安装超时，请检查电视存储空间后重试。"
            else -> "系统未能安装应用。请检查安装包是否完整、签名与电视系统是否兼容。"
        }
    }
}
