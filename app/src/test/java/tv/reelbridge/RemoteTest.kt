package tv.reelbridge

import com.hierynomus.mssmb2.SMB2MessageCommandCode
import com.hierynomus.mssmb2.SMBApiException
import java.io.EOFException
import java.io.IOException
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.SocketTimeoutException
import java.net.URL
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class RemoteTest {
    private val movie = RemoteFile("RBT_Films-01", "目录/春天 # + 100%.MKV", "春天 # + 100%.MKV", false)

    @Test fun lanIpAcceptsOnlyPrivateIpv4Literals() {
        listOf("10.0.0.1", "172.16.0.2", "172.31.255.2", "192.168.0.1", "169.254.2.3")
            .forEach { assertTrue(it, Remote.isLanIp(it)) }
        listOf("10.0.01.1", "10.0.0.256", "10.2.1", "172.32.0.1", "172.15.1.1",
            "localhost", "127.0.0.1", "0.0.0.0", "8.8.8.8", "10.1.2.3:445", "192.168.1.1/test")
            .forEach { assertFalse(it, Remote.isLanIp(it)) }
    }

    @Test fun readsWindowsManifestWithBomAndMultipleRoots() {
        val json = """{"version":1,"folders":[{"name":"电影","share":"RBT_01"},{"name":"音乐","share":"RBT_02"}]}"""
        assertEquals(
            listOf(RemoteFile("RBT_01", "", "电影", true), RemoteFile("RBT_02", "", "音乐", true)),
            Remote.parseIndex(("\uFEFF" + json).toByteArray())
        )
        listOf("ADMIN$", "RBT_", "RBT_../test", "RBT_//host", "RBT_" + "a".repeat(49), "RBT_02")
            .forEach { name ->
                assertThrows(RemoteProblem::class.java) {
                    Remote.parseIndex(json.replace("RBT_01", name).toByteArray())
                }
            }
        assertThrows(RemoteProblem::class.java) { Remote.parseIndex(json.replace(":1,", ":2,").toByteArray()) }
    }

    @Test fun rejectEscapePathsAndPreserveValidUnicodeNames() {
        Remote.validate(movie, false)
        Remote.validate(movie.copy(path = "", directory = true), true)
        listOf("../", "./", "/", "x//", "C:/", "other\\", "x:stream/", "trailing./", "x\u0000/", ".. /")
            .forEach { prefix ->
                assertThrows(RemoteProblem::class.java) {
                    Remote.validate(movie.copy(path = prefix + movie.name), false)
                }
            }
        assertThrows(RemoteProblem::class.java) { Remote.validate(movie.copy(share = "C$"), false) }
        assertThrows(RemoteProblem::class.java) { Remote.validate(movie.copy(name = "fake.srt"), false) }
    }

    @Test fun boundedReadChecksActualLengthShortReadsAndPrematureEof() {
        val source = Synthetic(10)
        assertThrows(RemoteProblem::class.java) { source.readLimited(9) }
        assertEquals(0, source.reads)
        assertArrayEquals(ByteArray(10) { it.toByte() }, source.readLimited(10))
        assertTrue(source.reads > 1)
        assertThrows(EOFException::class.java) { Synthetic(10, fail = true).readLimited(10) }
        assertThrows(RemoteProblem::class.java) { Synthetic(9_000_000_000).readLimited(Int.MAX_VALUE) }
    }

    @Test fun singleByteRangesIncludeSuffixAndClampLastByte() {
        assertEquals(0L..0L, RemoteHttp.parseRange("bytes=0-0", 1))
        assertEquals(5L..9L, RemoteHttp.parseRange("BYTES=5-100", 10))
        assertEquals(0L..9L, RemoteHttp.parseRange("bytes=-99", 10))
        assertEquals(8L..9L, RemoteHttp.parseRange("bytes=-2", 10))
        assertEquals(5_000_000_000L..5_000_000_099L, RemoteHttp.parseRange("bytes=5000000000-", 5_000_000_100))
        assertNull(RemoteHttp.parseRange("bytes=0-", 0))
        listOf("bytes=-0", "bytes=-", "bytes=10-", "bytes=6-5", "bytes=0-1,5-7", "items=0-1",
            "bytes=0-18446744073709551616").forEach { assertNull(it, RemoteHttp.parseRange(it, 10)) }
    }

    @Test fun loopbackUsesOpaqueUrlsAndSeeksAcrossFourGiB() {
        val failed = AtomicInteger()
        val opened = AtomicInteger()
        RemoteHttp({ opened.incrementAndGet(); Synthetic(5_000_000_100) }, { failed.incrementAndGet() }).use { http ->
            val url = http.url(movie)
            assertNotEquals(url, http.url(movie))
            assertTrue(url.matches(Regex("http://127\\.0\\.0\\.1:[0-9]+/[0-9a-f]{48}\\.mkv")))
            request(url + "/x", expected = 404)
            request(url, method = "POST", expected = 405)
            assertEquals(0, opened.get())
            request(url, method = "HEAD") {
                assertEquals("5000000100", it.getHeaderField("Content-Length"))
                assertEquals("bytes", it.getHeaderField("Accept-Ranges"))
            }
            request(url, range = "bytes=4294967296-4294967303", expected = 206) {
                assertEquals("bytes 4294967296-4294967303/5000000100", it.getHeaderField("Content-Range"))
                assertArrayEquals(ByteArray(8) { i -> i.toByte() }, it.inputStream.readBytes())
            }
            request(url, range = "bytes=-4", expected = 206) {
                assertArrayEquals(ByteArray(4) { i -> (5_000_000_096L + i).toByte() }, it.inputStream.readBytes())
            }
            request(url, range = "bytes=5000000100-", expected = 416) {
                assertEquals("bytes */5000000100", it.getHeaderField("Content-Range"))
            }
            assertEquals(0, failed.get())
        }
    }

    @Test fun loopbackAllowsRepeatAndHidesErrors() {
        var failure: Throwable? = null
        val broken = movie.copy(name = "gone.mp4")
        RemoteHttp({ if (it == broken) throw IOException("private") else Synthetic(15) }, { failure = it }).use { http ->
            val url = http.url(movie)
            repeat(2) {
                request(url) { response ->
                    assertArrayEquals(ByteArray(15) { it.toByte() }, response.inputStream.readBytes())
                }
            }
            request(http.url(broken, thumbnail = true), expected = 502)
            assertNull(failure)
            request(http.url(broken), expected = 502) { assertEquals("0", it.getHeaderField("Content-Length")) }
            assertFalse(Remote.explain(checkNotNull(failure)).contains("private"))
        }
    }

    @Test fun playbackStartsSmallThenUsesLargerReadsThanThumbnails() {
        val requests = java.util.concurrent.CopyOnWriteArrayList<Int>()
        val source = object : RemoteSource {
            override val size = 5_001_000_000L
            override fun readAt(offset: Long, buffer: ByteArray, length: Int): Int {
                require(length <= buffer.size && offset + length <= size)
                requests.add(length)
                // Simulate a server with a smaller negotiated limit.
                val count = minOf(length, 256 * 1024)
                repeat(count) { i -> buffer[i] = (offset + i).toByte() }
                return count
            }
            override fun close() = Unit
        }
        RemoteHttp({ source }, { throw it }).use { http ->
            val start = 5_000_000_001L
            val range = "bytes=$start-"
            val expected = ByteArray((source.size - start).toInt()) { (start + it).toByte() }
            request(http.url(movie), range = range, expected = 206) {
                assertArrayEquals(expected, it.inputStream.readBytes())
            }
            assertEquals(64 * 1024, requests.first())
            assertEquals(512 * 1024, requests[1])
            requests.clear()
            request(http.url(movie, thumbnail = true), range = range, expected = 206) {
                assertArrayEquals(expected, it.inputStream.readBytes())
            }
            assertTrue(requests.all { it <= 64 * 1024 })
        }
    }

    @Test fun explanationsSeparateLoginPermissionsAndOfflineStates() {
        fun explain(code: Long) = Remote.explain(IOException(
            SMBApiException(code, SMB2MessageCommandCode.SMB2_CREATE, "sensitive", IOException())
        ))
        assertTrue(explain(0xC000006DL).contains("专用密码"))
        assertTrue(explain(0xC0000022L).contains("权限"))
        assertTrue(explain(0xC0000022L).contains("连接自检"))
        assertTrue(explain(0xC0000234L).contains("已锁定"))
        assertTrue(explain(0xC0000071L).contains("重置密码"))
        assertTrue(explain(0xC000015BL).contains("网络登录权限"))
        assertTrue(explain(0xC00000CCL).contains("共享目录"))
        assertTrue(Remote.explain(java.net.ConnectException()).contains("连接自检"))
        assertTrue(Remote.explain(java.net.NoRouteToHostException()).contains("访客隔离"))
        assertTrue(Remote.explain(IOException(SecurityException())).contains("电视设置"))
        assertTrue(Remote.explain(SocketTimeoutException("private")).contains("445"))
        assertFalse(explain(0xC0000099L).contains("sensitive"))
    }

    private fun request(
        url: String, method: String = "GET", range: String? = null,
        expected: Int = 200, checkResponse: (HttpURLConnection) -> Unit = {},
    ) {
        val connection = URL(url).openConnection(Proxy.NO_PROXY) as HttpURLConnection
        try {
            connection.requestMethod = method
            connection.connectTimeout = 3_000
            connection.readTimeout = 3_000
            if (range != null) connection.setRequestProperty("Range", range)
            assertEquals(expected, connection.responseCode)
            checkResponse(connection)
        } finally {
            connection.disconnect()
        }
    }

    /** Deliberately returns only three bytes at a time, regardless of the nominal file size. */
    private class Synthetic(override val size: Long, private val fail: Boolean = false) : RemoteSource {
        var reads = 0
        override fun readAt(offset: Long, buffer: ByteArray, length: Int): Int {
            reads++
            if (fail || offset >= size) return -1
            val n = minOf(length, 3, (size - offset).coerceAtMost(3).toInt())
            repeat(n) { buffer[it] = (offset + it).toByte() }
            return n
        }

        override fun close() = Unit
    }
}
