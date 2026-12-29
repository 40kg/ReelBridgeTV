package tv.reelbridge

import java.io.File
import java.util.UUID

/** A process restart may resume review, never installation. Only a completed file can be parked. */
internal class ApkCache(val directory: File) {
    private val pending = File(directory, "permission-review.apk")

    fun newFile() = File(directory, "selected-${UUID.randomUUID()}.apk")

    fun park(apk: File): File {
        require(apk.parentFile == directory)
        return if (apk.renameTo(pending)) pending else apk
    }

    fun unpark(apk: File): File {
        val path = newFile()
        return if (apk == pending && pending.renameTo(path)) path else apk
    }

    fun recover(now: Long): File? {
        directory.listFiles()?.filter { it.name.startsWith("selected-") && it.extension == "apk" }
            ?.forEach { it.delete() }
        if (!pending.isFile) return null
        if (now - pending.lastModified() !in 0..(30 * 60_000L)) {
            pending.delete()
            return null
        }
        return unpark(pending)
    }
}
