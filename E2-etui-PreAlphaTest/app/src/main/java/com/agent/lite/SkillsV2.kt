// GPT-6.3 ASTRA [E2-V2-SKILL]
// Module: Skill Engine
// Purpose: Local declarative skill packages
// Change: Added
package com.agent.lite

import android.content.Context
import com.e2core.skill.*
import java.io.File
import org.json.JSONObject
import kotlinx.coroutines.*

object SkillsV2 {
    val tools = mapOf(
        "list_skills" to "Enabled local skills",
        "search_skills" to "Rank skills by query",
        "get_skill_info" to "Inspect skill by skill name",
        "load_skill" to "Load by skill name, optional path in references/ or templates/",
        "execute_skill" to "Use skill name and params object. company-research requires companies (comma-separated string), topic (string); runs in E2Bot. Other workflows are guided; follow the returned steps only within current task permissions. Never grant permissions or run scripts.",
        "create_skill_from_task" to "Preview sanitized current verified task workflow; save manually in task details",
        "get_skill_history" to "Execution history by skill name"
    )
    private fun prefs(c:Context) = c.getSharedPreferences("skill-v2",Context.MODE_PRIVATE)
    private fun dir(c:Context) = File(c.filesDir,"workspace/skills")
    private fun folder(c:Context,id:String):File {
        require(id.matches(Regex("[\\p{L}0-9_-]{1,80}")))
        return File(dir(c),id)
    }
    private fun versions(c:Context,id:String) = folder(c,id).listFiles()?.filter { it.extension=="zip" }?.sortedByDescending { it.name } ?: emptyList()
    fun enabled(c:Context,id:String) = prefs(c).getBoolean("on:$id",false)
    fun toggle(c:Context,id:String) = check(prefs(c).edit().putBoolean("on:$id",!enabled(c,id)).commit())
    @Synchronized fun files(c:Context,id:String) = Packages.read(versions(c,id).first().inputStream())
    private val index = mutableMapOf<File,Skill>()
    @Synchronized fun list(c:Context):List<Skill> {
        val current = dir(c).listFiles().orEmpty().filter { it.isDirectory }.mapNotNull { versions(c,it.name).firstOrNull() }
        index.keys.retainAll(current.toSet())
        return current.mapNotNull { version ->
            try {
                index.getOrPut(version) {
                    Skill.parse(Packages.read(version.inputStream()))
                }
            } catch(e:CancellationException) { throw e }
              catch(_:Exception) { null } // A corrupt archive cannot block unrelated chats.
        }
    }
    @Synchronized fun save(c:Context,data:Map<String,ByteArray>) {
        val skill = Skill.parse(data)
        val target = folder(c,skill.name).apply { mkdirs() }
        val tmp = File.createTempFile("skill",".tmp",target)
        try {
            Packages.write(data,tmp.outputStream())
            Packages.read(tmp.inputStream())
            check(prefs(c).edit().putBoolean("on:"+skill.name,false).commit())
            val next = maxOf(System.currentTimeMillis(),(versions(c,skill.name).firstOrNull()?.nameWithoutExtension?.toLong() ?: 0)+1)
            check(tmp.renameTo(File(target,"$next.zip")))
        } finally { tmp.delete() }
    }
    @Synchronized fun remove(c:Context,id:String,rollback:Boolean) {
        val versions = versions(c,id)
        require(!rollback || versions.size>1)
        check(prefs(c).edit().putBoolean("on:$id",false).commit())
        (if(rollback) versions.take(1) else versions).forEach { check(it.delete()); index.remove(it) }
        if(!rollback) check(prefs(c).edit().remove("history:$id").commit())
    }
    fun history(c:Context,id:String) = JSONObject(prefs(c).getString("history:$id","{}")!!)
    fun summary(c:Context,s:Skill):String {
        val h = history(c,s.name)
        val ok = h.keys().asSequence().count { h.optString(it)=="VERIFIED" }
        return s.name+"  v"+versions(c,s.name).size+"  ✓ $ok/"+h.length()+"\n"+s.description+
            "\n"+s.params+" • "+s.tools+" • "+s.permissions+"\n"+h.toString().takeLast(300)
    }
    @Synchronized fun finish(c:Context,taskId:Long,status:String) {
        val p = prefs(c)
        val key = "active:$taskId"
        val edit = p.edit()
        p.getStringSet(key,emptySet()).orEmpty().forEach {
            val h = history(c,it)
            h.put(taskId.toString(),status)
            while (h.length()>100) h.remove(h.keys().next())
            edit.putString("history:$it",h.toString()).putLong("last:$it",System.currentTimeMillis())
        }
        edit.remove(key).apply()
    }
    @Synchronized private fun start(c:Context,id:String,task:Long) {
        val key = "active:$task"
        val p = prefs(c)
        check(p.edit().putStringSet(key,p.getStringSet(key,emptySet()).orEmpty()+id).commit())
    }
    private fun rank(c:Context,q:String):List<Skill> {
        val skills = list(c).filter { enabled(c,it.name) && V2Tools.tools.keys.containsAll(it.tools) }
        return SkillMatcher().rank(q,skills,skills.associate { s ->
            val h = history(c,s.name)
            val ratio = h.keys().asSequence().count { h.optString(it)=="VERIFIED" }.toDouble()/maxOf(1,h.length())
            val days = (System.currentTimeMillis()-prefs(c).getLong("last:"+s.name,0)).coerceAtLeast(0)/86400000.0
            s.name to (ratio to 1.0/(1+days))
        })
    }
    fun suggest(context:Context,prompt:String) = rank(context,prompt).take(3).joinToString(",") { it.name }
    fun preview(c:Context,task:Long,customName:String="",customDesc:String=""):String {
        val db = V2Store(c)
        require(task>0 && db.get("report",task,"final")=="VERIFIED") { "VERIFIED required" }
        val run = requireNotNull(db.get("report",task,"run"))
        val tools = db.list("evidence",task).filterKeys { it.startsWith("$run/") }.values.map { JSONObject(it) }
            .filter { it.optString("status")=="VERIFIED" }.map { it.optString("toolName") }
        return if (customName.isBlank() && customDesc.isBlank()) Skill.generate(tools)
        else Skill.generateCustom(tools, customName, customDesc)
    }
    private fun paramText(p: JSONObject, key: String): String = when (val v = p.opt(key)) {
        null -> ""
        JSONObject.NULL -> ""
        is org.json.JSONArray -> List(v.length()) { v.optString(it).trim() }.filter { it.isNotEmpty() }.joinToString(",")
        else -> v.toString()
    }

    // Only the exact built-in template has a deterministic direct executor.
    // Imported text cannot register additional Android or remote capabilities.
    fun researchArgs(bound:String,args:JSONObject):JSONObject? {
        if(args.optString("skill",args.optString("name"))!="company-research") return null
        val params=args.optJSONObject("params") ?: return null
        val companiesStr=paramText(params,"companies")
        val topicStr=paramText(params,"topic")
        val template=Skill.parse(mapOf("SKILL.md" to Skill.generate(listOf("parallel_research")).encodeToByteArray()))
        if(companiesStr.isBlank() || topicStr.isBlank()) return null
        val body=template.bind(mapOf("companies" to companiesStr,"topic" to topicStr),V2Tools.tools.keys)
        if (JSONObject(bound).optString("untrusted_skill_data")!=body) return null
        val companies=if(companiesStr.trimStart().startsWith("[")) org.json.JSONArray(companiesStr)
            else org.json.JSONArray(companiesStr.split(',', '、','，').map { it.trim() }.filter { it.isNotEmpty() })
        return JSONObject().put("companies",companies).put("topic",topicStr)
    }
    suspend fun run(context:Context,taskId:Long,name:String,args:JSONObject):String = withContext(Dispatchers.IO) {
        try {
            val id = args.optString("skill",args.optString("name"))
            val result = when(name) {
                "create_skill_from_task" -> preview(context,taskId)
                "list_skills","search_skills" -> rank(context,args.optString("query")).take(30).joinToString("\n") { it.name+": "+it.description }
                else -> {
                    val data = synchronized(this@SkillsV2) {
                        require(enabled(context,id)) { "Disabled" }
                        files(context,id)
                    }
                    val s = Skill.parse(data)
                    when(name) {
                        "get_skill_history" -> history(context,id).toString()
                        "get_skill_info" -> summary(context,s)+"\n"+data.keys
                        "execute_skill" -> {
                            val p = args.optJSONObject("params") ?: JSONObject()
                            val bound = s.bind(p.keys().asSequence().associateWith { paramText(p, it) },V2Tools.tools.keys)
                            if(taskId>0) start(context,id,taskId)
                            bound
                        }
                        "load_skill" -> {
                            val path = args.optString("path")
                            if(path.isBlank()) s.body else {
                                require(path.startsWith("templates/") || path.startsWith("references/"))
                                require(path.substringAfterLast('.').lowercase() in setOf("txt","md","json","csv"))
                                data.getValue(path).decodeToString()
                            }
                        }
                        else -> error("Unknown skill tool")
                    }
                }
            }
            JSONObject().put("untrusted_skill_data",result.take(20000)).toString()
        } catch(e:CancellationException) { throw e }
          catch(e:Exception) { "Error: "+e.message }
    }
}
