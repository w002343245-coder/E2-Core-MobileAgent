// GPT-6.3 ASTRA [PLANNING] BEGIN
// Purpose: RuntimePlan
package com.agent.lite

import com.e2core.contracts.model.Resource
import com.e2core.contracts.model.Status
import com.e2core.planning.api.*
import com.e2core.planning.model.*

// GPT [E2-RUNTIME-SIMPLIFY] P0-10 BEGIN
// Purpose: 普通批次按模型顺序串行，独立查询不依赖前次查询成功。
internal class RuntimePlan(private val goal: String, private val manager: McpManager) {
    private val engine = PlanningEngine.create()
    private val batch = java.util.IdentityHashMap<ToolCallItem, PlanStep>()
    private var parallelBatch = false
    private val parallelReads = setOf("get_device_status","calendar_query","contact_lookup","list_scheduled_tasks")
    var phase = ""
        private set

    suspend fun prepare(calls: List<ToolCallItem>, allowParallel: Boolean): List<ToolCallItem> {
        batch.clear()
        parallelBatch = allowParallel && calls.all { it.name in parallelReads } &&
            calls.distinctBy { it.name }.size == calls.size
        val steps = calls.mapIndexed { i, call ->
            val read = !manager.isSideEffectingTool(call.name)
            val resources = if (manager.isScreenControlTool(call.name)) setOf(Resource.SCREEN)
                else setOf(Resource.STORAGE)
            val prior = calls.getOrNull(i-1)
            val needs = if (read || prior == null || prior.name in parallelReads) emptySet() else setOf("action-$i")
            PlanStep("action-${i+1}",call.name,needs,resources,read).also { batch[call] = it }
        }
        engine.initialize(TaskPlan(goal,steps))
        phase = steps.firstOrNull()?.title.orEmpty()
        return calls
    }

    fun ready(calls: List<ToolCallItem>): List<ToolCallItem> {
        if (!parallelBatch) return calls.take(1)
        val ids = engine.getReadySteps().map { it.id }.toSet()
        return calls.filter { batch[it]?.id in ids }
    }
    fun start(call: ToolCallItem): Boolean {
        val step = batch[call] ?: return false
        if (step !in engine.getReadySteps()) return false
        engine.updateStep(StepResult(step.id,State.RUNNING))
        return true
    }
    fun finish(call: ToolCallItem, status: Status, replan: Boolean) {
        val step = batch[call] ?: return
        val state = when (status) {
            Status.VERIFIED -> State.SUCCEEDED
            Status.FAILED -> State.FAILED
            else -> State.UNKNOWN
        }
        engine.updateStep(StepResult(step.id,state,status == Status.VERIFIED))
        phase = if (replan || state == State.FAILED) "replan " + step.title
            else engine.getReadySteps().firstOrNull()?.title.orEmpty()
    }
}
// GPT [E2-RUNTIME-SIMPLIFY] P0-10 END
