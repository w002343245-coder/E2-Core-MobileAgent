package com.agent.lite

import android.app.Application
import android.graphics.Bitmap
import android.net.Uri
import android.provider.OpenableColumns
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.agent.lite.memory.ContextBuilder
import com.agent.lite.memory.FragmentVersionInfo
import com.agent.lite.memory.LongTermMemorySnapshot
import com.agent.lite.memory.LruNlpAdapter
import com.agent.lite.memory.MemoryFragmentRecord
import com.agent.lite.memory.MemoryManager
import com.agent.lite.memory.MemoryMode
import com.agent.lite.memory.MemoryStorage
import com.agent.lite.memory.TokenBudget
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean

data class PendingToolApproval(
    val toolName: String,
    val arguments: String,
    val taintWarning: Boolean = false
)

const val NEW_BOT_TASK_ID = -1L

data class ChatUiState(
    val sessions: List<ChatSession> = emptyList(),
    val currentSessionId: Long = 0L,
    val currentSummary: String = "",
    val messages: List<ChatMessage> = emptyList(),
    val pendingAttachments: List<ChatAttachment> = emptyList(),
    val externalDraftText: String? = null,
    val streamingContent: String = "",
    val statusText: String = "",
    val isGenerating: Boolean = false,
    val pendingToolApproval: PendingToolApproval? = null,
    val errorMessage: String? = null,
    val settings: AppSettings = AppSettings(),
    val plugins: List<PluginConfig> = emptyList(),
    val scheduledTasks: List<ScheduledTask> = emptyList(),
    val botTasks: List<E2BotTask> = emptyList(),
    val showBotCenter: Boolean = false,
    val selectedBotTaskId: Long? = null,
    val botChatMessages: List<ChatMessage> = emptyList(),
    val botStreamingSlice: E2BotStreamingSlice = E2BotStreamingSlice(),
    val botVirtualPreview: E2BotVirtualPreview? = null,
    val shizukuState: com.agent.lite.screen.ShizukuAccessState = com.agent.lite.screen.ShizukuAccessState.NOT_INSTALLED,
    val botPendingAttachments: List<ChatAttachment> = emptyList(),
    val botReceiptBanner: String? = null,
    val botErrorMessage: String? = null,
    val memories: List<MemoryFragmentRecord> = emptyList(),
    val longTermSnapshot: LongTermMemorySnapshot = LongTermMemorySnapshot(),
    val memoryEngineStatus: String = "",
    val fetchedRemoteModels: List<String> = emptyList(),
    val apiVerifyMessage: String? = null,
    val isVerifyingApi: Boolean = false,
    val pluginNotice: String? = null
)

class ChatViewModel(application: Application) : AndroidViewModel(application) {

    private val appContext = application.applicationContext
    private val storage = AppStorage.getShared(appContext)
    private val memoryManager = SharedAgentRuntime.getMemoryManager(appContext)
    private val compressionProvider = memoryManager.compressionProvider
    private val contextBuilder = ContextBuilder(memoryManager)
    private val llmClient = LlmClient()
    private val mcpManager = McpManager(appContext, memoryManager, storage)
    private val e2BotEngine = E2BotEngine.getShared(appContext)
    val ttsController = E2TtsController(appContext)

    private val _uiState = MutableStateFlow(ChatUiState())
    val uiState: StateFlow<ChatUiState> = _uiState.asStateFlow()

    private var activeJob: Job? = null
    private val userCancelled = AtomicBoolean(false)

    @Volatile
    private var approvalDeferred: CompletableDeferred<Boolean>? = null

    private fun isZh(): Boolean = _uiState.value.settings.language == AppLang.ZH
    private fun defaultChatTitle(): String = if (isZh()) "新对话" else "New Chat"

    init {
        e2BotEngine.onSessionMessagesUpdated = { updatedSessionId ->
            viewModelScope.launch(Dispatchers.IO) {
                val selTaskId = _uiState.value.selectedBotTaskId
                if (selTaskId != null && selTaskId > 0L) {
                    val selTask = storage.getE2BotTask(selTaskId)
                    if (selTask != null && selTask.sessionId == updatedSessionId) {
                        val msgs = storage.getMessages(updatedSessionId)
                        _uiState.update { it.copy(botChatMessages = msgs) }
                    }
                }
            }
        }
        viewModelScope.launch {
            e2BotEngine.tasksFlow.collect { tasks ->
                _uiState.update { it.copy(botTasks = tasks) }
            }
        }
        viewModelScope.launch {
            e2BotEngine.streamingFlow.collect { slice ->
                _uiState.update { it.copy(botStreamingSlice = slice) }
            }
        }
        viewModelScope.launch {
            e2BotEngine.virtualPreviewFlow.collect { preview ->
                _uiState.update { it.copy(botVirtualPreview = preview) }
            }
        }
        viewModelScope.launch {
            mcpManager.screenDriverRouter.shizukuHost.accessStateFlow.collect { st ->
                _uiState.update { it.copy(shizukuState = st) }
            }
        }
        viewModelScope.launch(Dispatchers.IO) {
            val settings = storage.loadSettings()
            val plugins = storage.loadPlugins()
            val cachedModels = storage.loadFetchedModels()

            // Safe, idempotent migration of legacy memories & chat turns into e2_memory_lru.db
            runCatching { memoryManager.ensureLegacyMigrated(storage) }
            runCatching { ScheduledTaskManager.rescheduleAllEnabled(appContext) }
            e2BotEngine.refreshTasksState()
            e2BotEngine.ensureWorkerRunning()
            val schedTasks = storage.getScheduledTasks()
            val ltSnapshot = memoryManager.getLongTermMemorySnapshot(settings.longTermSummaryBudget)
            val counterTag = if (compressionProvider.isExactCounter) "cl100k_base (Exact)" else "UTF-8 Estimate"
            val engineStatus = "${compressionProvider.providerName} · $counterTag"

            var sessions = storage.getSessions()
            if (sessions.isEmpty()) {
                val initTitle = if (settings.language == AppLang.ZH) "新对话" else "New Chat"
                storage.createSession(initTitle)
                sessions = storage.getSessions()
            }
            val current = sessions.first()
            val msgs = storage.getMessages(current.id)
            _uiState.update {
                it.copy(
                    sessions = sessions,
                    currentSessionId = current.id,
                    currentSummary = current.summary,
                    messages = msgs,
                    settings = settings,
                    plugins = plugins,
                    scheduledTasks = schedTasks,
                    botTasks = e2BotEngine.tasksFlow.value,
                    memories = ltSnapshot.fragments,
                    longTermSnapshot = ltSnapshot,
                    memoryEngineStatus = engineStatus,
                    fetchedRemoteModels = cachedModels
                )
            }
        }
    }

    override fun onCleared() {
        super.onCleared()
        if (_uiState.value.isGenerating) {
            E2FloatingOverlay.dismiss()
        }
        ttsController.shutdown()
        llmClient.cancelActiveCall()
    }

    // --- Session Management ---

    fun createNewSession() {
        stopGeneration()
        viewModelScope.launch(Dispatchers.IO) {
            val currentId = _uiState.value.currentSessionId
            if (currentId > 0 && storage.getMessages(currentId).isEmpty()) {
                return@launch
            }
            val created = storage.createSession(defaultChatTitle())
            val sessions = storage.getSessions()
            _uiState.update {
                it.copy(
                    sessions = sessions,
                    currentSessionId = created.id,
                    currentSummary = "",
                    messages = emptyList(),
                    streamingContent = "",
                    statusText = "",
                    errorMessage = null
                )
            }
        }
    }

    fun selectSession(sessionId: Long) {
        if (sessionId == _uiState.value.currentSessionId) return
        stopGeneration()
        viewModelScope.launch(Dispatchers.IO) {
            val session = storage.getSession(sessionId) ?: return@launch
            val msgs = storage.getMessages(sessionId)
            _uiState.update {
                it.copy(
                    currentSessionId = sessionId,
                    currentSummary = session.summary,
                    messages = msgs,
                    streamingContent = "",
                    statusText = "",
                    errorMessage = null
                )
            }
        }
    }

    fun renameSession(sessionId: Long, newTitle: String) {
        val clean = newTitle.trim()
        if (clean.isBlank()) return
        viewModelScope.launch(Dispatchers.IO) {
            storage.updateSessionTitle(sessionId, clean)
            val sessions = storage.getSessions()
            _uiState.update { it.copy(sessions = sessions) }
        }
    }

    fun deleteSession(sessionId: Long) {
        if (_uiState.value.currentSessionId == sessionId) {
            stopGeneration()
        }
        viewModelScope.launch(Dispatchers.IO) {
            storage.deleteSession(sessionId)
            var sessions = storage.getSessions()
            if (sessions.isEmpty()) {
                storage.createSession(defaultChatTitle())
                sessions = storage.getSessions()
            }
            val nextSession = if (_uiState.value.currentSessionId == sessionId) {
                sessions.first()
            } else {
                sessions.firstOrNull { it.id == _uiState.value.currentSessionId } ?: sessions.first()
            }
            val msgs = storage.getMessages(nextSession.id)
            _uiState.update {
                it.copy(
                    sessions = sessions,
                    currentSessionId = nextSession.id,
                    currentSummary = nextSession.summary,
                    messages = msgs
                )
            }
        }
    }

    fun clearAllSessions() {
        stopGeneration()
        viewModelScope.launch(Dispatchers.IO) {
            storage.clearAllSessions()
            val created = storage.createSession(defaultChatTitle())
            val sessions = storage.getSessions()
            _uiState.update {
                it.copy(
                    sessions = sessions,
                    currentSessionId = created.id,
                    currentSummary = "",
                    messages = emptyList(),
                    pluginNotice = if (isZh()) "✓ 已清空全部本地对话历史" else "✓ All local chat history cleared"
                )
            }
        }
    }

    fun exportConversationsToUri(uri: Uri) {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val baseObj = JSONObject(storage.exportAllConversationsJson())
                val snap = memoryManager.getLongTermMemorySnapshot(_uiState.value.settings.longTermSummaryBudget)
                baseObj.put(
                    "lruLongTermSummary",
                    JSONObject()
                        .put("revision", snap.revision)
                        .put("compressedSummary", snap.compressedSummary)
                        .put("summaryTokens", snap.summaryTokens)
                        .put("rawTotalTokens", snap.rawTotalTokens)
                        .put("retainedCount", snap.retainedFragmentIds.size)
                        .put("standbyCount", snap.standbyFragmentIds.size)
                )
                val lruMemArr = JSONArray()
                for (f in snap.fragments) {
                    lruMemArr.put(
                        JSONObject()
                            .put("id", f.id)
                            .put("text", f.text)
                            .put("version", f.version)
                            .put("tokenCount", f.tokenCount)
                            .put("importance", f.importance)
                            .put("accessCount", f.accessCount)
                            .put("inSummary", f.id in snap.retainedFragmentIds)
                            .put("summaryRule", snap.fragmentRuleMap[f.id].orEmpty())
                            .put("isActiveConstraint", f.isActiveConstraint)
                            .put("updatedAt", f.updatedAt)
                    )
                }
                baseObj.put("lruLongTermFragments", lruMemArr)
                appContext.contentResolver.openOutputStream(uri)?.use { out ->
                    out.write(baseObj.toString(2).toByteArray(Charsets.UTF_8))
                } ?: throw IllegalStateException(if (isZh()) "无法写入目标文件" else "Cannot open output file")
                _uiState.update {
                    it.copy(
                        pluginNotice = if (isZh()) "✓ 对话与记忆记录已导出为 JSON 文件" else "✓ Chats & memories exported to JSON"
                    )
                }
            } catch (e: Exception) {
                _uiState.update {
                    it.copy(
                        pluginNotice = if (isZh()) "导出失败: ${e.message}" else "Export failed: ${e.message}"
                    )
                }
            }
        }
    }

    // --- Settings & Provider Verification ---

    fun updateSettings(newSettings: AppSettings) {
        val prev = _uiState.value.settings
        val endpointChanged = newSettings.providerId != prev.providerId ||
            newSettings.baseUrl.trim() != prev.baseUrl.trim()
        val langChanged = newSettings.language != prev.language
        val ltBudgetChanged = newSettings.longTermSummaryBudget != prev.longTermSummaryBudget
        viewModelScope.launch(Dispatchers.IO) {
            storage.saveSettings(newSettings)
            if (endpointChanged) {
                storage.saveFetchedModels(emptyList())
            }
            val updatedSnap = if (ltBudgetChanged) {
                memoryManager.getLongTermMemorySnapshot(
                    summaryBudgetTokens = newSettings.longTermSummaryBudget,
                    forceRecompress = true
                )
            } else null
            _uiState.update {
                it.copy(
                    settings = newSettings,
                    longTermSnapshot = updatedSnap ?: it.longTermSnapshot,
                    memories = updatedSnap?.fragments ?: it.memories,
                    errorMessage = null,
                    apiVerifyMessage = if (endpointChanged || langChanged) null else it.apiVerifyMessage,
                    pluginNotice = if (langChanged) null else it.pluginNotice,
                    fetchedRemoteModels = if (endpointChanged) emptyList() else it.fetchedRemoteModels
                )
            }
        }
    }

    fun verifyApiConnection() {
        if (_uiState.value.isVerifyingApi) return
        val currentSettings = _uiState.value.settings
        viewModelScope.launch {
            _uiState.update {
                it.copy(
                    isVerifyingApi = true,
                    apiVerifyMessage = if (isZh()) "正在连接并拉取模型列表..." else "Verifying & fetching models..."
                )
            }
            val res = llmClient.verifyConnection(currentSettings)
            var nextSettings = _uiState.value.settings
            if (res.remoteModels.isNotEmpty()) {
                withContext(Dispatchers.IO) {
                    storage.saveFetchedModels(res.remoteModels)
                }
                if (nextSettings.modelName.isBlank() || nextSettings.modelName !in res.remoteModels) {
                    nextSettings = nextSettings.copy(modelName = res.remoteModels.first())
                    withContext(Dispatchers.IO) {
                        storage.saveSettings(nextSettings)
                    }
                }
            }
            _uiState.update {
                it.copy(
                    settings = nextSettings,
                    isVerifyingApi = false,
                    apiVerifyMessage = res.message,
                    fetchedRemoteModels = if (res.remoteModels.isNotEmpty()) res.remoteModels else it.fetchedRemoteModels
                )
            }
        }
    }

    // --- Plugins (Local File & Remote MCP) ---

    fun addRemoteMcpPlugin(name: String, url: String) {
        val cleanUrl = url.trim()
        if (cleanUrl.isBlank()) return
        val cleanName = name.trim().ifBlank {
            cleanUrl.removePrefix("http://").removePrefix("https://").substringBefore('/')
        }
        val item = PluginConfig(
            name = cleanName,
            sourceType = PluginSourceType.REMOTE_MCP,
            enabled = true,
            url = cleanUrl,
            description = cleanUrl
        )
        val updated = _uiState.value.plugins + item
        persistPlugins(
            updated,
            if (isZh()) "✓ 已添加远程插件: $cleanName" else "✓ Remote plugin added: $cleanName"
        )
    }

    fun importLocalPluginFromUri(uri: Uri) {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val fileName = resolveFileName(uri)
                val content = appContext.contentResolver.openInputStream(uri)?.use { stream ->
                    stream.bufferedReader(Charsets.UTF_8).readText()
                } ?: throw IllegalStateException(if (isZh()) "无法读取所选文件" else "Cannot read selected file")

                val imported = mcpManager.parseLocalPluginFile(fileName, content)
                val updated = _uiState.value.plugins + imported
                storage.savePlugins(updated)
                val names = imported.joinToString(if (isZh()) "、" else ", ") { it.name }
                _uiState.update {
                    it.copy(
                        plugins = updated,
                        pluginNotice = if (isZh()) "✓ 成功导入 ${imported.size} 个插件：$names"
                        else "✓ Imported ${imported.size} plugin(s): $names"
                    )
                }
            } catch (e: Exception) {
                _uiState.update {
                    it.copy(
                        pluginNotice = if (isZh()) "导入插件失败: ${e.message}" else "Import failed: ${e.message}"
                    )
                }
            }
        }
    }

    fun togglePlugin(id: String, enabled: Boolean) {
        val updated = _uiState.value.plugins.map {
            if (it.id == id) it.copy(enabled = enabled) else it
        }
        persistPlugins(updated, null)
    }

    fun removePlugin(id: String) {
        val removed = _uiState.value.plugins.firstOrNull { it.id == id }
        val updated = _uiState.value.plugins.filterNot { it.id == id }
        val notice = removed?.let {
            if (isZh()) "已移除插件: ${it.name}" else "Removed plugin: ${it.name}"
        }
        persistPlugins(updated, notice)
    }

    fun testPlugin(plugin: PluginConfig) {
        viewModelScope.launch(Dispatchers.IO) {
            val zh = isZh()
            if (plugin.sourceType == PluginSourceType.LOCAL_FILE) {
                val toolCount = try {
                    if (plugin.localToolsJson.isBlank()) 0 else JSONArray(plugin.localToolsJson).length()
                } catch (_: Exception) {
                    0
                }
                val msg = if (zh) {
                    val hasPrompt = if (plugin.localPrompt.isNotBlank()) "含系统指令 (${plugin.localPrompt.length} 字)" else "无系统指令"
                    "✓ 本地插件 [${plugin.name}] 就绪：$toolCount 个工具，$hasPrompt"
                } else {
                    val hasPrompt = if (plugin.localPrompt.isNotBlank()) "with system prompt (${plugin.localPrompt.length} chars)" else "no prompt"
                    "✓ Local plugin [${plugin.name}] ready: $toolCount tool(s), $hasPrompt"
                }
                _uiState.update { it.copy(pluginNotice = msg) }
                return@launch
            }

            _uiState.update {
                it.copy(
                    pluginNotice = if (zh) "正在连接远程插件 [${plugin.name}]..." else "Connecting to [${plugin.name}]..."
                )
            }
            val dummySettings = _uiState.value.settings.copy(
                crossMemoryEnabled = false,
                builtinAlarmEnabled = false,
                builtinOpenAppEnabled = false,
                builtinCalendarEnabled = false,
                builtinClipboardShareEnabled = false,
                builtinContactsEnabled = false,
                builtinDeviceControlEnabled = false,
                builtinNotificationsEnabled = false,
                builtinScheduledTasksEnabled = false,
                builtinUiAutomationEnabled = false
            )
            val snap = mcpManager.prepareSnapshot(dummySettings, listOf(plugin.copy(enabled = true)))
            val msg = if (snap.warnings.isNotEmpty()) {
                snap.warnings.joinToString("; ")
            } else if (zh) {
                val promptInfo = if (snap.promptInjection.isNotBlank()) "，已加载远程 Prompt" else ""
                "✓ 连接 [${plugin.name}] 成功：发现 ${snap.tools.length()} 个远程工具$promptInfo"
            } else {
                val promptInfo = if (snap.promptInjection.isNotBlank()) ", remote prompts loaded" else ""
                "✓ Connected to [${plugin.name}]: ${snap.tools.length()} remote tool(s)$promptInfo"
            }
            _uiState.update { it.copy(pluginNotice = msg) }
        }
    }

    fun clearPluginNotice() {
        _uiState.update { it.copy(pluginNotice = null) }
    }

    // --- Memory Manager UI Operations (Create / Edit / Archive / Version Rollback / Summary Recompress) ---

    private fun refreshLongTermStateSync(forceRecompress: Boolean = true) {
        val budget = _uiState.value.settings.longTermSummaryBudget
        val snap = memoryManager.getLongTermMemorySnapshot(
            summaryBudgetTokens = budget,
            forceRecompress = forceRecompress
        )
        _uiState.update {
            it.copy(
                memories = snap.fragments,
                longTermSnapshot = snap
            )
        }
    }

    fun refreshLongTermSummaryManual() {
        viewModelScope.launch(Dispatchers.Default) {
            refreshLongTermStateSync(forceRecompress = true)
        }
    }

    fun addMemoryManual(content: String) {
        val clean = content.trim()
        if (clean.isBlank()) return
        viewModelScope.launch(Dispatchers.IO) {
            memoryManager.createMemory(content = clean, role = "user")
            refreshLongTermStateSync(forceRecompress = true)
        }
    }

    fun editMemoryManual(fragmentId: String, newContent: String) {
        val clean = newContent.trim()
        if (clean.isBlank()) return
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                memoryManager.updateMemory(fragmentId = fragmentId, newContent = clean)
            }
            refreshLongTermStateSync(forceRecompress = true)
        }
    }

    fun deleteMemoryManual(fragmentId: String) {
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                memoryManager.archiveMemory(identifier = fragmentId, forceOverrideProtection = true)
            }
            refreshLongTermStateSync(forceRecompress = true)
        }
    }

    fun loadMemoryHistory(fragmentId: String, onLoaded: (List<FragmentVersionInfo>) -> Unit) {
        viewModelScope.launch(Dispatchers.IO) {
            val versions = runCatching { memoryManager.getFragmentHistory(fragmentId) }
                .getOrDefault(emptyList())
            withContext(Dispatchers.Main) {
                onLoaded(versions)
            }
        }
    }

    fun restoreMemoryVersion(fragmentId: String, targetVersion: Int) {
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                memoryManager.restoreMemory(fragmentId = fragmentId, targetVersion = targetVersion)
            }
            val snap = memoryManager.getLongTermMemorySnapshot(
                summaryBudgetTokens = _uiState.value.settings.longTermSummaryBudget,
                forceRecompress = true
            )
            _uiState.update {
                it.copy(
                    memories = snap.fragments,
                    longTermSnapshot = snap,
                    pluginNotice = if (isZh()) "✓ 已恢复至 v$targetVersion"
                    else "✓ Restored to v$targetVersion"
                )
            }
        }
    }

    fun clearAllMemories() {
        viewModelScope.launch(Dispatchers.IO) {
            memoryManager.archiveAllLongTermMemories()
            _uiState.update {
                it.copy(
                    memories = emptyList(),
                    longTermSnapshot = LongTermMemorySnapshot(
                        summaryBudgetTokens = it.settings.longTermSummaryBudget
                    ),
                    pluginNotice = if (isZh()) "✓ 已清空全部记忆" else "✓ All memories cleared"
                )
            }
        }
    }

    fun clearError() {
        _uiState.update { it.copy(errorMessage = null) }
    }

    fun refreshShizukuState() {
        val next = mcpManager.screenDriverRouter.shizukuHost.refreshState()
        _uiState.update { it.copy(shizukuState = next) }
    }

    fun requestShizukuPermission() {
        viewModelScope.launch {
            val st = mcpManager.screenDriverRouter.shizukuHost.requestPermissionInteractive()
            _uiState.update {
                it.copy(
                    shizukuState = st,
                    pluginNotice = when (st) {
                        com.agent.lite.screen.ShizukuAccessState.ALLOWED ->
                            if (isZh()) "✓ Shizuku 特权屏幕引擎已授权就绪" else "✓ Shizuku Screen Engine authorized"
                        com.agent.lite.screen.ShizukuAccessState.SERVER_STOPPED ->
                            if (isZh()) "请先打开 Shizuku 应用启动服务（支持无线调试一键启动）" else "Please start Shizuku service in the Shizuku app first"
                        com.agent.lite.screen.ShizukuAccessState.NOT_INSTALLED ->
                            if (isZh()) "手机尚未安装 Shizuku（可继续使用原生无障碍模式）" else "Shizuku app is not installed"
                        else -> null
                    }
                )
            }
        }
    }

    fun openShizukuApp() {
        val opened = mcpManager.screenDriverRouter.shizukuHost.openShizukuApp()
        if (!opened) {
            _uiState.update {
                it.copy(
                    pluginNotice = if (isZh()) "本机尚未安装 Shizuku 应用" else "Shizuku app is not installed on this device"
                )
            }
        }
    }

    fun testVirtualDisplay() {
        viewModelScope.launch(Dispatchers.IO) {
            val zh = isZh()
            _uiState.update {
                it.copy(
                    pluginNotice = if (zh) "正在创建并自检 Shizuku 后台离屏虚拟屏..." else "Testing Shizuku offscreen VirtualDisplay..."
                )
            }
            val report = mcpManager.screenDriverRouter.runVirtualDisplaySelfTest(zh)
            _uiState.update { it.copy(pluginNotice = report) }
        }
    }

    // --- E2Bot Background Task Center & Per-Task Dedicated Chat Box ---

    fun openBotCenter(taskId: Long? = null) {
        viewModelScope.launch(Dispatchers.IO) {
            val tasks = e2BotEngine.refreshTasksState()
            val msgs = if (taskId != null && taskId > 0L) {
                val t = tasks.firstOrNull { it.id == taskId } ?: storage.getE2BotTask(taskId)
                if (t != null) storage.getMessages(t.sessionId) else emptyList()
            } else {
                emptyList()
            }
            _uiState.update {
                it.copy(
                    botTasks = tasks,
                    showBotCenter = true,
                    selectedBotTaskId = taskId,
                    botChatMessages = msgs,
                    botReceiptBanner = null,
                    botErrorMessage = null
                )
            }
        }
    }

    fun closeBotCenter() {
        _uiState.update {
            it.copy(
                showBotCenter = false,
                selectedBotTaskId = null,
                botChatMessages = emptyList(),
                botReceiptBanner = null,
                botErrorMessage = null
            )
        }
    }

    fun openNewBotTaskChat() {
        _uiState.update {
            it.copy(
                showBotCenter = true,
                selectedBotTaskId = NEW_BOT_TASK_ID,
                botChatMessages = emptyList(),
                botPendingAttachments = emptyList(),
                botReceiptBanner = null,
                botErrorMessage = null
            )
        }
    }

    fun selectBotTask(taskId: Long?) {
        if (taskId == null) {
            _uiState.update {
                it.copy(
                    selectedBotTaskId = null,
                    botChatMessages = emptyList(),
                    botReceiptBanner = null,
                    botErrorMessage = null
                )
            }
            return
        }
        if (taskId == NEW_BOT_TASK_ID) {
            openNewBotTaskChat()
            return
        }
        viewModelScope.launch(Dispatchers.IO) {
            val task = storage.getE2BotTask(taskId) ?: return@launch
            val msgs = storage.getMessages(task.sessionId)
            _uiState.update {
                it.copy(
                    selectedBotTaskId = taskId,
                    botChatMessages = msgs,
                    botPendingAttachments = emptyList(),
                    botReceiptBanner = null,
                    botErrorMessage = null
                )
            }
        }
    }

    fun sendInBotTaskChat(rawInput: String) {
        val text = rawInput.trim()
        val attachmentsToSend = _uiState.value.botPendingAttachments
        if (text.isEmpty() && attachmentsToSend.isEmpty()) return

        val settings = _uiState.value.settings
        val zh = settings.language == AppLang.ZH
        if (!ModelsV2.hasPrimary() && ((!llmClient.isKeyOptional(settings) && settings.apiKey.isBlank()) || settings.modelName.isBlank())) {
            _uiState.update {
                it.copy(
                    botErrorMessage = if (zh) "请先在设置中填写 API Key 并拉取/选择模型"
                    else "Please configure API Key and Model Name in Settings first"
                )
            }
            return
        }

        val serializedAtts = AttachmentHelper.serializeList(attachmentsToSend)
        val curTaskId = _uiState.value.selectedBotTaskId

        viewModelScope.launch {
            val str = UiStrings(settings.language)
            if (curTaskId == null || curTaskId == NEW_BOT_TASK_ID) {
                // Create a brand-new E2Bot task with its own isolated chat session (persist BEFORE receipt)
                val (created, msgs) = withContext(Dispatchers.IO) {
                    val t = e2BotEngine.submitTask(
                        prompt = text,
                        attachmentsJson = serializedAtts
                    )
                    t to storage.getMessages(t.sessionId)
                }
                _uiState.update {
                    it.copy(
                        selectedBotTaskId = created.id,
                        botChatMessages = msgs,
                        botPendingAttachments = emptyList(),
                        botErrorMessage = null,
                        botReceiptBanner = str.e2BotReceiptBanner(created.id)
                    )
                }
                E2BotService.startOrUpdate(appContext, created.id, "${created.title} · ${created.lastStep}")
            } else {
                // Follow-up turn inside THIS E2Bot task's dedicated chat box
                val pair = withContext(Dispatchers.IO) {
                    val updated = e2BotEngine.submitFollowUpToTask(
                        taskId = curTaskId,
                        prompt = text,
                        attachmentsJson = serializedAtts
                    ) ?: return@withContext null
                    updated to storage.getMessages(updated.sessionId)
                } ?: return@launch
                val (updated, msgs) = pair
                _uiState.update {
                    it.copy(
                        botChatMessages = msgs,
                        botPendingAttachments = emptyList(),
                        botErrorMessage = null,
                        botReceiptBanner = str.e2BotReceiptBanner(updated.id)
                    )
                }
                E2BotService.startOrUpdate(appContext, updated.id, "${updated.title} · ${updated.lastStep}")
            }
        }
    }

    fun dismissBotReceipt() {
        _uiState.update { it.copy(botReceiptBanner = null) }
    }

    fun clearBotError() {
        _uiState.update { it.copy(botErrorMessage = null) }
    }

    fun attachBotFilesFromUris(uris: List<Uri>) {
        if (uris.isEmpty()) return
        viewModelScope.launch(Dispatchers.IO) {
            val added = ArrayList<ChatAttachment>()
            val errs = ArrayList<String>()
            for (u in uris) {
                runCatching { AttachmentHelper.importFromUri(appContext, u) }
                    .onSuccess { added.addAll(it) }
                    .onFailure { errs.add(it.message ?: "无法读取附件") }
            }
            _uiState.update {
                it.copy(
                    botPendingAttachments = (it.botPendingAttachments + added).take(8),
                    botErrorMessage = if (errs.isNotEmpty()) errs.joinToString("; ") else it.botErrorMessage
                )
            }
        }
    }

    fun attachBotCapturedBitmap(bitmap: Bitmap) {
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { AttachmentHelper.importCapturedBitmap(appContext, bitmap) }
                .onSuccess { att ->
                    _uiState.update {
                        it.copy(botPendingAttachments = (it.botPendingAttachments + att).take(8))
                    }
                }
                .onFailure { e ->
                    _uiState.update { it.copy(botErrorMessage = e.message) }
                }
        }
    }

    fun removeBotPendingAttachment(attachmentId: String) {
        _uiState.update {
            it.copy(botPendingAttachments = it.botPendingAttachments.filterNot { a -> a.id == attachmentId })
        }
    }

    fun cancelBotTask(taskId: Long) {
        viewModelScope.launch(Dispatchers.IO) {
            e2BotEngine.cancelTask(taskId)
        }
    }

    fun deleteBotTask(taskId: Long) {
        viewModelScope.launch(Dispatchers.IO) {
            e2BotEngine.deleteTask(taskId)
            _uiState.update {
                if (it.selectedBotTaskId == taskId) {
                    it.copy(
                        selectedBotTaskId = null,
                        botChatMessages = emptyList(),
                        botReceiptBanner = null,
                        botErrorMessage = null
                    )
                } else it
            }
        }
    }

    fun grantScreenAndResumeBotTask(taskId: Long, minimizeHost: (() -> Unit)?) {
        viewModelScope.launch(Dispatchers.IO) {
            e2BotEngine.grantScreenAndResume(taskId, minimizeHost)
            val task = storage.getE2BotTask(taskId)
            if (task != null) {
                E2BotService.startOrUpdate(appContext, task.id, "${task.title} · ${task.lastStep}")
            }
        }
    }

    fun resumeInterruptedBotTask(taskId: Long, retrySideEffect: Boolean) {
        viewModelScope.launch(Dispatchers.IO) {
            e2BotEngine.resumeInterruptedTask(taskId, retrySideEffect)
            val task = storage.getE2BotTask(taskId)
            if (task != null) {
                E2BotService.startOrUpdate(appContext, task.id, "${task.title} · ${task.lastStep}")
            }
        }
    }

    fun resolveBotTaintConfirmation(taskId: Long, approved: Boolean) {
        viewModelScope.launch(Dispatchers.IO) {
            e2BotEngine.resolveTaintConfirmationAndResume(taskId, approved)
            val task = storage.getE2BotTask(taskId)
            if (task != null) {
                E2BotService.startOrUpdate(appContext, task.id, "${task.title} · ${task.lastStep}")
            }
        }
    }

    // --- Global Quick Triggers, Multimodal Attachments, TTS & Scheduled Proactive Tasks ---

    fun receiveExternalDraft(text: String, startFreshChat: Boolean) {
        val clean = text.trim()
        if (clean.isEmpty()) return
        viewModelScope.launch(Dispatchers.IO) {
            if (startFreshChat) {
                val curId = _uiState.value.currentSessionId
                val needNew = curId <= 0L || storage.getMessages(curId).isNotEmpty()
                if (needNew) {
                    val created = storage.createSession(defaultChatTitle())
                    val sessions = storage.getSessions()
                    _uiState.update {
                        it.copy(
                            sessions = sessions,
                            currentSessionId = created.id,
                            currentSummary = "",
                            messages = emptyList(),
                            externalDraftText = clean
                        )
                    }
                    return@launch
                }
            }
            _uiState.update { it.copy(externalDraftText = clean) }
        }
    }

    fun consumeExternalDraft() {
        _uiState.update { it.copy(externalDraftText = null) }
    }

    fun openScheduledSessionFromNotification(sessionId: Long) {
        stopGeneration()
        viewModelScope.launch(Dispatchers.IO) {
            val session = storage.getSession(sessionId) ?: return@launch
            val sessions = storage.getSessions()
            val msgs = storage.getMessages(sessionId)
            val tasks = storage.getScheduledTasks()
            _uiState.update {
                it.copy(
                    sessions = sessions,
                    currentSessionId = sessionId,
                    currentSummary = session.summary,
                    messages = msgs,
                    scheduledTasks = tasks,
                    errorMessage = null
                )
            }
        }
    }

    fun attachFilesFromUris(uris: List<Uri>) {
        if (uris.isEmpty()) return
        viewModelScope.launch(Dispatchers.IO) {
            val added = ArrayList<ChatAttachment>()
            val errs = ArrayList<String>()
            for (u in uris) {
                runCatching { AttachmentHelper.importFromUri(appContext, u) }
                    .onSuccess { added.addAll(it) }
                    .onFailure { errs.add(it.message ?: "无法读取附件") }
            }
            _uiState.update {
                it.copy(
                    pendingAttachments = (it.pendingAttachments + added).take(8),
                    errorMessage = if (errs.isNotEmpty()) errs.joinToString("; ") else it.errorMessage
                )
            }
        }
    }

    fun attachCapturedBitmap(bitmap: Bitmap) {
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { AttachmentHelper.importCapturedBitmap(appContext, bitmap) }
                .onSuccess { att ->
                    _uiState.update {
                        it.copy(pendingAttachments = (it.pendingAttachments + att).take(8))
                    }
                }
                .onFailure { e ->
                    _uiState.update { it.copy(errorMessage = e.message) }
                }
        }
    }

    fun removePendingAttachment(attachmentId: String) {
        _uiState.update {
            it.copy(pendingAttachments = it.pendingAttachments.filterNot { a -> a.id == attachmentId })
        }
    }

    fun toggleSpeakMessage(tag: String, rawMarkdown: String) {
        ttsController.toggleSpeak(tag, rawMarkdown, _uiState.value.settings.language)
    }

    fun addScheduledTaskManual(
        title: String,
        prompt: String,
        hour: Int,
        minute: Int,
        repeatDaily: Boolean
    ) {
        val cleanPrompt = prompt.trim()
        if (cleanPrompt.isBlank()) return
        val cleanTitle = title.trim().ifBlank { cleanPrompt.take(16) }
        viewModelScope.launch(Dispatchers.IO) {
            val created = storage.insertScheduledTask(
                ScheduledTask(
                    title = cleanTitle,
                    prompt = cleanPrompt,
                    hour = hour.coerceIn(0, 23),
                    minute = minute.coerceIn(0, 59),
                    repeatDaily = repeatDaily,
                    enabled = true
                )
            )
            ScheduledTaskManager.scheduleAlarm(appContext, created)
            val all = storage.getScheduledTasks()
            _uiState.update {
                it.copy(
                    scheduledTasks = all,
                    pluginNotice = if (isZh()) "✓ 已添加定时任务: $cleanTitle" else "✓ Scheduled task added: $cleanTitle"
                )
            }
        }
    }

    fun toggleScheduledTask(taskId: Long, enabled: Boolean) {
        viewModelScope.launch(Dispatchers.IO) {
            storage.updateScheduledTaskEnabled(taskId, enabled)
            val updated = storage.getScheduledTask(taskId)
            if (updated != null && enabled) {
                ScheduledTaskManager.scheduleAlarm(appContext, updated)
            } else {
                ScheduledTaskManager.cancelAlarm(appContext, taskId)
            }
            _uiState.update { it.copy(scheduledTasks = storage.getScheduledTasks()) }
        }
    }

    fun deleteScheduledTask(taskId: Long) {
        viewModelScope.launch(Dispatchers.IO) {
            ScheduledTaskManager.cancelAlarm(appContext, taskId)
            storage.deleteScheduledTask(taskId)
            _uiState.update { it.copy(scheduledTasks = storage.getScheduledTasks()) }
        }
    }

    fun runScheduledTaskNowManual(taskId: Long) {
        viewModelScope.launch(Dispatchers.IO) {
            _uiState.update {
                it.copy(
                    pluginNotice = if (isZh()) "正在后台执行定时任务..." else "Running scheduled task..."
                )
            }
            val result = ScheduledTaskManager.executeTaskHeadless(appContext, taskId)
            val sessions = storage.getSessions()
            val tasks = storage.getScheduledTasks()
            _uiState.update {
                it.copy(
                    sessions = sessions,
                    scheduledTasks = tasks,
                    pluginNotice = if (isZh()) "✓ 定时任务完成：${result.take(60)}" else "✓ Task done: ${result.take(60)}"
                )
            }
        }
    }

    private fun persistPlugins(plugins: List<PluginConfig>, notice: String?) {
        viewModelScope.launch(Dispatchers.IO) {
            storage.savePlugins(plugins)
            _uiState.update { it.copy(plugins = plugins, pluginNotice = notice) }
        }
    }

    private fun resolveFileName(uri: Uri): String {
        return try {
            appContext.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (idx >= 0 && cursor.moveToFirst()) cursor.getString(idx) else null
            } ?: uri.lastPathSegment?.substringAfterLast('/') ?: "plugin.json"
        } catch (_: Exception) {
            "plugin.json"
        }
    }

    // --- Core Agent Runtime + Local Offline LRU-NLP Context Builder Loop ---

    fun resolveToolApproval(approved: Boolean) {
        _uiState.update { it.copy(pendingToolApproval = null) }
        approvalDeferred?.complete(approved)
        approvalDeferred = null
    }

    fun stopGeneration() {
        userCancelled.set(true)
        E2FloatingOverlay.dismiss()
        ttsController.stop()
        approvalDeferred?.complete(false)
        approvalDeferred = null
        llmClient.cancelActiveCall()
        activeJob?.cancel()
        activeJob = null
        _uiState.update { it.copy(pendingToolApproval = null) }
    }

    fun sendMessage(rawInput: String) {
        val text = rawInput.trim()
        val attachmentsToSend = _uiState.value.pendingAttachments
        if ((text.isEmpty() && attachmentsToSend.isEmpty()) || _uiState.value.isGenerating) return

        val settings = _uiState.value.settings
        val zh = settings.language == AppLang.ZH
        // GPT-6.3 ASTRA [E2-V2-MODEL] BEGIN
        // Purpose: Integrate V2 model
        val missingKey = !llmClient.isKeyOptional(settings) && settings.apiKey.isBlank()
        val missingModel = settings.modelName.isBlank()
        if (!ModelsV2.hasPrimary() && (missingKey || missingModel)) {
        // GPT-6.3 ASTRA [E2-V2-MODEL] END
            _uiState.update {
                it.copy(
                    errorMessage = when {
                        missingKey -> if (zh) "请先点击右上角「设置」图标，填写 API Key 并选择模型"
                            else "Please tap Settings (top right) to enter API Key and select a model"
                        else -> if (zh) "请先在右上角「设置 -> 模型与接口」中测试连接并选择模型（或手动填写模型名称）"
                            else "Please select or enter a Model Name in Settings first"
                    }
                )
            }
            return
        }

        userCancelled.set(false)
        ttsController.stop()
        val sessionId = _uiState.value.currentSessionId
        val serializedAttachments = AttachmentHelper.serializeList(attachmentsToSend)

        val prevStopHook = E2FloatingOverlay.onEmergencyStop
        E2FloatingOverlay.onEmergencyStop = { stopGeneration() }

        activeJob = viewModelScope.launch {
            var activeSessionId = sessionId
            var usedCrossAppUiInTurn = false
            var ranOnVirtualDisplayInTurn = false
            var returnedToChatInTurn = false
            _uiState.update {
                it.copy(
                    isGenerating = true,
                    pendingAttachments = emptyList(),
                    streamingContent = "",
                    statusText = if (zh) "准备中..." else "Preparing...",
                    pendingToolApproval = null,
                    errorMessage = null
                )
            }

            try {
                // 1. Persist User Message & Auto-title
                val session = withContext(Dispatchers.IO) {
                    val s = storage.getSession(sessionId) ?: storage.createSession(defaultChatTitle())
                    val isFirstMsg = storage.getMessages(s.id).isEmpty()
                    storage.insertMessage(
                        ChatMessage(
                            sessionId = s.id,
                            role = "user",
                            content = text,
                            attachmentsJson = serializedAttachments
                        )
                    )
                    if (isFirstMsg || s.title == "新对话" || s.title == "New Chat") {
                        val titleSeed = text.ifBlank { attachmentsToSend.firstOrNull()?.displayName ?: defaultChatTitle() }
                        val shortTitle = titleSeed.replace('\n', ' ').take(20)
                        storage.updateSessionTitle(s.id, shortTitle)
                    }
                    s
                }
                activeSessionId = session.id
                refreshSessionMessages(session.id)

                // 2. Prepare Built-in + Local File + Remote MCP Snapshot
                val hasRemote = _uiState.value.plugins.any { it.enabled && it.sourceType == PluginSourceType.REMOTE_MCP }
                if (hasRemote) {
                    _uiState.update {
                        it.copy(statusText = if (zh) "正在同步插件工具..." else "Syncing plugin tools...")
                    }
                }
                val mcpSnapshot = mcpManager.prepareSnapshot(settings, _uiState.value.plugins)
                if (mcpSnapshot.warnings.isNotEmpty()) {
                    _uiState.update { it.copy(errorMessage = mcpSnapshot.warnings.joinToString("\n")) }
                }

                // 3. Function Calling Loop with Offline Five-Zone ContextBuilder (no artificial step cap)
                // GPT-6.3 ASTRA [RUNTIME] BEGIN
                // Purpose: ChatViewModel adapter
                val runtime = AgentExecutionCoordinator(appContext,mcpManager,mcpSnapshot,text,taskId=-session.id)
                var toolLoops = 0
                // GPT-6.3 ASTRA [RUNTIME] END
                val turnBaseId = "${session.id}_${System.currentTimeMillis()}"

                while (true) {
                    _uiState.update {
                        it.copy(
                            streamingContent = "",
                            statusText = if (toolLoops == 0) {
                                if (zh) "思考中..." else "Thinking..."
                            } else {
                                if (zh) "正在分析工具结果..." else "Analyzing tool output..."
                            }
                        )
                    }

                    val fullHistory = withContext(Dispatchers.IO) {
                        storage.getMessages(session.id)
                    }

                    // Build five-zone context offline on background CPU/IO pool (never blocks Main thread)
                    // GPT-6.3 ASTRA [RUNTIME] BEGIN
                    // Purpose: ChatViewModel adapter
                    val routedTools = runtime.tools()
                    val assembled = withContext(Dispatchers.Default) {
                    // GPT-6.3 ASTRA [RUNTIME] END
                        contextBuilder.buildContext(
                            sessionId = session.id,
                            settings = settings,
                            // Codex: account for the tool schemas sent with this inference.
                            // GPT-6.3 ASTRA [RUNTIME] BEGIN
                            // Purpose: ChatViewModel adapter
                            tools = routedTools,
                            mcpPromptInjection = runtime.injection(),
                            // GPT-6.3 ASTRA [RUNTIME] END
                            fullSessionHistory = fullHistory,
                            requestEventId = "${turnBaseId}_step$toolLoops"
                        )
                    }

                    if (assembled.compressedHistoryPreview.isNotBlank()) {
                        withContext(Dispatchers.IO) {
                            storage.updateSessionSummary(session.id, assembled.compressedHistoryPreview, 0L)
                        }
                        _uiState.update { it.copy(currentSummary = assembled.compressedHistoryPreview) }
                    }

                    var spokenOffset = 0
                    val sentenceDelims = charArrayOf('。', '！', '？', '\n', '.', '!', '?')

                    val streamResult = llmClient.streamChat(
                        settings = settings,
                        messages = assembled.openAiMessages,
                        // GPT-6.3 ASTRA [RUNTIME] BEGIN
                        // Purpose: ChatViewModel adapter
                        tools = routedTools,
                        onDeltaContent = { partial ->
                        // GPT-6.3 ASTRA [RUNTIME] END
                            _uiState.update {
                                it.copy(streamingContent = partial, statusText = "")
                            }
                            if (settings.autoSpeakReply && partial.length > spokenOffset + 8) {
                                val nextSlice = partial.substring(spokenOffset)
                                val delimIdx = nextSlice.lastIndexOfAny(sentenceDelims)
                                if (delimIdx >= 4) {
                                    val completeChunk = nextSlice.substring(0, delimIdx + 1)
                                    spokenOffset += delimIdx + 1
                                    ttsController.enqueueStreamingSentence(completeChunk, settings.language)
                                }
                            }
                        }
                    )
                    if (settings.autoSpeakReply && streamResult.content.length > spokenOffset) {
                        val tail = streamResult.content.substring(spokenOffset).trim()
                        if (tail.isNotEmpty()) {
                            ttsController.enqueueStreamingSentence(tail, settings.language)
                        }
                    }

                    withContext(Dispatchers.IO) {
                        storage.insertMessage(
                            ChatMessage(
                                sessionId = session.id,
                                role = "assistant",
                                // GPT-6.3 ASTRA [RUNTIME] BEGIN
                                // Purpose: ChatViewModel adapter
                                content = if (streamResult.toolCalls.isEmpty()) runtime.finalText(streamResult.content) else streamResult.content,
                                // GPT-6.3 ASTRA [RUNTIME] END
                                toolCallsJson = streamResult.toolCallsJson,
                                reasoningContent = streamResult.reasoningContent
                            )
                        )
                    }
                    _uiState.update { it.copy(streamingContent = "") }
                    refreshSessionMessages(session.id)

                    if (streamResult.toolCalls.isEmpty()) {
                        if (usedCrossAppUiInTurn && !ranOnVirtualDisplayInTurn && !returnedToChatInTurn && settings.autoReturnToChatAfterUi) {
                            returnedToChatInTurn = true
                            E2FloatingOverlay.dismiss()
                            mcpManager.screenDriverRouter.returnToHostChat(botTaskId = null)
                        }
                        break
                    }

                    toolLoops++

                    // GPT-6.3 ASTRA [RUNTIME] BEGIN
                    // Purpose: ChatViewModel adapter
                    for (call in runtime.batch(streamResult.toolCalls)) {
                    // GPT-6.3 ASTRA [RUNTIME] END
                        val isInternalMemoryTool = call.name == "save_memory" || call.name == "delete_memory"
                        val needsTaintConfirm = runtime.requiresTaintApproval(call)
                        val isFullAuto = settings.toolPolicy == ToolPolicy.FULL_AUTO
                        // GPT-6.3 ASTRA [E2-V2-INTEGRATION] BEGIN
                        // Purpose: Integrate V2 integration
                        val approved = if (!isFullAuto && (needsTaintConfirm || (!isInternalMemoryTool && (settings.toolPolicy == ToolPolicy.ASK || call.name in V2Tools.sensitive || call.name == "create_event_rule")))) {
                        // GPT-6.3 ASTRA [E2-V2-INTEGRATION] END
                            val waiter = CompletableDeferred<Boolean>()
                            approvalDeferred = waiter
                            _uiState.update {
                                it.copy(
                                    statusText = if (needsTaintConfirm) {
                                        if (zh) "外部数据安全确认：${call.name}..." else "External data security check: ${call.name}..."
                                    } else {
                                        if (zh) "等待确认执行 ${call.name}..." else "Waiting for approval: ${call.name}..."
                                    },
                                    pendingToolApproval = PendingToolApproval(call.name, call.arguments, taintWarning = needsTaintConfirm)
                                )
                            }
                            waiter.await()
                        } else {
                            true
                        }
                        if (approved && needsTaintConfirm) {
                            runtime.approveTaintedCall(call.id)
                        }

                        if (userCancelled.get()) break

                        val output = if (approved) {
                            if (mcpManager.isScreenControlTool(call.name)) {
                                usedCrossAppUiInTurn = true
                                if (settings.screenDriverMode == com.agent.lite.screen.ScreenDriverMode.SHIZUKU_VIRTUAL &&
                                    mcpManager.screenDriverRouter.shizukuHost.supportsVirtualDisplay()
                                ) {
                                    val vh = mcpManager.screenDriverRouter.ensureTaskVirtualSession(-session.id)
                                    if (vh != null) ranOnVirtualDisplayInTurn = true
                                }
                                if (!ranOnVirtualDisplayInTurn) {
                                    E2BotService.startChatUiGuard(
                                        appContext,
                                        if (zh) "正在跨应用执行：${call.name}" else "Running UI action: ${call.name}"
                                    )
                                }
                            }
                            _uiState.update {
                                val label = if (isInternalMemoryTool) {
                                    if (zh) "正在更新长期记忆..." else "Updating memory..."
                                } else {
                                    if (zh) "正在调用 ${call.name}..." else "Calling ${call.name}..."
                                }
                                it.copy(statusText = label)
                            }
                            // GPT-6.3 ASTRA [RUNTIME] BEGIN
                            // Purpose: ChatViewModel adapter
                            runtime.execute(call)
                            // GPT-6.3 ASTRA [RUNTIME] END
                        } else {
                            // GPT-6.3 ASTRA [E2-V2-VERIFY] BEGIN
                            // Purpose: Integrate V2 verify
                            runtime.denied(call.name)
                            if (zh) "用户已拒绝执行工具 ${call.name}" else "User denied execution of tool ${call.name}"
                            // GPT-6.3 ASTRA [E2-V2-VERIFY] END
                        }

                        withContext(Dispatchers.IO) {
                            storage.insertMessage(
                                ChatMessage(
                                    sessionId = session.id,
                                    role = "tool",
                                    content = output,
                                    toolCallId = call.id,
                                    toolName = call.name
                                )
                            )
                            if (isInternalMemoryTool) {
                                refreshLongTermStateSync(forceRecompress = true)
                            }
                            if (call.name in ScheduledTaskManager.TOOL_NAMES) {
                                val tasks = storage.getScheduledTasks()
                                _uiState.update { it.copy(scheduledTasks = tasks) }
                            }
                        }
                        // GPT-6.3 ASTRA [RUNTIME] BEGIN
                        // Purpose: ChatViewModel adapter
                        refreshSessionMessages(session.id)
                    }
                    if (runtime.pause != null) {
                        withContext(Dispatchers.IO) {
                            storage.insertMessage(ChatMessage(sessionId = session.id,role = "assistant",content = runtime.pause!!))
                        }
                        refreshSessionMessages(session.id)
                        break
                    }
                }

                // Trigger asynchronous background incremental pre-compression after turn completes
                        // GPT-6.3 ASTRA [RUNTIME] END
                scheduleBackgroundPreCompression(session.id)
            } catch (e: Exception) {
                val partial = _uiState.value.streamingContent
                if (activeSessionId > 0L) {
                    val stopNote = if (zh) "[用户已停止生成，未执行该动作]" else "[Stopped by user; tool not executed]"
                    withContext(Dispatchers.IO) {
                        // Heal any dangling tool_calls on the last assistant message if user stopped mid-approval or mid-tool
                        val curMsgs = storage.getMessages(activeSessionId)
                        val lastAsstIdx = curMsgs.indexOfLast { it.role == "assistant" }
                        if (lastAsstIdx >= 0 && curMsgs.subList(lastAsstIdx + 1, curMsgs.size).none { it.role == "user" }) {
                            val allCalls = curMsgs[lastAsstIdx].parseToolCalls()
                            if (allCalls.isNotEmpty()) {
                                val doneIds = curMsgs.subList(lastAsstIdx + 1, curMsgs.size)
                                    .filter { it.role == "tool" && it.toolCallId.isNotBlank() }
                                    .map { it.toolCallId }
                                    .toSet()
                                for (c in allCalls) {
                                    if (c.id !in doneIds) {
                                        storage.insertMessage(
                                            ChatMessage(
                                                sessionId = activeSessionId,
                                                role = "tool",
                                                content = stopNote,
                                                toolCallId = c.id,
                                                toolName = c.name
                                            )
                                        )
                                    }
                                }
                            }
                        }
                        if (partial.isNotBlank()) {
                            val stopTag = if (zh) "[已停止生成]" else "[Stopped]"
                            storage.insertMessage(
                                ChatMessage(
                                    sessionId = activeSessionId,
                                    role = "assistant",
                                    content = if (userCancelled.get()) "$partial\n\n$stopTag" else partial
                                )
                            )
                        }
                    }
                    refreshSessionMessages(activeSessionId)
                }

                if (!userCancelled.get() && e !is CancellationException) {
                    _uiState.update {
                        it.copy(
                            errorMessage = e.message ?: if (zh) "请求异常，请检查网络或 API 配置"
                            else "Request failed; please check network or API settings"
                        )
                    }
                }
            } finally {
                withContext(kotlinx.coroutines.NonCancellable) {
                    if (activeSessionId > 0L) {
                        mcpManager.screenDriverRouter.unregisterTaskVirtualSession(-activeSessionId)?.let { vh ->
                            runCatching { mcpManager.screenDriverRouter.shizukuHost.closeVirtualSession(vh.leaseId) }
                        }
                    }
                    mcpManager.screenDriverRouter.unregisterTaskVirtualSession(
                        com.agent.lite.screen.ScreenDriverRouter.DEFAULT_CHAT_VIRTUAL_SCOPE_ID
                    )?.let { vh ->
                        runCatching { mcpManager.screenDriverRouter.shizukuHost.closeVirtualSession(vh.leaseId) }
                    }
                }
                if (usedCrossAppUiInTurn) {
                    E2BotService.stopChatUiGuard(appContext)
                    if (!ranOnVirtualDisplayInTurn && !returnedToChatInTurn && !userCancelled.get() && settings.autoReturnToChatAfterUi) {
                        withContext(kotlinx.coroutines.NonCancellable) {
                            mcpManager.screenDriverRouter.returnToHostChat(botTaskId = null)
                        }
                    }
                }
                E2FloatingOverlay.onEmergencyStop = prevStopHook
                E2FloatingOverlay.dismissDelayed(1200L)
                _uiState.update {
                    it.copy(
                        isGenerating = false,
                        streamingContent = "",
                        statusText = "",
                        pendingToolApproval = null
                    )
                }
            }
        }
    }

    /**
     * Background pre-compression so foreground context building remains instant.
     */
    private fun scheduleBackgroundPreCompression(sessionId: Long?) {
        val curSettings = _uiState.value.settings
        viewModelScope.launch(Dispatchers.Default) {
            runCatching {
                if (curSettings.crossMemoryEnabled) {
                    val snap = memoryManager.getLongTermMemorySnapshot(
                        summaryBudgetTokens = curSettings.longTermSummaryBudget,
                        forceRecompress = false
                    )
                    _uiState.update { it.copy(longTermSnapshot = snap, memories = snap.fragments) }
                }
                if (sessionId != null && curSettings.compressEnabled) {
                    val msgs = storage.getMessages(sessionId)
                    val triples = msgs.mapNotNull { m -> ContextBuilder.toMemoryIngestTriple(m) }
                    memoryManager.ingestConversationMessages(sessionId, triples)
                    val histBudget = (curSettings.contextTokenBudget / 2).coerceAtLeast(256)
                    memoryManager.compressMemory(
                        blockId = MemoryManager.sessionBlockId(sessionId),
                        budget = TokenBudget(inputLimit = histBudget, reserved = 0),
                        mode = MemoryMode.CONTEXT,
                        recentTurns = 0
                    )
                }
            }
        }
    }

    private suspend fun refreshSessionMessages(sessionId: Long) {
        val budget = _uiState.value.settings.longTermSummaryBudget
        val (sessions, msgs, snap) = withContext(Dispatchers.IO) {
            Triple(
                storage.getSessions(),
                storage.getMessages(sessionId),
                memoryManager.getLongTermMemorySnapshot(budget, forceRecompress = false)
            )
        }
        _uiState.update {
            it.copy(
                sessions = sessions,
                messages = msgs,
                memories = snap.fragments,
                longTermSnapshot = snap
            )
        }
    }
}
