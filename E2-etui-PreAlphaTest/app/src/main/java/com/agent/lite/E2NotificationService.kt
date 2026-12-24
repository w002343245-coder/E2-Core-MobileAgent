package com.agent.lite

import android.app.Notification
import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentLinkedDeque

data class CachedNotificationItem(
    val key: String,
    val packageName: String,
    val appLabel: String,
    val title: String,
    val text: String,
    val postedAt: Long
)

/**
 * Privacy-first in-memory notification listener.
 * Caches at most 30 recent notification summaries in RAM only (never persisted to SQLite disk).
 */
class E2NotificationService : NotificationListenerService() {

    override fun onListenerConnected() {
        super.onListenerConnected()
        runCatching {
            val active = activeNotifications ?: return@runCatching
            for (sbn in active) {
                recordSbn(this, sbn)
            }
        }
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn != null) {
            recordSbn(this, sbn)
        // GPT-6.3 ASTRA [E2-V2-EVENT] BEGIN
        // Purpose: dispatch through existing Android components
            recentBuffer.firstOrNull { it.key == sbn.key && it.packageName == sbn.packageName }?.let {
                EventsV2.emit(this,"NOTIFICATION",it.title+" "+it.text,it.key,it.packageName)
            }
        // GPT-6.3 ASTRA [E2-V2-EVENT] END
        }
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        val k = sbn?.key ?: return
        recentBuffer.removeAll { it.key == k }
    }

    companion object {
        private const val MAX_BUFFER = 30
        private val recentBuffer = ConcurrentLinkedDeque<CachedNotificationItem>()

        fun isAccessGranted(context: Context): Boolean {
            val flat = runCatching {
                Settings.Secure.getString(context.contentResolver, "enabled_notification_listeners")
            }.getOrNull().orEmpty()
            return flat.contains(context.packageName)
        }

        fun openAccessSettings(context: Context) {
            runCatching {
                val intent = Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(intent)
            }
        }

        internal fun recordSbn(context: Context, sbn: StatusBarNotification) {
            val pkg = sbn.packageName ?: return
            if (pkg == context.packageName || pkg == "com.android.systemui") return
            val extras = sbn.notification?.extras ?: return
            val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim().orEmpty()
            val text = (extras.getCharSequence(Notification.EXTRA_BIG_TEXT)
                ?: extras.getCharSequence(Notification.EXTRA_TEXT))
                ?.toString()?.trim().orEmpty()
            if (title.isBlank() && text.isBlank()) return

            val pm = context.packageManager
            val appName = runCatching {
                val info = pm.getApplicationInfo(pkg, 0)
                pm.getApplicationLabel(info).toString()
            }.getOrDefault(pkg)

            val item = CachedNotificationItem(
                key = sbn.key ?: "$pkg:${sbn.id}",
                packageName = pkg,
                appLabel = appName,
                title = title.take(80),
                text = text.take(200),
                postedAt = sbn.postTime.takeIf { it > 0 } ?: System.currentTimeMillis()
            )

            recentBuffer.removeAll {
                it.key == item.key || (it.packageName == pkg && it.title == item.title && it.text == item.text)
            }
            recentBuffer.addFirst(item)
            while (recentBuffer.size > MAX_BUFFER) {
                recentBuffer.pollLast()
            }
        }

        fun getRecentSummaryText(context: Context, limit: Int = 15): String {
            if (!isAccessGranted(context)) {
                return "尚未授予「通知使用权」。请在 E2 Core 设置 -> 插件 -> 通知栏摘要 点击「去授权」，或在系统通知使用权中开启 E2 Core。"
            }
            val items = recentBuffer.take(limit.coerceIn(1, MAX_BUFFER))
            if (items.isEmpty()) {
                return "当前通知栏暂无缓存的近期通知。"
            }
            val fmt = SimpleDateFormat("HH:mm", Locale.getDefault())
            return buildString {
                appendLine("近期通知栏消息（共 ${items.size} 条）：")
                items.forEachIndexed { idx, n ->
                    val timeStr = fmt.format(Date(n.postedAt))
                    append("${idx + 1}. [$timeStr ${n.appLabel}] ")
                    if (n.title.isNotBlank()) append(n.title)
                    if (n.title.isNotBlank() && n.text.isNotBlank()) append("：")
                    if (n.text.isNotBlank()) append(n.text)
                    appendLine()
                }
            }.trim()
        }
    }
}
