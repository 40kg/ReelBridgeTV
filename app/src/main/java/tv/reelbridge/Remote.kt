package tv.reelbridge

import com.hierynomus.mssmb2.SMBApiException
import com.hierynomus.protocol.transport.TransportException
import org.json.JSONException
import org.json.JSONObject
import java.io.Closeable
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.Locale
import java.util.concurrent.TimeoutException

data class RemoteFile(
    val share: String,
    val path: String,
    val name: String,
    val directory: Boolean,
    val size: Long = 0,
    val modified: Long = 0,
)

/** Blocking operations. A successful login replaces the complete connection and its URL namespace. */
object Remote {
    @Volatile var lastError: String? = null
    @Volatile private var active: Account? = null
    private var generation = 0L

    private class Account(ip: String, password: String) : Closeable {
        val storage = RemoteStorage(ip, password)
        private var proxy: RemoteHttp? = null
        private var closed = false

        @Synchronized
        fun url(file: RemoteFile, thumbnail: Boolean): String {
            if (closed) throw RemoteProblem(NOT_CONNECTED)
            val service = proxy ?: RemoteHttp(storage::open) { error ->
                synchronized(Remote) {
                    if (active === this) lastError = explain(error)
                }
            }.also { proxy = it }
            return service.url(file, thumbnail)
        }

        @Synchronized
        override fun close() {
            closed = true
            proxy?.close()
            storage.close()
        }
    }

    fun connect(ip: String, password: String): List<RemoteFile> {
        val host = ip.trim()
        if (!isLanIp(host)) throw RemoteProblem("请输入电脑的局域网 IPv4 地址，例如 192.168.1.20。")
        if (password.isEmpty()) throw RemoteProblem(CREDENTIALS)
        val id = synchronized(this) { ++generation }
        val candidate = Account(host, password)
        val roots = try {
            candidate.storage.roots()
        } catch (error: Throwable) {
            candidate.close()
            throw error
        }
        val old = synchronized(this) {
            if (id != generation) {
                candidate.close()
                throw RemoteProblem(NOT_CONNECTED)
            }
            val previous = active
            active = candidate
            lastError = null
            previous
        }
        old?.close()
        return roots
    }

    private fun account() = active ?: throw RemoteProblem(NOT_CONNECTED)
    fun roots(): List<RemoteFile> = account().storage.roots()

    fun list(dir: RemoteFile): List<RemoteFile> {
        validate(dir, directory = true)
        return account().storage.list(dir)
    }

    fun url(file: RemoteFile): String {
        validate(file, directory = false)
        return account().url(file, thumbnail = false)
    }

    fun thumbnailUrl(file: RemoteFile): String {
        validate(file, directory = false)
        return account().url(file, thumbnail = true)
    }

    fun read(file: RemoteFile, maxBytes: Int): ByteArray {
        validate(file, directory = false)
        return account().storage.open(file).use { it.readLimited(maxBytes) }
    }

    /** Blocking. The caller supplies a new, private cache path and owns it only after success. */
    fun downloadApk(
        file: RemoteFile,
        target: File,
        cancelled: () -> Boolean,
        progress: (Long, Long) -> Unit,
    ) {
        ApkTransfer.copy(file, target, cancelled, progress) { account().storage.open(file) }
    }

    fun close() {
        val old = synchronized(this) {
            ++generation
            val previous = active
            active = null
            lastError = null
            previous
        }
        old?.close()
    }

    internal fun isLanIp(ip: String): Boolean {
        val parts = ip.split('.')
        if (parts.size != 4) return false
        val bytes = parts.map {
            if (it.length !in 1..3 || it.any { c -> c !in '0'..'9' } || (it.length > 1 && it[0] == '0'))
                return false
            it.toInt().takeIf { n -> n <= 255 } ?: return false
        }
        return when (bytes[0]) {
            10 -> true
            172 -> bytes[1] in 16..31
            192 -> bytes[1] == 168
            169 -> bytes[1] == 254
            else -> false
        }
    }

    internal fun validSegment(name: String): Boolean =
        name.length in 1..255 && !name.endsWith('.') && !name.endsWith(' ') &&
            name.none { it < ' ' || it in "\\/:*?\"<>|" }

    internal fun validate(file: RemoteFile, directory: Boolean) {
        val validPath = if (file.path.isEmpty()) directory else
            file.path.length <= 32767 && file.path.split('/').all(::validSegment) &&
                file.path.substringAfterLast('/') == file.name
        if (file.directory != directory || !sharePattern.matches(file.share) || !validPath)
            throw RemoteProblem(BAD_PATH)
    }

    internal fun parseIndex(bytes: ByteArray): List<RemoteFile> {
        val json = try {
            JSONObject(bytes.toString(Charsets.UTF_8).removePrefix("\uFEFF"))
        } catch (_: JSONException) {
            throw RemoteProblem(BAD_INDEX)
        }
        if (json.opt("version") != 1) throw RemoteProblem(BAD_INDEX)
        val folders = json.optJSONArray("folders") ?: throw RemoteProblem(BAD_INDEX)
        val seen = HashSet<String>()
        return List(folders.length()) { i ->
            val folder = folders.optJSONObject(i) ?: throw RemoteProblem(BAD_INDEX)
            val share = folder.opt("share") as? String ?: throw RemoteProblem(BAD_INDEX)
            val name = folder.opt("name") as? String ?: throw RemoteProblem(BAD_INDEX)
            if (name.isBlank() || name.any { it < ' ' } || !sharePattern.matches(share) ||
                !seen.add(share.lowercase(Locale.ROOT))) throw RemoteProblem(BAD_INDEX)
            RemoteFile(share, "", name, true)
        }
    }

    // Never echo exception messages. Networking libraries can include user input and paths.
    fun explain(error: Throwable): String {
        val causes = generateSequence(error) { it.cause }.take(12).toList()
        causes.filterIsInstance<RemoteProblem>().firstOrNull()?.let { return it.message ?: IO_FAILURE }
        val status = causes.filterIsInstance<SMBApiException>().firstOrNull()?.statusCode
        return when (status) {
            0xC000006DL, 0xC0000064L, 0xC000006AL -> CREDENTIALS
            0xC0000234L -> "专用账号已锁定。请停止重试，等待电脑解除锁定或联系管理员，再核对专用密码。"
            0xC0000071L, 0xC0000224L -> "专用密码已过期或必须更改。请在电脑端点「重置密码」，再输入新密码。"
            0xC000006EL, 0xC0000072L, 0xC0000193L, 0xC000015BL ->
                "Windows 限制了专用账号登录。请在电脑端运行「连接自检」，检查账号状态与网络登录权限。"
            0xC0000022L, 0xC0000061L ->
                "没有读取权限。请在电脑端运行「连接自检」，检查共享权限及该文件夹的读取权限和继承设置。"
            0xC00000CCL, 0xC00000BEL -> MISSING_SHARE
            0xC000000FL, 0xC0000034L, 0xC000003AL, 0xC0000123L, 0xC0000225L ->
                "文件或目录找不到。请确认磁盘在线、文件未移动，再返回上级刷新。"
            0xC0000043L -> "文件正被独占使用。请在电脑上关闭占用它的程序后重试。"
            0xC000A000L -> "共享签名校验失败。请核对电脑 IP 和 Windows 文件共享设置。"
            0xC00000B5L, 0xC00000C9L, 0xC0000203L, 0xC000020CL, 0xC000035CL -> OFFLINE
            else -> when {
                causes.any { it is SecurityException } -> "网络访问受限。请在电视设置中允许此应用访问局域网。"
                causes.any { it is NoRouteToHostException } ->
                    "无法到达电脑。请确认电视已联网、IP 正确，且两端在同一家庭网络，未开启访客隔离。"
                causes.any { it is ConnectException } ->
                    "未能连接文件共享。请确认电脑 IP 正确，在电脑端点「连接自检」，检查共享服务和 TCP 445。"
                causes.any { it is TimeoutException || it is SocketTimeoutException ||
                    it is UnknownHostException || it is SocketException || it is TransportException } -> OFFLINE
                else -> IO_FAILURE
            }
        }
    }

    private val sharePattern = Regex("RBT_[a-zA-Z0-9_-]{1,48}")
    private const val NOT_CONNECTED = "尚未连接电脑，请返回设置重新连接。"
    private const val BAD_INDEX = "目录清单无效或版本不支持，请用配套的电脑设置工具重新保存目录。"
    private const val IO_FAILURE = "读取失败。请检查电脑磁盘和网络，返回目录刷新后重试。"
    private const val OFFLINE = "连接超时或已断开。请确认电脑已唤醒、IP 正确、两端在同一局域网，再用电脑端「连接自检」检查防火墙和 TCP 445。"
    internal const val CREDENTIALS = "登录失败。请核对电脑工具生成的专用密码，必要时重新设置密码。"
    internal const val MISSING_SHARE = "找不到共享目录，请在电脑端重新保存目录，再回到电视刷新。"
    internal const val BAD_PATH = "此路径不在可访问的目录内，请返回上级刷新。"
}

internal class RemoteProblem(message: String) : IOException(message)

internal fun RemoteSource.readLimited(maxBytes: Int): ByteArray {
    if (size !in 0..maxBytes.toLong()) throw RemoteProblem("文件过大，无法加载。请选择较小的文件。")
    val result = ByteArray(size.toInt())
    var offset = 0
    val buffer = ByteArray(minOf(64 * 1024, result.size))
    while (offset < result.size) {
        val n = readAt(offset.toLong(), buffer, minOf(result.size - offset, buffer.size))
        if (n <= 0) throw EOFException()
        buffer.copyInto(result, offset, 0, n)
        offset += n
    }
    return result
}
