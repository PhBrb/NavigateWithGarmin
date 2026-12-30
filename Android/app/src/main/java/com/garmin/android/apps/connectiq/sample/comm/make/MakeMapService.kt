package com.garmin.android.apps.connectiq.sample.comm.make

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.garmin.android.apps.connectiq.sample.comm.MakeMapActivity
import com.garmin.android.apps.connectiq.sample.comm.NavigateApp
import com.garmin.android.apps.connectiq.sample.comm.R
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.util.concurrent.CancellationException
import kotlin.concurrent.thread

/** Downloads an extract and turns it into a map, also while the screen is off. */
class MakeMapService : Service() {
    private val app get() = application as NavigateApp
    private val main = Handler(Looper.getMainLooper())
    private var lastShown = 0L

    @Volatile
    private var cancelled = false
    private var worker: Thread? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val notification = notification(getString(R.string.make_starting), -1)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIFICATION, notification)
        }
        if (intent?.action == ACTION_CANCEL) {
            cancelled = true
            if (worker == null) stopSelf()
        } else if (intent != null && worker == null) {
            cancelled = false
            app.mapJob = MapJob.Running(getString(R.string.make_starting), -1)
            worker = thread(name = "make map") { work(intent) }
        }
        return START_NOT_STICKY
    }

    private fun work(intent: Intent) {
        val wakeLock = (getSystemService(POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "navigate:make-map")
        wakeLock.acquire(MAX_DURATION_MS)
        val name = intent.getStringExtra(NAME)!!
        val folder = File(cacheDir, "make").apply { deleteRecursively() }
        val result = try {
            make(name, intent, folder)
            MapJob.Done(name)
        } catch (e: CancellationException) {
            MapJob.Idle
        } catch (e: OutOfMemoryError) {
            Log.w(TAG, "Out of memory", e)
            MapJob.Failed(getString(R.string.make_no_memory))
        } catch (e: Downloads.NoSpace) {
            MapJob.Failed(getString(R.string.make_no_space, e.bytes / 1e6))
        } catch (e: Exception) {
            Log.w(TAG, "Cannot make the map", e)
            MapJob.Failed(getString(R.string.make_failed, e.localizedMessage ?: e.javaClass.simpleName))
        } finally {
            folder.deleteRecursively()
            wakeLock.release()
        }
        main.post {
            worker = null
            app.mapJob = result
            app.library.reload()
            stopForeground(true)
            stopSelf()
        }
    }

    private fun make(name: String, intent: Intent, folder: File) {
        val box = intent.getDoubleArrayExtra(AREA)!!
        val area = MapMaker.Area(box[0], box[1], box[2], box[3])
        val target = app.library.ownMap(name)
        val part = File(target.path + ".part")
        try {
            val address = intent.data!!
            val isDownload = address.scheme == "https"
            val stream = if (isDownload) {
                FileInputStream(app.downloads.fetch(address.toString(), { cancelled }) { done, size ->
                    show(getString(R.string.make_download, done / 1e6, size / 1e6), done.toDouble() / size)
                })
            } else {
                ParcelFileDescriptor.AutoCloseInputStream(
                    contentResolver.openFileDescriptor(address, "r") ?: throw IOException("Cannot open file")
                )
            }
            stream.use { input ->
                folder.mkdirs()
                val needed = input.channel.size() * 2
                if (folder.usableSpace < needed) throw Downloads.NoSpace(needed)
                val texts = mapOf(
                    MapMaker.Step.NODES to R.string.make_nodes,
                    MapMaker.Step.WAYS to R.string.make_ways,
                    MapMaker.Step.WRITE to R.string.make_write
                )
                val maker = MapMaker(input.channel, part, folder, name, area, isCancelled = { cancelled }) { step, progress ->
                    show(getString(texts.getValue(step)), progress)
                }
                if (!maker.run()) throw IOException(getString(R.string.make_empty))
            }
            if (!part.renameTo(target)) throw IOException("Cannot store the map")
            // Not after a failure, so that another try needs no new download.
            if (isDownload && !app.keepDownloads) app.downloads.delete(address.toString())
        } finally {
            part.delete()
        }
    }

    /** Not more often than a person can read. */
    private fun show(text: String, progress: Double) {
        val now = SystemClock.elapsedRealtime()
        if (now - lastShown < 500) return
        lastShown = now
        val percent = if (progress in 0.0..1.0) (progress * 100).toInt() else -1
        main.post {
            if (app.mapJob !is MapJob.Running) return@post
            app.mapJob = MapJob.Running(text, percent)
            (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).notify(NOTIFICATION, notification(text, percent))
        }
    }

    private fun notification(text: String, percent: Int): Notification {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(CHANNEL, getString(R.string.make_channel), NotificationManager.IMPORTANCE_LOW)
            )
        }
        val open = PendingIntent.getActivity(this, 1, Intent(this, MakeMapActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        return NotificationCompat.Builder(this, CHANNEL)
            .setContentTitle(getString(R.string.make_title))
            .setContentText(text)
            .setProgress(100, percent.coerceAtLeast(0), percent < 0)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentIntent(open)
            .setOngoing(true)
            .build()
    }

    override fun onDestroy() {
        cancelled = true
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val TAG = "MakeMapService"
        private const val CHANNEL = "make"
        private const val NOTIFICATION = 2
        private const val ACTION_CANCEL = "cancel"
        private const val NAME = "name"
        private const val AREA = "area"
        private const val MAX_DURATION_MS = 3 * 3600_000L

        /** [source] is the address of an extract, or a file on this phone. */
        fun start(context: Context, source: Uri, name: String, area: MapMaker.Area) {
            val intent = Intent(context, MakeMapService::class.java)
                .setData(source)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                .putExtra(NAME, name)
                .putExtra(AREA, doubleArrayOf(area.west, area.south, area.east, area.north))
            ContextCompat.startForegroundService(context, intent)
        }

        fun cancel(context: Context) {
            ContextCompat.startForegroundService(context, Intent(context, MakeMapService::class.java).setAction(ACTION_CANCEL))
        }
    }
}

/** What the [MakeMapService] is doing. */
sealed class MapJob {
    object Idle : MapJob()

    /** [percent] is -1 if it is not known. */
    class Running(val text: String, val percent: Int) : MapJob()
    class Failed(val message: String) : MapJob()
    class Done(val name: String) : MapJob()
}
