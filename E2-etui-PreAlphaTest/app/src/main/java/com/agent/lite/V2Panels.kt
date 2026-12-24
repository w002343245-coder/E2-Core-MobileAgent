// GPT-6.3 ASTRA [E2-V2-UI]
// Module: UI
// Purpose: Settings and per-task details
// Change: Added
package com.agent.lite

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.runtime.saveable.rememberSaveable

@Composable
private fun Panel(title:String,body:@Composable ()->Unit) {
    var open by remember(title) { mutableStateOf(false) }
    TextButton(onClick={open=true}) { Text(title) }
    if(open) AlertDialog(onDismissRequest={open=false},title={Text(title)},
        text={Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) { body() }},
        confirmButton={TextButton(onClick={open=false}) {Text("OK")}})
}

// GPT-6.3 ASTRA [E2-V2-UI] BEGIN
// Purpose: Adaptive settings grid and width-bounded, keyboard-aware editors.
@Composable
internal fun V2Settings(zh:Boolean) {
    var selected by rememberSaveable { mutableIntStateOf(-1) }
    val titles = if (zh) listOf("模型管理", "网页搜索", "自动化", "技能管理")
        else listOf("Models", "Web search", "Automation", "Skills")
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val columns = if (maxWidth.value >= 288f * LocalDensity.current.fontScale) 2 else 1
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            titles.indices.chunked(columns).forEach { group ->
                Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    group.forEach { index ->
                        Surface(onClick = { selected = index },
                            modifier = Modifier.weight(1f).fillMaxHeight(),
                            shape = RoundedCornerShape(10.dp),
                            color = MaterialTheme.colorScheme.surfaceContainer) {
                            Row(Modifier.heightIn(min=50.dp).padding(horizontal=12.dp, vertical=8.dp),
                                verticalAlignment = Alignment.CenterVertically) {
                                Text(titles[index], Modifier.weight(1f), style=MaterialTheme.typography.titleSmall)
                                Icon(Icons.AutoMirrored.Filled.ArrowForward, null,
                                    Modifier.size(16.dp), tint=MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                }
            }
        }
    }
    if (selected in titles.indices) {
        SettingsDialogV2(titles[selected],zh,{selected = -1}) {
            when(selected) {
                0 -> ModelSettingsV2(zh)
                1 -> WebSettingsV2(zh)
                2 -> AutomationV2(zh)
                3 -> SkillSettingsV2(zh)
            }
        }
    }
}

@Composable
internal fun SettingsDialogV2(title:String,zh:Boolean,close:()->Unit,content:@Composable ()->Unit) {
    Dialog(onDismissRequest=close, properties=DialogProperties(usePlatformDefaultWidth=false)) {
        Box(Modifier.fillMaxWidth().safeDrawingPadding().imePadding().padding(horizontal=12.dp,vertical=8.dp),
            contentAlignment=Alignment.Center) {
            Surface(Modifier.widthIn(max=560.dp).fillMaxWidth(), shape=RoundedCornerShape(20.dp),
                color=MaterialTheme.colorScheme.surface) {
                Column {
                    Row(Modifier.fillMaxWidth().padding(start=20.dp,end=8.dp,top=6.dp,bottom=6.dp),
                        verticalAlignment=Alignment.CenterVertically) {
                        Text(title,Modifier.weight(1f),style=MaterialTheme.typography.titleLarge)
                        IconButton(onClick=close,modifier=Modifier.size(48.dp)) {
                            Icon(Icons.Default.Close,if(zh) "关闭" else "Close")
                        }
                    }
                    HorizontalDivider(color=MaterialTheme.colorScheme.outlineVariant)
                    Column(Modifier.weight(1f,fill=false).fillMaxWidth()
                        .verticalScroll(rememberScrollState()).padding(horizontal=16.dp,vertical=16.dp),
                        verticalArrangement=Arrangement.spacedBy(12.dp)) {
                        ProvideTextStyle(MaterialTheme.typography.bodyMedium) { content() }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SettingsActions(content:@Composable ()->Unit) {
    FlowRow(Modifier.fillMaxWidth(), horizontalArrangement=Arrangement.spacedBy(6.dp),
        verticalArrangement=Arrangement.spacedBy(4.dp)) { content() }
}
// GPT-6.3 ASTRA [E2-V2-UI] END

@Composable
internal fun TaskDetailsV2(zh:Boolean,task:E2BotTask) {
    val c = LocalContext.current
    key(task.id) {
        val (fileCount, hasPendingReq) = produceState(0 to false, task.id, task.updatedAt) {
            value = withContext(Dispatchers.IO) {
                val count = runCatching {
                    com.e2core.workspace.Workspace(c.filesDir, WorkspaceV2.scopeName(task.id)).list().size
                }.getOrDefault(0)
                val pending = V2Store(c).list("file_request", task.id).values.any { it.isNotBlank() }
                count to pending
            }
        }.value

        if (hasPendingReq) {
            Surface(
                color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.65f),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp)
            ) {
                Column(Modifier.padding(12.dp)) {
                    Text(
                        text = if (zh) "📂 任务请求导出/分享/删除生成的文件，请在下方确认：" else "📂 File action requested by task:",
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onPrimaryContainer
                    )
                    FilesV2(zh, task.id)
                }
            }
        }

        val fileBadge = if (fileCount > 0) " ($fileCount)" else ""
        Panel(if(zh) "文件$fileBadge · 子任务 · 验证与恢复" else "Files$fileBadge · Workers · Verification") {
            val details by produceState("",task.id,task.updatedAt) {
                value = withContext(Dispatchers.IO) {
                    val store = V2Store(c)
                    val status=store.get("report",task.id,"final") ?: "UNVERIFIED"
                    val run=store.get("report",task.id,"run")
                    val evidence=store.list("evidence",task.id).filterKeys { it.startsWith("$run/") }
                    buildString {
                        appendLine(when(status) {
                            "VERIFIED" -> if(zh) "已通过当前验收条件" else "Current checks passed"
                            "PARTIAL" -> if(zh) "部分完成" else "Partially complete"
                            "FAILED" -> if(zh) "验证失败" else "Verification failed"
                            else -> if(zh) "结果未核实" else "Unverified"
                        })
                        for(raw in evidence.values.toList().takeLast(30)) {
                            val row=org.json.JSONObject(raw)
                            append(row.optString("toolName")).append(" · ").append(row.optString("status"))
                            append(" · ").append(row.optLong("executionTimeMs")).appendLine(" ms")
                            append("#").append(row.optString("toolCallId").take(24))
                            append("   SHA-256 ").appendLine(row.optString("sha256").take(12))
                        }
                        val retries=store.list("recovery",task.id)
                        if(retries.isNotEmpty()) append(retries.values.takeLastItems())
                    }
                }
            }
            Text(if(zh) "目标验证 · 工具证据 · 重试记录" else "Goal verification · Evidence · Retries")
            Text(details)
            val approx=if(task.tokenUsage.estimated) "≈" else ""
            Text((if(zh) "主模型用量（含调度） " else "Supervisor usage ")+approx+task.tokenUsage.total+" tokens")
            if(task.waitingReason.isNotBlank()) Text(task.waitingReason)
            WorkersV2(zh,task.id)
            FilesV2(zh,task.id)
            Panel(if(zh) "保存为技能" else "Save as skill") { SkillSettingsV2(zh,task.id) }
        }
    }
}

private fun Collection<String>.takeLastItems() = toList().takeLast(30).joinToString("\n").ifEmpty { "—" }
