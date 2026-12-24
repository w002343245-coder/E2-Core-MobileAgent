// GPT-6.3 ASTRA [E2-V2-EVENT]
// Module: Event Engine
// Purpose: EventsV2.kt
// Change: Added
package com.agent.lite

import android.app.*
import android.content.*
import android.net.*
import android.os.BatteryManager
import androidx.core.content.ContextCompat
import com.e2core.events.EventMatcher
import kotlinx.coroutines.*
import org.json.JSONObject
import java.time.LocalTime
import java.util.UUID

object EventsV2 {
    const val ALARM="com.agent.lite.EVENT_V2"
    private val scope=CoroutineScope(SupervisorJob()+Dispatchers.IO+CoroutineExceptionHandler { _,e ->
        android.util.Log.w("EventsV2",e.javaClass.simpleName)
    })
    private const val prefix="[E2 Automation "
    private var started=false
    val tools=mapOf(
        "create_event_rule" to "Create disabled draft. Show preview, user enables in Automation. type: ${EventMatcher.types}, action: E2Bot prompt (optional {code} inserts pickup digits), time HH:mm for TIME, condition:{field:text|package|charging|network|battery,op:CONTAINS|EQUALS|GREATER_THAN|REGEX|AND|OR|NOT,value:string,children:array}, cooldown seconds, consecutive count, priority integer",
        "list_event_rules" to "List automation rules",
        "update_event_rule" to "id plus fields of create_event_rule. Disables until manually approved.",
        "delete_event_rule" to "Delete by id",
        "enable_event_rule" to "Show approval preview by id; requires manual activation in Automation",
        "disable_event_rule" to "Pause by id",
        "test_event_rule" to "Dry run condition by id and text",
        "get_event_history" to "Recent event task history by id"
    )
    private fun prefs(c:Context)=c.getSharedPreferences("event_rules_v2",0)
    @Synchronized fun list(c:Context)=prefs(c).all.values.map { JSONObject(it.toString()) }.sortedByDescending { it.optInt("priority") }
    private fun save(c:Context,r:JSONObject) {
        check(prefs(c).edit().putString(r.getString("id"),r.toString()).commit())
    }
    suspend fun run(context:Context,taskId:Long,name:String,args:JSONObject):String=withContext(Dispatchers.IO) {
        try { edit(context,name,args,false) }
        catch(e:CancellationException){throw e}
        catch(e:Exception){"Error: "+e.message}
    }
    @Synchronized fun edit(c:Context,name:String,a:JSONObject,local:Boolean):String {
        val id=a.optString("id")
        val rows=list(c)
        if(name=="list_event_rules") return rows.toString()
        val r=if(name=="create_event_rule") {
            require(rows.size<64)
            JSONObject().put("id",UUID.randomUUID().toString())
        } else rows.first { it.getString("id")==id }
        when(name){
            "create_event_rule","update_event_rule" -> {
                for(k in listOf("type","action","time","condition","cooldown","consecutive","priority","debounceMs"))
                    if(a.has(k)) r.put(k,a.get(k))
                require(r.getString("type") in EventMatcher.types && r.getString("action").isNotBlank() && r.toString().length<16000)
                if(r.getString("type")=="TIME") LocalTime.parse(r.getString("time"))
                if(!r.has("condition")) r.put("condition",JSONObject())
                EventMatcher.matches(r.getJSONObject("condition"),mapOf("text" to ""))
                r.put("enabled",false).put("revision",UUID.randomUUID().toString()).remove("recent")
            }
            "enable_event_rule" -> if(!local) return "Error: Approve manually in Automation: $r" else {
                require(a.getString("revision")==r.getString("revision")) { "Rule changed. Refresh before enabling." }
                r.put("enabled",true)
            }
            "disable_event_rule" -> r.put("enabled",false)
            "delete_event_rule" -> {
                check(prefs(c).edit().remove(id).commit())
                schedule(c,id,null)
                return "Deleted $id"
            }
            "get_event_history" -> return r.optString("history","[]")
            "test_event_rule" -> return EventMatcher.matches(r.getJSONObject("condition"),a.keys().asSequence().associateWith { a.optString(it) }).toString()
            else -> error("Unknown rule action")
        }
        save(c,r)
        daily(c,r)
        return r.toString()
    }
    private fun schedule(c:Context,id:String,at:Long?) {
        val i=Intent(c,E2TaskReceiver::class.java).setAction(ALARM).setData(Uri.parse("e2event://alarm/$id"))
        val pi=PendingIntent.getBroadcast(c,0,i,PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val am=c.getSystemService(AlarmManager::class.java) ?: return
        if(at==null) am.cancel(pi) else am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP,at,pi)
    }
    private fun daily(c:Context,r:JSONObject) {
        val time=if(r.optBoolean("enabled") && r.optString("type")=="TIME") LocalTime.parse(r.getString("time")) else null
        schedule(c,r.getString("id"),time?.let { ScheduledTaskManager.computeNextTriggerMillis(it.hour,it.minute) })
    }
    fun scheduleWeb(context:Context)=schedule(context,"web",System.currentTimeMillis()+3600000)
    suspend fun alarm(c:Context,uri:String) {
        val id=uri.substringAfterLast("/")
        if(id=="web"){
            if(WebV2.hasMonitors(c)){
                scheduleWeb(c)
                WebV2.poll(c)
            }
        } else {
            val r=list(c).firstOrNull { it.getString("id")==id && it.optBoolean("enabled") && it.optString("type")=="TIME" } ?: return
            daily(c,r)
            dispatch(c,"TIME",r.getString("time"),id,"")
        }
    }
    fun start(context:Context) {
        val c=context.applicationContext
        scope.launch {
            synchronized(this@EventsV2){
                if(started)return@launch
                started=true
            }
            list(c).forEach { daily(c,it) }
            if(WebV2.hasMonitors(c)) scheduleWeb(c)
            val cm=c.getSystemService(ConnectivityManager::class.java)
            cm?.registerDefaultNetworkCallback(object:ConnectivityManager.NetworkCallback(){
                override fun onAvailable(network:Network){emit(c,"NETWORK","")}
                override fun onLost(network:Network){emit(c,"NETWORK","")}
            })
            ContextCompat.registerReceiver(c,object:BroadcastReceiver(){
                var last=""
                var lastLevel=Int.MIN_VALUE
                override fun onReceive(ctx:Context,i:Intent){
                    val charging=c.getSystemService(BatteryManager::class.java)?.isCharging.toString()
                    if(last!=charging){
                        last=charging
                        emit(c,"CHARGING",charging,"charging:$charging")
                    }
                    val level=i.getIntExtra("level",-1)
                    if(level!=lastLevel){
                        lastLevel=level
                        emit(c,"BATTERY",level.toString(),"battery:$level")
                    }
                }
            },IntentFilter(Intent.ACTION_BATTERY_CHANGED),ContextCompat.RECEIVER_NOT_EXPORTED)
        }
    }
    fun webChange(context:Context,url:String,summary:String)=emit(context,"WEB_CHANGE","$url $summary")
    fun emit(context:Context,type:String,text:String,key:String="",pkg:String=""){
        val c=context.applicationContext
        scope.launch { dispatch(c,type,text,key,pkg) }
    }
    @Synchronized internal fun dispatch(c:Context,type:String,text:String,key:String,pkg:String,
        submit:(String)->Long = { E2BotEngine.getShared(c).submitTask(it).id }){
        if(type=="NOTIFICATION" && (pkg==c.packageName || pkg=="com.android.systemui")) return
        val rows=list(c).filter {
            it.optBoolean("enabled") && (type!="TIME" || it.optString("id")==key) &&
                (it.optString("type")==type || (it.optString("type")=="COMPOSITE" && type in setOf("NETWORK","BATTERY","CHARGING")))
        }
        if(rows.isEmpty())return
        val cm=c.getSystemService(ConnectivityManager::class.java)
        val caps=cm?.getNetworkCapabilities(cm.activeNetwork)
        val network=when {
            caps==null -> "offline"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
            else -> "online"
        }
        val bm=c.getSystemService(BatteryManager::class.java)
        val fields=mapOf("type" to type,"text" to if(type=="NETWORK") network else text,"package" to pkg,
            "network" to network,"charging" to bm?.isCharging.toString(),
            "battery" to bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY).toString())
        val now=System.currentTimeMillis()
        val actions=mutableSetOf<String>()
        for(r in rows){
            val code=EventMatcher.code(text)
            val action=r.getString("action")
            if("{code}" in action && code.isBlank())continue
            if(action in actions)continue
            val accepted=EventMatcher.accept(r,fields,"$type:${key.ifEmpty { now.toString() }}",now)
            save(c,r)
            if(!accepted || !actions.add(action))continue
            val id=r.getString("id")
            val result=try { submit("$prefix$id] "+action.replace("{code}",code)) }
                catch(e:CancellationException){throw e}
                catch(_:Exception){r.put("failed",r.optInt("failed")+1); -1L}
            val history=r.optJSONArray("history") ?: org.json.JSONArray()
            history.put("$now $type #$result")
            while(history.length()>20) history.remove(0)
            save(c,r.put("history",history))
        }
    }
    fun finished(context:Context,task:E2BotTask){
        if(task.status==E2BotTaskStatus.COMPLETED && task.resultText.startsWith("【任务目标尚未核实"))return
        val ok=task.status==E2BotTaskStatus.COMPLETED
        if(!ok && task.status!=E2BotTaskStatus.FAILED)return
        if(task.prompt.startsWith(prefix)){
            val id=task.prompt.removePrefix(prefix).substringBefore("]")
            scope.launch {
                synchronized(this@EventsV2) {
                    val r=list(context).firstOrNull { it.optString("id")==id } ?: return@launch
                    if(r.optLong("lastResult")==task.id)return@launch
                    val field=if(ok)"completed" else "failed"
                    save(context,r.put(field,r.optInt(field)+1).put("lastResult",task.id))
                }
            }
        } else emit(context,if(ok)"TASK_COMPLETED" else "TASK_FAILED",task.title,task.id.toString())
    }
}


