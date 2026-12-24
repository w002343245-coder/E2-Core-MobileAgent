// GPT-6.3 ASTRA [E2-V2-INTEGRATION]
// Module: INTEGRATION
// Purpose: Integrate V2 runtime
// Change: Added
package com.agent.lite

import android.content.Context
import org.json.JSONObject

internal object V2Tools {
    val tools by lazy { WebV2.tools + WorkspaceV2.tools + EventsV2.tools + SkillsV2.tools + MultiV2.tools }
    val reads = setOf("web_fetch","web_extract","web_compare","web_news","web_search","file_read",
        "file_list","file_info","file_search","file_exists","workspace_list_artifacts","list_skills",
        "search_skills","load_skill","get_skill_info","get_skill_history","get_event_history",
        "list_event_rules","test_event_rule","inspect_artifacts")
    val sensitive = setOf("delete_event_rule","update_event_rule","disable_event_rule","enable_event_rule",
        "web_monitor","execute_skill")
    fun preferred(prompt:String,skill:Boolean) = buildList {
        if (Regex("公告|公司|对比|调研|companies|entities|research",RegexOption.IGNORE_CASE).containsMatchIn(prompt)) add("parallel_research")
        if (Regex("网页|新闻|上网|搜索|公告|https?://|web|news",RegexOption.IGNORE_CASE).containsMatchIn(prompt)) addAll(WebV2.tools.keys)
        if (Regex("文件|报告|写入|清单|文档|表格|导出|file|csv|pdf|xlsx|excel|docx|word|markdown",RegexOption.IGNORE_CASE).containsMatchIn(prompt)) {
            addAll(WorkspaceV2.tools.keys)
            add("inspect_artifacts")
        }
        if (Regex("规则|自动化|收到|充电|通知|event|automation",RegexOption.IGNORE_CASE).containsMatchIn(prompt)) addAll(EventsV2.tools.keys)
        if (skill || Regex("技能|skill",RegexOption.IGNORE_CASE).containsMatchIn(prompt)) addAll(SkillsV2.tools.keys)
    }
    private val eventArgs = "type action condition? time? cooldown? consecutive? priority? debounceMs?"
    private fun arguments(name:String):String = when(name) {
        "web_search","web_news","file_search","search_skills" -> "query"
        "web_fetch","web_extract" -> "url"
        "web_download" -> "url filename"
        "web_compare" -> "urls"
        "web_monitor" -> "url remove?"
        "file_write" -> "path content schema? title?"
        "generate_pdf","generate_spreadsheet","generate_document" -> "path content title?"
        "file_append" -> "path content"
        "file_read" -> "path offset? size?"
        "file_copy","file_move","file_unzip" -> "path to"
        "file_delete","file_export","file_share","file_exists","file_info" -> "path"
        "file_zip" -> "paths to"
        "inspect_artifacts" -> "paths contains?"
        "parallel_research" -> "companies? entities? topic? refreshId?"
        "create_event_rule" -> eventArgs
        "update_event_rule" -> "id type? action? condition? time? cooldown? consecutive? priority? debounceMs?"
        "test_event_rule" -> "id text?"
        "enable_event_rule","disable_event_rule","delete_event_rule","get_event_history" -> "id"
        "get_skill_history","get_skill_info" -> "skill"
        "execute_skill" -> "skill params?"
        "load_skill" -> "skill path?"
        else -> "reason?"
    }
    fun schemas() = tools.map { (name,description) ->
        val fields = JSONObject()
        val required = org.json.JSONArray()
        for (arg in arguments(name).split(' ')) {
            val field=arg.removeSuffix("?")
            if(field==arg) required.put(field)
            val type = when(field) {
                "companies","entities","paths","urls" -> "array"
                "priority","debounceMs","cooldown","consecutive","offset","size" -> "integer"
                "params","condition","schema" -> "object"
                "remove" -> "boolean"
                else -> "string"
            }
            val propSchema = JSONObject().put("type",type).apply {
                when (field) {
                    "companies","entities","paths","urls" ->
                        put("items",JSONObject().put("type","string"))
                    "condition" -> put("properties", JSONObject()
                        .put("field", JSONObject().put("type", "string").put("description", "text|package|charging|network|battery"))
                        .put("op", JSONObject().put("type", "string").put("description", "CONTAINS|EQUALS|GREATER_THAN|REGEX|AND|OR|NOT"))
                        .put("value", JSONObject().put("type", "string")))
                    "params" -> put("properties", JSONObject()
                        .put("companies", JSONObject().put("type", "string"))
                        .put("topic", JSONObject().put("type", "string"))
                        .put("query", JSONObject().put("type", "string")))
                    "schema" -> put("properties", JSONObject()
                        .put("type", JSONObject().put("type", "string"))
                        .put("required", JSONObject().put("type", "array").put("items", JSONObject().put("type", "string"))))
                }
            }
            fields.put(field, propSchema)
        }
        val paramObj = JSONObject().put("type","object").put("properties",fields)
        if (required.length() > 0) paramObj.put("required", required)
        JSONObject().put("type","function").put("function",JSONObject().put("name",name)
            .put("description",description).put("parameters",paramObj))
    }
    fun available(name:String,id:Long,scheduled:Boolean) = when {
        scheduled && name !in reads -> false
        id>0 && name=="create_event_rule" -> false
        id == 0L && (name in WorkspaceV2.tools || name in MultiV2.tools || name in setOf("web_download","create_skill_from_task")) -> false
        id < 0L && name == "create_skill_from_task" -> false
        id > 0 && name in sensitive && name != "execute_skill" -> false
        else -> true
    }
    suspend fun execute(c:Context,id:Long,name:String,args:JSONObject,allowed:Set<String>):String {
        if (name == "parallel_research" && !allowed.containsAll(listOf("web_search","file_write")) ||
            name == "inspect_artifacts" && "file_read" !in allowed) return "Error: Missing dependency permission"
        return when(name) {
            in WebV2.tools -> WebV2.run(c,id,name,args)
            in WorkspaceV2.tools -> WorkspaceV2.run(c,id,name,args)
            in SkillsV2.tools -> {
                if (name=="execute_skill") {
                    val skillName=args.optString("skill",args.optString("name"))
                    val deps=try { com.e2core.skill.Skill.parse(SkillsV2.files(c,skillName)).tools }
                        catch(e:kotlinx.coroutines.CancellationException) { throw e }
                        catch(_:Exception) { return "Error: Cannot load skill" }
                    if (!allowed.containsAll(deps)) return "Error: Missing skill tool permissions"
                }
                val bound=SkillsV2.run(c,id,name,args)
                if (name!="execute_skill" || id<=0 || bound.startsWith("Error:")) return bound
                val research=try { SkillsV2.researchArgs(bound,args) }
                    catch(_:org.json.JSONException) { return "Error: Invalid companies array" } ?: return bound
                if (!allowed.containsAll(listOf("parallel_research","file_write","web_search")))
                    return "Error: Missing research dependencies"
                MultiV2.run(c,id,"parallel_research",research)
            }
            in EventsV2.tools -> EventsV2.run(c,id,name,args)
            in MultiV2.tools -> MultiV2.run(c,id,name,args)
            else -> "Error: Unknown tool"
        }
    }
}
