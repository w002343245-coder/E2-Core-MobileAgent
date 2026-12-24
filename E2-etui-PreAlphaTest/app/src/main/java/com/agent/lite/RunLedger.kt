// GPT-6.3 ASTRA [E2-V2-VERIFY]
// Module: VERIFY
// Purpose: Scope facts and persist digests without private output
// Change: Added
package com.agent.lite

import android.content.Context
import com.e2core.contracts.model.*
import com.e2core.recovery.*
import com.e2core.verification.api.*
import kotlinx.coroutines.*
import org.json.JSONObject
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

internal class RunLedger(private val c:Context,private val task:Long,private val run:String,private val prompt:String) {
    private val db by lazy { V2Store(c) }
    fun begin(skipped:Boolean) {
        uncertain=skipped
        if(task>0) db.report(task,run,"UNVERIFIED")
    }
    private var uncertain=false
    var assistantId = 0L
    var pendingSubmit:ToolCallItem? = null
    private var editor = ""
    private var lastDetail = ""
    private var blocked = ""
    fun skipped(reason:String) { blocked = reason }
    fun clearApprovals() = approvedCalls.clear()

    private val proofs = mutableListOf<TaskProof>()
    private val checks = linkedMapOf<String,List<GoalState>>()
    private val breakers = ConcurrentHashMap<String,Recovery>()
    private val approvedCalls = ConcurrentHashMap.newKeySet<String>()
    @Volatile private var external=false
    var report = "UNVERIFIED"
        private set
    val isTainted: Boolean
        get() = external

    private fun isExternalDataTool(name: String): Boolean =
        name in WebV2.tools || name in setOf("parallel_research","file_read","execute_skill","load_skill","get_skill_info")

    fun markExternalIfNeeded(priorTools: Iterable<String>) {
        if (priorTools.any(::isExternalDataTool)) external = true
    }

    fun approveCall(callId: String) {
        if (callId.isNotBlank()) approvedCalls.add(callId)
    }

    fun permits(name:String) = !external || name in WebV2.tools && name !in V2Tools.sensitive ||
        name in WorkspaceV2.tools ||
        name in setOf("inspect_artifacts","parallel_research","execute_skill","load_skill","get_skill_info","list_skills","search_skills","get_skill_history")

    fun permitsCall(call: ToolCallItem): Boolean =
        permits(call.name) || (call.id.isNotBlank() && call.id in approvedCalls)

    fun canRequestTaintOverride(name: String, scheduled: Boolean): Boolean =
        !scheduled && external && !permits(name) &&
            name !in setOf("create_event_rule","update_event_rule","delete_event_rule","enable_event_rule","disable_event_rule")
    suspend fun dispatch(call:ToolCallItem,side:Boolean,invoke:suspend ()->String):String {
        if(call.name=="ui_read_screen") return MultiV2.snapshot(invoke)
        if(side || call.name !in WebV2.tools) return invoke()
        return breakers.computeIfAbsent(call.name){Recovery()}.run(Effect.READ_ONLY,{delay(it)},{fault,ms->
            if(task>0) db.put("recovery",task,run+"/"+call.id+"/"+System.nanoTime(),call.name+" $fault +$ms ms")
        },invoke)
    }

    @Synchronized fun record(call:ToolCallItem,out:String,status:Status,ms:Long,opened:Boolean=false) {
        editor = if (opened) out else ""
        blocked = ""
        val current = mutableListOf<Check>()
        lastDetail = if (status == Status.FAILED) out.take(240) else ""
        val researchSkill = call.name=="execute_skill" && out.removePrefix("Partial: ").startsWith("{") &&
            runCatching { JSONObject(out.removePrefix("Partial: ")).has("evidence") }.getOrDefault(false)
        val name=if(researchSkill) "parallel_research" else call.name
        if(isExternalDataTool(name)) external=true
        if(status==Status.VERIFIED && name in setOf("web_search","web_news")) {
            val rows=JSONObject(out).getJSONArray("results")
            val urls=(0 until rows.length()).map { rows.getJSONObject(it).optString("url") }
            current.add(Check(Criterion.SOURCE_AVAILABLE,setOf("true"),setOf(urls.any { it.startsWith("https://") || it.startsWith("http://") }.toString())))
        }
        if(name=="parallel_research" && (status==Status.VERIFIED || status==Status.PARTIALLY_VERIFIED)) {
            val data=JSONObject(out.removePrefix("Partial: "))
            val rows=data.getJSONArray("evidence")
            val args=if(researchSkill) {
                val found=org.json.JSONArray()
                for(i in 0 until rows.length()) found.put(rows.getJSONObject(i).getString("company"))
                val missing=data.getJSONArray("missing")
                for(i in 0 until missing.length()) found.put(missing.getString(i))
                found
            } else JSONObject(call.arguments).getJSONArray("companies")
            val expected=(0 until args.length()).map { args.getString(it).trim() }.toSet()
            val observed=(0 until rows.length()).map { rows.getJSONObject(it).getString("company") }.toSet()
            current.add(Check(Criterion.ENTITY_COVERAGE,expected,observed))
        }
        val digest=MessageDigest.getInstance("SHA-256").digest(out.toByteArray()).joinToString("") { "%02x".format(it) }
        proofs.add(TaskProof(task,run,call.id,name,status,ms,digest))
        if(name in setOf("file_write","generate_pdf","generate_spreadsheet","generate_document","file_append","file_copy","file_move","file_zip") && status==Status.VERIFIED) {
            val present=runCatching { com.e2core.workspace.Workspace(c.filesDir,WorkspaceV2.scopeName(task)).existing(out).length()>0 }.getOrDefault(false)
            current.add(Check(Criterion.FILE_NOT_EMPTY,setOf("true"),setOf(present.toString())))
            if(present && !prompt.startsWith("[E2 Automation "))
                EventsV2.emit(c,"FILE",out,"$task/$run/"+call.id)
        }
        val scope = when {
            name in setOf("web_news","web_search") -> "source"
            name == "parallel_research" -> "coverage"
            else -> digest
        }
        if (current.isNotEmpty()) checks[scope] = current.map { it.result() }
        if(task<=0) return
        val key="$run/$assistantId/${call.id}"
        val criteria = org.json.JSONArray()
        if (current.isNotEmpty()) checks.getValue(scope).forEach { criteria.put(it.name) }
        db.put("evidence",task,key,JSONObject().put("taskId",task).put("toolCallId",call.id)
            .put("toolName",name).put("invokedAs",call.name).put("status",status.name).put("executionTimeMs",ms)
            .put("editor",opened).put("submitted",pendingSubmit === call)
            .put("assistant",assistantId).put("criteria",criteria).put("scope",scope)
            .put("time",System.currentTimeMillis()).put("sha256",digest).put("evidenceReference",key).toString())
    }
    // GPT [E2-RUNTIME-SIMPLIFY] P0-22 BEGIN
    // Purpose: 按助手消息、调用及摘要恢复，保留原始来源边界。
    fun restore(messages:List<ChatMessage>):Set<String> {
        val results = messages.filter { it.role == "tool" }
        markExternalIfNeeded(results.map { it.toolName })
        if (results.isEmpty() || task <= 0) return emptySet()
        val saved = db.list("evidence",task).values.mapNotNull { runCatching { JSONObject(it) }.getOrNull() }
            .groupBy { it.optString("toolCallId") }
        val done = mutableSetOf<String>()
        var turn:ChatMessage? = null
        for (m in messages) {
            if (m.role == "assistant") turn = m
            if (m.role != "tool") continue
            val body = m.content.substringBeforeLast("\n[核验 ")
            val digest = MessageDigest.getInstance("SHA-256").digest(body.toByteArray()).joinToString("") { "%02x".format(it) }
            val row = saved[m.toolCallId]?.lastOrNull {
                it.optLong("assistant",turn?.id ?: 0L)==(turn?.id ?: 0L) &&
                    it.optString("invokedAs")==m.toolName && it.optString("sha256")==digest
            }
            if (row == null) {
                skipped("上次调用 ${m.toolName} 没有可核对的执行记录。")
                continue
            }
            blocked = ""
            if (row.optBoolean("submitted")) pendingSubmit = turn?.parseToolCalls()?.find { it.id == m.toolCallId }
            editor = if (row.optBoolean("editor")) body else ""
            val status = Status.valueOf(row.getString("status"))
            if (status == Status.VERIFIED) done.add(m.toolName)
            lastDetail = if (status == Status.FAILED) body.take(240) else ""
            proofs.add(TaskProof(task,run,m.toolCallId,m.toolName,status,row.optLong("executionTimeMs"),digest))
            row.optJSONArray("criteria")?.let { savedChecks ->
                if (savedChecks.length() > 0) checks[row.optString("scope",digest)] =
                    List(savedChecks.length()) { GoalState.valueOf(savedChecks.getString(it)) }
            }
        }
        return done
    }
    // GPT [E2-RUNTIME-SIMPLIFY] P0-22 END
    // GPT [E2-RUNTIME-SIMPLIFY] P0-03 BEGIN
    // Purpose: 只在模型返回最终文本时汇总一次。
    @Synchronized fun evaluate(content:String):String {
        val last = proofs.lastOrNull()
        val trimmed = content.trim()
        val substantiveReply = trimmed.length > 16
        report = Acceptance.decide(task,run,proofs,emptyList(),
            trimmed.isNotEmpty() && !uncertain && blocked.isEmpty(),checks.values.flatten()).name
        if (proofs.isEmpty() && report == "VERIFIED") report = "TEXT_ONLY"
        if (editor.isNotBlank() && report == "VERIFIED") report = "EDITOR_OPENED"
        return when {
            report == "TEXT_ONLY" -> content
            trimmed.isEmpty() -> content
            uncertain -> "已按要求跳过未知结果步骤，未重复执行。\n$content"
            blocked.isNotEmpty() -> {
                if (!substantiveReply) blocked
                else if (content.contains(blocked) || content.contains("未执行") || content.contains("权限") || content.contains("受阻")) content
                else "$content\n\n> 注：$blocked"
            }
            editor.isNotBlank() -> {
                if (!substantiveReply) editor
                else if (Regex("尚未|请确认|点击发送|点击拨打|新建页|编辑页|分享面板").containsMatchIn(content)) content
                else "$content\n\n> 提示：$editor"
            }
            report == "FAILED" -> {
                val errLine = lastDetail.ifBlank { "未完成：${last?.tool} 未得到预期结果。" }
                if (!substantiveReply) errLine
                else if (content.contains(errLine.take(18)) || Regex("失败|错误|未找到|无法|尚未|权限").containsMatchIn(content)) content
                else "$content\n\n> 执行提示：$errLine"
            }
            report == "PARTIAL" -> "仅完成了部分目标。\n$content"
            report != "VERIFIED" -> {
                if (!substantiveReply) "${last?.tool ?: "任务"} 已尝试，尚无足够信息确认结果。"
                else content
            }
            else -> content
        }
    }
    // GPT [E2-RUNTIME-SIMPLIFY] P0-03 END
    fun finish() {
        if(task<=0) return
        db.report(task,run,report)
        SkillsV2.finish(c,task,report)
    }
}
