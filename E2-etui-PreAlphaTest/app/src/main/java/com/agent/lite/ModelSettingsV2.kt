// GPT-6.3 ASTRA [E2-V2-MODEL]
// Module: Model Router
// Purpose: ModelSettingsV2.kt
// Change: Added
package com.agent.lite

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import kotlinx.coroutines.*
import org.json.JSONObject
import java.util.UUID

import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

// GPT-6.3 ASTRA [E2-V2-UI] BEGIN
// Purpose: Keep controls accessible at narrow widths and large font scales.
@Composable
fun ModelSettingsV2(zh:Boolean) {
    val context=LocalContext.current.applicationContext
    val scope=rememberCoroutineScope()
    var profiles by remember { mutableStateOf(ModelsV2.entries()) }
    var pin by remember { mutableStateOf(ModelsV2.pin()) }
    var edit by remember { mutableStateOf<JSONObject?>(null) }
    var key by remember { mutableStateOf("") }
    var fetchedModels by remember { mutableStateOf<List<String>>(emptyList()) }
    var status by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    val btnMin = Modifier.defaultMinSize(minWidth = 52.dp, minHeight = 48.dp)
    fun t(a:String,b:String)=if(zh) a else b
    fun update(name:String,value:Any) {
        val next=JSONObject(edit.toString()).put(name,value)
        if(name=="url") next.put("allow",false)
        edit=next
    }
    fun action(block:suspend ()->String) {
        busy=true
        scope.launch {
            try { status=block() }
            catch(e:CancellationException) { throw e }
            catch(_:Exception) { status=t("失败，请检查地址、密钥、模型和超时","Check endpoint, key, model and timeout") }
            finally { busy=false }
        }
    }
    Column(Modifier.fillMaxWidth(),verticalArrangement=Arrangement.spacedBy(10.dp)) {
        if (edit==null) {
            Text(t("默认使用主界面 API 设置；在此添加多模型后可按推理/快速/视觉角色自动路由或故障切换。","Uses primary API by default; add backup or specialized models for routing and failover."))
            TextButton(modifier = btnMin, onClick={ ModelsV2.select(""); pin="" }) { Text(t("自动路由","Auto route") + if(pin.isEmpty()) " ✓" else "") }
            for(j in listOf(JSONObject().put("id","legacy"))+profiles) {
                val id=j.getString("id")
                val old=id=="legacy"
                val h=ModelsV2.health(id)
                val name=if(old) t("主 API 设置","Primary API") else j.getString("name")+" · "+j.getString("url")
                HorizontalDivider()
                Text((if(old) name else j.getString("name"))+if(pin==id) " ✓" else "",
                    style=MaterialTheme.typography.titleSmall)
                if(!old) Text(j.getString("url"),style=MaterialTheme.typography.bodySmall,
                    color=MaterialTheme.colorScheme.onSurfaceVariant)
                Text(t("成功 ","Success ")+"${h.good}/${h.good+h.bad} · ${h.latency} ms "+
                    if(h.until>System.currentTimeMillis()) t("暂时熔断","Circuit open") else "")
                SettingsActions {
                    if(old || j.optBoolean("allow")) TextButton(modifier = btnMin, onClick={ ModelsV2.select(id); pin=id }) { Text(t("首选","Prefer")) }
                    TextButton(modifier = btnMin, enabled=!busy,onClick={
                        action {
                            val ok=withContext(Dispatchers.IO) {
                                val base=AppStorage.getShared(context).loadSettings()
                                val settings=if(old) base else ModelsV2.config(j,base)
                                val start=System.nanoTime()
                                val result=try {
                                    LlmClient().probeStream(settings,j.optInt("timeout",90))
                                } catch (e:CancellationException) { throw e }
                                catch (_:Exception) { false }
                                ModelsV2.record(id,result,(System.nanoTime()-start)/1_000_000)
                                result
                            }
                            name+if(ok) t(" 已连通"," reachable") else t(" 失败"," failed")
                        }
                    }) { Text(t("测试","Test")) }
                    if(!old) {
                        TextButton(modifier = btnMin, enabled=!busy,onClick={ edit=j; key=""; fetchedModels=emptyList(); status="" }) { Text(t("编辑","Edit")) }
                        TextButton(modifier = btnMin, enabled=!busy,onClick={
                            ModelsV2.delete(id); profiles=ModelsV2.entries(); pin=ModelsV2.pin()
                            if(edit?.optString("id")==id) { edit=null; key="" }
                        }) { Text(t("删除","Remove")) }
                    }
                }
            }
            TextButton(modifier = btnMin, enabled=!busy,onClick={
                status=""
                fetchedModels=emptyList()
                edit=JSONObject().put("id",UUID.randomUUID().toString()).put("stream",true)
                    .put("tools",true).put("FALLBACK",true).put("timeout",90)
                key=""
            }) { Text(t("添加路由模型","Add model")) }
        }
        edit?.let { j ->
            Text(if(profiles.any { it.optString("id")==j.optString("id") }) t("编辑模型","Edit model") else t("添加模型","Add model"),
                style=MaterialTheme.typography.titleMedium)
            Text(t("快捷服务商地址","Quick provider presets"), style=MaterialTheme.typography.labelMedium)
            SettingsActions {
                val presets = listOf(
                    "DeepSeek" to "https://api.deepseek.com/v1",
                    "ChatGPT" to "https://api.openai.com/v1",
                    "Gemini" to "https://generativelanguage.googleapis.com/v1beta/openai",
                    "Claude" to "https://api.anthropic.com/v1"
                )
                for ((label, presetUrl) in presets) {
                    OutlinedButton(modifier = btnMin, enabled = !busy, onClick = { update("url", presetUrl) }) {
                        Text(label)
                    }
                }
            }
            OutlinedTextField(j.optString("url"),{ update("url",it.trim()) },modifier=Modifier.fillMaxWidth(),label={Text("HTTPS Base URL")},singleLine=true,enabled=!busy)
            OutlinedTextField(key,{key=it},modifier=Modifier.fillMaxWidth(),label={Text("API Key")},
                supportingText={Text(t("地址未变时，留空可保留已存密钥。","Leave blank to keep saved key for same URL."))},
                singleLine=true,visualTransformation=PasswordVisualTransformation(),enabled=!busy)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                OutlinedTextField(j.optString("name"),{ update("name",it.trim()) },modifier=Modifier.weight(1f),label={Text(t("模型 ID","Model ID"))},singleLine=true,enabled=!busy)
                OutlinedButton(modifier = btnMin, enabled = !busy && j.optString("url").isNotBlank(), onClick = {
                    action {
                        val base = withContext(Dispatchers.IO) { AppStorage.getShared(context).loadSettings() }
                        val tempSettings = if (key.isNotBlank()) {
                            base.copy(baseUrl = j.optString("url"), apiKey = key.trim(), modelName = j.optString("name"))
                        } else {
                            ModelsV2.config(j, base).copy(baseUrl = j.optString("url"))
                        }
                        val verify = withContext(Dispatchers.IO) { LlmClient().verifyConnection(tempSettings) }
                        fetchedModels = verify.remoteModels.take(24)
                        if (fetchedModels.isNotEmpty() && j.optString("name").isBlank()) {
                            update("name", fetchedModels.first())
                        }
                        if (fetchedModels.isNotEmpty()) t("已拉取 ${fetchedModels.size} 个模型，点击下方选择","Fetched ${fetchedModels.size} models")
                        else verify.message
                    }
                }) { Text(t("拉取","Fetch")) }
            }
            if (fetchedModels.isNotEmpty()) {
                SettingsActions {
                    for (m in fetchedModels) {
                        OutlinedButton(modifier = btnMin, onClick = { update("name", m) }) { Text(m) }
                    }
                }
            }
            OutlinedTextField(j.optString("timeout","90"),{ update("timeout",it.trim()) },modifier=Modifier.fillMaxWidth(),label={Text(t("读取超时（秒）","Read timeout (s)"))},singleLine=true,enabled=!busy)
            val roles=listOf("PRIMARY" to t("主模型","Primary"),"FALLBACK" to t("备用","Fallback"),
                "REASONING" to t("推理","Reasoning"),"FAST" to t("快速","Fast"),"VISION" to t("视觉","Vision"))
            val flags=listOf("stream" to t("流式","Streaming"),"tools" to t("工具调用","Tools"),"json" to "JSON")
            for ((title,options) in listOf(t("模型角色","Roles") to roles,t("支持能力","Capabilities") to flags)) {
                Text(title,style=MaterialTheme.typography.titleSmall)
                SettingsActions {
                    for((k,label) in options) FilterChip(modifier = btnMin, selected=j.optBoolean(k),enabled=!busy,
                        onClick={update(k,!j.optBoolean(k))},label={Text(label)})
                }
            }
            HorizontalDivider()
            Row(Modifier.fillMaxWidth().heightIn(min = 48.dp),verticalAlignment=androidx.compose.ui.Alignment.CenterVertically) {
                Checkbox(j.optBoolean("allow"),{update("allow",it)},modifier = btnMin, enabled=!busy)
                Text(t("授权向该服务发送完整请求，包括历史和工具结果",
                    "Authorize full requests including history and tool results"),Modifier.weight(1f))
            }
            SettingsActions {
                Button(modifier = btnMin, enabled=!busy,onClick={
                    action {
                        val secret=key
                        withContext(Dispatchers.IO) { ModelsV2.save(j,secret) }
                        profiles=ModelsV2.entries(); pin=ModelsV2.pin(); edit=null; key=""; fetchedModels=emptyList()
                        t("已保存","Saved")
                    }
                }) { Text(t("保存","Save")) }
                TextButton(modifier = btnMin, enabled=!busy,onClick={edit=null;key="";fetchedModels=emptyList()}) { Text(t("取消","Cancel")) }
            }
        }
        if(busy) LinearProgressIndicator(Modifier.fillMaxWidth()) else if(status.isNotBlank()) Text(status)
    }
}
// GPT-6.3 ASTRA [E2-V2-UI] END
