package com.example.engine.processing

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.example.MainActivity
import com.example.R
import com.example.data.TrainerDatabase
import com.example.ui.TrainerStateStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Foreground dataSync service executing streaming chat processing off the main thread with real
 * notification progress and a Cancel action.
 */
class ProcessingService : Service() {
    data class LiveStatus(
        val active: Boolean = false,
        val pct: Int = 0,
        val stage: String = "",
        val detail: String = "",
        val cancelled: Boolean = false,
        val error: String? = null
    )

    companion object {
        const val ACTION_START = "com.example.action.START_PROCESSING"
        const val ACTION_CANCEL = "com.example.action.CANCEL_PROCESSING"
        const val EXTRA_RESET = "extra_reset"
        const val CHANNEL_ID = "lens_processing_channel"
        const val NOTIFICATION_ID = 4102

        private val _status = MutableStateFlow(LiveStatus())
        val status: StateFlow<LiveStatus> = _status
        private val cancelFlag = AtomicBoolean(false)

        fun start(context: Context, resetFirst: Boolean = false) {
            cancelFlag.set(false)
            val intent = Intent(context, ProcessingService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_RESET, resetFirst)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun cancel() {
            cancelFlag.set(true)
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_CANCEL -> {
                cancelFlag.set(true)
                return START_NOT_STICKY
            }
            ACTION_START -> {
                val resetFirst = intent.getBooleanExtra(EXTRA_RESET, false)
                val lang = TrainerStateStore(this).language
                val title = if (lang == "ar") "معالجة المحادثات" else "Processing chats"
                val notif = buildNotification(title, "", 0)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    startForeground(NOTIFICATION_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
                } else {
                    startForeground(NOTIFICATION_ID, notif)
                }
                if (job?.isActive != true) {
                    job = scope.launch { runWork(resetFirst, lang) }
                }
            }
        }
        return START_NOT_STICKY
    }

    private suspend fun runWork(resetFirst: Boolean, lang: String) {
        val store = TrainerStateStore(this)
        val options = TextProcessor.Options(
            cleanText = store.getOption("cleanText", true),
            removeEmpty = store.getOption("removeEmpty", true),
            removeDuplicates = store.getOption("removeDuplicates", true),
            keepDiacritics = store.getOption("keepDiacritics", true)
        )
        val title = if (lang == "ar") "معالجة المحادثات" else "Processing chats"
        _status.value = LiveStatus(active = true, pct = 1, stage = "processing_chats")

        try {
            val engine = ChatProcessorEngine(TrainerDatabase.get(this))
            engine.processAll(
                options = options,
                resetFirst = resetFirst,
                isCancelled = { cancelFlag.get() },
                onProgress = { pct, fileName, msgs ->
                    val detail = if (lang == "ar") "$fileName · $msgs" else "$fileName · $msgs"
                    _status.value = LiveStatus(
                        active = true,
                        pct = pct,
                        stage = "processing_chats",
                        detail = detail
                    )
                    val nm = getSystemService(NotificationManager::class.java)
                    nm.notify(NOTIFICATION_ID, buildNotification(title, detail, pct))
                }
            )
            _status.value = LiveStatus(
                active = false,
                pct = if (cancelFlag.get()) 0 else 100,
                stage = if (cancelFlag.get()) "cancelled" else "done",
                cancelled = cancelFlag.get()
            )
        } catch (t: Throwable) {
            _status.value = LiveStatus(
                active = false,
                pct = 0,
                stage = "error",
                error = if (lang == "ar") "تعذرت معالجة الملفات." else "Could not process imported files."
            )
        } finally {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun buildNotification(title: String, content: String, pct: Int): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            1,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val cancelIntent = PendingIntent.getService(
            this,
            2,
            Intent(this, ProcessingService::class.java).apply { action = ACTION_CANCEL },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val cancelLabel = if (TrainerStateStore(this).language == "ar") "إلغاء" else "Cancel"

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_monochrome)
            .setContentTitle(title)
            .setContentText(content.ifBlank { "$pct%" })
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setProgress(100, pct.coerceIn(0, 100), pct == 0)
            .setContentIntent(openIntent)
            .addAction(0, cancelLabel, cancelIntent)
            .build()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java)
            val ch = NotificationChannel(
                CHANNEL_ID,
                "Processing",
                NotificationManager.IMPORTANCE_LOW
            )
            nm.createNotificationChannel(ch)
        }
    }

    override fun onDestroy() {
        cancelFlag.set(true)
        scope.cancel()
        super.onDestroy()
    }
}
