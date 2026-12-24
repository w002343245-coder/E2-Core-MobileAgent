// GPT-6.3 ASTRA [E2-V2-WEB]
// Module: Web Intelligence
// Purpose: Configure and test provider
// Change: Added
package com.agent.lite

import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import com.e2core.web.*
import kotlinx.coroutines.*
import org.json.JSONObject

import androidx.compose.ui.Modifier
import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.*

// GPT-6.3 ASTRA [E2-V2-UI] BEGIN
// Purpose: Keep controls accessible at narrow widths and large font scales.
@Composable
fun WebSettingsV2(zh:Boolean) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val prefs = remember { WebV2.prefs(context) }
    var endpoint by remember { mutableStateOf(prefs.getString("endpoint","").orEmpty()) }
    var apiKey by remember { mutableStateOf(prefs.getString("apiKey","").orEmpty()) }
    var allowLan by remember { mutableStateOf(prefs.getBoolean("allowLan", false)) }
    var mode by remember {
        val saved = prefs.getString("mode", "").orEmpty()
        val initial = when {
            saved in setOf("public", "tavily", "brave", "searxng") -> saved
            prefs.getString("endpoint", "").orEmpty().isNotBlank() -> "searxng"
            else -> "public"
        }
        mutableStateOf(initial)
    }
    var message by remember { mutableStateOf("") }
    var urls by remember { mutableStateOf(WebV2.monitors(context)) }
    var enabled by remember { mutableStateOf(WebV2.enabled(context)) }
    val btnMin = Modifier.defaultMinSize(minWidth = 56.dp, minHeight = 48.dp)

    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(Modifier.fillMaxWidth().heightIn(min=48.dp)
            .toggleable(value=enabled,role=Role.Switch,onValueChange={ WebV2.enable(context,it); enabled=it }),
            verticalAlignment=androidx.compose.ui.Alignment.CenterVertically) {
            Text(if(zh) "允许联网搜索与抓取" else "Web access",Modifier.weight(1f),style=MaterialTheme.typography.titleMedium)
            Switch(checked=enabled,onCheckedChange=null)
        }
        Text(if(zh) "开启后即可直接联网搜索、并行调研、读取公开网页、下载文件与监控变更（默认免配置开箱即用）。" else "Enable out-of-the-box web search, parallel research, page extraction, downloads and change monitoring.")
        HorizontalDivider()

        Text(if(zh) "搜索引擎模式" else "Search provider", style=MaterialTheme.typography.titleSmall)
        val modes = listOf(
            "public" to if(zh) "免配置公共搜索" else "Zero-config Public",
            "tavily" to "Tavily API",
            "brave" to "Brave API",
            "searxng" to "SearXNG"
        )
        SettingsActions {
            for ((id, title) in modes) {
                if (mode == id) {
                    Button(modifier = btnMin, onClick = {
                        mode = id
                        prefs.edit().putString("mode", id).apply()
                        message = ""
                    }) { Text("$title ✓") }
                } else {
                    OutlinedButton(modifier = btnMin, onClick = {
                        mode = id
                        prefs.edit().putString("mode", id).apply()
                        message = ""
                    }) { Text(title) }
                }
            }
        }

        when (mode) {
            "public" -> {
                Text(
                    if (zh) "✓ 默认内置公共检索通道（DuckDuckGo + Bing 自动容灾），无需填写任何服务器地址或密钥。"
                    else "✓ Built-in public search (DuckDuckGo + Bing fallback). No server URL or API key required.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            "tavily", "brave" -> {
                OutlinedTextField(
                    value = apiKey,
                    onValueChange = { apiKey = it.trim() },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    label = { Text(if (mode == "tavily") "Tavily API Key (tvly-...)" else "Brave Search API Key") }
                )
            }
            "searxng" -> {
                OutlinedTextField(
                    value = endpoint,
                    onValueChange = { endpoint = it.trim() },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    label = { Text(if (zh) "SearXNG /search 地址" else "SearXNG /search URL") },
                    placeholder = { Text(if (allowLan) "http://192.168.1.x:8080/search" else "https://.../search") }
                )
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 48.dp)
                        .toggleable(value = allowLan, role = Role.Switch, onValueChange = {
                            allowLan = it
                            prefs.edit().putBoolean("allowLan", it).apply()
                        }),
                    verticalAlignment = androidx.compose.ui.Alignment.CenterVertically
                ) {
                    Text(if (zh) "允许局域网自建 HTTP SearXNG" else "Allow LAN HTTP SearXNG", Modifier.weight(1f))
                    Switch(checked = allowLan, onCheckedChange = null)
                }
            }
        }

        Button(modifier = Modifier.fillMaxWidth().defaultMinSize(minHeight = 48.dp), onClick = {
            scope.launch {
                message = try {
                    prefs.edit()
                        .putString("mode", mode)
                        .putString("endpoint", endpoint)
                        .putString("apiKey", apiKey)
                        .putBoolean("allowLan", allowLan)
                        .commit()
                    if (enabled) {
                        val count = withContext(Dispatchers.IO) {
                            WebV2.searchProvider(context).search("Android", false).length()
                        }
                        if (zh) "✓ 已保存并测试成功（返回 $count 条结果）" else "✓ Saved & verified ($count results)"
                    } else {
                        if (zh) "✓ 配置已保存（开启上方联网开关后生效）" else "✓ Saved (turn on Web access above to use)"
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    "Error: " + WebV2.failure(e)
                }
            }
        }) {
            Text(if (zh) (if (enabled) "测试并保存搜索配置" else "保存搜索配置") else (if (enabled) "Test & save" else "Save"))
        }

        if(message.isNotBlank()) Text(message)
        urls.forEach { url ->
            HorizontalDivider()
            Text(url)
            TextButton(modifier = btnMin, onClick={ scope.launch {
                message = WebV2.run(context,0,"web_monitor",JSONObject().put("url",url).put("remove",true))
                urls = WebV2.monitors(context)
            } }) { Text(if(zh) "停止监控" else "Stop monitoring") }
        }
    }
}
// GPT-6.3 ASTRA [E2-V2-UI] END
