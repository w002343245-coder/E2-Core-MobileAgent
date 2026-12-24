// GPT-6.3 ASTRA [BENCH] BEGIN
// Purpose: AlgorithmBenchmark
package com.agent.lite

import com.e2core.loop.api.LoopDetectionEngine
import com.e2core.loop.model.ExecutionStep
import com.e2core.verification.api.TaskVerificationEngine
import com.e2core.verification.model.*
import com.e2core.grounding.api.UiGroundingEngine
import com.e2core.grounding.model.*
import com.e2core.router.api.ToolRoutingEngine
import com.e2core.router.model.*
import com.e2core.planning.api.PlanningEngine
import com.e2core.planning.model.*
import com.e2core.experience.api.ExperienceEngine
import com.e2core.experience.model.*
import com.e2core.contracts.model.Status
import com.e2core.lrunlp.api.LruNlpEngine
import java.io.File
import java.lang.management.ManagementFactory
import org.junit.Test
import org.json.JSONObject

/** Host JVM. Allocation is current-thread delta. Heap is the sampled whole test heap. */
class AlgorithmBenchmark {
    @Volatile private var sink: Any? = null
    private fun measure(tag: String, action: (Int) -> Any) {
        val bean = ManagementFactory.getThreadMXBean()
        val method = runCatching { Class.forName("com.sun.management.ThreadMXBean")
            .getMethod("getCurrentThreadAllocatedBytes") }.getOrNull()
        fun bytes() = runCatching { method?.invoke(bean) as Long }.getOrDefault(-1L)
        val runtime = Runtime.getRuntime()
        repeat(60) { sink = action(it) }
        val times = LongArray(300)
        var peak = 0L
        val startBytes = bytes()
        for (i in times.indices) {
            val t = System.nanoTime()
            sink = action(i)
            times[i] = System.nanoTime() - t
            peak = maxOf(peak,runtime.totalMemory()-runtime.freeMemory())
        }
        val allocation = if (startBytes < 0) -1 else (bytes()-startBytes)/times.size
        times.sort()
        println("BENCH $tag ns p50=${times[149]} p95=${times[284]} p99=${times[296]} mean=${times.average().toLong()} allocB=$allocation heapB=$peak")
    }

    @Test fun labeledScenarios() {
        fun stats(tag: String, labels: List<Pair<Boolean,Boolean>>) {
            val tp = labels.count { it.first && it.second }
            val tn = labels.count { !it.first && !it.second }
            val fp = labels.count { !it.first && it.second }
            val fn = labels.count { it.first && !it.second }
            println("QUALITY $tag tp=$tp tn=$tn fp=$fp fn=$fn")
            check(fp == 0 && fn == 0)
        }
        val loop = LoopDetectionEngine.create()
        val loops = listOf("aaa","abab","abcabc","abca","abc","abcd","abbabb","ababcd")
        val expected = listOf(true,true,true,false,false,false,true,false)
        stats("loop",loops.mapIndexed { i,path ->
            loop.reset()
            path.forEach { loop.observe(ExecutionStep(it.toString())) }
            expected[i] to (loop.evaluate().level != com.e2core.loop.model.Level.NORMAL)
        })
        val engine = UiGroundingEngine.create()
        val base = UiNode(1,"row","选择","","Button",Bounds(0,0,50,50),clickable=true)
        fun page(items: List<UiNode>) = UiSnapshot("s","app",1,0,1000,1000,items,"")
        val target = UiTarget(page(listOf(base)),base)
        stats("match",List(100) { i ->
            val moved = base.copy(nodeId=2,bounds=Bounds(i*4,i*5,i*4+50,i*5+50))
            val items = when (i%4) {
                0,1 -> listOf(base.copy(text="其他"),moved)
                2 -> listOf(base.copy(text="其他"))
                else -> listOf(base,moved)
            }
            val result = engine.match(target,page(items))
            (i%4 < 2) to (!result.requiresReobservation && result.bestCandidate == moved)
        })
        val verifier = TaskVerificationEngine.create()
        val goal = TaskGoal(Condition(Op.PACKAGE_MATCH,expected="app"))
        stats("verify",Source.entries.flatMap { source ->
            listOf("app","other").map { pkg ->
                val evidence = ExecutionEvidence(source,mapOf("package" to pkg))
                (source == Source.SCREEN && pkg == "app") to (verifier.verifyGoal(goal,listOf(evidence)).status == Status.VERIFIED)
            }
        })
    }
    @Test fun core() {
        val loop = LoopDetectionEngine.create()
        measure("loop") { loop.observe(ExecutionStep("read",mapOf("page" to "$it"),"item $it",structure="screen$it")) }
        val verifier = TaskVerificationEngine.create()
        val goal = TaskGoal(Condition(Op.ALL_OF,children=listOf(Condition(Op.PACKAGE_MATCH,expected="app"),
            Condition(Op.EXISTS,"result"))))
        val evidence = listOf(ExecutionEvidence(Source.SCREEN,mapOf("package" to "app","result" to "ok")))
        measure("verify") { verifier.verifyGoal(goal,evidence) }
        val ground = UiGroundingEngine.create()
        val nodes = List(100) { UiNode(it,"row","商品条目$it","","Button",Bounds(0,it*10,100,it*10+10),clickable=true) }
        val screen = UiSnapshot("id","app",1,1,100,1000,nodes,"")
        measure("ground100") { ground.match(UiTarget(screen,nodes[it%100]),screen) }
        val planner = PlanningEngine.create()
        val graph = TaskPlan("demo",List(100) { PlanStep("$it","task",if (it == 0) emptySet() else setOf((it-1).toString())) })
        measure("dag100") { planner.validate(graph) }
        val experience = ExperienceEngine.create(ExperienceEngine.inMemory())
        val q = ExperienceQuery(IntentType.DEVICE,"app",1)
        repeat(1000) { experience.record(ExperienceEvent("$it",q,listOf("t" + it%20),100,Status.VERIFIED)) }
        measure("experience1000") { experience.retrieve(q) }
    }

    // Literal relevance judgments independent of generated function names.
    private val labels = listOf(
        "明天上海会下雨吗" to 0,"查看剩余电量" to 1,"what meetings do I have tomorrow" to 2,
        "收件箱里有几封未读邮件" to 3,"播放我收藏的音乐" to 4,"把这段日语翻译成中文" to 5,
        "scan the QR on this parcel" to 6,"帮我查快递到哪了" to 7,"find a train to Sydney" to 8,
        "查今天澳元汇率" to 9,"给我算一下平方根" to 10,"retrieve my sleep duration" to 11,
        "看一下最近的通话记录" to 12,"PDF 转成图片" to 13,"找附近的充电站" to 14,
        "what is the air quality" to 15,"列出蓝牙设备" to 16,"为照片添加水印" to 17,
        "查一下 CPU 温度" to 18,"show unread SMS" to 19,
        "查询电量和澳元汇率" to 1,"查询电量和澳元汇率" to 9,
        "weather 和 air quality" to 0,"weather 和 air quality" to 15)
    private val descriptions = listOf(
        "城市天气预报 降雨 下雨 weather forecast","电池电量百分比 battery charge","日程会议 calendar meetings",
        "邮件收件箱搜索 unread email","收藏音乐播放列表 playlist","语言翻译 translate languages",
        "摄像头扫描二维码 scan QR code","物流快递轨迹 parcel tracking","rail train timetable 火车票",
        "货币汇率换算 foreign exchange","数学开方 平方根 calculator","睡眠时长 sleep duration",
        "通话记录查询 call history","PDF 文件转图片转换器","电动车充电站地图","空气质量 air quality AQI",
        "蓝牙设备扫描 bluetooth","图像水印编辑 watermark","CPU 温度监控 temperature","短信未读统计 unread SMS")
    private val holdout = listOf(
        "will the weather change on Saturday" to 0, "手机现在还有多少电" to 1,
        "周二早上安排了什么会议" to 2, "any new email from the team" to 3,
        "放首音乐吧" to 4, "translate a short memo" to 5, "帮我识别二维码" to 6,
        "我的包裹物流更新了吗" to 7, "火车票还有吗" to 8, "foreign exchange quote please" to 9,
        "能算开方吗" to 10, "how long did I sleep" to 11, "昨天的通话清单" to 12,
        "将 PDF 导出成图片" to 13, "周围有没有电动车充电的地方" to 14, "AQI for the city" to 15,
        "scan bluetooth peripherals" to 16, "add watermark to image" to 17,
        "check processor temperature" to 18, "帮忙统计短信" to 19)
    private fun loadVocabBytes(): ByteArray {
        for (aar in listOf(File("libs/lru-nlp-engine-release.aar"), File("app/libs/lru-nlp-engine-release.aar"))) {
            if (aar.isFile) {
                java.util.zip.ZipFile(aar).use { zip ->
                    val entry = zip.getEntry("assets/${LruNlpEngine.ASSET_VOCAB_NAME}")
                    if (entry != null) return zip.getInputStream(entry).use { it.readBytes() }
                }
            }
        }
        val candidates = listOf(
            File("../lru-nlp-engine/src/main/assets/cl100k_base.tiktoken"),
            File("lru-nlp-engine/src/main/assets/cl100k_base.tiktoken")
        )
        return candidates.first { it.exists() }.readBytes()
    }

    @Test fun retrieval() {
        val router = ToolRoutingEngine.create()
        val counter = LruNlpEngine.createExactStrict(loadVocabBytes()).tokenCounter
        val domains = listOf("meeting notes","天气历史","照片归档","日程提醒","设备设置","parcel price","音乐下载","汇率历史走势","battery health","PDF 签名",
            "物流报表","短信模板","邮件签名","蓝牙配对","温度设置","通话限制","睡眠建议","收藏夹","文件列表","语言检测")
        val tools = List(1000) {
            val desc = descriptions.getOrNull(it) ?: domains[it%domains.size] + " workspace " + it/domains.size
            ToolDescriptor("$it","fn_$it",desc,JSONObject().put("type","object").put("properties",JSONObject()).toString())
        }
        fun tokens(tool: ToolDescriptor) = counter.count(JSONObject().put("type","function").put("function",
            JSONObject().put("name",tool.name).put("description",tool.description)
                .put("parameters",JSONObject(tool.parameters))).toString())
        val costs = tools.associate { it.id to tokens(it) }
        for (size in listOf(10,100,500,1000)) {
            val corpus = tools.take(size)
            router.index(corpus)
            val allowed = corpus.map { it.id }.toSet()
            val queries = labels.filter { it.second < size }
            val requests = queries.map { RoutingRequest(it.first,allowed,limit=10) }
            val outputs = requests.map { router.route(it) }
            val hits = queries.indices.count { queries[it].second.toString() in outputs[it].ids }
            val selected = outputs.map { r -> r.ids.sumOf { costs.getValue(it) } }.average()
            val total = allowed.sumOf { costs.getValue(it) }
            println("RECALL n=$size hits=$hits/${queries.size} full=$total top10=$selected saved=${1-selected/total}")
            if (size == 1000) {
                val missed = holdout.filter { (text,id) ->
                    id.toString() !in router.route(RoutingRequest(text,allowed,limit=10)).ids
                }
                println("HOLDOUT missIds=" + missed.map { it.second } + " / " + holdout.size)
                check(hits.toDouble()/queries.size >= .95 && selected/total <= .20)
            }
            measure("route$size") { router.route(requests[it%requests.size]) }
        }
    }
}
// GPT-6.3 ASTRA [BENCH] END
