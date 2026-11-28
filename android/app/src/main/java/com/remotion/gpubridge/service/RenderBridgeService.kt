package com.remotion.gpubridge.service

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.remotion.gpubridge.App
import com.remotion.gpubridge.model.JobStatus
import com.remotion.gpubridge.server.LocalHttpServer
import com.remotion.gpubridge.ui.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.util.Locale

class RenderBridgeService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var server: LocalHttpServer? = null
    private var statusObserverJob: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var currentPort: Int = JobManager.DEFAULT_PORT

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        startForegroundWithNotification(JobManager.getCurrentStatus())
        observeJobStatus()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                JobManager.appendLog("Stopping Remotion GPU Bridge service...")
                if (JobManager.isBusy()) {
                    JobManager.cancelActiveJob()
                }
                stopBridgeServer()
                releaseWakeLock()
                ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }

            else -> {
                val requestedPort = intent?.getIntExtra(EXTRA_PORT, JobManager.DEFAULT_PORT)
                    ?: JobManager.DEFAULT_PORT
                startBridgeServer(requestedPort)
                startForegroundWithNotification(JobManager.getCurrentStatus())
                return START_STICKY
            }
        }
    }

    override fun onDestroy() {
        statusObserverJob?.cancel()
        statusObserverJob = null
        stopBridgeServer()
        releaseWakeLock()
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun startBridgeServer(port: Int) {
        if (server != null && currentPort == port) {
            JobManager.setServerRunning(true, currentPort)
            return
        }
        stopBridgeServer()
        try {
            val httpServer = LocalHttpServer(applicationContext, port)
            httpServer.start(SOCKET_READ_TIMEOUT_MS, false)
            server = httpServer
            currentPort = port
            JobManager.setServerRunning(true, port)
            JobManager.appendLog("Bridge HTTP server listening on http://127.0.0.1:$port")
            Log.i(TAG, "LocalHttpServer started on 127.0.0.1:$port")
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to start LocalHttpServer on port $port", t)
            JobManager.setServerRunning(false, port)
            JobManager.appendLog("ERROR: Failed to bind 127.0.0.1:$port (${t.message})")
        }
    }

    private fun stopBridgeServer() {
        try {
            server?.stop()
        } catch (t: Throwable) {
            Log.w(TAG, "Error stopping LocalHttpServer: ${t.message}")
        } finally {
            server = null
            JobManager.setServerRunning(false, currentPort)
        }
    }

    private fun observeJobStatus() {
        statusObserverJob?.cancel()
        statusObserverJob = serviceScope.launch {
            JobManager.statusFlow.collect { status ->
                val active = status.state == "preparing" ||
                    status.state == "rendering" ||
                    status.state == "finalizing"
                if (active) {
                    acquireWakeLock()
                } else {
                    releaseWakeLock()
                }
                updateNotification(status)
            }
        }
    }

    private fun acquireWakeLock() {
        val existing = wakeLock
        if (existing != null && existing.isHeld) return
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
            val lock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_LOCK_TAG).apply {
                setReferenceCounted(false)
                acquire(MAX_WAKE_LOCK_MS)
            }
            wakeLock = lock
            Log.d(TAG, "Acquired PARTIAL_WAKE_LOCK for GPU render")
        } catch (t: Throwable) {
            Log.w(TAG, "Could not acquire WakeLock: ${t.message}")
        }
    }

    private fun releaseWakeLock() {
        try {
            wakeLock?.let {
                if (it.isHeld) {
                    it.release()
                    Log.d(TAG, "Released PARTIAL_WAKE_LOCK")
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Error releasing WakeLock: ${t.message}")
        } finally {
            wakeLock = null
        }
    }

    private fun startForegroundWithNotification(status: JobStatus) {
        val notification = buildNotification(status)
        val fgType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        } else {
            0
        }
        try {
            ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, fgType)
        } catch (t: Throwable) {
            Log.e(TAG, "startForeground failed: ${t.message}", t)
            JobManager.appendLog("WARN: Foreground notification start blocked (${t.message})")
        }
    }

    private fun updateNotification(status: JobStatus) {
        try {
            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            manager.notify(NOTIFICATION_ID, buildNotification(status))
        } catch (t: Throwable) {
            Log.w(TAG, "Unable to update notification: ${t.message}")
        }
    }

    private fun buildNotification(status: JobStatus): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(MainActivity.EXTRA_TAB, if (status.state == "rendering") 1 else 2)
        }
        val openPending = PendingIntent.getActivity(
            this,
            100,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = Intent(this, RenderBridgeService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPending = PendingIntent.getService(
            this,
            101,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val title = when (status.state) {
            "rendering" -> {
                val pctInt = status.pct.toInt().coerceIn(0, 100)
                val doneFrames = (status.frame - status.startFrame).coerceAtLeast(0)
                "Rendering $pctInt% · $doneFrames/${status.totalFrames}"
            }
            "preparing" -> "Preparing GPU Render Pipeline..."
            "finalizing" -> "Finalizing MP4 Video..."
            "completed" -> "Render Complete · Bridge Online"
            "failed" -> "Render Failed · Bridge Online"
            "cancelled" -> "Render Cancelled · Bridge Online"
            else -> "Remotion GPU Bridge · Online"
        }

        val content = when (status.state) {
            "rendering" -> {
                val fpsStr = String.format(Locale.US, "%.1f", status.fpsRate)
                val etaStr = String.format(Locale.US, "%.0fs", status.etaSec)
                "127.0.0.1:$currentPort · $fpsStr fps · ETA $etaStr"
            }
            "completed" -> status.outputPath ?: "Listening on http://127.0.0.1:$currentPort"
            "failed" -> status.error ?: "Render encountered an error"
            else -> "Listening on http://127.0.0.1:$currentPort"
        }

        val builder = NotificationCompat.Builder(this, App.NOTIFICATION_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_upload_done)
            .setContentTitle(title)
            .setContentText(content)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setContentIntent(openPending)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Stop", stopPending)

        if (status.state == "rendering" && status.totalFrames > 0) {
            val doneFrames = (status.frame - status.startFrame).coerceIn(0, status.totalFrames)
            builder.setProgress(status.totalFrames, doneFrames, false)
        } else if (status.state == "preparing" || status.state == "finalizing") {
            builder.setProgress(0, 0, true)
        }

        return builder.build()
    }

    companion object {
        private const val TAG = "RenderBridgeService"
        private const val NOTIFICATION_ID = 9797
        private const val SOCKET_READ_TIMEOUT_MS = 15_000
        private const val WAKE_LOCK_TAG = "RemotionGpuBridge:RenderWakeLock"
        private const val MAX_WAKE_LOCK_MS = 3 * 60 * 60 * 1000L // 3 hours safety cap

        const val ACTION_START = "com.remotion.gpubridge.action.START"
        const val ACTION_STOP = "com.remotion.gpubridge.action.STOP"
        const val EXTRA_PORT = "extra_port"

        fun start(context: Context, port: Int = JobManager.DEFAULT_PORT) {
            val intent = Intent(context, RenderBridgeService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_PORT, port)
            }
            try {
                ContextCompat.startForegroundService(context, intent)
            } catch (t: Throwable) {
                Log.e(TAG, "Unable to start RenderBridgeService: ${t.message}", t)
                JobManager.appendLog("WARN: Service start blocked (${t.message})")
            }
        }

        fun stop(context: Context) {
            if (JobManager.isBusy()) {
                JobManager.cancelActiveJob()
            }
            try {
                context.stopService(Intent(context, RenderBridgeService::class.java))
            } catch (t: Throwable) {
                Log.w(TAG, "Unable to stop RenderBridgeService cleanly: ${t.message}")
            }
        }
    }
}
