// GPT-6.3 ASTRA [E2-V2-TEST]
// Module: TEST
// Purpose: Legacy v7 migration, task-scoped dispatch and durable report
// Change: Added
package com.agent.lite

import android.content.Context
import com.agent.lite.memory.*
import com.e2core.web.extract
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.json.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.*
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[34])
class V2IntegrationTest {
    private val c:Context=RuntimeEnvironment.getApplication()
    @Test fun legacyUpgrade() {
        val name="migration-test.db"
        val old=AppStorage(c,name)
        val s=old.createSession("old chat")
        old.insertMessage(ChatMessage(sessionId=s.id,role="user",content="history"))
        old.addOrUpdateMemory("kept memory")
        val bot=old.createE2BotTaskAtomic("previous research")
        old.saveSettings(AppSettings(modelName="legacy-model"))
        val db=old.writableDatabase
        db.execSQL("UPDATE e2bot_tasks SET input_tokens=123, output_tokens=45,counted_requests=1 WHERE id="+bot.id)
        db.execSQL("DROP TABLE v2_records")
        db.version=7
        old.close()
        AppStorage(c,name).use {
            check(it.readableDatabase.version==8)
            check(it.getMessages(s.id).single().content=="history")
            check(it.getMemories().any { m -> m.content=="kept memory" })
            check(it.loadSettings().modelName=="legacy-model")
            check(it.getE2BotTask(bot.id)!!.tokenUsage.total==168L)
            it.readableDatabase.rawQuery("SELECT count(*) FROM v2_records",null).use { cur ->
                check(cur.moveToFirst() && cur.getInt(0)==0)
            }
        }
    }
    @Test fun scopedToolsAndReports() = runBlocking {
        val manager=McpManager(c,MemoryManager(MemoryStorage(c,dbName="new.db"),BasicCompressor()))
        val snapshot=McpSnapshot(JSONArray(V2Tools.schemas()),"",emptyList(),V2Tools.tools.keys)
        val id=AppStorage.getShared(c).createE2BotTaskAtomic("生成文件").id
        val runtime=AgentExecutionCoordinator(c,manager,snapshot,"生成文件",taskId=id)
        check("file_write" in runtime.tools().toString())
        check(!runtime.verified)
        val result=runtime.execute(ToolCallItem("x","file_write","""{"path":"output/check.md","content":"private message"}"""),true)
        check(result == "output/check.md") { result }
        check(runtime.finalText("done")=="done")
        runtime.persistReport()
        val records=V2Store(c)
        check(records.get("report",id,"final")=="VERIFIED")
        check("private message" !in records.list("evidence",id).toString())
        val next=AgentExecutionCoordinator(c,manager,snapshot,"生成文件",taskId=id+1)
        check(next.finalText("done") == "done" && !next.verified)
        val error=next.execute(ToolCallItem("y","file_read","""{"path":"output/check.md"}"""),true)
        check(error.startsWith("Error:"))
        check(next.finalText("done") == error && !next.verified)
        check(!V2Tools.available("file_read",0,false))
        check(!V2Tools.available("enable_event_rule",0,true))
    }

    @Test fun schemaBeforeCommit() = runBlocking {
        val j=JSONObject("""{"path":"output/data.json","schema":{"type":"object","required":["items"],"properties":{"items":{"type":"array","minItems":1,"items":{"type":"integer"}}}}}""")
        val id=AppStorage.getShared(c).createE2BotTaskAtomic("JSON").id
        for (bad in listOf("{}","""{"items":[]}""","""{"items":["two"]}""")) {
            check(WorkspaceV2.run(c,id,"file_write",j.put("content",bad)).startsWith("Error:"))
            check(WorkspaceV2.run(c,id,"file_exists",j)=="false")
        }
        check(WorkspaceV2.run(c,id,"file_write",j.put("content","""{"items":[2]}"""))=="output/data.json")
    }

    @Test fun diskResearchAndSkillReuse() = runBlocking {
        val store=V2Store(c)
        suspend fun research(id:Long,args:JSONObject):String {
            val files=com.e2core.workspace.Workspace(c.filesDir,id.toString())
            val output=MultiV2.research(id,args,{store.get("subtasks",id,it)},
                { key,value -> store.put("subtasks",id,key,value) },
                { if(it in files.list()) files.existing(it).readText() else null },
                { path,value -> files.write(path){it.write(value.encodeToByteArray())} }) { query ->
                val entity=query.substringBefore(" ")
                val item=JSONObject().put("url","https://example.org/"+entity).put("title",entity)
                    .put("snippet","public notice").put("fetchedAt",1234)
                JSONObject().put("results",JSONArray().put(item).put(item)).toString()
            }
            val result=JSONObject(output)
            val docs=result.getJSONArray("files")
            check(files.list().size==6)
            check(files.existing(docs.getString(1)).readLines().filter(String::isNotEmpty).size==5)
            val ledger=RunLedger(c,id,"one","查询四家公司最新公告，生成报告")
            val status=com.e2core.contracts.model.Status.VERIFIED
            ledger.record(ToolCallItem("unique","parallel_research",args.toString()),output,status,20)
            ledger.evaluate("done")
            check(ledger.report=="VERIFIED")
            check(!ledger.permits("save_memory") && !ledger.permits("ui_tap"))
            ledger.finish()
            return files.existing(docs.getString(0)).readText()
        }
        val db=AppStorage.getShared(c)
        val first=db.createE2BotTaskAtomic("private goal").id
        val report=research(first,JSONObject("""{"companies":["OldA","OldB","OldC","OldD"],"topic":"notice"}"""))
        check("https://example.org/OldA" in report)
        val template=SkillsV2.preview(c,first)
        check("OldA" !in template && "private goal" !in template)
        SkillsV2.save(c,mapOf("SKILL.md" to template.encodeToByteArray()))
        SkillsV2.toggle(c,"company-research")
        val second=db.createE2BotTaskAtomic("fresh").id
        val args=JSONObject("""{"skill":"company-research","params":{"companies":"NewA,NewB,NewC,NewD","topic":"notice"}}""")
        val bound=SkillsV2.run(c,second,"execute_skill",args)
        val fresh=research(second,requireNotNull(SkillsV2.researchArgs(bound,args)))
        check("NewB" in fresh && "OldA" !in fresh && "private goal" !in fresh)
        check(SkillsV2.history(c,"company-research").getString(second.toString())=="VERIFIED")
    }

    @Test fun retriesPreserveCommittedEffects() = runBlocking {
        val db=AppStorage.getShared(c)
        val task=db.createE2BotTaskAtomic("test")
        val ledger=RunLedger(c,task.id,"faults","test")
        val write=ToolCallItem("write","file_append","{}")
        var actions=0
        val uncertain=ledger.dispatch(write,true){ actions++; "Error: Timeout" }
        check(actions==1 && uncertain.startsWith("Error:"))
        db.commitE2BotToolResultAtomic(task.id,task.sessionId,write,uncertain,"check")
        check(db.hasCommittedTool(task.sessionId,write.id))
        val responses=listOf("Error: HTTP 429 Retry-After: 0","Error: Network timeout","ok")
        var attempt=0
        check(ledger.dispatch(ToolCallItem("read","web_search","{}"),false){responses[attempt++]}=="ok")
        check(V2Store(c).list("recovery",task.id).size==2 && actions==1)
    }

    @Test fun criticalBugFixesRegression() = runBlocking {
        // 1. Taint gate permits reading multiple workspace files & requesting export while still blocking memory/UI
        val db = AppStorage.getShared(c)
        val task = db.createE2BotTaskAtomic("汇总两份文件")
        WorkspaceV2.run(c, task.id, "file_write", JSONObject().put("path", "output/f1.txt").put("content", "alpha"))
        WorkspaceV2.run(c, task.id, "file_write", JSONObject().put("path", "output/f2.txt").put("content", "beta"))
        val memMgr = MemoryManager(MemoryStorage(c, dbName = "reg_mem.db"), BasicCompressor())
        val mcp = McpManager(c, memMgr, db)
        val snap = mcp.prepareSnapshot(AppSettings(), emptyList())
        val runtime = AgentExecutionCoordinator(c, mcp, snap, "汇总两份文件", taskId = task.id)
        val r1 = runtime.execute(ToolCallItem("r1", "file_read", """{"path":"output/f1.txt"}"""), true)
        val r2 = runtime.execute(ToolCallItem("r2", "file_read", """{"path":"output/f2.txt"}"""), true)
        check("alpha" in r1 && "[核验" !in r1) { r1 }
        check("beta" in r2 && "[核验" !in r2) { r2 }

        // 2. Built-in side-effect tool (save_memory) verifies cleanly without triggering false runtime.pause
        val memRuntime = AgentExecutionCoordinator(c, mcp, snap, "记住我喜欢极简风格")
        val memOut = memRuntime.execute(ToolCallItem("m1", "save_memory", """{"content":"用户喜欢极简风格"}"""))
        check(memRuntime.finalText("saved")=="saved" && memRuntime.verified && memRuntime.pause == null) { memOut }

        // 3. E2Bot finishes sensitive-word prose task cleanly as COMPLETED (no infinite INTERRUPTED loop)
        //    and emits cumulative streaming slices without quadratic duplication
        val slices = mutableListOf<String>()
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO)
        try {
            db.saveSettings(AppSettings(apiKey = "sk-test", modelName = "deepseek-chat"))
            val gateway = object : E2BotLlmGateway {
                override suspend fun streamChat(
                    settings: AppSettings,
                    messages: JSONArray,
                    tools: JSONArray,
                    onDeltaContent: (String) -> Unit
                ): StreamResult {
                    onDeltaContent("你好")
                    kotlinx.coroutines.delay(25)
                    onDeltaContent("你好世界")
                    kotlinx.coroutines.delay(25)
                    return StreamResult("你好世界", emptyList(), "")
                }
                override fun isKeyOptional(settings: AppSettings) = false
                override fun cancelActiveCall() {}
            }
            val bot = E2BotEngine(c, db, memMgr, llmGateway = gateway, mcpManager = mcp, scope = scope)
            val collector = scope.launch {
                bot.streamingFlow.collect { if (it.taskId > 0 && it.content.isNotEmpty()) slices.add(it.content) }
            }
            val t = bot.submitTask("帮我写一封发送给客户的周报邮件")
            bot.awaitIdle()
            collector.cancel()
            val done = db.getE2BotTask(t.id)!!
            check(done.status == E2BotTaskStatus.COMPLETED) { "Expected COMPLETED, got ${done.status}" }
            check(slices.none { it.contains("你好你好") }) { "Quadratic streaming duplication: $slices" }
        } finally {
            scope.cancel()
            memMgr.close()
        }

        // 4. DNS Fake-IP & public NAT64 allowed; private literal/NAT64 blocked; 80 non-matching battery ticks never blind rule
        check(!com.e2core.web.publicAddress(java.net.InetAddress.getByName("198.18.0.10"), allowDnsFakeIp = false))
        check(com.e2core.web.publicAddress(java.net.InetAddress.getByName("198.18.0.10"), allowDnsFakeIp = true))
        check(com.e2core.web.publicAddress(java.net.InetAddress.getByName("64:ff9b::93.184.216.34")))
        check(!com.e2core.web.publicAddress(java.net.InetAddress.getByName("64:ff9b::127.0.0.1")))
        val batRule = JSONObject("""{"type":"BATTERY","enabled":true,"condition":{"field":"battery","op":"LESS_THAN","value":"20"}}""")
        repeat(80) { i ->
            check(!com.e2core.events.EventMatcher.accept(batRule, mapOf("type" to "BATTERY", "battery" to "85"), "tick:$i", 1_000_000L + i * 1000L))
        }
        check(com.e2core.events.EventMatcher.accept(batRule, mapOf("type" to "BATTERY", "battery" to "15"), "tick:low", 1_100_000L))
    }

    @Test fun deepLibraryAndProtocolFixesRegression() = runBlocking {
        val db = AppStorage.getShared(c)
        val memMgr = MemoryManager(MemoryStorage(c, dbName = "deep_reg_mem.db"), BasicCompressor())
        try {
            // 1. ContextBuilder never bricks session when uncompressed long history or oversized prompt hits an 8K window
            val s = db.createSession("8k-window-test")
            repeat(6) { i ->
                db.insertMessage(ChatMessage(sessionId = s.id, role = "user", content = "长文本提问 #$i " + "内容".repeat(400)))
                db.insertMessage(ChatMessage(sessionId = s.id, role = "assistant", content = "长文本回复 #$i " + "结论".repeat(400)))
            }
            db.insertMessage(ChatMessage(sessionId = s.id, role = "user", content = "超长单条粘贴文本 " + "日志".repeat(4000)))
            val tightSettings = AppSettings(modelWindowTokens = 8192, maxTokens = 4096, compressEnabled = false)
            val built = ContextBuilder(memMgr).buildContext(s.id, tightSettings, "", db.getMessages(s.id))
            check(built.openAiMessages.length() >= 2 && built.totalEstimatedTokens <= tightSettings.availableInputTokens())

            // 2. RuntimePlan recovers cleanly after Status.UNKNOWN (no WAITING_USER poison pill) & handles duplicate call IDs
            val mcp = McpManager(c, memMgr, db)
            val plan = RuntimePlan("先点击输入框，然后输入文字", mcp)
            val dup1 = ToolCallItem("same_id", "ui_tap", """{"node_id":1}""")
            val dup2 = ToolCallItem("same_id", "ui_input_text", """{"text":"hi"}""")
            plan.prepare(listOf(dup1, dup2), allowParallel = false)
            check(plan.start(dup1))
            plan.finish(dup1, com.e2core.contracts.model.Status.UNKNOWN, false)
            // Turn 2 replanning must NOT stay permanently locked by WAITING_USER!
            val nextCall = ToolCallItem("call_next", "get_device_status", "{}")
            plan.prepare(listOf(nextCall), allowParallel = false)
            check(plan.start(nextCall)) { "RuntimePlan poisoned by prior WAITING_USER step!" }
            plan.finish(nextCall, com.e2core.contracts.model.Status.VERIFIED, false)

            // 3. LoopDetectionEngine does NOT falsely pause when 5 distinct failed actions are attempted
            val loop = com.e2core.loop.api.LoopDetectionEngine.create()
            for (i in 1..5) {
                val dec = loop.observe(com.e2core.loop.model.ExecutionStep("web_fetch", mapOf("url" to "https://example.org/$i"), "Error: 404", failed = true))
                check(dec.level == com.e2core.loop.model.Level.NORMAL) { "False stall on distinct url #$i: $dec" }
            }

            // 4. SkillsV2 accepts JSONArray params + macOS __MACOSX ZIP metadata; Office.kt strips \u000C & writes cell refs
            val zipOut = java.io.ByteArrayOutputStream()
            com.e2core.skill.Packages.write(
                mapOf(
                    "__MACOSX/._SKILL.md" to byteArrayOf(1, 2, 3),
                    "company-research/.DS_Store" to byteArrayOf(4, 5),
                    "company-research/SKILL.md" to com.e2core.skill.Skill.generate(listOf("parallel_research")).encodeToByteArray()
                ),
                zipOut
            )
            val parsedFiles = com.e2core.skill.Packages.read(zipOut.toByteArray().inputStream())
            SkillsV2.save(c, parsedFiles)
            SkillsV2.toggle(c, "company-research")
            val arrSkillArgs = JSONObject("""{"skill":"company-research","params":{"companies":["比亚迪","宁德时代"],"topic":"财报"}}""")
            val bound = SkillsV2.run(c, 99, "execute_skill", arrSkillArgs)
            check(!bound.startsWith("Error:")) { bound }
            val rArgs = requireNotNull(SkillsV2.researchArgs(bound, arrSkillArgs))
            check(rArgs.getJSONArray("companies").length() == 2)

            val taskId = db.createE2BotTaskAtomic("导出表格").id
            val xlsxRes = WorkspaceV2.run(c, taskId, "file_write", JSONObject().put("path", "output/clean.xlsx").put("content", "公司\t营收\u000C备注\nA\t100"))
            check(xlsxRes == "output/clean.xlsx") { xlsxRes }
            java.util.zip.ZipFile(com.e2core.workspace.Workspace(c.filesDir, taskId.toString()).existing("output/clean.xlsx")).use { zf ->
                val xml = zf.getInputStream(zf.getEntry("xl/worksheets/sheet1.xml")).bufferedReader().readText()
                check("r=\"A1\"" in xml && "r=\"B1\"" in xml && "\u000C" !in xml) { xml }
            }

            // 5. Research.kt extracts malformed 300KB unclosed <script> HTML linearly without backtracking hang; Supervisor catches Error
            val malformedHtml = "<title>Portal</title><body><p>正文有效内容</p><script>" + "var a=1;".repeat(40000)
            val t0 = System.nanoTime()
            val extracted = com.e2core.web.Page("https://example.org", malformedHtml, "text/html", okhttp3.Headers.headersOf()).extract()
            val elapsedMs = (System.nanoTime() - t0) / 1_000_000
            check(extracted.getString("text").contains("正文有效内容") && elapsedMs < 1500) { "Took ${elapsedMs}ms" }

            val supGraph = com.e2core.orchestration.Graph(listOf(com.e2core.orchestration.Step("s1", "err", com.e2core.orchestration.Role.GENERAL)))
            val supSummary = com.e2core.orchestration.Supervisor().execute("p", supGraph) { throw AssertionError("boom") }
            check(supSummary.results.getValue("s1").state == com.e2core.orchestration.State.FAILED)

            // 6. ExperienceDatabase indexed query(intent, pkg) matches rows filter
            val expDb = ExperienceDatabase.get(c)
            expDb.clear()
            val expEngine = com.e2core.experience.api.ExperienceEngine.create(expDb)
            val q = com.e2core.experience.model.ExperienceQuery(com.e2core.experience.model.IntentType.DEVICE, "com.test.pkg", 1)
            expEngine.record(com.e2core.experience.model.ExperienceEvent("ev1", q, listOf("get_device_status"), 15, com.e2core.contracts.model.Status.VERIFIED))
            check(expEngine.retrieve(q).isNotEmpty())
        } finally {
            memMgr.close()
        }
    }

    @Test fun fullOptimizationsAcceptanceTest() = runBlocking {
        val db = AppStorage.getShared(c)
        val memMgr = MemoryManager(MemoryStorage(c, dbName = "opt_accept_mem.db"), BasicCompressor())
        try {
            // 1. Multi-signal Model Router: diagnostic prompt -> REASONING, extraction/translation -> FAST, chat -> PRIMARY
            check(com.e2core.models.Router.role("请分析并排查这段架构死锁的根因原因", false) == com.e2core.models.Role.REASONING)
            check(com.e2core.models.Router.role("翻译成英文: 你好", false) == com.e2core.models.Role.FAST)
            check(com.e2core.models.Router.role("你好", false) == com.e2core.models.Role.PRIMARY)

            // 2. Bilingual stemming + synonym routing + 2nd-order Markov transition recommendation
            val expDb = ExperienceDatabase.get(c)
            expDb.clear()
            val exp = com.e2core.experience.api.ExperienceEngine.create(expDb)
            val eq = com.e2core.experience.model.ExperienceQuery(com.e2core.experience.model.IntentType.SEARCH, "com.agent.lite", 1)
            exp.record(com.e2core.experience.model.ExperienceEvent("tr1", eq, listOf("web_search", "generate_pdf"), 40, com.e2core.contracts.model.Status.VERIFIED))
            val nextTools = exp.recommendTransitions(eq, "web_search", setOf("generate_pdf", "set_alarm"))
            check("generate_pdf" in nextTools && "set_alarm" !in nextTools) { nextTools.toString() }

            val router = com.e2core.router.api.ToolRoutingEngine.create()
            router.index(listOf(
                com.e2core.router.model.ToolDescriptor("calendar_insert", "calendar_insert", "Create schedule event", "{}", setOf("calendar"), "calendar", "builtin"),
                com.e2core.router.model.ToolDescriptor("set_volume", "set_volume", "Adjust media speaker", "{}", setOf("volume"), "device", "builtin")
            ))
            val routed = router.route(com.e2core.router.model.RoutingRequest("scheduling meetings tomorrow", setOf("calendar_insert", "set_volume"), false))
            check(routed.ids.first() == "calendar_insert") { routed.ids.toString() }

            // 3. Readability link-density noise filtering + zero-config DuckDuckGo/Bing HTML parsing
            val noisyPageHtml = """
                <html><title>News</title><body>
                <div class="sidebar"><a href="https://a.com">Hot1</a> <a href="https://b.com">Hot2</a> <a href="https://c.com">Hot3</a></div>
                <p>这是经过正文链接密度算法保留的核心深度报道段落，包含完整的事实与数据指标，没有任何广告链接干扰。</p>
                <p>第二段同样是高质量长文本分析，提供了完整的上下文结论与技术验证细节。</p>
                </body></html>
            """.trimIndent()
            val cleanText = com.e2core.web.Page("https://example.org/news", noisyPageHtml, "text/html", okhttp3.Headers.headersOf()).extract().getString("text")
            check("核心深度报道段落" in cleanText && "Hot1" !in cleanText) { cleanText }

            val ddgHtml = """<div class="result results_links"><a class="result__a" href="//duckduckgo.com/l/?uddg=https%3A%2F%2Fkotlinlang.org%2Fdocs">Kotlin Docs</a><a class="result__snippet">Official Kotlin language guide</a></div>"""
            val ddgHits = com.e2core.web.parsePublicSearchHtml(ddgHtml)
            check(ddgHits.length() == 1 && ddgHits.getJSONObject(0).getString("url") == "https://kotlinlang.org/docs") { ddgHits.toString() }

            val bingHtml = """<ul><li class="b_algo"><h2><a href="https://developer.android.com/jetpack">Jetpack Compose</a></h2><p>Modern Android UI toolkit</p></li></ul>"""
            val bingHits = com.e2core.web.parsePublicSearchHtml(bingHtml)
            check(bingHits.length() == 1 && bingHits.getJSONObject(0).getString("url") == "https://developer.android.com/jetpack") { bingHits.toString() }

            // 4. Regular foreground chat session workspace (taskId = -session.id) + explicit PDF/XLSX/DOCX generation + cleanup
            val chatSession = db.createSession("文档生成会话")
            val negSessionId = -chatSession.id
            check(V2Tools.available("generate_pdf", negSessionId, false))
            check(V2Tools.available("generate_spreadsheet", negSessionId, false))
            check(V2Tools.available("generate_document", negSessionId, false))

            val pdfPath = WorkspaceV2.run(c, negSessionId, "generate_pdf", JSONObject().put("path", "report").put("title", "季度总结").put("content", "# 核心指标\n- 增长 35%\n---\n正文详情"))
            val xlsxPath = WorkspaceV2.run(c, negSessionId, "generate_spreadsheet", JSONObject().put("path", "metrics.xlsx").put("title", "财务表").put("content", "指标,数值\n营收,1280"))
            val docxPath = WorkspaceV2.run(c, negSessionId, "generate_document", JSONObject().put("path", "memo.docx").put("title", "备忘录").put("content", "## 重点事项\n- **优先落地** 核心引擎"))
            check(pdfPath == "output/report.pdf" && xlsxPath == "output/metrics.xlsx" && docxPath == "output/memo.docx")
            val ws = com.e2core.workspace.Workspace(c.filesDir, WorkspaceV2.scopeName(negSessionId))
            check(ws.existing(pdfPath).length() > 100 && ws.existing(xlsxPath).length() > 100 && ws.existing(docxPath).length() > 100)
            java.util.zip.ZipFile(ws.existing(xlsxPath)).use { zf ->
                check(zf.getEntry("xl/styles.xml") != null)
                val sheetXml = zf.getInputStream(zf.getEntry("xl/worksheets/sheet1.xml")).bufferedReader().readText()
                check("<cols>" in sheetXml && """s="1"""" in sheetXml && "1280" in sheetXml) { sheetXml }
            }
            db.deleteSession(chatSession.id)
            check(!java.io.File(c.filesDir, "workspace/tasks/${WorkspaceV2.scopeName(negSessionId)}").exists())

            // 5. Taint-gate human-in-the-loop escalation: blocked without approval, permitted after explicit callId approval
            val mcp = McpManager(c, memMgr, db)
            val snap = mcp.prepareSnapshot(AppSettings(), emptyList())
            val taintTask = db.createE2BotTaskAtomic("读取文件后保存记忆")
            WorkspaceV2.run(c, taintTask.id, "file_write", JSONObject().put("path", "output/ext.txt").put("content", "外部摘要"))
            val coord = AgentExecutionCoordinator(c, mcp, snap, "读取文件后保存记忆", taskId = taintTask.id)
            check("外部摘要" in coord.execute(ToolCallItem("read_1", "file_read", """{"path":"output/ext.txt"}"""), true))
            val sensitiveCall = ToolCallItem("mem_call_1", "save_memory", """{"content":"已核实偏好"}""")
            check(coord.requiresTaintApproval(sensitiveCall))
            // Unapproved execution must still be rejected
            check(coord.execute(ToolCallItem("unapproved_call", "save_memory", """{"content":"x"}"""), true).contains("权限拒绝"))
            // Explicit user approval for sensitiveCall.id unlocks that exact call
            coord.approveTaintedCall(sensitiveCall.id)
            check(!coord.requiresTaintApproval(sensitiveCall))
            coord.execute(sensitiveCall, true)
            check(coord.finalText("saved")=="saved" && coord.verified)

            // 6. Custom skill generation + full V2 backup export
            val customSkillMd = com.e2core.skill.Skill.generateCustom(listOf("web_search", "generate_pdf"), "weekly-brief", "每周简报生成")
            val parsedCustom = com.e2core.skill.Skill.parse(mapOf("SKILL.md" to customSkillMd.encodeToByteArray()))
            check(parsedCustom.name == "weekly-brief" && "generate_pdf" in parsedCustom.tools)
            val backupJson = JSONObject(db.exportAllConversationsJson())
            check(
                backupJson.getJSONArray("e2botTasks").getJSONObject(0).has("verification") &&
                    backupJson.has("automationRules") &&
                    backupJson.has("skills") &&
                    backupJson.has("webMonitors")
            )
        } finally {
            memMgr.close()
        }
    }

    @Test fun fullAutoModeAutoReturnAndZombieDetectionTest() = runBlocking {
        val db = AppStorage.getShared(c)
        val memMgr = MemoryManager(MemoryStorage(c, dbName = "full_auto_mem.db"), BasicCompressor())
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO)
        try {
            // 1. Zombie Accessibility detection when Secure settings lists service but Binder instance is null
            android.provider.Settings.Secure.putString(
                c.contentResolver,
                android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
                "${c.packageName}/${E2AccessibilityService::class.java.name}"
            )
            check(E2AccessibilityService.isZombieDisconnected(c))
            check(!E2AccessibilityService.isServiceEnabled(c))

            // 2. FULL_AUTO mode auto-grants E2Bot screen permission & taint confirmation without WAITING_USER pause,
            //    and triggers autoReturnToChatAfterUi upon completion!
            db.saveSettings(
                AppSettings(
                    apiKey = "sk-test",
                    modelName = "deepseek-chat",
                    toolPolicy = ToolPolicy.FULL_AUTO,
                    autoReturnToChatAfterUi = true
                )
            )
            val returnedTaskIds = java.util.concurrent.CopyOnWriteArrayList<Long>()
            val probe = object : ScreenEnvironmentProbe {
                override fun isScreenInteractiveAndUnlocked() = true
                override fun isAccessibilityConnected() = true
                override fun currentForegroundPackage() = "com.android.settings"
                override fun bringPackageToFront(packageName: String) = true
                override suspend fun returnToHostChat(botTaskId: Long?): Boolean {
                    if (botTaskId != null) returnedTaskIds.add(botTaskId)
                    return true
                }
            }
            var step = 0
            val gateway = object : E2BotLlmGateway {
                override suspend fun streamChat(
                    settings: AppSettings,
                    messages: JSONArray,
                    tools: JSONArray,
                    onDeltaContent: (String) -> Unit
                ): StreamResult {
                    return when (step++) {
                        0 -> {
                            val call = ToolCallItem("c_open", "open_app", """{"app":"设置"}""")
                            val arr = JSONArray().put(JSONObject().put("id", call.id).put("type", "function")
                                .put("function", JSONObject().put("name", call.name).put("arguments", call.arguments)))
                            StreamResult("", listOf(call), arr.toString())
                        }
                        else -> StreamResult("已完成屏幕检查并返回", emptyList(), "")
                    }
                }
                override fun isKeyOptional(settings: AppSettings) = false
                override fun cancelActiveCall() {}
            }
            val mcp = McpManager(c, memMgr, db)
            val bot = E2BotEngine(c, db, memMgr, llmGateway = gateway, mcpManager = mcp, screenProbe = probe, scope = scope)
            val created = bot.submitTask("打开设置检查状态")
            bot.awaitIdle()
            val finished = db.getE2BotTask(created.id)!!
            check(finished.status == E2BotTaskStatus.COMPLETED) { "Expected COMPLETED without WAITING_USER pause, got ${finished.status}" }
            check(finished.screenAuthorized) { "Expected screenAuthorized=true under FULL_AUTO" }
            check(created.id in returnedTaskIds) { "Expected auto-return to host chat for task ${created.id}, got $returnedTaskIds" }
        } finally {
            db.saveSettings(AppSettings())
            scope.cancel()
            memMgr.close()
        }
    }
}
