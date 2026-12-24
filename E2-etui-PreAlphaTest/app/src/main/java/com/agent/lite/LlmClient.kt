package com.agent.lite

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
// GPT-6.3 ASTRA [E2-V2-MODEL] BEGIN
// Purpose: cooperative cancellation and local routing
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.CoroutineStart
import com.e2core.models.Router
// GPT-6.3 ASTRA [E2-V2-MODEL] END
import okhttp3.Call
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.math.BigDecimal
import java.math.RoundingMode
import java.util.TreeMap
import java.util.concurrent.TimeUnit

data class StreamResult(
    val content: String,
    val toolCalls: List<ToolCallItem>,
    val toolCallsJson: String,
    val reasoningContent: String = "",
    val usage: TokenUsage? = null
)

// Codex: usage belongs to one completed inference, including reasoning and tool arguments.
data class TokenUsage(val input: Long, val output: Long, val estimated: Boolean = false) {
    val total: Long get() = input + output

    companion object {
        fun fromChunk(chunk: JSONObject): TokenUsage? {
            val usage = chunk.optJSONObject("usage") ?: return null
            val input = usage.optLong("prompt_tokens", usage.optLong("input_tokens", -1L))
            val output = usage.optLong("completion_tokens", usage.optLong("output_tokens", -1L))
            if (input < 0 || output < 0) return null
            return TokenUsage(input, output)
        }
    }
}

data class ApiVerifyResult(
    val ok: Boolean,
    val message: String,
    val remoteModels: List<String> = emptyList()
)

fun JSONObject.optCleanString(key: String): String =
    if (isNull(key)) "" else optString(key, "")

class LlmClient {

    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(90, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .build()

    @Volatile
    private var activeCall: Call? = null

    fun cancelActiveCall() {
        activeCall?.cancel()
        activeCall = null
    }

    private class ToolCallAcc(
        var id: String = "",
        var name: String = "",
        val args: StringBuilder = StringBuilder(),
        var extraContent: JSONObject? = null
    )

    suspend fun streamChat(
        settings: AppSettings,
        messages: JSONArray,
        tools: JSONArray,
        onDeltaContent: (String) -> Unit
    ): StreamResult = withContext(Dispatchers.IO) {
        // GPT-6.3 ASTRA [E2-V2-MODEL] BEGIN
        // Purpose: retry inference only, preserving message and tool IDs
        val routes=ModelsV2.route(messages,tools.length()>0,settings).filter {
            it.getString("id")!="legacy" || settings.modelName.isNotBlank() &&
                (settings.apiKey.isNotBlank() || isKeyOptional(settings))
        }
        for ((i,j) in routes.withIndex()) {
            ensureActive()
            val id=j.getString("id")
            if(!ModelsV2.stillAllowed(j)) continue
            val s=if(id=="legacy") settings else ModelsV2.config(j,settings)
            val start=System.nanoTime()
            var emitted=false
            try {
                val result=streamOnce(s,messages,tools,j.optInt("timeout",90),id!="legacy") {
                    emitted=true
                    onDeltaContent(it)
                }
                if(result.content.isBlank() && result.toolCalls.isEmpty() && result.reasoningContent.isBlank()) {
                    ModelsV2.record(id,false,(System.nanoTime()-start)/1_000_000)
                    if(!emitted && i<routes.lastIndex) continue
                    return@withContext result
                }
                ModelsV2.record(id,true,(System.nanoTime()-start)/1_000_000)
                return@withContext result
            } catch(e:IOException) {
                ensureActive()
                ModelsV2.record(id,false,(System.nanoTime()-start)/1_000_000)
                if(i==routes.lastIndex || !Router.retry((e as? ResponseError)?.status ?: 0,
                        emitted,false,tools.length()>0)) throw e
            }
        }
        throw IOException("No model selected")
    }

    private class ResponseError(val status:Int,message:String):IOException(message)

    // Direct probe never includes conversation data or routes to another profile.
    internal suspend fun probeStream(settings:AppSettings,timeout:Int):Boolean {
        val probe=JSONArray().put(JSONObject().put("role","user").put("content","Reply OK"))
        val result=streamOnce(settings,probe,JSONArray(),timeout,true) {}
        return result.content.isNotBlank()
    }

    private suspend fun streamOnce(settings:AppSettings,messages:JSONArray,tools:JSONArray,
        timeout:Int,custom:Boolean,onDeltaContent:(String)->Unit):StreamResult = withContext(Dispatchers.IO) {
        // GPT-6.3 ASTRA [E2-V2-MODEL] END
        validateSettings(settings)

        val endpointUrl = settings.resolveChatCompletionsUrl()
        val isGeminiCompat = isGeminiEndpoint(endpointUrl)
        val model = normalizeModelNameForEndpoint(settings.modelName, endpointUrl)
        val lowerModel = model.lowercase()
        val isAnthropicCompat = endpointUrl.contains("api.anthropic.com", ignoreCase = true)
        val isReasoningFixedTemp = lowerModel.startsWith("o1") ||
            lowerModel.startsWith("o3") ||
            lowerModel.startsWith("o4") ||
            lowerModel.contains("reasoner")
        val targetMessages = adaptMessagesForTarget(messages, endpointUrl, lowerModel)
        val targetTools = if (isGeminiCompat && tools.length() > 0) sanitizeToolsForGemini(tools) else tools

        val bodyJson = JSONObject().apply {
            put("model", model)
            put("messages", targetMessages)
            put("stream", true)
            // Codex: avoid adding unsupported request options on custom gateways.
            if (endpointUrl.toHttpUrlOrNull()?.host in setOf("api.openai.com", "api.deepseek.com")) {
                put("stream_options", JSONObject().put("include_usage", true))
            }
            if (!isReasoningFixedTemp) {
                val roundedTemp = BigDecimal.valueOf(settings.temperature.toDouble())
                    .setScale(2, RoundingMode.HALF_UP)
                    .toDouble()
                put("temperature", roundedTemp)
            }
            if (settings.maxTokens > 0) {
                put("max_tokens", settings.maxTokens)
            } else if (isAnthropicCompat) {
                put("max_tokens", 4096)
            }
            if (targetTools.length() > 0) {
                put("tools", targetTools)
                put("tool_choice", "auto")
            }
        }

        val authToken = settings.apiKey.trim().ifBlank { "ollama" }
        val reqBuilder = Request.Builder()
            .url(endpointUrl)
            .addHeader("Authorization", "Bearer $authToken")
            .addHeader("User-Agent", "E2Core/0.3.0 (Android; gl-core)")
            .addHeader("Content-Type", "application/json")
            .addHeader("Accept", "text/event-stream")
        if (isAnthropicCompat) {
            reqBuilder.addHeader("x-api-key", authToken)
            reqBuilder.addHeader("anthropic-version", "2023-06-01")
        }
        val request = reqBuilder
            .post(bodyJson.toString().toRequestBody(jsonMediaType))
            .build()

        // GPT-6.3 ASTRA [E2-V2-MODEL] BEGIN
        // Purpose: prevent sending profile data to redirect targets
        val call = if(custom) httpClient.newBuilder().followRedirects(false)
            .readTimeout(timeout.toLong(),TimeUnit.SECONDS).build().newCall(request)
            else httpClient.newCall(request)
        val watcher=launch(start=CoroutineStart.UNDISPATCHED) {
            try { awaitCancellation() } finally { call.cancel() }
        }
        // GPT-6.3 ASTRA [E2-V2-MODEL] END
        activeCall = call

        val contentAcc = StringBuilder()
        val reasoningAcc = StringBuilder()
        var finished = false
        val toolMap = TreeMap<Int, ToolCallAcc>()
        var usage: TokenUsage? = null

        try {
            call.execute().use { response ->
                if (!response.isSuccessful) {
                    val errRaw = response.body?.string().orEmpty()
                    // GPT-6.3 ASTRA [E2-V2-MODEL] BEGIN
                    // Purpose: classify failures without exposing credentials
                    throw ResponseError(response.code,parseApiError(response.code,errRaw.replace(authToken,"***")))
                    // GPT-6.3 ASTRA [E2-V2-MODEL] END
                }

                val source = response.body?.source()
                    ?: throw IOException("API 响应体为空")

                while (!source.exhausted()) {
                    // GPT-6.3 ASTRA [E2-V2-MODEL] BEGIN
                    // Purpose: stop parsing cancelled requests
                    ensureActive()
                    // GPT-6.3 ASTRA [E2-V2-MODEL] END
                    val line = source.readUtf8Line()?.trim() ?: break
                    if (line.isEmpty() || line.startsWith(":")) continue
                    if (!line.startsWith("data:")) continue

                    val payload = line.removePrefix("data:").trim()
                    if (payload == "[DONE]") { finished = true; break }

                    val chunk = try {
                        JSONObject(payload)
                    } catch (e: Exception) {
                        throw IOException("流式数据损坏，未执行工具",e)
                    }
                    if (chunk.has("error")) throw IOException("模型服务返回错误")

                    // A final usage-only chunk can have empty choices. Counts are cumulative.
                    TokenUsage.fromChunk(chunk)?.let { usage = it }
                    val choices = chunk.optJSONArray("choices") ?: continue
                    if (choices.length() == 0) continue
                    val choice = choices.getJSONObject(0)
                    val delta = choice.optJSONObject("delta")
                    val hasMeaningfulDelta = delta != null && (
                        delta.optCleanString("content").isNotEmpty() ||
                            delta.optCleanString("reasoning_content").isNotEmpty() ||
                            (delta.optJSONArray("tool_calls")?.length() ?: 0) > 0
                        )
                    if (finished) {
                        if (hasMeaningfulDelta) throw IOException("结束后出现额外的模型输出")
                        continue
                    }
                    when (val reason = choice.optCleanString("finish_reason")) {
                        "stop", "tool_calls", "function_call" -> finished = true
                        "length", "max_tokens" -> {
                            val hasPendingTools = toolMap.isNotEmpty() ||
                                ((delta?.optJSONArray("tool_calls")?.length() ?: 0) > 0)
                            if (hasPendingTools) {
                                throw IOException("响应中断 ($reason)，未执行工具")
                            }
                            finished = true
                        }
                        "", "null" -> Unit
                        else -> throw IOException("响应中断 ($reason)，未执行工具")
                    }
                    if (delta == null) continue

                    val reasoningPiece = delta.optCleanString("reasoning_content")
                    if (reasoningPiece.isNotEmpty()) {
                        reasoningAcc.append(reasoningPiece)
                    }

                    val piece = delta.optCleanString("content")
                    if (piece.isNotEmpty()) {
                        contentAcc.append(piece)
                        onDeltaContent(contentAcc.toString())
                    }

                    val deltaTools = delta.optJSONArray("tool_calls")
                    if (deltaTools != null) {
                        for (i in 0 until deltaTools.length()) {
                            val tc = deltaTools.getJSONObject(i)
                            val idx = tc.optInt("index", i)
                            val acc = toolMap.getOrPut(idx) { ToolCallAcc() }
                            val id = tc.optCleanString("id")
                            if (id.isNotEmpty()) acc.id = id
                            tc.optJSONObject("extra_content")?.let { extra ->
                                acc.extraContent = JSONObject(extra.toString())
                            }
                            val fn = tc.optJSONObject("function")
                            if (fn != null) {
                                val fnName = fn.optCleanString("name")
                                if (fnName.isNotEmpty()) acc.name += fnName
                                val fnArgs = fn.optCleanString("arguments")
                                if (fnArgs.isNotEmpty()) acc.args.append(fnArgs)
                            }
                        }
                    }
                }
            }
        // GPT-6.3 ASTRA [E2-V2-MODEL] BEGIN
        // Purpose: explicit cancellation is never a failover signal
        } catch (e:IOException) {
            if(call.isCanceled()) throw kotlinx.coroutines.CancellationException("Cancelled")
            throw e
        } finally {
            watcher.cancel()
            // GPT-6.3 ASTRA [E2-V2-MODEL] END
            if (activeCall === call) activeCall = null
        }

        ensureActive()
        requireComplete(finished, toolMap.values.map { it.name to it.args.toString().ifBlank { "{}" } })
        val toolCalls = mutableListOf<ToolCallItem>()
        val toolCallsJsonArr = JSONArray()
        val seenCallIds = HashSet<String>()
        for ((idx, acc) in toolMap) {
            val rawId = acc.id.ifBlank { "call_${System.currentTimeMillis()}_$idx" }
            if (!seenCallIds.add(rawId)) throw IOException("同一回复包含重复调用 ID，未执行工具")
            val finalId = rawId
            val finalArgs = acc.args.toString().ifBlank { "{}" }
            toolCalls.add(ToolCallItem(id = finalId, name = acc.name, arguments = finalArgs))
            val tcObj = JSONObject()
                .put("id", finalId)
                .put("type", "function")
                .put(
                    "function",
                    JSONObject()
                        .put("name", acc.name)
                        .put("arguments", finalArgs)
                )
            acc.extraContent?.let { extra -> tcObj.put("extra_content", extra) }
            toolCallsJsonArr.put(tcObj)
        }

        StreamResult(
            content = contentAcc.toString(),
            toolCalls = toolCalls,
            toolCallsJson = if (toolCallsJsonArr.length() > 0) toolCallsJsonArr.toString() else "",
            reasoningContent = reasoningAcc.toString(),
            usage = usage
        )
    }

    suspend fun summarizeHistory(
        settings: AppSettings,
        oldSummary: String,
        evictedMessages: List<ChatMessage>
    ): String = withContext(Dispatchers.IO) {
        validateSettings(settings)

        val transcript = buildString {
            if (oldSummary.isNotBlank()) {
                appendLine("【已有历史摘要】")
                appendLine(oldSummary)
                appendLine()
            }
            appendLine("【新增待压缩对话】")
            for (m in evictedMessages) {
                when (m.role) {
                    "user" -> appendLine("用户: ${m.content}")
                    "assistant" -> {
                        if (m.content.isNotBlank()) appendLine("助手: ${m.content}")
                        val calls = m.parseToolCalls()
                        if (calls.isNotEmpty()) {
                            appendLine("助手调用工具: ${calls.joinToString { "${it.name}(${it.arguments})" }}")
                        }
                    }
                    "tool" -> appendLine("工具结果(${m.toolName}): ${m.content.take(300)}")
                }
            }
        }

        val messages = JSONArray()
            .put(
                JSONObject()
                    .put("role", "system")
                    .put(
                        "content",
                        "你是对话上下文压缩器。请将已有摘要与新增对话合并压缩为一段精炼的摘要（400字以内），完整保留用户的身份偏好、核心事实、关键上下文结论与未完成事项。直接输出摘要正文，不要加寒暄或标题。"
                    )
            )
            .put(
                JSONObject()
                    .put("role", "user")
                    .put("content", transcript)
            )

        val endpointUrl = settings.resolveChatCompletionsUrl()
        val targetMessages = adaptMessagesForTarget(
            messages,
            endpointUrl,
            normalizeModelNameForEndpoint(settings.modelName, endpointUrl).lowercase()
        )
        val bodyJson = JSONObject()
            .put("model", normalizeModelNameForEndpoint(settings.modelName, endpointUrl))
            .put("messages", targetMessages)
            .put("stream", false)

        val authToken = settings.apiKey.trim().ifBlank { "ollama" }
        val request = Request.Builder()
            .url(endpointUrl)
            .addHeader("Authorization", "Bearer $authToken")
            .addHeader("Content-Type", "application/json")
            .post(bodyJson.toString().toRequestBody(jsonMediaType))
            .build()

        val call = httpClient.newCall(request)
        activeCall = call
        try {
            call.execute().use { response ->
                val raw = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    throw IOException(parseApiError(response.code, raw))
                }
                val json = JSONObject(raw)
                val msg = json.getJSONArray("choices")
                    .getJSONObject(0)
                    .getJSONObject("message")
                msg.optCleanString("content").trim().ifBlank { oldSummary }
            }
        } finally {
            if (activeCall === call) activeCall = null
        }
    }

    suspend fun verifyConnection(settings: AppSettings): ApiVerifyResult = withContext(Dispatchers.IO) {
        val zh = settings.language == AppLang.ZH
        try {
            if (settings.baseUrl.isBlank()) {
                return@withContext ApiVerifyResult(false, if (zh) "请先填写或选择 Base URL" else "Please enter or select a Base URL")
            }
            if (!isKeyOptional(settings) && settings.apiKey.isBlank()) {
                return@withContext ApiVerifyResult(false, if (zh) "请先填写 API Key" else "Please enter an API Key")
            }

            val authToken = settings.apiKey.trim().ifBlank { "local" }
            val modelsUrl = settings.resolveModelsUrl()
            val modelsReqBuilder = Request.Builder()
                .url(modelsUrl)
                .addHeader("Authorization", "Bearer $authToken")
                .get()
            if (modelsUrl.contains("api.anthropic.com", ignoreCase = true)) {
                modelsReqBuilder.addHeader("x-api-key", authToken)
                modelsReqBuilder.addHeader("anthropic-version", "2023-06-01")
            }
            val modelsReq = modelsReqBuilder.build()

            httpClient.newCall(modelsReq).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                if (resp.isSuccessful) {
                    val isGeminiModels = isGeminiEndpoint(modelsUrl)
                    val fetched = mutableListOf<String>()
                    try {
                        val arr = JSONObject(raw).optJSONArray("data")
                        if (arr != null) {
                            for (i in 0 until arr.length()) {
                                val rawId = arr.getJSONObject(i).optCleanString("id")
                                if (rawId.isBlank()) continue
                                val normalizedId = if (isGeminiModels) rawId.removePrefix("models/") else rawId
                                if (isGeminiModels && !isGeminiChatCapableModel(normalizedId)) continue
                                fetched.add(normalizedId)
                            }
                        }
                    } catch (_: Exception) {
                    }
                    val msg = if (zh) {
                        val suffix = if (fetched.isNotEmpty()) "（已拉取 ${fetched.size} 个模型至下拉列表）" else ""
                        "✓ 接口连通验证成功$suffix"
                    } else {
                        val suffix = if (fetched.isNotEmpty()) " (${fetched.size} models loaded)" else ""
                        "✓ Connection verified$suffix"
                    }
                    return@withContext ApiVerifyResult(true, msg, fetched)
                }
                if (resp.code == 401 || resp.code == 403) {
                    return@withContext ApiVerifyResult(false, parseApiError(resp.code, raw, zh))
                }
            }

            if (settings.modelName.isBlank()) {
                return@withContext ApiVerifyResult(
                    false,
                    if (zh) "该服务商不支持拉取模型列表，请手动填写模型名后再测试"
                    else "Provider does not expose /models; enter a Model Name first"
                )
            }
            val chatUrl = settings.resolveChatCompletionsUrl()
            val pingBody = JSONObject()
                .put("model", normalizeModelNameForEndpoint(settings.modelName, chatUrl))
                .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", "hi")))
                .put("max_tokens", 4)
                .put("stream", false)

            val pingReq = Request.Builder()
                .url(chatUrl)
                .addHeader("Authorization", "Bearer $authToken")
                .addHeader("Content-Type", "application/json")
                .post(pingBody.toString().toRequestBody(jsonMediaType))
                .build()

            httpClient.newCall(pingReq).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                if (resp.isSuccessful) {
                    ApiVerifyResult(
                        true,
                        if (zh) "✓ 对话接口连通验证成功（模型：${settings.modelName}）"
                        else "✓ Chat endpoint verified (model: ${settings.modelName})"
                    )
                } else {
                    ApiVerifyResult(false, parseApiError(resp.code, raw, zh))
                }
            }
        } catch (e: Exception) {
            ApiVerifyResult(
                false,
                if (zh) "连接失败: ${e.message ?: "网络不可达"}"
                else "Connection failed: ${e.message ?: "Network unreachable"}"
            )
        }
    }

    fun isKeyOptional(settings: AppSettings): Boolean {
        val url = settings.baseUrl.trim().lowercase()
        return url.startsWith("http://127.0.0.1") ||
            url.startsWith("http://localhost") ||
            url.startsWith("http://192.168.") ||
            url.startsWith("http://10.")
    }

    // GPT [E2-RUNTIME-SIMPLIFY] P0-24 BEGIN
    // Purpose: 结束信号与全部参数同时有效才交给执行器。
    internal fun requireComplete(finished:Boolean,calls:List<Pair<String,String>>) {
        if (!finished) throw IOException("响应提前中断，未执行工具")
        for ((name,args) in calls) {
            val valid = runCatching {
                val parser = org.json.JSONTokener(args)
                parser.nextValue() is JSONObject && parser.nextClean().code == 0
            }.getOrDefault(false)
            if (name.isBlank() || !valid) throw IOException("工具名称或参数不完整，未执行工具")
        }
    }

    internal fun isGeminiEndpoint(url: String): Boolean =
        url.toHttpUrlOrNull()?.host?.equals("generativelanguage.googleapis.com", ignoreCase = true) == true

    internal fun normalizeModelNameForEndpoint(name: String, url: String): String {
        val trimmed = name.trim()
        return if (isGeminiEndpoint(url)) trimmed.removePrefix("models/").trim() else trimmed
    }

    internal fun isGeminiChatCapableModel(name: String): Boolean {
        val lower = name.trim().lowercase()
        if (!lower.startsWith("gemini-") && !lower.startsWith("gemma-")) return false
        return listOf("embedding", "tts", "image-generation", "imagen", "veo", "aqa", "live-").none { it in lower }
    }

    internal fun sanitizeToolsForGemini(tools: JSONArray): JSONArray {
        val unsupportedKeys = listOf(
            "additionalProperties",
            "$" + "schema",
            "$" + "id",
            "$" + "ref",
            "$" + "defs",
            "definitions",
            "default",
            "examples",
            "title",
            "strict",
            "patternProperties"
        )

        fun clean(schema: JSONObject, isRootParameters: Boolean) {
            for (k in unsupportedKeys) schema.remove(k)

            // Flatten Pydantic / FastMCP `anyOf` or `oneOf` nullable unions (e.g. Optional[str])
            for (unionKey in listOf("anyOf", "oneOf")) {
                val unionArr = schema.optJSONArray(unionKey)
                if (unionArr != null && !schema.has("type")) {
                    var chosenBranch: JSONObject? = null
                    var hasNullBranch = false
                    for (idx in 0 until unionArr.length()) {
                        val b = unionArr.optJSONObject(idx) ?: continue
                        if (b.optString("type") == "null") {
                            hasNullBranch = true
                        } else if (chosenBranch == null) {
                            chosenBranch = b
                        }
                    }
                    schema.remove(unionKey)
                    if (chosenBranch != null) {
                        for (bk in chosenBranch.keys().asSequence().toList()) {
                            schema.put(bk, chosenBranch.get(bk))
                        }
                    } else {
                        schema.put("type", "string")
                    }
                    if (hasNullBranch) schema.put("nullable", true)
                }
            }

            // Flatten JSON Schema union type arrays like `"type": ["string", "null"]`
            val typeVal = schema.opt("type")
            if (typeVal is JSONArray) {
                var primaryType = "string"
                var hasNull = false
                var picked = false
                for (idx in 0 until typeVal.length()) {
                    val t = typeVal.optString(idx)
                    if (t == "null") {
                        hasNull = true
                    } else if (t.isNotBlank() && !picked) {
                        primaryType = t
                        picked = true
                    }
                }
                schema.put("type", primaryType)
                if (hasNull) schema.put("nullable", true)
            }

            val resolvedType = schema.optString("type")
            if (resolvedType == "array") {
                val itemsObj = schema.optJSONObject("items")
                if (itemsObj != null) {
                    clean(itemsObj, isRootParameters = false)
                } else {
                    schema.put("items", JSONObject().put("type", "string"))
                }
            }

            val props = schema.optJSONObject("properties")
            if (props != null) {
                for (key in props.keys().asSequence().toList()) {
                    props.optJSONObject(key)?.let { clean(it, isRootParameters = false) }
                }
            }

            if (resolvedType == "object" || props != null || isRootParameters) {
                if (!schema.has("type")) schema.put("type", "object")
                val ensuredProps = schema.optJSONObject("properties") ?: JSONObject().also {
                    schema.put("properties", it)
                }
                // Gemini rejects nested OBJECT properties whose `properties` map is empty
                if (!isRootParameters && ensuredProps.length() == 0) {
                    ensuredProps.put("value", JSONObject().put("type", "string"))
                }
                val reqArr = schema.optJSONArray("required")
                if (reqArr != null) {
                    val filteredReq = JSONArray()
                    for (idx in 0 until reqArr.length()) {
                        val reqName = reqArr.optString(idx)
                        if (reqName.isNotBlank() && ensuredProps.has(reqName)) {
                            filteredReq.put(reqName)
                        }
                    }
                    if (filteredReq.length() > 0) {
                        schema.put("required", filteredReq)
                    } else {
                        schema.remove("required")
                    }
                }
            }
        }

        return JSONArray(tools.toString()).apply {
            for (i in 0 until length()) {
                optJSONObject(i)?.optJSONObject("function")
                    ?.optJSONObject("parameters")
                    ?.let { clean(it, isRootParameters = true) }
            }
        }
    }
    // GPT [E2-RUNTIME-SIMPLIFY] P0-24 END

    internal fun adaptMessagesForTarget(messages: JSONArray, endpointUrl: String, lowerModel: String): JSONArray {
        val isGeminiCompat = isGeminiEndpoint(endpointUrl)
        val isDeepSeekEndpoint = endpointUrl.contains("deepseek", ignoreCase = true)
        val isDeepSeekReasoner = lowerModel.contains("reasoner")
        val forbidVisionArray = endpointUrl.contains("api.deepseek.com", ignoreCase = true) && !lowerModel.contains("vl")
        val lastUserIdx = (messages.length() - 1 downTo 0).firstOrNull {
            messages.optJSONObject(it)?.optString("role") == "user"
        } ?: -1

        val adapted = JSONArray()
        for (i in 0 until messages.length()) {
            val orig = messages.optJSONObject(i)
            if (orig == null) {
                adapted.put(messages.get(i))
                continue
            }
            val copy = JSONObject(orig.toString())
            val role = copy.optString("role")
            if (role == "assistant") {
                val toolCallsArr = copy.optJSONArray("tool_calls")
                val hasToolCalls = toolCallsArr?.let { it.length() > 0 } == true
                if (isDeepSeekReasoner && hasToolCalls && i > lastUserIdx) {
                    if (!copy.has("reasoning_content")) copy.put("reasoning_content", "")
                } else if (!isDeepSeekEndpoint && copy.has("reasoning_content")) {
                    copy.remove("reasoning_content")
                }
                if (isGeminiCompat && hasToolCalls && toolCallsArr != null) {
                    if (copy.isNull("content")) {
                        copy.put("content", "")
                    }
                    for (tcIdx in 0 until toolCallsArr.length()) {
                        val tc = toolCallsArr.optJSONObject(tcIdx) ?: continue
                        val existingSig = tc.optJSONObject("extra_content")
                            ?.optJSONObject("google")
                            ?.optCleanString("thought_signature")
                            .orEmpty()
                        if (existingSig.isBlank()) {
                            val extra = tc.optJSONObject("extra_content")
                                ?: JSONObject().also { tc.put("extra_content", it) }
                            val google = extra.optJSONObject("google")
                                ?: JSONObject().also { extra.put("google", it) }
                            google.put("thought_signature", "skip_thought_signature_validator")
                        }
                    }
                }
            } else if (role == "user" && forbidVisionArray) {
                val parts = copy.optJSONArray("content")
                if (parts != null) {
                    val texts = mutableListOf<String>()
                    var hadImage = false
                    for (p in 0 until parts.length()) {
                        val part = parts.optJSONObject(p) ?: continue
                        when (part.optString("type")) {
                            "text" -> part.optString("text").takeIf { it.isNotBlank() }?.let(texts::add)
                            "image_url" -> hadImage = true
                        }
                    }
                    if (hadImage) {
                        texts.add("[系统提示：当前命中的模型不支持直接读取图片像素，已仅保留文本描述。]")
                    }
                    copy.put("content", texts.joinToString("\n\n").ifBlank { " " })
                }
            }
            adapted.put(copy)
        }
        return adapted
    }

    private fun validateSettings(settings: AppSettings) {
        val zh = settings.language == AppLang.ZH
        if (settings.baseUrl.isBlank()) {
            throw IllegalArgumentException(if (zh) "请先在设置中选择或填写 API Base URL" else "Please set API Base URL in Settings")
        }
        if (!isKeyOptional(settings) && settings.apiKey.isBlank()) {
            throw IllegalArgumentException(if (zh) "请先在设置中填写 API Key" else "Please enter your API Key in Settings")
        }
        if (settings.modelName.isBlank()) {
            throw IllegalArgumentException(if (zh) "请先在设置中选择或填写模型名称" else "Please set Model Name in Settings")
        }
    }

    private fun parseApiError(code: Int, rawBody: String, zh: Boolean = true): String {
        val trimmed = rawBody.trim()
        val detail = try {
            val rootObj = if (trimmed.startsWith("[")) {
                JSONArray(trimmed).optJSONObject(0)
            } else {
                JSONObject(trimmed)
            }
            val errObj = rootObj?.optJSONObject("error")
            val msg = errObj?.optCleanString("message")
                ?.ifBlank { rootObj.optCleanString("message") }
            msg?.ifBlank { trimmed.take(260) } ?: trimmed.take(260)
        } catch (_: Exception) {
            trimmed.take(260)
        }
        return if (zh) {
            when (code) {
                401 -> "API Key 无效或未授权 (HTTP 401): $detail"
                402 -> "账户余额不足 (HTTP 402): $detail"
                404 -> "接口地址或模型不存在 (HTTP 404): $detail"
                429 -> "请求过于频繁或额度受限 (HTTP 429): $detail"
                else -> "API 请求失败 (HTTP $code): $detail"
            }
        } else {
            when (code) {
                401 -> "Invalid or unauthorized API Key (HTTP 401): $detail"
                402 -> "Insufficient balance (HTTP 402): $detail"
                404 -> "Endpoint or model not found (HTTP 404): $detail"
                429 -> "Rate limit exceeded (HTTP 429): $detail"
                else -> "API request failed (HTTP $code): $detail"
            }
        }
    }
}
