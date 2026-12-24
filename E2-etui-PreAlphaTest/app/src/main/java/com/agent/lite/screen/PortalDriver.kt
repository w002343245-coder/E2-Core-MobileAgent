package com.agent.lite.screen

import android.graphics.Rect
import android.util.Base64
import com.agent.lite.RawUiNodeData
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * Optional loopback HTTP Portal client (`127.0.0.1:$port`) adapted from Freefall's `PortalClient.kt`
 * using `OkHttpClient` and `org.json`. Allows E2 Core to interoperate with local DroidRun/Freefall Portal servers.
 */
class PortalDriver(
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(2, TimeUnit.SECONDS)
        .readTimeout(6, TimeUnit.SECONDS)
        .writeTimeout(4, TimeUnit.SECONDS)
        .build()
) {
    private val jsonMedia = "application/json; charset=utf-8".toMediaType()

    private fun baseUrl(port: Int): String = "http://127.0.0.1:${port.coerceIn(1024, 65535)}"

    private fun Request.Builder.auth(token: String): Request.Builder {
        if (token.isNotBlank()) {
            addHeader("Authorization", "Bearer ${token.trim()}")
        }
        return this
    }

    suspend fun ping(port: Int, token: String): Boolean = withContext(Dispatchers.IO) {
        val req = Request.Builder()
            .url("${baseUrl(port)}/ping")
            .auth(token)
            .get()
            .build()
        val ok = runCatching {
            client.newCall(req).execute().use { it.isSuccessful }
        }.getOrDefault(false)
        if (ok) return@withContext true

        val verReq = Request.Builder()
            .url("${baseUrl(port)}/version")
            .auth(token)
            .get()
            .build()
        runCatching {
            client.newCall(verReq).execute().use { it.isSuccessful }
        }.getOrDefault(false)
    }

    suspend fun fetchRawNodes(port: Int, token: String): Pair<String, List<RawUiNodeData>>? = withContext(Dispatchers.IO) {
        for (path in listOf("/state", "/a11y_tree")) {
            val req = Request.Builder()
                .url("${baseUrl(port)}$path")
                .auth(token)
                .get()
                .build()
            val body = runCatching {
                client.newCall(req).execute().use { resp ->
                    if (resp.isSuccessful) resp.body?.string() else null
                }
            }.getOrNull() ?: continue

            val parsed = runCatching { parsePortalTreeJson(body) }.getOrNull()
            if (parsed != null) return@withContext parsed
        }
        null
    }

    suspend fun postCommand(port: Int, token: String, endpointPath: String, payload: JSONObject): Boolean =
        withContext(Dispatchers.IO) {
            val cleanPath = if (endpointPath.startsWith("/")) endpointPath else "/$endpointPath"
            val req = Request.Builder()
                .url("${baseUrl(port)}$cleanPath")
                .auth(token)
                .post(payload.toString().toRequestBody(jsonMedia))
                .build()
            runCatching {
                client.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@use false
                    val txt = resp.body?.string().orEmpty().trim()
                    if (txt.startsWith("{")) {
                        val obj = JSONObject(txt)
                        when {
                            obj.has("ok") -> obj.optBoolean("ok", false)
                            obj.has("status") -> {
                                val st = obj.optString("status", "")
                                st.equals("success", ignoreCase = true) || st.equals("ok", ignoreCase = true)
                            }
                            obj.has("error") -> obj.isNull("error") || obj.optString("error").isBlank()
                            else -> true
                        }
                    } else {
                        true
                    }
                }
            }.getOrDefault(false)
        }

    suspend fun captureScreenshotJpeg(port: Int, token: String): ByteArray? = withContext(Dispatchers.IO) {
        val req = Request.Builder()
            .url("${baseUrl(port)}/screenshot?hideOverlay=true")
            .auth(token)
            .get()
            .build()
        runCatching {
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                val contentType = resp.header("Content-Type").orEmpty()
                val rawBytes = resp.body?.bytes() ?: return@use null
                if (contentType.contains("image/", ignoreCase = true) || (rawBytes.size > 4 && rawBytes[0] == 0xFF.toByte())) {
                    rawBytes
                } else {
                    val json = JSONObject(String(rawBytes, Charsets.UTF_8))
                    val b64 = json.optString("data").ifBlank { json.optString("result") }
                    if (b64.isNotBlank()) Base64.decode(b64, Base64.DEFAULT) else null
                }
            }
        }.getOrNull()
    }

    internal fun parsePortalTreeJson(rawJson: String): Pair<String, List<RawUiNodeData>> {
        val trimmed = rawJson.trim()
        val out = ArrayList<RawUiNodeData>(64)
        var fgPkg = "portal.app"

        fun collectObj(obj: JSONObject, depth: Int) {
            if (depth > 36 || out.size >= 360) return
            val pkg = obj.optString("packageName").ifBlank { obj.optString("pkg") }
            if (pkg.isNotBlank() && fgPkg == "portal.app") fgPkg = pkg

            val boundsStr = obj.optString("boundsInScreen").ifBlank { obj.optString("bounds") }
            val rect = when {
                obj.has("l") && obj.has("r") -> Rect(obj.optInt("l"), obj.optInt("t"), obj.optInt("r"), obj.optInt("b"))
                boundsStr.isNotBlank() -> parseBoundsString(boundsStr)
                else -> {
                    val bObj = obj.optJSONObject("boundsInScreen") ?: obj.optJSONObject("bounds")
                    if (bObj != null) {
                        Rect(
                            bObj.optInt("left", 0),
                            bObj.optInt("top", 0),
                            bObj.optInt("right", 0),
                            bObj.optInt("bottom", 0)
                        )
                    } else Rect(0, 0, 0, 0)
                }
            }

            out.add(
                RawUiNodeData(
                    className = obj.optString("className", obj.optString("cls", "View")),
                    packageName = pkg,
                    text = obj.optString("text", obj.optString("txt", "")),
                    contentDesc = obj.optString("contentDescription", obj.optString("desc", "")),
                    hintText = obj.optString("hintText", ""),
                    viewIdName = obj.optString("resourceId", obj.optString("viewId", "")),
                    bounds = rect,
                    clickable = obj.optBoolean("isClickable", obj.optBoolean("clickable", rect.width() > 8)),
                    longClickable = obj.optBoolean("isLongClickable", false),
                    editable = obj.optBoolean("isEditable", obj.optBoolean("editable", false)),
                    scrollable = obj.optBoolean("isScrollable", false),
                    checkable = obj.optBoolean("isCheckable", false),
                    checked = obj.optBoolean("isChecked", false),
                    selected = obj.optBoolean("isSelected", false),
                    isPassword = obj.optBoolean("isPassword", false),
                    visible = obj.optBoolean("isVisibleToUser", true),
                    enabled = obj.optBoolean("isEnabled", true)
                )
            )

            val children = obj.optJSONArray("children")
            if (children != null) {
                for (i in 0 until children.length()) {
                    children.optJSONObject(i)?.let { collectObj(it, depth + 1) }
                }
            }
        }

        if (trimmed.startsWith("[")) {
            val arr = JSONArray(trimmed)
            for (i in 0 until arr.length()) {
                arr.optJSONObject(i)?.let { collectObj(it, 0) }
            }
        } else {
            val root = JSONObject(trimmed)
            val phoneState = root.optJSONObject("phone_state")
            if (phoneState != null) {
                val p = phoneState.optString("packageName").ifBlank { phoneState.optString("current_app") }
                if (p.isNotBlank()) fgPkg = p
            }
            val tree = root.opt("a11y_tree") ?: root.opt("data") ?: root.opt("result") ?: root
            when (tree) {
                is JSONArray -> for (i in 0 until tree.length()) tree.optJSONObject(i)?.let { collectObj(it, 0) }
                is JSONObject -> collectObj(tree, 0)
            }
        }
        return fgPkg to out
    }

    private fun parseBoundsString(raw: String): Rect {
        val nums = Regex("-?\\d+").findAll(raw).mapNotNull { it.value.toIntOrNull() }.toList()
        return if (nums.size >= 4) Rect(nums[0], nums[1], nums[2], nums[3]) else Rect(0, 0, 0, 0)
    }
}
