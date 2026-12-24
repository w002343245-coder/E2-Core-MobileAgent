package com.agent.lite

import com.e2core.contracts.model.Status
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.AlarmClock
import com.agent.lite.memory.MemoryManager
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

data class McpSnapshot(
    val tools: JSONArray,
    val promptInjection: String,
    val warnings: List<String>,
    val allowedToolNames: Set<String> = emptySet()
)

class McpManager(
    private val appContext: Context,
    private val memoryManager: MemoryManager,
    private val appStorage: AppStorage? = null
) {

    private val systemTools = SystemToolsHelper(appContext)
    val screenDriverRouter = com.agent.lite.screen.ScreenDriverRouter(
        appContext = appContext,
        settingsProvider = { (appStorage ?: AppStorage.getShared(appContext)).loadSettings() }
    )
    private val uiAutomationTools = UiAutomationTools(appContext, screenDriverRouter)
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()
    private val rpcIdGen = AtomicInteger(1)

    private val mcpHttpClient = OkHttpClient.Builder()
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .writeTimeout(10, TimeUnit.SECONDS)
        .build()

    private val sseHttpClient = mcpHttpClient.newBuilder()
        .readTimeout(45, TimeUnit.SECONDS)
        .build()

    // Maps exposed OpenAI tool name -> (PluginConfig, actualRemoteToolName)
    private val remoteToolRoutes = ConcurrentHashMap<String, Pair<PluginConfig, String>>()
    // Maps exposed OpenAI tool name -> declarative local tool JSON definition
    private val localToolDefs = ConcurrentHashMap<String, JSONObject>()

    /**
     * Parses an imported local file (.json / .md / .txt) into one or more PluginConfig items.
     * Supports:
     * 1) Standard MCP config JSON: { "mcpServers": { "name": { "url": "http://..." } } }
     * 2) Declarative Local Micro-Plugin JSON: { "name": "...", "systemPrompt": "...", "tools": [...] }
     * 3) Markdown / Text Skill file (including Antigravity SKILL.md with YAML frontmatter)
     */
    fun parseLocalPluginFile(fileName: String, rawContent: String): List<PluginConfig> {
        val trimmed = rawContent.trim().removePrefix("\uFEFF")
        if (trimmed.isEmpty()) throw IllegalArgumentException("所选文件内容为空")

        val fallbackName = fileName.substringBeforeLast('.').ifBlank { "本地插件" }

        if (trimmed.startsWith("{")) {
            val root = try {
                JSONObject(trimmed)
            } catch (e: Exception) {
                throw IllegalArgumentException("JSON 格式解析错误: ${e.message}")
            }

            // Format A: Standard mcp.json / mcp_config.json ("mcpServers" or "servers")
            val serversObj = root.optJSONObject("mcpServers") ?: root.optJSONObject("servers")
            if (serversObj != null) {
                val imported = mutableListOf<PluginConfig>()
                val keys = serversObj.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    val item = serversObj.optJSONObject(key) ?: continue
                    val url = item.optCleanString("url")
                        .ifBlank { item.optCleanString("serverUrl") }
                        .ifBlank { item.optCleanString("endpoint") }
                    if (url.isNotBlank()) {
                        imported.add(
                            PluginConfig(
                                name = key,
                                sourceType = PluginSourceType.REMOTE_MCP,
                                enabled = !item.optBoolean("disabled", false),
                                url = url,
                                description = "从配置文件 $fileName 导入",
                                originFileName = fileName
                            )
                        )
                    }
                }
                if (imported.isEmpty()) {
                    throw IllegalArgumentException("检测到桌面命令行(stdio) MCP 配置，移动端请导入含 url 的 HTTP/SSE 配置或本地 JSON 插件")
                }
                return imported
            }

            // Format B: Single remote MCP JSON object { "name": "...", "url": "http://..." }
            val singleUrl = root.optCleanString("url").ifBlank { root.optCleanString("serverUrl") }
            if (singleUrl.isNotBlank() && !root.has("tools") && !root.has("systemPrompt")) {
                return listOf(
                    PluginConfig(
                        name = root.optCleanString("name").ifBlank { fallbackName },
                        sourceType = PluginSourceType.REMOTE_MCP,
                        enabled = true,
                        url = singleUrl,
                        description = root.optCleanString("description").ifBlank { "从 $fileName 导入" },
                        originFileName = fileName
                    )
                )
            }

            // Format C: Local Micro-Program JSON Plugin (prompt + declarative HTTP / Intent tools)
            val pluginName = root.optCleanString("name").ifBlank { fallbackName }
            val desc = root.optCleanString("description")
            val prompt = root.optCleanString("systemPrompt")
                .ifBlank { root.optCleanString("prompt") }
                .ifBlank { root.optCleanString("instructions") }
            val toolsArr = root.optJSONArray("tools")
            val validTools = JSONArray()
            if (toolsArr != null) {
                for (i in 0 until toolsArr.length()) {
                    val t = toolsArr.optJSONObject(i) ?: continue
                    if (t.optCleanString("name").isNotBlank()) {
                        validTools.put(t)
                    }
                }
            }
            if (prompt.isBlank() && validTools.length() == 0) {
                throw IllegalArgumentException("JSON 插件需包含 mcpServers、systemPrompt 或 tools 字段")
            }

            val autoDesc = desc.ifBlank {
                buildString {
                    if (validTools.length() > 0) append("含 ${validTools.length()} 个本地工具")
                    if (prompt.isNotBlank()) {
                        if (isNotEmpty()) append(" · ")
                        append("含系统指令")
                    }
                }
            }
            return listOf(
                PluginConfig(
                    name = pluginName,
                    sourceType = PluginSourceType.LOCAL_FILE,
                    enabled = true,
                    description = autoDesc,
                    localPrompt = prompt,
                    localToolsJson = if (validTools.length() > 0) validTools.toString() else "",
                    originFileName = fileName
                )
            )
        }

        // Format D: Markdown / Text Skill file (supports YAML frontmatter like SKILL.md)
        var parsedName = fallbackName
        var parsedDesc = "本地技能提示词 ($fileName)"
        var bodyPrompt = trimmed

        if (trimmed.startsWith("---")) {
            val secondSep = trimmed.indexOf("\n---", startIndex = 3)
            if (secondSep > 3) {
                val frontmatter = trimmed.substring(3, secondSep)
                bodyPrompt = trimmed.substring(secondSep + 4).trim()
                for (line in frontmatter.lines()) {
                    val idx = line.indexOf(':')
                    if (idx > 0) {
                        val k = line.substring(0, idx).trim().lowercase()
                        val v = line.substring(idx + 1).trim().trim('"', '\'')
                        if (k == "name" && v.isNotBlank()) parsedName = v
                        if (k == "description" && v.isNotBlank()) parsedDesc = v
                    }
                }
            }
        }

        return listOf(
            PluginConfig(
                name = parsedName,
                sourceType = PluginSourceType.LOCAL_FILE,
                enabled = true,
                description = parsedDesc,
                localPrompt = bodyPrompt.ifBlank { trimmed },
                originFileName = fileName
            )
        )
    }

    /**
     * Collects built-in Android tools + local file plugins + remote MCP tools & prompts.
     */
    suspend fun prepareSnapshot(
        settings: AppSettings,
        plugins: List<PluginConfig>
    ): McpSnapshot = withContext(Dispatchers.IO) {
        remoteToolRoutes.clear()
        localToolDefs.clear()

        val allTools = JSONArray()
        val usedNames = HashSet<String>()

        // GPT-6.3 ASTRA [E2-V2-INTEGRATION] BEGIN
        // Purpose: Integrate V2 integration
        for (t in buildBuiltinToolSchemas(settings) + V2Tools.schemas()) {
        // GPT-6.3 ASTRA [E2-V2-INTEGRATION] END
            val fnName = t.getJSONObject("function").getString("name")
            usedNames.add(fnName)
            allTools.put(t)
        }

        val promptParts = mutableListOf<String>()
        val warnings = mutableListOf<String>()

        for (plugin in plugins.filter { it.enabled }) {
            when (plugin.sourceType) {
                PluginSourceType.LOCAL_FILE -> {
                    if (plugin.localPrompt.isNotBlank()) {
                        promptParts.add("【本地插件 ${plugin.name}】\n${plugin.localPrompt}")
                    }
                    if (plugin.localToolsJson.isNotBlank()) {
                        try {
                            val arr = JSONArray(plugin.localToolsJson)
                            for (i in 0 until arr.length()) {
                                val t = arr.getJSONObject(i)
                                val rawName = t.optCleanString("name")
                                if (rawName.isBlank()) continue
                                val exposedName = if (usedNames.add(rawName)) {
                                    rawName
                                } else {
                                    val prefixed = "${sanitizeName(plugin.name)}_$rawName"
                                    usedNames.add(prefixed)
                                    prefixed
                                }
                                localToolDefs[exposedName] = t
                                val schema = t.optJSONObject("parameters")
                                    ?: t.optJSONObject("inputSchema")
                                    ?: JSONObject().put("type", "object").put("properties", JSONObject())

                                allTools.put(
                                    JSONObject()
                                        .put("type", "function")
                                        .put(
                                            "function",
                                            JSONObject()
                                                .put("name", exposedName)
                                                .put("description", "[本地插件:${plugin.name}] ${t.optCleanString("description")}")
                                                .put("parameters", schema)
                                        )
                                )
                            }
                        } catch (e: Exception) {
                            warnings.add("本地插件 [${plugin.name}] 工具解析异常: ${e.message}")
                        }
                    }
                }

                PluginSourceType.REMOTE_MCP -> {
                    if (plugin.url.isBlank()) continue
                    try {
                        withRemoteSession(plugin) { session ->
                            val toolsRes = session.request("tools/list", JSONObject())
                            val toolsArr = toolsRes?.optJSONArray("tools")
                            if (toolsArr != null) {
                                for (i in 0 until toolsArr.length()) {
                                    val t = toolsArr.getJSONObject(i)
                                    val rawName = t.optCleanString("name")
                                    if (rawName.isBlank()) continue
                                    val exposedName = if (usedNames.add(rawName)) {
                                        rawName
                                    } else {
                                        val prefixed = "${sanitizeName(plugin.name)}_$rawName"
                                        usedNames.add(prefixed)
                                        prefixed
                                    }
                                    remoteToolRoutes[exposedName] = plugin to rawName

                                    val schema = t.optJSONObject("inputSchema")
                                        ?: JSONObject().put("type", "object").put("properties", JSONObject())

                                    allTools.put(
                                        JSONObject()
                                            .put("type", "function")
                                            .put(
                                                "function",
                                                JSONObject()
                                                    .put("name", exposedName)
                                                    .put("description", "[MCP:${plugin.name}] ${t.optCleanString("description")}")
                                                    .put("parameters", schema)
                                            )
                                    )
                                }
                            }

                            val promptsRes = try {
                                session.request("prompts/list", JSONObject())
                            } catch (_: Exception) {
                                null
                            }
                            val promptsArr = promptsRes?.optJSONArray("prompts")
                            if (promptsArr != null) {
                                for (i in 0 until promptsArr.length()) {
                                    val p = promptsArr.getJSONObject(i)
                                    val pName = p.optCleanString("name")
                                    if (pName.isBlank()) continue
                                    val requiredArgs = p.optJSONArray("arguments")?.let { args ->
                                        (0 until args.length()).any { idx ->
                                            args.getJSONObject(idx).optBoolean("required", false)
                                        }
                                    } ?: false

                                    if (!requiredArgs) {
                                        val detail = try {
                                            session.request(
                                                "prompts/get",
                                                JSONObject().put("name", pName).put("arguments", JSONObject())
                                            )
                                        } catch (_: Exception) {
                                            null
                                        }
                                        val extracted = extractPromptMessages(detail)
                                        if (extracted.isNotBlank()) {
                                            promptParts.add("【MCP ${plugin.name} - $pName】\n$extracted")
                                            continue
                                        }
                                    }
                                    val desc = p.optCleanString("description")
                                    if (desc.isNotBlank()) {
                                        promptParts.add("【MCP ${plugin.name} - $pName】: $desc")
                                    }
                                }
                            }
                        }
                    } catch (e: Exception) {
                        warnings.add("远程 MCP [${plugin.name}] 连接失败: ${e.message ?: "超时或不可达"}")
                    }
                }
            }
        }

        McpSnapshot(
            tools = allTools,
            promptInjection = promptParts.joinToString("\n\n"),
            warnings = warnings,
            allowedToolNames = usedNames.toSet()
        )
    }

    // GPT-6.3 ASTRA [RUNTIME] BEGIN
    // Purpose: McpManager adapter
    internal val routingIndex by lazy { com.e2core.router.api.ToolRoutingEngine.create() }
    internal fun origin(name: String): String = when {
        localToolDefs.containsKey(name) -> "local/" + localToolDefs.getValue(name).toString().hashCode()
        remoteToolRoutes.containsKey(name) -> "remote/" + remoteToolRoutes.getValue(name).first.hashCode()
        else -> "builtin"
    }
    fun isScreenControlTool(name: String): Boolean =
    // GPT-6.3 ASTRA [RUNTIME] END
        name == "open_app" || uiAutomationTools.handlesTool(name)

    /**
     * Classifies whether a tool mutates device/app/remote state so crash recovery NEVER silently re-runs side effects.
     */
    fun isSideEffectingTool(name: String): Boolean {
        // GPT-6.3 ASTRA [E2-V2-INTEGRATION] BEGIN
        // Purpose: Integrate V2 integration
        if (name in V2Tools.tools) return name !in V2Tools.reads
        if (name in READ_ONLY_BUILTIN_TOOLS) return false
        // GPT-6.3 ASTRA [E2-V2-INTEGRATION] END
        val localDef = localToolDefs[name]
        if (localDef != null) {
            if (localDef.optJSONObject("intent") != null) return true
            val http = localDef.optJSONObject("http")
            if (http != null) {
                val method = http.optCleanString("method").uppercase().ifBlank { "GET" }
                return method != "GET" && method != "HEAD"
            }
            return false
        }
        return true
    }

    fun resolveTargetPackageForOpenApp(argumentsJson: String): String? {
        val target = try {
            JSONObject(argumentsJson).optCleanString("app").trim()
        } catch (_: Exception) {
            ""
        }
        if (target.isBlank()) return null
        if (target == "设置" || target.equals("settings", ignoreCase = true)) {
            return "com.android.settings"
        }
        val pm = appContext.packageManager
        if (pm.getLaunchIntentForPackage(target) != null) return target

        val mainIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val activities = pm.queryIntentActivities(mainIntent, 0)
        val matched = activities.firstOrNull { info ->
            val label = info.loadLabel(pm).toString()
            label.equals(target, ignoreCase = true) || info.activityInfo.packageName.equals(target, ignoreCase = true)
        } ?: activities.firstOrNull { info ->
            val label = info.loadLabel(pm).toString()
            label.contains(target, ignoreCase = true) || target.contains(label, ignoreCase = true)
        }
        return matched?.activityInfo?.packageName
    }

    /**
     * Executes a built-in Android tool, a declarative local file tool, or a remote MCP tool.
     * Strictly enforces `allowedTools` whitelist at dispatch time when provided.
     */
    suspend fun executeTool(
        name: String,
        argumentsJson: String,
        allowedTools: Set<String>? = null,
        // GPT-6.3 ASTRA [RUNTIME] BEGIN
        // Purpose: McpManager adapter
        forbidSelfPackageOnUi: Boolean = false,
        // GPT-6.3 ASTRA [E2-V2-INTEGRATION] BEGIN
        // Purpose: Integrate V2 integration
        observation: ScreenObservation? = null,
        v2TaskId: Long? = null
        // GPT-6.3 ASTRA [E2-V2-INTEGRATION] END
        // GPT-6.3 ASTRA [RUNTIME] END
    ): String = withContext(Dispatchers.IO) {
        if (allowedTools != null && name !in allowedTools) {
            return@withContext "权限拒绝：当前任务不允许调用未启用或未授权的工具 [$name]"
        }

        val args = try {
            if (argumentsJson.isBlank()) JSONObject() else JSONObject(argumentsJson)
        } catch (e: Exception) {
            return@withContext "工具参数 JSON 解析失败: ${e.message}"
        }

        when {
            // GPT-6.3 ASTRA [E2-V2-INTEGRATION] BEGIN
            // Purpose: Integrate V2 integration
            name in V2Tools.tools -> if (v2TaskId == null || allowedTools == null) "Error: Missing runtime scope"
                else V2Tools.execute(appContext,v2TaskId,name,args,allowedTools)
            name == "save_memory" -> executeSaveMemory(args,observation)
            // GPT-6.3 ASTRA [E2-V2-INTEGRATION] END
            name == "delete_memory" -> executeDeleteMemory(args)
            name == "set_alarm" -> executeSetAlarm(args)
            name == "open_app" -> executeOpenApp(args, v2TaskId)
            uiAutomationTools.handlesTool(name) -> uiAutomationTools.execute(
                name = name,
                args = args,
                // GPT-6.3 ASTRA [RUNTIME] BEGIN
                // Purpose: McpManager adapter
                forbidSelfPackage = forbidSelfPackageOnUi,
                observation = observation,
                taskId = v2TaskId
                // GPT-6.3 ASTRA [RUNTIME] END
            )
            // GPT-6.3 ASTRA [RUNTIME] BEGIN
            // Purpose: McpManager adapter
            systemTools.handlesTool(name) -> systemTools.execute(name, args, observation)
            // GPT-6.3 ASTRA [RUNTIME] END
            name in ScheduledTaskManager.TOOL_NAMES -> {
                val st = appStorage ?: AppStorage.getShared(appContext)
                ScheduledTaskManager.executeTool(appContext, st, name, args)
            }
            localToolDefs.containsKey(name) -> executeDeclarativeLocalTool(localToolDefs.getValue(name), args, observation)
            else -> {
                val route = remoteToolRoutes[name]
                    ?: return@withContext "未找到工具: $name"
                executeRemoteTool(route.first, route.second, args, observation)
            }
        }
    }

    // --- Declarative Local File Plugin Tool Execution (HTTP REST & Android Intent) ---

    private fun executeDeclarativeLocalTool(toolDef: JSONObject, args: JSONObject, observation:ScreenObservation?): String {
        toolDef.optJSONObject("http")?.let { httpSpec ->
            val rawUrl = httpSpec.optCleanString("url")
            if (rawUrl.isBlank()) return "本地工具缺少 http.url 定义"
            val finalUrl = applyTemplate(rawUrl, args, urlEncode = true)
            val method = httpSpec.optCleanString("method").uppercase().ifBlank { "GET" }

            val reqBuilder = Request.Builder().url(finalUrl)
            httpSpec.optJSONObject("headers")?.let { headersObj ->
                val keys = headersObj.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    reqBuilder.addHeader(k, applyTemplate(headersObj.optCleanString(k), args, urlEncode = false))
                }
            }

            if (method == "POST" || method == "PUT") {
                val tpl = httpSpec.optCleanString("bodyTemplate")
                val bodyStr = if (tpl.isNotBlank()) {
                    applyTemplate(tpl, args, urlEncode = false)
                } else {
                    args.toString()
                }
                reqBuilder.method(method, bodyStr.toRequestBody(jsonMediaType))
            } else {
                reqBuilder.get()
            }

            return try {
                mcpHttpClient.newCall(reqBuilder.build()).execute().use { resp ->
                    val body = resp.body?.string().orEmpty().take(4000)
                    observation?.toolStatus = if (resp.isSuccessful) Status.VERIFIED else Status.FAILED
                    if (resp.isSuccessful) body.ifBlank { "HTTP ${resp.code} OK" }
                    else "HTTP 请求失败 (${resp.code}): $body"
                }
            } catch (e: Exception) {
                "本地插件网络请求失败: ${e.message}"
            }
        }

        toolDef.optJSONObject("intent")?.let { intentSpec ->
            val action = intentSpec.optCleanString("action").ifBlank { Intent.ACTION_VIEW }
            val dataUri = applyTemplate(intentSpec.optCleanString("data"), args, urlEncode = true)
            return try {
                val intent = Intent(action).apply {
                    if (dataUri.isNotBlank()) data = Uri.parse(dataUri)
                    intentSpec.optCleanString("package").takeIf { it.isNotBlank() }?.let { setPackage(it) }
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                appContext.startActivity(intent)
                observation?.toolStatus = Status.VERIFIED
                "已成功触发系统动作: $action ${dataUri.take(120)}"
            } catch (e: Exception) {
                "触发系统 Intent 失败: ${e.message}"
            }
        }

        val staticReply = toolDef.optCleanString("responseTemplate")
        if (staticReply.isNotBlank()) {
            observation?.toolStatus = Status.VERIFIED
            return applyTemplate(staticReply, args, urlEncode = false)
        }
        return "本地工具定义缺少可执行动作 (需包含 http 或 intent 字段)"
    }

    private fun applyTemplate(template: String, args: JSONObject, urlEncode: Boolean): String {
        return Regex("\\{\\{\\s*([a-zA-Z0-9_]+)\\s*\\}\\}").replace(template) { match ->
            val key = match.groupValues[1]
            val rawVal = if (args.has(key) && !args.isNull(key)) args.opt(key)?.toString().orEmpty() else ""
            if (urlEncode) URLEncoder.encode(rawVal, "UTF-8") else rawVal
        }
    }

    // --- Built-in Android System Tools ---

    private fun buildBuiltinToolSchemas(settings: AppSettings): List<JSONObject> {
        val list = mutableListOf<JSONObject>()

        if (settings.crossMemoryEnabled) {
            list.add(
                JSONObject()
                    .put("type", "function")
                    .put(
                        "function",
                        JSONObject()
                            .put("name", "save_memory")
                            .put(
                                "description",
                                "将用户的长期事实、身份职业、语言/风格偏好、正在进行的长期项目，或用户明确要求'记住'的信息写入跨对话长期记忆库。请浓缩为清晰独立的一句话；不要记录临时性单次提问。"
                            )
                            .put(
                                "parameters",
                                JSONObject()
                                    .put("type", "object")
                                    .put(
                                        "properties",
                                        JSONObject().put(
                                            "content",
                                            JSONObject()
                                                .put("type", "string")
                                                .put("description", "要长期记住的事实或用户偏好（简明扼要的一句话）")
                                        )
                                    )
                                    .put("required", JSONArray().put("content"))
                            )
                    )
            )
            list.add(
                JSONObject()
                    .put("type", "function")
                    .put(
                        "function",
                        JSONObject()
                            .put("name", "delete_memory")
                            .put(
                                "description",
                                "当用户要求忘记某件事，或旧的长期记忆与新情况冲突需要替换时，按记忆 ID 归档删除对应的跨对话长期记忆。"
                            )
                            .put(
                                "parameters",
                                JSONObject()
                                    .put("type", "object")
                                    .put(
                                        "properties",
                                        JSONObject().put(
                                            "memory_id",
                                            JSONObject()
                                                .put("type", "string")
                                                .put("description", "要删除的长期记忆 ID（如 12 位短 ID 字符串）")
                                        )
                                    )
                                    .put("required", JSONArray().put("memory_id"))
                            )
                    )
            )
        }

        if (settings.builtinAlarmEnabled) {
            list.add(
                JSONObject()
                    .put("type", "function")
                    .put(
                        "function",
                        JSONObject()
                            .put("name", "set_alarm")
                            .put("description", "在安卓手机系统时钟中设置闹钟")
                            .put(
                                "parameters",
                                JSONObject()
                                    .put("type", "object")
                                    .put(
                                        "properties",
                                        JSONObject()
                                            .put("hour", JSONObject().put("type", "integer").put("description", "24小时制小时 (0-23)"))
                                            .put("minute", JSONObject().put("type", "integer").put("description", "分钟 (0-59)"))
                                            .put("message", JSONObject().put("type", "string").put("description", "闹钟备注标签"))
                                    )
                                    .put("required", JSONArray().put("hour").put("minute"))
                            )
                    )
            )
        }

        if (settings.builtinOpenAppEnabled) {
            list.add(
                JSONObject()
                    .put("type", "function")
                    .put(
                        "function",
                        JSONObject()
                            .put("name", "open_app")
                            .put("description", "打开手机上已安装的指定应用（支持传入应用名称如'设置'、'浏览器'、'微信'，或包名如'com.android.settings'）")
                            .put(
                                "parameters",
                                JSONObject()
                                    .put("type", "object")
                                    .put(
                                        "properties",
                                        JSONObject()
                                            .put(
                                                "app",
                                                JSONObject()
                                                    .put("type", "string")
                                                    .put("description", "目标应用的显示名称或 Android 包名")
                                            )
                                    )
                                    .put("required", JSONArray().put("app"))
                            )
                    )
            )
        }

        list.addAll(uiAutomationTools.buildToolSchemas(settings))
        list.addAll(systemTools.buildToolSchemas(settings))
        list.addAll(ScheduledTaskManager.buildToolSchemas(settings))

        return list
    }

    private fun executeSaveMemory(args: JSONObject, observation:ScreenObservation?): String {
        val content = args.optCleanString("content").trim()
        if (content.isBlank()) return "参数错误: content 不能为空"
        val created = memoryManager.createMemory(content = content, role = "user")
        if (created.isEmpty()) return "保存记忆失败"
        observation?.toolStatus = Status.VERIFIED
        return created.joinToString(" ") { it.text }
    }

    private fun executeDeleteMemory(args: JSONObject): String {
        val rawId = args.opt("memory_id")?.toString()?.trim().orEmpty()
            .removePrefix("ID:")
            .removePrefix("id:")
            .trim()
        if (rawId.isBlank()) return "参数错误: 无效的 memory_id"
        val ok = runCatching {
            memoryManager.archiveMemory(rawId, forceOverrideProtection = true)
        }.getOrDefault(false)
        return if (ok) "ID:$rawId" else "未找到 ID:$rawId"
    }

    private fun executeSetAlarm(args: JSONObject): String {
        val hour = args.optInt("hour", -1)
        val minute = args.optInt("minute", -1)
        val label = args.optCleanString("message").ifBlank { "AI 提醒" }
        if (hour !in 0..23 || minute !in 0..59) {
            return "参数错误: hour 需在 0-23 之间，minute 需在 0-59 之间"
        }
        return try {
            val intent = Intent(AlarmClock.ACTION_SET_ALARM).apply {
                putExtra(AlarmClock.EXTRA_HOUR, hour)
                putExtra(AlarmClock.EXTRA_MINUTES, minute)
                putExtra(AlarmClock.EXTRA_MESSAGE, label)
                putExtra(AlarmClock.EXTRA_SKIP_UI, true)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            appContext.startActivity(intent)
            String.format("已调用系统时钟设置 %02d:%02d 的闹钟（备注：%s）", hour, minute, label)
        } catch (e: Exception) {
            "设置闹钟失败（设备可能无系统时钟组件）: ${e.message}"
        }
    }

    private suspend fun executeOpenApp(args: JSONObject, taskId: Long? = null): String {
        val target = args.optCleanString("app").trim()
        if (target.isBlank()) return "参数错误: app 不能为空"

        val pm = appContext.packageManager

        if (target == "设置" || target.equals("settings", ignoreCase = true)) {
            screenDriverRouter.launchApp(target, "com.android.settings", "系统设置", taskId)?.let { return it }
            val settingsIntent = Intent(android.provider.Settings.ACTION_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            return try {
                appContext.startActivity(settingsIntent)
                "已打开系统设置"
            } catch (_: Exception) {
                if (screenDriverRouter.shizukuHost.isReady() &&
                    runCatching { screenDriverRouter.shizukuHost.launchOnDisplay("com.android.settings", 0) }.getOrDefault(false)
                ) {
                    "已打开系统设置"
                } else {
                    "无法打开系统设置"
                }
            }
        }

        pm.getLaunchIntentForPackage(target)?.let { launchIntent ->
            screenDriverRouter.launchApp(target, target, target, taskId)?.let { return it }
            launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            return try {
                appContext.startActivity(launchIntent)
                "已打开应用包名: $target"
            } catch (e: Exception) {
                if (screenDriverRouter.shizukuHost.isReady() &&
                    runCatching { screenDriverRouter.shizukuHost.launchOnDisplay(target, 0) }.getOrDefault(false)
                ) {
                    "已打开应用包名: $target"
                } else {
                    "拉起应用 $target 失败: ${e.message}"
                }
            }
        }

        val mainIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val activities = pm.queryIntentActivities(mainIntent, 0)

        val matched = activities.firstOrNull { info ->
            val label = info.loadLabel(pm).toString()
            label.equals(target, ignoreCase = true) || info.activityInfo.packageName.equals(target, ignoreCase = true)
        } ?: activities.firstOrNull { info ->
            val label = info.loadLabel(pm).toString()
            label.contains(target, ignoreCase = true) || target.contains(label, ignoreCase = true)
        }

        if (matched != null) {
            val pkg = matched.activityInfo.packageName
            val label = matched.loadLabel(pm).toString()
            screenDriverRouter.launchApp(target, pkg, label, taskId)?.let { return it }
            val launch = pm.getLaunchIntentForPackage(pkg) ?: Intent(Intent.ACTION_MAIN).apply {
                addCategory(Intent.CATEGORY_LAUNCHER)
                setClassName(pkg, matched.activityInfo.name)
            }
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            return try {
                appContext.startActivity(launch)
                "已成功打开应用: $label ($pkg)"
            } catch (e: Exception) {
                if (screenDriverRouter.shizukuHost.isReady() &&
                    runCatching { screenDriverRouter.shizukuHost.launchOnDisplay(pkg, 0) }.getOrDefault(false)
                ) {
                    "已成功打开应用: $label ($pkg)"
                } else {
                    "拉起应用 $label 失败: ${e.message}"
                }
            }
        }

        return "未在手机上找到名为「$target」的已安装桌面应用"
    }

    // --- Remote MCP Client (Streamable HTTP POST & Classic HTTP+SSE) ---

    private suspend fun executeRemoteTool(
        plugin: PluginConfig,
        remoteToolName: String,
        args: JSONObject, observation:ScreenObservation?
    ): String {
        return try {
            withRemoteSession(plugin) { session ->
                val params = JSONObject()
                    .put("name", remoteToolName)
                    .put("arguments", args)
                observation?.toolStatus = Status.UNKNOWN
                val result = session.request("tools/call", params)
                    ?: return@withRemoteSession "远程工具未返回结果"
                val status = mcpStatus(result)
                observation?.toolStatus = status
                if (status != Status.VERIFIED) return@withRemoteSession "远程 MCP 工具失败: $result"
                val contentArr = result.optJSONArray("content")
                if (contentArr != null && contentArr.length() > 0) {
                    buildString {
                        for (i in 0 until contentArr.length()) {
                            val item = contentArr.getJSONObject(i)
                            val text = item.optCleanString("text")
                            if (text.isNotBlank()) {
                                if (isNotEmpty()) appendLine()
                                append(text)
                            } else {
                                append(item.toString())
                            }
                        }
                    }
                } else {
                    result.toString()
                }
            }
        } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
            "远程 MCP 调用超时，结果待确认"
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            if (observation?.toolStatus != Status.UNKNOWN || e.message?.startsWith("HTTP ") == true ||
                e.message?.startsWith("JSON-RPC") == true) observation?.toolStatus = Status.FAILED
            "远程 MCP [${plugin.name}] 调用 $remoteToolName 失败: ${e.message ?: "连接超时"}"
        }
    }

    private interface RemoteMcpSession {
        suspend fun request(method: String, params: JSONObject): JSONObject?
        suspend fun notify(method: String, params: JSONObject)
    }

    private suspend fun <T> withRemoteSession(
        plugin: PluginConfig,
        block: suspend (RemoteMcpSession) -> T
    ): T {
        val url = plugin.url.trim()
        if (url.toHttpUrlOrNull() == null) {
            throw IllegalArgumentException("无效的 URL: $url")
        }

        val initParams = JSONObject()
            .put("protocolVersion", "2024-11-05")
            .put("capabilities", JSONObject())
            .put("clientInfo", JSONObject().put("name", "E2 Core").put("version", "0.2.0-gl"))

        val preferSse = url.substringBefore('?').trimEnd('/').endsWith("/sse", ignoreCase = true)

        if (!preferSse) {
            val streamable = StreamableHttpMcpSession(url)
            try {
                streamable.request("initialize", initParams)
                streamable.notify("notifications/initialized", JSONObject())
                return block(streamable)
            } catch (_: FallbackToSseException) {
            }
        }

        return withClassicSseSession(url) { sseSession ->
            sseSession.request("initialize", initParams)
            sseSession.notify("notifications/initialized", JSONObject())
            block(sseSession)
        }
    }

    private class FallbackToSseException : IOException()

    private inner class StreamableHttpMcpSession(private val endpointUrl: String) : RemoteMcpSession {
        private var mcpSessionId: String? = null

        override suspend fun request(method: String, params: JSONObject): JSONObject? {
            val id = rpcIdGen.getAndIncrement()
            val rpc = JSONObject()
                .put("jsonrpc", "2.0")
                .put("id", id)
                .put("method", method)
                .put("params", params)

            val reqBuilder = Request.Builder()
                .url(endpointUrl)
                .addHeader("Content-Type", "application/json")
                .addHeader("Accept", "application/json, text/event-stream")
                .post(rpc.toString().toRequestBody(jsonMediaType))
            mcpSessionId?.let { reqBuilder.addHeader("Mcp-Session-Id", it) }

            mcpHttpClient.newCall(reqBuilder.build()).execute().use { resp ->
                if (method == "initialize" && (resp.code == 404 || resp.code == 405)) {
                    throw FallbackToSseException()
                }
                if (!resp.isSuccessful) {
                    throw IOException("HTTP ${resp.code}")
                }
                resp.header("Mcp-Session-Id")?.let { mcpSessionId = it }

                val contentType = resp.header("Content-Type").orEmpty()
                val rawBody = resp.body?.string().orEmpty()
                val json = if (contentType.contains("text/event-stream", ignoreCase = true)) {
                    parseRpcFromSseBody(rawBody, id)
                } else {
                    JSONObject(rawBody)
                }
                json.optJSONObject("error")?.let { err ->
                    throw IOException("JSON-RPC: " + err.optCleanString("message").ifBlank { err.toString() })
                }
                return json.optJSONObject("result")
            }
        }

        override suspend fun notify(method: String, params: JSONObject) {
            val rpc = JSONObject()
                .put("jsonrpc", "2.0")
                .put("method", method)
                .put("params", params)
            val reqBuilder = Request.Builder()
                .url(endpointUrl)
                .addHeader("Content-Type", "application/json")
                .addHeader("Accept", "application/json, text/event-stream")
                .post(rpc.toString().toRequestBody(jsonMediaType))
            mcpSessionId?.let { reqBuilder.addHeader("Mcp-Session-Id", it) }
            try {
                mcpHttpClient.newCall(reqBuilder.build()).execute().close()
            } catch (_: Exception) {
            }
        }
    }

    private suspend fun <T> withClassicSseSession(
        sseUrl: String,
        block: suspend (RemoteMcpSession) -> T
    ): T {
        val baseHttpUrl = sseUrl.toHttpUrlOrNull() ?: throw IllegalArgumentException("URL 格式错误")
        val endpointDeferred = CompletableDeferred<String>()
        val pending = ConcurrentHashMap<Int, CompletableDeferred<JSONObject>>()

        val getReq = Request.Builder()
            .url(sseUrl)
            .addHeader("Accept", "text/event-stream")
            .get()
            .build()

        val sseCall = sseHttpClient.newCall(getReq)
        val readerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        val readerJob = readerScope.launch {
            try {
                sseCall.execute().use { resp ->
                    if (!resp.isSuccessful) {
                        val ex = IOException("SSE 连接失败 (HTTP ${resp.code})")
                        endpointDeferred.completeExceptionally(ex)
                        pending.values.forEach { it.completeExceptionally(ex) }
                        return@use
                    }
                    val source = resp.body?.source() ?: return@use
                    var currentEvent = "message"
                    val dataBuf = StringBuilder()

                    while (!source.exhausted()) {
                        val line = source.readUtf8Line() ?: break
                        if (line.isEmpty()) {
                            val data = dataBuf.toString().trim()
                            dataBuf.setLength(0)
                            if (data.isNotEmpty()) {
                                if (currentEvent == "endpoint" || (!endpointDeferred.isCompleted && !data.startsWith("{"))) {
                                    val resolved = baseHttpUrl.resolve(data)?.toString() ?: data
                                    endpointDeferred.complete(resolved)
                                } else if (data.startsWith("{")) {
                                    try {
                                        val msg = JSONObject(data)
                                        if (msg.has("id") && !msg.isNull("id")) {
                                            pending.remove(msg.optInt("id"))?.complete(msg)
                                        }
                                    } catch (_: Exception) {
                                    }
                                }
                            }
                            currentEvent = "message"
                        } else if (line.startsWith("event:")) {
                            currentEvent = line.removePrefix("event:").trim()
                        } else if (line.startsWith("data:")) {
                            if (dataBuf.isNotEmpty()) dataBuf.append('\n')
                            dataBuf.append(line.removePrefix("data:").trim())
                        }
                    }
                }
            } catch (e: Exception) {
                if (!endpointDeferred.isCompleted) endpointDeferred.completeExceptionally(e)
                pending.values.forEach { it.completeExceptionally(e) }
            }
        }

        try {
            val postUrl = withTimeout(8_000L) { endpointDeferred.await() }
            val session = object : RemoteMcpSession {
                override suspend fun request(method: String, params: JSONObject): JSONObject? {
                    val id = rpcIdGen.getAndIncrement()
                    val waiter = CompletableDeferred<JSONObject>()
                    pending[id] = waiter

                    val rpc = JSONObject()
                        .put("jsonrpc", "2.0")
                        .put("id", id)
                        .put("method", method)
                        .put("params", params)

                    val postReq = Request.Builder()
                        .url(postUrl)
                        .addHeader("Content-Type", "application/json")
                        .post(rpc.toString().toRequestBody(jsonMediaType))
                        .build()

                    val directJson = mcpHttpClient.newCall(postReq).execute().use { resp ->
                        if (!resp.isSuccessful) {
                            pending.remove(id)
                            throw IOException("MCP POST HTTP ${resp.code}")
                        }
                        val bodyStr = resp.body?.string().orEmpty().trim()
                        if (bodyStr.startsWith("{")) {
                            try {
                                val parsed = JSONObject(bodyStr)
                                if (parsed.optInt("id", -1) == id) parsed else null
                            } catch (_: Exception) {
                                null
                            }
                        } else null
                    }

                    val respObj = if (directJson != null) {
                        pending.remove(id)
                        directJson
                    } else {
                        withTimeout(15_000L) { waiter.await() }
                    }

                    respObj.optJSONObject("error")?.let { err ->
                        throw IOException("JSON-RPC: " + err.optCleanString("message").ifBlank { err.toString() })
                    }
                    return respObj.optJSONObject("result")
                }

                override suspend fun notify(method: String, params: JSONObject) {
                    val rpc = JSONObject()
                        .put("jsonrpc", "2.0")
                        .put("method", method)
                        .put("params", params)
                    val postReq = Request.Builder()
                        .url(postUrl)
                        .addHeader("Content-Type", "application/json")
                        .post(rpc.toString().toRequestBody(jsonMediaType))
                        .build()
                    try {
                        mcpHttpClient.newCall(postReq).execute().close()
                    } catch (_: Exception) {
                    }
                }
            }
            return block(session)
        } finally {
            sseCall.cancel()
            readerJob.cancel()
        }
    }

    private fun parseRpcFromSseBody(rawSse: String, expectedId: Int): JSONObject {
        var lastJson: JSONObject? = null
        for (line in rawSse.lineSequence()) {
            val trimmed = line.trim()
            if (trimmed.startsWith("data:")) {
                val payload = trimmed.removePrefix("data:").trim()
                if (payload.startsWith("{")) {
                    val obj = try {
                        JSONObject(payload)
                    } catch (_: Exception) {
                        null
                    }
                    if (obj != null) {
                        lastJson = obj
                        if (obj.optInt("id", -1) == expectedId) return obj
                    }
                }
            }
        }
        return lastJson ?: throw IOException("MCP SSE 响应为空")
    }

    private fun extractPromptMessages(detail: JSONObject?): String {
        val msgs = detail?.optJSONArray("messages") ?: return ""
        return buildString {
            for (i in 0 until msgs.length()) {
                val m = msgs.getJSONObject(i)
                val content = m.opt("content")
                val text = if (content is JSONObject) {
                    content.optCleanString("text")
                } else if (content is String) {
                    content
                } else {
                    ""
                }
                if (text.isNotBlank()) {
                    if (isNotEmpty()) appendLine()
                    append(text)
                }
            }
        }
    }

    private fun sanitizeName(raw: String): String =
        raw.replace(Regex("[^a-zA-Z0-9_]"), "_").trim('_').ifBlank { "plugin" }

    companion object {
        // GPT [E2-RUNTIME-SIMPLIFY] P0-20 BEGIN
        // Purpose: 区分 MCP 业务错误、空响应及有效内容。
        internal fun mcpStatus(result:JSONObject):Status = when {
            result.optBoolean("isError") || result.has("error") -> Status.FAILED
            result.optJSONObject("structuredContent") != null -> Status.VERIFIED
            (result.optJSONArray("content")?.length() ?: 0) > 0 -> Status.VERIFIED
            else -> Status.UNKNOWN
        }
        // GPT [E2-RUNTIME-SIMPLIFY] P0-20 END
        val READ_ONLY_BUILTIN_TOOLS = setOf(
            "get_device_status",
            "calendar_query",
            "clipboard_get",
            "contact_lookup",
            "get_active_notifications",
            "list_scheduled_tasks",
            "ui_read_screen",
            "ui_screenshot"
        )
    }
}
