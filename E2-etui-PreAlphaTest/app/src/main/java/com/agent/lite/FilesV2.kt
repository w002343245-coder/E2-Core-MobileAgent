// GPT-6.3 ASTRA [E2-V2-UI]
// Module: Workspace
// Purpose: FilesV2 task artifact support
// Change: Added
package com.agent.lite

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.provider.OpenableColumns
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import com.e2core.workspace.Workspace
import kotlinx.coroutines.*

private fun formatFileBytes(bytes: Long): String = when {
    bytes >= 1024L * 1024L -> "%.2f MB".format(java.util.Locale.US, bytes / (1024.0 * 1024.0))
    bytes >= 1024L -> "%.1f KB".format(java.util.Locale.US, bytes / 1024.0)
    else -> "$bytes B"
}

private fun isPreviewableTextFile(path: String): Boolean =
    path.substringAfterLast('.', "").lowercase() in setOf("md", "txt", "csv", "json", "html", "log", "jsonl", "xml")

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun FilesV2(zh: Boolean, taskId: Long) = key(taskId) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var paths by remember { mutableStateOf(emptyList<Pair<String,Long>>()) }
    var selected by rememberSaveable { mutableStateOf("") }
    var deleting by remember { mutableStateOf<String?>(null) }
    var previewing by remember { mutableStateOf<Pair<String, String>?>(null) }
    var refresh by remember { mutableIntStateOf(0) }
    var requests by remember { mutableStateOf<Map<String,String>>(emptyMap()) }
    fun handle(block: suspend (Workspace) -> Unit) {
        scope.launch {
            try {
                val workspace = withContext(Dispatchers.IO) { Workspace(context.filesDir, WorkspaceV2.scopeName(taskId)) }
                block(workspace)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { Toast.makeText(context,e.message,Toast.LENGTH_LONG).show() }
        }
    }
    LaunchedEffect(refresh) {
        handle { w ->
            requests = withContext(Dispatchers.IO) { V2Store(context).list("file_request",taskId) }
            paths = withContext(Dispatchers.IO) { w.list().map { it to w.existing(it).length() } }
        }
    }
    fun dismiss(path: String) {
        handle {
            withContext(Dispatchers.IO) { V2Store(context).put("file_request",taskId,path,"") }
            refresh++
        }
    }
    val export = rememberLauncherForActivityResult(CreateDocument("*/*")) { uri ->
        if (uri != null) handle { w ->
            withContext(Dispatchers.IO) {
                checkNotNull(context.contentResolver.openOutputStream(uri,"wt")).use { out ->
                    w.existing(selected).inputStream().use { it.copyTo(out) }
                }
            }
            Toast.makeText(context,if (zh) "已导出" else "Exported",Toast.LENGTH_SHORT).show()
            if (requests[selected] == "file_export") dismiss(selected)
        }
    }
    val picker = rememberLauncherForActivityResult(OpenDocument()) { uri ->
        if (uri != null) handle { w ->
            withContext(Dispatchers.IO) {
                val resolver = context.contentResolver
                val title = resolver.query(uri,arrayOf(OpenableColumns.DISPLAY_NAME),null,null,null)?.use {
                    if (it.moveToFirst()) it.getString(0) else null
                } ?: "input.bin"
                require('/' !in title)
                w.write("input/$title") { out -> checkNotNull(resolver.openInputStream(uri)).use { it.copyTo(out) } }
                EventsV2.emit(context,"FILE","input/$title")
            }
            refresh++
        }
    }
    fun open(path: String, share: Boolean) = handle { w ->
        val uri = withContext(Dispatchers.IO) {
            FileProvider.getUriForFile(context,context.packageName+".workspace",w.existing(path))
        }
        val intent = if (share) Intent(Intent.ACTION_SEND).setType(artifactMime(path)).putExtra(Intent.EXTRA_STREAM,uri)
            else Intent(Intent.ACTION_VIEW).setDataAndType(uri,artifactMime(path))
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        context.startActivity(Intent.createChooser(intent,path))
        if (share && requests[path] == "file_share") dismiss(path)
    }
    fun preview(path: String) = handle { w ->
        val text = withContext(Dispatchers.IO) { w.read(path, 0L, 16384) }
        previewing = path to text
    }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick={ refresh++ }) { Text(if (zh) "工作区文件 (${paths.size}) · 刷新" else "Files (${paths.size}) · Refresh") }
            TextButton(onClick={ picker.launch(arrayOf("*/*")) }) { Text(if (zh) "导入文件" else "Import") }
        }
        if (paths.isEmpty()) {
            Text(
                text = if (zh) "暂无生成或导入的工作区文件" else "No workspace files yet",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        paths.forEach { (path,size) ->
            HorizontalDivider(thickness = 0.5.dp, color = MaterialTheme.colorScheme.outlineVariant)
            Text("$path · ${formatFileBytes(size)}", fontWeight = FontWeight.Medium, fontSize = 13.5.sp)
            requests[path]?.takeIf { it.isNotBlank() }?.let { action ->
                val label = when (action) {
                    "file_share" -> if (zh) "分享该文件" else "Share file"
                    "file_delete" -> if (zh) "删除该文件" else "Delete file"
                    else -> if (zh) "导出该文件" else "Export file"
                }
                Surface(
                    color = MaterialTheme.colorScheme.primaryContainer,
                    shape = RoundedCornerShape(8.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = if (zh) "待确认请求：$label" else "Pending: $label",
                            fontSize = 12.5.sp,
                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                            modifier = Modifier.weight(1f)
                        )
                        TextButton(onClick = {
                            when (action) {
                                "file_share" -> open(path, true)
                                "file_delete" -> deleting = path
                                else -> { selected = path; export.launch(path.substringAfterLast('/')) }
                            }
                        }) { Text(if (zh) "立即执行" else "Approve") }
                        TextButton(onClick = { dismiss(path) }) { Text(if (zh) "忽略" else "Dismiss") }
                    }
                }
            }
            FlowRow {
                if (isPreviewableTextFile(path)) {
                    TextButton(onClick = { preview(path) }) { Text(if (zh) "预览" else "Preview") }
                }
                TextButton(onClick={ open(path,false) }) { Text(if (zh) "打开" else "Open") }
                TextButton(onClick={ selected = path; export.launch(path.substringAfterLast('/')) }) { Text(if (zh) "导出" else "Export") }
                TextButton(onClick={ open(path,true) }) { Text(if (zh) "分享" else "Share") }
                TextButton(onClick={ deleting = path }) { Text(if (zh) "删除" else "Delete") }
            }
        }
        previewing?.let { (path, content) ->
            AlertDialog(
                onDismissRequest = { previewing = null },
                title = { Text(path.substringAfterLast('/'), fontSize = 16.sp, fontWeight = FontWeight.SemiBold) },
                text = {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 380.dp)
                            .verticalScroll(rememberScrollState())
                    ) {
                        Text(content, fontSize = 12.5.sp, lineHeight = 18.sp, fontFamily = FontFamily.Monospace)
                    }
                },
                confirmButton = {
                    TextButton(onClick = {
                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                        cm?.setPrimaryClip(ClipData.newPlainText(path, content))
                        Toast.makeText(context, if (zh) "已复制内容" else "Copied", Toast.LENGTH_SHORT).show()
                    }) { Text(if (zh) "复制" else "Copy") }
                },
                dismissButton = {
                    TextButton(onClick = { previewing = null }) { Text(if (zh) "关闭" else "Close") }
                }
            )
        }
        deleting?.let { path ->
            AlertDialog(onDismissRequest={ deleting=null },text={ Text(path) },
                confirmButton={ TextButton(onClick={
                    deleting=null
                    handle { w ->
                        withContext(Dispatchers.IO) {
                            w.remove(path)
                            V2Store(context).put("file_request",taskId,path,"")
                            EventsV2.emit(context,"FILE",path)
                        }
                        refresh++
                    }
                }) { Text(if (zh) "确认删除" else "Delete file") } },
                dismissButton={ TextButton(onClick={ deleting=null }) { Text(if (zh) "取消" else "Cancel") } })
        }
    }
}
