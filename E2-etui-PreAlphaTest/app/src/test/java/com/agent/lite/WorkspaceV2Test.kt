// GPT-6.3 ASTRA [E2-V2-TEST]
// Module: Workspace
// Purpose: WorkspaceV2Test.kt task artifact support
// Change: Added
package com.agent.lite

import com.e2core.workspace.Workspace
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class WorkspaceV2Test {
    @Test fun deletionRequiresConfirmationAndOnlyClearsCommittedTask() = runBlocking {
        val c = RuntimeEnvironment.getApplication()
        val db = AppStorage.getShared(c)
        val id = db.createE2BotTaskAtomic("file test").id
        val other = db.createE2BotTaskAtomic("separate").id
        val args = JSONObject().put("path","output/a.md").put("content","## report")
        suspend fun call(name: String, task: Long = id) = WorkspaceV2.run(c,task,name,args)
        check(call("file_write") == "output/a.md")
        check(call("file_write").startsWith("Error:"))
        check(call("file_exists",other) == "false")
        check(call("file_write",other) == "output/a.md")
        for (name in listOf("file_share","file_export","file_delete")) {
            check(call(name).startsWith("Error: User action"))
            check(V2Store(c).get("file_request",id,"output/a.md") == name)
            check(call("file_exists") == "true")
        }
        check(db.deleteE2BotTask(id))
        val root=java.io.File(c.filesDir,"workspace/tasks/$id")
        check(!root.exists()) { root.walk().map { it.name }.toList().toString() }
        check(Workspace(c.filesDir,other.toString()).existing("output/a.md").readText() == "## report")
        check(db.deleteE2BotTask(other))
    }
}
