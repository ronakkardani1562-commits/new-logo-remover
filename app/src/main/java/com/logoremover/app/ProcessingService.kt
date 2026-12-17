package com.logoremover.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.io.File

/** Runs the whole job as a foreground service: keeps going with the screen off / app closed. */
class ProcessingService : Service() {

    companion object {
        const val ACTION_START = "com.logoremover.app.START"
        const val ACTION_STOP = "com.logoremover.app.STOP"
        const val EXTRA_TREE = "tree"
        const val EXTRA_THRESHOLD = "threshold"
        const val EXTRA_FAST = "fast"
        const val EXTRA_TEXT = "text"
        const val EXTRA_LEAD_MS = "lead_ms"
        const val EXTRA_TAIL_MS = "tail_ms"
        private const val CHANNEL = "processing"
        private const val NOTIF_ID = 1
        private const val DONE_ID = 2
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null
    private var processor: Processor? = null
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                processor?.cancel()
                LogBus.append("Stopping...")
            }
            ACTION_START -> if (job?.isActive != true) begin(intent)
        }
        return START_NOT_STICKY
    }

    private fun begin(intent: Intent) {
        createChannel()
        ServiceCompat.startForeground(
            this, NOTIF_ID, buildNotification("Starting..."),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        )

        val pm = getSystemService(POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "logoremover:work").apply {
            acquire(12L * 60 * 60 * 1000)
        }

        val tree = Uri.parse(intent.getStringExtra(EXTRA_TREE))
        val threshold = intent.getDoubleExtra(EXTRA_THRESHOLD, 0.45)
        val fast = intent.getBooleanExtra(EXTRA_FAST, true)
        val text = intent.getStringExtra(EXTRA_TEXT)
        val leadMs = intent.getIntExtra(EXTRA_LEAD_MS, 500)
        val tailMs = intent.getIntExtra(EXTRA_TAIL_MS, 300)

        LogBus.clear()
        LogBus.running.value = true

        val p = Processor(
            ctx = this,
            useHardware = fast,
            textHint = text,
            leadMs = leadMs,
            tailMs = tailMs,
            log = { LogBus.append(it) },
            progress = { done, total, name -> notify(NOTIF_ID, buildNotification("Video $done/$total: $name")) }
        )
        processor = p

        job = scope.launch {
            var summary = "Finished"
            try {
                p.run(tree, Logos.allLogoFiles(this@ProcessingService), threshold)
            } catch (e: Exception) {
                LogBus.append("ERROR: ${e.message}")
                summary = "Stopped with an error"
            } finally {
                LogBus.running.value = false
                releaseLock()
                ServiceCompat.stopForeground(this@ProcessingService, ServiceCompat.STOP_FOREGROUND_REMOVE)
                notify(DONE_ID, NotificationCompat.Builder(this@ProcessingService, CHANNEL)
                    .setSmallIcon(android.R.drawable.stat_sys_download_done)
                    .setContentTitle("Logo Remover")
                    .setContentText(summary)
                    .setAutoCancel(true)
                    .setContentIntent(openAppIntent())
                    .build())
                stopSelf()
            }
        }
    }

    private fun releaseLock() {
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
    }

    override fun onDestroy() {
        processor?.cancel()
        releaseLock()
        scope.cancel()
        LogBus.running.value = false
        super.onDestroy()
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL, "Processing", NotificationManager.IMPORTANCE_LOW)
            )
        }
    }

    private fun openAppIntent(): PendingIntent =
        PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

    private fun buildNotification(text: String): Notification {
        val stop = PendingIntent.getService(
            this, 1,
            Intent(this, ProcessingService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("Removing logos")
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openAppIntent())
            .addAction(0, "Stop", stop)
            .build()
    }

    private fun notify(id: Int, n: Notification) {
        getSystemService(NotificationManager::class.java).notify(id, n)
    }
}
