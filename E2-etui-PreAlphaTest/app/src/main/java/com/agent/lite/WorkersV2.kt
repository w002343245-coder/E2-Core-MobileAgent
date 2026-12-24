// GPT-6.3 ASTRA [E2-V2-UI]
// Module: Multi-Agent
// Purpose: WorkersV2.kt
// Change: Added
package com.agent.lite

import androidx.compose.runtime.*
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.*
import org.json.JSONObject

@Composable
fun WorkersV2(zh: Boolean, taskId: Long) {
    val context = LocalContext.current
    var expanded by remember(taskId) { mutableStateOf(false) }
    val records by produceState<List<JSONObject>>(emptyList(), taskId) {
        while (isActive) {
            val (items, terminal) = withContext(Dispatchers.IO) {
                val list = V2Store(context).list("subtasks", taskId).values
                    .map { JSONObject(it) }
                    .sortedByDescending { it.optLong("start") }
                val isDone = taskId <= 0L || AppStorage.getShared(context).getE2BotTask(taskId)?.status?.isTerminal == true
                list to isDone
            }
            value = items
            if (terminal) break
            delay(2500)
        }
    }
    if (records.isEmpty()) return
    val count = records.count { it.optString("state") == "VERIFIED" }
    TextButton(onClick = { expanded = !expanded }) {
        Text((if (zh) "子任务 · 已核实 " else "Workers · verified ") + "$count/${records.size}")
    }
    if (expanded) {
        Text(if (zh) "本地工具执行，模型用量计入主任务。核实仅指来源与文件，未核实公告内容。" else
            "Local tools. Model tokens shown on parent. Verification covers sources and files only.")
        records.forEach { row ->
            val elapsed = (row.optLong("end").takeIf { it > 0 } ?: System.currentTimeMillis()) - row.optLong("start")
            Text("${row.optString("goal")} · ${row.optString("role")} / ${row.optString("worker")} ← ${row.optString("needs")}")
            Text("${row.optString("state")} · ${elapsed}ms · ${row.optLong("tokens")} tokens")
            Text(row.optString("error").ifBlank { row.optString("result").take(400) })
        }
    }
}
