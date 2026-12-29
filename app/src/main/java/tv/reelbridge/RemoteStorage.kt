package tv.reelbridge

import com.hierynomus.msdtyp.AccessMask
import com.hierynomus.msfscc.FileAttributes
import com.hierynomus.msfscc.fileinformation.FileBasicInformation
import com.hierynomus.mssmb2.SMB2CreateDisposition.FILE_OPEN
import com.hierynomus.mssmb2.SMB2CreateOptions.FILE_OPEN_REPARSE_POINT
import com.hierynomus.mssmb2.SMB2ShareAccess
import com.hierynomus.mssmb2.SMBApiException
import com.hierynomus.protocol.commons.socket.ProxySocketFactory
import com.hierynomus.protocol.transport.TransportException
import com.hierynomus.smbj.SMBClient
import com.hierynomus.smbj.SmbConfig
import com.hierynomus.smbj.auth.AuthenticationContext
import com.hierynomus.smbj.session.Session
import com.hierynomus.smbj.share.Directory
import com.hierynomus.smbj.share.DiskShare
import com.hierynomus.smbj.share.File as SmbFile
import java.io.Closeable
import java.io.EOFException
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.util.EnumSet
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * One signed SMB session per account. Only authentication, share attachment and index updates
 * are serialized. Playback and thumbnail reads each have an independent SMB file handle.
 */
internal class RemoteStorage(private val ip: String, password: String) : Closeable {
    private val secret = password.toCharArray()
    private var current: Link? = null
    private var closed = false

    @Synchronized
    private fun link(): Link {
        if (closed) throw RemoteProblem("连接已关闭，请重新连接电脑。")
        current?.takeIf { it.connected }?.let { return it }
        current?.close()
        current = null
        return Link(ip, secret).also { current = it }
    }

    @Synchronized
    override fun close() {
        closed = true
        secret.fill('\u0000')
        current?.close()
        current = null
    }

    @Synchronized
    private fun invalidate(failed: Link) {
        if (current === failed) {
            current = null
            failed.close()
        }
    }

    private fun transient(error: Exception, link: Link): Boolean {
        if (error is RemoteProblem) return false
        if (!link.connected) return true
        return generateSequence<Throwable>(error) { it.cause }.take(10).any {
            when (it) {
                is SocketException, is SocketTimeoutException, is TimeoutException,
                is TransportException, is EOFException -> true
                is SMBApiException -> when (it.statusCode) {
                    0xC00000B5L, 0xC00000C9L, 0xC0000203L, 0xC000020CL, 0xC000035CL -> true
                    else -> false
                }
                else -> false
            }
        }
    }

    private inline fun <T> onceAfterReconnect(block: (Link) -> T): T {
        val first = link()
        return try {
            block(first)
        } catch (error: Exception) {
            if (!transient(error, first)) throw error
            invalidate(first)
            block(link())
        }
    }

    @Synchronized
    fun roots(): List<RemoteFile> {
        val previous = current
        return onceAfterReconnect { if (it === previous) it.refresh() else it.folders.toList() }
    }

    fun list(dir: RemoteFile): List<RemoteFile> = onceAfterReconnect { it.list(dir) }

    fun open(file: RemoteFile): RemoteSource = onceAfterReconnect { initial ->
        object : RemoteSource {
            private var owner = initial
            private var stream = initial.open(file)
            override val size = stream.size

            override fun readAt(offset: Long, buffer: ByteArray, length: Int): Int {
                owner.checkShare(file.share)
                return try {
                    stream.readAt(offset, buffer, length)
                } catch (error: Exception) {
                    if (!transient(error, owner)) throw error
                    invalidate(owner)
                    owner = link()
                    val replacement = owner.open(file)
                    if (replacement.size != size || replacement.modified != stream.modified) {
                        replacement.close()
                        throw RemoteProblem("播放期间文件发生变化，请刷新后重新打开。")
                    }
                    stream = replacement
                    stream.readAt(offset, buffer, length)
                }
            }

            override fun close() = stream.close()
        }
    }
}

private class Link(ip: String, secret: CharArray) : Closeable {
    private val auth = AuthenticationContext("ReelBridgeTV", secret, "")
    private val client = SMBClient(
        SmbConfig.builder()
            .withSigningEnabled(true)
            .withSigningRequired(true)
            .withDfsEnabled(false)
            .withDirectoryLeasingEnabled(false)
            .withSocketFactory(object : ProxySocketFactory(5_000) {
                override fun createSocket(address: String, port: Int): Socket {
                    if (address != ip || port != 445) throw RemoteProblem(Remote.BAD_PATH)
                    return super.createSocket(address, port)
                }
            })
            .withTimeout(12, TimeUnit.SECONDS)
            .build()
    )
    private val session: Session
    val connected: Boolean get() = session.connection.isConnected
    @Volatile var folders: List<RemoteFile> = emptyList()
        private set

    init {
        try {
            session = client.connect(ip).authenticate(auth)
            if (session.isAnonymous || session.isGuest) throw RemoteProblem(Remote.CREDENTIALS)
            refresh()
        } catch (error: Throwable) {
            close()
            throw error
        }
    }

    @Synchronized
    private fun share(name: String) = session.connectShare(name) as? DiskShare
        ?: throw RemoteProblem(Remote.MISSING_SHARE)

    fun refresh(): List<RemoteFile> {
        val index = try {
            share("ReelBridgeTV").safeOpen("index.json").use { it.readLimited(1024 * 1024) }
        } catch (error: SMBApiException) {
            when (error.statusCode) {
                0xC000000FL, 0xC0000034L, 0xC000003AL -> throw RemoteProblem(Remote.MISSING_SHARE)
                else -> throw error
            }
        }
        folders = Remote.parseIndex(index)
        return folders.toList()
    }

    fun checkShare(name: String) {
        if (folders.none { it.share == name }) throw RemoteProblem(Remote.MISSING_SHARE)
    }

    fun list(dir: RemoteFile): List<RemoteFile> {
        checkShare(dir.share)
        val path = dir.path.replace('/', '\\')
        val prefix = if (dir.path.isEmpty()) "" else dir.path + "/"
        return share(dir.share).withParents(path) {
            safeDirectory(path).use { directory ->
                directory.iterator().asSequence().mapNotNull { entry ->
                    val name = entry.fileName
                    val attrs = entry.fileAttributes
                    if (!Remote.validSegment(name) || attrs.reparse()) return@mapNotNull null
                    val isDir = attrs and FileAttributes.FILE_ATTRIBUTE_DIRECTORY.value != 0L
                    RemoteFile(dir.share, prefix + name, name, isDir, entry.endOfFile,
                        entry.lastWriteTime.toEpochMillis())
                }.toList()
            }
        }
    }

    fun open(file: RemoteFile): SmbSource {
        checkShare(file.share)
        val path = file.path.replace('/', '\\')
        return share(file.share).withParents(path) { safeOpen(path) }
    }

    override fun close() {
        auth.password.fill('\u0000')
        runCatching { client.close() }
    }
}

private fun Long.reparse() = this and FileAttributes.FILE_ATTRIBUTE_REPARSE_POINT.value != 0L

private fun DiskShare.safeDirectory(path: String): Directory {
    val handle = openDirectory(path, EnumSet.of(AccessMask.FILE_READ_ATTRIBUTES, AccessMask.FILE_LIST_DIRECTORY),
        null, EnumSet.of(SMB2ShareAccess.FILE_SHARE_READ, SMB2ShareAccess.FILE_SHARE_WRITE),
        FILE_OPEN, EnumSet.of(FILE_OPEN_REPARSE_POINT))
    try {
        if (handle.getFileInformation(FileBasicInformation::class.java).fileAttributes.reparse())
            throw RemoteProblem(Remote.BAD_PATH)
        return handle
    } catch (error: Throwable) {
        handle.closeSilently()
        throw error
    }
}

// Recheck each ancestor, including when a previously listed folder has since been replaced
// by a junction. Hold the non-delete-sharing handles until the target has been opened.
private inline fun <T> DiskShare.withParents(path: String, block: DiskShare.() -> T): T {
    val parents = mutableListOf<Directory>()
    try {
        path.forEachIndexed { index, c ->
            if (c == '\\') parents.add(safeDirectory(path.substring(0, index)))
        }
        return block()
    } finally {
        parents.asReversed().forEach { it.closeSilently() }
    }
}

private fun DiskShare.safeOpen(path: String): SmbSource {
    val handle = openFile(path, EnumSet.of(AccessMask.FILE_READ_DATA, AccessMask.FILE_READ_ATTRIBUTES),
        null, SMB2ShareAccess.ALL, FILE_OPEN, EnumSet.of(FILE_OPEN_REPARSE_POINT))
    try {
        val info = handle.fileInformation
        if (info.basicInformation.fileAttributes.reparse()) throw RemoteProblem(Remote.BAD_PATH)
        return SmbSource(handle, info.standardInformation.endOfFile, info.basicInformation.lastWriteTime.windowsTimeStamp)
    } catch (error: Throwable) {
        handle.closeSilently()
        throw error
    }
}

private class SmbSource(
    private val handle: SmbFile,
    override val size: Long,
    val modified: Long,
) : RemoteSource {
    override fun readAt(offset: Long, buffer: ByteArray, length: Int): Int =
        handle.read(buffer, offset, 0, length)

    override fun close() = handle.closeSilently()
}
