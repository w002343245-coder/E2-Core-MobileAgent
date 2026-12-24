package com.agent.lite

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.net.InetSocketAddress
import java.util.concurrent.LinkedBlockingQueue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class GeminiCompatTest {

    private val client = LlmClient()
    private val geminiUrl = "https://generativelanguage.googleapis.com/v1beta/openai/chat/completions"

    @Test
    fun sseStream_acceptsTrailingMetadataChunksEmptyToolArgsAndProseLengthFinish() = runBlocking {
        val ctx = RuntimeEnvironment.getApplication()
        ModelsV2.init(ctx)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val responses = LinkedBlockingQueue<String>()
        server.createContext("/") { ex ->
            ex.requestBody.use { it.readBytes() }
            val bytes = responses.remove().toByteArray(Charsets.UTF_8)
            ex.sendResponseHeaders(200, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        server.start()
        val settings = AppSettings(
            baseUrl = "http://127.0.0.1:${server.address.port}",
            modelName = "gemini-2.5-flash"
        )
        try {
            // Case 1: Parameterless tool call (`arguments: ""`) + trailing empty delta chunk after `finish_reason`
            val emptyArgToolSse = buildString {
                appendLine("""data: {"choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"id":"call_1","function":{"name":"ui_read_screen","arguments":""},"extra_content":{"google":{"thought_signature":"sig_real_123"}}}]},"finish_reason":"tool_calls"}]}""")
                appendLine()
                appendLine("""data: {"choices":[{"index":0,"delta":{},"finish_reason":"tool_calls"}],"usage":{"prompt_tokens":42,"completion_tokens":9}}""")
                appendLine()
                appendLine("data: [DONE]")
                appendLine()
            }
            responses.add(emptyArgToolSse)
            val res1 = client.streamChat(settings, JSONArray(), JSONArray()) {}
            assertEquals(1, res1.toolCalls.size)
            assertEquals("ui_read_screen", res1.toolCalls.single().name)
            assertEquals("{}", res1.toolCalls.single().arguments)
            assertTrue(res1.toolCallsJson.contains("sig_real_123"))
            assertEquals(42L, res1.usage?.input)

            // Case 2: Pure prose reply hitting `finish_reason: "length"` (no tool calls) must NOT discard user's answer
            val proseLengthSse = buildString {
                appendLine("""data: {"choices":[{"index":0,"delta":{"content":"这是一段完整保留的长回复"}}]}""")
                appendLine()
                appendLine("""data: {"choices":[{"index":0,"delta":{},"finish_reason":"length"}]}""")
                appendLine()
                appendLine("data: [DONE]")
                appendLine()
            }
            responses.add(proseLengthSse)
            val res2 = client.streamChat(settings, JSONArray(), JSONArray()) {}
            assertEquals("这是一段完整保留的长回复", res2.content)
            assertTrue(res2.toolCalls.isEmpty())
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun modelNormalizationAndMessageAdaptation_handlesPrefixWhitespaceAndHistoricalThoughtSignatures() {
        assertEquals(
            "gemini-2.5-flash",
            client.normalizeModelNameForEndpoint("  models/gemini-2.5-flash  ", geminiUrl)
        )
        assertTrue(client.isGeminiChatCapableModel("gemini-2.5-pro"))
        assertTrue(client.isGeminiChatCapableModel("gemma-3-27b-it"))
        assertFalse(client.isGeminiChatCapableModel("gemini-embedding-001"))
        assertFalse(client.isGeminiChatCapableModel("imagen-3.0-generate-002"))
        assertFalse(client.isGeminiChatCapableModel("veo-2.0-generate-001"))
        assertFalse(client.isGeminiChatCapableModel("aqa"))

        // Legacy tool call without thought_signature + real Gemini tool call with thought_signature
        val legacyTc = JSONObject()
            .put("id", "c_old")
            .put("type", "function")
            .put("function", JSONObject().put("name", "get_device_status").put("arguments", "{}"))
        val realGeminiTc = JSONObject()
            .put("id", "c_new")
            .put("type", "function")
            .put("function", JSONObject().put("name", "ui_read_screen").put("arguments", "{}"))
            .put("extra_content", JSONObject().put("google", JSONObject().put("thought_signature", "REAL_SIG_XYZ")))

        val msgs = JSONArray()
            .put(JSONObject().put("role", "user").put("content", "查状态"))
            .put(
                JSONObject()
                    .put("role", "assistant")
                    .put("content", JSONObject.NULL)
                    .put("reasoning_content", "old deepseek thought")
                    .put("tool_calls", JSONArray().put(legacyTc).put(realGeminiTc))
            )
            .put(JSONObject().put("role", "tool").put("tool_call_id", "c_old").put("content", "电量 90%"))
            .put(JSONObject().put("role", "tool").put("tool_call_id", "c_new").put("content", "屏幕正常"))

        val adapted = client.adaptMessagesForTarget(msgs, geminiUrl, "gemini-2.5-flash")
        val assistantMsg = adapted.getJSONObject(1)
        assertFalse("content must not remain JSONObject.NULL for Gemini", assistantMsg.isNull("content"))
        assertEquals("", assistantMsg.getString("content"))
        assertFalse(assistantMsg.has("reasoning_content"))

        val adaptedCalls = assistantMsg.getJSONArray("tool_calls")
        val sig0 = adaptedCalls.getJSONObject(0)
            .getJSONObject("extra_content").getJSONObject("google").getString("thought_signature")
        val sig1 = adaptedCalls.getJSONObject(1)
            .getJSONObject("extra_content").getJSONObject("google").getString("thought_signature")
        assertEquals("skip_thought_signature_validator", sig0)
        assertEquals("REAL_SIG_XYZ", sig1)
    }

    @Test
    fun sanitizeToolsForGemini_cleansAllV2ToolsAndThirdPartyMcpSchemas() {
        // 1. All V2Tools + UiAutomationTools must pass strict Gemini OBJECT / ARRAY / required rules
        val allTools = JSONArray()
        V2Tools.schemas().forEach { allTools.put(it) }
        UiAutomationTools(RuntimeEnvironment.getApplication()).buildToolSchemas(AppSettings()).forEach { allTools.put(it) }

        // 2. Hostile third-party FastMCP / OpenAI schema containing every unsupported keyword
        val hostileMcpTool = JSONObject("""
            {
              "type": "function",
              "function": {
                "name": "mcp_complex_query",
                "description": "External MCP tool",
                "parameters": {
                  "${'$'}schema": "http://json-schema.org/draft-07/schema#",
                  "type": "object",
                  "additionalProperties": false,
                  "properties": {
                    "filter": {
                      "type": "object",
                      "title": "EmptyNestedObject",
                      "additionalProperties": true
                    },
                    "tags": {
                      "type": "array",
                      "default": []
                    },
                    "limit": {
                      "type": ["integer", "null"],
                      "default": 10
                    },
                    "cursor": {
                      "anyOf": [{"type": "string"}, {"type": "null"}],
                      "examples": ["abc"]
                    }
                  },
                  "required": ["non_existent_field"]
                }
              }
            }
        """.trimIndent())
        allTools.put(hostileMcpTool)

        val cleaned = client.sanitizeToolsForGemini(allTools)
        assertEquals(allTools.length(), cleaned.length())

        fun assertValidGeminiSchema(node: JSONObject, isRoot: Boolean) {
            assertFalse(node.has("additionalProperties"))
            assertFalse(node.has("${'$'}schema"))
            assertFalse(node.has("default"))
            assertFalse(node.has("examples"))
            assertFalse(node.has("title"))
            assertFalse(node.has("anyOf"))
            assertFalse(node.has("oneOf"))
            assertTrue("type must be a String, not JSONArray", node.opt("type") is String)

            val t = node.getString("type")
            if (t == "array") {
                assertTrue("ARRAY schema must define items", node.optJSONObject("items") != null)
                assertValidGeminiSchema(node.getJSONObject("items"), isRoot = false)
            }
            if (t == "object") {
                val props = node.optJSONObject("properties")
                assertTrue("OBJECT schema must define properties", props != null)
                if (!isRoot) {
                    assertTrue("Nested OBJECT schema must have non-empty properties", props!!.length() > 0)
                }
                for (k in props!!.keys().asSequence().toList()) {
                    assertValidGeminiSchema(props.getJSONObject(k), isRoot = false)
                }
                val req = node.optJSONArray("required")
                if (req != null) {
                    assertTrue("required array must never be empty", req.length() > 0)
                    for (i in 0 until req.length()) {
                        assertTrue("required key must exist in properties", props.has(req.getString(i)))
                    }
                }
            }
        }

        for (i in 0 until cleaned.length()) {
            val params = cleaned.getJSONObject(i).getJSONObject("function").getJSONObject("parameters")
            assertValidGeminiSchema(params, isRoot = true)
        }
    }
}
