package app.updrop.install

import android.Manifest
import android.app.Service
import android.content.BroadcastReceiver
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Environment
import android.os.IBinder
import android.provider.MediaStore
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import app.updrop.R
import app.updrop.work.Notifier
import java.io.File
import java.io.InputStream

/** What still blocks an install on this phone. */
object InstallAccess {
    fun needsInstallPermission(c: Context) = !c.packageManager.canRequestPackageInstalls()

    /** Android 8-10 only: writing OBB game data needs the storage permission. */
    fun needsStorage(c: Context, plan: PackagePlan?) = Build.VERSION.SDK_INT < 30 && plan?.obbs?.isNotEmpty() == true &&
        ContextCompat.checkSelfPermission(c, Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED
}

/** Android reports session progress here. Not exported: only our own PendingIntents reach it. */
class InstallReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Installer.ACTION_STATUS) Installer.onStatus(context, intent)
    }
}

/** Keeps the process alive while a large package or its game data is being copied. */
class InstallService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Notifier.ensureChannel(this)
        val n = NotificationCompat.Builder(this, Notifier.CHANNEL)
            .setSmallIcon(R.drawable.ic_stat).setColor(0xFF107C10.toInt())
            .setContentTitle("Installing ${intent?.getStringExtra("label") ?: "app"}")
            .setContentText("Open Updrop to see progress")
            .setContentIntent(Notifier.openApp(this))
            .setOngoing(true).build()
        val type = if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0
        runCatching { ServiceCompat.startForeground(this, 7, n, type) }.onFailure { wanted = false; stopSelf() }
        if (intent?.action == STOP) stopSelf()
        return START_NOT_STICKY
    }

    override fun onDestroy() { wanted = false; super.onDestroy() }

    companion object {
        private const val STOP = "app.updrop.STOP_INSTALL_SERVICE"
        @Volatile private var wanted = false

        fun start(c: Context, label: String) {
            if (wanted) return
            wanted = true
            // can be refused when Updrop is in the background; the copy still runs, just less protected
            runCatching { ContextCompat.startForegroundService(c, Intent(c, InstallService::class.java).putExtra("label", label)) }
                .onFailure { wanted = false }
        }

        fun stop(c: Context) {
            if (!wanted) return
            wanted = false
            // queued behind the start request, so startForeground has run by the time it stops
            runCatching { c.startService(Intent(c, InstallService::class.java).setAction(STOP)) }
                .onFailure { c.stopService(Intent(c, InstallService::class.java)) }
        }
    }
}

/** Writes a file into the public Download folder (used when Android refuses the game-data folder). */
object DownloadsExport {
    fun save(c: Context, open: () -> InputStream, name: String, subDir: String): Boolean = try {
        open().use { src ->
            if (Build.VERSION.SDK_INT >= 29) {
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, name)
                    put(MediaStore.Downloads.MIME_TYPE, "application/octet-stream")
                    put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/" + subDir)
                    put(MediaStore.Downloads.IS_PENDING, 1)
                }
                val r = c.contentResolver
                val uri = r.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: error("No URI")
                try {
                    r.openOutputStream(uri)!!.use { src.copyTo(it, 256 * 1024) }
                } catch (e: Exception) {
                    r.delete(uri, null, null); throw e
                }
                r.update(uri, ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }, null, null)
            } else {
                @Suppress("DEPRECATION")
                val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), subDir).apply { mkdirs() }
                File(dir, name).outputStream().use { src.copyTo(it, 256 * 1024) }
            }
        }
        true
    } catch (e: Exception) {
        false
    }
}
