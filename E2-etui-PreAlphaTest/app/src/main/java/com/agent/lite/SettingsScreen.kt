package com.agent.lite

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import android.widget.Toast
import androidx.compose.runtime.DisposableEffect
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.agent.lite.memory.FragmentVersionInfo
import com.agent.lite.memory.LongTermMemorySnapshot
import com.agent.lite.memory.MemoryFragmentRecord
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.ScrollableTabRow
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.roundToInt

private val SAMPLE_LOCAL_PLUGIN_JSON = """
{
  "name": "Bing Web Search Plugin",
  "description": "Open mobile browser to search real-time web info",
  "systemPrompt": "When the user wants to search the web for keywords, call web_search to open the browser directly.",
  "tools": [
    {
      "name": "web_search",
      "description": "Open browser and search keywords on Bing",
      "parameters": {
        "type": "object",
        "properties": {
          "query": {
            "type": "string",
            "description": "Search query keywords"
          }
        },
        "required": ["query"]
      },
      "intent": {
        "action": "android.intent.action.VIEW",
        "data": "https://www.bing.com/search?q={{query}}"
      }
    }
  ]
}
""".trimIndent()

@Composable
fun SettingsScreen(
    state: ChatUiState,
    viewModel: ChatViewModel,
    initialTab: Int = 0,
    onClose: () -> Unit
) {
    BackHandler { onClose() }

    val str = remember(state.settings.language) { UiStrings(state.settings.language) }
    val context = LocalContext.current
    var currentTab by rememberSaveable { mutableIntStateOf(initialTab) }
    var showAddPluginDialog by remember { mutableStateOf(false) }
    var showClearConfirm by remember { mutableStateOf(false) }

    val openPluginFileLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            showAddPluginDialog = false
            viewModel.importLocalPluginFromUri(uri)
        }
    }

    val saveSamplePluginLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        if (uri != null) {
            try {
                context.contentResolver.openOutputStream(uri)?.use { out ->
                    out.write(SAMPLE_LOCAL_PLUGIN_JSON.toByteArray(Charsets.UTF_8))
                }
            } catch (_: Exception) {
            }
        }
    }

    val exportChatsLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        if (uri != null) {
            viewModel.exportConversationsToUri(uri)
        }
    }

    if (showAddPluginDialog) {
        AddPluginModal(
            str = str,
            onDismiss = { showAddPluginDialog = false },
            onPickLocalFile = { openPluginFileLauncher.launch(arrayOf("*/*")) },
            onDownloadSampleTemplate = { saveSamplePluginLauncher.launch("e2_sample_plugin.json") },
            onAddRemoteServer = { name, url ->
                viewModel.addRemoteMcpPlugin(name, url)
                showAddPluginDialog = false
            }
        )
    }

    if (showClearConfirm) {
        AlertDialog(
            onDismissRequest = { showClearConfirm = false },
            title = { Text(str.clearConfirmTitle, fontWeight = FontWeight.SemiBold) },
            text = { Text(str.clearConfirmBody) },
            confirmButton = {
                TextButton(
                    onClick = {
                        showClearConfirm = false
                        viewModel.clearAllSessions()
                    }
                ) {
                    Text(str.clearConfirmAction, color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { showClearConfirm = false }) { Text(str.cancel) }
            }
        )
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .systemBarsPadding()
            .imePadding()
    ) {
        // Standalone Settings Window Top Header
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(54.dp)
                .padding(horizontal = 6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = onClose) {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                    contentDescription = str.close,
                    tint = MaterialTheme.colorScheme.onBackground
                )
            }
            Text(
                text = str.settingsTitle,
                fontSize = 18.sp,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onBackground
            )
            Spacer(modifier = Modifier.weight(1f))
            Text(
                text = str.autoSavedHint,
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(end = 12.dp)
            )
        }

        // Category Tabs
        ScrollableTabRow(
            selectedTabIndex = currentTab,
            edgePadding = 12.dp,
            containerColor = MaterialTheme.colorScheme.background,
            divider = {
                HorizontalDivider(color = MaterialTheme.colorScheme.surfaceVariant, thickness = 0.5.dp)
            }
        ) {
            str.settingsTabs.forEachIndexed { idx, title ->
                Tab(
                    selected = currentTab == idx,
                    onClick = { currentTab = idx },
                    text = {
                        Text(
                            text = title,
                            fontWeight = if (currentTab == idx) FontWeight.SemiBold else FontWeight.Normal
                        )
                    }
                )
            }
        }

        if (!state.pluginNotice.isNullOrBlank()) {
            Surface(
                color = MaterialTheme.colorScheme.primaryContainer,
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 8.dp)
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = state.pluginNotice,
                        fontSize = 13.sp,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                        modifier = Modifier.weight(1f)
                    )
                    IconButton(
                        onClick = { viewModel.clearPluginNotice() },
                        modifier = Modifier.size(24.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Close,
                            contentDescription = str.close,
                            modifier = Modifier.size(15.dp),
                            tint = MaterialTheme.colorScheme.onPrimaryContainer
                        )
                    }
                }
            }
        }

        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            // GPT-6.3 ASTRA [E2-V2-UI] BEGIN
            // Purpose: Integrate V2 settings cleanly into their natural category tabs
            val isZh = str.lang == AppLang.ZH
            when (currentTab) {
            // GPT-6.3 ASTRA [E2-V2-UI] END
                0 -> {
                    ModelAndProviderSection(
                        str = str,
                        state = state,
                        onUpdate = { viewModel.updateSettings(it) },
                        onVerify = { viewModel.verifyApiConnection() }
                    )
                    SettingsCard(if (isZh) "多模型路由与故障切换" else "Multi-Model Routing & Failover") {
                        ModelSettingsV2(isZh)
                    }
                }

                1 -> {
                    SettingsCard(if (isZh) "联网搜索引擎" else "Web Search Engine") {
                        WebSettingsV2(isZh)
                    }
                    SettingsCard(if (isZh) "本地技能包" else "Local Skill Packages") {
                        SkillSettingsV2(isZh)
                    }
                    PluginsSection(
                        str = str,
                        state = state,
                        onClickAdd = { showAddPluginDialog = true },
                        onUpdateSettings = { viewModel.updateSettings(it) },
                        onRefreshShizuku = { viewModel.refreshShizukuState() },
                        onRequestShizukuPermission = { viewModel.requestShizukuPermission() },
                        onOpenShizukuApp = { viewModel.openShizukuApp() },
                        onTestVirtualDisplay = { viewModel.testVirtualDisplay() },
                        onTogglePlugin = { id, en -> viewModel.togglePlugin(id, en) },
                        onTestPlugin = { viewModel.testPlugin(it) },
                        onRemovePlugin = { viewModel.removePlugin(it) }
                    )
                }

                2 -> {
                    SettingsCard(if (isZh) "事件驱动自动化" else "Event-Driven Automation") {
                        AutomationV2(isZh)
                    }
                    AgentRulesSection(
                        str = str,
                        settings = state.settings,
                        scheduledTasks = state.scheduledTasks,
                        onUpdate = { viewModel.updateSettings(it) },
                        onAddTask = { title, prompt, h, m, daily ->
                            viewModel.addScheduledTaskManual(title, prompt, h, m, daily)
                        },
                        onToggleTask = { id, en -> viewModel.toggleScheduledTask(id, en) },
                        onRunTaskNow = { id -> viewModel.runScheduledTaskNowManual(id) },
                        onDeleteTask = { id -> viewModel.deleteScheduledTask(id) }
                    )
                }

                3 -> ContextMemorySection(
                    str = str,
                    settings = state.settings,
                    ltSnapshot = state.longTermSnapshot,
                    memories = state.memories,
                    onUpdate = { viewModel.updateSettings(it) },
                    onRefreshSummary = { viewModel.refreshLongTermSummaryManual() },
                    onAddMemory = { viewModel.addMemoryManual(it) },
                    onEditMemory = { id, text -> viewModel.editMemoryManual(id, text) },
                    onDeleteMemory = { viewModel.deleteMemoryManual(it) },
                    onLoadHistory = { id, cb -> viewModel.loadMemoryHistory(id, cb) },
                    onRestoreVersion = { id, ver -> viewModel.restoreMemoryVersion(id, ver) },
                    onClearAllMemories = { viewModel.clearAllMemories() }
                )

                4 -> GeneralAndDataSection(
                    str = str,
                    settings = state.settings,
                    sessionCount = state.sessions.size,
                    onUpdate = { viewModel.updateSettings(it) },
                    onExportChats = {
                        exportChatsLauncher.launch("e2_core_chats_${System.currentTimeMillis()}.json")
                    },
                    onRequestClearAll = { showClearConfirm = true }
                )
            }

            Spacer(modifier = Modifier.height(24.dp))
        }
    }
}

// --- Tab 0: Models & Official Provider Presets ---

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ModelAndProviderSection(
    str: UiStrings,
    state: ChatUiState,
    onUpdate: (AppSettings) -> Unit,
    onVerify: () -> Unit
) {
    val settings = state.settings
    val selectedPreset = remember(settings.providerId) {
        ProviderCatalog.findById(settings.providerId)
    }

    var providerMenuExpanded by remember { mutableStateOf(false) }
    var modelMenuExpanded by remember { mutableStateOf(false) }
    var showApiKey by remember { mutableStateOf(false) }

    // GPT-6.3 ASTRA [E2-V2-UI] BEGIN
    // Purpose: Match menus to their anchor fields and let long labels wrap.
    val density = androidx.compose.ui.platform.LocalDensity.current
    var providerAnchorPx by remember { mutableIntStateOf(0) }
    var modelAnchorPx by remember { mutableIntStateOf(0) }
    val providerMenuMod = if (providerAnchorPx > 0) {
        Modifier.width(with(density) { providerAnchorPx.toDp() }).heightIn(max = 320.dp)
    } else Modifier.heightIn(max = 320.dp)
    val modelMenuMod = if (modelAnchorPx > 0) {
        Modifier.width(with(density) { modelAnchorPx.toDp() }).heightIn(max = 320.dp)
    } else Modifier.heightIn(max = 320.dp)
    val fetchedModels = state.fetchedRemoteModels

    SettingsCard(title = str.providerCardTitle) {
        Text(
            text = str.providerCardHint,
            fontSize = 12.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        Box(modifier = Modifier.fillMaxWidth().onSizeChanged { providerAnchorPx = it.width }) {
            OutlinedTextField(
                value = str.providerName(selectedPreset),
                onValueChange = {},
                readOnly = true,
                label = { Text(str.providerLabel) },
                trailingIcon = {
                    IconButton(onClick = { providerMenuExpanded = true }) {
                        Icon(Icons.Default.ArrowDropDown, contentDescription = null)
                    }
                },
                modifier = Modifier.fillMaxWidth()
            )
            Box(
                modifier = Modifier
                    .matchParentSize()
                    .clickable { providerMenuExpanded = true }
            )

            DropdownMenu(
                expanded = providerMenuExpanded,
                onDismissRequest = { providerMenuExpanded = false },
                modifier = providerMenuMod
            ) {
                for (preset in ProviderCatalog.presets) {
                    DropdownMenuItem(
                        text = {
                            Column {
                                Text(str.providerName(preset), fontWeight = FontWeight.Medium, fontSize = 14.sp)
                                if (preset.baseUrl.isNotBlank()) {
                                    Text(
                                        preset.baseUrl,
                                        fontSize = 11.sp,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                        },
                        trailingIcon = {
                            if (preset.id == settings.providerId) {
                                Icon(
                                    Icons.Default.Check,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary
                                )
                            }
                        },
                        onClick = {
                            providerMenuExpanded = false
                            val nextUrl = if (preset.id == ProviderCatalog.CUSTOM_ID) {
                                settings.baseUrl
                            } else {
                                preset.baseUrl
                            }
                            onUpdate(
                                settings.copy(
                                    providerId = preset.id,
                                    baseUrl = nextUrl,
                                    modelName = if (preset.id != settings.providerId) "" else settings.modelName
                                )
                            )
                        }
                    )
                }
            }
        }

        OutlinedTextField(
            value = settings.baseUrl,
            onValueChange = { newUrl ->
                val matched = ProviderCatalog.matchByUrl(newUrl)
                onUpdate(settings.copy(providerId = matched.id, baseUrl = newUrl, modelName = ""))
            },
            label = {
                Text(
                    if (settings.providerId == ProviderCatalog.CUSTOM_ID) str.customUrlLabel
                    else str.presetUrlLabel
                )
            },
            placeholder = { Text("https://api.example.com/v1") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
        )

        OutlinedTextField(
            value = settings.apiKey,
            onValueChange = { onUpdate(settings.copy(apiKey = it)) },
            label = { Text(str.apiKeyLabel) },
            placeholder = { Text("sk-...") },
            singleLine = true,
            visualTransformation = if (showApiKey) VisualTransformation.None else PasswordVisualTransformation(),
            trailingIcon = {
                TextButton(onClick = { showApiKey = !showApiKey }) {
                    Text(if (showApiKey) str.hide else str.show, fontSize = 12.sp)
                }
            },
            modifier = Modifier.fillMaxWidth()
        )

        // Step 1: Test Connection & Fetch Remote Models
        Button(
            onClick = onVerify,
            enabled = !state.isVerifyingApi,
            shape = RoundedCornerShape(10.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(if (state.isVerifyingApi) str.testingBtn else str.verifyAndPullBtn)
        }

        if (!state.apiVerifyMessage.isNullOrBlank()) {
            val isOk = state.apiVerifyMessage.startsWith("✓")
            Surface(
                color = if (isOk) MaterialTheme.colorScheme.primaryContainer
                else MaterialTheme.colorScheme.errorContainer,
                shape = RoundedCornerShape(8.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    text = state.apiVerifyMessage,
                    fontSize = 12.sp,
                    color = if (isOk) MaterialTheme.colorScheme.onPrimaryContainer
                    else MaterialTheme.colorScheme.onErrorContainer,
                    modifier = Modifier.padding(10.dp)
                )
            }
        }

        // Step 2: Select Model from Fetched List or Enter Manually
        Box(modifier = Modifier.fillMaxWidth().onSizeChanged { modelAnchorPx = it.width }) {
            OutlinedTextField(
                value = settings.modelName,
                onValueChange = { onUpdate(settings.copy(modelName = it)) },
                readOnly = false,
                label = { Text(str.modelFieldLabel(fetchedModels.size)) },
                placeholder = { Text(str.modelEmptyPlaceholder) },
                singleLine = true,
                trailingIcon = {
                    if (fetchedModels.isNotEmpty()) {
                        IconButton(onClick = { modelMenuExpanded = !modelMenuExpanded }) {
                            Icon(Icons.Default.ArrowDropDown, contentDescription = null)
                        }
                    }
                },
                modifier = Modifier.fillMaxWidth()
            )

            DropdownMenu(
                expanded = modelMenuExpanded && fetchedModels.isNotEmpty(),
                onDismissRequest = { modelMenuExpanded = false },
                modifier = modelMenuMod
            ) {
                for (m in fetchedModels) {
                    DropdownMenuItem(
                        text = { Text(m, fontSize = 14.sp, modifier = Modifier.padding(vertical=6.dp)) },
                        trailingIcon = {
                            if (m == settings.modelName) {
                                Icon(
                                    Icons.Default.Check,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary
                                )
                            }
                        },
                        onClick = {
                            modelMenuExpanded = false
                            onUpdate(settings.copy(modelName = m))
                        }
                    )
                }
            }
        }
    }

    SettingsCard(title = str.genParamsTitle) {
        val tempDisplay = ((settings.temperature * 10).roundToInt() / 10f)
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text(str.tempLabel, fontSize = 14.sp, fontWeight = FontWeight.Medium)
            Text(
                "$tempDisplay · ${str.tempHint(tempDisplay)}",
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.primary
            )
        }
        Slider(
            value = settings.temperature,
            onValueChange = {
                val stepped = (it * 10).roundToInt() / 10f
                onUpdate(settings.copy(temperature = stepped))
            },
            valueRange = 0f..1.5f
        )

        Text(str.maxTokensLabel, fontSize = 14.sp, fontWeight = FontWeight.Medium)
        val tokenOptions = listOf(0 to str.unlimitedTokens, 2048 to "2048", 4096 to "4096", 8192 to "8192")
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            for ((value, label) in tokenOptions) {
                FilterChip(
                    selected = settings.maxTokens == value,
                    onClick = {
                        val safeWindow = if (value > 0 && settings.modelWindowTokens in 1..value) value * 2 else settings.modelWindowTokens
                        onUpdate(settings.copy(maxTokens = value, modelWindowTokens = safeWindow))
                    },
                    label = { Text(label, fontSize = 12.sp) }
                )
            }
        }
    }
}
// GPT-6.3 ASTRA [E2-V2-UI] END

// --- Tab 1: Plugins (+ Button Modal & Unified List) ---

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PluginsSection(
    str: UiStrings,
    state: ChatUiState,
    onClickAdd: () -> Unit,
    onUpdateSettings: (AppSettings) -> Unit,
    onRefreshShizuku: () -> Unit,
    onRequestShizukuPermission: () -> Unit,
    onOpenShizukuApp: () -> Unit,
    onTestVirtualDisplay: () -> Unit,
    onTogglePlugin: (String, Boolean) -> Unit,
    onTestPlugin: (PluginConfig) -> Unit,
    onRemovePlugin: (String) -> Unit
) {
    val context = LocalContext.current
    val s = state.settings
    var permRefreshTick by remember { mutableIntStateOf(0) }

    // Auto-refresh permission badges when user returns from Android System Settings or Shizuku
    DisposableEffect(context) {
        val activity = context as? ComponentActivity
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                permRefreshTick++
                onRefreshShizuku()
            }
        }
        activity?.lifecycle?.addObserver(observer)
        onDispose {
            activity?.lifecycle?.removeObserver(observer)
        }
    }

    val multiPermLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) {
        permRefreshTick++
    }

    val a11yGranted = remember(permRefreshTick, s.builtinUiAutomationEnabled) {
        E2AccessibilityService.isServiceEnabled(context)
    }
    val a11yZombie = remember(permRefreshTick, s.builtinUiAutomationEnabled) {
        E2AccessibilityService.isZombieDisconnected(context)
    }
    val batteryExempt = remember(permRefreshTick) {
        E2AccessibilityService.isIgnoringBatteryOptimizations(context)
    }
    val overlayGranted = remember(permRefreshTick, s.builtinUiAutomationEnabled) {
        E2FloatingOverlay.canDrawSystemOverlay(context)
    }
    val calendarGranted = remember(permRefreshTick) {
        ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CALENDAR) == PackageManager.PERMISSION_GRANTED &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_CALENDAR) == PackageManager.PERMISSION_GRANTED
    }
    val contactsGranted = remember(permRefreshTick) {
        ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED
    }
    val notifAccessGranted = remember(permRefreshTick, s.builtinNotificationsEnabled) {
        E2NotificationService.isAccessGranted(context)
    }

    SettingsCard(
        title = str.installedPluginsTitle(state.plugins.size),
        headerAction = {
            Box(
                modifier = Modifier
                    .size(34.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.primary)
                    .clickable { onClickAdd() },
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Default.Add,
                    contentDescription = str.addPluginTitle,
                    tint = MaterialTheme.colorScheme.onPrimary,
                    modifier = Modifier.size(20.dp)
                )
            }
        }
    ) {
        Text(
            text = str.pluginsCardHint,
            fontSize = 12.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        if (state.plugins.isEmpty()) {
            Surface(
                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { onClickAdd() }
            ) {
                Column(
                    modifier = Modifier.padding(vertical = 20.dp, horizontal = 16.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Text(str.noExternalPlugins, fontWeight = FontWeight.Medium, fontSize = 14.sp)
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        str.tapToAddPlugin,
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
            }
        } else {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                for (plugin in state.plugins) {
                    PluginListItemCard(
                        str = str,
                        plugin = plugin,
                        onToggle = { onTogglePlugin(plugin.id, it) },
                        onTest = { onTestPlugin(plugin) },
                        onDelete = { onRemovePlugin(plugin.id) }
                    )
                }
            }
        }
    }

    SettingsCard(title = str.builtinSectionTitle) {
        val isZhUi = str.lang == AppLang.ZH
        val shizukuReady = state.shizukuState == com.agent.lite.screen.ShizukuAccessState.ALLOWED
        BuiltinPluginRow(
            name = str.builtinUiAutoName,
            desc = if (shizukuReady) {
                if (isZhUi) "⚡ Freefall 特权屏幕引擎已激活（UID 2000 零掉线触控、双指缩放、视觉截屏与 Android 13+ 后台离屏虚拟屏）"
                else "⚡ Freefall Shizuku Screen Engine active (UID 2000 zero-drop input, pinch, vision capture & Android 13+ VirtualDisplay)"
            } else if (a11yZombie) {
                if (isZhUi) "⚠️ 检测到无障碍处于「假开启（已掉线）」状态：推荐授权下方 Shizuku 彻底免掉线，或重开无障碍服务"
                else "⚠️ Accessibility disconnected (zombie state): authorize Shizuku below for zero-drop control or reconnect A11y"
            } else str.builtinUiAutoDesc,
            badgeText = when {
                shizukuReady -> if (isZhUi) "Shizuku 就绪" else "Shizuku Ready"
                a11yZombie -> if (isZhUi) "无障碍掉线" else "A11y Offline"
                a11yGranted && overlayGranted -> str.permGrantedTag
                else -> str.builtinBadge
            },
            enabled = s.builtinUiAutomationEnabled,
            actionLabel = when {
                shizukuReady -> null
                a11yZombie -> if (isZhUi) "重开无障碍" else "Reconnect A11y"
                !a11yGranted -> str.grantA11yBtn
                else -> null
            },
            onActionClick = {
                E2AccessibilityService.openAccessibilitySettings(context)
            },
            secondActionLabel = if (!overlayGranted) str.grantOverlayBtn else if (!batteryExempt) (if (isZhUi) "防掉线白名单" else "Battery Whitelist") else null,
            onSecondActionClick = {
                if (!overlayGranted) E2FloatingOverlay.openOverlayPermissionSettings(context)
                else E2AccessibilityService.requestIgnoreBatteryOptimizations(context)
            },
            onToggle = { onUpdateSettings(s.copy(builtinUiAutomationEnabled = it)) }
        )

        if (s.builtinUiAutomationEnabled) {
            FreefallScreenEngineConsole(
                isZh = isZhUi,
                settings = s,
                shizukuState = state.shizukuState,
                a11yGranted = a11yGranted,
                onUpdateSettings = onUpdateSettings,
                onRequestShizukuPermission = onRequestShizukuPermission,
                onOpenShizukuApp = onOpenShizukuApp,
                onTestVirtualDisplay = onTestVirtualDisplay
            )
        }

        if (!batteryExempt) {
            Surface(
                color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f),
                shape = RoundedCornerShape(8.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { E2AccessibilityService.requestIgnoreBatteryOptimizations(context) }
            ) {
                Text(
                    text = if (isZhUi) "🛡 防无障碍掉线建议：点击将 E2 Core 加入系统「忽略电池优化 / 后台无限制」白名单，防止切后台时被省电策略杀掉服务"
                    else "🛡 Prevent Accessibility drops: tap to exempt E2 Core from battery optimizations",
                    fontSize = 11.5.sp,
                    lineHeight = 17.sp,
                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp)
                )
            }
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.surfaceVariant, thickness = 0.5.dp)
        BuiltinPluginRow(
            name = str.builtinAlarmName,
            desc = str.builtinAlarmDesc,
            badgeText = str.builtinBadge,
            enabled = s.builtinAlarmEnabled,
            onToggle = { onUpdateSettings(s.copy(builtinAlarmEnabled = it)) }
        )
        HorizontalDivider(color = MaterialTheme.colorScheme.surfaceVariant, thickness = 0.5.dp)
        BuiltinPluginRow(
            name = str.builtinOpenAppName,
            desc = str.builtinOpenAppDesc,
            badgeText = str.builtinBadge,
            enabled = s.builtinOpenAppEnabled,
            onToggle = { onUpdateSettings(s.copy(builtinOpenAppEnabled = it)) }
        )
        HorizontalDivider(color = MaterialTheme.colorScheme.surfaceVariant, thickness = 0.5.dp)
        BuiltinPluginRow(
            name = str.builtinCalendarName,
            desc = str.builtinCalendarDesc,
            badgeText = if (calendarGranted) str.permGrantedTag else str.builtinBadge,
            enabled = s.builtinCalendarEnabled,
            actionLabel = if (!calendarGranted) str.grantPermBtn else null,
            onActionClick = {
                multiPermLauncher.launch(
                    arrayOf(Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR)
                )
            },
            onToggle = { onUpdateSettings(s.copy(builtinCalendarEnabled = it)) }
        )
        HorizontalDivider(color = MaterialTheme.colorScheme.surfaceVariant, thickness = 0.5.dp)
        BuiltinPluginRow(
            name = str.builtinClipboardName,
            desc = str.builtinClipboardDesc,
            badgeText = str.builtinBadge,
            enabled = s.builtinClipboardShareEnabled,
            onToggle = { onUpdateSettings(s.copy(builtinClipboardShareEnabled = it)) }
        )
        HorizontalDivider(color = MaterialTheme.colorScheme.surfaceVariant, thickness = 0.5.dp)
        BuiltinPluginRow(
            name = str.builtinContactsName,
            desc = str.builtinContactsDesc,
            badgeText = if (contactsGranted) str.permGrantedTag else str.builtinBadge,
            enabled = s.builtinContactsEnabled,
            actionLabel = if (!contactsGranted) str.grantPermBtn else null,
            onActionClick = {
                multiPermLauncher.launch(arrayOf(Manifest.permission.READ_CONTACTS))
            },
            onToggle = { onUpdateSettings(s.copy(builtinContactsEnabled = it)) }
        )
        HorizontalDivider(color = MaterialTheme.colorScheme.surfaceVariant, thickness = 0.5.dp)
        BuiltinPluginRow(
            name = str.builtinDeviceName,
            desc = str.builtinDeviceDesc,
            badgeText = str.builtinBadge,
            enabled = s.builtinDeviceControlEnabled,
            onToggle = { onUpdateSettings(s.copy(builtinDeviceControlEnabled = it)) }
        )
        HorizontalDivider(color = MaterialTheme.colorScheme.surfaceVariant, thickness = 0.5.dp)
        BuiltinPluginRow(
            name = str.builtinNotifName,
            desc = str.builtinNotifDesc,
            badgeText = if (notifAccessGranted) str.permGrantedTag else str.builtinBadge,
            enabled = s.builtinNotificationsEnabled,
            actionLabel = if (!notifAccessGranted) str.grantPermBtn else null,
            onActionClick = {
                E2NotificationService.openAccessSettings(context)
                permRefreshTick++
            },
            onToggle = { onUpdateSettings(s.copy(builtinNotificationsEnabled = it)) }
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FreefallScreenEngineConsole(
    isZh: Boolean,
    settings: AppSettings,
    shizukuState: com.agent.lite.screen.ShizukuAccessState,
    a11yGranted: Boolean,
    onUpdateSettings: (AppSettings) -> Unit,
    onRequestShizukuPermission: () -> Unit,
    onOpenShizukuApp: () -> Unit,
    onTestVirtualDisplay: () -> Unit
) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
        shape = RoundedCornerShape(10.dp),
        modifier = Modifier
            .fillMaxWidth()
            .border(0.8.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f), RoundedCornerShape(10.dp))
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = if (isZh) "Freefall 三级屏幕驱动引擎" else "Freefall 3-Tier Screen Engine",
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface
                )
                val statusLabel = when (shizukuState) {
                    com.agent.lite.screen.ShizukuAccessState.ALLOWED ->
                        if (isZh) "✓ Shizuku 已授权" else "✓ Shizuku Authorized"
                    com.agent.lite.screen.ShizukuAccessState.PERMISSION_REQUIRED,
                    com.agent.lite.screen.ShizukuAccessState.PERMISSION_DENIED ->
                        if (isZh) "待点击授权 Shizuku" else "Shizuku Needs Auth"
                    com.agent.lite.screen.ShizukuAccessState.SERVER_STOPPED ->
                        if (isZh) "Shizuku 未启动" else "Shizuku Stopped"
                    com.agent.lite.screen.ShizukuAccessState.NOT_INSTALLED ->
                        if (a11yGranted) (if (isZh) "无障碍回退运行中" else "A11y Fallback Active")
                        else (if (isZh) "未安装 Shizuku" else "Shizuku Not Installed")
                    com.agent.lite.screen.ShizukuAccessState.PRE_V11 ->
                        if (isZh) "Shizuku 版本过旧" else "Shizuku Outdated"
                    com.agent.lite.screen.ShizukuAccessState.UNSUPPORTED_SDK ->
                        if (isZh) "仅支持无障碍 (API<30)" else "A11y Only (API<30)"
                }
                Text(
                    text = statusLabel,
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.Medium,
                    color = if (shizukuState == com.agent.lite.screen.ShizukuAccessState.ALLOWED) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    }
                )
            }

            if (shizukuState != com.agent.lite.screen.ShizukuAccessState.ALLOWED) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (shizukuState == com.agent.lite.screen.ShizukuAccessState.PERMISSION_REQUIRED ||
                        shizukuState == com.agent.lite.screen.ShizukuAccessState.PERMISSION_DENIED
                    ) {
                        Button(
                            onClick = onRequestShizukuPermission,
                            shape = RoundedCornerShape(8.dp)
                        ) {
                            Text(if (isZh) "一键授权 Shizuku" else "Authorize Shizuku", fontSize = 12.sp)
                        }
                    } else if (shizukuState == com.agent.lite.screen.ShizukuAccessState.SERVER_STOPPED) {
                        OutlinedButton(
                            onClick = onOpenShizukuApp,
                            shape = RoundedCornerShape(8.dp)
                        ) {
                            Text(if (isZh) "打开 Shizuku 启动服务" else "Open Shizuku App", fontSize = 12.sp)
                        }
                    }
                }
            }

            val driverModes = listOf(
                com.agent.lite.screen.ScreenDriverMode.AUTO to (if (isZh) "智能优选 (推荐)" else "Auto (Best)"),
                com.agent.lite.screen.ScreenDriverMode.SHIZUKU_MAIN to (if (isZh) "Shizuku 特权主屏" else "Shizuku Main"),
                com.agent.lite.screen.ScreenDriverMode.SHIZUKU_VIRTUAL to (if (isZh) "Shizuku 后台虚拟屏" else "VirtualDisplay"),
                com.agent.lite.screen.ScreenDriverMode.ACCESSIBILITY to (if (isZh) "原生无障碍" else "Accessibility"),
                com.agent.lite.screen.ScreenDriverMode.PORTAL to (if (isZh) "本地 Portal" else "Local Portal")
            )
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                for ((mode, label) in driverModes) {
                    FilterChip(
                        selected = settings.screenDriverMode == mode,
                        onClick = { onUpdateSettings(settings.copy(screenDriverMode = mode)) },
                        label = { Text(label, fontSize = 11.5.sp) }
                    )
                }
            }

            if (settings.screenDriverMode == com.agent.lite.screen.ScreenDriverMode.PORTAL) {
                var portDraft by remember(settings.portalPort) { mutableStateOf(settings.portalPort.toString()) }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedTextField(
                        value = portDraft,
                        onValueChange = { raw ->
                            portDraft = raw.filter { it.isDigit() }.take(5)
                            portDraft.toIntOrNull()?.takeIf { it in 1024..65535 }?.let { validPort ->
                                onUpdateSettings(settings.copy(portalPort = validPort))
                            }
                        },
                        label = { Text(if (isZh) "Portal 端口" else "Portal Port", fontSize = 11.sp) },
                        singleLine = true,
                        modifier = Modifier.width(120.dp)
                    )
                    OutlinedTextField(
                        value = settings.portalToken,
                        onValueChange = { onUpdateSettings(settings.copy(portalToken = it)) },
                        label = { Text(if (isZh) "Bearer Token (可选)" else "Bearer Token", fontSize = 11.sp) },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        modifier = Modifier.weight(1f)
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = if (isZh) "E2Bot 后台离屏虚拟屏幕" else "E2Bot Offscreen VirtualDisplay",
                        fontSize = 12.5.sp,
                        fontWeight = FontWeight.Medium
                    )
                    Text(
                        text = if (isZh) "Android 13+ 且 Shizuku 就绪时，E2Bot 在独立虚拟屏执行任务，不抢占当前主屏幕"
                        else "On Android 13+ with Shizuku, E2Bot operates apps on an offscreen display without hijacking your main screen",
                        fontSize = 11.sp,
                        lineHeight = 15.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Spacer(modifier = Modifier.width(8.dp))
                Switch(
                    checked = settings.e2BotUseVirtualDisplay,
                    enabled = Build.VERSION.SDK_INT >= 33,
                    onCheckedChange = { onUpdateSettings(settings.copy(e2BotUseVirtualDisplay = it)) }
                )
            }

            if (Build.VERSION.SDK_INT >= 33 && shizukuState == com.agent.lite.screen.ShizukuAccessState.ALLOWED) {
                OutlinedButton(
                    onClick = onTestVirtualDisplay,
                    shape = RoundedCornerShape(8.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = if (isZh) "🖥 一键自检后台离屏虚拟屏" else "🖥 Self-Test Offscreen VirtualDisplay",
                        fontSize = 12.sp
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = if (isZh) "主屏点击穿透水波纹与高亮批注" else "Click-Through Ink Ripple Overlay",
                        fontSize = 12.5.sp,
                        fontWeight = FontWeight.Medium
                    )
                    Text(
                        text = if (isZh) "主屏操作时实时绘制点击水波纹、目标高亮框与滑动轨迹（零触摸遮挡，空闲自动卸载）"
                        else "Draws live tap ripples, target boxes, and swipe vectors without blocking touches",
                        fontSize = 11.sp,
                        lineHeight = 15.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Spacer(modifier = Modifier.width(8.dp))
                Switch(
                    checked = settings.showScreenInkOverlay,
                    onCheckedChange = { onUpdateSettings(settings.copy(showScreenInkOverlay = it)) }
                )
            }
        }
    }
}

@Composable
private fun PluginListItemCard(
    str: UiStrings,
    plugin: PluginConfig,
    onToggle: (Boolean) -> Unit,
    onTest: () -> Unit,
    onDelete: () -> Unit
) {
    Surface(
        color = MaterialTheme.colorScheme.background,
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier
            .fillMaxWidth()
            .border(1.dp, MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(12.dp))
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = plugin.name,
                            fontWeight = FontWeight.SemiBold,
                            fontSize = 15.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Surface(
                            color = MaterialTheme.colorScheme.primaryContainer,
                            shape = RoundedCornerShape(6.dp)
                        ) {
                            Text(
                                text = str.pluginBadge(plugin.sourceType),
                                fontSize = 10.sp,
                                color = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                            )
                        }
                    }

                    val subInfo = when (plugin.sourceType) {
                        PluginSourceType.REMOTE_MCP -> plugin.url
                        PluginSourceType.LOCAL_FILE -> plugin.description.ifBlank { plugin.originFileName }
                    }
                    if (subInfo.isNotBlank()) {
                        Spacer(modifier = Modifier.height(2.dp))
                        Text(
                            text = subInfo,
                            fontSize = 12.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
                Spacer(modifier = Modifier.width(8.dp))
                Switch(checked = plugin.enabled, onCheckedChange = onToggle)
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically
            ) {
                TextButton(onClick = onTest) {
                    Text(
                        text = if (plugin.sourceType == PluginSourceType.REMOTE_MCP) str.testConnBtn else str.checkStatusBtn,
                        fontSize = 12.sp
                    )
                }
                IconButton(
                    onClick = onDelete,
                    modifier = Modifier.size(32.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.Delete,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(17.dp)
                    )
                }
            }
        }
    }
}

@Composable
private fun BuiltinPluginRow(
    name: String,
    desc: String,
    badgeText: String,
    enabled: Boolean,
    actionLabel: String? = null,
    onActionClick: (() -> Unit)? = null,
    secondActionLabel: String? = null,
    onSecondActionClick: (() -> Unit)? = null,
    onToggle: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(name, fontWeight = FontWeight.Medium, fontSize = 14.sp)
                Spacer(modifier = Modifier.width(6.dp))
                Surface(
                    color = MaterialTheme.colorScheme.surfaceVariant,
                    shape = RoundedCornerShape(6.dp)
                ) {
                    Text(
                        text = badgeText,
                        fontSize = 10.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                    )
                }
            }
            Text(desc, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if ((!actionLabel.isNullOrBlank() && onActionClick != null) ||
                (!secondActionLabel.isNullOrBlank() && onSecondActionClick != null)
            ) {
                Spacer(modifier = Modifier.height(4.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (!actionLabel.isNullOrBlank() && onActionClick != null) {
                        Surface(
                            color = MaterialTheme.colorScheme.primaryContainer,
                            shape = RoundedCornerShape(6.dp),
                            modifier = Modifier
                                .clip(RoundedCornerShape(6.dp))
                                .clickable { onActionClick() }
                        ) {
                            Text(
                                text = actionLabel,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                            )
                        }
                    }
                    if (!secondActionLabel.isNullOrBlank() && onSecondActionClick != null) {
                        Surface(
                            color = MaterialTheme.colorScheme.primaryContainer,
                            shape = RoundedCornerShape(6.dp),
                            modifier = Modifier
                                .clip(RoundedCornerShape(6.dp))
                                .clickable { onSecondActionClick() }
                        ) {
                            Text(
                                text = secondActionLabel,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                            )
                        }
                    }
                }
            }
        }
        Spacer(modifier = Modifier.width(8.dp))
        Switch(checked = enabled, onCheckedChange = onToggle)
    }
}

@Composable
private fun AddPluginModal(
    str: UiStrings,
    onDismiss: () -> Unit,
    onPickLocalFile: () -> Unit,
    onDownloadSampleTemplate: () -> Unit,
    onAddRemoteServer: (String, String) -> Unit
) {
    var addMode by remember { mutableIntStateOf(0) }
    var remoteName by remember { mutableStateOf("") }
    var remoteUrl by remember { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(str.addPluginTitle, fontWeight = FontWeight.SemiBold, fontSize = 18.sp) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    ModeChoiceChip(
                        title = str.modeLocalFile,
                        selected = addMode == 0,
                        onClick = { addMode = 0 },
                        modifier = Modifier.weight(1f)
                    )
                    ModeChoiceChip(
                        title = str.modeRemoteServer,
                        selected = addMode == 1,
                        onClick = { addMode = 1 },
                        modifier = Modifier.weight(1f)
                    )
                }

                if (addMode == 0) {
                    Text(
                        text = str.localFileModalDesc,
                        fontSize = 13.sp,
                        lineHeight = 19.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Button(
                        onClick = onPickLocalFile,
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(str.pickFileBtn)
                    }
                    TextButton(
                        onClick = onDownloadSampleTemplate,
                        modifier = Modifier.align(Alignment.CenterHorizontally)
                    ) {
                        Text(str.downloadSampleBtn, fontSize = 12.sp)
                    }
                } else {
                    Text(
                        text = str.remoteServerModalDesc,
                        fontSize = 13.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    OutlinedTextField(
                        value = remoteName,
                        onValueChange = { remoteName = it },
                        label = { Text(str.pluginNameInputLabel) },
                        placeholder = { Text(str.pluginNamePlaceholder) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = remoteUrl,
                        onValueChange = { remoteUrl = it },
                        label = { Text(str.remoteUrlInputLabel) },
                        placeholder = { Text("http://192.168.1.10:8000/sse") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }
        },
        confirmButton = {
            if (addMode == 1) {
                Button(
                    onClick = { onAddRemoteServer(remoteName, remoteUrl) },
                    enabled = remoteUrl.isNotBlank()
                ) {
                    Text(str.addBtn)
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(str.cancel) }
        }
    )
}

@Composable
private fun ModeChoiceChip(
    title: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(
        color = if (selected) MaterialTheme.colorScheme.primaryContainer
        else MaterialTheme.colorScheme.surfaceVariant,
        shape = RoundedCornerShape(10.dp),
        modifier = modifier
            .clip(RoundedCornerShape(10.dp))
            .clickable { onClick() }
    ) {
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier.padding(vertical = 10.dp, horizontal = 8.dp)
        ) {
            Text(
                text = title,
                fontSize = 13.sp,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                color = if (selected) MaterialTheme.colorScheme.primary
                else MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

// --- Tab 2: Agent Rules & Execution Policy ---

@Composable
private fun AgentRulesSection(
    str: UiStrings,
    settings: AppSettings,
    scheduledTasks: List<ScheduledTask>,
    onUpdate: (AppSettings) -> Unit,
    onAddTask: (String, String, Int, Int, Boolean) -> Unit,
    onToggleTask: (Long, Boolean) -> Unit,
    onRunTaskNow: (Long) -> Unit,
    onDeleteTask: (Long) -> Unit
) {
    val context = LocalContext.current
    var showAddTaskDialog by remember { mutableStateOf(false) }

    val notifPermLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) {}

    fun ensurePostNotifPermission() {
        if (Build.VERSION.SDK_INT >= 33) {
            val granted = ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED
            if (!granted) {
                notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    if (showAddTaskDialog) {
        var title by remember { mutableStateOf("") }
        var prompt by remember { mutableStateOf("") }
        var hourStr by remember { mutableStateOf("08") }
        var minStr by remember { mutableStateOf("30") }
        var repeatDaily by remember { mutableStateOf(true) }

        AlertDialog(
            onDismissRequest = { showAddTaskDialog = false },
            title = { Text(str.addScheduledTaskBtn, fontWeight = FontWeight.SemiBold, fontSize = 17.sp) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedTextField(
                        value = title,
                        onValueChange = { title = it },
                        label = { Text(str.schedTitleLabel) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = prompt,
                        onValueChange = { prompt = it },
                        label = { Text(str.schedPromptLabel) },
                        minLines = 2,
                        maxLines = 4,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = hourStr,
                            onValueChange = { hourStr = it.filter { c -> c.isDigit() }.take(2) },
                            label = { Text(str.schedHourLabel) },
                            singleLine = true,
                            modifier = Modifier.weight(1f)
                        )
                        OutlinedTextField(
                            value = minStr,
                            onValueChange = { minStr = it.filter { c -> c.isDigit() }.take(2) },
                            label = { Text(str.schedMinLabel) },
                            singleLine = true,
                            modifier = Modifier.weight(1f)
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(str.schedRepeatDailyLabel, fontSize = 14.sp)
                        Switch(checked = repeatDaily, onCheckedChange = { repeatDaily = it })
                    }
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        val h = (hourStr.toIntOrNull() ?: 8).coerceIn(0, 23)
                        val m = (minStr.toIntOrNull() ?: 0).coerceIn(0, 59)
                        ensurePostNotifPermission()
                        onAddTask(title, prompt, h, m, repeatDaily)
                        showAddTaskDialog = false
                    },
                    enabled = prompt.isNotBlank()
                ) {
                    Text(str.addBtn)
                }
            },
            dismissButton = {
                TextButton(onClick = { showAddTaskDialog = false }) { Text(str.cancel) }
            }
        )
    }

    SettingsCard(title = str.policyCardTitle) {
        for (policy in ToolPolicy.entries) {
            val isSelected = settings.toolPolicy == policy
            Surface(
                color = if (isSelected) MaterialTheme.colorScheme.primaryContainer
                else MaterialTheme.colorScheme.background,
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .border(
                        width = 1.dp,
                        color = if (isSelected) MaterialTheme.colorScheme.primary
                        else MaterialTheme.colorScheme.surfaceVariant,
                        shape = RoundedCornerShape(10.dp)
                    )
                    .clickable { onUpdate(settings.copy(toolPolicy = policy)) }
            ) {
                Row(
                    modifier = Modifier.padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = str.policyLabel(policy),
                            fontWeight = FontWeight.SemiBold,
                            fontSize = 14.sp,
                            color = if (isSelected) MaterialTheme.colorScheme.primary
                            else MaterialTheme.colorScheme.onSurface
                        )
                        Spacer(modifier = Modifier.height(2.dp))
                        Text(
                            text = str.policyDesc(policy),
                            fontSize = 12.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    if (isSelected) {
                        Icon(
                            imageVector = Icons.Default.Check,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary
                        )
                    }
                }
            }
        }

        HorizontalDivider(color = MaterialTheme.colorScheme.surfaceVariant, thickness = 0.5.dp)

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = str.autoReturnChatTitle,
                    fontWeight = FontWeight.Medium,
                    fontSize = 14.sp,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = str.autoReturnChatDesc,
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Spacer(modifier = Modifier.width(8.dp))
            Switch(
                checked = settings.autoReturnToChatAfterUi,
                onCheckedChange = { onUpdate(settings.copy(autoReturnToChatAfterUi = it)) }
            )
        }
    }

    // GPT-6.3 ASTRA [EXPERIENCE] BEGIN
    // Purpose: SettingsScreen adapter
    ExperienceSettings(settings.language == AppLang.ZH)

    SettingsCard(title = str.globalRulesTitle) {
    // GPT-6.3 ASTRA [EXPERIENCE] END
        Text(
            text = str.globalRulesHint,
            fontSize = 12.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        OutlinedTextField(
            value = settings.customSystemPrompt,
            onValueChange = { onUpdate(settings.copy(customSystemPrompt = it)) },
            label = { Text(str.globalRulesInputLabel) },
            placeholder = { Text(str.globalRulesPlaceholder) },
            minLines = 4,
            maxLines = 8,
            modifier = Modifier.fillMaxWidth()
        )
    }

    SettingsCard(
        title = str.scheduledTasksTitle,
        headerAction = {
            Box(
                modifier = Modifier
                    .size(30.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.primary)
                    .clickable { showAddTaskDialog = true },
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Default.Add,
                    contentDescription = str.addScheduledTaskBtn,
                    tint = MaterialTheme.colorScheme.onPrimary,
                    modifier = Modifier.size(18.dp)
                )
            }
        }
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(str.enableScheduledToolTitle, fontWeight = FontWeight.Medium, fontSize = 14.sp)
                Text(
                    str.enableScheduledToolDesc,
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Spacer(modifier = Modifier.width(8.dp))
            Switch(
                checked = settings.builtinScheduledTasksEnabled,
                onCheckedChange = {
                    if (it) ensurePostNotifPermission()
                    onUpdate(settings.copy(builtinScheduledTasksEnabled = it))
                }
            )
        }

        HorizontalDivider(color = MaterialTheme.colorScheme.surfaceVariant, thickness = 0.5.dp)

        if (scheduledTasks.isEmpty()) {
            Text(
                text = str.noScheduledTasksHint,
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        } else {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                for (task in scheduledTasks) {
                    Surface(
                        color = MaterialTheme.colorScheme.background,
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .border(1.dp, MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(10.dp))
                    ) {
                        Column(modifier = Modifier.padding(10.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Text(
                                            text = task.title,
                                            fontWeight = FontWeight.SemiBold,
                                            fontSize = 14.sp,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.weight(1f, fill = false)
                                        )
                                        Spacer(modifier = Modifier.width(6.dp))
                                        Surface(
                                            color = MaterialTheme.colorScheme.primaryContainer,
                                            shape = RoundedCornerShape(5.dp)
                                        ) {
                                            Text(
                                                text = str.schedTimeBadge(task.hour, task.minute, task.repeatDaily),
                                                fontSize = 10.sp,
                                                color = MaterialTheme.colorScheme.primary,
                                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                            )
                                        }
                                    }
                                    Spacer(modifier = Modifier.height(2.dp))
                                    Text(
                                        text = task.prompt,
                                        fontSize = 12.sp,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                    if (task.lastResult.isNotBlank()) {
                                        Spacer(modifier = Modifier.height(3.dp))
                                        Text(
                                            text = "↳ ${task.lastResult.replace('\n', ' ')}",
                                            fontSize = 11.sp,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            color = MaterialTheme.colorScheme.primary
                                        )
                                    }
                                }
                                Spacer(modifier = Modifier.width(8.dp))
                                Switch(
                                    checked = task.enabled,
                                    onCheckedChange = {
                                        if (it) ensurePostNotifPermission()
                                        onToggleTask(task.id, it)
                                    }
                                )
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.End,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                TextButton(
                                    onClick = {
                                        ensurePostNotifPermission()
                                        onRunTaskNow(task.id)
                                    }
                                ) {
                                    Text(str.runNowBtn, fontSize = 12.sp)
                                }
                                IconButton(
                                    onClick = { onDeleteTask(task.id) },
                                    modifier = Modifier.size(30.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.Delete,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.size(16.dp)
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

// --- Tab 3: Context Compression & Memory ---

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ContextMemorySection(
    str: UiStrings,
    settings: AppSettings,
    ltSnapshot: LongTermMemorySnapshot,
    memories: List<MemoryFragmentRecord>,
    onUpdate: (AppSettings) -> Unit,
    onRefreshSummary: () -> Unit,
    onAddMemory: (String) -> Unit,
    onEditMemory: (String, String) -> Unit,
    onDeleteMemory: (String) -> Unit,
    onLoadHistory: (String, (List<FragmentVersionInfo>) -> Unit) -> Unit,
    onRestoreVersion: (String, Int) -> Unit,
    onClearAllMemories: () -> Unit
) {
    var manualMemoryInput by remember { mutableStateOf("") }
    var editingMemory by remember { mutableStateOf<MemoryFragmentRecord?>(null) }
    var editingHistory by remember { mutableStateOf<List<FragmentVersionInfo>>(emptyList()) }
    var showClearMemConfirm by remember { mutableStateOf(false) }

    LaunchedEffect(editingMemory?.id) {
        val target = editingMemory
        if (target != null) {
            onLoadHistory(target.id) { versions -> editingHistory = versions }
        } else {
            editingHistory = emptyList()
        }
    }

    editingMemory?.let { target ->
        var draft by remember(target.id) { mutableStateOf(target.text) }
        AlertDialog(
            onDismissRequest = { editingMemory = null },
            title = { Text(str.editMemoryDialogTitle, fontWeight = FontWeight.SemiBold, fontSize = 17.sp) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedTextField(
                        value = draft,
                        onValueChange = { draft = it },
                        minLines = 2,
                        maxLines = 5,
                        modifier = Modifier.fillMaxWidth()
                    )
                    if (editingHistory.size > 1) {
                        Text(
                            text = str.historyVersionsTitle,
                            fontWeight = FontWeight.SemiBold,
                            fontSize = 12.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        for (verInfo in editingHistory.filter { it.version != target.version }.take(4)) {
                            Surface(
                                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f),
                                shape = RoundedCornerShape(8.dp),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = "v${verInfo.version}: ${verInfo.text}",
                                        fontSize = 12.sp,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f)
                                    )
                                    TextButton(
                                        onClick = {
                                            onRestoreVersion(target.id, verInfo.version)
                                            editingMemory = null
                                        }
                                    ) {
                                        Text(str.restoreVersionBtn(verInfo.version), fontSize = 11.sp)
                                    }
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        onEditMemory(target.id, draft)
                        editingMemory = null
                    },
                    enabled = draft.isNotBlank()
                ) {
                    Text(str.save)
                }
            },
            dismissButton = {
                TextButton(onClick = { editingMemory = null }) { Text(str.cancel) }
            }
        )
    }

    if (showClearMemConfirm) {
        AlertDialog(
            onDismissRequest = { showClearMemConfirm = false },
            title = { Text(str.clearMemoriesConfirmTitle, fontWeight = FontWeight.SemiBold) },
            text = { Text(str.clearMemoriesConfirmBody) },
            confirmButton = {
                TextButton(
                    onClick = {
                        showClearMemConfirm = false
                        onClearAllMemories()
                    }
                ) {
                    Text(str.clearConfirmAction, color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { showClearMemConfirm = false }) { Text(str.cancel) }
            }
        )
    }

    // 1. Cross-Conversation Long-Term Memory Card (Managed by MemoryManager + LRU-NLP)
    SettingsCard(title = str.crossMemoryCardTitle) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(str.enableCrossMemoryTitle, fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
                Text(
                    str.enableCrossMemoryDesc,
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Spacer(modifier = Modifier.width(8.dp))
            Switch(
                checked = settings.crossMemoryEnabled,
                onCheckedChange = { onUpdate(settings.copy(crossMemoryEnabled = it)) }
            )
        }

        HorizontalDivider(color = MaterialTheme.colorScheme.surfaceVariant, thickness = 0.5.dp)

        // --- Sub-panel A: Global Long-Term Summary Compressed by LRU-NLP ---
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = str.ltSummarySectionTitle,
                fontWeight = FontWeight.SemiBold,
                fontSize = 14.sp,
                color = MaterialTheme.colorScheme.onSurface
            )
            if (memories.isNotEmpty()) {
                TextButton(onClick = onRefreshSummary) {
                    Text(str.refreshSummaryBtn, fontSize = 12.sp)
                }
            }
        }

        Text(str.ltSummaryBudgetLabel, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        val ltBudgetOptions = listOf(128, 256, 512, 1024, 2048, 4096)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for (b in ltBudgetOptions) {
                FilterChip(
                    selected = settings.longTermSummaryBudget == b,
                    onClick = { onUpdate(settings.copy(longTermSummaryBudget = b)) },
                    label = { Text(str.tokensUnit(b), fontSize = 11.sp) }
                )
            }
        }

        if (ltSnapshot.compressedSummary.isNotBlank()) {
            Text(
                text = str.ltSummaryStats(
                    rawTok = ltSnapshot.rawTotalTokens,
                    sumTok = ltSnapshot.summaryTokens,
                    inSum = ltSnapshot.retainedFragmentIds.size,
                    standby = ltSnapshot.standbyFragmentIds.size
                ),
                fontSize = 11.sp,
                color = MaterialTheme.colorScheme.primary
            )
            Surface(
                color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f),
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .border(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.35f), RoundedCornerShape(10.dp))
            ) {
                Text(
                    text = ltSnapshot.compressedSummary,
                    fontSize = 13.sp,
                    lineHeight = 19.sp,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.padding(12.dp)
                )
            }
        } else {
            Surface(
                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    text = str.emptyLtSummaryHint,
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(10.dp)
                )
            }
        }

        HorizontalDivider(color = MaterialTheme.colorScheme.surfaceVariant, thickness = 0.5.dp)

        // --- Sub-panel B: Fine-Grained Semantic Memory Fragments ---
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            OutlinedTextField(
                value = manualMemoryInput,
                onValueChange = { manualMemoryInput = it },
                label = { Text(str.addMemoryInputLabel) },
                placeholder = { Text(str.addMemoryPlaceholder) },
                maxLines = 2,
                modifier = Modifier.weight(1f)
            )
            Button(
                onClick = {
                    if (manualMemoryInput.isNotBlank()) {
                        onAddMemory(manualMemoryInput)
                        manualMemoryInput = ""
                    }
                },
                enabled = manualMemoryInput.isNotBlank(),
                shape = RoundedCornerShape(10.dp)
            ) {
                Text(str.addMemoryBtn)
            }
        }

        Text(
            text = str.savedMemoriesCount(memories.size),
            fontWeight = FontWeight.SemiBold,
            fontSize = 13.sp,
            color = MaterialTheme.colorScheme.onSurface
        )

        if (memories.isEmpty()) {
            Surface(
                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    text = str.emptyMemoriesHint,
                    fontSize = 12.sp,
                    lineHeight = 18.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(12.dp)
                )
            }
        } else {
            val rewriteRules = setOf("exact/v1", "feature-list/v1", "project-intro/v1")
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                for (mem in memories) {
                    val rule = ltSnapshot.fragmentRuleMap[mem.id].orEmpty()
                    val inSummary = mem.id in ltSnapshot.retainedFragmentIds
                    val mappingBadgeText = when {
                        rule in rewriteRules -> str.badgeMergedInSummary
                        inSummary -> str.badgeInSummary
                        else -> str.badgeStandbyFragment
                    }

                    Surface(
                        color = MaterialTheme.colorScheme.background,
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .border(1.dp, MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(10.dp))
                            .clickable { editingMemory = mem }
                    ) {
                        Row(
                            modifier = Modifier.padding(start = 12.dp, end = 4.dp, top = 8.dp, bottom = 8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = mem.text,
                                    fontSize = 13.sp,
                                    lineHeight = 19.sp,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                                Spacer(modifier = Modifier.height(4.dp))
                                FlowRow(
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    verticalArrangement = Arrangement.spacedBy(4.dp)
                                ) {
                                    Text(
                                        text = str.memMetaSummary(mem.version, mem.tokenCount, mem.accessCount),
                                        fontSize = 11.sp,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                    Surface(
                                        color = if (inSummary) MaterialTheme.colorScheme.primaryContainer
                                        else MaterialTheme.colorScheme.surfaceVariant,
                                        shape = RoundedCornerShape(4.dp)
                                    ) {
                                        Text(
                                            text = mappingBadgeText,
                                            fontSize = 10.sp,
                                            color = if (inSummary) MaterialTheme.colorScheme.primary
                                            else MaterialTheme.colorScheme.onSurfaceVariant,
                                            modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp)
                                        )
                                    }
                                    if (mem.isActiveConstraint || mem.protectionLevel > 0) {
                                        Surface(
                                            color = MaterialTheme.colorScheme.primaryContainer,
                                            shape = RoundedCornerShape(4.dp)
                                        ) {
                                            Text(
                                                text = str.protectedBadge,
                                                fontSize = 10.sp,
                                                color = MaterialTheme.colorScheme.primary,
                                                modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp)
                                            )
                                        }
                                    }
                                }
                            }
                            IconButton(
                                onClick = { onDeleteMemory(mem.id) },
                                modifier = Modifier.size(32.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Delete,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(16.dp)
                                )
                            }
                        }
                    }
                }
            }

            OutlinedButton(
                onClick = { showClearMemConfirm = true },
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(str.clearAllMemoriesBtn, color = MaterialTheme.colorScheme.error, fontSize = 13.sp)
            }
        }
    }

    // 2. Context Compression & Token Budget Card
    SettingsCard(title = str.memoryCardTitle) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(str.enableCompressTitle, fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
                Text(
                    str.enableCompressDesc,
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Spacer(modifier = Modifier.width(8.dp))
            Switch(
                checked = settings.compressEnabled,
                onCheckedChange = { onUpdate(settings.copy(compressEnabled = it)) }
            )
        }

        // Codex: separate provider capacity from the local working budget.
        val chinese = settings.language == AppLang.ZH
        Text(if (chinese) "模型上下文窗口（按服务商实际容量选择）" else "Model context window (check provider capacity)")
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for (window in listOf(0, 8192, 16384, 32768, 65536, 131072, 262144, 524288, 1048576)) {
                FilterChip(
                    selected = settings.modelWindowTokens == window,
                    onClick = {
                        val safeMax = if (window > 0 && settings.maxTokens >= window) window / 2 else settings.maxTokens
                        onUpdate(settings.copy(modelWindowTokens = window, maxTokens = safeMax))
                    },
                    label = {
                        val unset = if (chinese) "未指定" else "Unset"
                        Text(if (window == 0) unset else "${window / 1024}K")
                    }
                )
            }
        }
        if (settings.modelWindowTokens > 0) {
            val available = settings.availableInputTokens().coerceAtLeast(0)
            Text(
                if (chinese) "预留输出后，可用输入约 $available tokens。切换模型时请核对容量。"
                else "Estimated input after output reserve: $available tokens. Check when changing models."
            )
        }
        if (settings.compressEnabled) {
            HorizontalDivider(color = MaterialTheme.colorScheme.surfaceVariant, thickness = 0.5.dp)

            Text(str.tokenBudgetLabel, fontSize = 14.sp, fontWeight = FontWeight.Medium)
            val budgetOptions = listOf(2048, 4096, 6000, 12000, 32000, 65536, 131072, 262144, 524288, 1048576)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (b in budgetOptions) {
                    FilterChip(
                        selected = settings.contextTokenBudget == b,
                        onClick = { onUpdate(settings.copy(contextTokenBudget = b)) },
                        label = { Text(str.tokensUnit(b), fontSize = 12.sp) }
                    )
                }
            }
        }
    }
}

// --- Tab 4: Language, Appearance & Local Data Management ---

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun GeneralAndDataSection(
    str: UiStrings,
    settings: AppSettings,
    sessionCount: Int,
    onUpdate: (AppSettings) -> Unit,
    onExportChats: () -> Unit,
    onRequestClearAll: () -> Unit
) {
    SettingsCard(title = str.languageCardTitle) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            for (lang in AppLang.entries) {
                ModeChoiceChip(
                    title = lang.label,
                    selected = settings.language == lang,
                    onClick = { onUpdate(settings.copy(language = lang)) },
                    modifier = Modifier.weight(1f)
                )
            }
        }
    }

    SettingsCard(title = str.appearanceCardTitle) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            for (mode in ThemeMode.entries) {
                ModeChoiceChip(
                    title = str.themeLabel(mode),
                    selected = settings.themeMode == mode,
                    onClick = { onUpdate(settings.copy(themeMode = mode)) },
                    modifier = Modifier.weight(1f)
                )
            }
        }

        HorizontalDivider(color = MaterialTheme.colorScheme.surfaceVariant, thickness = 0.5.dp)

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(str.voiceAutoSpeakTitle, fontWeight = FontWeight.Medium, fontSize = 14.sp)
                Text(
                    str.voiceAutoSpeakDesc,
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Spacer(modifier = Modifier.width(8.dp))
            Switch(
                checked = settings.autoSpeakReply,
                onCheckedChange = { onUpdate(settings.copy(autoSpeakReply = it)) }
            )
        }
    }

    SettingsCard(title = str.localDataTitle) {
        Text(
            text = str.localDataDesc(sessionCount),
            fontSize = 12.sp,
            lineHeight = 18.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        OutlinedButton(
            onClick = onExportChats,
            shape = RoundedCornerShape(10.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(str.exportJsonBtn)
        }

        OutlinedButton(
            onClick = onRequestClearAll,
            shape = RoundedCornerShape(10.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(str.clearAllBtn, color = MaterialTheme.colorScheme.error)
        }
    }

    val context = LocalContext.current
    SettingsCard(title = str.aboutTitle) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Surface(
                color = MaterialTheme.colorScheme.background,
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier
                    .size(44.dp)
                    .border(1.dp, MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(12.dp))
                    .combinedClickable(
                        onClick = {},
                        onLongClick = {
                            val sig = String(E2_NS_SEED, Charsets.UTF_8)
                            Toast.makeText(context, sig, Toast.LENGTH_SHORT).show()
                        }
                    )
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        painter = painterResource(id = R.drawable.ic_e2_logo),
                        contentDescription = "E2 Core",
                        tint = MaterialTheme.colorScheme.onBackground,
                        modifier = Modifier.size(28.dp)
                    )
                }
            }
            Text(
                text = str.aboutBody,
                fontSize = 12.sp,
                lineHeight = 18.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f)
            )
        }
    }
}

@Composable
private fun SettingsCard(
    title: String,
    headerAction: (@Composable () -> Unit)? = null,
    content: @Composable () -> Unit
) {
    Surface(
        color = MaterialTheme.colorScheme.surface,
        shape = RoundedCornerShape(14.dp),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = title,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f)
                )
                headerAction?.invoke()
            }
            content()
        }
    }
}
