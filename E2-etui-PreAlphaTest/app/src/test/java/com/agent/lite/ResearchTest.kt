// GPT-6.3 ASTRA [E2-V2-TEST]
// Module: Multi-Agent
// Purpose: ResearchTest.kt
// Change: Added
package com.agent.lite

import kotlinx.coroutines.*
import org.json.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import java.io.File

class ResearchTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun resumeFromDiskAfterWorkerShutdown() = runBlocking {
        val root = tmp.newFolder()
        val checkpoint = CompletableDeferred<Unit>()
        var firstCalls = 0
        suspend fun start(interrupt: Boolean): String {
            val dir = File(root.absolutePath)
            fun read(key: String) = File(dir,key).takeIf { it.isFile }?.readText()
            return MultiV2.research(12, JSONObject().put("companies",JSONArray(listOf("A","B"))),
                ::read, { key,text ->
                    File(dir,key).writeText(text)
                    if (JSONObject(text).optString("state") == "VERIFIED") checkpoint.complete(Unit)
                }, ::read, { path,text ->
                    File(dir,path).apply { parentFile!!.mkdirs(); writeText(text) }
                }) { q ->
                    if (q.first() == 'A') firstCalls++ else if (interrupt) awaitCancellation()
                    JSONObject().put("results", JSONArray().put(JSONObject().put("url","https://example.org/${q.first()}"))).toString()
                }
        }
        val parent = launch { start(true) }
        withTimeout(5000) { checkpoint.await() }
        parent.cancelAndJoin()
        assertEquals(2, JSONObject(start(false)).getJSONArray("evidence").length())
        assertEquals(1, firstCalls)
    }

    @Test fun fourCompaniesWithPartialRecovery() = runBlocking {
        val artifacts = mutableMapOf<String,String>()
        val records = mutableMapOf<String,String>()
        var requests = 0
        var offline = true
        suspend fun research() = MultiV2.research(34,
            JSONObject().put("companies",JSONArray(listOf("A","B","C","D"))),
            records::get, { k,v -> records[k]=v }, artifacts::get, { k,v -> artifacts[k]=v }) { q ->
            requests++
            delay(5)
            if (q.startsWith("D") && offline) "Error: timeout" else {
                val row = JSONObject().put("title","Notice").put("url","https://example.org/${q.first()}")
                JSONObject().put("results",JSONArray().put(row).put(row)).toString()
            }
        }
        assertTrue(research().startsWith("Partial:"))
        offline = false
        val result = JSONObject(research())
        assertEquals(5,requests)
        assertEquals(4,result.getJSONArray("evidence").length())
        val files = result.getJSONArray("files")
        assertTrue(artifacts.getValue(files.getString(0)).contains("https://example.org/D"))
        assertEquals(5,artifacts.getValue(files.getString(1)).lines().count { it.isNotEmpty() })
    }
}
