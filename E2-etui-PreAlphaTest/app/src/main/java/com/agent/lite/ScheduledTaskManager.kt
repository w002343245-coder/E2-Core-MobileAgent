package com.agent.lite

import android.Manifest
import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import com.agent.lite.memory.ContextBuilder
import com.agent.lite.memory.LruNlpAdapter
import com.agent.lite.memory.MemoryManager
import com.agent.lite.memory.MemoryStorage
import org.json.JSONArray
import org.json.JSONObject
import java.util.Calendar
import java.util.Locale

/**
 * Proactive Background Scheduled Task Engine:
 * - Zero idle RAM footprint via Android native `AlarmManager.setAndAllowWhileIdle`
 * - Headless execution of `ContextBuilder + LlmClient + McpManager`
 * - Native NotificationChannel push with 1-tap deep-link into the task's ChatSession
 * - Built-in Agent tools (`create_scheduled_task`, `list_scheduled_tasks`, `delete_scheduled_task`)
 */
object ScheduledTaskManager {

    const val ACTION_RUN_TASK = "com.agent.lite.ACTION_RUN_SCHEDULED_TASK"
    const val EXTRA_TASK_ID = "extra_scheduled_task_id"
    private const val CHANNEL_ID = "e2core_proactive_tasks"

    val TOOL_NAMES = setOf(
        "create_scheduled_task",
        "list_scheduled_tasks",
        "delete_scheduled_task"
    )

    fun buildToolSchemas(settings: AppSettings): List<JSONObject> {
        if (!settings.builtinScheduledTasksEnabled) return emptyList()
        return listOf(
            JSONObject()
                .put("type", "function")
                .put(
                    "function",
                    JSONObject()
                        .put("name", "create_scheduled_task")
                        .put(
                            "description",
                            "创建后台定时主动执行的 AI 任务（到时间后 E2 Core 会在后台自动运行指定指令、可调用已启用的工具并向手机推送通知汇报结果）"
                        )
                        .put(
                            "parameters",
                            JSONObject()
                                .put("type", "object")
                                .put(
                                    "properties",
                                    JSONObject()
                                        .put("title", JSONObject().put("type", "string").put("description", "定时任务简短名称"))
                                        .put("prompt", JSONObject().put("type", "string").put("description", "到点后需要 Agent 自动执行的完整指令"))
                                        .put("hour", JSONObject().put("type", "integer").put("description", "24小时制小时 (0-23)"))
                                        .put("minute", JSONObject().put("type", "integer").put("description", "分钟 (0-59)"))
                                        .put("repeat_daily", JSONObject().put("type", "boolean").put("description", "是否每天重复执行（默认 true）"))
                                )
                                .put("required", JSONArray().put("title").put("prompt").put("hour").put("minute"))
                        )
                ),
            JSONObject()
                .put("type", "function")
                .put(
                    "function",
                    JSONObject()
                        .put("name", "list_scheduled_tasks")
                        .put("description", "查看当前已配置的所有后台定时主动任务列表")
                        .put(
                            "parameters",
                            JSONObject()
                                .put("type", "object")
                                .put(
                                    "properties",
                                    JSONObject().put(
                                        "include_disabled",
                                        JSONObject().put("type", "boolean").put("description", "是否包含已暂停任务（默认 true）")
                                    )
                                )
                        )
                ),
            JSONObject()
                .put("type", "function")
                .put(
                    "function",
                    JSONObject()
                        .put("name", "delete_scheduled_task")
                        .put("description", "按任务 ID 删除指定的后台定时主动任务")
                        .put(
                            "parameters",
                            JSONObject()
                                .put("type", "object")
                                .put(
                                    "properties",
                                    JSONObject().put("task_id", JSONObject().put("type", "integer").put("description", "定时任务的数字 ID"))
                                )
                                .put("required", JSONArray().put("task_id"))
                        )
                )
        )
    }

    fun executeTool(context: Context, storage: AppStorage, name: String, args: JSONObject): String {
        return when (name) {
            "create_scheduled_task" -> {
                val title = args.optCleanString("title").trim().ifBlank { "定时任务" }
                val prompt = args.optCleanString("prompt").trim()
                val hour = args.optInt("hour", -1)
                val minute = args.optInt("minute", -1)
                val repeat = args.optBoolean("repeat_daily", true)
                if (prompt.isBlank()) return "参数错误: prompt 不能为空"
                if (hour !in 0..23 || minute !in 0..59) return "参数错误: hour(0-23) 或 minute(0-59) 超出范围"

                val created = storage.insertScheduledTask(
                    ScheduledTask(
                        title = title,
                        prompt = prompt,
                        hour = hour,
                        minute = minute,
                        repeatDaily = repeat,
                        enabled = true
                    )
                )
                scheduleAlarm(context, created)
                val freq = if (repeat) "每天" else "单次"
                String.format(Locale.getDefault(), "已创建定时任务 [#%d %s]：%s %02d:%02d 自动执行「%s」", created.id, title, freq, hour, minute, prompt)
            }

            "list_scheduled_tasks" -> {
                val tasks = storage.getScheduledTasks()
                if (tasks.isEmpty()) {
                    "当前没有任何后台定时主动任务。"
                } else {
                    buildString {
                        appendLine("已配置定时任务（共 ${tasks.size} 项）：")
                        for (t in tasks) {
                            val status = if (t.enabled) "启用中" else "已暂停"
                            val freq = if (t.repeatDaily) "每天" else "单次"
                            appendLine(
                                String.format(
                                    Locale.getDefault(),
                                    "- [#%d] %s | %s %02d:%02d (%s) | 指令: %s",
                                    t.id, t.title, freq, t.hour, t.minute, status, t.prompt.take(60)
                                )
                            )
                        }
                    }.trim()
                }
            }

            "delete_scheduled_task" -> {
                val id = args.optLong("task_id", -1L)
                if (id <= 0L) return "参数错误: 无效的 task_id"
                cancelAlarm(context, id)
                val deleted = storage.deleteScheduledTask(id)
                if (deleted) "已删除定时任务 #$id 并取消系统调度" else "未找到定时任务 #$id"
            }

            else -> "未知定时任务工具: $name"
        }
    }

    fun scheduleAlarm(context: Context, task: ScheduledTask) {
        if (!task.enabled || task.id <= 0L) {
            cancelAlarm(context, task.id)
            return
        }
        val am = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        val triggerAt = computeNextTriggerMillis(task.hour, task.minute)
        val pi = buildTaskPendingIntent(context, task.id)
        runCatching {
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi)
        }
    }

    fun cancelAlarm(context: Context, taskId: Long) {
        if (taskId <= 0L) return
        val am = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        val pi = buildTaskPendingIntent(context, taskId)
        runCatching { am.cancel(pi) }
    }

    fun rescheduleAllEnabled(context: Context) {
        // GPT-6.3 ASTRA [E2-V2-EVENT] BEGIN
        // Purpose: dispatch through existing Android components
        EventsV2.start(context)
        // GPT-6.3 ASTRA [E2-V2-EVENT] END
        val storage = AppStorage.getShared(context)
        for (t in storage.getScheduledTasks()) {
            if (t.enabled) scheduleAlarm(context, t) else cancelAlarm(context, t.id)
        }
    }

    // GPT-6.3 ASTRA [E2-V2-EVENT] BEGIN
    // Purpose: share daily alarm calculation
    internal fun computeNextTriggerMillis(hour: Int, minute: Int): Long {
    // GPT-6.3 ASTRA [E2-V2-EVENT] END
        val now = System.currentTimeMillis()
        val cal = Calendar.getInstance().apply {
            timeInMillis = now
            set(Calendar.HOUR_OF_DAY, hour.coerceIn(0, 23))
            set(Calendar.MINUTE, minute.coerceIn(0, 59))
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        if (cal.timeInMillis <= now + 3_000L) {
            cal.add(Calendar.DAY_OF_YEAR, 1)
        }
        return cal.timeInMillis
    }

    private fun buildTaskPendingIntent(context: Context, taskId: Long): PendingIntent {
        val intent = Intent(context, E2TaskReceiver::class.java).apply {
            action = ACTION_RUN_TASK
            putExtra(EXTRA_TASK_ID, taskId)
        }
        val reqCode = (30_000 + (taskId % 50_000)).toInt()
        return PendingIntent.getBroadcast(
            context,
            reqCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    /**
     * Executes a scheduled task headlessly in background IO coroutine, records messages into SQLite,
     * posts a system notification, and schedules the next daily occurrence if repeating.
     */
    suspend fun executeTaskHeadless(appContext: Context, taskId: Long): String {
        val storage = AppStorage.getShared(appContext)
        val memManager = SharedAgentRuntime.getMemoryManager(appContext)
        val ctxBuilder = ContextBuilder(memManager)
        val llmClient = LlmClient()
        val mcpManager = McpManager(appContext, memManager, storage)

        try {
            val task = storage.getScheduledTask(taskId) ?: return "任务不存在"
            val settings = storage.loadSettings()
            val plugins = storage.loadPlugins()
            val now = System.currentTimeMillis()

            // Immediately schedule next day's run if repeatDaily is enabled
            if (task.repeatDaily && task.enabled) {
                scheduleAlarm(appContext, task)
            }

            // GPT-6.3 ASTRA [E2-V2-MODEL] BEGIN
            // Purpose: Integrate V2 model
            if (!ModelsV2.hasPrimary() && ((!llmClient.isKeyOptional(settings) && settings.apiKey.isBlank()) || settings.modelName.isBlank())) {
            // GPT-6.3 ASTRA [E2-V2-MODEL] END
                val msg = "跳过执行：请先在 E2 Core 设置中填入 API Key 并选择模型。"
                storage.updateScheduledTaskRunResult(task.id, now, msg, task.lastSessionId, keepEnabled = task.repeatDaily)
                postTaskNotification(appContext, task.id, task.title, msg, task.lastSessionId)
                return msg
            }

            val existingSession = if (task.lastSessionId > 0L) storage.getSession(task.lastSessionId) else null
            val session = existingSession ?: storage.createSession("⏰ ${task.title}")

            storage.insertMessage(
                ChatMessage(
                    sessionId = session.id,
                    role = "user",
                    content = task.prompt
                )
            )

            // Prevent scheduled tasks from recursively creating scheduled tasks or hijacking foreground touches
            val safeSettings = settings.copy(
                builtinScheduledTasksEnabled = false,
                // GPT-6.3 ASTRA [RUNTIME] BEGIN
                // Purpose: ScheduledTaskManager adapter
                builtinUiAutomationEnabled = false,
                builtinOpenAppEnabled = false
                // GPT-6.3 ASTRA [RUNTIME] END
            )
            // GPT-6.3 ASTRA [RUNTIME] BEGIN
            // Purpose: ScheduledTaskManager adapter
            val base = mcpManager.prepareSnapshot(safeSettings, plugins)
            val safeNames = base.allowedToolNames.filterNot(mcpManager::isScreenControlTool).toSet()
            val safeTools = org.json.JSONArray()
            for (i in 0 until base.tools.length()) {
                val item = base.tools.getJSONObject(i)
                if (item.getJSONObject("function").getString("name") in safeNames) safeTools.put(item)
            }
            val mcpSnap = base.copy(tools = safeTools, allowedToolNames = safeNames)
            val runtime = AgentExecutionCoordinator(appContext,mcpManager,mcpSnap,task.prompt,scheduled = true)
            // GPT-6.3 ASTRA [RUNTIME] END

            var loops = 0
            var finalReply = ""

            while (true) {
                val history = storage.getMessages(session.id)
                // GPT-6.3 ASTRA [RUNTIME] BEGIN
                // Purpose: ScheduledTaskManager adapter
                val routedTools = runtime.tools()
                val assembled = ctxBuilder.buildContext(
                // GPT-6.3 ASTRA [RUNTIME] END
                    sessionId = session.id,
                    settings = safeSettings,
                    // Codex: count only the tools available in scheduled mode.
                    // GPT-6.3 ASTRA [RUNTIME] BEGIN
                    // Purpose: ScheduledTaskManager adapter
                    tools = routedTools,
                    mcpPromptInjection = runtime.injection(),
                    // GPT-6.3 ASTRA [RUNTIME] END
                    fullSessionHistory = history,
                    requestEventId = "sched_${task.id}_${now}_$loops"
                )
                val res = llmClient.streamChat(
                    settings = safeSettings,
                    messages = assembled.openAiMessages,
                    // GPT-6.3 ASTRA [RUNTIME] BEGIN
                    // Purpose: ScheduledTaskManager adapter
                    tools = routedTools,
                    onDeltaContent = {}
                    // GPT-6.3 ASTRA [RUNTIME] END
                )
                // GPT [E2-RUNTIME-SIMPLIFY] R03 BEGIN
                // Purpose: 仅最终答复调用汇总。
                val answer = if (res.toolCalls.isEmpty()) runtime.finalText(res.content) else res.content
                // GPT [E2-RUNTIME-SIMPLIFY] R03 END
                storage.insertMessage(
                    ChatMessage(
                        sessionId = session.id,
                        role = "assistant",
                        // GPT-6.3 ASTRA [RUNTIME] BEGIN
                        // Purpose: ScheduledTaskManager adapter
                        content = answer,
                        // GPT-6.3 ASTRA [RUNTIME] END
                        toolCallsJson = res.toolCallsJson,
                        reasoningContent = res.reasoningContent
                    )
                )
                if (res.content.isNotBlank()) {
                    // GPT-6.3 ASTRA [RUNTIME] BEGIN
                    // Purpose: ScheduledTaskManager adapter
                    finalReply = answer
                    // GPT-6.3 ASTRA [RUNTIME] END
                }
                if (res.toolCalls.isEmpty()) break
                loops++

                // GPT-6.3 ASTRA [RUNTIME] BEGIN
                // Purpose: ScheduledTaskManager adapter
                runtime.scheduledBatch(res.toolCalls) { call,toolOut ->
                // GPT-6.3 ASTRA [RUNTIME] END
                    storage.insertMessage(
                        ChatMessage(
                            sessionId = session.id,
                            role = "tool",
                            content = toolOut,
                            toolCallId = call.id,
                            toolName = call.name
                        )
                    )
                // GPT-6.3 ASTRA [RUNTIME] BEGIN
                // Purpose: ScheduledTaskManager adapter
                }
                if (runtime.pause != null) {
                    finalReply = runtime.pause!!
                    break
                }
            }

            val summaryOut = finalReply.ifBlank { "定时任务已执行完毕。" }
                // GPT-6.3 ASTRA [RUNTIME] END
            val keepEnabled = if (task.repeatDaily) task.enabled else false
            storage.updateScheduledTaskRunResult(
                id = task.id,
                ranAt = System.currentTimeMillis(),
                result = summaryOut,
                sessionId = session.id,
                keepEnabled = keepEnabled
            )
            postTaskNotification(appContext, task.id, "⏰ ${task.title}", summaryOut, session.id)
            return summaryOut
        } catch (e: Exception) {
            // GPT-6.3 ASTRA [E2-V2-EVENT] BEGIN
            // Purpose: propagate cancellation
            if (e is kotlinx.coroutines.CancellationException) throw e
            // GPT-6.3 ASTRA [E2-V2-EVENT] END
            val err = "执行异常: ${e.message ?: "网络或接口超时"}"
            val task = runCatching { storage.getScheduledTask(taskId) }.getOrNull()
            if (task != null) {
                storage.updateScheduledTaskRunResult(
                    id = task.id,
                    ranAt = System.currentTimeMillis(),
                    result = err,
                    sessionId = task.lastSessionId,
                    keepEnabled = if (task.repeatDaily) task.enabled else false
                )
                postTaskNotification(appContext, task.id, "⏰ ${task.title} (失败)", err, task.lastSessionId)
            }
            return err
        }
    }

    private fun postTaskNotification(
        context: Context,
        taskId: Long,
        title: String,
        body: String,
        sessionId: Long
    ) {
        if (Build.VERSION.SDK_INT >= 33) {
            val granted = ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED
            if (!granted) return
        }

        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        val channel = NotificationChannel(
            CHANNEL_ID,
            "E2 Core 定时任务汇报",
            NotificationManager.IMPORTANCE_DEFAULT
        ).apply {
            description = "后台定时主动 Agent 任务执行结果通知"
        }
        nm.createNotificationChannel(channel)

        val openIntent = Intent(context, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            if (sessionId > 0L) {
                putExtra(MainActivity.EXTRA_OPEN_SESSION_ID, sessionId)
            }
        }
        val pi = PendingIntent.getActivity(
            context,
            (40_000 + (taskId % 40_000)).toInt(),
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val preview = body.replace(Regex("[#*_`]+"), "").trim().take(180)
        val notif = Notification.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_e2_logo)
            .setContentTitle(title)
            .setContentText(preview)
            .setStyle(Notification.BigTextStyle().bigText(preview))
            .setContentIntent(pi)
            .setAutoCancel(true)
            .build()

        nm.notify((50_000 + (taskId % 40_000)).toInt(), notif)
    }
}
