package tv.reelbridge

import java.net.SocketTimeoutException
import java.util.concurrent.CancellationException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ApkTransferTest {
    @get:Rule val temp = TemporaryFolder()
    private val target get() = temp.root.resolve("unique.apk")
    private val file = RemoteFile("RBT_1", "工具/安装包.APK", "安装包.APK", false, 11)

    private class Source(
        override val size: Long = 11,
        private val actual: Long = size,
        private val timeoutAt: Long? = null,
    ) : RemoteSource {
        var closed = false
        var reads = 0
        override fun readAt(offset: Long, buffer: ByteArray, length: Int): Int {
            reads++
            if (offset == timeoutAt) throw SocketTimeoutException("internal")
            if (offset >= actual) return -1
            val n = minOf(3L, length.toLong(), actual - offset).toInt()
            repeat(n) { buffer[it] = (offset + it).toByte() }
            return n
        }
        override fun close() { closed = true }
    }

    private fun transfer(
        source: Source, listed: RemoteFile = file, free: Long = Long.MAX_VALUE,
        cancelled: () -> Boolean = { false }, progress: (Long, Long) -> Unit = { _, _ -> },
    ) = ApkTransfer.copy(listed, target, cancelled, progress, { free }) { source }

    @Test fun shortReadsUseOffsetsAndReportBytesThroughCompletion() {
        val positions = mutableListOf<Long>()
        val source = Source()
        transfer(source) { done, total ->
            assertEquals(11L, total)
            positions.add(done)
        }
        assertTrue(source.closed)
        assertEquals(listOf(0L, 3L, 6L, 9L, 11L), positions)
        assertArrayEquals(ByteArray(11) { it.toByte() }, target.readBytes())
    }

    @Test fun invalidEntriesNeverOpenTheNetwork() {
        for (entry in listOf(file.copy(directory = true), file.copy(name = "fake.zip", path = "fake.zip"),
            file.copy(path = "../安装包.APK"))) {
            assertThrows(RemoteProblem::class.java) {
                ApkTransfer.copy(entry, target, { false }, { _, _ -> }) { error("unexpected open") }
            }
        }
        assertFalse(target.exists())
    }

    @Test fun cancellationBeforeOpeningAndAfterWritingLeavesNoFile() {
        assertThrows(CancellationException::class.java) {
            ApkTransfer.copy(file, target, { true }, { _, _ -> }) { error("unexpected open") }
        }
        val source = Source()
        var stop = false
        assertThrows(CancellationException::class.java) {
            transfer(source, cancelled = { stop }) { done, _ -> stop = done > 0 }
        }
        assertTrue(source.closed)
        assertEquals(1, source.reads)
        assertFalse(target.exists())
    }

    @Test fun rejectsEmptyAndChangedLengthsBeforeWriting() {
        for (length in listOf(0L, 10L, 12L)) {
            val source = Source(length)
            assertThrows(RemoteProblem::class.java) { transfer(source) }
            assertTrue(source.closed)
            assertEquals(0, source.reads)
            assertFalse(target.exists())
        }
    }

    @Test fun insufficientSpaceIncludesInstallerReserveAndAvoidsOverflow() {
        for (length in listOf(11L, 30_000_000L, Long.MAX_VALUE)) {
            val source = Source(length)
            val problem = assertThrows(RemoteProblem::class.java) {
                transfer(source, file.copy(size = length), free = length)
            }
            assertTrue(Remote.explain(problem).contains("空间不足"))
            assertEquals(0, source.reads)
            assertFalse(target.exists())
        }
    }

    @Test fun interruptedAndGrowingFilesAreRemoved() {
        for (actual in listOf(7L, 12L)) {
            val source = Source(actual = actual)
            assertThrows(RemoteProblem::class.java) { transfer(source) }
            assertTrue(source.closed)
            assertFalse(target.exists())
        }
    }

    @Test fun networkFailuresKeepConnectionDiagnosticsAndRemovePartialData() {
        val source = Source(timeoutAt = 3L)
        val failure = assertThrows(SocketTimeoutException::class.java) { transfer(source) }
        assertTrue(Remote.explain(failure).contains("445"))
        assertTrue(source.closed)
        assertFalse(target.exists())
    }

    @Test fun existingFileIsNeverOverwrittenOrDeleted() {
        target.writeText("existing")
        assertThrows(RemoteProblem::class.java) { transfer(Source()) }
        assertEquals("existing", target.readText())
    }
}
