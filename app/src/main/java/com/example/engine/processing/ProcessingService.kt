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
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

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
        private val cancelEpoch = AtomicInteger(0)
        @Volatile private var pendingStartEpoch = 0
        private val runGeneration = AtomicInteger(0)
        private val pendingStarts = AtomicInteger(0)

        fun isBusy(): Boolean = _status.value.active || pendingStarts.get() > 0

        fun start(context: Context, resetFirst: Boolean = false) {
            val intent = Intent(context, ProcessingService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_RESET, resetFirst)
            }
            pendingStartEpoch = cancelEpoch.get()
            pendingStarts.incrementAndGet()
            _status.value = LiveStatus(active = true, pct = 0, stage = "processing_chats")
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            } catch (t: Throwable) {
                val remaining = pendingStarts.updateAndGet { cur -> (cur - 1).coerceAtLeast(0) }
                if (remaining == 0 && _status.value.pct == 0) {
                    _status.value = LiveStatus(active = false, pct = 0, stage = "error")
                }
                throw t
            }
        }

        fun cancel() {
            cancelEpoch.incrementAndGet()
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
                cancelEpoch.incrementAndGet()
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
                val previous = job
                val myGen = runGeneration.incrementAndGet()
                val myCancelEpoch = pendingStartEpoch
                pendingStarts.updateAndGet { cur -> (cur - 1).coerceAtLeast(0) }
                _status.value = LiveStatus(active = true, pct = 1, stage = "processing_chats")
                // Supersede any active job via coroutine cancellation ONLY — NEVER mutate cancelEpoch,
                // so a user Cancel pressed before this onStartCommand is strictly preserved!
                job = scope.launch {
                    previous?.cancelAndJoin()
                    // Only proceed if a newer command hasn't already superseded this one
                    if (runGeneration.get() != myGen) return@launch
                    if (cancelEpoch.get() != myCancelEpoch) {
                        _status.value = LiveStatus(active = false, pct = 0, stage = "cancelled", cancelled = true)
                        withContext(NonCancellable + Dispatchers.Main.immediate) {
                            if (runGeneration.get() == myGen && pendingStarts.get() == 0) {
                                stopForeground(STOP_FOREGROUND_REMOVE)
                                stopSelf(startId)
                            }
                        }
                        return@launch
                    }
                    runWork(resetFirst, lang, myGen, myCancelEpoch, startId)
                }
            }
        }
        return START_NOT_STICKY
    }

    private suspend fun runWork(resetFirst: Boolean, lang: String, myGen: Int, myCancelEpoch: Int, startId: Int) {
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
            val onlyMy = store.isOnlyMyMessages()
            val mySenders = store.getMySendersOrNull()
            val stats = engine.processAll(
                options = options,
                resetFirst = resetFirst,
                allowedSenders = if (onlyMy) (mySenders ?: emptySet()) else mySenders,
                excludedFileIds = store.getExcludedFileIds(),
                onlyMyMessages = onlyMy,
                isCancelled = { cancelEpoch.get() != myCancelEpoch || runGeneration.get() != myGen },
                onProgress = { pct, fileName, msgs ->
                    if (runGeneration.get() != myGen) return@processAll
                    val detail = "$fileName · $msgs"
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
            if (runGeneration.get() == myGen) {
                runCatching {
                    val files = TrainerDatabase.get(this).dao().getAllFiles()
                    val idToName = files.associate { it.id to it.fileName }
                    val byName = LinkedHashMap<String, Int>()
                    if (!resetFirst) byName.putAll(store.systemFiltered())
                    for ((id, count) in stats.systemSkippedByFile) {
                        if (count <= 0) continue
                        val name = idToName[id] ?: "file#$id"
                        byName[name] = (byName[name] ?: 0) + count
                    }
                    store.saveSystemFiltered(byName)
                }
                val cancelled = cancelEpoch.get() != myCancelEpoch
                _status.value = LiveStatus(
                    active = false,
                    pct = if (cancelled) 0 else 100,
                    stage = if (cancelled) "cancelled" else "done",
                    cancelled = cancelled
                )
            }
        } catch (t: Throwable) {
            if (runGeneration.get() == myGen) {
                _status.value = LiveStatus(
                    active = false,
                    pct = 0,
                    stage = "error",
                    error = if (lang == "ar") "تعذرت معالجة الملفات." else "Could not process imported files."
                )
            }
        } finally {
            // Execute stop check on Main thread (same thread as onStartCommand) and tie stopSelf to startId
            withContext(NonCancellable + Dispatchers.Main.immediate) {
                if (runGeneration.get() == myGen && pendingStarts.get() == 0) {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf(startId)
                }
            }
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
        cancelEpoch.incrementAndGet()
        scope.cancel()
        super.onDestroy()
    }
}
