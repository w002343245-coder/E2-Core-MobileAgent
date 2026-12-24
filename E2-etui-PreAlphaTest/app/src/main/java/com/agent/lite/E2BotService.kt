package com.agent.lite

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
import androidx.core.content.ContextCompat

/**
 * On-demand Android Foreground Service (`foregroundServiceType="dataSync"`) keeping the E2 Core
 * process alive with visible ongoing progress and a 1-tap Stop action while E2Bot executes active tasks.
 *
 * Immediately stops itself (`stopForeground` + `stopSelf`) as soon as the queue becomes idle or pauses
 * into `WAITING_USER`, never holding fake keep-alive resources when idle.
 */
class E2BotService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action.orEmpty()
        val engine = E2BotEngine.getShared(applicationContext)

        if (action == ACTION_CHAT_UI_GUARD_STOP) {
            isChatUiGuardActive = false
            if (AppStorage.getShared(applicationContext).findNextQueuedE2BotTask() == null) {
                stopForegroundCompat()
                stopSelf()
            }
            return START_NOT_STICKY
        }

        if (action == ACTION_STOP_TASK) {
            isChatUiGuardActive = false
            val taskId = intent?.getLongExtra(EXTRA_TASK_ID, -1L) ?: -1L
            if (taskId > 0L) {
                engine.cancelTask(taskId)
            } else {
                engine.cancelActiveOrAllNonTerminal()
            }
            if (AppStorage.getShared(applicationContext).findNextQueuedE2BotTask() == null) {
                stopForegroundCompat()
                stopSelf()
            }
            return START_NOT_STICKY
        }

        if (action == ACTION_CHAT_UI_GUARD_START) {
            isChatUiGuardActive = true
        }

        val taskId = intent?.getLongExtra(EXTRA_TASK_ID, -1L) ?: -1L
        val statusLine = intent?.getStringExtra(EXTRA_STATUS_TEXT)
            ?.takeIf { it.isNotBlank() }
            ?: "E2Bot 正在后台执行任务..."

        val notif = buildOngoingNotification(taskId, statusLine, isChatGuard = action == ACTION_CHAT_UI_GUARD_START)
        runCatching {
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(
                    ONGOING_NOTIFICATION_ID,
                    notif,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                )
            } else {
                startForeground(ONGOING_NOTIFICATION_ID, notif)
            }
            isRunningInForeground = true
        }

        if (action != ACTION_CHAT_UI_GUARD_START) {
            engine.ensureWorkerRunning()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        isRunningInForeground = false
        super.onDestroy()
    }

    private fun stopForegroundCompat() {
        isRunningInForeground = false
        runCatching {
            stopForeground(STOP_FOREGROUND_REMOVE)
        }
    }

    private fun buildOngoingNotification(taskId: Long, statusLine: String, isChatGuard: Boolean = false): Notification {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            ONGOING_CHANNEL_ID,
            "E2Bot 后台运行状态",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "E2Bot 正在执行后台任务时的实时进度与停止入口"
            setShowBadge(false)
        }
        nm.createNotificationChannel(channel)

        val isZh = AppStorage.getShared(applicationContext).loadSettings().language == AppLang.ZH

        val openIntent = Intent(this, MainActivity::class.java).apply {
            if (isChatGuard) {
                action = "com.agent.lite.OPEN_ACTIVE_CHAT_UI"
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
            } else {
                action = "com.agent.lite.OPEN_ACTIVE_E2BOT_${taskId.coerceAtLeast(0L)}"
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                if (taskId > 0L) {
                    putExtra(MainActivity.EXTRA_OPEN_BOT_TASK_ID, taskId)
                } else {
                    putExtra(MainActivity.EXTRA_OPEN_BOT_CENTER, true)
                }
            }
        }
        val openPi = PendingIntent.getActivity(
            this,
            61_001,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = Intent(this, E2BotService::class.java).apply {
            action = if (isChatGuard) ACTION_CHAT_UI_GUARD_STOP else ACTION_STOP_TASK
            putExtra(EXTRA_TASK_ID, taskId)
        }
        val stopPi = PendingIntent.getService(
            this,
            61_002,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopAction = Notification.Action.Builder(
            null,
            if (isZh) (if (isChatGuard) "结束保活" else "停止任务") else "Stop",
            stopPi
        ).build()

        val titleText = if (isChatGuard) {
            if (isZh) "E2 Core 正在跨应用执行屏幕操作" else "E2 Core UI Automation Active"
        } else {
            if (isZh) "E2Bot 正在后台运行" else "E2Bot Running"
        }

        return Notification.Builder(this, ONGOING_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_e2_logo)
            .setContentTitle(titleText)
            .setContentText(statusLine)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openPi)
            .addAction(stopAction)
            .build()
    }

    companion object {
        const val ONGOING_CHANNEL_ID = "e2bot_ongoing_progress"
        const val ONGOING_NOTIFICATION_ID = 61_000
        const val ACTION_RUN_OR_UPDATE = "com.agent.lite.E2BOT_RUN_OR_UPDATE"
        const val ACTION_STOP_TASK = "com.agent.lite.E2BOT_STOP_TASK"
        const val ACTION_CHAT_UI_GUARD_START = "com.agent.lite.E2_CHAT_UI_GUARD_START"
        const val ACTION_CHAT_UI_GUARD_STOP = "com.agent.lite.E2_CHAT_UI_GUARD_STOP"
        const val EXTRA_TASK_ID = "extra_e2bot_task_id"
        const val EXTRA_STATUS_TEXT = "extra_e2bot_status_text"

        @Volatile
        private var isRunningInForeground = false

        @Volatile
        private var isChatUiGuardActive = false

        fun startOrUpdate(context: Context, taskId: Long, statusText: String) {
            val appCtx = context.applicationContext
            val intent = Intent(appCtx, E2BotService::class.java).apply {
                action = ACTION_RUN_OR_UPDATE
                putExtra(EXTRA_TASK_ID, taskId)
                putExtra(EXTRA_STATUS_TEXT, statusText)
            }
            runCatching {
                ContextCompat.startForegroundService(appCtx, intent)
            }
        }

        fun startChatUiGuard(context: Context, statusText: String) {
            val appCtx = context.applicationContext
            isChatUiGuardActive = true
            val intent = Intent(appCtx, E2BotService::class.java).apply {
                action = ACTION_CHAT_UI_GUARD_START
                putExtra(EXTRA_STATUS_TEXT, statusText)
            }
            runCatching {
                ContextCompat.startForegroundService(appCtx, intent)
            }
        }

        fun stopChatUiGuard(context: Context) {
            isChatUiGuardActive = false
            stopIfRunning(context)
        }

        fun stopIfRunning(context: Context) {
            if (!isRunningInForeground || isChatUiGuardActive) return
            val appCtx = context.applicationContext
            runCatching {
                appCtx.stopService(Intent(appCtx, E2BotService::class.java))
            }
        }
    }
}
