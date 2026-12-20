package pro.netcraze.stenograf

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import java.util.concurrent.Executors

class ProcessingService : Service() {
    private val executor = Executors.newSingleThreadExecutor { r -> Thread(r, "stenograf-worker").apply { isDaemon = false } }
    private val queued = java.util.concurrent.atomic.AtomicInteger(0)
    private var activeJobId: String? = null
    private var lastNotifyAt = 0L
    private var wakeLock: android.os.PowerManager.WakeLock? = null

    companion object {
        const val ACTION_START = "pro.netcraze.stenograf.START"
        const val ACTION_CANCEL = "pro.netcraze.stenograf.CANCEL"
        const val CHANNEL_ID = "processing"
        const val NOTIFICATION_ID = 4101

        fun cancelIntent(ctx: Context): PendingIntent {
            val i = Intent(ctx, ProcessingActionReceiver::class.java).apply { action = ACTION_CANCEL }
            return PendingIntent.getBroadcast(ctx, 1, i, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        }

        fun openIntent(ctx: Context): PendingIntent {
            val i = Intent(ctx, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            return PendingIntent.getActivity(ctx, 2, i, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        }
    }

    override fun onCreate() {
        super.onCreate()
        createChannel()
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val mgr = getSystemService(NotificationManager::class.java)
            if (mgr.getNotificationChannel(CHANNEL_ID) == null) {
                val ch = NotificationChannel(CHANNEL_ID, "Обработка", NotificationManager.IMPORTANCE_LOW).apply {
                    description = "Расшифровка и оформление текста"
                    setShowBadge(false)
                }
                mgr.createNotificationChannel(ch)
            }
        }
    }

    private fun notification(stage: String, progressPercent: Int?, detail: String, running: Boolean): Notification {
        val text = buildString {
            append(stage)
            if (detail.isNotBlank()) append(" · ").append(detail)
        }.take(120)
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("Стенограф")
            .setContentText(text)
            .setContentIntent(openIntent(this))
            .setOnlyAlertOnce(true)
            .setOngoing(running)
            .setAutoCancel(!running)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPriority(NotificationCompat.PRIORITY_LOW)
        if (running) {
            if (progressPercent != null) builder.setProgress(100, progressPercent.coerceIn(0, 100), false)
            else builder.setProgress(0, 0, true)
            builder.addAction(0, "Отменить", cancelIntent(this))
        }
        return builder.build()
    }

    private fun notifyProgress(state: JobState) {
        val now = android.os.SystemClock.elapsedRealtime()
        if (state.status == "running" && now - lastNotifyAt < 400 && state.detail == lastDetail) return
        lastNotifyAt = now; lastDetail = state.detail
        val p = state.progress?.let { if (state.status == "done") 100 else (it.coerceIn(0f, 1f) * 100).toInt() }
        runCatching {
            getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification(state.stage, p, state.detail, state.status == "running"))
        }
    }
    private var lastDetail = ""

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_CANCEL) {
            Processor.requestCancel()
            return START_NOT_STICKY
        }
        if (intent?.action != ACTION_START) {
            stopSelf(); return START_NOT_STICKY
        }
        val initial = notification("Подготовка", null, "", true)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIFICATION_ID, initial, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIFICATION_ID, initial)
        }
        val jobId = intent.getStringExtra("jobId")
        if (jobId == null) { stopSelf(); return START_NOT_STICKY }
        val req = JobRequest(
            jobId = jobId,
            kind = intent.getStringExtra("kind") ?: "asr",
            source = intent.getStringExtra("source") ?: "FILE",
            action = intent.getStringExtra("action") ?: "TRANSCRIBE",
            title = intent.getStringExtra("title") ?: "Запись",
            sourceName = intent.getStringExtra("sourceName") ?: "",
            uri = intent.getStringExtra("uri"),
            url = intent.getStringExtra("url"),
            formatId = intent.getStringExtra("formatId"),
            formatExt = intent.getStringExtra("formatExt"),
            transcriptId = intent.getStringExtra("transcriptId"),
            restart = intent.getBooleanExtra("restart", false),
        )
        val app = applicationContext
        if (wakeLock == null) {
            wakeLock = (getSystemService(Context.POWER_SERVICE) as android.os.PowerManager)
                .newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "Stenograf:job")
        }
        runCatching { if (wakeLock?.isHeld != true) wakeLock?.acquire(7 * 60 * 60 * 1000L) }
        queued.incrementAndGet()
        Processor.queuedJobs = queued.get()
        executor.execute {
            activeJobId = req.jobId
            try {
                Processor.runJob(app, req) { state -> notifyProgress(state) }
            } finally {
                activeJobId = null
                val left = queued.decrementAndGet()
                Processor.queuedJobs = left
                if (left <= 0) {
                    Processor.onQueueDrained()
                    val last = Processor.state.value
                    if (last != null) runCatching {
                        getSystemService(NotificationManager::class.java).notify(
                            NOTIFICATION_ID,
                            notification(if (last.status == "done") "Готово" else last.stage, last.progress?.let { (it.coerceIn(0f, 1f) * 100).toInt() }, last.detail, false)
                        )
                    }
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) stopForeground(STOP_FOREGROUND_DETACH) else stopForeground(false)
                    runCatching { if (wakeLock?.isHeld == true) wakeLock?.release() }
                    stopSelf()
                }
            }
        }
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        Processor.requestCancel()
        super.onTimeout(startId, fgsType)
    }

    override fun onDestroy() {
        if (Processor.busy) Processor.requestCancel()
        runCatching { if (wakeLock?.isHeld == true) wakeLock?.release() }
        executor.shutdown()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}

class ProcessingActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action == ProcessingService.ACTION_CANCEL) Processor.requestCancel()
    }
}
