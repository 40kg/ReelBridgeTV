package tv.reelbridge

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ApkCacheTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun permissionRestartRestoresOnlyTheReviewedFileOnce() {
        val cache = ApkCache(temp.root)
        val partial = cache.newFile().apply { writeText("partial") }
        val complete = cache.newFile().apply { writeText("ready") }
        val other = temp.newFile("unrelated.apk")
        val pending = cache.park(complete)
        val recovered = ApkCache(temp.root).recover(pending.lastModified() + 1000)
        assertEquals("ready", recovered?.readText())
        assertFalse(partial.exists())
        assertTrue(other.exists())
        assertNull(cache.recover(System.currentTimeMillis()))
    }

    @Test fun expiredAndCancelledReviewsDoNotReappear() {
        val cache = ApkCache(temp.root)
        val pending = cache.park(cache.newFile().apply { writeText("old") })
        assertNull(cache.recover(pending.lastModified() + 31 * 60_000))
        assertFalse(pending.exists())
        val live = cache.park(cache.newFile().apply { writeText("cancel") })
        cache.unpark(live).delete()
        assertNull(cache.recover(System.currentTimeMillis()))
    }
}
