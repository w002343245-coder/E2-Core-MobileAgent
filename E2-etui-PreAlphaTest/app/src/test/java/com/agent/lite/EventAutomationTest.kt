// GPT-6.3 ASTRA [E2-V2-EVENT]
// Module: Event Engine
// Purpose: EventAutomationTest.kt
// Change: Added
package com.agent.lite

import com.e2core.workspace.Workspace
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[34])
class EventAutomationTest {
    @Test fun scenario3() = runBlocking {
        val c=RuntimeEnvironment.getApplication()
        val r=JSONObject(EventsV2.run(c,101,"create_event_rule", JSONObject(
            """{"type":"NOTIFICATION","condition":{"value":"取件码"},"action":"清单 {code}"}""")))
        assertFalse(r.getBoolean("enabled"))
        assertTrue(EventsV2.run(c,101,"enable_event_rule",r).startsWith("Error:"))
        val w=Workspace(c.filesDir,"101")
        val submit:(String)->Long = { prompt ->
            check("private" !in prompt)
            w.write("output/pickup.txt",true) {
                it.write((prompt.substringAfter("] ")+"\n").toByteArray())
            }
            101L
        }
        EventsV2.edit(c,"enable_event_rule",r,true)
        EventsV2.dispatch(c,"NOTIFICATION","取件码 000000","self",c.packageName,submit)
        coroutineScope {
            repeat(8){
                launch(Dispatchers.IO){
                    EventsV2.dispatch(c,"NOTIFICATION","private 取件码：123456","same","delivery",submit)
                }
            }
        }
        assertEquals("清单 123456\n",w.read("output/pickup.txt",0,1024))
        assertEquals(1,EventsV2.list(c).single().getJSONArray("history").length())
    }
}
