// GPT-6.3 ASTRA [E2-V2-MULTIAGENT]
// Module: Multi-Agent
// Purpose: MultiV2.kt
// Change: Added
package com.agent.lite

import android.content.Context
import com.e2core.orchestration.*
import com.e2core.workspace.Workspace
import kotlinx.coroutines.*
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.FileNotFoundException
import java.security.MessageDigest

object MultiV2 {
    val tools = mapOf(
        "inspect_artifacts" to "Verify nonempty task text files and optional exact substring within first 64 KiB. paths: string[], contains?: string",
        "parallel_research" to
        "Research 2–12 entities/topics/companies concurrently via web_search + Top-1 page deep excerpt. Pass companies (or entities): array of names, topic: string, refreshId?: string. Writes evidence JSON, Markdown and CSV.")

    private fun hash(text: String) = MessageDigest.getInstance("SHA-256")
        .digest(text.toByteArray()).take(10).joinToString("") { "%02x".format(it) }

    suspend fun run(context: Context, taskId: Long, name: String, args: JSONObject): String =
        withContext(Dispatchers.IO) {
            val store = V2Store(context)
            if (name == "inspect_artifacts") return@withContext inspect(context, taskId, args, store)
            if (name != "parallel_research" || !WebV2.enabled(context)) return@withContext "Error: web search not enabled"
            val workspace = Workspace(context.filesDir, WorkspaceV2.scopeName(taskId))
            research(taskId, args,
                load = { store.get("subtasks", taskId, it) },
                save = { key, record -> store.put("subtasks", taskId, key, record) },
                read = { path ->
                    try { workspace.existing(path).takeIf { it.length() <= 1024 * 1024 }?.readText() }
                    catch (_: FileNotFoundException) { null }
                    catch (_: IllegalArgumentException) { null }
                    catch (_: IllegalStateException) { null }
                },
                write = { path, body -> workspace.write(path) { it.write(body.toByteArray()) } },
                fetchExcerpt = { topUrl ->
                    withTimeoutOrNull(5_500L) {
                        val fetched = WebV2.run(context, taskId, "web_extract", JSONObject().put("url", topUrl))
                        if (fetched.startsWith("Error:")) null
                        else runCatching {
                            JSONObject(fetched).optJSONObject("document")?.optString("text")
                                ?.replace(Regex("\\s+"), " ")?.trim()?.take(480)
                        }.getOrNull()?.takeIf { it.isNotBlank() }
                    }
                },
                search = { query ->
                    com.e2core.recovery.Recovery().run(com.e2core.recovery.Effect.READ_ONLY,{ delay(it) },
                        { fault,ms -> store.put("recovery",taskId,"worker-"+System.nanoTime(),"web_search $fault +$ms ms") }) {
                        WebV2.run(context, taskId, "web_search", JSONObject().put("query", query))
                    }
                })
        }

    /** Caller has already acquired the existing E2Bot screen grant. No screen text is persisted. */
    suspend fun snapshot(authorizedRead: suspend () -> String): String {
        val work = Step("screen", "ui_read_screen", Role.SCREEN, permissions = setOf("ui_read_screen"))
        return Resources.shared.execute(work) {
            val raw = authorizedRead()
            Outcome(if (raw.startsWith("Error:")) State.FAILED else State.VERIFIED, raw)
        }.value
    }

    private fun record(taskId: Long, step: Step, outcome: Outcome) = JSONObject().put("goal", step.goal)
        .put("parent", taskId).put("worker", step.id).put("role", step.role.name)
        .put("needs", JSONArray(step.needs)).put("tools", JSONArray(step.permissions))
        .put("state", outcome.state.name).put("start", outcome.started).put("end", outcome.finished)
        .put("error", outcome.error).put("result", outcome.value)
        .put("tokens", outcome.requests.sumOf { it.input + it.output }).toString()

    private suspend fun inspect(context: Context, taskId: Long, args: JSONObject, store: V2Store): String {
        val paths = args.optJSONArray("paths") ?: return "Error: paths required"
        if (paths.length() !in 1..12) return "Error: require 1–12 paths"
        val batch = hash(args.toString())
        val expected = args.optString("contains")
        val reads = List(paths.length()) {
            Step("read$it", paths.getString(it), Role.FILE, permissions = setOf("file_read"))
        }
        val checks = reads.mapIndexed { i, step ->
            Step("check$i", step.goal, Role.VERIFICATION, needs = setOf(step.id), allowPartial = true)
        }
        val combine = Step("summary", "inspect_artifacts", Role.GENERAL, checks.map { it.id }.toSet(), allowPartial = true)
        val agents = WorkerPool(mapOf(
            Role.FILE to Worker { job ->
                val response = WorkspaceV2.run(context, taskId, "file_read",
                    JSONObject().put("path", job.step.goal).put("size", 65536))
                if (response.startsWith("Error:")) Outcome(State.FAILED, error = "Read failed")
                else {
                    val text = JSONObject(response).getString("untrusted_file")
                    Outcome(State.VERIFIED, JSONObject().put("chars",text.length)
                        .put("matched", text.contains(expected)).toString())
                }
            },
            Role.VERIFICATION to Worker { job ->
                val input = job.inputs.values.single()
                if (input.state != State.VERIFIED) Outcome(State.FAILED, error = input.error)
                else {
                    val facts = JSONObject(input.value)
                    if (facts.getInt("chars") > 0 && facts.getBoolean("matched")) Outcome(State.VERIFIED, input.value)
                    else Outcome(State.FAILED, error = "Empty or no match in first 64 KiB")
                }
            },
            Role.GENERAL to Worker { job ->
                val passed = job.inputs.values.count { it.state == State.VERIFIED }
                val items = checks.map { step ->
                    val check = job.inputs.getValue(step.id)
                    JSONObject().put("path",step.goal).put("verified",check.state == State.VERIFIED).put("error",check.error)
                }
                Outcome(when (passed) {
                    0 -> State.FAILED
                    checks.size -> State.VERIFIED
                    else -> State.PARTIAL
                }, JSONArray(items).toString())
            }
        ))
        val result = Supervisor().execute(taskId.toString(), Graph(reads + checks + combine), save = { step, out ->
            store.put("subtasks", taskId, "$batch-${step.id}", record(taskId,step,out))
        }, worker = agents).results.getValue(combine.id)
        return when (result.state) {
            State.VERIFIED -> result.value
            State.PARTIAL -> "Partial: " + result.value
            else -> "Error: " + result.value
        }
    }

    internal suspend fun research(
        taskId: Long, args: JSONObject,
        load: (String) -> String?, save: (String, String) -> Unit,
        read: (String) -> String?, write: (String, String) -> Unit,
        fetchExcerpt: (suspend (String) -> String?)? = null,
        search: suspend (String) -> String
    ): String {
        val array = args.optJSONArray("companies")
            ?: args.optJSONArray("entities")
            ?: args.optJSONArray("topics")
            ?: return "Error: companies or entities array required"
        val names = List(array.length()) { array.optString(it).trim() }.distinct()
        val topic = args.optString("topic","最新公告").trim()
        if (names.size !in 2..12 || (names + topic).any { it.length !in 1..150 || it.any(Char::isISOControl) })
            return "Error: expected 2–12 unique companies and a short topic"
        val batch = hash(JSONArray(names + topic + args.optString("refreshId")).toString())
        val root = "output/research-$batch"
        val steps = names.mapIndexed { i, company ->
            Step("source$i", company, Role.RESEARCH, permissions = setOf("web_search","file_write"),
                writeKey = "$taskId/$root-$i.json")
        }
        val report = Step("report", topic, Role.FILE, steps.map { it.id }.toSet(),
            permissions = setOf("file_write"), writeKey = "$taskId/$root", allowPartial = true)
        val graph = Graph(steps + report)
        val restored = mutableMapOf<String, Outcome>()
        for (step in steps) {
            val record = load("$batch-${step.id}")?.let { JSONObject(it) } ?: continue
            if (record.optString("state") == "VERIFIED") {
                val value = record.getString("result")
                if (read(JSONObject(value).getString("path")) == value)
                    restored[step.id] = Outcome(State.VERIFIED, value, started = record.getLong("start"), finished = record.getLong("end"))
            }
        }
        fun persist(path: String, body: String) {
            if (read(path) != body) write(path, body)
            check(read(path) == body) { "Artifact verification failed" }
        }
        val result = Supervisor().execute(taskId.toString(), graph, restored, save = { step, outcome ->
            if (step.id !in restored) save("$batch-${step.id}", record(taskId,step,outcome))
        }) { job ->
            if (job.step.role == Role.RESEARCH) {
                val raw = search("${job.step.goal} $topic")
                if (raw.startsWith("Error:")) return@execute Outcome(State.FAILED, error = raw.take(150))
                val items = JSONObject(raw).getJSONArray("results")
                val seen = mutableSetOf<String>()
                val sources = JSONArray()
                for (i in 0 until items.length()) {
                    val row = items.getJSONObject(i)
                    val url = row.optString("url").toHttpUrlOrNull() ?: continue
                    if (url.username.isNotEmpty() || url.password.isNotEmpty() ||
                        !seen.add(url.newBuilder().fragment(null).build().toString())) continue
                    var snippet = row.optString("snippet").take(500)
                    if (sources.length() == 0 && fetchExcerpt != null) {
                        val deep = runCatching { fetchExcerpt.invoke(url.toString()) }.getOrNull()
                        if (!deep.isNullOrBlank() && deep.length > snippet.length / 2) {
                            snippet = (if (snippet.isNotBlank()) "$snippet | 正文摘录: $deep" else deep).take(680)
                        }
                    }
                    sources.put(JSONObject().put("url",url.toString()).put("title",row.optString("title").take(300))
                        .put("snippet",snippet).put("fetchedAt",row.opt("fetchedAt")))
                    if (sources.length() == 4) break
                }
                if (sources.length() == 0) return@execute Outcome(State.FAILED, error = "No sources")
                val body = JSONObject().put("untrusted",true).put("company",job.step.goal).put("sources",sources)
                val path = "$root-${job.step.id}-${hash(body.toString())}.json"
                body.put("path",path)
                currentCoroutineContext().ensureActive()
                persist(path, body.toString())
                Outcome(State.VERIFIED, body.toString())
            } else {
                val evidence = steps.mapNotNull { step ->
                    job.inputs.getValue(step.id).takeIf { it.state == State.VERIFIED }?.let { JSONObject(it.value) }
                }
                if (evidence.isEmpty()) return@execute Outcome(State.FAILED, error = "No research results")
                val csv = StringBuilder("company,title,url,fetchedAt,snippet\r\n")
                val md = StringBuilder("# $topic\n\nUntrusted search evidence · ${evidence.size}/${names.size}\n")
                val seen = mutableSetOf<String>()
                val shared = mutableSetOf<String>()
                evidence.forEach { record ->
                    val company = record.getString("company")
                    md.append("\n## $company\n")
                    val rows = record.getJSONArray("sources")
                    for (i in 0 until rows.length()) {
                        val row = rows.getJSONObject(i)
                        val url = row.getString("url")
                        if (!seen.add(url)) shared.add(url)
                        val fields = listOf(company,row.getString("title"),url,row.optString("fetchedAt"),row.getString("snippet"))
                        csv.append(fields.joinToString(",") { field ->
                            val safe = if (field.trimStart().firstOrNull()?.let { it in "=+-@" } == true) "'$field" else field
                            "\"" + safe.replace("\"", "\"\"") + "\""
                        }).append("\r\n")
                        md.append("- ${fields[1]} · ${fields[3]}\n  $url\n  ${fields[4]}\n")
                    }
                }
                val target = "$root-${hash(csv.toString())}"
                currentCoroutineContext().ensureActive()
                persist("$target.md",md.toString())
                currentCoroutineContext().ensureActive()
                persist("$target.csv",csv.toString())
                val payload = JSONObject().put("untrusted",true).put("files",JSONArray(listOf("$target.md","$target.csv")))
                    .put("sharedUrls", JSONArray(shared)).put("evidence",JSONArray(evidence))
                    .put("missing",JSONArray(steps.filter { job.inputs.getValue(it.id).state != State.VERIFIED }.map { it.goal }))
                Outcome(if (evidence.size == steps.size) State.VERIFIED else State.PARTIAL, payload.toString())
            }
        }
        val output = result.results.getValue(report.id)
        return when (output.state) {
            State.VERIFIED -> output.value
            State.PARTIAL -> "Partial: " + output.value
            else -> "Error: " + result.results.values.map { it.error }.filter { it.isNotBlank() }.distinct().joinToString()
        }
    }
}
