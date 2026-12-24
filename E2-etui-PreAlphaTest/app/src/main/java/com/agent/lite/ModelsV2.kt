// GPT-6.3 ASTRA [E2-V2-MODEL]
// Module: Model Router
// Purpose: ModelsV2.kt
// Change: Added
package com.agent.lite

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import com.e2core.models.*
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONArray
import org.json.JSONObject

object ModelsV2 {
    @Volatile private var prefs:SharedPreferences?=null
    fun init(context:Context) {
        prefs=context.applicationContext.getSharedPreferences("e2.models",Context.MODE_PRIVATE)
    }
    private const val alias="E2ModelSecrets"
    @Synchronized private fun cipher(value:String, encrypt:Boolean):String {
        if(value.isEmpty()) return ""
        val store=KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val key=store.getKey(alias,null) as? SecretKey ?: KeyGenerator.getInstance("AES","AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(alias,KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes("GCM").setEncryptionPaddings("NoPadding").build())
        }.generateKey()
        val c=Cipher.getInstance("AES/GCM/NoPadding")
        if(encrypt) {
            c.init(Cipher.ENCRYPT_MODE,key)
            return Base64.encodeToString(c.iv+c.doFinal(value.toByteArray()),Base64.NO_WRAP)
        }
        val bytes=Base64.decode(value,Base64.NO_WRAP)
        c.init(Cipher.DECRYPT_MODE,key,GCMParameterSpec(128,bytes,0,12))
        return String(c.doFinal(bytes,12,bytes.size-12),Charsets.UTF_8)
    }

    fun entries()=prefs?.all.orEmpty().filterKeys { it.startsWith("model.") }.values.map { JSONObject(it as String) }
    fun hasPrimary() = entries().any {
        it.optBoolean("allow") && it.optBoolean("stream") && (it.optBoolean("PRIMARY") || it.optString("id")==pin())
    }
    fun pin()=prefs?.getString("pin","").orEmpty()
    fun select(id:String) { prefs!!.edit().putString("pin",id).apply() }
    fun delete(id:String) {
        if(pin()==id) select("")
        prefs!!.edit().remove("model.$id").remove("health.$id").apply()
    }
    fun save(j:JSONObject,key:String) {
        val id=j.getString("id")
        val u=j.getString("url").toHttpUrl()
        require(u.username.isBlank() && u.password.isBlank() && u.query==null && u.fragment==null &&
            (u.isHttps || u.host in listOf("localhost","127.0.0.1","::1")))
        require(j.getString("name").isNotBlank() && j.getInt("timeout") in 1..600)
        val old=entries().find { it.getString("id")==id }
        val secret=if(key.isNotBlank()) cipher(key.trim(),true)
            else if(old?.getString("url")==j.getString("url")) old.optString("secret") else ""
        require(secret.isNotEmpty() || !u.isHttps)
        val updated=JSONObject(j.toString()).put("secret",secret)
        if(old!=null && old.getString("url")!=updated.getString("url")) updated.put("allow",false)
        if(!updated.optBoolean("allow") && pin()==id) select("")
        prefs!!.edit().putString("model.$id",updated.toString()).remove("health.$id").apply()
    }
    fun stillAllowed(j:JSONObject):Boolean {
        val id=j.getString("id")
        return id=="legacy" || (j.optBoolean("allow") &&
            prefs?.getString("model.$id",null)?.let { JSONObject(it).toString() }==j.toString())
    }
    fun health(id:String):ModelHealth {
        val j=JSONObject(prefs?.getString("health.$id","{}") ?: "{}")
        return ModelHealth(j.optInt("g"),j.optInt("b"),j.optLong("ms"),j.optInt("s"),j.optLong("until"))
    }
    @Synchronized fun record(id:String,ok:Boolean,ms:Long) {
        val h=health(id).record(ok,ms,System.currentTimeMillis())
        prefs?.edit()?.putString("health.$id",JSONObject().put("g",h.good).put("b",h.bad)
            .put("ms",h.totalMs).put("s",h.streak).put("until",h.until).toString())?.apply()
    }
    fun config(j:JSONObject,base:AppSettings)=base.copy(baseUrl=j.getString("url"),modelName=j.getString("name"),
        apiKey=cipher(j.optString("secret"),false),providerId="custom")

    fun supportsVision(settings: AppSettings): Boolean {
        val url = settings.baseUrl.trim().lowercase()
        val model = settings.modelName.trim().lowercase()
        if (url.contains("api.deepseek.com") && !model.contains("vl")) return false
        return settings.modelName.isNotBlank()
    }

    fun anyVisionCapable(base: AppSettings): Boolean =
        supportsVision(base) || entries().any { it.optBoolean("allow") && it.optBoolean("stream") && it.optBoolean("VISION") }

    fun route(messages:JSONArray,tools:Boolean,baseSettings:AppSettings?=null):List<JSONObject> {
        val extra=entries()
        val legacy=JSONObject().put("id","legacy")
        if(extra.isEmpty()) return listOf(legacy)
        val image=(0 until messages.length()).any { i ->
            val parts=messages.optJSONObject(i)?.optJSONArray("content")
            parts!=null && (0 until parts.length()).any { parts.optJSONObject(it)?.optString("type")=="image_url" }
        }
        val user=(messages.length()-1 downTo 0).asSequence().mapNotNull { messages.optJSONObject(it) }
            .firstOrNull { it.optString("role")=="user" }
        val role=Router.role(user?.optString("content").orEmpty().take(2048),image)
        val profiles=extra.map { j ->
            val id=j.getString("id")
            ModelProfile(id,Role.values().filter { j.optBoolean(it.name) }.toSet(),j.optBoolean("allow"),
                j.optBoolean("tools"),j.optBoolean("stream"),j.optBoolean("VISION"),j.optBoolean("json"),
                j.optBoolean("REASONING"),health(id))
        }
        val legacyVision=baseSettings?.let(::supportsVision) ?: true
        val primary=ModelProfile("legacy",if(profiles.any { it.authorized && Role.PRIMARY in it.roles })
            setOf(Role.FALLBACK) else setOf(Role.PRIMARY),true,vision=legacyVision,health=health("legacy"))
        val byId=(extra+legacy).associateBy { it.getString("id") }
        return Router.route(profiles+primary,role,tools,System.currentTimeMillis(),pin())
            .map { byId.getValue(it.id) }.ifEmpty { throw java.io.IOException("No healthy authorized model available") }
    }
}
