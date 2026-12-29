package tv.reelbridge

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import java.lang.ref.WeakReference

/** Only the system installer holds this explicit callback to our unexported receiver. */
class InstallResultReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val id = intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1)
        if (id < 0 || intent.action != action(id)) return
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        val owner = current?.get()
        if (owner != null && owner.result(id, status, intent)) return
        // The TV may have reclaimed the original activity during the OS hand-off.
        if (status == PackageInstaller.STATUS_PENDING_USER_ACTION)
            runCatching { context.packageManager.packageInstaller.abandonSession(id) }
    }

    companion object {
        private var current: WeakReference<ApkInstaller>? = null
        private fun action(id: Int) = "tv.reelbridge.INSTALL.$id"

        internal fun commit(host: MainActivity, owner: ApkInstaller, id: Int, session: PackageInstaller.Session) {
            current = WeakReference(owner)
            val intent = Intent(host, InstallResultReceiver::class.java).setAction(action(id))
            // Android fills in EXTRA_STATUS and, for interactive installs, EXTRA_INTENT.
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
            val callback = PendingIntent.getBroadcast(host, id, intent, flags)
            session.commit(callback.intentSender)
        }
    }
}
