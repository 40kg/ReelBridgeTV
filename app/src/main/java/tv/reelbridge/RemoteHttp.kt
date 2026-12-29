package tv.reelbridge

import java.io.BufferedInputStream
import java.io.Closeable
import java.io.IOException
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLConnection
import java.security.SecureRandom
import java.util.Locale
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

internal interface RemoteSource : Closeable {
    val size: Long
    fun readAt(offset: Long, buffer: ByteArray, length: Int): Int
}

/** A capability URL identifies exactly one file, never a client-supplied SMB path. */
internal class RemoteHttp(
    private val open: (RemoteFile) -> RemoteSource,
    private val failed: (Throwable) -> Unit,
) : Closeable {
    private val listener = ServerSocket(0, 12, InetAddress.getByName("127.0.0.1"))
    private val sockets = mutableSetOf<Socket>()
    private val random = SecureRandom()
    private val files = LinkedHashMap<String, RemoteFile>(64, 0.75f, true)
    private var playback: String? = null
    private val workers = ThreadPoolExecutor(
        0, 8, 15, TimeUnit.SECONDS, SynchronousQueue(),
        java.util.concurrent.ThreadFactory { Thread(it, "ReelBridge read").apply { isDaemon = true } }
    )

    init {
        Thread({ accept() }, "ReelBridge loopback").apply { isDaemon = true }.start()
    }

    @Synchronized
    fun url(file: RemoteFile, thumbnail: Boolean = false): String {
        if (listener.isClosed) throw IOException("closed")
        val token = ByteArray(24).also(random::nextBytes).joinToString("") {
            ((it.toInt() and 255) + 256).toString(16).substring(1)
        }
        val extension = file.name.substringAfterLast('.', "").lowercase(Locale.ROOT)
            .takeIf { it.matches(Regex("[a-z0-9]{1,12}")) } ?: "bin"
        val path = "/$token.$extension"
        // Bound memory even when scrolling through thousands of thumbnails.
        if (!thumbnail) playback = path
        if (files.size >= 1024) files.remove(files.keys.first { it != playback })
        files[path] = file
        return "http://127.0.0.1:" + listener.localPort + path
    }

    private fun accept() {
        while (!listener.isClosed) {
            val peer = try { listener.accept() } catch (_: IOException) { break }
            synchronized(this) {
                if (listener.isClosed) {
                    peer.close()
                    return
                }
                sockets.add(peer)
            }
            try {
                workers.execute {
                    try {
                        peer.use { serve(it) }
                    } catch (_: IOException) {
                        // A seek or cancelled thumbnail closes the HTTP socket normally.
                    } finally {
                        synchronized(this) { sockets.remove(peer) }
                    }
                }
            } catch (_: RejectedExecutionException) {
                synchronized(this) { sockets.remove(peer) }
                runCatching { peer.close() }
            }
        }
    }

    @Synchronized
    override fun close() {
        runCatching { listener.close() }
        files.clear()
        playback = null
        sockets.forEach { runCatching { it.close() } }
        sockets.clear()
        workers.shutdownNow()
    }

    private fun serve(peer: Socket) {
        peer.soTimeout = 5_000
        val input = BufferedInputStream(peer.getInputStream())
        val out = peer.getOutputStream()
        val header = StringBuilder()
        while (!header.endsWith("\r\n\r\n")) {
            val c = input.read()
            if (c < 0) return
            if (header.length >= 16_384) return out.reply("431 Request Header Fields Too Large")
            header.append(c.toChar())
        }
        val lines = header.toString().split("\r\n")
        val request = lines[0].split(' ')
        if (request.size != 3) return out.reply("400 Bad Request")
        if (request[0] != "GET" && request[0] != "HEAD")
            return out.reply("405 Method Not Allowed", extra = "Allow: GET, HEAD\r\n")
        val file = synchronized(this) { files[request[1]] } ?: return out.reply("404 Not Found")
        fun report(error: Exception) {
            // An old thumbnail or an interrupted previous item must not stop single-file repeat.
            if (synchronized(this) { playback == request[1] }) failed(error)
        }
        val ranges = lines.drop(1).filter { it.startsWith("Range:", ignoreCase = true) }
        if (ranges.size > 1) return out.reply("400 Bad Request")
        val source = try {
            open(file)
        } catch (error: Exception) {
            report(error)
            return out.reply("502 Bad Gateway")
        }
        try {
            val size = source.size
            val partial = ranges.isNotEmpty()
            val range = if (!partial) 0L until size else parseRange(ranges.first().substringAfter(':').trim(), size)
                ?: return out.reply("416 Range Not Satisfiable", extra = "Content-Range: bytes */$size\r\n")
            val count = range.last - range.first + 1
            val mime = URLConnection.guessContentTypeFromName(request[1]) ?: "application/octet-stream"
            val extra = "Content-Type: $mime\r\n" +
                if (partial) "Content-Range: bytes " + range.first + "-" + range.last + "/$size\r\n" else ""
            out.reply(if (partial) "206 Partial Content" else "200 OK", count, extra)
            if (request[0] == "HEAD" || count == 0L) return
            var position = range.first
            // Send the demuxer its first bytes quickly, then amortize signed SMB round trips
            // on continuous reads. Thumbnail requests often stop after the first few blocks.
            val isPlayback = synchronized(this) { playback == request[1] }
            val block = if (!isPlayback) 64 * 1024 else if (file.isAudio) 128 * 1024 else 512 * 1024
            val buffer = ByteArray(minOf(count, block.toLong()).toInt())
            while (position <= range.last && !listener.isClosed) {
                val limit = if (position == range.first) 64 * 1024 else buffer.size
                val n = try {
                    source.readAt(position, buffer, minOf(limit.toLong(), range.last - position + 1).toInt())
                        .also { if (it <= 0) throw IOException("Unexpected EOF") }
                } catch (error: Exception) {
                    report(error)
                    return // truncated Content-Length makes the player detect an interrupted transfer
                }
                out.write(buffer, 0, n)
                position += n
            }
        } finally {
            runCatching { source.close() }
        }
    }

    private fun OutputStream.reply(status: String, length: Long = 0, extra: String = "") {
        write(("HTTP/1.1 $status\r\nContent-Length: $length\r\nAccept-Ranges: bytes\r\n" +
            "Connection: close\r\nCache-Control: no-store\r\n$extra\r\n").toByteArray(Charsets.US_ASCII))
    }

    companion object {
        private val rangePattern = Regex("bytes=([0-9]*)-([0-9]*)", RegexOption.IGNORE_CASE)

        /** RFC 9110 single byte range. VLC and the Android extractor both seek this way. */
        internal fun parseRange(header: String, size: Long): LongRange? {
            if (size <= 0) return null
            val (left, right) = rangePattern.matchEntire(header)?.destructured ?: return null
            if (left.isEmpty()) {
                val suffix = right.toLongOrNull()?.takeIf { it > 0 } ?: return null
                return (size - suffix).coerceAtLeast(0) until size
            }
            val start = left.toLongOrNull() ?: return null
            val end = if (right.isEmpty()) size - 1 else right.toLongOrNull() ?: return null
            if (start > end || start >= size) return null
            return start..minOf(end, size - 1)
        }
    }
}
