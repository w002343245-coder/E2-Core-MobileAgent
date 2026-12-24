// GPT-6.3 ASTRA [E2-V2-SKILL]
// Module: Skill Engine
// Purpose: Local declarative skill packages
// Change: Added
package com.agent.lite

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract as Docs
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.*
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import com.e2core.skill.*
import kotlinx.coroutines.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import java.io.*

private fun Context.readSkill(uri:Uri,tree:Boolean):Map<String,ByteArray> {
    var left = 5*1024*1024
    fun read(u:Uri):ByteArray = contentResolver.openInputStream(u)!!.use { input ->
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        while(true) {
            val n = input.read(buf)
            if(n<0) break
            left -= n
            require(left>=0)
            out.write(buf,0,n)
        }
        out.toByteArray()
    }
    if(!tree) {
        val bytes = read(uri)
        return if(bytes.take(2)==listOf<Byte>(80,75)) Packages.read(bytes.inputStream()) else mapOf("SKILL.md" to bytes)
    }
    val data = mutableMapOf<String,ByteArray>()
    var count = 0
    fun walk(id:String,prefix:String) {
        val projection = arrayOf(Docs.Document.COLUMN_DOCUMENT_ID,Docs.Document.COLUMN_DISPLAY_NAME,Docs.Document.COLUMN_MIME_TYPE)
        contentResolver.query(Docs.buildChildDocumentsUriUsingTree(uri,id),projection,null,null,null)!!.use {
            while(it.moveToNext()) {
                require(++count<=128)
                val child = it.getString(0)
                val name = it.getString(1)
                require(name !in listOf("",".","..") && '/' !in name && '\\' !in name)
                if(it.getString(2)==Docs.Document.MIME_TYPE_DIR) walk(child,prefix+name+"/")
                else data[prefix+name]=read(Docs.buildDocumentUriUsingTree(uri,child))
            }
        }
    }
    walk(Docs.getTreeDocumentId(uri),"")
    return data
}


// GPT-6.3 ASTRA [E2-V2-UI] BEGIN
// Purpose: Keep controls accessible at narrow widths and large font scales.
@Composable
fun SkillSettingsV2(zh:Boolean,taskId:Long=0L) {
    val c = LocalContext.current
    val scope = rememberCoroutineScope()
    val api = SkillsV2
    var edit by remember(taskId) { mutableStateOf("") }
    var customName by remember(taskId) { mutableStateOf(if (taskId > 0) "task-$taskId" else "") }
    var customDesc by remember(taskId) { mutableStateOf("") }
    var source by remember(taskId) { mutableStateOf<Map<String,ByteArray>>(emptyMap()) }
    var rows by remember { mutableStateOf<List<Triple<Skill,String,Boolean>>>(emptyList()) }
    var message by remember { mutableStateOf("") }
    var exporting by remember { mutableStateOf("") }
    var deleting by remember { mutableStateOf("") }
    val btnMin = Modifier.defaultMinSize(minWidth = 52.dp, minHeight = 48.dp)
    fun label(a:String,b:String) = if(zh) a else b
    fun action(block:()->Unit) {
        scope.launch {
            try {
                message = ""
                rows = withContext(Dispatchers.IO) {
                    block()
                    api.list(c).map { Triple(it,api.summary(c,it),api.enabled(c,it.name)) }
                }
            } catch(e:CancellationException) { throw e }
              catch(e:Exception) { message = e.message ?: e.javaClass.simpleName }
        }
    }
    fun preview(data:Map<String,ByteArray>) {
        Skill.parse(data)
        source=data
        edit=data.getValue("SKILL.md").decodeToString()
    }
    val open = rememberLauncherForActivityResult(OpenDocument()) { uri -> if(uri!=null) action { preview(c.readSkill(uri,false)) } }
    val tree = rememberLauncherForActivityResult(OpenDocumentTree()) { uri -> if(uri!=null) action { preview(c.readSkill(uri,true)) } }
    val save = rememberLauncherForActivityResult(CreateDocument("application/zip")) { uri ->
        if(uri!=null) action { Packages.write(api.files(c,exporting),c.contentResolver.openOutputStream(uri)!!) }
    }
    LaunchedEffect(taskId) { if(taskId==0L) action {} }
    Column(Modifier.fillMaxWidth(),verticalArrangement=Arrangement.spacedBy(10.dp)) {
        if(taskId>0) {
            OutlinedTextField(
                value = customName,
                onValueChange = { customName = it },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                label = { Text(label("技能名称（唯一标识）", "Skill name (unique slug)")) }
            )
            OutlinedTextField(
                value = customDesc,
                onValueChange = { customDesc = it },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                label = { Text(label("技能用途描述（可选）", "Skill description (optional)")) }
            )
            Button(modifier = btnMin, onClick={ action { source=emptyMap(); edit=api.preview(c,taskId,customName,customDesc) } }) {
                Text(label("从当前已核验任务生成技能模板","Generate skill from verified task"))
            }
        }
        else {
            Text(label("本地技能包 · 支持导入 SKILL.md / ZIP 或目录，保存后可按场景由 Agent 自动检索复用。","Local Skills · Import SKILL.md / ZIP or folder for reusable declarative workflows."))
            SettingsActions {
                OutlinedButton(modifier = btnMin, onClick={ open.launch(arrayOf("*/*")) }) { Text(label("导入 MD/ZIP","Import MD/ZIP")) }
                OutlinedButton(modifier = btnMin, onClick={ tree.launch(null) }) { Text(label("导入目录","Folder")) }
                OutlinedButton(modifier = btnMin, onClick={ source=emptyMap();edit=Skill.generate(emptyList()) }) { Text(label("新建模板","New")) }
            }
        }
        if(message.isNotEmpty()) Text(message)
        if(edit.isNotEmpty() || source.isNotEmpty()) {
            Text(label("预览 · 同名保存新版本，默认禁用","Preview · Saving adds a disabled version"))
            if(source.isNotEmpty()) Text(source.keys.joinToString(),style=MaterialTheme.typography.bodySmall)
            OutlinedTextField(modifier=Modifier.fillMaxWidth(),minLines=5,value=edit,onValueChange={edit=it},maxLines=10)
            SettingsActions {
                Button(modifier = btnMin, onClick={ action { api.save(c,source+("SKILL.md" to edit.encodeToByteArray())); edit=""; source=emptyMap() } }) { Text(label("保存","Save")) }
                TextButton(modifier = btnMin, onClick={edit="";source=emptyMap()}) { Text(label("取消","Cancel")) }
            }
        }
        if(taskId==0L) rows.forEach { (s,summary,on) ->
            val id = s.name
            HorizontalDivider()
            Text(id,style=MaterialTheme.typography.titleMedium)
            Text(summary.removePrefix(id).trimStart())
            if(s.partial) Text(label("部分兼容 · 仅加载文档","Partial support · documents only"))
            SettingsActions {
                TextButton(modifier = btnMin, onClick={action { api.toggle(c,id) }}) { Text(if(on) label("停用","Disable") else label("启用","Enable")) }
                TextButton(modifier = btnMin, onClick={action { preview(api.files(c,id)) }}) { Text(label("编辑","Edit")) }
                TextButton(modifier = btnMin, onClick={exporting=id;save.launch("$id.zip")}) { Text(label("导出","Export")) }
                TextButton(modifier = btnMin, onClick={action { api.remove(c,id,true) }}) { Text(label("回退","Rollback")) }
                TextButton(modifier = btnMin, onClick={if(deleting==id) action { api.remove(c,id,false); deleting="" } else deleting=id}) {
                    Text(if(deleting==id) label("确认删除全部版本","Confirm delete all") else label("删除","Delete"))
                }
            }
        }
    }
}
// GPT-6.3 ASTRA [E2-V2-UI] END
