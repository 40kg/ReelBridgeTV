package tv.reelbridge

import java.io.File
import java.io.IOException
import java.util.concurrent.CancellationException

internal object ApkTransfer {
    private const val MIN_INSTALL_SPACE = 16L * 1024 * 1024
    private const val CHANGED = "电脑上的安装包大小已变化。请刷新目录后重新选择。"
    private const val WRITE_FAILED = "无法将安装包写入电视缓存。请检查电视可用存储空间后重试。"

    fun copy(
        file: RemoteFile,
        target: File,
        cancelled: () -> Boolean,
        progress: (Long, Long) -> Unit,
        available: (File) -> Long = { it.usableSpace },
        open: () -> RemoteSource,
    ) {
        fun checkActive() {
            if (cancelled() || Thread.currentThread().isInterrupted) throw CancellationException()
        }

        checkActive()
        if (!file.isApk || file.directory) throw RemoteProblem("请选择单个 .apk 安装包。")
        Remote.validate(file, directory = false)
        val parent = target.parentFile ?: throw RemoteProblem(WRITE_FAILED)
        var created = false
        var complete = false
        try {
            open().use { source ->
                checkActive()
                val total = source.size
                if (total <= 0) throw RemoteProblem("安装包为空。请确认电脑上的文件已完整下载。")
                if (total != file.size) throw RemoteProblem(CHANGED)

                // Allow another copy for installer staging. The system checks the final installed size.
                val free = localIo { available(parent) }
                if (free < total || free - total < maxOf(total, MIN_INSTALL_SPACE))
                    throw RemoteProblem("电视存储空间不足，无法同时缓存安装包并为安装预留空间。请清理空间后重试。")
                if (!localIo { target.createNewFile() })
                    throw RemoteProblem("安装包缓存已存在。请返回目录后重试。")
                created = true
                progress(0, total)
                localIo { target.outputStream() }.use { out ->
                    val buffer = ByteArray(minOf(total, 128L * 1024).toInt())
                    var position = 0L
                    while (position < total) {
                        checkActive()
                        val length = minOf(total - position, buffer.size.toLong()).toInt()
                        val n = source.readAt(position, buffer, length)
                        checkActive()
                        if (n !in 1..length)
                            throw RemoteProblem("安装包读取不完整。请检查电脑上的文件和局域网连接后重试。")
                        localIo { out.write(buffer, 0, n) }
                        position += n
                        if (position < total) progress(position, total)
                    }
                    if (source.readAt(total, buffer, 1) > 0) throw RemoteProblem(CHANGED)
                    localIo { out.fd.sync() }
                }
                if (localIo { target.length() } != total) throw RemoteProblem(WRITE_FAILED)
            }
            checkActive()
            progress(file.size, file.size)
            checkActive()
            complete = true
        } catch (error: Exception) {
            // A blocking SMB operation may have failed after the user cancelled.
            checkActive()
            throw error
        } finally {
            if (created && !complete) target.delete()
        }
    }

    // Translate only local storage failures. SMB errors retain Remote.explain's diagnostics.
    private inline fun <T> localIo(action: () -> T): T = try {
        action()
    } catch (_: IOException) {
        throw RemoteProblem(WRITE_FAILED)
    } catch (_: SecurityException) {
        throw RemoteProblem(WRITE_FAILED)
    }
}
