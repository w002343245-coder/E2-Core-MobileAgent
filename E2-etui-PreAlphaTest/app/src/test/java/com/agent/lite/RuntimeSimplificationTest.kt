package com.agent.lite

import android.graphics.Rect
import com.agent.lite.memory.*
import com.e2core.contracts.model.Status
import com.e2core.loop.api.LoopDetectionEngine
import com.e2core.loop.model.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[34])
class RuntimeSimplificationTest {
    private val c = RuntimeEnvironment.getApplication()
    private val db = AppStorage.getShared(c)
    private val manager = McpManager(c,MemoryManager(MemoryStorage(c,dbName="simple.db"),BasicCompressor()),db)
    private val snap = McpSnapshot(JSONArray(),"",emptyList(),setOf("get_device_status","file_exists","ui_read_screen","ui_tap"))
    private val obs = ScreenObservation(true,true)
    private fun status(name:String,out:String) = ToolEvidence().verify(name,out,obs,null,null)

    @Test fun t01t02t04UiRecovery() {
        val ledger = RunLedger(c,0,"run","打开淘宝搜索商品")
        for ((i,name) in listOf("open_app","ui_tap","ui_input_text","ui_read_screen").withIndex()) {
            val state = listOf(Status.FAILED,Status.UNKNOWN,Status.VERIFIED,Status.VERIFIED)[i]
            ledger.record(ToolCallItem("$i",name,"{}"),"screen",state,1)
        }
        check(ledger.evaluate("找到商品") == "找到商品" && ledger.report=="VERIFIED")
    }
    @Test fun t03t11Observation() = runBlocking {
        val plan = RuntimePlan("检查",manager)
        val tap = ToolCallItem("t","ui_tap","{}")
        val read = ToolCallItem("r","ui_read_screen","{}")
        plan.prepare(listOf(tap,read),false)
        check(plan.start(tap))
        check(status("ui_tap","已点击") == Status.UNKNOWN)
        plan.finish(tap,Status.UNKNOWN,false)
        check(plan.start(read))
    }
    @Test fun t05t06t22Consultation() {
        for (prompt in listOf("如何打开设置","讨论支付按钮","你好")) {
            val runtime = AgentExecutionCoordinator(c,manager,snap,prompt)
            check(runtime.finalText("说明")=="说明" && runtime.textOnly && !runtime.verified)
        }
    }
    @Test fun t07Alternate() = runBlocking {
        val runtime = AgentExecutionCoordinator(c,manager,snap,"查询设备状态")
        runtime.denied("web_search")
        check("设备状态" in runtime.execute(ToolCallItem("1","get_device_status","{}")))
        check(runtime.finalText("读取完毕")=="读取完毕" && runtime.verified)
    }
    @Test fun t08NegativeFile() = runBlocking {
        val task=db.createE2BotTaskAtomic("检查文件")
        val runtime=AgentExecutionCoordinator(c,manager,snap,task.prompt,taskId=task.id)
        check(runtime.execute(ToolCallItem("q","file_exists","""{"path":"output/missing.txt"}"""))=="false")
        check(runtime.finalText("不存在")=="不存在" && runtime.verified)
    }
    @Test fun t09Mcp() {
        val body=JSONObject("""{"content":[{"text":"ok"}]}""")
        check(McpManager.mcpStatus(body)==Status.VERIFIED)
        check(McpManager.mcpStatus(body.put("isError",true))==Status.FAILED)
        check(McpManager.mcpStatus(JSONObject())==Status.UNKNOWN)
    }
    @Test fun t10SlowLaunch() = runTest {
        var n=0
        check(AgentExecutionCoordinator.awaitPackage("shop") { if (++n==4) "shop" else "launcher" }=="shop")
        check(n==4)
    }
    @Test fun t12Scroll() {
        val loop=LoopDetectionEngine.create()
        repeat(15) {
            check(loop.observe(ExecutionStep("ui_swipe",structure="list",progress="row $it")).level==Level.NORMAL)
        }
    }
    @Test fun t13t14Input() {
        obs.textExecuted=true
        obs.confirmText("abc","abd")
        check(obs.inputStatus==Status.UNKNOWN)
        obs.confirmText("abc",null)
        check(!obs.textConfirmed)
        obs.confirmText("abc","abc")
        check(obs.inputStatus==Status.VERIFIED)
        obs.submitRequested=true
        check(obs.inputStatus==Status.FAILED && !obs.submitConfirmed)
        obs.submitExecuted=true
        check(obs.inputStatus==Status.UNKNOWN)
    }
    @Test fun t15Renumber() {
        fun screen(id:Int,pkg:String):ScreenSnapshotResult {
            val b=Rect(10,10,70,70)
            val raw=RawUiNodeData("Button",pkg,"搜索","","","search",b,true,false,false,false,false,false,false,false,true)
            val item=IndexedUiNode(id,"Button","搜索","search",b,40,40,true,false,false,false,raw)
            return ScreenSnapshotResult(false,"",pkg,320,640,listOf(item),"tree",1)
        }
        obs.observe(screen(1,"shop"))
        obs.startBatch()
        obs.compare(screen(9,"shop"))
        check(obs.resolve(1,screen(9,"shop"))?.id==9)
        check(obs.resolve(1,screen(1,"other"))==null)
    }
    @Test fun t16t17t18Recovery() {
        val task=db.createE2BotTaskAtomic("恢复")
        val id=task.sessionId
        val call=ToolCallItem("reuse","get_device_status","{}")
        fun assistant() = db.insertMessage(ChatMessage(sessionId=id,role="assistant",content=""))
        assistant()
        val ledger=RunLedger(c,task.id,"first",task.prompt)
        ledger.assistantId=db.getMessages(id).last().id
        ledger.record(call,"设备状态摘要",Status.VERIFIED,1)
        repeat(2) { db.commitE2BotToolResultAtomic(task.id,id,call,"设备状态摘要","ok") }
        check(db.hasCommittedTool(id,call.id))
        val restored=RunLedger(c,task.id,"second",task.prompt)
        check(restored.restore(db.getMessages(id))==setOf(call.name))
        check(restored.evaluate("已读取")=="已读取" && restored.report=="VERIFIED")
        assistant()
        check(!db.hasCommittedTool(id,call.id))
        db.commitE2BotToolResultAtomic(task.id,id,call,"new","ok")
        check(db.getMessages(id).count { it.role=="tool" }==2)
    }
    @Test fun t19Stream() {
        val client=LlmClient()
        val call=listOf("send" to "{}")
        check(runCatching { client.requireComplete(false,call) }.isFailure)
        check(runCatching { client.requireComplete(true,listOf("send" to "{")) }.isFailure)
        client.requireComplete(true,call)
    }
    @Test fun t19SseTransport() = runBlocking {
        ModelsV2.init(c)
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1",0),0)
        val bodies = java.util.concurrent.LinkedBlockingQueue<String>()
        server.createContext("/") { exchange ->
            exchange.requestBody.use { it.readBytes() }
            val bytes = bodies.remove().toByteArray()
            exchange.sendResponseHeaders(200,bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        val client=LlmClient()
        val settings=AppSettings(baseUrl="http://127.0.0.1:${server.address.port}",modelName="primary")
        suspend fun stream(body:String):StreamResult {
            bodies.add(body)
            return client.streamChat(settings,JSONArray(),JSONArray()) {}
        }
        try {
            val delta = """data: {"choices":[{"delta":{"reasoning_content":"r","tool_calls":[{"index":0,"id":"a","function":{"name":"send","arguments":"{}"},"extra_content":{"google":{"thought_signature":"test"}}}]}}]}""" + "\n\n"
            check(runCatching { stream(delta) }.exceptionOrNull() is java.io.IOException)
            val finish = """data: {"choices":[{"finish_reason":"tool_calls","delta":{}}]}""" + "\n\n"
            check(runCatching { stream(delta+finish.replace("tool_calls","length")) }.isFailure)
            check(runCatching { stream(delta.replace("{}","{")+finish) }.isFailure)
            val result = stream(delta+finish)
            check(result.toolCalls.single().name=="send" && result.reasoningContent=="r")
            check("thought_signature" in result.toolCallsJson)
            check(stream(delta+"data: [DONE]\n\n").toolCalls.size==1)
        } finally { server.stop(0) }
    }

    @Test fun t20Cancellation() = runTest {
        var attempts=0
        val job=launch(start=CoroutineStart.UNDISPATCHED) {
            AgentExecutionCoordinator.awaitPackage("app") { attempts++; null }
        }
        job.cancelAndJoin()
        check(attempts==1 && job.isCancelled)
    }
    @Test fun t21NoAutomaticReplay() = runBlocking {
        val ledger=RunLedger(c,0,"run","发送")
        var attempts=0
        check(runCatching { ledger.dispatch(ToolCallItem("s","send","{}"),true) {
            attempts++
            throw java.io.IOException("timeout")
        } }.isFailure)
        check(attempts==1)
    }
    @Test fun t24ActualFailure() {
        check(status("file_read","Error: missing")==Status.FAILED)
        obs.editorOpened=true
        val ledger=RunLedger(c,0,"run","创建日程")
        ledger.record(ToolCallItem("c","calendar_insert","{}"),"编辑页已打开，尚未保存",Status.VERIFIED,1,true)
        check(ledger.evaluate("已创建")=="编辑页已打开，尚未保存")
    }
}
