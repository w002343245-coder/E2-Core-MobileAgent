// GPT-6.3 ASTRA [RUNTIME] BEGIN
// Purpose: AlgorithmRuntimeTest
package com.agent.lite

import android.content.Context
import com.agent.lite.memory.*
import com.e2core.experience.api.ExperienceEngine
import com.e2core.experience.model.*
import com.e2core.contracts.model.Status
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AlgorithmRuntimeTest {
    private val context: Context = RuntimeEnvironment.getApplication()
    private val manager = McpManager(context,MemoryManager(MemoryStorage(context,dbName="runtime_test.db"),BasicCompressor()))
    private val snap = McpSnapshot(JSONArray(),"",emptyList(),setOf("get_device_status","open_app","ui_tap"))
    @Test fun scheduledScreenIsolation() = runBlocking {
        val runtime = AgentExecutionCoordinator(context,manager,snap,"test",scheduled=true)
        check(runtime.tools().length() == 0)
        check(runtime.execute(ToolCallItem("1","open_app","{}")).contains("权限拒绝"))
        check(runtime.execute(ToolCallItem("2","ui_tap","{}")).contains("权限拒绝"))
        check(!runtime.finalText("ok").equals("ok") && !runtime.verified)
    }
    @Test fun verifiedDeviceAndFalseClaim() = runBlocking {
        val runtime = AgentExecutionCoordinator(context,manager,snap,"设备状态")
        check(runtime.finalText("已完成") == "已完成" && !runtime.verified && runtime.textOnly)
        val result = runtime.execute(ToolCallItem("1","get_device_status","{}"))
        check("设备状态摘要" in result && "[核验" !in result) { result }
        check(runtime.finalText("已读取") == "已读取")
    }
    @Test fun failedOpenAllowsObservation() = runBlocking {
        val runtime = AgentExecutionCoordinator(context,manager,snap,"打开应用")
        runtime.execute(ToolCallItem("1","open_app","{}"))
        check(runtime.pause == null)
        check("设备状态" in runtime.execute(ToolCallItem("2","get_device_status","{}")))
    }
    @Test fun separateDatabase() {
        val db = ExperienceDatabase(context)
        db.clear()
        val engine = ExperienceEngine.create(db)
        val q = ExperienceQuery(IntentType.DEVICE,"com.example",1)
        val e = ExperienceEvent("unique",q,listOf("secret"),1,Status.VERIFIED)
        repeat(2) { engine.record(e) }
        check(db.rows().size == 1 && "secret" !in db.rows().toString())
        check(context.getDatabasePath("agent_experience.db").exists())
        ExperienceDatabase(context).use { check(it.rows() == db.rows()) }
        engine.clear()
        check(db.rows().isEmpty())
        db.close()
    }
    @Test fun legacyDisabledPreferencesAreIgnored() = runBlocking {
        val old = context.getSharedPreferences("agent_algorithms",Context.MODE_PRIVATE).edit()
        listOf("enableLoopDetection","enableTaskVerification","enableSemanticGrounding",
            "enableToolRouting","enableTaskPlanning","enableExperienceLearning").forEach { old.putBoolean(it,false) }
        check(old.commit())
        val runtime = AgentExecutionCoordinator(context,manager,snap,"设备状态")
        check(runtime.finalText("完成") == "完成" && !runtime.verified)
        val db = ExperienceDatabase.get(context)
        db.clear()
        repeat(5) {
            check("设备状态" in runtime.execute(ToolCallItem("$it","get_device_status","{}")))
        }
        check(runtime.pause == null && db.rows().isNotEmpty())
    }
    @Test fun loopRecoveryAndPlannedBatch() = runBlocking {
        val runtime = AgentExecutionCoordinator(context,manager,snap,"设备状态",
            scheduled=true)
        repeat(5) { runtime.execute(ToolCallItem("$it","get_device_status","{}")) }
        check(runtime.pause == null)
        val planned = AgentExecutionCoordinator(context,manager,snap,"分别查询状态和日历",
            scheduled=true)
        val results = mutableListOf<String>()
        val calls = listOf(ToolCallItem("a","get_device_status","{}"),ToolCallItem("b","calendar_query","{}"))
        planned.scheduledBatch(calls) { _,out -> results.add(out) }
        check(results.first().contains("设备状态") && results.last().contains("权限拒绝"))
        planned.scheduledBatch(listOf(ToolCallItem("c","get_device_status","{}"))) { _,out -> results.add(out) }
        check(results.last().contains("设备状态"))
    }
    @Test fun oldNodeIsNotReused() {
        val obs = ScreenObservation(true,true)
        fun raw(label: String,id: String,x: Int) = RawUiNodeData("Button","app",label,"","",id,
            android.graphics.Rect(x,10,x+50,80),true,false,false,false,false,false,false,false,true)
        val target = raw("继续","go",5)
        val other = raw("取消","cancel",75)
        fun snap(vararg rows: RawUiNodeData) = ScreenTreeExtractor.buildSnapshot("app",200,200,rows.toList()).copy(windowId=1)
        obs.observe(snap(target))
        obs.startBatch()
        obs.observe(snap(other,target))
        check(obs.resolve(1,snap(other,target))?.id == 2)
        check(obs.resolve(1,snap(other)) == null)
        obs.observe(snap(target.copy(isPassword=true)))
        check(obs.resolve(1,snap(target)) == null)
    }
    @Test fun routeLocalPluginAndDisableIt() = runBlocking {
        val tools = JSONArray()
        repeat(20) { i ->
            tools.put(org.json.JSONObject().put("name","fixture_$i")
                .put("description",if (i==15) "城市天气预报" else "无关查询 $i").put("response","ok"))
        }
        val plugin = PluginConfig(name="offline",sourceType=PluginSourceType.LOCAL_FILE,localToolsJson=tools.toString())
        suspend fun route(enabled: Boolean): String {
            val snapshot = manager.prepareSnapshot(AppSettings(),listOf(plugin.copy(enabled=enabled)))
            val runtime = AgentExecutionCoordinator(context,manager,snapshot,"天气")
            val result = runtime.tools()
            for (i in 0 until result.length()) {
                check(result.getJSONObject(i).getJSONObject("function").getString("name") in snapshot.allowedToolNames)
            }
            return result.toString()
        }
        check("fixture_15" in route(true))
        check("fixture_15" !in route(false))
    }
}
// GPT-6.3 ASTRA [RUNTIME] END
