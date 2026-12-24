// GPT-6.3 ASTRA [E2-V2-EVENT]
// Module: Event Engine
// Purpose: AutomationV2.kt
// Change: Added
package com.agent.lite

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.*
import org.json.JSONObject
import com.e2core.events.EventMatcher

import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

// GPT-6.3 ASTRA [E2-V2-UI] BEGIN
// Purpose: Visual rule builder + optional raw JSON mode, keeping all touch targets >= 48dp.
@Composable fun AutomationV2(zh:Boolean){
    val c=LocalContext.current
    val scope=rememberCoroutineScope()
    var rows by remember { mutableStateOf(emptyList<JSONObject>()) }
    var editingId by remember { mutableStateOf("") }
    var ruleType by remember { mutableStateOf("NOTIFICATION") }
    var condOp by remember { mutableStateOf("CONTAINS") }
    var condValue by remember(zh) { mutableStateOf(if (zh) "取件码" else "pickup code") }
    var timeValue by remember { mutableStateOf("08:30") }
    var actionPrompt by remember(zh) {
        mutableStateOf(if (zh) "将取件码 {code} 写入 output/checklist.txt" else "Save pickup code {code} to output/checklist.txt")
    }
    var cooldownSec by remember { mutableStateOf("60") }
    var showAdvancedJson by remember { mutableStateOf(false) }
    var draft by remember { mutableStateOf("") }
    var sample by remember(zh) { mutableStateOf(if(zh)"取件码 123456" else "pickup code 123456") }
    var status by remember { mutableStateOf("") }
    val btnMin = Modifier.defaultMinSize(minWidth = 56.dp, minHeight = 48.dp)
    fun label(a:String,b:String)=if(zh)a else b

    fun buildRuleJson(): JSONObject {
        val j = JSONObject()
        if (editingId.isNotBlank()) j.put("id", editingId)
        j.put("type", ruleType)
        j.put("action", actionPrompt.trim())
        j.put("cooldown", cooldownSec.toIntOrNull()?.coerceIn(0, 86400) ?: 60)
        if (ruleType == "TIME") {
            j.put("time", timeValue.trim().ifBlank { "08:00" })
        } else if (condValue.isNotBlank()) {
            val cond = JSONObject().put("op", condOp).put("value", condValue.trim())
            if (ruleType == "BATTERY") cond.put("field", "battery")
            j.put("condition", cond)
        }
        return j
    }

    fun loadIntoVisualBuilder(j: JSONObject) {
        editingId = j.optString("id")
        ruleType = j.optString("type", "NOTIFICATION").ifBlank { "NOTIFICATION" }
        timeValue = j.optString("time", "08:30").ifBlank { "08:30" }
        actionPrompt = j.optString("action")
        cooldownSec = j.optInt("cooldown", 60).toString()
        val cond = j.optJSONObject("condition")
        if (cond != null) {
            condOp = cond.optString("op", "CONTAINS").ifBlank { "CONTAINS" }
            condValue = cond.optString("value")
        } else {
            condOp = if (ruleType == "BATTERY") "LESS_THAN" else "CONTAINS"
            condValue = ""
        }
        draft = j.toString(2)
    }

    fun perform(name:String="",input:String="{}"){
        scope.launch {
            try {
                if(name.isNotEmpty()) {
                    val rawOut = withContext(Dispatchers.IO){EventsV2.edit(c,name,JSONObject(input),true)}
                    status = when (name) {
                        "create_event_rule", "update_event_rule" ->
                            label("✓ 规则已保存（新规则默认暂停，请点击下方「授权启用」后生效）", "✓ Rule saved (click Enable below to activate)")
                        "enable_event_rule" -> label("✓ 自动化规则已授权启用", "✓ Rule enabled")
                        "disable_event_rule" -> label("已暂停该规则", "Rule paused")
                        "delete_event_rule" -> label("✓ 已删除该规则", "✓ Rule deleted")
                        "test_event_rule" -> {
                            val matched = rawOut.trim().equals("true", ignoreCase = true)
                            if (matched) label("✓ 模拟测试结果：匹配成功，满足触发条件 (true)", "✓ Test result: Matched (true)")
                            else label("模拟测试结果：未满足触发条件 (false)", "Test result: Not matched (false)")
                        }
                        else -> rawOut
                    }
                }
                rows=withContext(Dispatchers.IO){EventsV2.list(c)}
            }catch(e:CancellationException){throw e}
            catch(e:Exception){status="Error: "+e.message}
        }
    }
    LaunchedEffect(Unit){
        draft = buildRuleJson().toString(2)
        perform()
    }
    Column(Modifier.fillMaxWidth(),verticalArrangement=Arrangement.spacedBy(10.dp)) {
        Text(label("事件自动化 · 满足条件时自动唤起 E2Bot 在后台执行任务（新规则默认停用，确认无误后点击「授权启用」）。","Event Automation · Automatically submits tasks to E2Bot when conditions match (saved disabled by default)."))
        if(!E2NotificationService.isAccessGranted(c)) {
            OutlinedButton(modifier = btnMin, onClick={E2NotificationService.openAccessSettings(c)}){
                Text(label("授权通知读取权限","Grant notification access"))
            }
        }

        Text(
            text = if (editingId.isBlank()) label("1. 选择触发事件", "1. Trigger Event")
            else label("1. 编辑规则 #$editingId · 触发事件", "1. Edit Rule #$editingId · Trigger"),
            style = MaterialTheme.typography.titleSmall
        )
        val typeLabels = listOf(
            "NOTIFICATION" to label("通知", "Notification"),
            "TIME" to label("定时", "Time"),
            "BATTERY" to label("电量", "Battery"),
            "CHARGING" to label("充电", "Charging"),
            "NETWORK" to label("网络", "Network"),
            "APPLICATION" to label("应用切换", "App"),
            "WEB_CHANGE" to label("网页变更", "Webpage"),
            "FILE" to label("文件生成", "File")
        ).filter { it.first in EventMatcher.types }
        SettingsActions {
            for ((tKey, tName) in typeLabels) {
                if (ruleType == tKey) {
                    Button(modifier = btnMin, onClick = {
                        ruleType = tKey
                        if (tKey == "BATTERY" && condOp == "CONTAINS") { condOp = "LESS_THAN"; condValue = "20" }
                        draft = buildRuleJson().toString(2)
                    }) { Text("$tName ✓") }
                } else {
                    OutlinedButton(modifier = btnMin, onClick = {
                        ruleType = tKey
                        if (tKey == "BATTERY" && condOp == "CONTAINS") { condOp = "LESS_THAN"; condValue = "20" }
                        draft = buildRuleJson().toString(2)
                    }) { Text(tName) }
                }
            }
        }

        if (ruleType == "TIME") {
            OutlinedTextField(
                value = timeValue,
                onValueChange = { timeValue = it.trim(); draft = buildRuleJson().toString(2) },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                label = { Text(label("2. 每日触发时间 (HH:mm)", "2. Trigger time (HH:mm)")) },
                placeholder = { Text("08:30") }
            )
        } else {
            Text(label("2. 匹配条件（留空代表任意匹配）", "2. Match condition (blank = any)"), style = MaterialTheme.typography.titleSmall)
            val ops = if (ruleType == "BATTERY") {
                listOf("LESS_THAN" to "<", "GREATER_THAN" to ">", "EQUALS" to "=")
            } else {
                listOf(
                    "CONTAINS" to label("包含", "Contains"),
                    "EQUALS" to label("等于", "Equals"),
                    "REGEX" to label("正则", "Regex")
                )
            }
            SettingsActions {
                for ((opKey, opName) in ops) {
                    if (condOp == opKey) {
                        Button(modifier = btnMin, onClick = { condOp = opKey; draft = buildRuleJson().toString(2) }) { Text("$opName ✓") }
                    } else {
                        OutlinedButton(modifier = btnMin, onClick = { condOp = opKey; draft = buildRuleJson().toString(2) }) { Text(opName) }
                    }
                }
            }
            OutlinedTextField(
                value = condValue,
                onValueChange = { condValue = it; draft = buildRuleJson().toString(2) },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                label = {
                    Text(
                        if (ruleType == "BATTERY") label("电量百分比阈值 (如 20)", "Battery % (e.g. 20)")
                        else label("匹配关键词（如：取件码 / 账单）", "Keyword (e.g. pickup code)")
                    )
                }
            )
        }

        OutlinedTextField(
            value = actionPrompt,
            onValueChange = { actionPrompt = it; draft = buildRuleJson().toString(2) },
            modifier = Modifier.fillMaxWidth(),
            minLines = 2,
            maxLines = 5,
            label = { Text(label("3. 自动交给 E2Bot 的任务指令", "3. E2Bot task instruction")) }
        )
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
            if (ruleType == "NOTIFICATION") {
                OutlinedButton(modifier = btnMin, onClick = {
                    if ("{code}" !in actionPrompt) {
                        actionPrompt = "$actionPrompt {code}".trim()
                        draft = buildRuleJson().toString(2)
                    }
                }) { Text(label("+ 取件/验证码 {code}", "+ {code}")) }
            }
            OutlinedTextField(
                value = cooldownSec,
                onValueChange = { cooldownSec = it.filter(Char::isDigit); draft = buildRuleJson().toString(2) },
                modifier = Modifier.weight(1f),
                singleLine = true,
                label = { Text(label("冷却秒数", "Cooldown (s)")) }
            )
        }

        TextButton(modifier = btnMin, onClick = {
            if (!showAdvancedJson) draft = buildRuleJson().toString(2)
            showAdvancedJson = !showAdvancedJson
        }) {
            Text(if (showAdvancedJson) label("收起高级 JSON", "Hide raw JSON") else label("高级 JSON 模式", "Raw JSON mode"))
        }

        if (showAdvancedJson) {
            OutlinedTextField(draft,{draft=it},modifier=Modifier.fillMaxWidth(),minLines=4,maxLines=9,
                label={Text(label("规则 JSON","Rule JSON"))})
        }

        SettingsActions {
            Button(modifier = btnMin, onClick={
                val payload = if (showAdvancedJson) draft else buildRuleJson().toString()
                val opName = if (runCatching { JSONObject(payload).optString("id").isNotBlank() }.getOrDefault(false))
                    "update_event_rule" else "create_event_rule"
                perform(opName, payload)
                editingId = ""
            }){Text(label("保存规则","Save rule"))}
            OutlinedButton(modifier = btnMin, onClick={
                editingId = ""
                ruleType = "NOTIFICATION"
                condOp = "CONTAINS"
                condValue = ""
                actionPrompt = ""
                cooldownSec = "60"
                draft = buildRuleJson().toString(2)
            }){Text(label("清空新建","New"))}
            TextButton(modifier = btnMin, onClick={perform()}){Text(label("刷新","Refresh"))}
        }

        OutlinedTextField(sample,{sample=it},modifier=Modifier.fillMaxWidth(),singleLine = true, label={Text(label("模拟测试文本","Test input"))})
        if(status.isNotBlank()) Text(status.take(500),style=MaterialTheme.typography.bodySmall)
        rows.forEach { r ->
            val data=JSONObject(r.toString())
            listOf("history","recent","last","lastMatch","streak","lastResult","runs","completed","failed").forEach { data.remove(it) }
            HorizontalDivider()
            val condSummary = data.optJSONObject("condition")?.let { "${it.optString("op")}(${it.optString("value")})" } ?: data.optString("time")
            Text(data.optString("type") + (if (condSummary.isNotBlank()) " · $condSummary" else ""), style = MaterialTheme.typography.titleSmall)
            Text("→ "+data.optString("action"))
            Text(label("冷却 ","Cooldown ")+data.optInt("cooldown",60)+"s · "+
                label("触发/完成/失败 ","Runs/OK/Fail ")+listOf("runs","completed","failed").joinToString("/"){r.optInt(it).toString()},
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if(r.has("last")) Text(java.util.Date(r.getLong("last")).toString(), style = MaterialTheme.typography.bodySmall)
            SettingsActions {
                val enabled=r.optBoolean("enabled")
                TextButton(modifier = btnMin, onClick={perform(if(enabled)"disable_event_rule" else "enable_event_rule",data.toString())}){Text(if(enabled)label("暂停","Pause") else label("授权启用","Enable"))}
                TextButton(modifier = btnMin, onClick={loadIntoVisualBuilder(data)}){Text(label("编辑","Edit"))}
                TextButton(modifier = btnMin, onClick={
                    val cleanBattery = sample.trim().removeSuffix("%").trim()
                    val testPayload = JSONObject(data.toString())
                        .put("text", sample)
                        .put("package", sample.trim())
                        .put("battery", cleanBattery)
                        .put("charging", sample.trim())
                        .put("network", sample.trim())
                        .toString()
                    perform("test_event_rule", testPayload)
                }){Text(label("测试","Test"))}
                TextButton(modifier = btnMin, onClick={perform("delete_event_rule",data.toString())}){Text(label("删除","Delete"))}
            }
        }
    }
}
// GPT-6.3 ASTRA [E2-V2-UI] END
