// GPT-6.3 ASTRA [E2-V2-MODEL]
// Module: Model Router
// Purpose: ModelFailoverTest.kt
// Change: Added
package com.agent.lite

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[34])
class ModelFailoverTest {
    @Test fun revocationInvalidatesPendingFailover() {
        ModelsV2.init(RuntimeEnvironment.getApplication())
        val profile=JSONObject().put("id","revoked").put("url","http://127.0.0.1")
            .put("name","secondary").put("timeout",5).put("allow",true)
            .put("tools",true).put("stream",true).put("FALLBACK",true)
        try {
            ModelsV2.save(profile,"")
            val snapshot=ModelsV2.route(JSONArray(),true).first { it.getString("id")=="revoked" }
            assertEquals(true,ModelsV2.stillAllowed(snapshot))
            ModelsV2.save(profile.put("allow",false),"")
            assertEquals(false,ModelsV2.stillAllowed(snapshot))
            assertEquals(listOf("legacy"),ModelsV2.route(JSONArray(),true).map { it.getString("id") })
        } finally {
            ModelsV2.delete("revoked")
        }
    }
    @Test fun preserveToolEvidenceAcrossAuthorizedFailover() = runBlocking {
        val app=RuntimeEnvironment.getApplication()
        ModelsV2.init(app)
        val server=HttpServer.create(InetSocketAddress("127.0.0.1",0),0)
        val received=CopyOnWriteArrayList<String>()
        server.createContext("/") { exchange ->
            val request=JSONObject(exchange.requestBody.bufferedReader().use { it.readText() })
            received.add(request.getString("model")+":"+request.getJSONArray("messages")
                .getJSONObject(0).getString("tool_call_id"))
            val first=request.getString("model")=="primary"
            val body=if(first) "{}" else """data: {"choices":[{"delta":{"content":"ok"}}]}

data: [DONE]

"""
            val bytes=body.toByteArray()
            exchange.sendResponseHeaders(if(first) 429 else 200,bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            val base="http://127.0.0.1:${server.address.port}"
            val profile=JSONObject().put("id","backup").put("url","$base/second").put("name","secondary")
                .put("timeout",5).put("allow",true).put("tools",true).put("stream",true).put("FALLBACK",true)
            ModelsV2.save(profile,"")
            val messages=JSONArray().put(JSONObject().put("role","tool").put("tool_call_id","done")
                .put("content","operation already completed"))
            val output=mutableListOf<String>()
            val result=LlmClient().streamChat(AppSettings(baseUrl=base,modelName="primary"),messages,
                JSONArray().put(JSONObject().put("type","function"))) { output.add(it) }
            assertEquals(listOf("primary:done","secondary:done"),received.toList())
            assertEquals("ok",result.content)
            assertEquals(listOf("ok"),output)
            assertEquals(0,result.toolCalls.size)
        } finally {
            server.stop(0)
            ModelsV2.delete("backup")
        }
    }
}
