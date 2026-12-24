package com.agent.lite

import android.Manifest
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.PowerManager
import androidx.core.content.ContextCompat
import com.agent.lite.memory.ContextBuilder
import com.agent.lite.memory.LruNlpAdapter
import com.agent.lite.memory.MemoryManager
import com.agent.lite.memory.MemoryMode
import com.agent.lite.memory.MemoryStorage
import com.agent.lite.memory.TokenBudget
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Abstraction over `LlmClient` so production uses real OkHttp SSE while acceptance tests
 * can verify full multi-step background lifecycles deterministically.
 */
interface E2BotLlmGateway {
    suspend fun streamChat(
        settings: AppSettings,
        messages: JSONArray,
        tools: JSONArray,
        onDeltaContent: (String) -> Unit
    ): StreamResult

    fun isKeyOptional(settings: AppSettings): Boolean
    fun cancelActiveCall()
}

class RealE2BotLlmGateway(private val client: LlmClient = LlmClient()) : E2BotLlmGateway {
    override suspend fun streamChat(
        settings: AppSettings,
        messages: JSONArray,
        tools: JSONArray,
        onDeltaContent: (String) -> Unit
    ): StreamResult = client.streamChat(settings, messages, tools, onDeltaContent)

    override fun isKeyOptional(settings: AppSettings): Boolean = client.isKeyOptional(settings)
    override fun cancelActiveCall() = client.cancelActiveCall()
}

/**
 * Probes device screen lock / interactivity, accessibility readiness, and foreground package
 * so E2Bot safely gates screen automation and distinguishes E2 Core's own UI from target apps.
 */
interface ScreenEnvironmentProbe {
    fun isScreenInteractiveAndUnlocked(): Boolean
    fun isAccessibilityConnected(): Boolean
    fun currentForegroundPackage(): String
    fun bringPackageToFront(packageName: String): Boolean
    suspend fun returnToHostChat(botTaskId: Long? = null): Boolean = false
    suspend fun navigateHomeForDesktopInspection(): Boolean = false
}

class AndroidScreenEnvironmentProbe(private val appContext: Context) : ScreenEnvironmentProbe {
    override fun isScreenInteractiveAndUnlocked(): Boolean {
        val pm = appContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val km = appContext.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        val interactive = pm?.isInteractive ?: true
        val locked = km?.isKeyguardLocked ?: false
        return interactive && !locked
    }

    override fun isAccessibilityConnected(): Boolean {
        val mode = AppStorage.getShared(appContext).loadSettings().screenDriverMode
        val shizuku = com.agent.lite.screen.ShizukuHostManager.getShared(appContext)
        val shizukuReady = shizuku.isUsable() || (shizuku.isReady() && E2AccessibilityService.instance == null)
        return when (mode) {
            com.agent.lite.screen.ScreenDriverMode.ACCESSIBILITY -> E2AccessibilityService.instance != null
            else -> shizukuReady || E2AccessibilityService.instance != null || mode == com.agent.lite.screen.ScreenDriverMode.PORTAL
        }
    }

    override fun currentForegroundPackage(): String =
        E2AccessibilityService.instance?.peekForegroundPackage().orEmpty()

    override fun bringPackageToFront(packageName: String): Boolean {
        if (packageName.isBlank() || packageName == appContext.packageName) return false
        return runCatching {
            val launch = if (packageName == "com.android.settings") {
                Intent(android.provider.Settings.ACTION_SETTINGS)
            } else {
                appContext.packageManager.getLaunchIntentForPackage(packageName)
            } ?: return false
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            appContext.startActivity(launch)
            true
        }.getOrDefault(false)
    }

    override suspend fun returnToHostChat(botTaskId: Long?): Boolean {
        val ok = E2AccessibilityService.bringHostChatToFront(appContext, botTaskId)
        if (ok && E2AccessibilityService.instance != null) return true
        val shizuku = com.agent.lite.screen.ShizukuHostManager.getShared(appContext)
        if (shizuku.isUsable()) {
            val comp = "${appContext.packageName}/${appContext.packageName}.MainActivity"
            return runCatching { shizuku.launchOnDisplay(comp, 0) }.getOrDefault(ok)
        }
        return ok
    }

    override suspend fun navigateHomeForDesktopInspection(): Boolean {
        E2AccessibilityService.instance?.let {
            return it.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_HOME)
        }
        val shizuku = com.agent.lite.screen.ShizukuHostManager.getShared(appContext)
        if (shizuku.isUsable()) {
            return runCatching {
                shizuku.runMainCommand("global", JSONObject().put("action", 2)).optBoolean("ok", false)
            }.getOrDefault(false)
        }
        return false
    }
}

interface E2BotNotifier {
    fun onForegroundProgress(task: E2BotTask)
    fun onQueueIdle()
    fun onTaskEvent(task: E2BotTask)
}

class AndroidE2BotNotifier(private val appContext: Context) : E2BotNotifier {

    override fun onForegroundProgress(task: E2BotTask) {
        E2BotService.startOrUpdate(appContext, task.id, "${task.title} · ${task.lastStep}")
    }

    override fun onQueueIdle() {
        E2BotService.stopIfRunning(appContext)
    }

    // GPT-6.3 ASTRA [E2-V2-EVENT] BEGIN
    // Purpose: Integrate V2 event
    override fun onTaskEvent(task: E2BotTask) {
        EventsV2.finished(appContext,task)
    // GPT-6.3 ASTRA [E2-V2-EVENT] END
        if (Build.VERSION.SDK_INT >= 33) {
            val granted = ContextCompat.checkSelfPermission(appContext, Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED
            if (!granted) return
        }
        val nm = appContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        val channel = NotificationChannel(
            EVENT_CHANNEL_ID,
            "E2Bot 任务回执",
            NotificationManager.IMPORTANCE_DEFAULT
        ).apply {
            description = "E2Bot 后台任务完成、失败或等待确认通知"
        }
        nm.createNotificationChannel(channel)

        val zh = AppStorage.getShared(appContext).loadSettings().language == AppLang.ZH
        val (titlePrefix, bodyRaw) = when (task.status) {
            // GPT-6.3 ASTRA [E2-V2-VERIFY] BEGIN
            // Purpose: Integrate V2 verify
            E2BotTaskStatus.COMPLETED -> (if (task.resultText.startsWith("【任务目标尚未核实")) (if(zh) "结果未核实" else "Unverified") else (if (zh) "✓ E2Bot 已完成" else "✓ E2Bot Completed")) to task.resultText
            // GPT-6.3 ASTRA [E2-V2-VERIFY] END
            E2BotTaskStatus.WAITING_USER -> (if (zh) "⏸ E2Bot 等待确认" else "⏸ E2Bot Action Needed") to task.waitingReason
            E2BotTaskStatus.FAILED -> (if (zh) "✕ E2Bot 任务失败" else "✕ E2Bot Failed") to task.resultText
            E2BotTaskStatus.INTERRUPTED -> (if (zh) "⚠ E2Bot 执行中断" else "⚠ E2Bot Interrupted") to task.waitingReason
            else -> return
        }

        val openIntent = Intent(appContext, MainActivity::class.java).apply {
            action = "com.agent.lite.OPEN_E2BOT_TASK_${task.id}"
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            putExtra(MainActivity.EXTRA_OPEN_BOT_TASK_ID, task.id)
        }
        val pi = PendingIntent.getActivity(
            appContext,
            (70_000 + (task.id % 25_000)).toInt(),
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val cleanBody = bodyRaw.replace(Regex("[#*_`]+"), "").trim().ifBlank { task.lastStep }.take(200)
        val notif = Notification.Builder(appContext, EVENT_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_e2_logo)
            .setContentTitle("$titlePrefix：${task.title}")
            .setContentText(cleanBody)
            .setStyle(Notification.BigTextStyle().bigText(cleanBody))
            .setContentIntent(pi)
            .setAutoCancel(true)
            .build()

        nm.notify((80_000 + (task.id % 25_000)).toInt(), notif)
    }

    companion object {
        const val EVENT_CHANNEL_ID = "e2bot_task_events"
    }
}

/**
 * Process-wide shared MemoryManager singleton so foreground ChatViewModel and background E2BotEngine
 * never race or prematurely close each other's SQLite connections.
 */
object SharedAgentRuntime {
    @Volatile
    private var sharedMemoryManager: MemoryManager? = null

    fun getMemoryManager(context: Context): MemoryManager {
        return sharedMemoryManager ?: synchronized(this) {
            sharedMemoryManager ?: run {
                val appCtx = context.applicationContext
                val memStorage = MemoryStorage(appCtx)
                val provider = LruNlpAdapter.createFromAndroidAssets(appCtx)
                MemoryManager(memStorage, provider).also { sharedMemoryManager = it }
            }
        }
    }
}

/**
 * Independent Single-Slot Background Execution Engine for E2Bot.
 *
 * Guarantees:
 * 1. Persist-before-acknowledge (`submitTask` writes SQLite transactionally before emitting receipt).
 * 2. Strict 1-slot FIFO execution (`activeTaskId` + `workerMutex`); duplicate kicks or UI recreations never double-run.
 * 3. Screen automation gate (`WAITING_USER` on first screen action until user grants screen; auto-handles self-UI vs target app).
 * 4. Side-effect crash safety (atomic pre-tool & post-tool checkpoints; never silently replays side-effecting tools after process kill).
 * 5. Accurate terminal states (`COMPLETED` only on converged final answer; `FAILED` on network/empty-output error; `CANCELLED` on stop).
 */
data class E2BotStreamingSlice(
    val taskId: Long = 0L,
    val content: String = ""
)

data class E2BotVirtualPreview(
    val taskId: Long,
    val displayId: Int,
    val width: Int,
    val height: Int,
    val jpegBytes: ByteArray,
    val updatedAt: Long = System.currentTimeMillis()
)

class E2BotEngine(
    private val appContext: Context,
    private val storage: AppStorage,
    private val memoryManager: MemoryManager,
    private val llmGateway: E2BotLlmGateway = RealE2BotLlmGateway(),
    private val mcpManager: McpManager = McpManager(appContext, memoryManager, storage),
    private val screenProbe: ScreenEnvironmentProbe = AndroidScreenEnvironmentProbe(appContext),
    private val notifier: E2BotNotifier = AndroidE2BotNotifier(appContext),
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
) {

    private val contextBuilder = ContextBuilder(memoryManager)
    private val dispatchMutex = Mutex()
    private val cancelledTaskIds = ConcurrentHashMap.newKeySet<Long>()
    private val approvedTaintCallKeys = ConcurrentHashMap.newKeySet<String>()
    private val activeRunningId = AtomicLong(0L)

    @Volatile
    private var workerJob: Job? = null

    private val _tasksFlow = MutableStateFlow<List<E2BotTask>>(emptyList())
    val tasksFlow: StateFlow<List<E2BotTask>> = _tasksFlow.asStateFlow()

    private val _streamingFlow = MutableStateFlow(E2BotStreamingSlice())
    val streamingFlow: StateFlow<E2BotStreamingSlice> = _streamingFlow.asStateFlow()

    private val _virtualPreviewFlow = MutableStateFlow<E2BotVirtualPreview?>(null)
    val virtualPreviewFlow: StateFlow<E2BotVirtualPreview?> = _virtualPreviewFlow.asStateFlow()

    var onSessionMessagesUpdated: ((Long) -> Unit)? = null

    init {
        mcpManager.screenDriverRouter.onVirtualPreviewFrame = { tId, dispId, w, h, bytes ->
            _virtualPreviewFlow.value = E2BotVirtualPreview(
                taskId = tId,
                displayId = dispId,
                width = w,
                height = h,
                jpegBytes = bytes
            )
        }
        val isZh = storage.loadSettings().language == AppLang.ZH
        storage.reconcileInterruptedE2BotTasks(isZh)
        refreshTasksState()
    }

    fun refreshTasksState(): List<E2BotTask> {
        val all = storage.getE2BotTasks()
        _tasksFlow.value = all
        return all
    }

    /**
     * Persists a brand-new E2Bot task & its dedicated isolated chat session first, updates observable state,
     * and starts the single-slot background worker.
     */
    fun submitTask(
        prompt: String,
        attachmentsJson: String = ""
    ): E2BotTask {
        val isZh = storage.loadSettings().language == AppLang.ZH
        val created = storage.createE2BotTaskAtomic(
            prompt = prompt,
            attachmentsJson = attachmentsJson,
            isZh = isZh
        )
        refreshTasksState()
        onSessionMessagesUpdated?.invoke(created.sessionId)
        ensureWorkerRunning()
        return created
    }

    /**
     * Appends a follow-up user turn inside an existing E2Bot task's own chat box and queues it for background execution.
     */
    fun submitFollowUpToTask(
        taskId: Long,
        prompt: String,
        attachmentsJson: String = ""
    ): E2BotTask? {
        val isZh = storage.loadSettings().language == AppLang.ZH
        cancelledTaskIds.remove(taskId)
        val updated = storage.appendPromptToE2BotTaskAtomic(
            taskId = taskId,
            prompt = prompt,
            attachmentsJson = attachmentsJson,
            isZh = isZh
        ) ?: return null
        refreshTasksState()
        onSessionMessagesUpdated?.invoke(updated.sessionId)
        ensureWorkerRunning()
        return updated
    }

    /**
     * Deletes an E2Bot task and its dedicated bot chat session (cancelling first if still active).
     */
    fun deleteTask(taskId: Long): Boolean {
        val existing = storage.getE2BotTask(taskId) ?: return false
        if (!existing.status.isTerminal) {
            cancelTask(taskId)
        }
        cancelledTaskIds.remove(taskId)
        val ok = storage.deleteE2BotTask(taskId)
        refreshTasksState()
        return ok
    }

    /**
     * Grants screen control to a task waiting in `SCREEN_PERMISSION` (or retries `SCREEN_UNAVAILABLE`),
     * optionally minimizing E2 Core or re-focusing the task's target app so E2 Core's Task Detail screen
     * is never mistaken for the target app.
     */
    fun grantScreenAndResume(
        taskId: Long,
        minimizeHostActivity: (() -> Unit)? = null
    ) {
        val task = storage.getE2BotTask(taskId) ?: return
        if (task.status != E2BotTaskStatus.WAITING_USER && task.status != E2BotTaskStatus.INTERRUPTED) return
        val isZh = storage.loadSettings().language == AppLang.ZH

        cancelledTaskIds.remove(taskId)
        val stepMsg = if (isZh) "用户已授权屏幕操作，恢复排队执行" else "Screen access granted, resuming"
        storage.updateE2BotTask(
            taskId = taskId,
            status = E2BotTaskStatus.QUEUED,
            waitKind = E2BotWaitKind.NONE,
            screenAuthorized = true,
            lastStep = stepMsg,
            waitingReason = "",
            logStage = "RESUME_SCREEN",
            logDetail = stepMsg
        )
        refreshTasksState()

        // If the pending tool is NOT open_app, switch away from E2 Core's own Task Detail page back to target app / background
        if (task.pendingToolName != "open_app") {
            val switched = if (task.targetPackage.isNotBlank()) {
                screenProbe.bringPackageToFront(task.targetPackage)
            } else {
                false
            }
            if (!switched) {
                minimizeHostActivity?.invoke()
            }
        }
        ensureWorkerRunning()
    }

    fun resolveTaintConfirmationAndResume(taskId: Long, approved: Boolean) {
        val task = storage.getE2BotTask(taskId) ?: return
        if (task.status != E2BotTaskStatus.WAITING_USER || task.waitKind != E2BotWaitKind.TAINT_CONFIRMATION) return
        val isZh = storage.loadSettings().language == AppLang.ZH
        cancelledTaskIds.remove(taskId)

        if (approved && task.pendingToolCallId.isNotBlank()) {
            val turn = storage.getMessages(task.sessionId).lastOrNull { it.role=="assistant" }?.id
            approvedTaintCallKeys.add("$taskId:$turn:${task.pendingToolCallId}")
        } else if (!approved && task.pendingToolCallId.isNotBlank()) {
            val denyNote = if (isZh) {
                "用户已拒绝在读取外部网页/文件后执行本机操作 [${task.pendingToolName}]，请仅基于已有资料直接给出回复。"
            } else {
                "User denied executing local action [${task.pendingToolName}] after external data read. Answer using gathered data only."
            }
            storage.commitE2BotToolResultAtomic(
                taskId = task.id,
                sessionId = task.sessionId,
                call = ToolCallItem(
                    id = task.pendingToolCallId,
                    name = task.pendingToolName,
                    arguments = task.pendingToolArgs
                ),
                output = denyNote,
                lastStep = if (isZh) "已拒绝敏感操作: ${task.pendingToolName}" else "Denied sensitive action: ${task.pendingToolName}"
            )
            onSessionMessagesUpdated?.invoke(task.sessionId)
        }

        val stepMsg = if (approved) {
            if (isZh) "已授权敏感操作 ${task.pendingToolName}，恢复执行" else "Approved ${task.pendingToolName}, resuming"
        } else {
            if (isZh) "已跳过敏感操作，恢复汇总" else "Skipped sensitive action, resuming"
        }
        storage.updateE2BotTask(
            taskId = taskId,
            status = E2BotTaskStatus.QUEUED,
            waitKind = E2BotWaitKind.NONE,
            lastStep = stepMsg,
            waitingReason = "",
            logStage = if (approved) "TAINT_APPROVED" else "TAINT_DENIED",
            logDetail = stepMsg
        )
        refreshTasksState()
        ensureWorkerRunning()
    }

    /**
     * Resumes an `INTERRUPTED` task:
     * - For `READ_CHECKPOINT`: safely resumes from the saved read-only checkpoint.
     * - For `SIDE_EFFECT_UNCERTAIN`: user explicitly chooses `retrySideEffect = false` (skip re-doing the uncertain tool
     *   and let LLM continue) or `retrySideEffect = true` (explicitly re-run that tool once).
     */
    fun resumeInterruptedTask(taskId: Long, retrySideEffect: Boolean = false) {
        val task = storage.getE2BotTask(taskId) ?: return
        if (task.status != E2BotTaskStatus.INTERRUPTED && task.status != E2BotTaskStatus.WAITING_USER) return
        val isZh = storage.loadSettings().language == AppLang.ZH
        cancelledTaskIds.remove(taskId)

        // GPT-6.3 ASTRA [VERIFICATION] BEGIN
        // Purpose: distinguish an explicit skip from a verified operation on resume.
        val skipped = task.waitKind == E2BotWaitKind.SIDE_EFFECT_UNCERTAIN &&
            task.pendingToolCallId.isNotBlank() && !retrySideEffect
        if (skipped) {
            val skipNote = if (isZh) {
                "[进程曾在此步中断，动作 ${task.pendingToolName} 实际结果未知；用户选择不重复执行，请先检查状态或继续后续步骤]"
            } else {
                "[Process interrupted during ${task.pendingToolName}; outcome unknown. User chose NOT to re-run to avoid duplicate side effects.]"
            }
            storage.commitE2BotToolResultAtomic(
                taskId = task.id,
                sessionId = task.sessionId,
                call = ToolCallItem(
                    id = task.pendingToolCallId,
                    name = task.pendingToolName,
                    arguments = task.pendingToolArgs
                ),
                output = skipNote,
                lastStep = if (isZh) "已跳过未知结果步骤: ${task.pendingToolName}" else "Skipped uncertain tool: ${task.pendingToolName}"
            )
            onSessionMessagesUpdated?.invoke(task.sessionId)
        }

        val resumeMsg = if (isZh) "从检查点恢复排队执行" else "Resuming from checkpoint"
        storage.updateE2BotTask(
            taskId = taskId,
            status = E2BotTaskStatus.QUEUED,
            waitKind = E2BotWaitKind.NONE,
            lastStep = resumeMsg,
            waitingReason = "",
            resultText = "",
            logStage = if (skipped) "RESUME_SKIP" else "RESUME",
            logDetail = resumeMsg
        )
        // GPT-6.3 ASTRA [VERIFICATION] END
        refreshTasksState()
        ensureWorkerRunning()
    }

    /**
     * Cancels a `QUEUED`, `RUNNING`, `WAITING_USER`, or `INTERRUPTED` task immediately.
     * Cancels active network call, aborts active coroutine job, forbids further tool dispatch,
     * and preserves all already-completed steps.
     */
    fun cancelTask(taskId: Long) {
        val task = storage.getE2BotTask(taskId) ?: return
        if (task.status.isTerminal) return
        val isZh = storage.loadSettings().language == AppLang.ZH

        cancelledTaskIds.add(taskId)
        if (_streamingFlow.value.taskId == taskId) {
            _streamingFlow.value = E2BotStreamingSlice()
        }
        val isCurrentlyRunning = activeRunningId.get() == taskId
        if (isCurrentlyRunning) {
            llmGateway.cancelActiveCall()
            E2FloatingOverlay.dismiss()
            workerJob?.cancel()
        }

        finalizeCancelledStateInDb(task, isZh)
        refreshTasksState()
        onSessionMessagesUpdated?.invoke(task.sessionId)

        // If we cancelled the active worker, immediately kick worker so any next QUEUED task can run
        if (isCurrentlyRunning) {
            activeRunningId.compareAndSet(taskId, 0L)
            ensureWorkerRunning()
        }
    }

    fun cancelActiveOrAllNonTerminal() {
        val curId = activeRunningId.get()
        if (curId > 0L) {
            cancelTask(curId)
            return
        }
        val firstQueued = storage.findNextQueuedE2BotTask()
        if (firstQueued != null) {
            cancelTask(firstQueued.id)
        } else {
            notifier.onQueueIdle()
        }
    }

    fun ensureWorkerRunning() {
        scope.launch {
            dispatchMutex.withLock {
                if (workerJob?.isActive == true) return@withLock
                val hasQueued = storage.findNextQueuedE2BotTask() != null
                if (!hasQueued) {
                    notifier.onQueueIdle()
                    return@withLock
                }
                workerJob = scope.launch {
                    drainQueueLoop()
                }
            }
        }
    }

    /**
     * Suspends until the background worker finishes draining all currently queued tasks (handy for deterministic tests).
     */
    suspend fun awaitIdle() {
        while (true) {
            val job = dispatchMutex.withLock { workerJob }
            if (job == null || !job.isActive) {
                if (storage.findNextQueuedE2BotTask() == null && activeRunningId.get() == 0L) break
            }
            job?.join()
            delay(15L)
        }
    }

    private suspend fun drainQueueLoop() {
        try {
            while (true) {
                val next = storage.findNextQueuedE2BotTask() ?: break
                if (next.id in cancelledTaskIds) {
                    finalizeCancelledStateInDb(next, storage.loadSettings().language == AppLang.ZH)
                    refreshTasksState()
                    continue
                }
                activeRunningId.set(next.id)
                try {
                    executeSingleTask(next.id)
                } finally {
                    activeRunningId.compareAndSet(next.id, 0L)
                    E2FloatingOverlay.dismissDelayed(800L)
                }
            }
        } finally {
            if (storage.findNextQueuedE2BotTask() == null && activeRunningId.get() == 0L) {
                notifier.onQueueIdle()
            }
        }
    }

    // GPT-6.3 ASTRA [E2-V2-RECOVERY] BEGIN
    // Purpose: Integrate V2 recovery
    private fun holdUncertain(taskId:Long,zh:Boolean) {
        val text=if(zh) "操作结果未知，请先核对，再选择跳过或重试" else "Check the outcome before choosing skip or retry"
        val held=storage.updateE2BotTask(taskId=taskId,status=E2BotTaskStatus.INTERRUPTED,
            waitKind=E2BotWaitKind.SIDE_EFFECT_UNCERTAIN,waitingReason=text,
            lastStep=text,logStage="RECOVERY",logDetail=text)
        refreshTasksState()
        if(held!=null) notifier.onTaskEvent(held)
    }

    private suspend fun executeSingleTask(taskId: Long) {
    // GPT-6.3 ASTRA [E2-V2-RECOVERY] END
        val settings = storage.loadSettings()
        val isZh = settings.language == AppLang.ZH
        var task = storage.getE2BotTask(taskId) ?: return
        if (task.status != E2BotTaskStatus.QUEUED) return

        // Validate API Key & Model configuration upfront
        // GPT-6.3 ASTRA [E2-V2-MODEL] BEGIN
        // Purpose: Integrate V2 model
        if (!ModelsV2.hasPrimary() && ((!llmGateway.isKeyOptional(settings) && settings.apiKey.isBlank()) || settings.modelName.isBlank())) {
        // GPT-6.3 ASTRA [E2-V2-MODEL] END
            val err = if (isZh) "配置缺失：请先在设置中填写 API Key 并选择模型。" else "Missing API Key or Model Name in Settings."
            val failed = storage.updateE2BotTask(
                taskId = taskId,
                status = E2BotTaskStatus.FAILED,
                waitKind = E2BotWaitKind.NONE,
                lastStep = err,
                resultText = err,
                logStage = "FAILED",
                logDetail = err
            )
            refreshTasksState()
            if (failed != null) notifier.onTaskEvent(failed)
            return
        }

        // GPT-6.3 ASTRA [VERIFICATION] BEGIN
        // Purpose: finish a user-requested skip summary while retaining the unverified warning.
        val skipSummary = task.parseStepsLog().lastOrNull()?.stage == "RESUME_SKIP"
        val resumedAt = task.stepCount
        // GPT-6.3 ASTRA [VERIFICATION] END
        val startStep = if (isZh) "开始后台执行..." else "Starting background execution..."
        task = storage.updateE2BotTask(
            taskId = taskId,
            status = E2BotTaskStatus.RUNNING,
            waitKind = E2BotWaitKind.NONE,
            lastStep = startStep,
            waitingReason = "",
            logStage = "RUNNING",
            logDetail = startStep
        ) ?: return
        refreshTasksState()
        notifier.onForegroundProgress(task)

        // Hook floating overlay emergency stop button exclusively to THIS running E2Bot task while active
        val previousStopHook = E2FloatingOverlay.onEmergencyStop
        E2FloatingOverlay.onEmergencyStop = { cancelTask(taskId) }

        try {
            // Do not allow E2Bot tasks to recursively schedule alarm tasks; keep all user-enabled tools + whitelist
            val botSettings = settings.copy(builtinScheduledTasksEnabled = false)
            val plugins = storage.loadPlugins()
            val mcpSnapshot = mcpManager.prepareSnapshot(botSettings, plugins)
            // GPT-6.3 ASTRA [RUNTIME] BEGIN
            // Purpose: E2BotEngine adapter
            // GPT-6.3 ASTRA [E2-V2-INTEGRATION] BEGIN
            // Purpose: Integrate V2 integration
            val runtime = AgentExecutionCoordinator(appContext,mcpManager,mcpSnapshot,task.prompt,taskId=taskId)
            // GPT-6.3 ASTRA [E2-V2-INTEGRATION] END
            // GPT-6.3 ASTRA [E2-V2-VERIFY] BEGIN
            // Purpose: Integrate V2 verify
            runtime.begin(skipSummary)
            val initialMsgs = storage.getMessages(task.sessionId)
            val lastUserIdx = initialMsgs.indexOfLast { it.role == "user" }
            val priorTurnTools = if (lastUserIdx >= 0) initialMsgs.subList(lastUserIdx + 1, initialMsgs.size) else initialMsgs
            // GPT [E2-RUNTIME-SIMPLIFY] P0-22 BEGIN
            // Purpose: 恢复已提交结果与本轮尚未完成的调用。
            runtime.restoreCompleted(priorTurnTools)
            // GPT [E2-RUNTIME-SIMPLIFY] P0-22 END
            var usedScreenToolInRun = priorTurnTools.any {
                it.role == "tool" && mcpManager.isScreenControlTool(it.toolName)
            }
            var ranOnOffscreenVirtualDisplay = false
            var loops = task.stepCount
            // GPT-6.3 ASTRA [E2-V2-VERIFY] END
            // GPT-6.3 ASTRA [RUNTIME] END
            val turnBaseId = "e2bot_${task.id}_${System.currentTimeMillis()}"

            // Give window transition 550ms if resuming directly into a screen tool after leaving E2 Core UI
            if (task.screenAuthorized && task.pendingToolName.isNotBlank() && mcpManager.isScreenControlTool(task.pendingToolName)) {
                delay(550L)
            }

            while (true) {
                ensureNotCancelled(taskId)
                task = storage.getE2BotTask(taskId) ?: return
                if (task.status != E2BotTaskStatus.RUNNING) return

                // --- Phase 1: Resume or complete any unfinished tool_calls on the last assistant message ---
                val currentHistory = storage.getMessages(task.sessionId)
                val pendingBatch = findUnfinishedToolCalls(currentHistory)

                val callsToProcess: List<ToolCallItem>
                if (pendingBatch.isNotEmpty()) {
                    callsToProcess = pendingBatch
                } else {
                    // --- Phase 2: Request next LLM inference turn ---
                    val inferLabel = if (isZh) "第 ${loops + 1} 步：正在请求模型推理..." else "Step ${loops + 1}: Calling LLM..."
                    task = storage.updateE2BotTask(
                        taskId = taskId,
                        stepCount = loops,
                        lastStep = inferLabel,
                        pendingToolCallId = "",
                        pendingToolName = "",
                        pendingToolArgs = "",
                        pendingToolSideEffect = false,
                        logStage = "LLM_START",
                        logDetail = inferLabel
                    ) ?: return
                    refreshTasksState()
                    notifier.onForegroundProgress(task)

                    // GPT-6.3 ASTRA [RUNTIME] BEGIN
                    // Purpose: E2BotEngine adapter
                    val routedTools = runtime.tools()
                    val assembled = contextBuilder.buildContext(
                    // GPT-6.3 ASTRA [RUNTIME] END
                        sessionId = task.sessionId,
                        settings = botSettings,
                        // Codex: include the active Bot tools in every step's budget.
                        // GPT-6.3 ASTRA [RUNTIME] BEGIN
                        // Purpose: E2BotEngine adapter
                        tools = routedTools,
                        mcpPromptInjection = buildE2BotPromptSuffix(runtime.injection(), isZh),
                        // GPT-6.3 ASTRA [RUNTIME] END
                        fullSessionHistory = currentHistory,
                        requestEventId = "${turnBaseId}_step$loops"
                    )
                    if (assembled.compressedHistoryPreview.isNotBlank()) {
                        storage.updateSessionSummary(task.sessionId, assembled.compressedHistoryPreview, 0L)
                    }

                    _streamingFlow.value = E2BotStreamingSlice(taskId, "")
                    val streamRes = llmGateway.streamChat(
                        settings = botSettings,
                        messages = assembled.openAiMessages,
                        // GPT-6.3 ASTRA [RUNTIME] BEGIN
                        // Purpose: E2BotEngine adapter
                        tools = routedTools,
                        onDeltaContent = { partial ->
                        // GPT-6.3 ASTRA [RUNTIME] END
                            if (taskId !in cancelledTaskIds) {
                                _streamingFlow.value = E2BotStreamingSlice(taskId, partial)
                            }
                        }
                    )
                    _streamingFlow.value = E2BotStreamingSlice()
                    ensureNotCancelled(taskId)

                    // Codex: count every model round once, including tool-selection requests.
                    val usage = streamRes.usage ?: run {
                        val counter = memoryManager.compressionProvider
                        val output = listOf(streamRes.content, streamRes.reasoningContent, streamRes.toolCallsJson)
                            .filter { it.isNotEmpty() }.sumOf { counter.estimateTokens(it).toLong() }
                        TokenUsage(assembled.totalEstimatedTokens.toLong(), output, estimated = true)
                    }
                    // GPT [E2-RUNTIME-SIMPLIFY] R02 BEGIN
                    // Purpose: 复用最终汇总。
                    val answer = if (streamRes.toolCalls.isEmpty()) runtime.finalText(streamRes.content) else streamRes.content
                    // GPT [E2-RUNTIME-SIMPLIFY] R02 END
                    storage.insertBotResponse(taskId,
                        ChatMessage(
                            sessionId = task.sessionId,
                            role = "assistant",
                            // GPT-6.3 ASTRA [RUNTIME] BEGIN
                            // Purpose: E2BotEngine adapter
                            content = answer,
                            // GPT-6.3 ASTRA [RUNTIME] END
                            toolCallsJson = streamRes.toolCallsJson,
                            reasoningContent = streamRes.reasoningContent
                        ), usage
                    )
                    refreshTasksState()
                    onSessionMessagesUpdated?.invoke(task.sessionId)

                    // If model emitted no tool calls -> converged to final result!
                    if (streamRes.toolCalls.isEmpty()) {
                        // GPT-6.3 ASTRA [RUNTIME] BEGIN
                        // Purpose: E2BotEngine adapter
                        val finalAnswer = answer.trim()
                        // GPT-6.3 ASTRA [E2-V2-VERIFY] BEGIN
                        // Purpose: Integrate V2 verify
                        runtime.persistReport()
                        // GPT-6.3 ASTRA [E2-V2-VERIFY] END
                        // GPT-6.3 ASTRA [RUNTIME] END
                        if (finalAnswer.isEmpty()) {
                            val emptyErr = if (isZh) "任务失败：模型返回内容为空，未产出有效结果。" else "Task failed: model returned an empty response."
                            val failed = storage.updateE2BotTask(
                                taskId = taskId,
                                status = E2BotTaskStatus.FAILED,
                                lastStep = emptyErr,
                                resultText = emptyErr,
                                logStage = "FAILED",
                                logDetail = emptyErr
                            )
                            refreshTasksState()
                            if (failed != null) notifier.onTaskEvent(failed)
                            return
                        }

                        val doneStep = if(runtime.textOnly) (if(isZh) "已回复" else "Replied") else if(!runtime.verified) (if(isZh) "执行结束，结果未核实" else "Finished, unverified") else if (isZh) "已完成（共执行 $loops 轮工具调用）" else "Completed ($loops tool step(s))"
                        val completed = storage.updateE2BotTask(
                            taskId = taskId,
                            status = E2BotTaskStatus.COMPLETED,
                            waitKind = E2BotWaitKind.NONE,
                            stepCount = loops,
                            lastStep = doneStep,
                            resultText = finalAnswer,
                            logStage = "COMPLETED",
                            logDetail = doneStep
                        )
                        refreshTasksState()
                        runCatching { preCompressTaskSession(task.sessionId, botSettings) }
                        if (usedScreenToolInRun && !ranOnOffscreenVirtualDisplay && botSettings.autoReturnToChatAfterUi && screenProbe.isScreenInteractiveAndUnlocked()) {
                            E2FloatingOverlay.dismiss()
                            screenProbe.returnToHostChat(taskId)
                        }
                        if (completed != null) notifier.onTaskEvent(completed)
                        return
                    }

                    loops++
                    storage.updateE2BotTask(taskId = taskId, stepCount = loops)
                    callsToProcess = streamRes.toolCalls
                }

                // --- Phase 3: Dispatch each pending tool call with screen gating & atomic checkpoints ---
                // GPT-6.3 ASTRA [RUNTIME] BEGIN
                // Purpose: E2BotEngine adapter
                // GPT [E2-RUNTIME-SIMPLIFY] P0-23 BEGIN
                // Purpose: 以当前持久化 assistant 消息隔离审批与调用。
                val turn = storage.getMessages(task.sessionId).lastOrNull { it.role=="assistant" }?.id ?: return
                runtime.assistantMessage(turn)
                for (call in runtime.batch(callsToProcess)) {
                // GPT [E2-RUNTIME-SIMPLIFY] P0-23 END
                // GPT-6.3 ASTRA [RUNTIME] END
                    ensureNotCancelled(taskId)
                    task = storage.getE2BotTask(taskId) ?: return
                    // GPT-6.3 ASTRA [E2-V2-RECOVERY] BEGIN
                    // Purpose: Integrate V2 recovery
                    val hasSideEffect = mcpManager.isSideEffectingTool(call.name)
                    if (call.id.isNotBlank() && storage.hasCommittedTool(task.sessionId,call.id)) continue
                    if (approvedTaintCallKeys.remove("$taskId:$turn:${call.id}")) runtime.approveTaintedCall(call.id)
                    // GPT-6.3 ASTRA [E2-V2-RECOVERY] END

                    // 3A. Enforce allowedToolNames whitelist BEFORE screen gate or execution
                    // GPT-6.3 ASTRA [E2-V2-VERIFY] BEGIN
                    // Purpose: Integrate V2 verify
                    if (call.name !in mcpSnapshot.allowedToolNames) {
                        runtime.denied(call.name)
                    // GPT-6.3 ASTRA [E2-V2-VERIFY] END
                        val denied = if (isZh) {
                            "权限拒绝：当前设置未启用或不允许调用工具 [${call.name}]"
                        } else {
                            "Permission denied: tool [${call.name}] is disabled or not allowed"
                        }
                        storage.commitE2BotToolResultAtomic(
                            taskId = taskId,
                            sessionId = task.sessionId,
                            call = call,
                            output = denied,
                            lastStep = denied
                        )
                        refreshTasksState()
                        onSessionMessagesUpdated?.invoke(task.sessionId)
                        continue
                    }

                    val isFullAuto = botSettings.toolPolicy == ToolPolicy.FULL_AUTO

                    // 3A-2. Taint Escalation Gate: external web/file data followed by a local device action pauses for user confirmation (auto-granted in FULL_AUTO)
                    if (runtime.requiresTaintApproval(call)) {
                        if (isFullAuto) {
                            if (call.id.isNotBlank()) {
                                runtime.approveTaintedCall(call.id)
                            }
                        } else {
                            val taintReason = if (isZh) {
                                "⚠️ 安全确认：当前任务已读取外部网页/文件数据，现请求执行本机操作 [${call.name}]（参数：${call.arguments.take(160)}）。请核对无提示词注入风险后选择允许或跳过。"
                            } else {
                                "⚠️ Security Check: This task read untrusted external web/file data and now requests local action [${call.name}] (args: ${call.arguments.take(160)}). Review and approve or skip."
                            }
                            val paused = storage.updateE2BotTask(
                                taskId = taskId,
                                status = E2BotTaskStatus.WAITING_USER,
                                waitKind = E2BotWaitKind.TAINT_CONFIRMATION,
                                lastStep = if (isZh) "等待用户确认外部数据后的本机操作：${call.name}" else "Waiting for security confirmation: ${call.name}",
                                pendingToolCallId = call.id,
                                pendingToolName = call.name,
                                pendingToolArgs = call.arguments,
                                pendingToolSideEffect = hasSideEffect,
                                waitingReason = taintReason,
                                logStage = "WAIT_TAINT",
                                logDetail = taintReason
                            )
                            refreshTasksState()
                            if (paused != null) notifier.onTaskEvent(paused)
                            return
                        }
                    }

                    // 3B. Screen Automation Gate (first screen action pauses into WAITING_USER if unauthorized; auto-granted in FULL_AUTO)
                    if (mcpManager.isScreenControlTool(call.name)) {
                        val wantsVirtualDisplay = botSettings.e2BotUseVirtualDisplay &&
                            botSettings.screenDriverMode in setOf(
                                com.agent.lite.screen.ScreenDriverMode.AUTO,
                                com.agent.lite.screen.ScreenDriverMode.SHIZUKU_VIRTUAL
                            ) &&
                            mcpManager.screenDriverRouter.shizukuHost.supportsVirtualDisplay()

                        // Open or verify offscreen VirtualDisplay session BEFORE auto-granting main-screen permission,
                        // so a VirtualDisplay failure never silently hijacks the physical screen without user consent.
                        val activeVirtualHandle = if (wantsVirtualDisplay) {
                            mcpManager.screenDriverRouter.ensureTaskVirtualSession(taskId)
                        } else null

                        if (activeVirtualHandle != null) {
                            if (!ranOnOffscreenVirtualDisplay) {
                                val autoMsg = if (isZh) "Shizuku 后台离屏虚拟屏幕已就绪（不抢占主屏）" else "Shizuku offscreen VirtualDisplay ready"
                                task = storage.updateE2BotTask(
                                    taskId = taskId,
                                    screenAuthorized = if (isFullAuto) true else null,
                                    lastStep = autoMsg,
                                    logStage = "AUTO_AUTH_SCREEN",
                                    logDetail = autoMsg
                                ) ?: return
                                refreshTasksState()
                            }
                            ranOnOffscreenVirtualDisplay = true
                        } else {
                            val vdErrDetail = mcpManager.screenDriverRouter.lastVirtualDisplayError.take(90)
                            if (!task.screenAuthorized) {
                                if (isFullAuto) {
                                    val autoMsg = if (wantsVirtualDisplay) {
                                        val reasonPart = if (vdErrDetail.isNotBlank()) "：$vdErrDetail" else ""
                                        if (isZh) "后台虚拟屏未就绪$reasonPart，已自动切换至主屏幕执行"
                                        else "VirtualDisplay unavailable$reasonPart; auto-switched to main screen"
                                    } else {
                                        if (isZh) "全自动授权模式：已自动授予屏幕操作权限" else "Full Auto Mode: screen access granted automatically"
                                    }
                                    task = storage.updateE2BotTask(
                                        taskId = taskId,
                                        screenAuthorized = true,
                                        lastStep = autoMsg,
                                        logStage = "AUTO_AUTH_SCREEN",
                                        logDetail = autoMsg
                                    ) ?: return
                                    refreshTasksState()
                                } else {
                                    val vdFallbackNote = if (wantsVirtualDisplay) {
                                        val reasonPart = if (vdErrDetail.isNotBlank()) "：$vdErrDetail" else ""
                                        if (isZh) "（后台虚拟屏幕启动失败$reasonPart，需切换至主屏幕）"
                                        else " (VirtualDisplay unavailable$reasonPart; switching to main screen)"
                                    } else ""
                                    val waitReason = if (isZh) {
                                        "任务需要使用当前屏幕$vdFallbackNote（即将执行：${describeToolAction(call, true)}）。准备好交出屏幕后请点击「允许使用屏幕并继续」。"
                                    } else {
                                        "This task needs screen control$vdFallbackNote (next: ${describeToolAction(call, false)}). Tap 'Allow Screen & Continue' when ready."
                                    }
                                    val paused = storage.updateE2BotTask(
                                        taskId = taskId,
                                        status = E2BotTaskStatus.WAITING_USER,
                                        waitKind = E2BotWaitKind.SCREEN_PERMISSION,
                                        lastStep = if (isZh) "等待用户授权使用屏幕" else "Waiting for screen permission",
                                        pendingToolCallId = call.id,
                                        pendingToolName = call.name,
                                        pendingToolArgs = call.arguments,
                                        pendingToolSideEffect = hasSideEffect,
                                        waitingReason = waitReason,
                                        logStage = "WAIT_SCREEN",
                                        logDetail = waitReason
                                    )
                                    refreshTasksState()
                                    if (paused != null) notifier.onTaskEvent(paused)
                                    return
                                }
                            }

                            // Main-screen automation: verify screen unlocked & active driver connected
                            if (!screenProbe.isScreenInteractiveAndUnlocked()) {
                                E2FloatingOverlay.dismiss()
                                val lockReason = if (isZh) {
                                    "检测到手机处于锁屏或息屏状态，屏幕自动化已暂停。请解锁手机后点击「继续执行」。"
                                } else {
                                    "Device screen is locked or off. Unlock device and tap Continue."
                                }
                                val paused = storage.updateE2BotTask(
                                    taskId = taskId,
                                    status = E2BotTaskStatus.WAITING_USER,
                                    waitKind = E2BotWaitKind.SCREEN_UNAVAILABLE,
                                    lastStep = if (isZh) "锁屏暂停，等待解锁继续" else "Paused (screen locked)",
                                    pendingToolCallId = call.id,
                                    pendingToolName = call.name,
                                    pendingToolArgs = call.arguments,
                                    pendingToolSideEffect = hasSideEffect,
                                    waitingReason = lockReason,
                                    logStage = "SCREEN_LOCKED",
                                    logDetail = lockReason
                                )
                                refreshTasksState()
                                if (paused != null) notifier.onTaskEvent(paused)
                                return
                            }

                            if (call.name != "open_app" && !screenProbe.isAccessibilityConnected()) {
                                E2FloatingOverlay.dismiss()
                                val a11yReason = if (isZh) {
                                    "屏幕自动化驱动（Shizuku 或无障碍服务）未开启或已断开。请先开启授权，再点击「继续执行」。"
                                } else {
                                    "Screen driver (Shizuku or Accessibility Service) is not active. Enable it and tap Continue."
                                }
                                val paused = storage.updateE2BotTask(
                                    taskId = taskId,
                                    status = E2BotTaskStatus.WAITING_USER,
                                    waitKind = E2BotWaitKind.SCREEN_UNAVAILABLE,
                                    lastStep = if (isZh) "等待开启屏幕驱动" else "Waiting for screen driver",
                                    pendingToolCallId = call.id,
                                    pendingToolName = call.name,
                                    pendingToolArgs = call.arguments,
                                    pendingToolSideEffect = hasSideEffect,
                                    waitingReason = a11yReason,
                                    logStage = "A11Y_OFF",
                                    logDetail = a11yReason
                                )
                                refreshTasksState()
                                if (paused != null) notifier.onTaskEvent(paused)
                                return
                            }

                            // Ensure E2 Core's own Task Detail page isn't sitting in foreground when ui_* runs on physical screen!
                            if (call.name != "open_app" && screenProbe.currentForegroundPackage() == appContext.packageName) {
                                if (task.targetPackage.isNotBlank()) {
                                    screenProbe.bringPackageToFront(task.targetPackage)
                                    delay(650L)
                                } else if (isFullAuto) {
                                    screenProbe.navigateHomeForDesktopInspection()
                                    delay(550L)
                                }
                            }
                        }
                        usedScreenToolInRun = true
                    }

                    // 3C. Persist pre-dispatch checkpoint BEFORE executing tool (critical for crash side-effect safety!)
                    val runToolStep = if (isZh) "正在调用工具：${call.name}..." else "Running tool: ${call.name}..."
                    val updatedBeforeTool = storage.updateE2BotTask(
                        taskId = taskId,
                        lastStep = runToolStep,
                        pendingToolCallId = call.id,
                        pendingToolName = call.name,
                        pendingToolArgs = call.arguments,
                        pendingToolSideEffect = hasSideEffect,
                        logStage = "TOOL_START",
                        logDetail = "${call.name}(${call.arguments.take(80)})"
                    )
                    refreshTasksState()
                    if (updatedBeforeTool != null) notifier.onForegroundProgress(updatedBeforeTool)

                    val resolvedTargetPkg = if (call.name == "open_app") {
                        mcpManager.resolveTargetPackageForOpenApp(call.arguments)
                    } else null

                    // GPT-6.3 ASTRA [RUNTIME] BEGIN
                    // Purpose: E2BotEngine adapter
                    // GPT-6.3 ASTRA [E2-V2-RECOVERY] BEGIN
                    // Purpose: Integrate V2 recovery
                    val output = runtime.execute(call,bot = true)
                    if(runtime.uncertainEffect) {
                        holdUncertain(taskId,isZh)
                        return
                    }
                    // GPT-6.3 ASTRA [E2-V2-RECOVERY] END
                    // GPT-6.3 ASTRA [RUNTIME] END

                    // Allow target app launch animation to settle when open_app finishes
                    if (call.name == "open_app" && ranOnOffscreenVirtualDisplay) {
                        delay(500L)
                    }

                    ensureNotCancelled(taskId)

                    val doneToolStep = if (isZh) "工具返回：${call.name}" else "Tool result: ${call.name}"
                    storage.commitE2BotToolResultAtomic(
                        taskId = taskId,
                        sessionId = task.sessionId,
                        call = call,
                        output = output,
                        lastStep = doneToolStep,
                        newTargetPackage = resolvedTargetPkg
                    )
                    if (call.name == "save_memory" || call.name == "delete_memory") {
                        runCatching {
                            memoryManager.getLongTermMemorySnapshot(
                                summaryBudgetTokens = botSettings.longTermSummaryBudget,
                                forceRecompress = true
                            )
                        }
                    }
                    refreshTasksState()
                    onSessionMessagesUpdated?.invoke(task.sessionId)

                    // If safety fuse (password / payment checkout) triggered during screen automation, pause immediately for user!
                    // GPT-6.3 ASTRA [RUNTIME] BEGIN
                    // Purpose: E2BotEngine adapter
                    if (runtime.pause != null && !output.contains("【安全护栏拦截】")) {
                        val paused = storage.updateE2BotTask(taskId = taskId,status = E2BotTaskStatus.INTERRUPTED,
                            waitKind = E2BotWaitKind.READ_CHECKPOINT,waitingReason = runtime.pause!!,
                            lastStep = runtime.pause!!, logStage = "VERIFY",logDetail = runtime.pause!!)
                        refreshTasksState()
                        if (paused != null) notifier.onTaskEvent(paused)
                        return
                    }
                    if (output.contains("【安全护栏拦截】")) {
                    // GPT-6.3 ASTRA [RUNTIME] END
                        E2FloatingOverlay.dismiss()
                        val paused = storage.updateE2BotTask(
                            taskId = taskId,
                            status = E2BotTaskStatus.WAITING_USER,
                            waitKind = E2BotWaitKind.SCREEN_UNAVAILABLE,
                            lastStep = if (isZh) "敏感页面安全暂停" else "Paused on sensitive screen",
                            waitingReason = output,
                            logStage = "SAFETY_FUSE",
                            logDetail = output
                        )
                        refreshTasksState()
                        if (paused != null) notifier.onTaskEvent(paused)
                        return
                    }
                }
            }
        } catch (ce: CancellationException) {
            val latest = storage.getE2BotTask(taskId)
            if (latest != null && taskId in cancelledTaskIds && !latest.status.isTerminal) {
                finalizeCancelledStateInDb(latest, isZh)
                refreshTasksState()
                onSessionMessagesUpdated?.invoke(latest.sessionId)
            }
            throw ce
        } catch (e: Exception) {
            val latest = storage.getE2BotTask(taskId)
            if (taskId in cancelledTaskIds) {
                if (latest != null && !latest.status.isTerminal) {
                    finalizeCancelledStateInDb(latest, isZh)
                    refreshTasksState()
                }
                return
            }
            val errMsg = if (isZh) {
                "执行失败：${e.message ?: "网络请求异常或连接中断"}"
            } else {
                "Execution failed: ${e.message ?: "Network error"}"
            }
            if (latest != null) {
                // GPT-6.3 ASTRA [E2-V2-RECOVERY] BEGIN
                // Purpose: Integrate V2 recovery
                if(latest.pendingToolSideEffect && latest.pendingToolCallId.isNotBlank()) {
                    holdUncertain(taskId,isZh)
                    return
                }
                // Clear in-flight checkpoint if the exception came from network/LLM before any external unknown crash
                // GPT-6.3 ASTRA [E2-V2-RECOVERY] END
                val failed = storage.updateE2BotTask(
                    taskId = taskId,
                    status = E2BotTaskStatus.FAILED,
                    waitKind = E2BotWaitKind.NONE,
                    lastStep = errMsg,
                    pendingToolCallId = "",
                    pendingToolName = "",
                    pendingToolArgs = "",
                    pendingToolSideEffect = false,
                    resultText = errMsg,
                    logStage = "FAILED",
                    logDetail = errMsg
                )
                refreshTasksState()
                if (failed != null) notifier.onTaskEvent(failed)
            }
        } finally {
            mcpManager.screenDriverRouter.unregisterTaskVirtualSession(taskId)?.let { handle ->
                runCatching { mcpManager.screenDriverRouter.shizukuHost.closeVirtualSession(handle.leaseId) }
            }
            if (_streamingFlow.value.taskId == taskId) {
                _streamingFlow.value = E2BotStreamingSlice()
            }
            E2FloatingOverlay.onEmergencyStop = previousStopHook
        }
    }

    private fun ensureNotCancelled(taskId: Long) {
        if (taskId in cancelledTaskIds) {
            throw CancellationException("Task #$taskId cancelled by user")
        }
    }

    private fun finalizeCancelledStateInDb(task: E2BotTask, isZh: Boolean) {
        val history = storage.getMessages(task.sessionId)
        val unfinished = findUnfinishedToolCalls(history)
        if (unfinished.isNotEmpty()) {
            healRemainingCallsOnAbort(
                sessionId = task.sessionId,
                calls = unfinished,
                note = if (isZh) "[用户已停止任务，未执行该动作]" else "[Task stopped by user; tool not executed]"
            )
        }
        val cancelText = if (isZh) "任务已被用户停止（已完成步骤均已保留）" else "Task stopped by user (completed steps preserved)"
        storage.updateE2BotTask(
            taskId = task.id,
            status = E2BotTaskStatus.CANCELLED,
            waitKind = E2BotWaitKind.NONE,
            lastStep = if (isZh) "已停止" else "Cancelled",
            pendingToolCallId = "",
            pendingToolName = "",
            pendingToolArgs = "",
            pendingToolSideEffect = false,
            waitingReason = "",
            resultText = cancelText,
            logStage = "CANCELLED",
            logDetail = cancelText
        )
    }

    private fun findUnfinishedToolCalls(history: List<ChatMessage>): List<ToolCallItem> {
        if (history.isEmpty()) return emptyList()
        val lastAssistantIdx = history.indexOfLast { it.role == "assistant" }
        if (lastAssistantIdx < 0) return emptyList()
        // If there is a newer user message after lastAssistantIdx, that assistant turn is no longer active
        if (history.subList(lastAssistantIdx + 1, history.size).any { it.role == "user" }) {
            return emptyList()
        }
        val assistantMsg = history[lastAssistantIdx]
        val allCalls = assistantMsg.parseToolCalls()
        if (allCalls.isEmpty()) return emptyList()

        val doneIds = history.subList(lastAssistantIdx + 1, history.size)
            .filter { it.role == "tool" && it.toolCallId.isNotBlank() }
            .map { it.toolCallId }
            .toSet()
        return allCalls.filter { it.id !in doneIds }
    }

    private fun healRemainingCallsOnAbort(sessionId: Long, calls: List<ToolCallItem>, note: String) {
        for (c in calls) {
            if (!storage.hasCommittedTool(sessionId,c.id)) {
                storage.insertMessage(
                    ChatMessage(
                        sessionId = sessionId,
                        role = "tool",
                        content = note,
                        toolCallId = c.id,
                        toolName = c.name
                    )
                )
            }
        }
    }

    private fun buildE2BotPromptSuffix(existingMcpPrompt: String, isZh: Boolean): String {
        val botGuide = if (isZh) {
            "【E2Bot 后台执行模式说明】当前你正在以 E2Bot 本机异步任务模式运行。对于不需要操作屏幕的步骤（如文本分析、设备状态读取、日历/剪贴板查询、MCP 工具等）请直接完成；若任务需要先处理文本再操作目标 App，请先完成非屏幕步骤，再调用 open_app 与 ui_read_screen 等屏幕工具。完成后给出清晰完整的最终汇报。"
        } else {
            "[E2Bot Background Mode] Complete non-screen steps first before calling open_app / ui_* screen tools, and conclude with a clear final report."
        }
        return if (existingMcpPrompt.isBlank()) botGuide else "$existingMcpPrompt\n\n$botGuide"
    }

    private fun describeToolAction(call: ToolCallItem, isZh: Boolean): String {
        val argsObj = runCatching { JSONObject(call.arguments) }.getOrNull()
        return when (call.name) {
            "open_app" -> {
                val app = argsObj?.optCleanString("app").orEmpty()
                if (isZh) "打开应用「$app」" else "Open app '$app'"
            }
            "ui_read_screen" -> if (isZh) "读取当前屏幕控件树" else "Read current screen"
            "ui_tap" -> if (isZh) "点击屏幕控件" else "Tap screen control"
            "ui_input_text" -> if (isZh) "在屏幕输入框填入文本" else "Input text on screen"
            "ui_swipe" -> if (isZh) "滑动屏幕翻页" else "Swipe screen"
            "ui_pinch" -> if (isZh) "双指缩放画面" else "Pinch zoom screen"
            "ui_key" -> if (isZh) "发送键盘按键" else "Send keyboard key"
            "ui_screenshot" -> if (isZh) "截取屏幕画面" else "Capture screenshot"
            "ui_nav" -> if (isZh) "执行系统导航按键" else "System navigation"
            else -> call.name
        }
    }

    private fun preCompressTaskSession(sessionId: Long, settings: AppSettings) {
        if (!settings.compressEnabled) return
        val msgs = storage.getMessages(sessionId)
        val triples = msgs.mapNotNull { ContextBuilder.toMemoryIngestTriple(it) }
        memoryManager.ingestConversationMessages(sessionId, triples)
        val histBudget = (settings.contextTokenBudget / 2).coerceAtLeast(256)
        memoryManager.compressMemory(
            blockId = MemoryManager.sessionBlockId(sessionId),
            budget = TokenBudget(inputLimit = histBudget, reserved = 0),
            mode = MemoryMode.CONTEXT,
            recentTurns = 0
        )
    }

    companion object {
        @Volatile
        private var sharedEngine: E2BotEngine? = null

        fun getShared(context: Context): E2BotEngine {
            return sharedEngine ?: synchronized(this) {
                sharedEngine ?: run {
                    val appCtx = context.applicationContext
                    val storage = AppStorage.getShared(appCtx)
                    val memMgr = SharedAgentRuntime.getMemoryManager(appCtx)
                    E2BotEngine(
                        appContext = appCtx,
                        storage = storage,
                        memoryManager = memMgr
                    ).also { sharedEngine = it }
                }
            }
        }
    }
}
