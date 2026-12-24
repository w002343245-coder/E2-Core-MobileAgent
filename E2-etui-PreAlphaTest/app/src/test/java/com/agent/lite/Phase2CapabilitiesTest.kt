package com.agent.lite

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Rect
import android.graphics.Color as AndroidColor
import androidx.compose.ui.graphics.Color
import com.agent.lite.memory.BasicCompressor
import com.agent.lite.memory.ContextBuilder
import com.agent.lite.memory.MemoryManager
import com.agent.lite.memory.MemoryStorage
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Phase2CapabilitiesTest {

    private lateinit var context: Context
    private lateinit var appStorage: AppStorage
    private lateinit var memStorage: MemoryStorage
    private lateinit var memManager: MemoryManager
    private lateinit var contextBuilder: ContextBuilder
    private lateinit var mcpManager: McpManager

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        context.deleteDatabase("agent_lite.db")
        context.deleteDatabase("phase2_mem.db")

        appStorage = AppStorage(context)
        memStorage = MemoryStorage(context, dbName = "phase2_mem.db")
        memManager = MemoryManager(memStorage, BasicCompressor())
        contextBuilder = ContextBuilder(memManager)
        mcpManager = McpManager(context, memManager, appStorage)
    }

    // Codex: compact an active task without losing the user instruction or splitting parallel calls.
    @Test
    fun activeTaskBudgetKeepsParallelResultsAndOriginalHistory() {
        val history = mutableListOf(ChatMessage(id = 1, sessionId = 42, role = "user", content = "Inspect only"))
        repeat(30) { step ->
            val calls = JSONArray()
            for (id in listOf("a$step", "b$step")) {
                val fn = JSONObject().put("name", "lookup").put("arguments", "{}")
                calls.put(JSONObject().put("id", id).put("type", "function").put("function", fn))
            }
            history.add(ChatMessage(sessionId = 42, role = "assistant", content = "", toolCallsJson = calls.toString()))
            for (id in listOf("a$step", "b$step")) {
                history.add(ChatMessage(sessionId = 42, role = "tool", toolCallId = id, toolName = "lookup",
                    content = "$id " + "evidence ".repeat(180) + "end"))
            }
        }
        val settings = AppSettings(contextTokenBudget = 4096, crossMemoryEnabled = false)
        val assembled = contextBuilder.buildContext(42, settings, "", history)
        val messages = assembled.openAiMessages
        assertEquals("Inspect only", messages.getJSONObject(1).getString("content"))
        assertTrue(assembled.totalEstimatedTokens <= 4096)
        assertTrue(assembled.degradationNotes.any { it.startsWith("task_compacted") })
        assertEquals("b29", messages.getJSONObject(messages.length() - 1).getString("tool_call_id"))
        for (index in 2 until messages.length() step 3) {
            val calls = messages.getJSONObject(index).getJSONArray("tool_calls")
            for (offset in 0..1) {
                assertEquals(calls.getJSONObject(offset).getString("id"),
                    messages.getJSONObject(index + 1 + offset).getString("tool_call_id"))
            }
        }
        val full = contextBuilder.buildContext(42, settings.copy(compressEnabled = false), "", history)
        assertEquals(history.size + 1, full.openAiMessages.length())
        assertEquals(history.last().content, full.openAiMessages.getJSONObject(history.size).getString("content"))
    }

    // Codex: the next model turn must still see the per-result cap, with original data intact.
    @Test
    fun oversizedResultStaysBoundedAfterAnotherStep() {
        val raw = "start " + "x".repeat(60000) + " end"
        val history = mutableListOf(ChatMessage(sessionId = 12, role = "user", content = "read"))
        for (id in listOf("first", "second")) {
            val calls = """[{"id":"$id","type":"function","function":{"name":"read","arguments":"{}"}}]"""
            history.add(ChatMessage(sessionId = 12, role = "assistant", content = "", toolCallsJson = calls))
            history.add(ChatMessage(sessionId = 12, role = "tool", toolCallId = id,
                content = if (id == "first") raw else "ok"))
            val result = contextBuilder.buildContext(12, AppSettings(contextTokenBudget = 65536), "", history)
            val preview = result.openAiMessages.getJSONObject(3).getString("content")
            assertTrue(preview.startsWith("start ") && preview.endsWith(" end"))
            assertTrue(BasicCompressor().estimateTokens(preview) <= 8192)
            assertEquals(raw, history[2].content)
        }
    }

    @Test
    fun explicitCapacityCountsSchemasAndReservesOutput() {
        val settings = AppSettings(modelWindowTokens = 262144, contextTokenBudget = 131072, maxTokens = 8192)
        appStorage.saveSettings(settings)
        try {
            val saved = appStorage.loadSettings()
            assertEquals(131072, saved.contextTokenBudget)
            assertEquals(253952, saved.availableInputTokens())
            val history = listOf(ChatMessage(sessionId = 43, role = "user", content = "hello"))
            val tools = JSONArray().put(JSONObject().put("description", "schema".repeat(1000)))
            val small = saved.copy(modelWindowTokens = 8192, maxTokens = 7168)
            val failure = runCatching { contextBuilder.buildContext(43, small, "", history, tools = tools) }
            assertTrue(failure.exceptionOrNull() is IllegalArgumentException)
        } finally {
            appStorage.saveSettings(AppSettings())
        }
    }

    @After
    fun tearDown() {
        memManager.close()
        appStorage.close()
    }

    @Test
    fun test01_markdownParserHandlesStreamingUnclosedFenceTablesAndInlineLinks() {
        // 1. Live SSE streaming unclosed fence must not drop partial code
        val streamingMd = """
            ## 核心算法演示
            请看下方流式代码：
            ```kotlin
            fun greet(name: String): String {
                return "Hello, ${'$'}name"
        """.trimIndent()

        val streamBlocks = MarkdownParser.parseBlocks(streamingMd)
        assertEquals(3, streamBlocks.size)
        assertTrue(streamBlocks[0] is MdBlock.Heading)
        assertEquals(2, (streamBlocks[0] as MdBlock.Heading).level)
        assertTrue(streamBlocks[2] is MdBlock.CodeFence)
        val fence = streamBlocks[2] as MdBlock.CodeFence
        assertEquals("kotlin", fence.language)
        assertFalse("Unclosed streaming fence should be flagged closed=false", fence.closed)
        assertTrue(fence.code.contains("fun greet"))

        // 2. Full GFM Table + Quote + Bullet List + Inline Link
        val fullMd = """
            | 模块 | 状态 |
            | :--- | :---: |
            | Markdown | 已完成 |
            | 多模态 | 已完成 |

            > 引用提示：点击 [官方文档](https://example.com/docs) 查看 `API` **详情**。

            - 第一项
            - 第二项
        """.trimIndent()

        val blocks = MarkdownParser.parseBlocks(fullMd)
        val table = blocks.filterIsInstance<MdBlock.Table>().first()
        assertEquals(listOf("模块", "状态"), table.headers)
        assertEquals(2, table.rows.size)
        assertEquals("多模态", table.rows[1][0])

        val quote = blocks.filterIsInstance<MdBlock.Quote>().first()
        val annotated = MarkdownParser.parseInline(
            text = quote.text,
            codeBg = Color.LightGray,
            codeFg = Color.Blue,
            linkColor = Color.Blue
        )
        val urls = annotated.getStringAnnotations("URL", 0, annotated.length)
        assertEquals(1, urls.size)
        assertEquals("https://example.com/docs", urls[0].item)
    }

    @Test
    fun test02_multimodalVisionAndDocumentAttachmentsAssembleOpenAiPayload() {
        // Create a real test bitmap and import via AttachmentHelper
        val rawBmp = Bitmap.createBitmap(320, 240, Bitmap.Config.ARGB_8888).apply {
            eraseColor(AndroidColor.BLUE)
        }
        val imgAtt = AttachmentHelper.importCapturedBitmap(context, rawBmp)
        val docAtt = ChatAttachment(
            kind = AttachmentKind.DOCUMENT,
            displayName = "spec.md",
            mimeType = "text/markdown",
            extractedText = "架构规范：所有密钥 100% 存储于本地沙盒。"
        )

        val session = appStorage.createSession("多模态会话")
        val serialized = AttachmentHelper.serializeList(listOf(imgAtt, docAtt))
        appStorage.insertMessage(
            ChatMessage(
                sessionId = session.id,
                role = "user",
                content = "结合架构文档分析这张截图的配色",
                attachmentsJson = serialized
            )
        )

        val loaded = appStorage.getMessages(session.id)
        assertEquals(1, loaded.size)
        assertEquals(2, loaded[0].parseAttachments().size)

        val assembled = contextBuilder.buildContext(
            sessionId = session.id,
            settings = AppSettings(
                providerId = "openai",
                baseUrl = "https://api.openai.com/v1",
                modelName = "gpt-4o",
                contextTokenBudget = 4096
            ),
            mcpPromptInjection = "",
            fullSessionHistory = loaded
        )

        // openAiMessages[0] is system, openAiMessages[1] is multimodal user message
        val userObj = assembled.openAiMessages.getJSONObject(1)
        assertEquals("user", userObj.getString("role"))
        val contentArr = userObj.getJSONArray("content")
        assertEquals(2, contentArr.length())

        val textPart = contentArr.getJSONObject(0)
        assertEquals("text", textPart.getString("type"))
        assertTrue(textPart.getString("text").contains("结合架构文档分析这张截图的配色"))
        assertTrue(textPart.getString("text").contains("所有密钥 100% 存储于本地沙盒"))

        val imgPart = contentArr.getJSONObject(1)
        assertEquals("image_url", imgPart.getString("type"))
        val dataUrl = imgPart.getJSONObject("image_url").getString("url")
        assertTrue(dataUrl.startsWith("data:image/jpeg;base64,"))

        // Also verify text-only DeepSeek endpoint degrades image attachment to plain string instead of HTTP 400 array
        val dsAssembled = contextBuilder.buildContext(
            sessionId = session.id,
            settings = AppSettings(
                providerId = "deepseek",
                baseUrl = "https://api.deepseek.com",
                modelName = "deepseek-chat",
                contextTokenBudget = 4096
            ),
            mcpPromptInjection = "",
            fullSessionHistory = loaded
        )
        val dsContent = dsAssembled.openAiMessages.getJSONObject(1).get("content")
        assertTrue("DeepSeek text model must receive plain String content to avoid HTTP 400", dsContent is String)
    }

    @Test
    fun test03_systemToolsetV2AndScheduledTaskToolsExecuteEndToEnd() = runBlocking {
        val settings = AppSettings()
        val snap = mcpManager.prepareSnapshot(settings, emptyList())
        val exposedNames = HashSet<String>()
        for (i in 0 until snap.tools.length()) {
            exposedNames.add(
                snap.tools.getJSONObject(i).getJSONObject("function").getString("name")
            )
        }

        // Verify all new tool groups are registered
        val expectedTools = listOf(
            "set_alarm", "set_timer", "open_app",
            "calendar_query", "calendar_insert",
            "clipboard_get", "clipboard_set", "share_text",
            "contact_lookup", "prepare_call_or_sms",
            "get_device_status", "set_volume", "open_quick_panel",
            "get_active_notifications",
            "create_scheduled_task", "list_scheduled_tasks", "delete_scheduled_task"
        )
        for (tool in expectedTools) {
            assertTrue("Expected built-in tool $tool to be exposed", tool in exposedNames)
        }

        // 1. Clipboard round-trip
        val clipWrite = mcpManager.executeTool(
            "clipboard_set",
            JSONObject().put("text", "E2 Core 剪贴板联调文本").toString()
        )
        assertTrue(clipWrite.contains("已写入系统剪贴板"))
        val clipRead = mcpManager.executeTool("clipboard_get", "{}")
        assertTrue(clipRead.contains("E2 Core 剪贴板联调文本"))

        // 2. Device status check
        val devStatus = mcpManager.executeTool("get_device_status", "{}")
        assertTrue(devStatus.contains("设备状态摘要"))
        assertTrue(devStatus.contains("存储空间"))

        // 3. Scheduled task lifecycle via Agent tools
        val createRes = mcpManager.executeTool(
            "create_scheduled_task",
            JSONObject()
                .put("title", "晨间日程简报")
                .put("prompt", "查询今天日历并总结重点事项")
                .put("hour", 8)
                .put("minute", 15)
                .put("repeat_daily", true)
                .toString()
        )
        assertTrue(createRes.contains("晨间日程简报"))
        assertEquals(1, appStorage.getScheduledTasks().size)
        val createdId = appStorage.getScheduledTasks().first().id

        val listRes = mcpManager.executeTool("list_scheduled_tasks", "{}")
        assertTrue(listRes.contains("08:15"))
        assertTrue(listRes.contains("晨间日程简报"))

        val delRes = mcpManager.executeTool(
            "delete_scheduled_task",
            JSONObject().put("task_id", createdId).toString()
        )
        assertTrue(delRes.contains("已删除定时任务"))
        assertTrue(appStorage.getScheduledTasks().isEmpty())
    }

    @Test
    fun test04_uiScreenTreeExtractorPrunesContainersAndEnforcesPasswordPaymentFuse() = runBlocking {
        // 1. Verify all 5 UI automation tools are exposed in McpManager
        val snap = mcpManager.prepareSnapshot(AppSettings(), emptyList())
        val names = HashSet<String>()
        for (i in 0 until snap.tools.length()) {
            names.add(snap.tools.getJSONObject(i).getJSONObject("function").getString("name"))
        }
        for (uiTool in listOf("ui_read_screen", "ui_tap", "ui_input_text", "ui_swipe", "ui_nav")) {
            assertTrue("Expected $uiTool to be exposed", uiTool in names)
        }

        // Calling ui_read_screen when AccessibilityService is off returns clean guidance without crashing
        val unconnOut = mcpManager.executeTool("ui_read_screen", "{}")
        assertTrue(unconnOut.contains("无障碍"))

        // 2. Verify ScreenTreeExtractor prunes empty decorative wrappers and indexes real controls
        val rawNodes = listOf(
            RawUiNodeData(
                className = "android.widget.FrameLayout",
                packageName = "com.demo.shop",
                text = "",
                contentDesc = "",
                hintText = "",
                viewIdName = "",
                bounds = Rect(0, 0, 1080, 2400),
                clickable = false,
                longClickable = false,
                editable = false,
                scrollable = false,
                checkable = false,
                checked = false,
                selected = false,
                isPassword = false,
                visible = true
            ),
            RawUiNodeData(
                className = "android.widget.EditText",
                packageName = "com.demo.shop",
                text = "",
                contentDesc = "",
                hintText = "搜索商品",
                viewIdName = "com.demo.shop:id/et_search",
                bounds = Rect(40, 120, 840, 220),
                clickable = true,
                longClickable = false,
                editable = true,
                scrollable = false,
                checkable = false,
                checked = false,
                selected = false,
                isPassword = false,
                visible = true
            ),
            RawUiNodeData(
                className = "android.widget.Button",
                packageName = "com.demo.shop",
                text = "搜索",
                contentDesc = "",
                hintText = "",
                viewIdName = "com.demo.shop:id/btn_go",
                bounds = Rect(860, 120, 1040, 220),
                clickable = true,
                longClickable = false,
                editable = false,
                scrollable = false,
                checkable = false,
                checked = false,
                selected = false,
                isPassword = false,
                visible = true
            )
        )

        val treeSnap = ScreenTreeExtractor.buildSnapshot("com.demo.shop", 1080, 2400, rawNodes)
        assertFalse(treeSnap.blockedBySafetyFuse)
        assertEquals(2, treeSnap.nodes.size)
        assertEquals(1, treeSnap.nodes[0].id)
        assertEquals("EditText", treeSnap.nodes[0].shortType)
        assertEquals(440, treeSnap.nodes[0].centerX)
        assertEquals(170, treeSnap.nodes[0].centerY)
        assertTrue(treeSnap.formattedTree.contains("[#1] EditText[可点,可输入] \"提示:搜索商品\""))
        assertTrue(treeSnap.formattedTree.contains("[#2] Button[可点] \"搜索\""))

        // 3. Verify Hard Safety Fuse on password node (must strip all node details!)
        val pwdSnap = ScreenTreeExtractor.buildSnapshot(
            "com.demo.bank",
            1080,
            2400,
            rawNodes + RawUiNodeData(
                className = "android.widget.EditText",
                packageName = "com.demo.bank",
                text = "••••••",
                contentDesc = "",
                hintText = "",
                viewIdName = "pwd",
                bounds = Rect(100, 600, 980, 720),
                clickable = true,
                longClickable = false,
                editable = true,
                scrollable = false,
                checkable = false,
                checked = false,
                selected = false,
                isPassword = true,
                visible = true
            )
        )
        assertTrue(pwdSnap.blockedBySafetyFuse)
        assertTrue(pwdSnap.nodes.isEmpty())
        assertFalse("Fuse must NEVER leak screen control text to LLM", pwdSnap.formattedTree.contains("搜索商品"))

        // 4. Verify Hard Safety Fuse on payment checkout prompt
        val paySnap = ScreenTreeExtractor.buildSnapshot(
            "com.eg.android.AlipayGphone",
            1080,
            2400,
            listOf(
                RawUiNodeData(
                    className = "android.widget.TextView",
                    packageName = "com.eg.android.AlipayGphone",
                    text = "请输入支付密码",
                    contentDesc = "",
                    hintText = "",
                    viewIdName = "",
                    bounds = Rect(200, 500, 880, 600),
                    clickable = false,
                    longClickable = false,
                    editable = false,
                    scrollable = false,
                    checkable = false,
                    checked = false,
                    selected = false,
                    isPassword = false,
                    visible = true
                )
            )
        )
        assertTrue(paySnap.blockedBySafetyFuse)
        assertTrue(paySnap.formattedTree.contains("安全护栏拦截"))
    }

    @Test
    fun test05_http400PreventionHistorySanitizerReasonerAndSchemaValidation() = runBlocking {
        // 1. Every single exposed tool schema MUST have non-empty `parameters.properties` (Gemini /v1beta/openai rule)
        val snap = mcpManager.prepareSnapshot(AppSettings(), emptyList())
        assertTrue(snap.tools.length() >= 20)
        for (i in 0 until snap.tools.length()) {
            val fn = snap.tools.getJSONObject(i).getJSONObject("function")
            val name = fn.getString("name")
            val props = fn.getJSONObject("parameters").getJSONObject("properties")
            assertTrue("Tool '$name' must have at least 1 property to avoid Gemini HTTP 400", props.length() >= 1)
        }

        // 2. Broken history healing:
        //    - Consecutive user messages from failed prior turn
        //    - Interrupted assistant(tool_calls) missing tool response
        //    - Active turn deepseek-reasoner assistant(tool_calls) requiring null content & reasoning_content
        val session = appStorage.createSession("HTTP400自愈测试")
        appStorage.insertMessage(ChatMessage(sessionId = session.id, role = "user", content = "第一次失败留下的残余提问"))
        appStorage.insertMessage(ChatMessage(sessionId = session.id, role = "user", content = "第二次重发的提问"))

        val interruptedCalls = JSONArray().put(
            JSONObject()
                .put("id", "call_orphan_1")
                .put("type", "function")
                .put("function", JSONObject().put("name", "open_app").put("arguments", "{\"app\":\"Settings\"}"))
        ).toString()
        appStorage.insertMessage(
            ChatMessage(
                sessionId = session.id,
                role = "assistant",
                content = "",
                toolCallsJson = interruptedCalls
            )
        )
        // Active turn with deepseek-reasoner mid-tool-loop
        appStorage.insertMessage(ChatMessage(sessionId = session.id, role = "user", content = "现在帮我查设备状态"))
        val activeCalls = JSONArray().put(
            JSONObject()
                .put("id", "call_active_2")
                .put("type", "function")
                .put("function", JSONObject().put("name", "get_device_status").put("arguments", "{}"))
        ).toString()
        appStorage.insertMessage(
            ChatMessage(
                sessionId = session.id,
                role = "assistant",
                content = "",
                toolCallsJson = activeCalls,
                reasoningContent = "先调用 get_device_status 获取电量。"
            )
        )
        appStorage.insertMessage(
            ChatMessage(
                sessionId = session.id,
                role = "tool",
                content = "电量 90%",
                toolCallId = "call_active_2",
                toolName = "get_device_status"
            )
        )

        val assembled = contextBuilder.buildContext(
            sessionId = session.id,
            settings = AppSettings(
                providerId = "deepseek",
                baseUrl = "https://api.deepseek.com",
                modelName = "deepseek-reasoner",
                compressEnabled = false
            ),
            mcpPromptInjection = "",
            fullSessionHistory = appStorage.getMessages(session.id)
        )

        val msgs = assembled.openAiMessages
        // Expected sequence:
        // [0] system
        // [1] merged user ("第一次失败留下的残余提问\n\n第二次重发的提问")
        // [2] assistant(tool_calls=[call_orphan_1], content=null)
        // [3] synthesized tool(tool_call_id=call_orphan_1)
        // [4] active user ("现在帮我查设备状态")
        // [5] active assistant(tool_calls=[call_active_2], content=null, reasoning_content="先调用...")
        // [6] active tool(tool_call_id=call_active_2)
        assertEquals(7, msgs.length())
        assertEquals("user", msgs.getJSONObject(1).getString("role"))
        assertTrue(msgs.getJSONObject(1).getString("content").contains("第一次失败"))
        assertTrue(msgs.getJSONObject(1).getString("content").contains("第二次重发"))

        assertEquals("tool", msgs.getJSONObject(3).getString("role"))
        assertEquals("call_orphan_1", msgs.getJSONObject(3).getString("tool_call_id"))

        val activeAssistant = msgs.getJSONObject(5)
        assertTrue("Empty tool_calls content must be JSON null", activeAssistant.isNull("content"))
        assertEquals("先调用 get_device_status 获取电量。", activeAssistant.getString("reasoning_content"))
    }

    @Test
    fun test06_msg30ToolCallPreCompressionNeverConflictsWithEvictedHistory() {
        // Exact reproduction of the user's `source ID 'msg_30' reused for another input` bug:
        // 1. Assistant emits BOTH prose + ui_read_screen tool_calls (e.g. when accessibility was off)
        // 2. Even if an older version pre-ingested raw `m.content` under `msg_<id>` AND `ContextBuilder`
        //    later evicts `msg_<id>` out of `recentKeepCount`, it MUST succeed with 0 exceptions!
        val session = appStorage.createSession("msg_30复现测试")
        appStorage.insertMessage(ChatMessage(sessionId = session.id, role = "user", content = "帮我打开应用并点击搜索"))

        val uiToolCalls = JSONArray().put(
            JSONObject()
                .put("id", "call_ui_1")
                .put("type", "function")
                .put("function", JSONObject().put("name", "ui_read_screen").put("arguments", "{}"))
        ).toString()
        val msg30 = appStorage.insertMessage(
            ChatMessage(
                sessionId = session.id,
                role = "assistant",
                content = "好的，我先读取当前屏幕控件树。",
                toolCallsJson = uiToolCalls
            )
        )
        appStorage.insertMessage(
            ChatMessage(
                sessionId = session.id,
                role = "tool",
                content = "尚未开启无障碍服务",
                toolCallId = "call_ui_1",
                toolName = "ui_read_screen"
            )
        )

        // Simulate legacy raw pre-ingestion of msg30 (`m.content` without tool suffix) already in SQLite
        memManager.ingestConversationMessages(
            sessionId = session.id,
            messages = listOf(Triple(msg30.id, "assistant", msg30.content))
        )

        // Push subsequent turns:
        // (A) Under wide token budget (12000), ALL turns are kept verbatim without any artificial recent-count cap!
        // (B) Under tight token budget (512), older msg30 slides into `evictedHistoricalMessages` cleanly with 0 conflicts!
        for (i in 1..6) {
            appStorage.insertMessage(
                ChatMessage(
                    sessionId = session.id,
                    role = "user",
                    content = "后续聊天第 $i 轮详细提问：记录当前模块运行指标、延迟数据与网络吞吐状态备查。"
                )
            )
            appStorage.insertMessage(
                ChatMessage(
                    sessionId = session.id,
                    role = "assistant",
                    content = "后续聊天第 $i 轮详细回答：各项指标均在合理区间，已归档至本轮会话记录。"
                )
            )
        }
        appStorage.insertMessage(ChatMessage(sessionId = session.id, role = "user", content = "现在再发一条消息验证大窗口全保留与小窗口平滑压缩"))

        val allSessionMsgs = appStorage.getMessages(session.id)
        val wideAssembled = contextBuilder.buildContext(
            sessionId = session.id,
            settings = AppSettings(compressEnabled = true, contextTokenBudget = 12000),
            mcpPromptInjection = "",
            fullSessionHistory = allSessionMsgs
        )
        // 1 system + all 16 messages (3 from turn 1 + 12 from turns 2..7 + 1 active user) = 17 messages kept in full!
        assertEquals("All recent messages fitting token budget must be retained without message-count truncation", 17, wideAssembled.openAiMessages.length())

        val tightAssembled = contextBuilder.buildContext(
            sessionId = session.id,
            settings = AppSettings(compressEnabled = true, contextTokenBudget = 800),
            mcpPromptInjection = "",
            fullSessionHistory = allSessionMsgs
        )
        assertTrue(tightAssembled.openAiMessages.length() in 3..15)
        assertTrue("Evicted earlier turns including msg_30 must be compressed into Zone 5", tightAssembled.historicalCompressedTokens > 0)
        assertFalse(tightAssembled.degradationNotes.contains("historical_context_storage_fallback"))
    }
}
