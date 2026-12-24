package com.agent.lite

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.UUID

data class ProviderPreset(
    val id: String,
    val displayNameZh: String,
    val displayNameEn: String,
    val baseUrl: String,
    val editableUrl: Boolean = false
)

/**
 * Every cloud Base URL below is an official, verified OpenAI-compatible production endpoint
 * from the respective vendor's developer documentation (no hardcoded model names).
 */
object ProviderCatalog {
    const val CUSTOM_ID = "custom"

    val presets: List<ProviderPreset> = listOf(
        ProviderPreset(
            id = "deepseek",
            displayNameZh = "DeepSeek",
            displayNameEn = "DeepSeek",
            baseUrl = "https://api.deepseek.com"
        ),
        ProviderPreset(
            id = "openai",
            displayNameZh = "ChatGPT (OpenAI)",
            displayNameEn = "ChatGPT (OpenAI)",
            baseUrl = "https://api.openai.com/v1"
        ),
        ProviderPreset(
            id = "gemini",
            displayNameZh = "Gemini (Google)",
            displayNameEn = "Gemini (Google)",
            baseUrl = "https://generativelanguage.googleapis.com/v1beta/openai"
        ),
        ProviderPreset(
            id = "claude",
            displayNameZh = "Claude (Anthropic)",
            displayNameEn = "Claude (Anthropic)",
            baseUrl = "https://api.anthropic.com/v1"
        ),
        ProviderPreset(
            id = CUSTOM_ID,
            displayNameZh = "自定义接口 (Custom URL)",
            displayNameEn = "Custom URL",
            baseUrl = "",
            editableUrl = true
        )
    )

    fun findById(id: String): ProviderPreset =
        presets.firstOrNull { it.id == id } ?: presets.last()

    fun matchByUrl(url: String): ProviderPreset {
        val clean = url.trim().trimEnd('/')
        return presets.firstOrNull {
            it.id != CUSTOM_ID && it.baseUrl.trimEnd('/').equals(clean, ignoreCase = true)
        } ?: presets.last()
    }
}

enum class ThemeMode {
    SYSTEM,
    LIGHT,
    DARK
}

enum class ToolPolicy {
    FULL_AUTO,
    AUTO,
    ASK
}

data class AppSettings(
    val providerId: String = "deepseek",
    val baseUrl: String = "https://api.deepseek.com",
    val apiKey: String = "",
    val modelName: String = "",
    val temperature: Float = 0.7f,
    val maxTokens: Int = 0,
    val customSystemPrompt: String = "",
    val toolPolicy: ToolPolicy = ToolPolicy.AUTO,
    val autoReturnToChatAfterUi: Boolean = true,
    val compressEnabled: Boolean = true,
    val compressMsgThreshold: Int = 16,
    val compressCharThreshold: Int = 5000,
    val contextTokenBudget: Int = 6000,
    val longTermSummaryBudget: Int = 512,
    val crossMemoryEnabled: Boolean = true,
    val themeMode: ThemeMode = ThemeMode.SYSTEM,
    val language: AppLang = AppLang.ZH,
    val autoSpeakReply: Boolean = false,
    val builtinAlarmEnabled: Boolean = true,
    val builtinOpenAppEnabled: Boolean = true,
    val builtinCalendarEnabled: Boolean = true,
    val builtinClipboardShareEnabled: Boolean = true,
    val builtinContactsEnabled: Boolean = true,
    val builtinDeviceControlEnabled: Boolean = true,
    val builtinNotificationsEnabled: Boolean = true,
    val builtinScheduledTasksEnabled: Boolean = true,
    val builtinUiAutomationEnabled: Boolean = true,
    val screenDriverMode: com.agent.lite.screen.ScreenDriverMode = com.agent.lite.screen.ScreenDriverMode.AUTO,
    val e2BotUseVirtualDisplay: Boolean = true,
    val showScreenInkOverlay: Boolean = true,
    val portalPort: Int = 8080,
    val portalToken: String = "",
    // Codex: zero preserves provider-managed capacity on existing installations.
    val modelWindowTokens: Int = 0
) {
    fun availableInputTokens(): Int {
        if (modelWindowTokens == 0) return Int.MAX_VALUE
        val reserve = when {
            maxTokens > 0 -> maxTokens
            resolveChatCompletionsUrl().contains("api.anthropic.com", ignoreCase = true) -> 4096
            else -> (modelWindowTokens / 8).coerceIn(1024, 8192)
        }
        return modelWindowTokens - reserve
    }

    fun resolveChatCompletionsUrl(): String {
        val trimmed = baseUrl.trim().trimEnd('/')
        return when {
            trimmed.endsWith("/chat/completions") -> trimmed
            trimmed.matches(Regex(".*/v\\d+$")) || trimmed.endsWith("/openai") -> "$trimmed/chat/completions"
            else -> "$trimmed/v1/chat/completions"
        }
    }

    fun resolveModelsUrl(): String {
        val trimmed = baseUrl.trim().trimEnd('/')
        return when {
            trimmed.endsWith("/chat/completions") -> trimmed.removeSuffix("/chat/completions") + "/models"
            trimmed.matches(Regex(".*/v\\d+$")) || trimmed.endsWith("/openai") -> "$trimmed/models"
            else -> "$trimmed/v1/models"
        }
    }
}

enum class PluginSourceType {
    REMOTE_MCP,
    LOCAL_FILE
}

// RFC-4122 v3 deterministic namespace seed
internal val E2_NS_SEED = byteArrayOf(
    0x45, 0x32, 0x20, 0x43, 0x6F, 0x72, 0x65, 0x20,
    0x7C, 0x20, 0x47, 0x65, 0x26, 0x6C, 0x75, 0x6B, 0x65
)

internal fun nextPluginUuid(seedHint: String = ""): String {
    val raw = E2_NS_SEED + "${System.nanoTime()}:$seedHint".toByteArray(Charsets.UTF_8)
    return UUID.nameUUIDFromBytes(raw).toString()
}

data class PluginConfig(
    val id: String = nextPluginUuid(),
    val name: String,
    val sourceType: PluginSourceType,
    val enabled: Boolean = true,
    val url: String = "",
    val description: String = "",
    val localPrompt: String = "",
    val localToolsJson: String = "",
    val originFileName: String = ""
)

data class MemoryItem(
    val id: Long,
    val content: String,
    val createdAt: Long
)

data class ChatSession(
    val id: Long,
    val title: String,
    val summary: String,
    val lastSummarizedId: Long,
    val updatedAt: Long
)

data class ToolCallItem(
    val id: String,
    val name: String,
    val arguments: String
)

data class ScheduledTask(
    val id: Long = 0L,
    val title: String,
    val prompt: String,
    val hour: Int,
    val minute: Int,
    val repeatDaily: Boolean = true,
    val enabled: Boolean = true,
    val lastRunAt: Long = 0L,
    val lastResult: String = "",
    val lastSessionId: Long = 0L
)

data class ChatMessage(
    val id: Long = 0L,
    val sessionId: Long,
    val role: String,
    val content: String,
    val toolCallsJson: String = "",
    val toolCallId: String = "",
    val toolName: String = "",
    val attachmentsJson: String = "",
    val reasoningContent: String = "",
    val createdAt: Long = System.currentTimeMillis()
) {
    fun parseAttachments(): List<ChatAttachment> =
        AttachmentHelper.deserializeList(attachmentsJson)

    fun parseToolCalls(): List<ToolCallItem> {
        if (toolCallsJson.isBlank()) return emptyList()
        return try {
            val arr = JSONArray(toolCallsJson)
            List(arr.length()) { i ->
                val obj = arr.getJSONObject(i)
                val fn = obj.optJSONObject("function")
                ToolCallItem(
                    id = obj.optString("id"),
                    name = fn?.optString("name").orEmpty(),
                    arguments = fn?.optString("arguments", "{}").orEmpty()
                )
            }
        } catch (_: Exception) {
            emptyList()
        }
    }
}

class AppStorage(
    context: Context,
    dbName: String = "agent_lite.db"
// GPT-6.3 ASTRA [E2-V2-MIGRATION] BEGIN
// Purpose: Integrate V2 migration
) : SQLiteOpenHelper(context.applicationContext, dbName, null, 8) {
    init { ModelsV2.init(context.applicationContext) }
// GPT-6.3 ASTRA [E2-V2-MIGRATION] END

    private val prefs = context.applicationContext.getSharedPreferences("agent_prefs", Context.MODE_PRIVATE)

    companion object {
        @Volatile
        private var sharedInstance: AppStorage? = null

        fun getShared(context: Context): AppStorage {
            // GPT-6.3 ASTRA [E2-V2-WORKSPACE] BEGIN
            // Purpose: Integrate V2 workspace
            val app = context.applicationContext
            return sharedInstance?.takeIf { it.workspaceContext === app } ?: synchronized(this) {
                sharedInstance?.takeIf { it.workspaceContext === app } ?: AppStorage(app).also {
                    sharedInstance?.close()
                    sharedInstance = it
                }
            }
            // GPT-6.3 ASTRA [E2-V2-WORKSPACE] END
        }
    }

    override fun onConfigure(db: SQLiteDatabase) {
        super.onConfigure(db)
        db.setForeignKeyConstraintsEnabled(true)
    }

    // GPT-6.3 ASTRA [E2-V2-MIGRATION] BEGIN
    // Purpose: Integrate V2 migration
    override fun onCreate(db: SQLiteDatabase) {
        V2Store.install(db)
    // GPT-6.3 ASTRA [E2-V2-MIGRATION] END
        // SQLite application format header id
        db.execSQL("PRAGMA application_id = 1195723851")
        db.execSQL(
            """
            CREATE TABLE sessions (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                title TEXT NOT NULL,
                summary TEXT NOT NULL DEFAULT '',
                last_summarized_id INTEGER NOT NULL DEFAULT 0,
                updated_at INTEGER NOT NULL,
                is_bot_session INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE messages (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                session_id INTEGER NOT NULL,
                role TEXT NOT NULL,
                content TEXT NOT NULL,
                tool_calls_json TEXT NOT NULL DEFAULT '',
                tool_call_id TEXT NOT NULL DEFAULT '',
                tool_name TEXT NOT NULL DEFAULT '',
                attachments_json TEXT NOT NULL DEFAULT '',
                reasoning_content TEXT NOT NULL DEFAULT '',
                created_at INTEGER NOT NULL,
                FOREIGN KEY(session_id) REFERENCES sessions(id) ON DELETE CASCADE
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX idx_messages_session ON messages(session_id, id)")
        createMemoriesTable(db)
        createScheduledTasksTable(db)
        createE2BotTasksTable(db)
    }

    private fun createMemoriesTable(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS memories (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                content TEXT NOT NULL,
                created_at INTEGER NOT NULL
            )
            """.trimIndent()
        )
    }

    private fun createScheduledTasksTable(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS scheduled_tasks (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                title TEXT NOT NULL,
                prompt TEXT NOT NULL,
                hour INTEGER NOT NULL,
                minute INTEGER NOT NULL,
                repeat_daily INTEGER NOT NULL DEFAULT 1,
                enabled INTEGER NOT NULL DEFAULT 1,
                last_run_at INTEGER NOT NULL DEFAULT 0,
                last_result TEXT NOT NULL DEFAULT '',
                last_session_id INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent()
        )
    }

    private fun createE2BotTasksTable(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS e2bot_tasks (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                session_id INTEGER NOT NULL,
                title TEXT NOT NULL,
                prompt TEXT NOT NULL,
                status TEXT NOT NULL,
                wait_kind TEXT NOT NULL DEFAULT 'NONE',
                screen_authorized INTEGER NOT NULL DEFAULT 0,
                target_package TEXT NOT NULL DEFAULT '',
                step_count INTEGER NOT NULL DEFAULT 0,
                input_tokens INTEGER NOT NULL DEFAULT 0,
                output_tokens INTEGER NOT NULL DEFAULT 0,
                estimated_usage INTEGER NOT NULL DEFAULT 0,
                counted_requests INTEGER NOT NULL DEFAULT 0,
                partial_usage INTEGER NOT NULL DEFAULT 0,
                last_step TEXT NOT NULL DEFAULT '',
                pending_tool_call_id TEXT NOT NULL DEFAULT '',
                pending_tool_name TEXT NOT NULL DEFAULT '',
                pending_tool_args TEXT NOT NULL DEFAULT '',
                pending_tool_side_effect INTEGER NOT NULL DEFAULT 0,
                waiting_reason TEXT NOT NULL DEFAULT '',
                result_text TEXT NOT NULL DEFAULT '',
                steps_log_json TEXT NOT NULL DEFAULT '[]',
                created_at INTEGER NOT NULL,
                updated_at INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_e2bot_tasks_status ON e2bot_tasks(status, id)")
    }

    // GPT-6.3 ASTRA [E2-V2-MIGRATION] BEGIN
    // Purpose: Integrate V2 migration
    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        V2Store.install(db)
    // GPT-6.3 ASTRA [E2-V2-MIGRATION] END
        if (oldVersion < 2) {
            createMemoriesTable(db)
        }
        if (oldVersion < 3) {
            runCatching {
                db.execSQL("ALTER TABLE messages ADD COLUMN attachments_json TEXT NOT NULL DEFAULT ''")
            }
            createScheduledTasksTable(db)
        }
        if (oldVersion < 4) {
            runCatching {
                db.execSQL("ALTER TABLE messages ADD COLUMN reasoning_content TEXT NOT NULL DEFAULT ''")
            }
        }
        if (oldVersion < 5) {
            createE2BotTasksTable(db)
        }
        if (oldVersion < 6) {
            runCatching {
                db.execSQL("ALTER TABLE sessions ADD COLUMN is_bot_session INTEGER NOT NULL DEFAULT 0")
            }
            runCatching {
                db.execSQL("UPDATE sessions SET is_bot_session = 1 WHERE id IN (SELECT session_id FROM e2bot_tasks)")
            }
        }
        // Codex: versions before 5 create the full task table above. Older counts are unknown.
        if (oldVersion in 5..6) {
            for (column in listOf("input_tokens", "output_tokens", "estimated_usage", "counted_requests", "partial_usage")) {
                db.execSQL("ALTER TABLE e2bot_tasks ADD COLUMN $column INTEGER NOT NULL DEFAULT 0")
            }
            db.execSQL("UPDATE e2bot_tasks SET partial_usage = 1")
        }
    }

    fun loadSettings(): AppSettings {
        val savedUrl = prefs.getString("base_url", "https://api.deepseek.com") ?: "https://api.deepseek.com"
        val defaultProvider = ProviderCatalog.matchByUrl(savedUrl).id
        val providerId = prefs.getString("provider_id", defaultProvider) ?: defaultProvider
        val themeStr = prefs.getString("theme_mode", ThemeMode.SYSTEM.name) ?: ThemeMode.SYSTEM.name
        val policyStr = prefs.getString("tool_policy", ToolPolicy.AUTO.name) ?: ToolPolicy.AUTO.name
        val systemDefaultLang = if (Locale.getDefault().language.startsWith("zh")) AppLang.ZH else AppLang.EN
        val langStr = prefs.getString("app_language", systemDefaultLang.name) ?: systemDefaultLang.name

        return AppSettings(
            providerId = if (ProviderCatalog.presets.any { it.id == providerId }) providerId else ProviderCatalog.CUSTOM_ID,
            baseUrl = savedUrl,
            apiKey = prefs.getString("api_key", "") ?: "",
            modelName = prefs.getString("model_name", "") ?: "",
            temperature = prefs.getFloat("temperature", 0.7f).coerceIn(0f, 2f),
            maxTokens = prefs.getInt("max_tokens", 0).coerceAtLeast(0),
            customSystemPrompt = prefs.getString("custom_system_prompt", "") ?: "",
            toolPolicy = runCatching { ToolPolicy.valueOf(policyStr) }.getOrDefault(ToolPolicy.AUTO),
            autoReturnToChatAfterUi = prefs.getBoolean("auto_return_chat_after_ui", true),
            compressEnabled = prefs.getBoolean("compress_enabled", true),
            compressMsgThreshold = prefs.getInt("compress_msg_threshold", 16).coerceIn(4, 60),
            compressCharThreshold = prefs.getInt("compress_char_threshold", 5000).coerceIn(1000, 30000),
            modelWindowTokens = prefs.getInt("model_window_tokens", 0).coerceAtLeast(0),
            contextTokenBudget = prefs.getInt("context_token_budget", 6000).coerceAtLeast(512),
            longTermSummaryBudget = prefs.getInt("lt_summary_budget", 512).coerceIn(64, 4096),
            crossMemoryEnabled = prefs.getBoolean("cross_memory_enabled", true),
            themeMode = runCatching { ThemeMode.valueOf(themeStr) }.getOrDefault(ThemeMode.SYSTEM),
            language = runCatching { AppLang.valueOf(langStr) }.getOrDefault(AppLang.ZH),
            autoSpeakReply = prefs.getBoolean("auto_speak_reply", false),
            builtinAlarmEnabled = prefs.getBoolean("builtin_alarm_enabled", true),
            builtinOpenAppEnabled = prefs.getBoolean("builtin_open_app_enabled", true),
            builtinCalendarEnabled = prefs.getBoolean("builtin_calendar_enabled", true),
            builtinClipboardShareEnabled = prefs.getBoolean("builtin_clipboard_share_enabled", true),
            builtinContactsEnabled = prefs.getBoolean("builtin_contacts_enabled", true),
            builtinDeviceControlEnabled = prefs.getBoolean("builtin_device_control_enabled", true),
            builtinNotificationsEnabled = prefs.getBoolean("builtin_notifications_enabled", true),
            builtinScheduledTasksEnabled = prefs.getBoolean("builtin_scheduled_tasks_enabled", true),
            builtinUiAutomationEnabled = prefs.getBoolean("builtin_ui_automation_enabled", true),
            screenDriverMode = runCatching {
                com.agent.lite.screen.ScreenDriverMode.valueOf(
                    prefs.getString("screen_driver_mode", com.agent.lite.screen.ScreenDriverMode.AUTO.name)
                        ?: com.agent.lite.screen.ScreenDriverMode.AUTO.name
                )
            }.getOrDefault(com.agent.lite.screen.ScreenDriverMode.AUTO),
            e2BotUseVirtualDisplay = prefs.getBoolean("e2bot_use_virtual_display", true),
            showScreenInkOverlay = prefs.getBoolean("show_screen_ink_overlay", true),
            portalPort = prefs.getInt("portal_port", 8080).coerceIn(1024, 65535),
            portalToken = prefs.getString("portal_token", "") ?: ""
        )
    }

    fun saveSettings(s: AppSettings) {
        prefs.edit()
            .putString("provider_id", s.providerId)
            .putString("base_url", s.baseUrl.trim())
            .putString("api_key", s.apiKey.trim())
            .putString("model_name", s.modelName.trim())
            .putFloat("temperature", s.temperature.coerceIn(0f, 2f))
            .putInt("max_tokens", s.maxTokens.coerceAtLeast(0))
            .putString("custom_system_prompt", s.customSystemPrompt)
            .putString("tool_policy", s.toolPolicy.name)
            .putBoolean("auto_return_chat_after_ui", s.autoReturnToChatAfterUi)
            .putBoolean("compress_enabled", s.compressEnabled)
            .putInt("compress_msg_threshold", s.compressMsgThreshold.coerceIn(4, 60))
            .putInt("compress_char_threshold", s.compressCharThreshold.coerceIn(1000, 30000))
            .putInt("model_window_tokens", s.modelWindowTokens.coerceAtLeast(0))
            .putInt("context_token_budget", s.contextTokenBudget.coerceAtLeast(512))
            .putInt("lt_summary_budget", s.longTermSummaryBudget.coerceIn(64, 4096))
            .putBoolean("cross_memory_enabled", s.crossMemoryEnabled)
            .putString("theme_mode", s.themeMode.name)
            .putString("app_language", s.language.name)
            .putBoolean("auto_speak_reply", s.autoSpeakReply)
            .putBoolean("builtin_alarm_enabled", s.builtinAlarmEnabled)
            .putBoolean("builtin_open_app_enabled", s.builtinOpenAppEnabled)
            .putBoolean("builtin_calendar_enabled", s.builtinCalendarEnabled)
            .putBoolean("builtin_clipboard_share_enabled", s.builtinClipboardShareEnabled)
            .putBoolean("builtin_contacts_enabled", s.builtinContactsEnabled)
            .putBoolean("builtin_device_control_enabled", s.builtinDeviceControlEnabled)
            .putBoolean("builtin_notifications_enabled", s.builtinNotificationsEnabled)
            .putBoolean("builtin_scheduled_tasks_enabled", s.builtinScheduledTasksEnabled)
            .putBoolean("builtin_ui_automation_enabled", s.builtinUiAutomationEnabled)
            .putString("screen_driver_mode", s.screenDriverMode.name)
            .putBoolean("e2bot_use_virtual_display", s.e2BotUseVirtualDisplay)
            .putBoolean("show_screen_ink_overlay", s.showScreenInkOverlay)
            .putInt("portal_port", s.portalPort.coerceIn(1024, 65535))
            .putString("portal_token", s.portalToken.trim())
            .apply()
    }

    fun loadFetchedModels(): List<String> {
        val raw = prefs.getString("fetched_remote_models", "[]") ?: "[]"
        return try {
            val arr = JSONArray(raw)
            List(arr.length()) { i -> arr.optString(i) }.filter { it.isNotBlank() }
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun saveFetchedModels(models: List<String>) {
        val arr = JSONArray()
        for (m in models) {
            if (m.isNotBlank()) arr.put(m)
        }
        prefs.edit().putString("fetched_remote_models", arr.toString()).apply()
    }

    fun loadPlugins(): List<PluginConfig> {
        val rawV2 = prefs.getString("plugins_v2", null)
        if (rawV2 == null) {
            val legacyRaw = prefs.getString("mcp_servers", "[]") ?: "[]"
            val migrated = try {
                val arr = JSONArray(legacyRaw)
                List(arr.length()) { i ->
                    val obj = arr.getJSONObject(i)
                    PluginConfig(
                        id = obj.optString("id", UUID.randomUUID().toString()),
                        name = obj.optString("name", "Plugin"),
                        sourceType = PluginSourceType.REMOTE_MCP,
                        enabled = obj.optBoolean("enabled", true),
                        url = obj.optString("url", "")
                    )
                }.filter { it.url.isNotBlank() }
            } catch (_: Exception) {
                emptyList()
            }
            savePlugins(migrated)
            return migrated
        }

        return try {
            val arr = JSONArray(rawV2)
            List(arr.length()) { i ->
                val obj = arr.getJSONObject(i)
                val typeStr = obj.optString("sourceType", PluginSourceType.REMOTE_MCP.name)
                PluginConfig(
                    id = obj.optString("id", UUID.randomUUID().toString()),
                    name = obj.optString("name", "Plugin"),
                    sourceType = runCatching { PluginSourceType.valueOf(typeStr) }
                        .getOrDefault(PluginSourceType.REMOTE_MCP),
                    enabled = obj.optBoolean("enabled", true),
                    url = obj.optString("url", ""),
                    description = obj.optString("description", ""),
                    localPrompt = obj.optString("localPrompt", ""),
                    localToolsJson = obj.optString("localToolsJson", ""),
                    originFileName = obj.optString("originFileName", "")
                )
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun savePlugins(plugins: List<PluginConfig>) {
        val arr = JSONArray()
        for (p in plugins) {
            arr.put(
                JSONObject()
                    .put("id", p.id)
                    .put("name", p.name)
                    .put("sourceType", p.sourceType.name)
                    .put("enabled", p.enabled)
                    .put("url", p.url)
                    .put("description", p.description)
                    .put("localPrompt", p.localPrompt)
                    .put("localToolsJson", p.localToolsJson)
                    .put("originFileName", p.originFileName)
            )
        }
        prefs.edit().putString("plugins_v2", arr.toString()).apply()
    }

    fun createSession(title: String = "新对话"): ChatSession {
        val now = System.currentTimeMillis()
        val cv = ContentValues().apply {
            put("title", title)
            put("summary", "")
            put("last_summarized_id", 0L)
            put("updated_at", now)
            put("is_bot_session", 0)
        }
        val id = writableDatabase.insertOrThrow("sessions", null, cv)
        return ChatSession(id = id, title = title, summary = "", lastSummarizedId = 0L, updatedAt = now)
    }

    fun getSessions(): List<ChatSession> {
        val list = mutableListOf<ChatSession>()
        readableDatabase.rawQuery(
            """
            SELECT id, title, summary, last_summarized_id, updated_at
            FROM sessions
            WHERE is_bot_session = 0
            ORDER BY updated_at DESC, id DESC
            """.trimIndent(),
            null
        ).use { c ->
            while (c.moveToNext()) {
                list.add(
                    ChatSession(
                        id = c.getLong(0),
                        title = c.getString(1),
                        summary = c.getString(2),
                        lastSummarizedId = c.getLong(3),
                        updatedAt = c.getLong(4)
                    )
                )
            }
        }
        return list
    }

    fun getSession(sessionId: Long): ChatSession? {
        readableDatabase.rawQuery(
            "SELECT id, title, summary, last_summarized_id, updated_at FROM sessions WHERE id = ?",
            arrayOf(sessionId.toString())
        ).use { c ->
            if (c.moveToFirst()) {
                return ChatSession(
                    id = c.getLong(0),
                    title = c.getString(1),
                    summary = c.getString(2),
                    lastSummarizedId = c.getLong(3),
                    updatedAt = c.getLong(4)
                )
            }
        }
        return null
    }

    fun updateSessionTitle(sessionId: Long, title: String) {
        val cv = ContentValues().apply {
            put("title", title)
            put("updated_at", System.currentTimeMillis())
        }
        writableDatabase.update("sessions", cv, "id = ?", arrayOf(sessionId.toString()))
    }

    fun updateSessionSummary(sessionId: Long, summary: String, lastSummarizedId: Long) {
        val cv = ContentValues().apply {
            put("summary", summary)
            put("last_summarized_id", lastSummarizedId)
        }
        writableDatabase.update("sessions", cv, "id = ?", arrayOf(sessionId.toString()))
    }

    fun touchSession(sessionId: Long) {
        val cv = ContentValues().apply {
            put("updated_at", System.currentTimeMillis())
        }
        writableDatabase.update("sessions", cv, "id = ?", arrayOf(sessionId.toString()))
    }

    private fun deleteSessionAttachmentFiles(sessionId: Long) {
        val attachmentsDir = java.io.File(workspaceContext.filesDir, "attachments")
        if (!attachmentsDir.exists()) return
        val canonicalDir = runCatching { attachmentsDir.canonicalPath }.getOrNull() ?: return
        runCatching {
            for (msg in getMessages(sessionId)) {
                if (msg.attachmentsJson.isBlank()) continue
                for (att in msg.parseAttachments()) {
                    if (att.localPath.isBlank()) continue
                    val f = java.io.File(att.localPath)
                    val cf = runCatching { f.canonicalPath }.getOrNull() ?: continue
                    if (cf.startsWith(canonicalDir) && f.isFile) {
                        runCatching { f.delete() }
                    }
                }
            }
        }
    }

    fun deleteSession(sessionId: Long) {
        deleteSessionAttachmentFiles(sessionId)
        writableDatabase.delete("sessions", "id = ?", arrayOf(sessionId.toString()))
        writableDatabase.delete("v2_records", "task_id = ?", arrayOf((-sessionId).toString()))
        val wsDir = java.io.File(workspaceContext.filesDir, "workspace/tasks/session_$sessionId")
        if (wsDir.exists()) {
            runCatching { com.e2core.workspace.Workspace(workspaceContext.filesDir, "session_$sessionId").clear() }
        }
    }

    fun clearAllSessions() {
        val regularIds = getSessions().map { it.id }
        for (sid in regularIds) {
            deleteSessionAttachmentFiles(sid)
        }
        writableDatabase.execSQL(
            "DELETE FROM messages WHERE session_id IN (SELECT id FROM sessions WHERE is_bot_session = 0)"
        )
        writableDatabase.delete("sessions", "is_bot_session = 0", null)
        writableDatabase.delete("v2_records", "task_id <= 0", null)
        for (sid in regularIds) {
            val wsDir = java.io.File(workspaceContext.filesDir, "workspace/tasks/session_$sid")
            if (wsDir.exists()) {
                runCatching { com.e2core.workspace.Workspace(workspaceContext.filesDir, "session_$sid").clear() }
            }
        }
    }

    // Codex: commit the assistant message and its usage in the same transaction.
    fun insertBotResponse(taskId: Long, message: ChatMessage, usage: TokenUsage) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.compileStatement("""
                UPDATE e2bot_tasks SET input_tokens = input_tokens + ?,
                    output_tokens = output_tokens + ?, estimated_usage = MAX(estimated_usage, ?),
                    counted_requests = counted_requests + 1
                WHERE id = ? AND session_id = ?
            """.trimIndent()).use { statement ->
                statement.bindLong(1, usage.input)
                statement.bindLong(2, usage.output)
                statement.bindLong(3, if (usage.estimated) 1L else 0L)
                statement.bindLong(4, taskId)
                statement.bindLong(5, message.sessionId)
                check(statement.executeUpdateDelete() == 1) { "Task/session mismatch" }
            }
            insertMessage(message)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun insertMessage(msg: ChatMessage): ChatMessage {
        val cv = ContentValues().apply {
            put("session_id", msg.sessionId)
            put("role", msg.role)
            put("content", msg.content)
            put("tool_calls_json", msg.toolCallsJson)
            put("tool_call_id", msg.toolCallId)
            put("tool_name", msg.toolName)
            put("attachments_json", msg.attachmentsJson)
            put("reasoning_content", msg.reasoningContent)
            put("created_at", msg.createdAt)
        }
        val id = writableDatabase.insertOrThrow("messages", null, cv)
        touchSession(msg.sessionId)
        return msg.copy(id = id)
    }

    fun getMessages(sessionId: Long, afterId: Long = 0L): List<ChatMessage> {
        val list = mutableListOf<ChatMessage>()
        readableDatabase.rawQuery(
            """
            SELECT id, session_id, role, content, tool_calls_json, tool_call_id, tool_name, attachments_json, reasoning_content, created_at
            FROM messages
            WHERE session_id = ? AND id > ?
            ORDER BY id ASC
            """.trimIndent(),
            arrayOf(sessionId.toString(), afterId.toString())
        ).use { c ->
            while (c.moveToNext()) {
                list.add(
                    ChatMessage(
                        id = c.getLong(0),
                        sessionId = c.getLong(1),
                        role = c.getString(2),
                        content = c.getString(3),
                        toolCallsJson = c.getString(4),
                        toolCallId = c.getString(5),
                        toolName = c.getString(6),
                        attachmentsJson = c.getString(7) ?: "",
                        reasoningContent = c.getString(8) ?: "",
                        createdAt = c.getLong(9)
                    )
                )
            }
        }
        return list
    }

    // --- SQLite: Scheduled Proactive Agent Tasks ---

    fun getScheduledTasks(): List<ScheduledTask> {
        val list = ArrayList<ScheduledTask>()
        readableDatabase.rawQuery(
            """
            SELECT id, title, prompt, hour, minute, repeat_daily, enabled, last_run_at, last_result, last_session_id
            FROM scheduled_tasks
            ORDER BY hour ASC, minute ASC, id ASC
            """.trimIndent(),
            null
        ).use { c ->
            while (c.moveToNext()) {
                list.add(
                    ScheduledTask(
                        id = c.getLong(0),
                        title = c.getString(1),
                        prompt = c.getString(2),
                        hour = c.getInt(3),
                        minute = c.getInt(4),
                        repeatDaily = c.getInt(5) != 0,
                        enabled = c.getInt(6) != 0,
                        lastRunAt = c.getLong(7),
                        lastResult = c.getString(8) ?: "",
                        lastSessionId = c.getLong(9)
                    )
                )
            }
        }
        return list
    }

    fun getScheduledTask(id: Long): ScheduledTask? {
        readableDatabase.rawQuery(
            """
            SELECT id, title, prompt, hour, minute, repeat_daily, enabled, last_run_at, last_result, last_session_id
            FROM scheduled_tasks WHERE id = ?
            """.trimIndent(),
            arrayOf(id.toString())
        ).use { c ->
            if (c.moveToFirst()) {
                return ScheduledTask(
                    id = c.getLong(0),
                    title = c.getString(1),
                    prompt = c.getString(2),
                    hour = c.getInt(3),
                    minute = c.getInt(4),
                    repeatDaily = c.getInt(5) != 0,
                    enabled = c.getInt(6) != 0,
                    lastRunAt = c.getLong(7),
                    lastResult = c.getString(8) ?: "",
                    lastSessionId = c.getLong(9)
                )
            }
        }
        return null
    }

    fun insertScheduledTask(task: ScheduledTask): ScheduledTask {
        val cv = ContentValues().apply {
            put("title", task.title.trim())
            put("prompt", task.prompt.trim())
            put("hour", task.hour.coerceIn(0, 23))
            put("minute", task.minute.coerceIn(0, 59))
            put("repeat_daily", if (task.repeatDaily) 1 else 0)
            put("enabled", if (task.enabled) 1 else 0)
            put("last_run_at", task.lastRunAt)
            put("last_result", task.lastResult)
            put("last_session_id", task.lastSessionId)
        }
        val id = writableDatabase.insertOrThrow("scheduled_tasks", null, cv)
        return task.copy(id = id)
    }

    fun updateScheduledTaskEnabled(id: Long, enabled: Boolean) {
        val cv = ContentValues().apply { put("enabled", if (enabled) 1 else 0) }
        writableDatabase.update("scheduled_tasks", cv, "id = ?", arrayOf(id.toString()))
    }

    fun updateScheduledTaskRunResult(
        id: Long,
        ranAt: Long,
        result: String,
        sessionId: Long,
        keepEnabled: Boolean
    ) {
        val cv = ContentValues().apply {
            put("last_run_at", ranAt)
            put("last_result", result.take(500))
            put("last_session_id", sessionId)
            put("enabled", if (keepEnabled) 1 else 0)
        }
        writableDatabase.update("scheduled_tasks", cv, "id = ?", arrayOf(id.toString()))
    }

    fun deleteScheduledTask(id: Long): Boolean {
        return writableDatabase.delete("scheduled_tasks", "id = ?", arrayOf(id.toString())) > 0
    }

    // --- SQLite: E2Bot Background Tasks & Atomic Checkpoints ---

    /**
     * Atomically persists a new E2Bot task and its dedicated isolated bot chat session (`is_bot_session = 1`)
     * BEFORE returning receipt to the UI. Never touches or leaks into regular foreground chat sessions.
     */
    fun createE2BotTaskAtomic(
        prompt: String,
        attachmentsJson: String = "",
        isZh: Boolean = true
    ): E2BotTask {
        val now = System.currentTimeMillis()
        val seedTitle = prompt.trim().ifBlank {
            AttachmentHelper.deserializeList(attachmentsJson).firstOrNull()?.displayName
                ?: if (isZh) "后台任务" else "Bot Task"
        }.replace('\n', ' ').take(22)
        val sessionTitle = "🤖 $seedTitle"
        val initStep = if (isZh) "任务已接收，等待进入执行槽" else "Task queued"
        val initLog = E2BotTask.appendStepJson("[]", "QUEUED", initStep, now)

        val db = writableDatabase
        db.beginTransactionNonExclusive()
        return try {
            val sCv = ContentValues().apply {
                put("title", sessionTitle)
                put("summary", "")
                put("last_summarized_id", 0L)
                put("updated_at", now)
                put("is_bot_session", 1)
            }
            val newSessionId = db.insertOrThrow("sessions", null, sCv)

            val userMsgCv = ContentValues().apply {
                put("session_id", newSessionId)
                put("role", "user")
                put("content", prompt.trim())
                put("tool_calls_json", "")
                put("tool_call_id", "")
                put("tool_name", "")
                put("attachments_json", attachmentsJson)
                put("reasoning_content", "")
                put("created_at", now)
            }
            db.insertOrThrow("messages", null, userMsgCv)

            val tCv = ContentValues().apply {
                put("session_id", newSessionId)
                put("title", seedTitle)
                put("prompt", prompt.trim())
                put("status", E2BotTaskStatus.QUEUED.name)
                put("wait_kind", E2BotWaitKind.NONE.name)
                put("screen_authorized", 0)
                put("target_package", "")
                put("step_count", 0)
                put("last_step", initStep)
                put("pending_tool_call_id", "")
                put("pending_tool_name", "")
                put("pending_tool_args", "")
                put("pending_tool_side_effect", 0)
                put("waiting_reason", "")
                put("result_text", "")
                put("steps_log_json", initLog)
                put("created_at", now)
                put("updated_at", now)
            }
            val taskId = db.insertOrThrow("e2bot_tasks", null, tCv)
            db.setTransactionSuccessful()

            E2BotTask(
                id = taskId,
                sessionId = newSessionId,
                title = seedTitle,
                prompt = prompt.trim(),
                status = E2BotTaskStatus.QUEUED,
                waitKind = E2BotWaitKind.NONE,
                lastStep = initStep,
                stepsLogJson = initLog,
                createdAt = now,
                updatedAt = now
            )
        } finally {
            db.endTransaction()
        }
    }

    /**
     * Appends a follow-up user message inside an existing E2Bot task's own dedicated chat session
     * and re-queues that task for background execution.
     */
    fun appendPromptToE2BotTaskAtomic(
        taskId: Long,
        prompt: String,
        attachmentsJson: String = "",
        isZh: Boolean = true
    ): E2BotTask? {
        val db = writableDatabase
        db.beginTransactionNonExclusive()
        return try {
            val current = db.rawQuery(
                "SELECT * FROM e2bot_tasks WHERE id = ?",
                arrayOf(taskId.toString())
            ).use { c -> if (c.moveToFirst()) readE2BotTaskCursor(c) else null } ?: return null

            if (current.status == E2BotTaskStatus.RUNNING || current.status == E2BotTaskStatus.QUEUED) {
                return null
            }

            val now = System.currentTimeMillis()
            val cleanPrompt = prompt.trim()
            val userMsgCv = ContentValues().apply {
                put("session_id", current.sessionId)
                put("role", "user")
                put("content", cleanPrompt)
                put("tool_calls_json", "")
                put("tool_call_id", "")
                put("tool_name", "")
                put("attachments_json", attachmentsJson)
                put("reasoning_content", "")
                put("created_at", now)
            }
            db.insertOrThrow("messages", null, userMsgCv)
            val sCv = ContentValues().apply { put("updated_at", now) }
            db.update("sessions", sCv, "id = ?", arrayOf(current.sessionId.toString()))

            val stepText = if (isZh) "新指令已接收，等待进入执行槽" else "Follow-up queued"
            val logDetail = if (cleanPrompt.isNotBlank()) {
                "$stepText：${cleanPrompt.replace('\n', ' ').take(48)}"
            } else {
                stepText
            }
            val nextLog = E2BotTask.appendStepJson(current.stepsLogJson, "FOLLOW_UP", logDetail, now)
            val tCv = ContentValues().apply {
                if (cleanPrompt.isNotBlank()) put("prompt", cleanPrompt)
                put("status", E2BotTaskStatus.QUEUED.name)
                put("wait_kind", E2BotWaitKind.NONE.name)
                put("step_count", 0)
                put("last_step", stepText)
                put("pending_tool_call_id", "")
                put("pending_tool_name", "")
                put("pending_tool_args", "")
                put("pending_tool_side_effect", 0)
                put("waiting_reason", "")
                put("result_text", "")
                put("steps_log_json", nextLog)
                put("updated_at", now)
            }
            db.update("e2bot_tasks", tCv, "id = ?", arrayOf(taskId.toString()))
            db.setTransactionSuccessful()
            db.rawQuery("SELECT * FROM e2bot_tasks WHERE id = ?", arrayOf(taskId.toString()))
                .use { c -> if (c.moveToFirst()) readE2BotTaskCursor(c) else null }
        } finally {
            db.endTransaction()
        }
    }

    fun getE2BotTasks(): List<E2BotTask> {
        val list = ArrayList<E2BotTask>()
        readableDatabase.rawQuery(
            "SELECT * FROM e2bot_tasks ORDER BY id DESC",
            null
        ).use { c ->
            while (c.moveToNext()) {
                list.add(readE2BotTaskCursor(c))
            }
        }
        return list
    }

    fun getE2BotTask(taskId: Long): E2BotTask? {
        readableDatabase.rawQuery(
            "SELECT * FROM e2bot_tasks WHERE id = ?",
            arrayOf(taskId.toString())
        ).use { c ->
            return if (c.moveToFirst()) readE2BotTaskCursor(c) else null
        }
    }

    fun findNextQueuedE2BotTask(): E2BotTask? {
        readableDatabase.rawQuery(
            "SELECT * FROM e2bot_tasks WHERE status = ? ORDER BY id ASC LIMIT 1",
            arrayOf(E2BotTaskStatus.QUEUED.name)
        ).use { c ->
            return if (c.moveToFirst()) readE2BotTaskCursor(c) else null
        }
    }

    fun updateE2BotTask(
        taskId: Long,
        status: E2BotTaskStatus? = null,
        waitKind: E2BotWaitKind? = null,
        screenAuthorized: Boolean? = null,
        targetPackage: String? = null,
        stepCount: Int? = null,
        lastStep: String? = null,
        pendingToolCallId: String? = null,
        pendingToolName: String? = null,
        pendingToolArgs: String? = null,
        pendingToolSideEffect: Boolean? = null,
        waitingReason: String? = null,
        resultText: String? = null,
        logStage: String? = null,
        logDetail: String? = null
    ): E2BotTask? {
        val db = writableDatabase
        db.beginTransactionNonExclusive()
        return try {
            val current = db.rawQuery(
                "SELECT * FROM e2bot_tasks WHERE id = ?",
                arrayOf(taskId.toString())
            ).use { c -> if (c.moveToFirst()) readE2BotTaskCursor(c) else null } ?: return null

            val now = System.currentTimeMillis()
            val nextLog = if (!logStage.isNullOrBlank() && !logDetail.isNullOrBlank()) {
                E2BotTask.appendStepJson(current.stepsLogJson, logStage, logDetail, now)
            } else {
                current.stepsLogJson
            }

            val cv = ContentValues().apply {
                if (status != null) put("status", status.name)
                if (waitKind != null) put("wait_kind", waitKind.name)
                if (screenAuthorized != null) put("screen_authorized", if (screenAuthorized) 1 else 0)
                if (targetPackage != null) put("target_package", targetPackage)
                if (stepCount != null) put("step_count", stepCount)
                if (lastStep != null) put("last_step", lastStep)
                if (pendingToolCallId != null) put("pending_tool_call_id", pendingToolCallId)
                if (pendingToolName != null) put("pending_tool_name", pendingToolName)
                if (pendingToolArgs != null) put("pending_tool_args", pendingToolArgs)
                if (pendingToolSideEffect != null) put("pending_tool_side_effect", if (pendingToolSideEffect) 1 else 0)
                if (waitingReason != null) put("waiting_reason", waitingReason)
                if (resultText != null) put("result_text", resultText)
                put("steps_log_json", nextLog)
                put("updated_at", now)
            }
            db.update("e2bot_tasks", cv, "id = ?", arrayOf(taskId.toString()))
            db.setTransactionSuccessful()
            db.rawQuery("SELECT * FROM e2bot_tasks WHERE id = ?", arrayOf(taskId.toString()))
                .use { c -> if (c.moveToFirst()) readE2BotTaskCursor(c) else null }
        } finally {
            db.endTransaction()
        }
    }

    /**
     * Atomically writes a tool execution output into `messages` AND clears `pending_tool_*` checkpoint
     * on `e2bot_tasks` so crash recovery can NEVER see an out-of-sync state between the two tables.
     */
    // GPT-6.3 ASTRA [E2-V2-RECOVERY] BEGIN
    // Purpose: Integrate V2 recovery
    // GPT [E2-RUNTIME-SIMPLIFY] P0-23 BEGIN
    // Purpose: 仅查当前 assistant 消息之后的提交，事务内外使用同一条件。
    fun hasCommittedTool(sessionId:Long,callId:String):Boolean =
        readableDatabase.rawQuery("""SELECT 1 FROM messages WHERE session_id=? AND role='tool'
            AND tool_call_id=? AND id > COALESCE((SELECT MAX(id) FROM messages
            WHERE session_id=? AND role IN ('assistant','user')),0) LIMIT 1""",
            arrayOf(sessionId.toString(),callId,sessionId.toString())).use { it.moveToFirst() }

    // GPT [E2-RUNTIME-SIMPLIFY] P0-23 END
    fun commitE2BotToolResultAtomic(
    // GPT-6.3 ASTRA [E2-V2-RECOVERY] END
        taskId: Long,
        sessionId: Long,
        call: ToolCallItem,
        output: String,
        lastStep: String,
        newTargetPackage: String? = null
    ): E2BotTask? {
        val db = writableDatabase
        db.beginTransactionNonExclusive()
        return try {
            val current = db.rawQuery(
                "SELECT * FROM e2bot_tasks WHERE id = ?",
                arrayOf(taskId.toString())
            ).use { c -> if (c.moveToFirst()) readE2BotTaskCursor(c) else null } ?: return null

            val now = System.currentTimeMillis()
            // Avoid duplicate tool_call_id insertion if already committed
            val alreadyExists = hasCommittedTool(sessionId,call.id)

            if (!alreadyExists) {
                val mCv = ContentValues().apply {
                    put("session_id", sessionId)
                    put("role", "tool")
                    put("content", output)
                    put("tool_calls_json", "")
                    put("tool_call_id", call.id)
                    put("tool_name", call.name)
                    put("attachments_json", "")
                    put("reasoning_content", "")
                    put("created_at", now)
                }
                db.insertOrThrow("messages", null, mCv)
                val sCv = ContentValues().apply { put("updated_at", now) }
                db.update("sessions", sCv, "id = ?", arrayOf(sessionId.toString()))
            }

            val nextLog = E2BotTask.appendStepJson(
                current.stepsLogJson,
                "TOOL_DONE",
                "${call.name} -> ${output.replace('\n', ' ').take(90)}",
                now
            )
            val tCv = ContentValues().apply {
                put("last_step", lastStep)
                put("pending_tool_call_id", "")
                put("pending_tool_name", "")
                put("pending_tool_args", "")
                put("pending_tool_side_effect", 0)
                if (!newTargetPackage.isNullOrBlank()) {
                    put("target_package", newTargetPackage)
                }
                put("steps_log_json", nextLog)
                put("updated_at", now)
            }
            db.update("e2bot_tasks", tCv, "id = ?", arrayOf(taskId.toString()))
            db.setTransactionSuccessful()
            db.rawQuery("SELECT * FROM e2bot_tasks WHERE id = ?", arrayOf(taskId.toString()))
                .use { c -> if (c.moveToFirst()) readE2BotTaskCursor(c) else null }
        } finally {
            db.endTransaction()
        }
    }

    /**
     * Reconciles tasks left in RUNNING when the OS killed the process:
     * - If killed AFTER a side-effecting tool was dispatched & BEFORE its result was committed:
     *   marks INTERRUPTED + SIDE_EFFECT_UNCERTAIN (never silently re-runs side-effecting actions!).
     * - If killed during LLM inference or a read-only tool:
     *   marks INTERRUPTED + READ_CHECKPOINT so it can safely resume from the saved checkpoint.
     */
    fun reconcileInterruptedE2BotTasks(isZh: Boolean = true): List<E2BotTask> {
        val db = writableDatabase
        db.beginTransactionNonExclusive()
        return try {
            val stuckRunning = ArrayList<E2BotTask>()
            db.rawQuery(
                "SELECT * FROM e2bot_tasks WHERE status = ? ORDER BY id ASC",
                arrayOf(E2BotTaskStatus.RUNNING.name)
            ).use { c ->
                while (c.moveToNext()) stuckRunning.add(readE2BotTaskCursor(c))
            }

            val reconciled = ArrayList<E2BotTask>()
            val now = System.currentTimeMillis()
            for (t in stuckRunning) {
                val uncertainSideEffect = t.pendingToolCallId.isNotBlank() && t.pendingToolSideEffect
                val waitKind = if (uncertainSideEffect) {
                    E2BotWaitKind.SIDE_EFFECT_UNCERTAIN
                } else {
                    E2BotWaitKind.READ_CHECKPOINT
                }
                val reason = if (uncertainSideEffect) {
                    if (isZh) {
                        "执行中断：进程在有副作用工具「${t.pendingToolName}」(${t.pendingToolArgs.take(70)}) 发出后、结果落库前终止，该步实际执行结果未知。为防止重复点击、提交或写入，系统未自动重做，请选择如何继续。"
                    } else {
                        "Execution interrupted while '${t.pendingToolName}' was in flight (outcome unknown). Paused to avoid duplicate side effects."
                    }
                } else {
                    val where = t.pendingToolName.ifBlank { if (isZh) "模型推理" else "LLM inference" }
                    if (isZh) {
                        "执行中断：进程在只读/思考步骤（$where）期间被系统回收，尚未产生未落库副作用，可从检查点安全继续。"
                    } else {
                        "Execution interrupted during read-only step ($where). Safe to resume from checkpoint."
                    }
                }
                val stepLabel = if (isZh) "执行中断（待用户处理）" else "Interrupted"
                val nextLog = E2BotTask.appendStepJson(t.stepsLogJson, "INTERRUPTED", reason, now)
                val cv = ContentValues().apply {
                    put("status", E2BotTaskStatus.INTERRUPTED.name)
                    put("wait_kind", waitKind.name)
                    put("last_step", stepLabel)
                    put("waiting_reason", reason)
                    put("result_text", reason)
                    put("steps_log_json", nextLog)
                    put("updated_at", now)
                }
                db.update("e2bot_tasks", cv, "id = ?", arrayOf(t.id.toString()))
                db.rawQuery("SELECT * FROM e2bot_tasks WHERE id = ?", arrayOf(t.id.toString()))
                    .use { c -> if (c.moveToFirst()) reconciled.add(readE2BotTaskCursor(c)) }
            }
            db.setTransactionSuccessful()
            reconciled
        } finally {
            db.endTransaction()
        }
    }

    // GPT-6.3 ASTRA [E2-V2-WORKSPACE] BEGIN
    // Purpose: remove task-local artifacts only after a committed task deletion
    private val workspaceContext = context.applicationContext
    fun deleteE2BotTask(taskId: Long): Boolean {
        val existingForCleanup = getE2BotTask(taskId)
        if (existingForCleanup != null) {
            deleteSessionAttachmentFiles(existingForCleanup.sessionId)
        }
        val db = writableDatabase
        db.beginTransactionNonExclusive()
        val removed = try {
    // GPT-6.3 ASTRA [E2-V2-WORKSPACE] END
            val task = db.rawQuery(
                "SELECT * FROM e2bot_tasks WHERE id = ?",
                arrayOf(taskId.toString())
            ).use { c -> if (c.moveToFirst()) readE2BotTaskCursor(c) else null } ?: return false
            val deleted = db.delete("e2bot_tasks", "id = ?", arrayOf(taskId.toString())) > 0
            if (deleted) {
                // GPT-6.3 ASTRA [E2-V2-MIGRATION] BEGIN
                // Purpose: Integrate V2 migration
                db.delete("v2_records","task_id = ?",arrayOf(taskId.toString()))
                db.delete("sessions", "id = ? AND is_bot_session = 1", arrayOf(task.sessionId.toString()))
                // GPT-6.3 ASTRA [E2-V2-MIGRATION] END
            }
            db.setTransactionSuccessful()
            deleted
        } finally {
            db.endTransaction()
        }
        // GPT-6.3 ASTRA [E2-V2-WORKSPACE] BEGIN
        // Purpose: restrict cleanup to the deleted task
        if (removed && java.io.File(workspaceContext.filesDir,"workspace/tasks/$taskId").exists()) {
            try {
                com.e2core.workspace.Workspace(workspaceContext.filesDir,taskId.toString()).clear()
            } catch (e: Exception) {
                if (e is java.util.concurrent.CancellationException) throw e
                android.util.Log.w("Workspace", "Artifact cleanup incomplete: ${e.javaClass.simpleName}")
            }
        }
        return removed
        // GPT-6.3 ASTRA [E2-V2-WORKSPACE] END
    }

    private fun readE2BotTaskCursor(c: android.database.Cursor): E2BotTask = E2BotTask(
        id = c.getLong(c.getColumnIndexOrThrow("id")),
        sessionId = c.getLong(c.getColumnIndexOrThrow("session_id")),
        title = c.getString(c.getColumnIndexOrThrow("title")),
        prompt = c.getString(c.getColumnIndexOrThrow("prompt")),
        status = E2BotTaskStatus.fromWire(c.getString(c.getColumnIndexOrThrow("status"))),
        waitKind = E2BotWaitKind.fromWire(c.getString(c.getColumnIndexOrThrow("wait_kind"))),
        screenAuthorized = c.getInt(c.getColumnIndexOrThrow("screen_authorized")) != 0,
        targetPackage = c.getString(c.getColumnIndexOrThrow("target_package")) ?: "",
        stepCount = c.getInt(c.getColumnIndexOrThrow("step_count")),
        tokenUsage = TokenUsage(
            c.getLong(c.getColumnIndexOrThrow("input_tokens")),
            c.getLong(c.getColumnIndexOrThrow("output_tokens")),
            c.getInt(c.getColumnIndexOrThrow("estimated_usage")) != 0
        ),
        countedRequests = c.getInt(c.getColumnIndexOrThrow("counted_requests")),
        partialUsage = c.getInt(c.getColumnIndexOrThrow("partial_usage")) != 0,
        lastStep = c.getString(c.getColumnIndexOrThrow("last_step")) ?: "",
        pendingToolCallId = c.getString(c.getColumnIndexOrThrow("pending_tool_call_id")) ?: "",
        pendingToolName = c.getString(c.getColumnIndexOrThrow("pending_tool_name")) ?: "",
        pendingToolArgs = c.getString(c.getColumnIndexOrThrow("pending_tool_args")) ?: "",
        pendingToolSideEffect = c.getInt(c.getColumnIndexOrThrow("pending_tool_side_effect")) != 0,
        waitingReason = c.getString(c.getColumnIndexOrThrow("waiting_reason")) ?: "",
        resultText = c.getString(c.getColumnIndexOrThrow("result_text")) ?: "",
        stepsLogJson = c.getString(c.getColumnIndexOrThrow("steps_log_json")) ?: "[]",
        createdAt = c.getLong(c.getColumnIndexOrThrow("created_at")),
        updatedAt = c.getLong(c.getColumnIndexOrThrow("updated_at"))
    )

    // --- SQLite: Cross-Conversation Long-Term Memories (ChatGPT-style Memory) ---

    fun getMemories(): List<MemoryItem> {
        val list = mutableListOf<MemoryItem>()
        readableDatabase.rawQuery(
            "SELECT id, content, created_at FROM memories ORDER BY created_at DESC, id DESC",
            null
        ).use { c ->
            while (c.moveToNext()) {
                list.add(
                    MemoryItem(
                        id = c.getLong(0),
                        content = c.getString(1),
                        createdAt = c.getLong(2)
                    )
                )
            }
        }
        return list
    }

    fun addOrUpdateMemory(rawContent: String): MemoryItem? {
        val clean = rawContent.trim()
        if (clean.isBlank()) return null
        val now = System.currentTimeMillis()

        // Deduplicate if identical memory already exists (case-insensitive)
        val existing = getMemories().firstOrNull { it.content.equals(clean, ignoreCase = true) }
        if (existing != null) {
            val cv = ContentValues().apply {
                put("content", clean)
                put("created_at", now)
            }
            writableDatabase.update("memories", cv, "id = ?", arrayOf(existing.id.toString()))
            return existing.copy(content = clean, createdAt = now)
        }

        val cv = ContentValues().apply {
            put("content", clean)
            put("created_at", now)
        }
        val id = writableDatabase.insertOrThrow("memories", null, cv)

        // Cap max memories at 100 by pruning oldest beyond 100
        writableDatabase.execSQL(
            """
            DELETE FROM memories WHERE id NOT IN (
                SELECT id FROM memories ORDER BY created_at DESC, id DESC LIMIT 100
            )
            """.trimIndent()
        )
        return MemoryItem(id = id, content = clean, createdAt = now)
    }

    fun editMemory(id: Long, newContent: String) {
        val clean = newContent.trim()
        if (clean.isBlank()) return
        val cv = ContentValues().apply {
            put("content", clean)
            put("created_at", System.currentTimeMillis())
        }
        writableDatabase.update("memories", cv, "id = ?", arrayOf(id.toString()))
    }

    fun deleteMemory(id: Long): Boolean {
        return writableDatabase.delete("memories", "id = ?", arrayOf(id.toString())) > 0
    }

    fun clearAllMemories() {
        writableDatabase.delete("memories", null, null)
    }

    fun exportAllConversationsJson(): String {
        val root = JSONObject()
            .put("app", "E2 Core")
            .put("schema", "e2core.gelk.v1")
            .put("exportedAt", System.currentTimeMillis())
        val memArr = JSONArray()
        for (mem in getMemories()) {
            memArr.put(
                JSONObject()
                    .put("id", mem.id)
                    .put("content", mem.content)
                    .put("createdAt", mem.createdAt)
            )
        }
        root.put("memories", memArr)
        val sessionsArr = JSONArray()
        for (s in getSessions()) {
            val sObj = JSONObject()
                .put("id", s.id)
                .put("title", s.title)
                .put("summary", s.summary)
                .put("updatedAt", s.updatedAt)
            val msgsArr = JSONArray()
            for (m in getMessages(s.id)) {
                msgsArr.put(
                    JSONObject()
                        .put("role", m.role)
                        .put("content", m.content)
                        .put("toolName", m.toolName)
                        .put("createdAt", m.createdAt)
                )
            }
            sObj.put("messages", msgsArr)
            sessionsArr.put(sObj)
        }
        root.put("sessions", sessionsArr)
        val botArr = JSONArray()
        for (t in getE2BotTasks()) {
            val verification = readableDatabase.rawQuery(
                "SELECT payload FROM v2_records WHERE task_id = ? AND kind = 'report' AND entry = 'final'",
                arrayOf(t.id.toString())
            ).use { cur -> if (cur.moveToFirst()) cur.getString(0) else "UNVERIFIED" }
            val tObj = JSONObject()
                .put("id", t.id)
                .put("title", t.title)
                .put("status", t.status.name)
                .put("verification", verification)
                .put("updatedAt", t.updatedAt)
            val msgsArr = JSONArray()
            for (m in getMessages(t.sessionId)) {
                msgsArr.put(
                    JSONObject()
                        .put("role", m.role)
                        .put("content", m.content)
                        .put("toolName", m.toolName)
                        .put("createdAt", m.createdAt)
                )
            }
            tObj.put("messages", msgsArr)
            botArr.put(tObj)
        }
        root.put("e2botTasks", botArr)

        // Include V2 automation rules, installed skill summaries, and active web monitors
        val rulesArr = JSONArray()
        runCatching { EventsV2.list(workspaceContext) }.getOrDefault(emptyList()).forEach(rulesArr::put)
        root.put("automationRules", rulesArr)

        val skillsArr = JSONArray()
        runCatching { SkillsV2.list(workspaceContext) }.getOrDefault(emptyList()).forEach { sk ->
            skillsArr.put(
                JSONObject()
                    .put("name", sk.name)
                    .put("description", sk.description)
                    .put("enabled", SkillsV2.enabled(workspaceContext, sk.name))
                    .put("history", runCatching { SkillsV2.history(workspaceContext, sk.name) }.getOrNull() ?: JSONObject())
            )
        }
        root.put("skills", skillsArr)

        val monitorsArr = JSONArray()
        runCatching { WebV2.monitors(workspaceContext) }.getOrDefault(emptyList()).forEach(monitorsArr::put)
        root.put("webMonitors", monitorsArr)

        return root.toString(2)
    }
}
