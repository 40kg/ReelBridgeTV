package tv.reelbridge

import android.content.pm.PackageInstaller
import org.junit.Assert.*
import org.junit.Test

class ApkInfoTest {
    @Test fun untrustedLabelsCannotInsertLinesOrChangeTextDirection() {
        val label = ApkInfo.clean(" \n示例\u202e.apk\u2029\u0000 ")
        assertEquals("示例 .apk", label)
        assertTrue(ApkInfo.clean(null).isEmpty())
        assertTrue(ApkInfo.clean("名".repeat(1000)).length <= 96)
    }

    @Test fun systemInstallFailuresHaveActionableDescriptions() {
        assertTrue(ApkInfo.failure(PackageInstaller.STATUS_FAILURE_STORAGE).contains("空间"))
        assertTrue(ApkInfo.failure(PackageInstaller.STATUS_FAILURE_CONFLICT).contains("签名"))
        assertTrue(ApkInfo.failure(PackageInstaller.STATUS_FAILURE_INCOMPATIBLE).contains("架构"))
        assertTrue(ApkInfo.failure(PackageInstaller.STATUS_FAILURE_BLOCKED).contains("授权"))
        assertTrue(ApkInfo.failure(PackageInstaller.STATUS_FAILURE_INVALID).contains("完整"))
    }
}
