// GPT-6.3 ASTRA [E2-V2-SKILL]
// Module: Skill Engine
// Purpose: Local declarative skill packages
// Change: Added
package com.agent.lite

import com.e2core.skill.Skill
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SkillReuseV2Test {
    @Test fun savedVersionsRemainDisabledAndIsolated() = runBlocking {
        val c = RuntimeEnvironment.getApplication()
        val api = SkillsV2
        val id = "company-research"
        val raw = Skill.generate(listOf("parallel_research","private-account"))
        api.save(c,mapOf("SKILL.md" to raw.encodeToByteArray()))
        api.toggle(c,id)
        api.save(c,mapOf("SKILL.md" to (raw+"\nold-company").encodeToByteArray()))
        check(!api.enabled(c,id))
        api.remove(c,id,true)
        check(!api.enabled(c,id))
        val args = JSONObject().put("skill",id).put("params",JSONObject().put("companies","B,C").put("topic","News"))
        check(api.run(c,21,"execute_skill",args).startsWith("Error:"))
        api.toggle(c,id)
        val result = api.run(c,21,"execute_skill",args)
        check("B,C" in result && "News" in result && "private-account" !in result && "old-company" !in result)
        api.finish(c,21,"VERIFIED")
        check(api.history(c,id).getString("21")=="VERIFIED")
        api.remove(c,id,false)
        check(api.list(c).none { it.name==id })
    }
}
