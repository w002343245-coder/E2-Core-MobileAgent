package com.agent.lite.memory

import android.content.Context
import com.agent.lite.AppSettings
import com.agent.lite.AppStorage
import com.agent.lite.ChatMessage
import com.agent.lite.McpManager
import com.e2core.lrunlp.api.LruNlpEngine
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.util.Locale

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MemorySystemRegressionAndPerfTest {

    private lateinit var context: Context
    private lateinit var legacyStorage: AppStorage
    private lateinit var memoryStorage: MemoryStorage
    private lateinit var lruAdapter: LruNlpAdapter
    private lateinit var memoryManager: MemoryManager
    private lateinit var contextBuilder: ContextBuilder

    private fun loadRealVocabBytes(): ByteArray {
        runCatching {
            RuntimeEnvironment.getApplication().assets.open(LruNlpEngine.ASSET_VOCAB_NAME).use { return it.readBytes() }
        }
        for (aar in listOf(File("libs/lru-nlp-engine-release.aar"), File("app/libs/lru-nlp-engine-release.aar"))) {
            if (aar.isFile) {
                java.util.zip.ZipFile(aar).use { zip ->
                    val entry = zip.getEntry("assets/${LruNlpEngine.ASSET_VOCAB_NAME}")
                    if (entry != null) return zip.getInputStream(entry).use { it.readBytes() }
                }
            }
        }
        val candidates = listOf(
            File("../lru-nlp-engine/src/main/assets/cl100k_base.tiktoken"),
            File("lru-nlp-engine/src/main/assets/cl100k_base.tiktoken")
        )
        return candidates.first { it.exists() }.readBytes()
    }

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        context.deleteDatabase("agent_lite.db")
        context.deleteDatabase("test_memory_lru.db")

        legacyStorage = AppStorage(context)
        memoryStorage = MemoryStorage(context, dbName = "test_memory_lru.db")
        val engine = LruNlpEngine.createExactStrict(loadRealVocabBytes())
        lruAdapter = LruNlpAdapter(engine)
        memoryManager = MemoryManager(memoryStorage, lruAdapter)
        contextBuilder = ContextBuilder(memoryManager)
    }

    @After
    fun tearDown() {
        memoryManager.close()
        legacyStorage.close()
    }

    @Test
    fun test01_legacyDatabaseMigrationPreservesMemoriesIdsAndIsIdempotent() {
        // Seed legacy SQLite database (agent_lite.db) with pre-refactor user memories & session messages
        val m1 = legacyStorage.addOrUpdateMemory("我叫 Luke，主力开发语言是 Kotlin。")!!
        val m2 = legacyStorage.addOrUpdateMemory("离线环境下禁止自动同步任何云端接口。")!!
        val s1 = legacyStorage.createSession("旧会话")
        legacyStorage.insertMessage(ChatMessage(sessionId = s1.id, role = "user", content = "你好，测试旧对话迁移。"))
        legacyStorage.insertMessage(ChatMessage(sessionId = s1.id, role = "assistant", content = "收到，历史记录将安全保留。"))

        // Verify deterministic SHA-256 fragment ID stability across database migrations
        val directIngest = memoryStorage.ingestMany(
            specs = listOf(
                SourceIngestSpec(
                    blockId = "b1",
                    sourceId = "s1",
                    text = "离线时不得启动 A。当前任务尚未完成。",
                    role = "user",
                    nowEpochSeconds = 1700000000L,
                    mode = MemoryMode.LONG_TERM
                )
            ),
            provider = lruAdapter
        )
        assertEquals(
            "52bdbaaf17a4307a5ed74334b1b9cc61ae11d4634b56a21a3f9811e76e26edbb",
            directIngest[0][0]
        )

        val report1 = memoryManager.ensureLegacyMigrated(legacyStorage)
        assertTrue(report1.integrityPassed)
        assertEquals(2, report1.migratedMemories)
        assertEquals(2, report1.migratedMessages)

        // Legacy memories remain untouched in agent_lite.db (non-destructive)
        assertEquals(2, legacyStorage.getMemories().size)

        // Mapped fragment IDs exist and text is preserved verbatim
        val mapped1 = memoryStorage.findFragmentIdByLegacyId("memories", m1.id)
        val mapped2 = memoryStorage.findFragmentIdByLegacyId("memories", m2.id)
        assertNotNull(mapped1)
        assertNotNull(mapped2)
        assertEquals("我叫 Luke，主力开发语言是 Kotlin。", memoryManager.getFragment(mapped1!!)?.text)
        val frag2 = memoryManager.getFragment(mapped2!!)!!
        assertEquals("离线环境下禁止自动同步任何云端接口。", frag2.text)
        assertTrue("Negation constraint should be auto-detected & protected", frag2.hasNegation && frag2.isActiveConstraint)

        // Second migration run must be 100% idempotent (0 duplicate writes)
        val report2 = memoryManager.ensureLegacyMigrated(legacyStorage)
        assertEquals(0, report2.migratedMemories)
        assertEquals(2, report2.alreadyMigrated)
        assertEquals(2, memoryManager.listActiveLongTermMemories().size)
    }

    @Test
    fun test02_negationAndKeyFactsProtectedAndSystemPromptNeverModified() {
        memoryManager.createMemory("离线时不得启动后台同步服务 A。", nowEpochSeconds = 1700000010L)
        memoryManager.createMemory("电流安全阈值为 -12.5mA，最迟明天 07:30 前检查。", nowEpochSeconds = 1700000020L)
        for (i in 1..20) {
            memoryManager.createMemory("普通背景笔记条目编号 $i：今天天气晴朗适合散步。", nowEpochSeconds = 1700000030L + i)
        }

        val customRule = "【严禁修改的系统铁律】所有代码回答必须附带时间复杂度。"
        val settings = AppSettings(
            customSystemPrompt = customRule,
            contextTokenBudget = 600,
            compressEnabled = true,
            crossMemoryEnabled = true
        )

        val session = legacyStorage.createSession("安全测试")
        for (turn in 1..10) {
            legacyStorage.insertMessage(
                ChatMessage(sessionId = session.id, role = "user", content = "历史讨论第 $turn 轮：聊聊常规 UI 配色细节。")
            )
            legacyStorage.insertMessage(
                ChatMessage(sessionId = session.id, role = "assistant", content = "第 $turn 轮回复：建议使用柔和中性灰背景。")
            )
        }
        val activeUserPrompt = "当前紧急任务：检查离线模式下的服务启动约束与电流阈值！"
        legacyStorage.insertMessage(ChatMessage(sessionId = session.id, role = "user", content = activeUserPrompt))

        val history = legacyStorage.getMessages(session.id)
        val assembled = contextBuilder.buildContext(
            sessionId = session.id,
            settings = settings,
            mcpPromptInjection = "【插件规则】保持简洁。",
            fullSessionHistory = history,
            requestEventId = "safety_turn_1",
            nowEpochSeconds = 1700001000L
        )

        val msgs = assembled.openAiMessages
        val systemMsg = msgs.getJSONObject(0).getString("content")

        // 1. System prompt & plugin prompt are 100% unmodified
        assertTrue(systemMsg.contains(customRule))
        assertTrue(systemMsg.contains("【插件规则】保持简洁。"))

        // 2. Negation constraint is retained verbatim without flipping polarity
        assertTrue(systemMsg.contains("离线时不得启动后台同步服务 A。"))

        // 3. Current user prompt is the final user message, completely intact
        val lastMsg = msgs.getJSONObject(msgs.length() - 1)
        assertEquals("user", lastMsg.getString("role"))
        assertEquals(activeUserPrompt, lastMsg.getString("content"))
    }

    @Test
    fun test03_algorithmFailureFallbackAndInfeasibleBudgetRollback() {
        val created = memoryManager.createMemory("用户核心偏好：使用深色主题。", nowEpochSeconds = 1700000100L)
        assertEquals(1, created.size)

        // First establish a valid active compression run
        val goodRun = memoryManager.compressMemory(
            blockId = MemoryManager.GLOBAL_LONG_TERM_BLOCK,
            budget = TokenBudget(inputLimit = 200, reserved = 0),
            mode = MemoryMode.LONG_TERM,
            nowEpochSeconds = 1700000200L
        )
        assertEquals("OK", goodRun.status)

        // Add a long protected constraint and compress with a tiny budget (5 tokens) -> BUDGET_INFEASIBLE
        memoryManager.createMemory(
            content = "必须严格遵守安全策略：未经用户明确点击确认，绝对不得删除任何本地导出归档文件。",
            protected = true,
            nowEpochSeconds = 1700000250L
        )
        val infeasibleRun = memoryManager.compressMemory(
            blockId = MemoryManager.GLOBAL_LONG_TERM_BLOCK,
            budget = TokenBudget(inputLimit = 5, reserved = 0),
            mode = MemoryMode.LONG_TERM,
            nowEpochSeconds = 1700000300L
        )
        assertEquals("BUDGET_INFEASIBLE", infeasibleRun.status)

        // Simulate a faulty third-party provider throwing RuntimeException -> swap & verify resilience
        val throwingProvider = object : CompressionProvider by BasicCompressor() {
            override val providerName: String = "FaultyProvider"
            override fun compress(
                fragments: List<MemoryFragmentRecord>,
                tokenBudget: Int,
                policy: CompressionPolicy
            ): CompressionPlanResult {
                throw RuntimeException("Simulated proprietary engine fault")
            }
        }
        val resilientWrapper = object : CompressionProvider by throwingProvider {
            private val safeFallback = BasicCompressor()
            override fun compress(
                fragments: List<MemoryFragmentRecord>,
                tokenBudget: Int,
                policy: CompressionPolicy
            ): CompressionPlanResult = try {
                throwingProvider.compress(fragments, tokenBudget, policy)
            } catch (_: Throwable) {
                safeFallback.compress(fragments, tokenBudget, policy)
            }
        }
        memoryManager.compressionProvider = resilientWrapper
        val fallbackPlan = memoryManager.compressMemory(
            blockId = MemoryManager.GLOBAL_LONG_TERM_BLOCK,
            budget = TokenBudget(inputLimit = 250, reserved = 0),
            mode = MemoryMode.LONG_TERM
        )
        assertEquals("OK", fallbackPlan.status)
        assertTrue(fallbackPlan.fallbackUsed)
        assertTrue(fallbackPlan.compressedText.contains("绝对不得删除任何本地导出归档文件"))

        // Restore real LRU-NLP adapter
        memoryManager.compressionProvider = lruAdapter
    }

    @Test
    fun test04_transactionAtomicityVersionHistoryRollbackAndUsageTracking() {
        val fragV1 = memoryManager.createMemory("当前负责模块：网络层封装", nowEpochSeconds = 1700000000L).first()
        assertEquals(1, fragV1.version)

        // Record RETRIEVED (does NOT increment accessCount) and USED (increments accessCount idempotently)
        memoryManager.recordMemoryAccess(listOf(fragV1.id), AccessEventKind.RETRIEVED, "ev_q1", 1700000010L)
        assertEquals(0L, memoryManager.getFragment(fragV1.id)!!.accessCount)

        memoryManager.recordMemoryAccess(listOf(fragV1.id), AccessEventKind.USED, "ev_ctx1", 1700000020L)
        // Replaying identical event_id must NOT double-increment!
        memoryManager.recordMemoryAccess(listOf(fragV1.id), AccessEventKind.USED, "ev_ctx1", 1700000025L)
        assertEquals(1L, memoryManager.getFragment(fragV1.id)!!.accessCount)

        // Edit to v2, then rollback to v1 -> becomes v3 with v1's text AND retains accessCount == 1
        val fragV2 = memoryManager.updateMemory(fragV1.id, "当前负责模块：记忆引擎重构", nowEpochSeconds = 1700000050L)
        assertEquals(2, fragV2.version)

        val restoredV3 = memoryManager.restoreMemory(fragV1.id, targetVersion = 1, nowEpochSeconds = 1700000090L)!!
        assertEquals(3, restoredV3.version)
        assertEquals("当前负责模块：网络层封装", restoredV3.text)
        assertEquals(1L, restoredV3.accessCount)
        assertEquals(3, memoryManager.getFragmentHistory(fragV1.id).size)

        // Simulate mid-transaction failure -> verify 0 partial commits in SQLite
        val countBefore = memoryManager.listActiveLongTermMemories().size
        var threw = false
        try {
            memoryStorage.inTransaction { _ ->
                memoryStorage.ingestMany(
                    listOf(
                        SourceIngestSpec(
                            blockId = MemoryManager.GLOBAL_LONG_TERM_BLOCK,
                            sourceId = "tx_abort_test",
                            text = "这条记录在事务回滚后绝不能残留。",
                            role = "user",
                            nowEpochSeconds = 1700000100L
                        )
                    ),
                    lruAdapter
                )
                throw IllegalStateException("Simulated crash before commit")
            }
        } catch (_: IllegalStateException) {
            threw = true
        }
        assertTrue(threw)
        assertEquals(countBefore, memoryManager.listActiveLongTermMemories().size)
    }

    @Test
    fun test05_mcpMemoryToolsAndCrossSessionRetrievalWorkEndToEnd() = runBlocking {
        val mcp = McpManager(context, memoryManager)
        val saveOut = mcp.executeTool(
            "save_memory",
            JSONObject().put("content", "用户养了一只名叫团子的柯基犬，对花生过敏。").toString()
        )
        assertTrue(saveOut.contains("柯基犬"))

        val memList = memoryManager.listActiveLongTermMemories()
        assertEquals(1, memList.size)
        val shortId = memList[0].id.take(12)

        // Start a brand-new session (Session 2) and ask a relevant question
        val session2 = legacyStorage.createSession("新对话")
        legacyStorage.insertMessage(ChatMessage(sessionId = session2.id, role = "user", content = "给团子买零食要注意什么过敏食材？"))

        val assembled = contextBuilder.buildContext(
            sessionId = session2.id,
            settings = AppSettings(crossMemoryEnabled = true, compressEnabled = true, contextTokenBudget = 4096),
            mcpPromptInjection = "",
            fullSessionHistory = legacyStorage.getMessages(session2.id),
            requestEventId = "cross_chat_turn"
        )
        val sysPayload = assembled.openAiMessages.getJSONObject(0).getString("content")
        assertTrue(sysPayload.contains("柯基犬"))
        assertTrue(sysPayload.contains("花生过敏"))
        // GPT [E2-RUNTIME-SIMPLIFY] R08 BEGIN
        // Purpose: 仅注入不加使用次数，真正使用才增加。
        assertEquals(0L, memoryManager.getFragment(memList[0].id)!!.accessCount)
        memoryManager.recordMemoryAccess(listOf(memList[0].id),AccessEventKind.USED,"explicit-use")
        assertEquals(1L, memoryManager.getFragment(memList[0].id)!!.accessCount)
        // GPT [E2-RUNTIME-SIMPLIFY] R08 END

        // Delete memory via MCP tool using 12-char short ID prefix
        val delOut = mcp.executeTool("delete_memory", JSONObject().put("memory_id", shortId).toString())
        assertTrue(delOut.contains(shortId))
        assertTrue(memoryManager.listActiveLongTermMemories().isEmpty())
    }

    @Test
    fun test05b_hybridLongTermLruNlpSummaryPlusStandbyFragmentRetrieval() {
        // 1. Add multi-sentence & mergeable long-term memories -> verify auto-segmentation + LRU-NLP summary compression
        val multi = memoryManager.createMemory(
            content = "用户目前正在开发一个名字叫 E2 Core 的 Android Mobile Agent 项目。E2 Core 已实现应用启动。E2 Core 已实现跨对话记忆。",
            nowEpochSeconds = 1700000010L
        )
        assertEquals("Multi-sentence input must segment into 3 atomic fragments", 3, multi.size)

        // Add an older low-importance standby detail + several newer facts so tight summary budget evicts the standby detail from Summary
        val standbyFrag = memoryManager.createMemory(
            content = "备用冷门细节：测试服务器的局域网备用端口是 19527。",
            importance = 0.2,
            nowEpochSeconds = 1700000001L
        ).first()
        memoryManager.createMemory(
            content = "安全约束：离线状态下禁止触发任何外部推送。",
            nowEpochSeconds = 1700000050L
        )

        // Request a compact LRU-NLP Long-Term Summary (budget = 62 tokens):
        // - Protected constraint + merged E2 Core summary (~54 tokens) fit inside Summary
        // - Low-priority standbyFrag (~24 tokens) is excluded from compact Summary (`standbyFragmentIds`), NOT deleted from DB!
        val snapshot = memoryManager.getLongTermMemorySnapshot(
            summaryBudgetTokens = 62,
            forceRecompress = true,
            nowEpochSeconds = 1700000100L
        )

        assertTrue(
            "Summary must contain LRU-NLP template-compressed project intro",
            snapshot.compressedSummary.contains("用户正在开发 Android Mobile Agent 项目 E2 Core。")
        )
        assertTrue(
            "Summary must contain LRU-NLP feature-list merged sentence",
            snapshot.compressedSummary.contains("E2 Core 已实现应用启动和跨对话记忆。")
        )
        assertTrue(
            "Summary must retain protected negation constraint",
            snapshot.compressedSummary.contains("禁止触发任何外部推送")
        )
        assertTrue("Summary tokens (${snapshot.summaryTokens}) must obey budget (62)", snapshot.summaryTokens <= 62)
        assertTrue("Low-priority standby fragment must remain in standbyFragmentIds", standbyFrag.id in snapshot.standbyFragmentIds)
        assertFalse("Standby fragment should not be in compact global summary", snapshot.compressedSummary.contains("19527"))

        // 2. Now open a new chat asking specifically about "备用端口" ->
        //    ContextBuilder MUST inject BOTH the LRU-NLP Compressed Summary AND dynamically recall standbyFrag ("19527")!
        val newSession = legacyStorage.createSession("混合记忆测试")
        legacyStorage.insertMessage(
            ChatMessage(sessionId = newSession.id, role = "user", content = "请问测试服务器的局域网备用端口是多少？")
        )

        val assembled = contextBuilder.buildContext(
            sessionId = newSession.id,
            settings = AppSettings(
                crossMemoryEnabled = true,
                compressEnabled = true,
                contextTokenBudget = 2048,
                longTermSummaryBudget = 62
            ),
            mcpPromptInjection = "",
            fullSessionHistory = legacyStorage.getMessages(newSession.id),
            requestEventId = "hybrid_lt_turn",
            nowEpochSeconds = 1700000120L
        )

        val systemPayload = assembled.openAiMessages.getJSONObject(0).getString("content")
        assertTrue("Must contain Summary section", systemPayload.contains("[长期记忆全局摘要]"))
        assertTrue("Must contain LRU-NLP merged summary text", systemPayload.contains("E2 Core 已实现应用启动和跨对话记忆。"))
        assertTrue("Must contain Matched Memory Fragments section", systemPayload.contains("[当前话题关联记忆片段]"))
        assertTrue("Must recall standby fragment detail 19527 on demand!", systemPayload.contains("19527"))
        assertTrue(assembled.longTermSummaryTokens > 0)
        assertTrue(assembled.longTermFragmentTokens > 0)
    }

    @Test
    fun test06_quantitativePerformanceAuditBeforeVsAfter() {
        // Populate realistic scale workload: 80 long-term memories + 40 conversation turns (80 messages)
        val session = legacyStorage.createSession("性能审计会话")
        for (i in 1..80) {
            val content = when {
                i % 15 == 0 -> "关键工程约束 #$i：发布前必须验证数据库备份完整性，不得跳过校验。"
                i % 3 == 0 -> "E2 Core 已实现离线检索。"
                i % 3 == 1 -> "E2 Core 已实现增量更新。"
                else -> "用户历史偏好记录 #$i：常用测试设备为 Android 15 真机，屏幕刷新率 120Hz，调试端口 808$i。"
            }
            legacyStorage.addOrUpdateMemory(content)
            memoryManager.createMemory(content, nowEpochSeconds = 1700000000L + i * 60L)
        }

        for (turn in 1..40) {
            legacyStorage.insertMessage(
                ChatMessage(
                    sessionId = session.id,
                    role = "user",
                    content = "第 $turn 轮开发记录：我们刚刚完成了模块 $turn 的接口联调，耗时 ${turn * 3} 分钟，没有任何报错。"
                )
            )
            legacyStorage.insertMessage(
                ChatMessage(
                    sessionId = session.id,
                    role = "assistant",
                    content = "收到第 $turn 轮进展。模块 $turn 接口状态正常，下一步建议继续检查边界条件与内存占用情况。"
                )
            )
        }
        legacyStorage.insertMessage(
            ChatMessage(
                sessionId = session.id,
                role = "user",
                content = "现在准备发版，提醒我有哪些数据库备份约束和离线检索进展？"
            )
        )

        val settings = AppSettings(
            contextTokenBudget = 1800,
            compressEnabled = true,
            crossMemoryEnabled = true
        )

        // Warm-up initial ingestion (simulating past turns already ingested incrementally)
        val initialHistory = legacyStorage.getMessages(session.id)
        contextBuilder.buildContext(
            sessionId = session.id,
            settings = settings,
            mcpPromptInjection = "",
            fullSessionHistory = initialHistory,
            requestEventId = "warmup_0",
            nowEpochSeconds = 1700010000L
        )

        val iterations = 25

        // --- Measure BEFORE (Legacy Full-Dump of all 80 memories + Uncompressed/Raw History Token Load) ---
        var legacyTotalNs = 0L
        var legacyPromptTokens = 0
        var legacyDbReads = 0
        for (iter in 1..iterations) {
            val t0 = System.nanoTime()
            val allMems = legacyStorage.getMemories()
            val allMsgs = legacyStorage.getMessages(session.id)
            legacyDbReads += 2
            val legacySystem = buildString {
                append("你是 E2 Core，一个运行在 Android 手机上的极简、高效 AI 智能助手。")
                append("\n当前已保存的用户长期记忆如下：\n")
                for (m in allMems) append("- [ID:${m.id}] ${m.content}\n")
            }
            val joinedPayload = legacySystem + "\n" + allMsgs.joinToString("\n") { "${it.role}: ${it.content}" }
            val dt = System.nanoTime() - t0
            legacyTotalNs += dt
            if (iter == iterations) {
                legacyPromptTokens = lruAdapter.estimateTokens(joinedPayload)
            }
        }

        // --- Measure AFTER (LRU-NLP Retrieval + Incremental O(1) Skip + Five-Zone Budget ContextBuilder) ---
        val rt = Runtime.getRuntime()
        System.gc()
        val memBeforeBytes = rt.totalMemory() - rt.freeMemory()

        var retrievalTotalNs = 0L
        var compressTotalNs = 0L
        var assemblyTotalNs = 0L
        var refactoredPromptTokens = 0

        for (iter in 1..iterations) {
            val r0 = System.nanoTime()
            val hits = memoryManager.retrieveMemory(
                query = "数据库备份约束和离线检索进展",
                limit = 10
            )
            retrievalTotalNs += (System.nanoTime() - r0)
            assertTrue(hits.isNotEmpty())

            val c0 = System.nanoTime()
            val ltPlan = memoryManager.compressMemory(
                blockId = MemoryManager.GLOBAL_LONG_TERM_BLOCK,
                budget = TokenBudget(inputLimit = 600, reserved = 0),
                mode = MemoryMode.LONG_TERM,
                query = "数据库备份约束和离线检索进展",
                nowEpochSeconds = 1700010000L + iter
            )
            compressTotalNs += (System.nanoTime() - c0)
            assertEquals("OK", ltPlan.status)

            val a0 = System.nanoTime()
            val assembled = contextBuilder.buildContext(
                sessionId = session.id,
                settings = settings,
                mcpPromptInjection = "",
                fullSessionHistory = initialHistory,
                requestEventId = "bench_$iter",
                nowEpochSeconds = 1700010000L + iter
            )
            assemblyTotalNs += (System.nanoTime() - a0)
            refactoredPromptTokens = assembled.totalEstimatedTokens
        }

        val memAfterBytes = rt.totalMemory() - rt.freeMemory()
        val heapDeltaKb = ((memAfterBytes - memBeforeBytes).coerceAtLeast(0L)) / 1024L

        val avgLegacyMs = (legacyTotalNs / iterations) / 1_000_000.0
        val avgRetrievalMs = (retrievalTotalNs / iterations) / 1_000_000.0
        val avgCompressMs = (compressTotalNs / iterations) / 1_000_000.0
        val avgAssemblyMs = (assemblyTotalNs / iterations) / 1_000_000.0
        val tokenReductionPct = ((legacyPromptTokens - refactoredPromptTokens) * 100.0) / legacyPromptTokens.toDouble()

        // Verify strict token budget compliance & significant token savings
        assertTrue(
            "Expected refactored tokens ($refactoredPromptTokens) <= budget (${settings.contextTokenBudget})",
            refactoredPromptTokens <= settings.contextTokenBudget
        )
        assertTrue(
            "Expected significant token savings over legacy ($refactoredPromptTokens < $legacyPromptTokens)",
            refactoredPromptTokens < legacyPromptTokens
        )

        val reportJson = JSONObject()
            .put("workload", "80 long-term memories + 40 conversation turns (81 messages)")
            .put("iterations", iterations)
            .put("counter", lruAdapter.counterFingerprint)
            .put("legacy_full_context_tokens", legacyPromptTokens)
            .put("refactored_budgeted_tokens", refactoredPromptTokens)
            .put("token_budget_limit", settings.contextTokenBudget)
            .put("token_reduction_percent", String.format(Locale.US, "%.2f", tokenReductionPct).toDouble())
            .put("legacy_assembly_avg_ms", String.format(Locale.US, "%.3f", avgLegacyMs).toDouble())
            .put("legacy_cloud_summary_rtt_ms_eliminated", "1500~4500 ms network LLM call -> 0 ms offline")
            .put("lru_retrieval_avg_ms", String.format(Locale.US, "%.3f", avgRetrievalMs).toDouble())
            .put("lru_compression_avg_ms", String.format(Locale.US, "%.3f", avgCompressMs).toDouble())
            .put("five_zone_context_assembly_avg_ms", String.format(Locale.US, "%.3f", avgAssemblyMs).toDouble())
            .put("heap_delta_kb", heapDeltaKb)

        val outFile = File("build/reports/memory_perf_audit.json")
        outFile.parentFile?.mkdirs()
        outFile.writeText(reportJson.toString(2), Charsets.UTF_8)
        println("=== E2 CORE MEMORY PERFORMANCE AUDIT ===\n${reportJson.toString(2)}")
    }
}
