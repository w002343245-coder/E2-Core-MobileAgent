package com.agent.lite

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import kotlinx.coroutines.launch

@Composable
fun ChatScreen(viewModel: ChatViewModel) {
    val state by viewModel.uiState.collectAsState()
    val str = remember(state.settings.language) { UiStrings(state.settings.language) }
    val context = LocalContext.current

    var showSettingsWindow by rememberSaveable { mutableStateOf(false) }
    var settingsInitialTab by rememberSaveable { mutableIntStateOf(0) }

    if (showSettingsWindow) {
        SettingsScreen(
            state = state,
            viewModel = viewModel,
            initialTab = settingsInitialTab,
            onClose = { showSettingsWindow = false }
        )
        return
    }

    if (state.showBotCenter) {
        E2BotScreen(
            str = str,
            state = state,
            viewModel = viewModel,
            onOpenSettings = { tab ->
                settingsInitialTab = tab
                showSettingsWindow = true
            }
        )
        return
    }

    val drawerState = rememberDrawerState(initialValue = DrawerValue.Closed)
    val scope = rememberCoroutineScope()
    val keyboardController = LocalSoftwareKeyboardController.current
    val speakingTag by viewModel.ttsController.speakingTag.collectAsState()

    val asrController = remember { E2AsrController(context) }
    val isListening by asrController.isListening.collectAsState()
    DisposableEffect(Unit) {
        onDispose { asrController.stopListening() }
    }

    var inputText by rememberSaveable { mutableStateOf("") }
    var voicePrefixText by rememberSaveable { mutableStateOf("") }
    var lastAsrAppliedText by rememberSaveable { mutableStateOf("") }
    var showSummaryDialog by remember { mutableStateOf(false) }
    var renamingSession by remember { mutableStateOf<ChatSession?>(null) }

    LaunchedEffect(state.externalDraftText) {
        val ext = state.externalDraftText
        if (!ext.isNullOrBlank()) {
            inputText = ext
            viewModel.consumeExternalDraft()
        }
    }

    val pickImagesLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickMultipleVisualMedia(4)
    ) { uris ->
        if (uris.isNotEmpty()) viewModel.attachFilesFromUris(uris)
    }

    val takePhotoLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.TakePicturePreview()
    ) { bmp ->
        if (bmp != null) viewModel.attachCapturedBitmap(bmp)
    }

    val cameraPermLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) takePhotoLauncher.launch(null)
    }

    val pickDocLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) viewModel.attachFilesFromUris(listOf(uri))
    }

    fun triggerVoiceRecognition() {
        voicePrefixText = inputText.trim()
        lastAsrAppliedText = inputText
        asrController.startListening(
            lang = state.settings.language,
            onResultText = { recognized, _ ->
                // Only update if user has not manually edited away from the active ASR draft
                if (inputText == lastAsrAppliedText || inputText.trim() == voicePrefixText) {
                    val combined = if (voicePrefixText.isEmpty()) recognized else "$voicePrefixText $recognized"
                    inputText = combined
                    lastAsrAppliedText = combined
                }
            },
            onErrorMsg = { msg ->
                Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
            }
        )
    }

    val audioPermLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) triggerVoiceRecognition()
    }

    val activeBotCount = remember(state.botTasks) {
        state.botTasks.count { !it.status.isTerminal }
    }
    val hasWaitingBot = remember(state.botTasks) {
        state.botTasks.any { it.status == E2BotTaskStatus.WAITING_USER || it.status == E2BotTaskStatus.INTERRUPTED }
    }

    val listState = rememberLazyListState()
    val currentSessionTitle = remember(state.sessions, state.currentSessionId, str.newChatTitle) {
        val raw = state.sessions.firstOrNull { it.id == state.currentSessionId }?.title.orEmpty()
        if (raw.isBlank() || raw == "新对话" || raw == "New Chat") str.newChatTitle else raw
    }

    val needsApiKey = remember(state.settings) {
        val url = state.settings.baseUrl.trim().lowercase()
        val localUrl = url.startsWith("http://127.0.0.1") ||
            url.startsWith("http://localhost") ||
            url.startsWith("http://192.168.") ||
            url.startsWith("http://10.")
        !ModelsV2.hasPrimary() && ((state.settings.apiKey.isBlank() && !localUrl) || state.settings.modelName.isBlank())
    }

    LaunchedEffect(state.messages.size, state.streamingContent, state.statusText) {
        val totalCount = state.messages.size +
            (if (state.streamingContent.isNotEmpty()) 1 else 0) +
            (if (state.statusText.isNotEmpty()) 1 else 0)
        if (totalCount > 0) {
            listState.animateScrollToItem(totalCount - 1)
        }
    }

    if (showSummaryDialog && state.currentSummary.isNotBlank()) {
        AlertDialog(
            onDismissRequest = { showSummaryDialog = false },
            title = { Text(str.summaryDialogTitle, fontSize = 17.sp, fontWeight = FontWeight.SemiBold) },
            text = {
                Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                    Text(
                        text = state.currentSummary,
                        fontSize = 14.sp,
                        lineHeight = 20.sp,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = { showSummaryDialog = false }) { Text(str.close) }
            }
        )
    }

    renamingSession?.let { target ->
        var newName by remember(target.id) { mutableStateOf(target.title) }
        AlertDialog(
            onDismissRequest = { renamingSession = null },
            title = { Text(str.renameDialogTitle, fontSize = 17.sp, fontWeight = FontWeight.SemiBold) },
            text = {
                OutlinedTextField(
                    value = newName,
                    onValueChange = { newName = it },
                    singleLine = true,
                    label = { Text(str.sessionTitleLabel) },
                    modifier = Modifier.fillMaxWidth()
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        viewModel.renameSession(target.id, newName)
                        renamingSession = null
                    },
                    enabled = newName.isNotBlank()
                ) {
                    Text(str.save)
                }
            },
            dismissButton = {
                TextButton(onClick = { renamingSession = null }) { Text(str.cancel) }
            }
        )
    }

    ModalNavigationDrawer(
        drawerState = drawerState,
        drawerContent = {
            ModalDrawerSheet(
                modifier = Modifier
                    .width(296.dp)
                    .fillMaxHeight()
                    .systemBarsPadding()
            ) {
                HistorySessionsDrawer(
                    str = str,
                    sessions = state.sessions,
                    currentSessionId = state.currentSessionId,
                    onSelectSession = { id ->
                        viewModel.selectSession(id)
                        scope.launch { drawerState.close() }
                    },
                    onNewSession = {
                        viewModel.createNewSession()
                        scope.launch { drawerState.close() }
                    },
                    onLongPressRename = { session -> renamingSession = session },
                    onDeleteSession = { viewModel.deleteSession(it) }
                )
            }
        }
    ) {
        var showSessionFilesDialog by remember { mutableStateOf(false) }
        val sessionFileInfo by androidx.compose.runtime.produceState(0 to false, state.currentSessionId, state.messages.size, state.isGenerating) {
            value = if (state.currentSessionId <= 0L) (0 to false) else kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                val sid = -state.currentSessionId
                val count = runCatching {
                    com.e2core.workspace.Workspace(context.filesDir, WorkspaceV2.scopeName(sid)).list().size
                }.getOrDefault(0)
                val pending = V2Store(context).list("file_request", sid).values.any { it.isNotBlank() }
                count to pending
            }
        }
        if (showSessionFilesDialog && state.currentSessionId > 0L) {
            val isZh = str.lang == AppLang.ZH
            SettingsDialogV2(
                title = if (isZh) "当前对话生成与导入的文件" else "Session Files",
                zh = isZh,
                close = { showSessionFilesDialog = false }
            ) {
                FilesV2(zh = isZh, taskId = -state.currentSessionId)
            }
        }

        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.background)
                .systemBarsPadding()
                .imePadding()
        ) {
            TopBar(
                str = str,
                title = currentSessionTitle,
                modelBadge = if (state.settings.toolPolicy == ToolPolicy.FULL_AUTO) {
                    val baseBadge = state.settings.modelName.ifBlank { if (str.lang == AppLang.ZH) "全自动授权" else "Full Auto" }
                    "⚡ $baseBadge"
                } else state.settings.modelName,
                hasSummary = state.settings.compressEnabled && state.currentSummary.isNotBlank(),
                sessionFileCount = sessionFileInfo.first,
                hasPendingSessionFile = sessionFileInfo.second,
                activeBotCount = activeBotCount,
                hasWaitingBot = hasWaitingBot,
                onOpenHistoryDrawer = {
                    keyboardController?.hide()
                    scope.launch { drawerState.open() }
                },
                onOpenSessionFiles = {
                    keyboardController?.hide()
                    showSessionFilesDialog = true
                },
                onOpenBotCenter = {
                    keyboardController?.hide()
                    scope.launch { drawerState.close() }
                    val focusId = state.botTasks.firstOrNull {
                        it.status == E2BotTaskStatus.WAITING_USER || it.status == E2BotTaskStatus.INTERRUPTED
                    }?.id
                    viewModel.openBotCenter(focusId)
                },
                onOpenSettingsWindow = { tabIdx ->
                    keyboardController?.hide()
                    scope.launch { drawerState.close() }
                    settingsInitialTab = tabIdx
                    showSettingsWindow = true
                },
                onShowSummary = { showSummaryDialog = true },
                onNewChat = { viewModel.createNewSession() }
            )

            HorizontalDivider(color = MaterialTheme.colorScheme.surfaceVariant, thickness = 0.5.dp)

            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
            ) {
                if (state.messages.isEmpty() && state.streamingContent.isEmpty() && state.statusText.isEmpty()) {
                    EmptyWelcomeView(
                        str = str,
                        needsApiKey = needsApiKey,
                        activePluginCount = state.plugins.count { it.enabled },
                        onOpenSettings = { tab ->
                            settingsInitialTab = tab
                            showSettingsWindow = true
                        },
                        onQuickPrompt = { prompt -> inputText = prompt }
                    )
                } else {
                    LazyColumn(
                        state = listState,
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        items(items = state.messages, key = { msg -> msg.id }) { msg ->
                            val msgSpeakTag = "msg_${msg.id}"
                            MessageItemView(
                                str = str,
                                msg = msg,
                                isSpeaking = speakingTag == msgSpeakTag,
                                onToggleSpeak = { viewModel.toggleSpeakMessage(msgSpeakTag, msg.content) },
                                onCopy = { textToCopy -> copyToClipboard(context, textToCopy, str.copiedToast) },
                                onOpenMemorySettings = {
                                    settingsInitialTab = 3
                                    showSettingsWindow = true
                                }
                            )
                        }

                        if (state.streamingContent.isNotEmpty()) {
                            item(key = "streaming_bubble") {
                                AssistantBubble(
                                    str = str,
                                    text = state.streamingContent,
                                    isStreaming = true,
                                    isSpeaking = speakingTag == "streaming",
                                    onToggleSpeak = {},
                                    onCopy = { copyToClipboard(context, state.streamingContent, str.copiedToast) },
                                    onCopyCode = { code -> copyToClipboard(context, code, str.copiedToast) }
                                )
                            }
                        }

                        if (state.statusText.isNotEmpty()) {
                            item(key = "status_indicator") {
                                StatusIndicatorRow(statusText = state.statusText)
                            }
                        }
                    }
                }
            }

            state.pendingToolApproval?.let { pending ->
                ToolApprovalCard(
                    str = str,
                    pending = pending,
                    onApprove = { viewModel.resolveToolApproval(true) },
                    onReject = { viewModel.resolveToolApproval(false) }
                )
            }

            if (!state.errorMessage.isNullOrBlank()) {
                Surface(
                    color = MaterialTheme.colorScheme.errorContainer,
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 4.dp)
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = state.errorMessage.orEmpty(),
                            color = MaterialTheme.colorScheme.onErrorContainer,
                            fontSize = 13.sp,
                            lineHeight = 18.sp,
                            modifier = Modifier.weight(1f)
                        )
                        IconButton(
                            onClick = { viewModel.clearError() },
                            modifier = Modifier.size(28.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.Close,
                                contentDescription = str.close,
                                tint = MaterialTheme.colorScheme.onErrorContainer,
                                modifier = Modifier.size(16.dp)
                            )
                        }
                    }
                }
            }

            BottomInputBar(
                str = str,
                text = inputText,
                pendingAttachments = state.pendingAttachments,
                isGenerating = state.isGenerating,
                isListening = isListening,
                onTextChange = { inputText = it },
                onPickImage = {
                    pickImagesLauncher.launch(
                        PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                    )
                },
                onTakePhoto = {
                    val granted = ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
                        PackageManager.PERMISSION_GRANTED
                    if (granted) takePhotoLauncher.launch(null)
                    else cameraPermLauncher.launch(Manifest.permission.CAMERA)
                },
                onPickDocument = {
                    pickDocLauncher.launch(arrayOf("*/*"))
                },
                onRemoveAttachment = { viewModel.removePendingAttachment(it) },
                onToggleVoice = {
                    if (isListening) {
                        asrController.stopListening()
                    } else {
                        val granted = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
                            PackageManager.PERMISSION_GRANTED
                        if (granted) triggerVoiceRecognition()
                        else audioPermLauncher.launch(Manifest.permission.RECORD_AUDIO)
                    }
                },
                onSend = {
                    val toSend = inputText.trim()
                    if (toSend.isNotEmpty() || state.pendingAttachments.isNotEmpty()) {
                        if (isListening) asrController.stopListening()
                        inputText = ""
                        viewModel.sendMessage(toSend)
                    }
                },
                onStop = { viewModel.stopGeneration() },
                isFullAuto = state.settings.toolPolicy == ToolPolicy.FULL_AUTO,
                onToggleFullAuto = {
                    val next = if (state.settings.toolPolicy == ToolPolicy.FULL_AUTO) ToolPolicy.AUTO else ToolPolicy.FULL_AUTO
                    viewModel.updateSettings(state.settings.copy(toolPolicy = next))
                }
            )
        }
    }
}

@Composable
private fun TopBar(
    str: UiStrings,
    title: String,
    modelBadge: String,
    hasSummary: Boolean,
    sessionFileCount: Int,
    hasPendingSessionFile: Boolean,
    activeBotCount: Int,
    hasWaitingBot: Boolean,
    onOpenHistoryDrawer: () -> Unit,
    onOpenSessionFiles: () -> Unit,
    onOpenBotCenter: () -> Unit,
    onOpenSettingsWindow: (Int) -> Unit,
    onShowSummary: () -> Unit,
    onNewChat: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(54.dp)
            .padding(horizontal = 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        IconButton(onClick = onOpenHistoryDrawer) {
            Icon(
                imageVector = Icons.Default.Menu,
                contentDescription = str.historyDrawerDesc,
                tint = MaterialTheme.colorScheme.onBackground
            )
        }

        Column(
            modifier = Modifier.weight(1f),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.Center
            ) {
                Text(
                    text = title,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    color = MaterialTheme.colorScheme.onBackground,
                    modifier = Modifier.weight(1f, fill = false)
                )
                if (hasSummary) {
                    Spacer(modifier = Modifier.width(6.dp))
                    Surface(
                        color = MaterialTheme.colorScheme.primaryContainer,
                        shape = RoundedCornerShape(6.dp),
                        modifier = Modifier.clickable { onShowSummary() }
                    ) {
                        Text(
                            text = str.summarizedBadge,
                            fontSize = 10.sp,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp)
                        )
                    }
                }
            }
            if (modelBadge.isNotBlank()) {
                Text(
                    text = modelBadge,
                    fontSize = 11.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.clickable { onOpenSettingsWindow(0) }
                )
            }
        }

        if (sessionFileCount > 0 || hasPendingSessionFile) {
            Surface(
                color = if (hasPendingSessionFile) Color(0xFFFFF3E0) else MaterialTheme.colorScheme.primaryContainer,
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier
                    .padding(end = 6.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .clickable { onOpenSessionFiles() }
            ) {
                Text(
                    text = if (str.lang == AppLang.ZH) "文件·$sessionFileCount" else "Files·$sessionFileCount",
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = if (hasPendingSessionFile) Color(0xFFE65100) else MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp)
                )
            }
        }

        Surface(
            color = when {
                hasWaitingBot -> Color(0xFFFFF3E0)
                activeBotCount > 0 -> MaterialTheme.colorScheme.primaryContainer
                else -> MaterialTheme.colorScheme.surface
            },
            shape = RoundedCornerShape(14.dp),
            modifier = Modifier
                .border(
                    width = 1.dp,
                    color = when {
                        hasWaitingBot -> Color(0xFFE65100)
                        activeBotCount > 0 -> MaterialTheme.colorScheme.primary
                        else -> MaterialTheme.colorScheme.surfaceVariant
                    },
                    shape = RoundedCornerShape(14.dp)
                )
                .clip(RoundedCornerShape(14.dp))
                .clickable { onOpenBotCenter() }
        ) {
            Text(
                text = if (activeBotCount > 0) "${str.e2BotTopChip}·$activeBotCount" else str.e2BotTopChip,
                fontSize = 11.5.sp,
                fontWeight = FontWeight.SemiBold,
                color = when {
                    hasWaitingBot -> Color(0xFFE65100)
                    activeBotCount > 0 -> MaterialTheme.colorScheme.primary
                    else -> MaterialTheme.colorScheme.onSurfaceVariant
                },
                modifier = Modifier.padding(horizontal = 9.dp, vertical = 5.dp)
            )
        }

        IconButton(onClick = onNewChat) {
            Icon(
                imageVector = Icons.Default.Add,
                contentDescription = str.startNewChat,
                tint = MaterialTheme.colorScheme.onBackground
            )
        }

        IconButton(onClick = { onOpenSettingsWindow(0) }) {
            Icon(
                imageVector = Icons.Default.Settings,
                contentDescription = str.settingsDesc,
                tint = MaterialTheme.colorScheme.onBackground
            )
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun HistorySessionsDrawer(
    str: UiStrings,
    sessions: List<ChatSession>,
    currentSessionId: Long,
    onSelectSession: (Long) -> Unit,
    onNewSession: () -> Unit,
    onLongPressRename: (ChatSession) -> Unit,
    onDeleteSession: (Long) -> Unit
) {
    var searchQuery by remember { mutableStateOf("") }
    val filteredSessions = remember(sessions, searchQuery) {
        val q = searchQuery.trim()
        if (q.isEmpty()) sessions
        else sessions.filter { it.title.contains(q, ignoreCase = true) || it.summary.contains(q, ignoreCase = true) }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(14.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = str.historyDrawerDesc,
                fontSize = 18.sp,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onSurface
            )
            Text(
                text = str.sessionCount(sessions.size),
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }

        Spacer(modifier = Modifier.height(12.dp))

        Button(
            onClick = onNewSession,
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(modifier = Modifier.width(6.dp))
            Text(str.startNewChat)
        }

        Spacer(modifier = Modifier.height(10.dp))

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(10.dp))
                .background(MaterialTheme.colorScheme.surfaceVariant)
                .padding(horizontal = 10.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                imageVector = Icons.Default.Search,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(16.dp)
            )
            Spacer(modifier = Modifier.width(6.dp))
            Box(modifier = Modifier.weight(1f)) {
                if (searchQuery.isEmpty()) {
                    Text(str.searchHistoryHint, fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                BasicTextField(
                    value = searchQuery,
                    onValueChange = { searchQuery = it },
                    singleLine = true,
                    textStyle = TextStyle(color = MaterialTheme.colorScheme.onSurface, fontSize = 13.sp),
                    cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                    modifier = Modifier.fillMaxWidth()
                )
            }
            if (searchQuery.isNotEmpty()) {
                Icon(
                    imageVector = Icons.Default.Close,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier
                        .size(16.dp)
                        .clickable { searchQuery = "" }
                )
            }
        }

        Spacer(modifier = Modifier.height(10.dp))
        Text(
            text = str.longPressRenameTip,
            fontSize = 11.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(modifier = Modifier.height(6.dp))

        LazyColumn(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            items(items = filteredSessions, key = { it.id }) { session ->
                val isSelected = session.id == currentSessionId
                val displayTitle = if (session.title == "新对话" || session.title == "New Chat") {
                    str.newChatTitle
                } else {
                    session.title
                }
                Surface(
                    color = if (isSelected) MaterialTheme.colorScheme.primaryContainer
                    else MaterialTheme.colorScheme.surface,
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .combinedClickable(
                            onClick = { onSelectSession(session.id) },
                            onLongClick = { onLongPressRename(session) }
                        )
                ) {
                    Row(
                        modifier = Modifier.padding(start = 12.dp, end = 4.dp, top = 6.dp, bottom = 6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = displayTitle,
                                fontSize = 14.sp,
                                fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                color = if (isSelected) MaterialTheme.colorScheme.onPrimaryContainer
                                else MaterialTheme.colorScheme.onSurface
                            )
                            if (session.summary.isNotBlank()) {
                                Text(
                                    text = str.hasSummaryHint,
                                    fontSize = 11.sp,
                                    color = MaterialTheme.colorScheme.primary
                                )
                            }
                        }
                        IconButton(
                            onClick = { onDeleteSession(session.id) },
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
    }
}

@Composable
private fun ToolApprovalCard(
    str: UiStrings,
    pending: PendingToolApproval,
    onApprove: () -> Unit,
    onReject: () -> Unit
) {
    Surface(
        color = MaterialTheme.colorScheme.surface,
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 6.dp)
            .border(1.dp, MaterialTheme.colorScheme.primary, RoundedCornerShape(12.dp))
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            if (pending.taintWarning) {
                Surface(
                    color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.72f),
                    shape = RoundedCornerShape(8.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = if (str.lang == AppLang.ZH)
                            "⚠️ 安全提示：本轮对话已读取外部网页/文件数据，请确认以下本机操作确实出自你的本意（谨防网页提示词注入）。"
                        else
                            "⚠️ Security Notice: External web/file data was read in this turn. Confirm this local action was requested by you.",
                        fontSize = 11.5.sp,
                        lineHeight = 16.sp,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                    )
                }
                Spacer(modifier = Modifier.height(6.dp))
            }
            Text(
                text = str.toolApprovalTitle(pending.toolName),
                fontWeight = FontWeight.SemiBold,
                fontSize = 14.sp,
                color = if (pending.taintWarning) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary
            )
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = str.toolApprovalArgs(pending.arguments),
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 4,
                overflow = TextOverflow.Ellipsis
            )
            Spacer(modifier = Modifier.height(8.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End
            ) {
                OutlinedButton(
                    onClick = onReject,
                    shape = RoundedCornerShape(8.dp)
                ) {
                    Text(str.reject, fontSize = 12.sp)
                }
                Spacer(modifier = Modifier.width(8.dp))
                Button(
                    onClick = onApprove,
                    shape = RoundedCornerShape(8.dp)
                ) {
                    Text(str.approveRun, fontSize = 12.sp)
                }
            }
        }
    }
}

@Composable
private fun EmptyWelcomeView(
    str: UiStrings,
    needsApiKey: Boolean,
    activePluginCount: Int,
    onOpenSettings: (Int) -> Unit,
    onQuickPrompt: (String) -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(28.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Surface(
            color = MaterialTheme.colorScheme.surface,
            shape = RoundedCornerShape(18.dp),
            modifier = Modifier
                .size(64.dp)
                .border(1.dp, MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(18.dp))
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(
                    painter = painterResource(id = R.drawable.ic_e2_logo),
                    contentDescription = "E2 Core",
                    tint = MaterialTheme.colorScheme.onBackground,
                    modifier = Modifier.size(40.dp)
                )
            }
        }
        Spacer(modifier = Modifier.height(14.dp))
        Text(
            text = str.welcomeTitle,
            fontSize = 20.sp,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onBackground
        )
        Spacer(modifier = Modifier.height(6.dp))
        Text(
            text = str.welcomeSubtitle(activePluginCount),
            fontSize = 13.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(modifier = Modifier.height(22.dp))

        if (needsApiKey) {
            Button(onClick = { onOpenSettings(0) }, shape = RoundedCornerShape(20.dp)) {
                Text(str.goConfigKeyBtn)
            }
            Spacer(modifier = Modifier.height(8.dp))
            TextButton(onClick = { onOpenSettings(1) }) {
                Text(str.managePluginsLink, fontSize = 13.sp)
            }
        } else {
            for (tip in str.quickPrompts) {
                Surface(
                    color = MaterialTheme.colorScheme.surface,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 4.dp)
                        .clickable { onQuickPrompt(tip) }
                ) {
                    Text(
                        text = tip,
                        fontSize = 13.sp,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp)
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun MessageItemView(
    str: UiStrings,
    msg: ChatMessage,
    isSpeaking: Boolean,
    onToggleSpeak: () -> Unit,
    onCopy: (String) -> Unit,
    onOpenMemorySettings: () -> Unit
) {
    when (msg.role) {
        "user" -> {
            val attachments = remember(msg.attachmentsJson) { msg.parseAttachments() }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End
            ) {
                Surface(
                    color = MaterialTheme.colorScheme.primaryContainer,
                    shape = RoundedCornerShape(18.dp, 18.dp, 4.dp, 18.dp),
                    modifier = Modifier
                        .widthIn(max = 296.dp)
                        .combinedClickable(
                            onClick = {},
                            onLongClick = { onCopy(msg.content) }
                        )
                ) {
                    Column(
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        for (att in attachments) {
                            if (att.kind == AttachmentKind.IMAGE) {
                                val bmp = remember(att.localPath) {
                                    AttachmentHelper.loadThumbnailBitmap(att.localPath, maxDim = 420)
                                }
                                if (bmp != null) {
                                    Image(
                                        bitmap = bmp.asImageBitmap(),
                                        contentDescription = att.displayName,
                                        contentScale = ContentScale.Crop,
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .heightIn(min = 90.dp, max = 180.dp)
                                            .clip(RoundedCornerShape(10.dp))
                                    )
                                } else {
                                    Text(
                                        text = "🖼 ${att.displayName}",
                                        fontSize = 12.sp,
                                        color = MaterialTheme.colorScheme.onPrimaryContainer
                                    )
                                }
                            } else {
                                Surface(
                                    color = MaterialTheme.colorScheme.background.copy(alpha = 0.55f),
                                    shape = RoundedCornerShape(8.dp)
                                ) {
                                    Text(
                                        text = "📄 ${att.displayName}",
                                        fontSize = 12.sp,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                                    )
                                }
                            }
                        }
                        if (msg.content.isNotBlank()) {
                            Text(
                                text = msg.content,
                                color = MaterialTheme.colorScheme.onPrimaryContainer,
                                fontSize = 15.sp,
                                lineHeight = 22.sp
                            )
                        }
                    }
                }
            }
        }

        "assistant" -> {
            val externalCalls = remember(msg.toolCallsJson) {
                msg.parseToolCalls().filterNot { it.name == "save_memory" || it.name == "delete_memory" }
            }
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                if (msg.content.isNotBlank()) {
                    AssistantBubble(
                        str = str,
                        text = msg.content,
                        isStreaming = false,
                        isSpeaking = isSpeaking,
                        onToggleSpeak = onToggleSpeak,
                        onCopy = { onCopy(msg.content) },
                        onCopyCode = onCopy
                    )
                }
                if (externalCalls.isNotEmpty()) {
                    for (call in externalCalls) {
                        Surface(
                            color = MaterialTheme.colorScheme.surface,
                            shape = RoundedCornerShape(8.dp),
                            modifier = Modifier.combinedClickable(
                                onClick = {},
                                onLongClick = { onCopy("${call.name}(${call.arguments})") }
                            )
                        ) {
                            Text(
                                text = str.toolCallRequest(call.name, call.arguments),
                                fontSize = 12.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                            )
                        }
                    }
                }
            }
        }

        "tool" -> {
            val isMemoryTool = msg.toolName == "save_memory" || msg.toolName == "delete_memory"
            if (isMemoryTool) {
                Surface(
                    color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.7f),
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.combinedClickable(
                        onClick = onOpenMemorySettings,
                        onLongClick = { onCopy(msg.content) }
                    )
                ) {
                    Text(
                        text = str.memoryUpdatedPill(
                            isDelete = msg.toolName == "delete_memory",
                            detail = msg.content
                        ),
                        fontSize = 12.sp,
                        lineHeight = 17.sp,
                        color = MaterialTheme.colorScheme.primary,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(horizontal = 11.dp, vertical = 6.dp)
                    )
                }
            } else {
                var expanded by remember { mutableStateOf(false) }
                Surface(
                    color = MaterialTheme.colorScheme.surface,
                    shape = RoundedCornerShape(8.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .combinedClickable(
                            onClick = { expanded = !expanded },
                            onLongClick = { onCopy(msg.content) }
                        )
                ) {
                    Text(
                        text = str.toolCallReturn(msg.toolName, msg.content),
                        fontSize = 12.sp,
                        lineHeight = 17.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = if (expanded) 20 else 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun AssistantBubble(
    str: UiStrings,
    text: String,
    isStreaming: Boolean,
    isSpeaking: Boolean,
    onToggleSpeak: () -> Unit,
    onCopy: () -> Unit,
    onCopyCode: (String) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .combinedClickable(
                onClick = {},
                onLongClick = onCopy
            ),
        verticalAlignment = Alignment.Top
    ) {
        Surface(
            color = MaterialTheme.colorScheme.surface,
            shape = CircleShape,
            modifier = Modifier
                .padding(top = 1.dp)
                .size(26.dp)
                .border(0.8.dp, MaterialTheme.colorScheme.surfaceVariant, CircleShape)
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(
                    painter = painterResource(id = R.drawable.ic_e2_logo),
                    contentDescription = "E2 Core",
                    tint = MaterialTheme.colorScheme.onBackground,
                    modifier = Modifier.size(16.dp)
                )
            }
        }
        Spacer(modifier = Modifier.width(10.dp))
        Column(modifier = Modifier.weight(1f)) {
            MarkdownContent(
                text = text,
                isStreaming = isStreaming,
                copyLabel = str.copyCodeBtn,
                onCopyCode = onCopyCode,
                modifier = Modifier.fillMaxWidth()
            )
            if (!isStreaming && text.isNotBlank()) {
                Spacer(modifier = Modifier.height(4.dp))
                Row(
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = if (isSpeaking) "⏹ ${str.stopSpeakBtn}" else "🔊 ${str.speakReplyBtn}",
                        fontSize = 11.sp,
                        color = if (isSpeaking) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                        fontWeight = if (isSpeaking) FontWeight.SemiBold else FontWeight.Normal,
                        modifier = Modifier
                            .clip(RoundedCornerShape(4.dp))
                            .clickable { onToggleSpeak() }
                            .padding(horizontal = 4.dp, vertical = 2.dp)
                    )
                }
            }
        }
    }
}

@Composable
internal fun StatusIndicatorRow(statusText: String) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.padding(vertical = 4.dp, horizontal = 2.dp)
    ) {
        CircularProgressIndicator(
            modifier = Modifier.size(14.dp),
            strokeWidth = 2.dp,
            color = MaterialTheme.colorScheme.primary
        )
        Spacer(modifier = Modifier.width(8.dp))
        Text(
            text = statusText,
            fontSize = 13.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
internal fun BottomInputBar(
    str: UiStrings,
    text: String,
    pendingAttachments: List<ChatAttachment>,
    isGenerating: Boolean,
    isListening: Boolean,
    onTextChange: (String) -> Unit,
    onPickImage: () -> Unit,
    onTakePhoto: () -> Unit,
    onPickDocument: () -> Unit,
    onRemoveAttachment: (String) -> Unit,
    onToggleVoice: () -> Unit,
    onSend: () -> Unit,
    onStop: () -> Unit,
    placeholderOverride: String? = null,
    inputEnabled: Boolean = true,
    isFullAuto: Boolean = false,
    onToggleFullAuto: (() -> Unit)? = null
) {
    var attachMenuExpanded by remember { mutableStateOf(false) }

    Surface(
        color = MaterialTheme.colorScheme.background,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            if (pendingAttachments.isNotEmpty()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState())
                        .padding(horizontal = 14.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    for (att in pendingAttachments) {
                        Surface(
                            color = MaterialTheme.colorScheme.surface,
                            shape = RoundedCornerShape(10.dp),
                            modifier = Modifier.border(
                                1.dp,
                                MaterialTheme.colorScheme.surfaceVariant,
                                RoundedCornerShape(10.dp)
                            )
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = if (att.kind == AttachmentKind.IMAGE) "🖼 ${att.displayName}" else "📄 ${att.displayName}",
                                    fontSize = 12.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    color = MaterialTheme.colorScheme.onSurface,
                                    modifier = Modifier.widthIn(max = 150.dp)
                                )
                                Spacer(modifier = Modifier.width(4.dp))
                                Icon(
                                    imageVector = Icons.Default.Close,
                                    contentDescription = str.close,
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier
                                        .size(15.dp)
                                        .clickable { onRemoveAttachment(att.id) }
                                )
                            }
                        }
                    }
                }
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 8.dp)
                    .clip(RoundedCornerShape(24.dp))
                    .background(MaterialTheme.colorScheme.surface)
                    .padding(start = 6.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
                verticalAlignment = Alignment.Bottom
            ) {
                Box {
                    Box(
                        modifier = Modifier
                            .size(34.dp)
                            .clip(CircleShape)
                            .background(MaterialTheme.colorScheme.surfaceVariant)
                            .clickable(enabled = !isGenerating && inputEnabled) { attachMenuExpanded = true },
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.Default.Add,
                            contentDescription = str.addAttachmentDesc,
                            tint = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.size(18.dp)
                        )
                    }

                    DropdownMenu(
                        expanded = attachMenuExpanded,
                        onDismissRequest = { attachMenuExpanded = false }
                    ) {
                        DropdownMenuItem(
                            text = { Text("🖼 ${str.pickImageMenu}", fontSize = 14.sp) },
                            onClick = {
                                attachMenuExpanded = false
                                onPickImage()
                            }
                        )
                        DropdownMenuItem(
                            text = { Text("📷 ${str.takePhotoMenu}", fontSize = 14.sp) },
                            onClick = {
                                attachMenuExpanded = false
                                onTakePhoto()
                            }
                        )
                        DropdownMenuItem(
                            text = { Text("📄 ${str.pickDocMenu}", fontSize = 14.sp) },
                            onClick = {
                                attachMenuExpanded = false
                                onPickDocument()
                            }
                        )
                        if (onToggleFullAuto != null) {
                            HorizontalDivider()
                            DropdownMenuItem(
                                text = {
                                    val label = if (str.lang == AppLang.ZH) {
                                        if (isFullAuto) "⚡ 全自动授权模式：已开启 ✓" else "⚡ 开启全自动授权模式"
                                    } else {
                                        if (isFullAuto) "⚡ Full Auto Mode: ON ✓" else "⚡ Enable Full Auto Mode"
                                    }
                                    Text(
                                        text = label,
                                        fontSize = 14.sp,
                                        fontWeight = if (isFullAuto) FontWeight.SemiBold else FontWeight.Normal,
                                        color = if (isFullAuto) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface
                                    )
                                },
                                onClick = {
                                    attachMenuExpanded = false
                                    onToggleFullAuto()
                                }
                            )
                        }
                    }
                }

                Spacer(modifier = Modifier.width(8.dp))

                Box(
                    modifier = Modifier
                        .weight(1f)
                        .padding(vertical = 8.dp),
                    contentAlignment = Alignment.CenterStart
                ) {
                    if (text.isEmpty()) {
                        Text(
                            text = if (isListening) str.listeningHint else (placeholderOverride ?: str.inputPlaceholder),
                            color = if (isListening) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                            fontSize = 15.sp
                        )
                    }
                    BasicTextField(
                        value = text,
                        onValueChange = onTextChange,
                        enabled = inputEnabled,
                        maxLines = 5,
                        textStyle = TextStyle(
                            color = MaterialTheme.colorScheme.onSurface,
                            fontSize = 15.sp,
                            lineHeight = 21.sp
                        ),
                        cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                        modifier = Modifier.fillMaxWidth()
                    )
                }

                Spacer(modifier = Modifier.width(4.dp))

                if (!isGenerating && inputEnabled) {
                    Box(
                        modifier = Modifier
                            .size(34.dp)
                            .clip(CircleShape)
                            .background(
                                if (isListening) MaterialTheme.colorScheme.errorContainer
                                else Color.Transparent
                            )
                            .clickable { onToggleVoice() },
                        contentAlignment = Alignment.Center
                    ) {
                        MicVectorIcon(
                            tint = if (isListening) MaterialTheme.colorScheme.error
                            else MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                    Spacer(modifier = Modifier.width(4.dp))
                }

                if (isGenerating) {
                    Box(
                        modifier = Modifier
                            .size(36.dp)
                            .clip(CircleShape)
                            .background(MaterialTheme.colorScheme.primary)
                            .clickable { onStop() },
                        contentAlignment = Alignment.Center
                    ) {
                        Box(
                            modifier = Modifier
                                .size(12.dp)
                                .background(MaterialTheme.colorScheme.onPrimary, RoundedCornerShape(2.dp))
                        )
                    }
                } else {
                    val canSend = inputEnabled && (text.isNotBlank() || pendingAttachments.isNotEmpty())
                    Box(
                        modifier = Modifier
                            .size(36.dp)
                            .clip(CircleShape)
                            .background(
                                if (canSend) MaterialTheme.colorScheme.primary
                                else MaterialTheme.colorScheme.surfaceVariant
                            )
                            .clickable(enabled = canSend) { onSend() },
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.Send,
                            contentDescription = str.sendDesc,
                            tint = if (canSend) MaterialTheme.colorScheme.onPrimary
                            else MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun MicVectorIcon(tint: Color, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val stroke = w * 0.11f
        // Capsule mic head
        val headW = w * 0.34f
        val headH = h * 0.50f
        drawRoundRect(
            color = tint,
            topLeft = Offset((w - headW) / 2f, h * 0.08f),
            size = Size(headW, headH),
            cornerRadius = CornerRadius(headW / 2f, headW / 2f),
            style = Stroke(width = stroke)
        )
        // U-cradle arc
        val arcW = w * 0.62f
        val arcH = h * 0.44f
        drawArc(
            color = tint,
            startAngle = 0f,
            sweepAngle = 180f,
            useCenter = false,
            topLeft = Offset((w - arcW) / 2f, h * 0.28f),
            size = Size(arcW, arcH),
            style = Stroke(width = stroke, cap = StrokeCap.Round)
        )
        // Stand stem & base
        drawLine(
            color = tint,
            start = Offset(w / 2f, h * 0.72f),
            end = Offset(w / 2f, h * 0.90f),
            strokeWidth = stroke,
            cap = StrokeCap.Round
        )
        drawLine(
            color = tint,
            start = Offset(w * 0.32f, h * 0.90f),
            end = Offset(w * 0.68f, h * 0.90f),
            strokeWidth = stroke,
            cap = StrokeCap.Round
        )
    }
}

internal fun copyToClipboard(context: Context, text: String, toastText: String) {
    if (text.isBlank()) return
    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    cm.setPrimaryClip(ClipData.newPlainText("e2core.gl.clip", text))
    Toast.makeText(context, toastText, Toast.LENGTH_SHORT).show()
}
