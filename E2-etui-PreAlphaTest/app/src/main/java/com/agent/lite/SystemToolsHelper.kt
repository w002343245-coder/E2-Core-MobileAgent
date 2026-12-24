package com.agent.lite

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.StatFs
import android.provider.AlarmClock
import android.provider.CalendarContract
import android.provider.ContactsContract
import android.provider.Settings
import androidx.core.content.ContextCompat
import kotlinx.coroutines.delay
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlin.math.roundToInt

/**
 * Native Android System Toolset v2:
 * - Countdown Timer (`set_timer`)
 * - Calendar Read & Add (`calendar_query`, `calendar_insert`)
 * - Clipboard & System Share (`clipboard_get`, `clipboard_set`, `share_text`)
 * - Contacts Lookup & Safe Dial/SMS Pre-fill (`contact_lookup`, `prepare_call_or_sms`)
 * - Device Status, Volume & Quick Panels (`get_device_status`, `set_volume`, `open_quick_panel`)
 * - Notification Summary (`get_active_notifications`)
 */
class SystemToolsHelper(private val appContext: Context) {

    fun buildToolSchemas(settings: AppSettings): List<JSONObject> {
        val list = ArrayList<JSONObject>()

        if (settings.builtinAlarmEnabled) {
            list.add(
                fnSchema(
                    name = "set_timer",
                    description = "在系统时钟中启动倒计时器（例如泡面 3 分钟、专注 25 分钟）",
                    props = JSONObject()
                        .put("seconds", prop("integer", "倒计时总秒数（如 3 分钟传 180）"))
                        .put("message", prop("string", "倒计时标签备注")),
                    required = listOf("seconds")
                )
            )
        }

        if (settings.builtinCalendarEnabled) {
            list.add(
                fnSchema(
                    name = "calendar_query",
                    description = "查询手机系统日历在未来 N 天内的日程安排",
                    props = JSONObject()
                        .put("days_ahead", prop("integer", "向后查询的天数（1~30，默认 7）")),
                    required = emptyList()
                )
            )
            list.add(
                fnSchema(
                    name = "calendar_insert",
                    description = "向手机日历添加新日程事件（支持自动设置提前提醒；若无写权限会自动拉起系统日历预填页）",
                    props = JSONObject()
                        .put("title", prop("string", "日程标题"))
                        .put("start_time", prop("string", "开始时间，格式 YYYY-MM-DD HH:mm（如 2026-12-12 14:30）"))
                        .put("duration_minutes", prop("integer", "持续分钟数（默认 60）"))
                        .put("location", prop("string", "地点（可选）"))
                        .put("description", prop("string", "备注详情（可选）")),
                    required = listOf("title", "start_time")
                )
            )
        }

        if (settings.builtinClipboardShareEnabled) {
            list.add(
                fnSchema(
                    name = "clipboard_get",
                    description = "读取手机系统剪贴板当前的文本内容（需应用处于前台）",
                    props = JSONObject()
                        .put("max_chars", prop("integer", "最大读取字符数（可选，默认 3000）")),
                    required = emptyList()
                )
            )
            list.add(
                fnSchema(
                    name = "clipboard_set",
                    description = "将指定文本写入手机系统剪贴板方便用户直接粘贴",
                    props = JSONObject()
                        .put("text", prop("string", "要复制到剪贴板的文本内容")),
                    required = listOf("text")
                )
            )
            list.add(
                fnSchema(
                    name = "share_text",
                    description = "唤起安卓系统原生分享面板，将整理好的文本分享到微信、备忘录、邮件等任意应用",
                    props = JSONObject()
                        .put("text", prop("string", "要分享的正文内容"))
                        .put("title", prop("string", "分享标题（可选）")),
                    required = listOf("text")
                )
            )
        }

        if (settings.builtinContactsEnabled) {
            list.add(
                fnSchema(
                    name = "contact_lookup",
                    description = "按姓名关键词在手机通讯录中查找联系人及电话号码",
                    props = JSONObject()
                        .put("query", prop("string", "联系人姓名或关键词")),
                    required = listOf("query")
                )
            )
            list.add(
                fnSchema(
                    name = "prepare_call_or_sms",
                    description = "安全打开系统拨号盘或短信编辑页并自动填好号码/内容（由用户本人点击拨出或发送，不会静默扣费）",
                    props = JSONObject()
                        .put("phone", prop("string", "目标电话号码"))
                        .put("mode", prop("string", "操作类型：'dial'（打开拨号盘）或 'sms'（打开短信预填页）"))
                        .put("sms_body", prop("string", "当 mode='sms' 时预填的短信正文（可选）")),
                    required = listOf("phone", "mode")
                )
            )
        }

        if (settings.builtinDeviceControlEnabled) {
            list.add(
                fnSchema(
                    name = "get_device_status",
                    description = "读取手机当前硬件与系统状态：电池电量、充电状态、网络连接类型、剩余存储空间及各声道音量百分比（支持可选延迟采样秒数）",
                    props = JSONObject()
                        .put("include_volume", prop("boolean", "是否包含各声道音量信息（可选，默认 true）"))
                        .put("wait_seconds", prop("integer", "读取前等待的秒数（可选，0~15，仅在用户要求延迟几秒采样或后台等待测试时传入，默认 0）")),
                    required = emptyList()
                )
            )
            list.add(
                fnSchema(
                    name = "set_volume",
                    description = "调节手机媒体、铃声或闹钟音量百分比（0~100）",
                    props = JSONObject()
                        .put("stream", prop("string", "音量通道：'media'（媒体，默认）、'ring'（铃声）或 'alarm'（闹钟）"))
                        .put("percent", prop("integer", "目标音量百分比 0~100")),
                    required = listOf("percent")
                )
            )
            list.add(
                fnSchema(
                    name = "open_quick_panel",
                    description = "一键弹出安卓系统原生快捷控制面板（Wi-Fi、蓝牙、网络连接或声音面板）供用户快速开关",
                    props = JSONObject()
                        .put("panel", prop("string", "面板类型：'wifi'、'bluetooth'、'internet' 或 'volume'")),
                    required = listOf("panel")
                )
            )
        }

        if (settings.builtinNotificationsEnabled) {
            list.add(
                fnSchema(
                    name = "get_active_notifications",
                    description = "读取手机通知栏近期收到的应用通知摘要，帮助用户汇总未读消息、快递或提醒",
                    props = JSONObject()
                        .put("limit", prop("integer", "最多返回条数（1~30，默认 15）")),
                    required = emptyList()
                )
            )
        }

        return list
    }

    fun handlesTool(name: String): Boolean = name in TOOL_NAMES

    // GPT-6.3 ASTRA [VERIFICATION] BEGIN
    // Purpose: SystemToolsHelper adapter
    suspend fun execute(name: String, args: JSONObject, observation: ScreenObservation? = null): String = when (name) {
    // GPT-6.3 ASTRA [VERIFICATION] END
        "set_timer" -> executeSetTimer(args)
        "calendar_query" -> executeCalendarQuery(args)
        // GPT-6.3 ASTRA [VERIFICATION] BEGIN
        // Purpose: SystemToolsHelper adapter
        "calendar_insert" -> executeCalendarInsert(args,observation)
        // GPT-6.3 ASTRA [VERIFICATION] END
        "clipboard_get" -> executeClipboardGet()
        "clipboard_set" -> executeClipboardSet(args,observation)
        "share_text" -> executeShareText(args,observation)
        "contact_lookup" -> executeContactLookup(args)
        "prepare_call_or_sms" -> executePrepareCallOrSms(args,observation)
        "get_device_status" -> {
            val waitSec = args.optInt("wait_seconds", 0).coerceIn(0, 15)
            if (waitSec > 0) {
                delay(waitSec * 1000L)
            }
            executeGetDeviceStatus()
        }
        "set_volume" -> executeSetVolume(args)
        "open_quick_panel" -> executeOpenQuickPanel(args)
        "get_active_notifications" -> {
            val limit = args.optInt("limit", 15).coerceIn(1, 30)
            E2NotificationService.getRecentSummaryText(appContext, limit)
        }
        else -> "未知系统工具: $name"
    }

    private fun executeSetTimer(args: JSONObject): String {
        val seconds = args.optInt("seconds", -1)
        if (seconds <= 0) return "参数错误: seconds 必须为正整数"
        val label = args.optCleanString("message").ifBlank { "E2 Core 倒计时" }
        return try {
            val intent = Intent(AlarmClock.ACTION_SET_TIMER).apply {
                putExtra(AlarmClock.EXTRA_LENGTH, seconds)
                putExtra(AlarmClock.EXTRA_MESSAGE, label)
                putExtra(AlarmClock.EXTRA_SKIP_UI, true)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            appContext.startActivity(intent)
            "已启动系统倒计时：${seconds} 秒（备注：$label）"
        } catch (e: Exception) {
            "启动倒计时失败: ${e.message}"
        }
    }

    private fun executeCalendarQuery(args: JSONObject): String {
        if (!hasPerm(Manifest.permission.READ_CALENDAR)) {
            return "尚未授予读取日历权限。请在设置 -> 插件 -> 日历日程管理 点击「授权」后再试。"
        }
        val days = args.optInt("days_ahead", 7).coerceIn(1, 30)
        val now = System.currentTimeMillis()
        val end = now + days * 86_400_000L

        val builder = CalendarContract.Instances.CONTENT_URI.buildUpon()
        ContentUris.appendId(builder, now)
        ContentUris.appendId(builder, end)

        val projection = arrayOf(
            CalendarContract.Instances.TITLE,
            CalendarContract.Instances.BEGIN,
            CalendarContract.Instances.END,
            CalendarContract.Instances.EVENT_LOCATION
        )

        val fmt = SimpleDateFormat("MM-dd HH:mm", Locale.getDefault())
        val rows = ArrayList<String>()
        runCatching {
            appContext.contentResolver.query(
                builder.build(),
                projection,
                null,
                null,
                "${CalendarContract.Instances.BEGIN} ASC"
            )?.use { c ->
                while (c.moveToNext() && rows.size < 25) {
                    val title = c.getString(0)?.trim().orEmpty().ifBlank { "(无标题日程)" }
                    val begin = c.getLong(1)
                    val finish = c.getLong(2)
                    val loc = c.getString(3)?.trim().orEmpty()
                    val locPart = if (loc.isNotBlank()) " @ $loc" else ""
                    rows.add("- [${fmt.format(Date(begin))} ~ ${fmt.format(Date(finish))}] $title$locPart")
                }
            }
        }.onFailure {
            return "查询日历失败: ${it.message}"
        }

        return if (rows.isEmpty()) {
            "未来 $days 天内没有查询到日历日程。"
        } else {
            "未来 $days 天日程（共 ${rows.size} 项）：\n" + rows.joinToString("\n")
        }
    }

    // GPT-6.3 ASTRA [VERIFICATION] BEGIN
    // Purpose: SystemToolsHelper adapter
    private fun executeCalendarInsert(args: JSONObject, observation: ScreenObservation?): String {
    // GPT-6.3 ASTRA [VERIFICATION] END
        val title = args.optCleanString("title").trim()
        val startStr = args.optCleanString("start_time").trim()
        if (title.isBlank() || startStr.isBlank()) return "参数错误: title 与 start_time 不能为空"

        val startMillis = parseDateTimeMillis(startStr)
            ?: return "时间格式无法解析: $startStr（请使用 YYYY-MM-DD HH:mm 格式）"
        val durationMin = args.optInt("duration_minutes", 60).coerceIn(5, 1440)
        val endMillis = startMillis + durationMin * 60_000L
        val location = args.optCleanString("location").trim()
        val description = args.optCleanString("description").trim()

        // Direct silent insert if WRITE_CALENDAR & READ_CALENDAR are granted
        if (hasPerm(Manifest.permission.WRITE_CALENDAR) && hasPerm(Manifest.permission.READ_CALENDAR)) {
            val calId = findWritableCalendarId()
            if (calId != null) {
                runCatching {
                    val cv = ContentValues().apply {
                        put(CalendarContract.Events.DTSTART, startMillis)
                        put(CalendarContract.Events.DTEND, endMillis)
                        put(CalendarContract.Events.TITLE, title)
                        put(CalendarContract.Events.DESCRIPTION, description)
                        put(CalendarContract.Events.EVENT_LOCATION, location)
                        put(CalendarContract.Events.CALENDAR_ID, calId)
                        put(CalendarContract.Events.EVENT_TIMEZONE, TimeZone.getDefault().id)
                    }
                    val uri = appContext.contentResolver.insert(CalendarContract.Events.CONTENT_URI, cv)
                    val eventId = uri?.lastPathSegment?.toLongOrNull()
                    // GPT-6.3 ASTRA [VERIFICATION] BEGIN
                    // Purpose: SystemToolsHelper adapter
                    if (eventId != null) {
                        observation?.eventId = eventId
                    // GPT-6.3 ASTRA [VERIFICATION] END
                        val rem = ContentValues().apply {
                            put(CalendarContract.Reminders.MINUTES, 15)
                            put(CalendarContract.Reminders.EVENT_ID, eventId)
                            put(CalendarContract.Reminders.METHOD, CalendarContract.Reminders.METHOD_ALERT)
                        }
                        runCatching {
                            appContext.contentResolver.insert(CalendarContract.Reminders.CONTENT_URI, rem)
                        }
                        return "已直接写入系统日历：$title（$startStr，时长 ${durationMin} 分钟，提前 15 分钟提醒）"
                    }
                }
            }
        }

        // Safe fallback: launch pre-filled system Calendar insert UI (works with zero permissions)
        return try {
            val intent = Intent(Intent.ACTION_INSERT).apply {
                data = CalendarContract.Events.CONTENT_URI
                putExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, startMillis)
                putExtra(CalendarContract.EXTRA_EVENT_END_TIME, endMillis)
                putExtra(CalendarContract.Events.TITLE, title)
                if (description.isNotBlank()) putExtra(CalendarContract.Events.DESCRIPTION, description)
                if (location.isNotBlank()) putExtra(CalendarContract.Events.EVENT_LOCATION, location)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            appContext.startActivity(intent)
            observation?.editorOpened = true
            "已拉起系统日历新建页，尚未保存：$title（$startStr）"
        } catch (e: Exception) {
            "创建日程失败: ${e.message}"
        }
    }

    private fun findWritableCalendarId(): Long? {
        val proj = arrayOf(
            CalendarContract.Calendars._ID,
            CalendarContract.Calendars.IS_PRIMARY,
            CalendarContract.Calendars.CALENDAR_ACCESS_LEVEL
        )
        var fallbackId: Long? = null
        runCatching {
            appContext.contentResolver.query(CalendarContract.Calendars.CONTENT_URI, proj, null, null, null)?.use { c ->
                while (c.moveToNext()) {
                    val id = c.getLong(0)
                    val isPrimary = c.getInt(1) == 1
                    val access = c.getInt(2)
                    if (access >= CalendarContract.Calendars.CAL_ACCESS_CONTRIBUTOR) {
                        if (isPrimary) return id
                        if (fallbackId == null) fallbackId = id
                    }
                }
            }
        }
        return fallbackId
    }

    private fun parseDateTimeMillis(raw: String): Long? {
        val clean = raw.trim().replace('T', ' ')
        val formats = listOf("yyyy-MM-dd HH:mm:ss", "yyyy-MM-dd HH:mm", "yyyy/MM/dd HH:mm")
        for (pattern in formats) {
            val parsed = runCatching {
                SimpleDateFormat(pattern, Locale.getDefault()).apply { isLenient = false }.parse(clean)?.time
            }.getOrNull()
            if (parsed != null) return parsed
        }
        return clean.toLongOrNull()
    }

    private fun executeClipboardGet(): String {
        return try {
            val cm = appContext.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val clip = cm.primaryClip
            if (clip == null || clip.itemCount == 0) {
                "当前剪贴板为空（或因系统后台隐私限制无法读取）。"
            } else {
                val text = clip.getItemAt(0).coerceToText(appContext)?.toString().orEmpty()
                if (text.isBlank()) "剪贴板中无文本内容。" else "剪贴板内容：\n${text.take(3000)}"
            }
        } catch (e: Exception) {
            "读取剪贴板失败: ${e.message}"
        }
    }

    // GPT-6.3 ASTRA [VERIFICATION] BEGIN
    // Purpose: prove the write locally without persisting clipboard contents.
    private fun executeClipboardSet(args: JSONObject, observation: ScreenObservation?): String {
        val text = args.optCleanString("text")
        if (text.isEmpty()) return "参数错误: text 不能为空"
        return try {
            val cm = appContext.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("e2core.gl.clip", text))
            observation?.clipboardConfirmed = runCatching {
                cm.primaryClip?.getItemAt(0)?.text?.toString() == text
            }.getOrDefault(false)
            "已写入系统剪贴板（共 ${text.length} 字）"
        } catch (e: Exception) {
            "写入剪贴板失败: ${e.message}"
        }
    }

    // GPT-6.3 ASTRA [VERIFICATION] END

    // GPT [E2-RUNTIME-SIMPLIFY] P0-21 BEGIN
    // Purpose: 编辑器打开只表示页面已拉起。
    // GPT [E2-RUNTIME-SIMPLIFY] P0-21 END
    private fun executeShareText(args: JSONObject, observation:ScreenObservation?): String {
        val text = args.optCleanString("text").trim()
        if (text.isBlank()) return "参数错误: text 不能为空"
        val title = args.optCleanString("title").ifBlank { "分享自 E2 Core" }
        return try {
            val sendIntent = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_SUBJECT, title)
                putExtra(Intent.EXTRA_TEXT, text)
            }
            val chooser = Intent.createChooser(sendIntent, title).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            appContext.startActivity(chooser)
            observation?.editorOpened = true
            "已唤起系统分享面板，尚未确认分享。"
        } catch (e: Exception) {
            "唤起分享面板失败: ${e.message}"
        }
    }

    private fun executeContactLookup(args: JSONObject): String {
        if (!hasPerm(Manifest.permission.READ_CONTACTS)) {
            return "尚未授予通讯录读取权限。请在设置 -> 插件 -> 通讯录与拨号辅助 点击「授权」后再试。"
        }
        val query = args.optCleanString("query").trim()
        if (query.isBlank()) return "参数错误: query 不能为空"

        val results = ArrayList<String>()
        val proj = arrayOf(
            ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
            ContactsContract.CommonDataKinds.Phone.NUMBER
        )
        runCatching {
            appContext.contentResolver.query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                proj,
                "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} LIKE ?",
                arrayOf("%$query%"),
                "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} ASC"
            )?.use { c ->
                while (c.moveToNext() && results.size < 15) {
                    val name = c.getString(0)?.trim().orEmpty()
                    val num = c.getString(1)?.trim().orEmpty()
                    if (name.isNotBlank() || num.isNotBlank()) {
                        results.add("- $name: $num")
                    }
                }
            }
        }.onFailure {
            return "查询通讯录失败: ${it.message}"
        }

        val distinct = results.distinct()
        return if (distinct.isEmpty()) {
            "通讯录中未找到匹配「$query」的联系人。"
        } else {
            "找到联系人：\n" + distinct.joinToString("\n")
        }
    }

    private fun executePrepareCallOrSms(args: JSONObject, observation:ScreenObservation?): String {
        val phone = args.optCleanString("phone").trim()
        if (phone.isBlank()) return "参数错误: phone 不能为空"
        val mode = args.optCleanString("mode").trim().lowercase()
        val smsBody = args.optCleanString("sms_body")

        return try {
            if (mode == "sms") {
                val intent = Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:${Uri.encode(phone)}")).apply {
                    if (smsBody.isNotBlank()) putExtra("sms_body", smsBody)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                appContext.startActivity(intent)
                observation?.editorOpened = true
                "已打开短信编辑页（收件人：$phone），请确认后点击发送。"
            } else {
                val intent = Intent(Intent.ACTION_DIAL, Uri.parse("tel:${Uri.encode(phone)}")).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                appContext.startActivity(intent)
                observation?.editorOpened = true
                "已打开拨号盘并填入号码：$phone，请点击拨打。"
            }
        } catch (e: Exception) {
            "拉起拨号或短信界面失败: ${e.message}"
        }
    }

    private fun executeGetDeviceStatus(): String {
        val bm = appContext.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
        val batteryPct = bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1
        val charging = if (Build.VERSION.SDK_INT >= 26) bm?.isCharging == true else false

        val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        val caps = cm?.activeNetwork?.let { cm.getNetworkCapabilities(it) }
        val netType = when {
            caps == null -> "离线 (无网络连接)"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "移动数据蜂窝网络"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "有线网络"
            else -> "已连接"
        }

        val stat = StatFs(appContext.filesDir.absolutePath)
        val freeGb = String.format(Locale.US, "%.1f", stat.availableBytes / 1_073_741_824.0)
        val totalGb = String.format(Locale.US, "%.1f", stat.totalBytes / 1_073_741_824.0)

        val am = appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        fun volPct(stream: Int): Int {
            if (am == null) return 0
            val max = am.getStreamMaxVolume(stream).coerceAtLeast(1)
            val cur = am.getStreamVolume(stream)
            return ((cur * 100.0) / max).roundToInt()
        }

        return buildString {
            appendLine("设备状态摘要：")
            appendLine("- 电量：${if (batteryPct >= 0) "$batteryPct%" else "未知"}${if (charging) "（充电中）" else ""}")
            appendLine("- 网络：$netType")
            appendLine("- 存储空间：可用 $freeGb GB / 总计 $totalGb GB")
            append("- 音量：媒体 ${volPct(AudioManager.STREAM_MUSIC)}% · 铃声 ${volPct(AudioManager.STREAM_RING)}% · 闹钟 ${volPct(AudioManager.STREAM_ALARM)}%")
        }
    }

    private fun executeSetVolume(args: JSONObject): String {
        val pct = args.optInt("percent", -1).coerceIn(0, 100)
        val streamKey = args.optCleanString("stream").lowercase().ifBlank { "media" }
        val streamType = when (streamKey) {
            "ring" -> AudioManager.STREAM_RING
            "alarm" -> AudioManager.STREAM_ALARM
            else -> AudioManager.STREAM_MUSIC
        }
        return try {
            val am = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val max = am.getStreamMaxVolume(streamType).coerceAtLeast(1)
            val targetIndex = ((pct / 100.0) * max).roundToInt().coerceIn(0, max)
            am.setStreamVolume(streamType, targetIndex, AudioManager.FLAG_SHOW_UI)
            "已将${if (streamKey == "ring") "铃声" else if (streamKey == "alarm") "闹钟" else "媒体"}音量调节至 $pct%"
        } catch (e: Exception) {
            "调节音量失败（可能受勿扰模式限制）: ${e.message}"
        }
    }

    private fun executeOpenQuickPanel(args: JSONObject): String {
        val panel = args.optCleanString("panel").lowercase()
        val action = when (panel) {
            "wifi" -> if (Build.VERSION.SDK_INT >= 29) Settings.Panel.ACTION_WIFI else Settings.ACTION_WIFI_SETTINGS
            "internet" -> if (Build.VERSION.SDK_INT >= 29) Settings.Panel.ACTION_INTERNET_CONNECTIVITY else Settings.ACTION_WIRELESS_SETTINGS
            "volume" -> if (Build.VERSION.SDK_INT >= 29) Settings.Panel.ACTION_VOLUME else Settings.ACTION_SOUND_SETTINGS
            "bluetooth" -> Settings.ACTION_BLUETOOTH_SETTINGS
            else -> Settings.ACTION_SETTINGS
        }
        return try {
            val intent = Intent(action).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
            appContext.startActivity(intent)
            "已弹出系统 [$panel] 快捷设置面板"
        } catch (e: Exception) {
            "打开快捷面板失败: ${e.message}"
        }
    }

    private fun hasPerm(perm: String): Boolean =
        ContextCompat.checkSelfPermission(appContext, perm) == PackageManager.PERMISSION_GRANTED

    private fun prop(type: String, desc: String): JSONObject =
        JSONObject().put("type", type).put("description", desc)

    private fun fnSchema(
        name: String,
        description: String,
        props: JSONObject,
        required: List<String>
    ): JSONObject {
        val reqArr = JSONArray()
        for (r in required) reqArr.put(r)
        val params = JSONObject()
            .put("type", "object")
            .put("properties", props)
        if (required.isNotEmpty()) params.put("required", reqArr)
        return JSONObject()
            .put("type", "function")
            .put(
                "function",
                JSONObject()
                    .put("name", name)
                    .put("description", description)
                    .put("parameters", params)
            )
    }

    companion object {
        val TOOL_NAMES = setOf(
            "set_timer",
            "calendar_query",
            "calendar_insert",
            "clipboard_get",
            "clipboard_set",
            "share_text",
            "contact_lookup",
            "prepare_call_or_sms",
            "get_device_status",
            "set_volume",
            "open_quick_panel",
            "get_active_notifications"
        )
    }
}
