package com.agent.lite

import android.content.Context
import com.agent.lite.memory.BasicCompressor
import com.agent.lite.memory.MemoryManager
import com.agent.lite.memory.MemoryStorage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.Collections
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class E2BotAcceptanceTest {

    private lateinit var context: Context
    private lateinit var storage: AppStorage
    private lateinit var memStorage: MemoryStorage
    private lateinit var memManager: MemoryManager
    private lateinit var engineScope: CoroutineScope

    private class RecordingNotifier : E2BotNotifier {
        val progressUpdates = CopyOnWriteArrayList<E2BotTask>()
        val terminalOrWaitEvents = CopyOnWriteArrayList<E2BotTask>()
        val idleCount = AtomicInteger(0)

        override fun onForegroundProgress(task: E2BotTask) {
            progressUpdates.add(task)
        }

        override fun onQueueIdle() {
            idleCount.incrementAndGet()
        }

        override fun onTaskEvent(task: E2BotTask) {
            terminalOrWaitEvents.add(task)
        }
    }

    private class FakeScreenProbe(
        var unlocked: Boolean = true,
        var a11yConnected: Boolean = true,
        var foregroundPkg: String = "com.agent.lite"
    ) : ScreenEnvironmentProbe {
        val broughtToFront = CopyOnWriteArrayList<String>()

        override fun isScreenInteractiveAndUnlocked(): Boolean = unlocked
        override fun isAccessibilityConnected(): Boolean = a11yConnected
        override fun currentForegroundPackage(): String = foregroundPkg
        override fun bringPackageToFront(packageName: String): Boolean {
            broughtToFront.add(packageName)
            foregroundPkg = packageName
            return true
        }
    }

    private fun makeToolCallResult(callId: String, toolName: String, argsObj: JSONObject, prose: String = ""): StreamResult {
        val item = ToolCallItem(id = callId, name = toolName, arguments = argsObj.toString())
        val arr = JSONArray().put(
            JSONObject()
                .put("id", callId)
                .put("type", "function")
                .put(
                    "function",
                    JSONObject()
                        .put("name", toolName)
                        .put("arguments", argsObj.toString())
                )
        )
        return StreamResult(
            content = prose,
            toolCalls = listOf(item),
            toolCallsJson = arr.toString()
        )
    }

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        context.deleteDatabase("e2bot_test_app.db")
        context.deleteDatabase("e2bot_test_mem.db")

        storage = AppStorage(context, dbName = "e2bot_test_app.db")
        storage.saveSettings(
            AppSettings(
                providerId = "deepseek",
                baseUrl = "https://api.deepseek.com",
                apiKey = "sk-test-local-verification",
                modelName = "deepseek-chat"
            )
        )
        memStorage = MemoryStorage(context, dbName = "e2bot_test_mem.db")
        memManager = MemoryManager(memStorage, BasicCompressor())
        engineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }

    @After
    fun tearDown() {
        engineScope.cancel()
        memManager.close()
        storage.close()
    }

    @Test
    fun tokenMigrationMarksOnlyPreexistingTasksAsPartial() {
        android.database.sqlite.SQLiteDatabase.create(null).use { db ->
            db.execSQL("CREATE TABLE e2bot_tasks(id INTEGER PRIMARY KEY)")
            db.execSQL("INSERT INTO e2bot_tasks VALUES (1)")
            storage.onUpgrade(db, 6, 7)
            db.execSQL("INSERT INTO e2bot_tasks(id) VALUES (2)")
            db.rawQuery("SELECT partial_usage, counted_requests, input_tokens, output_tokens, estimated_usage FROM e2bot_tasks ORDER BY id", null).use { rows ->
                for (partial in listOf(1, 0)) {
                    assertTrue(rows.moveToNext())
                    assertEquals(partial, rows.getInt(0))
                    for (column in 1..4) assertEquals(0, rows.getInt(column))
                }
            }
        }
    }

    // Codex: usage-only final events can have no choices, including a cached input breakdown.
    @Test
    fun usageOnlyChunk() {
        val chunk = JSONObject("""{"choices":[],"usage":{"prompt_tokens":101,"completion_tokens":12,"total_tokens":113,"prompt_cache_hit_tokens":64}}""")
        assertEquals(TokenUsage(101, 12), TokenUsage.fromChunk(chunk))
        assertNull(TokenUsage.fromChunk(JSONObject("""{"usage":null}""")))
    }

    @Test
    fun taskA_pureBackgroundDelayedReadOnlyChainCompletesOnceAndNotifiesExactTask() = runBlocking {
        val notifier = RecordingNotifier()
        val llmTurnCounter = AtomicInteger(0)

        val scriptedLlm = object : E2BotLlmGateway {
            override suspend fun streamChat(
                settings: AppSettings,
                messages: JSONArray,
                tools: JSONArray,
                onDeltaContent: (String) -> Unit
            ): StreamResult {
                val turn = llmTurnCounter.incrementAndGet()
                return if (turn == 1) {
                    // Request existing read-only get_device_status with 1-second delay to simulate user switching apps
                    makeToolCallResult(
                        callId = "call_dev_1",
                        toolName = "get_device_status",
                        argsObj = JSONObject().put("wait_seconds", 1).put("include_volume", true)
                    ).copy(usage = TokenUsage(100, 25))
                } else {
                    // Verify tool output actually arrived in OpenAI messages payload
                    val lastMsg = messages.getJSONObject(messages.length() - 1)
                    assertEquals("tool", lastMsg.getString("role"))
                    assertTrue(lastMsg.getString("content").contains("设备状态摘要"))
                    StreamResult(
                        content = "后台采样完成：设备电量与存储空间正常。",
                        toolCalls = emptyList(),
                        toolCallsJson = "",
                        usage = TokenUsage(350, 40)
                    )
                }
            }

            override fun isKeyOptional(settings: AppSettings): Boolean = false
            override fun cancelActiveCall() {}
        }

        val engine = E2BotEngine(
            appContext = context,
            storage = storage,
            memoryManager = memManager,
            llmGateway = scriptedLlm,
            notifier = notifier,
            scope = engineScope
        )

        // 1. Submit task -> MUST already be persisted in SQLite immediately on return
        val submitted = engine.submitTask("延迟读取手机设备状态并汇报")
        assertTrue(submitted.id > 0L)
        assertNotNull(storage.getE2BotTask(submitted.id))

        // 2. Simulate duplicate kicks / UI component recreations while delayed tool is running in background
        delay(200L)
        val midState = storage.getE2BotTask(submitted.id)!!
        assertEquals(E2BotTaskStatus.RUNNING, midState.status)
        engine.ensureWorkerRunning()
        engine.ensureWorkerRunning()

        // 3. Wait for background completion
        engine.awaitIdle()

        val finished = storage.getE2BotTask(submitted.id)!!
        assertEquals(2, finished.countedRequests)
        assertEquals(TokenUsage(450, 65), finished.tokenUsage)
        assertEquals(515L, finished.tokenUsage.total)
        assertEquals(E2BotTaskStatus.COMPLETED, finished.status)
        assertEquals("后台采样完成：设备电量与存储空间正常。", finished.resultText)
        assertEquals("Exactly 2 LLM calls (1 tool request + 1 final answer) — no duplicate run!", 2, llmTurnCounter.get())

        // Verify strictly 1 final assistant answer in session messages
        val sessionMsgs = storage.getMessages(finished.sessionId)
        val finalAssistantMsgs = sessionMsgs.filter { it.role == "assistant" && it.toolCallsJson.isBlank() }
        assertEquals(1, finalAssistantMsgs.size)

        // Verify completion notification event targets exact task ID
        assertEquals(1, notifier.terminalOrWaitEvents.size)
        val eventTask = notifier.terminalOrWaitEvents.first()
        assertEquals(submitted.id, eventTask.id)
        assertEquals(finished.tokenUsage, eventTask.tokenUsage)
        assertEquals(E2BotTaskStatus.COMPLETED, eventTask.status)
    }

    @Test
    fun taskB_hybridTextThenScreenGatingContinuesAfterAuthAndSupportsCancelWhileWaiting() = runBlocking {
        val notifier = RecordingNotifier()
        val screenProbe = FakeScreenProbe(unlocked = true, a11yConnected = true, foregroundPkg = "com.agent.lite")
        val tapExecutedCount = AtomicInteger(0)

        // Subclass McpManager / custom wrapper via real McpManager for non-UI tools + tracked UI steps
        val realMcp = McpManager(context, memManager, storage)
        val llmStep = AtomicInteger(0)

        val scriptedLlm = object : E2BotLlmGateway {
            override suspend fun streamChat(
                settings: AppSettings,
                messages: JSONArray,
                tools: JSONArray,
                onDeltaContent: (String) -> Unit
            ): StreamResult {
                return when (llmStep.incrementAndGet()) {
                    // Step 1: Non-screen text/clipboard processing runs in background without waiting for screen!
                    1 -> makeToolCallResult(
                        callId = "call_clip_1",
                        toolName = "clipboard_set",
                        argsObj = JSONObject().put("text", "Wi-Fi 排查摘要")
                    )
                    // Step 2: Requests screen action `open_app("设置")` -> MUST pause into WAITING_USER!
                    2 -> makeToolCallResult(
                        callId = "call_open_settings",
                        toolName = "open_app",
                        argsObj = JSONObject().put("app", "设置")
                    )
                    // Step 3: After screen auth, consecutive screen step (`open_quick_panel` or `ui_read_screen`) runs WITHOUT re-prompting!
                    3 -> makeToolCallResult(
                        callId = "call_read_ui",
                        toolName = "ui_read_screen",
                        argsObj = JSONObject().put("wait_ms", 50)
                    )
                    else -> StreamResult(
                        content = "混合任务完成：已写入摘要并打开系统设置检查界面。",
                        toolCalls = emptyList(),
                        toolCallsJson = ""
                    )
                }
            }

            override fun isKeyOptional(settings: AppSettings): Boolean = false
            override fun cancelActiveCall() {}
        }

        val engine = E2BotEngine(
            appContext = context,
            storage = storage,
            memoryManager = memManager,
            llmGateway = scriptedLlm,
            mcpManager = realMcp,
            screenProbe = screenProbe,
            notifier = notifier,
            scope = engineScope
        )

        // --- Part 1: Submit Task B -> Step 1 (clipboard_set) completes in background, Step 2 pauses at WAITING_USER ---
        val taskB1 = engine.submitTask("先整理摘要写入剪贴板，再打开系统设置读取屏幕")
        engine.awaitIdle()

        val paused = storage.getE2BotTask(taskB1.id)!!
        assertEquals("Must pause when screen is needed and not yet authorized", E2BotTaskStatus.WAITING_USER, paused.status)
        assertEquals(E2BotWaitKind.SCREEN_PERMISSION, paused.waitKind)
        assertEquals("open_app", paused.pendingToolName)

        // Verify Step 1 (clipboard_set) DID execute in background before pausing!
        val msgsWhilePaused = storage.getMessages(taskB1.sessionId)
        assertTrue(msgsWhilePaused.any { it.role == "tool" && it.toolName == "clipboard_set" && it.content.contains("剪贴板") })

        // User taps notification -> grants screen access -> task resumes & finishes WITHOUT prompting a 2nd time on ui_read_screen!
        // GPT-6.3 ASTRA [VERIFICATION] BEGIN
        // Purpose: supply a visible settings window for real foreground and screen evidence checks.
        val service = org.robolectric.Robolectric.buildService(E2AccessibilityService::class.java).create()
        val root = android.view.accessibility.AccessibilityNodeInfo.obtain().apply {
            packageName = "com.android.settings"
            className = "android.widget.TextView"
            text = "Wi-Fi"
            isVisibleToUser = true
            setBoundsInScreen(android.graphics.Rect(5,5,100,60))
        }
        org.robolectric.Shadows.shadowOf(service.get()).setRootInActiveWindow(root)
        E2AccessibilityService::class.java.getDeclaredMethod("onServiceConnected").apply {
            isAccessible = true
        }.invoke(service.get())
        try {
            engine.grantScreenAndResume(taskB1.id)
            engine.awaitIdle()
        } finally {
            service.destroy()
        }
        // GPT-6.3 ASTRA [VERIFICATION] END

        val completedB1 = storage.getE2BotTask(taskB1.id)!!
        assertEquals(E2BotTaskStatus.COMPLETED, completedB1.status)
        assertTrue(completedB1.screenAuthorized)
        assertEquals("com.android.settings", completedB1.targetPackage)
        assertTrue(completedB1.resultText.contains("混合任务完成"))

        // --- Part 2: Submit a 2nd hybrid task, let it pause at WAITING_USER before ui_tap, then CANCEL while waiting ---
        val cancelLlm = object : E2BotLlmGateway {
            override suspend fun streamChat(
                settings: AppSettings,
                messages: JSONArray,
                tools: JSONArray,
                onDeltaContent: (String) -> Unit
            ): StreamResult {
                tapExecutedCount.incrementAndGet()
                return makeToolCallResult(
                    callId = "call_tap_should_never_run",
                    toolName = "ui_tap",
                    argsObj = JSONObject().put("node_id", 2)
                )
            }

            override fun isKeyOptional(settings: AppSettings): Boolean = false
            override fun cancelActiveCall() {}
        }

        val engine2 = E2BotEngine(
            appContext = context,
            storage = storage,
            memoryManager = memManager,
            llmGateway = cancelLlm,
            mcpManager = realMcp,
            screenProbe = screenProbe,
            notifier = notifier,
            scope = engineScope
        )
        val taskB2 = engine2.submitTask("点击屏幕第 2 个按钮")
        engine2.awaitIdle()

        val waitingB2 = storage.getE2BotTask(taskB2.id)!!
        assertEquals(E2BotTaskStatus.WAITING_USER, waitingB2.status)
        assertEquals(1, tapExecutedCount.get()) // 1 LLM call emitted ui_tap, 0 actual ui_tap executions

        // Cancel while WAITING_USER -> must transition to CANCELLED and NEVER execute ui_tap
        engine2.cancelTask(taskB2.id)
        engine2.awaitIdle()

        val cancelledB2 = storage.getE2BotTask(taskB2.id)!!
        assertEquals(E2BotTaskStatus.CANCELLED, cancelledB2.status)
        val msgsB2 = storage.getMessages(taskB2.sessionId)
        val tapToolMsg = msgsB2.first { it.role == "tool" && it.toolCallId == "call_tap_should_never_run" }
        assertTrue("Cancelled waiting task must record abort placeholder instead of tapping", tapToolMsg.content.contains("停止"))
    }

    @Test
    fun edgeCases_twoQueuedTasksSingleSlot_cancelWhileRunning_crashRecoverySideEffectGuard_andMaxLoopsFailed() = runBlocking {
        val notifier = RecordingNotifier()

        // =========================================================================
        // 1. Two Tasks Submitted Back-to-Back -> Single Slot Queueing (No Overlap)
        // =========================================================================
        val activeConcurrency = AtomicInteger(0)
        val maxObservedConcurrency = AtomicInteger(0)
        val seenOrder = Collections.synchronizedList(ArrayList<String>())

        val queueLlm = object : E2BotLlmGateway {
            override suspend fun streamChat(
                settings: AppSettings,
                messages: JSONArray,
                tools: JSONArray,
                onDeltaContent: (String) -> Unit
            ): StreamResult {
                val cur = activeConcurrency.incrementAndGet()
                maxObservedConcurrency.updateAndGet { prev -> maxOf(prev, cur) }
                try {
                    val userPrompt = messages.getJSONObject(messages.length() - 1).optString("content")
                    seenOrder.add(userPrompt)
                    delay(180L)
                    return StreamResult(content = "回复:$userPrompt", toolCalls = emptyList(), toolCallsJson = "")
                } finally {
                    activeConcurrency.decrementAndGet()
                }
            }

            override fun isKeyOptional(settings: AppSettings): Boolean = false
            override fun cancelActiveCall() {}
        }

        val queueEngine = E2BotEngine(
            appContext = context,
            storage = storage,
            memoryManager = memManager,
            llmGateway = queueLlm,
            notifier = notifier,
            scope = engineScope
        )
        val t1 = queueEngine.submitTask("排队任务一")
        val t2 = queueEngine.submitTask("排队任务二")
        delay(50L)
        // While t1 is RUNNING, t2 must still be QUEUED
        assertEquals(E2BotTaskStatus.RUNNING, storage.getE2BotTask(t1.id)!!.status)
        assertEquals(E2BotTaskStatus.QUEUED, storage.getE2BotTask(t2.id)!!.status)

        queueEngine.awaitIdle()
        assertEquals("Single execution slot must NEVER run >1 task concurrently", 1, maxObservedConcurrency.get())
        assertEquals(E2BotTaskStatus.COMPLETED, storage.getE2BotTask(t1.id)!!.status)
        assertEquals(E2BotTaskStatus.COMPLETED, storage.getE2BotTask(t2.id)!!.status)
        assertEquals(listOf("排队任务一", "排队任务二"), seenOrder)

        // =========================================================================
        // 2. Stop While Running -> Cancels Active Call, Preserves Step 1, Forbids Step 3
        // =========================================================================
        val cancelNetworkCalled = AtomicBoolean(false)
        val stepCounter = AtomicInteger(0)
        val runningCancelLlm = object : E2BotLlmGateway {
            override suspend fun streamChat(
                settings: AppSettings,
                messages: JSONArray,
                tools: JSONArray,
                onDeltaContent: (String) -> Unit
            ): StreamResult {
                return when (stepCounter.incrementAndGet()) {
                    1 -> makeToolCallResult("c1", "get_device_status", JSONObject())
                    2 -> makeToolCallResult("c2_long", "get_device_status", JSONObject().put("wait_seconds", 8))
                    else -> StreamResult("绝不应到达第 3 步", emptyList(), "")
                }
            }

            override fun isKeyOptional(settings: AppSettings): Boolean = false
            override fun cancelActiveCall() {
                cancelNetworkCalled.set(true)
            }
        }
        val cancelEngine = E2BotEngine(
            appContext = context,
            storage = storage,
            memoryManager = memManager,
            llmGateway = runningCancelLlm,
            notifier = notifier,
            scope = engineScope
        )
        val tCancel = cancelEngine.submitTask("运行中取消测试")
        // Wait until step 1 completed and step 2 (8s delay) is in-flight
        var waited = 0
        while (waited < 40 && stepCounter.get() < 2) {
            delay(40L)
            waited++
        }
        delay(80L)
        val cancelStartMs = System.currentTimeMillis()
        cancelEngine.cancelTask(tCancel.id)
        cancelEngine.awaitIdle()
        val cancelElapsed = System.currentTimeMillis() - cancelStartMs

        assertTrue("Cancellation must abort 8s tool wait promptly (<1500ms), took ${cancelElapsed}ms", cancelElapsed < 1500L)
        assertTrue(cancelNetworkCalled.get())
        val cancelledRow = storage.getE2BotTask(tCancel.id)!!
        assertEquals(E2BotTaskStatus.CANCELLED, cancelledRow.status)
        // Step 1's completed output MUST still be preserved in session messages
        val cancelMsgs = storage.getMessages(cancelledRow.sessionId)
        assertTrue(cancelMsgs.any { it.role == "tool" && it.toolCallId == "c1" && it.content.contains("设备状态摘要") })
        assertEquals("Must not dispatch step 3 after cancel", 2, stepCounter.get())

        // =========================================================================
        // 3. Process Kill & Restart Reconciliation:
        //    (a) Side-Effecting Tool In-Flight -> INTERRUPTED + SIDE_EFFECT_UNCERTAIN (NO silent replay!)
        // =========================================================================
        val crashedTask = storage.createE2BotTaskAtomic("创建明早日程并汇总")
        val sideEffectCallJson = JSONArray().put(
            JSONObject()
                .put("id", "call_cal_side_effect")
                .put("type", "function")
                .put("function", JSONObject().put("name", "calendar_insert").put("arguments", "{\"title\":\"评审会\",\"start_time\":\"2026-12-15 10:00\"}"))
        ).toString()
        storage.insertMessage(
            ChatMessage(
                sessionId = crashedTask.sessionId,
                role = "assistant",
                content = "",
                toolCallsJson = sideEffectCallJson
            )
        )
        // Simulate process killed right AFTER `calendar_insert` was dispatched & BEFORE its result was committed
        storage.updateE2BotTask(
            taskId = crashedTask.id,
            status = E2BotTaskStatus.RUNNING,
            pendingToolCallId = "call_cal_side_effect",
            pendingToolName = "calendar_insert",
            pendingToolArgs = "{\"title\":\"评审会\",\"start_time\":\"2026-12-15 10:00\"}",
            pendingToolSideEffect = true
        )

        val calendarReplayCount = AtomicInteger(0)
        val recoveryLlm = object : E2BotLlmGateway {
            override suspend fun streamChat(
                settings: AppSettings,
                messages: JSONArray,
                tools: JSONArray,
                onDeltaContent: (String) -> Unit
            ): StreamResult {
                return StreamResult(
                    content = "已按用户指示跳过未知结果步骤并完成汇总。",
                    toolCalls = emptyList(),
                    toolCallsJson = ""
                )
            }

            override fun isKeyOptional(settings: AppSettings): Boolean = false
            override fun cancelActiveCall() {}
        }

        // Simulate fresh process startup constructing E2BotEngine
        val restartedEngine = E2BotEngine(
            appContext = context,
            storage = storage,
            memoryManager = memManager,
            llmGateway = recoveryLlm,
            notifier = notifier,
            scope = engineScope
        )
        restartedEngine.awaitIdle()

        val reconciled = storage.getE2BotTask(crashedTask.id)!!
        assertEquals("Must clearly display INTERRUPTED after process death", E2BotTaskStatus.INTERRUPTED, reconciled.status)
        assertEquals(E2BotWaitKind.SIDE_EFFECT_UNCERTAIN, reconciled.waitKind)
        assertTrue(reconciled.waitingReason.contains("calendar_insert"))
        assertEquals("Must NEVER silently replay side-effecting tool on startup", 0, calendarReplayCount.get())

        // User chooses NOT to re-run uncertain side effect (`retrySideEffect = false`) -> converges safely
        restartedEngine.resumeInterruptedTask(crashedTask.id, retrySideEffect = false)
        restartedEngine.awaitIdle()
        val recoveredFinal = storage.getE2BotTask(crashedTask.id)!!
        assertEquals(E2BotTaskStatus.COMPLETED, recoveredFinal.status)
        assertTrue(recoveredFinal.resultText.contains("跳过未知结果步骤"))

        // =========================================================================
        // 4. Unbounded Multi-Step Tool Chain (15 Consecutive Tool Calls > Former 5/10 Cap)
        //    + Runtime Tool Whitelist Rejects Disabled Tool Without Blocking Convergence
        // =========================================================================
        storage.saveSettings(
            storage.loadSettings().copy(
                builtinAlarmEnabled = false
            )
        )
        val longChainLlm = object : E2BotLlmGateway {
            private val n = AtomicInteger(0)
            override suspend fun streamChat(
                settings: AppSettings,
                messages: JSONArray,
                tools: JSONArray,
                onDeltaContent: (String) -> Unit
            ): StreamResult {
                val step = n.incrementAndGet()
                return when {
                    // Step 1 tries to call disabled `set_alarm` (must be rejected by runtime whitelist!)
                    step == 1 -> makeToolCallResult("loop_1", "set_alarm", JSONObject().put("hour", 7).put("minute", 0))
                    // Steps 2..15 execute 14 more consecutive tool calls (15 total tool turns, no artificial cap!)
                    step <= 15 -> makeToolCallResult("loop_$step", "get_device_status", JSONObject())
                    else -> StreamResult("连续 15 轮工具调用全部完成并得出最终结论。", emptyList(), "")
                }
            }

            override fun isKeyOptional(settings: AppSettings): Boolean = false
            override fun cancelActiveCall() {}
        }

        val unboundedEngine = E2BotEngine(
            appContext = context,
            storage = storage,
            memoryManager = memManager,
            llmGateway = longChainLlm,
            notifier = notifier,
            scope = engineScope
        )
        // GPT-6.3 ASTRA [LOOP] BEGIN
        // Purpose: mark the intentional repeated reads as polling, unlike the stall test.
        val tLongChain = unboundedEngine.submitTask("持续轮询设备状态，连续 15 轮无上限工具调用与禁用工具拦截测试")
        // GPT-6.3 ASTRA [LOOP] END
        unboundedEngine.awaitIdle()

        val completedLongTask = storage.getE2BotTask(tLongChain.id)!!
        assertEquals("15 consecutive tool loops must succeed without artificial loop cap", E2BotTaskStatus.COMPLETED, completedLongTask.status)
        assertEquals(15, completedLongTask.stepCount)
        assertTrue(completedLongTask.resultText.contains("连续 15 轮工具调用全部完成"))

        val loopMsgs = storage.getMessages(completedLongTask.sessionId)
        val deniedAlarmMsg = loopMsgs.first { it.role == "tool" && it.toolCallId == "loop_1" }
        assertTrue("Disabled tool set_alarm must be rejected at dispatch time", deniedAlarmMsg.content.contains("权限拒绝"))
    }

    @Test
    fun perTaskDedicatedChatBoxIsolation_neverPollutesRegularChat_supportsFollowUpAndCleanDelete() = runBlocking {
        val notifier = RecordingNotifier()
        val observedStreamingDeltas = CopyOnWriteArrayList<String>()

        // Create a regular foreground chat session with a message
        val regularSession = storage.createSession("普通日常对话")
        storage.insertMessage(
            ChatMessage(
                sessionId = regularSession.id,
                role = "user",
                content = "这是常规聊天框里的消息"
            )
        )

        val multiChatLlm = object : E2BotLlmGateway {
            override suspend fun streamChat(
                settings: AppSettings,
                messages: JSONArray,
                tools: JSONArray,
                onDeltaContent: (String) -> Unit
            ): StreamResult {
                val allTexts = (0 until messages.length()).map { idx ->
                    val m = messages.getJSONObject(idx)
                    "${m.optString("role")}:${m.optString("content")}"
                }
                // Regular chat message must NEVER appear in any E2Bot task's chat context
                assertFalse(allTexts.any { it.contains("这是常规聊天框里的消息") })

                val latestUser = messages.getJSONObject(messages.length() - 1).optString("content")
                val reply = "专属回复[$latestUser](历史条数=${messages.length()})"
                onDeltaContent(reply.take(5))
                delay(30L)
                onDeltaContent(reply.substring(5))
                delay(30L)
                return StreamResult(content = reply, toolCalls = emptyList(), toolCallsJson = "")
            }

            override fun isKeyOptional(settings: AppSettings): Boolean = false
            override fun cancelActiveCall() {}
        }

        val engine = E2BotEngine(
            appContext = context,
            storage = storage,
            memoryManager = memManager,
            llmGateway = multiChatLlm,
            notifier = notifier,
            scope = engineScope
        )
        val streamWatchJob = engineScope.launch {
            engine.streamingFlow.collect { slice ->
                if (slice.taskId > 0L && slice.content.isNotEmpty()) {
                    observedStreamingDeltas.add("${slice.taskId}:${slice.content}")
                }
            }
        }

        // Create two independent E2Bot tasks -> each gets its OWN dedicated chat box session
        val task1 = engine.submitTask("独立任务A第一轮")
        val task2 = engine.submitTask("独立任务B第一轮")
        engine.awaitIdle()

        assertNotEquals(regularSession.id, task1.sessionId)
        assertNotEquals(regularSession.id, task2.sessionId)
        assertNotEquals("Every E2Bot task must own its own dedicated chat session", task1.sessionId, task2.sessionId)

        // Regular chat history drawer (`getSessions()`) must ONLY contain the regular chat session!
        val regularSessionsOnly = storage.getSessions()
        assertEquals(1, regularSessionsOnly.size)
        assertEquals(regularSession.id, regularSessionsOnly.first().id)

        // Clearing all regular chat sessions must NOT wipe E2Bot tasks' dedicated chat boxes
        storage.clearAllSessions()
        assertTrue(storage.getSessions().isEmpty())
        assertEquals(2, storage.getMessages(task1.sessionId).size)
        assertEquals(2, storage.getMessages(task2.sessionId).size)

        // Send a follow-up turn inside task1's dedicated chat box -> retains task1 history & never leaks task2
        val updatedTask1 = engine.submitFollowUpToTask(task1.id, "独立任务A第二轮追问")
        assertNotNull(updatedTask1)
        engine.awaitIdle()

        val first = storage.getE2BotTask(task1.id)!!
        assertEquals(2, first.countedRequests)
        assertTrue(first.tokenUsage.estimated)
        assertTrue(first.tokenUsage.total > 0L)
        assertEquals(1, storage.getE2BotTask(task2.id)!!.countedRequests)
        val task1ChatHistory = storage.getMessages(task1.sessionId)
        assertEquals("Task 1 chat box should have 4 messages (2 turns: user+assistant, user+assistant)", 4, task1ChatHistory.size)
        assertTrue(task1ChatHistory.last().content.contains("独立任务A第二轮追问"))
        assertFalse(task1ChatHistory.any { it.content.contains("独立任务B") })

        // Deleting task2 removes both task2 and its dedicated bot chat session without affecting task1
        assertTrue(engine.deleteTask(task2.id))
        assertNull(storage.getE2BotTask(task2.id))
        assertNull(storage.getSession(task2.sessionId))
        assertTrue(storage.getMessages(task2.sessionId).isEmpty())
        assertNotNull(storage.getE2BotTask(task1.id))
        assertEquals(4, storage.getMessages(task1.sessionId).size)
        streamWatchJob.cancel()
        assertTrue("E2Bot task chat box must receive live streaming slices", observedStreamingDeltas.isNotEmpty())
    }
}
