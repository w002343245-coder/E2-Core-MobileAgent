package com.agent.lite

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.os.Build
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun E2BotScreen(
    str: UiStrings,
    state: ChatUiState,
    viewModel: ChatViewModel,
    onOpenSettings: (Int) -> Unit
) {
    val isNewTaskMode = state.selectedBotTaskId == NEW_BOT_TASK_ID
    val selectedTask = remember(state.botTasks, state.selectedBotTaskId) {
        val id = state.selectedBotTaskId
        if (id != null && id > 0L) state.botTasks.firstOrNull { it.id == id } else null
    }
    val isInTaskChat = isNewTaskMode || selectedTask != null
    var showStepsDialog by remember(state.selectedBotTaskId) { mutableStateOf(false) }
    // GPT-6.3 ASTRA [E2-V2-WORKSPACE] BEGIN
    // Purpose: disclose artifact deletion and allow users to export first
    var deleteId by remember { mutableStateOf<Long?>(null) }
    deleteId?.let { id ->
        AlertDialog(
            onDismissRequest = { deleteId = null },
            title = { Text(str.e2BotDeleteTaskDesc) },
            text = { Text(if (str.lang == AppLang.ZH) "将同时删除此任务的聊天和工作区文件。请先导出需要保留的文件。"
                else "This also deletes the task conversation and workspace files. Export files you want to keep first.") },
            confirmButton = { TextButton(onClick = { deleteId = null; viewModel.deleteBotTask(id) }) { Text(str.confirm) } },
            dismissButton = { TextButton(onClick = { deleteId = null }) { Text(str.cancel) } }
        )
    }
    // GPT-6.3 ASTRA [E2-V2-WORKSPACE] END

    BackHandler {
        if (isInTaskChat) {
            viewModel.selectBotTask(null)
        } else {
            viewModel.closeBotCenter()
        }
    }

    if (showStepsDialog && selectedTask != null) {
        val stepsLog = remember(selectedTask.stepsLogJson) { selectedTask.parseStepsLog() }
        val timeFmt = remember { SimpleDateFormat("HH:mm:ss", Locale.getDefault()) }
        AlertDialog(
            onDismissRequest = { showStepsDialog = false },
            title = {
                Text(
                    text = "${str.e2BotStepsTimelineTitle} (#${selectedTask.id})",
                    fontSize = 16.sp,
                    fontWeight = FontWeight.SemiBold
                )
            },
            text = {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    for (entry in stepsLog) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.Top
                        ) {
                            Text(
                                text = timeFmt.format(Date(entry.timestamp)),
                                fontSize = 11.sp,
                                fontFamily = FontFamily.Monospace,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.width(62.dp)
                            )
                            Text(
                                text = entry.detail,
                                fontSize = 12.5.sp,
                                lineHeight = 18.sp,
                                color = MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.weight(1f)
                            )
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showStepsDialog = false }) {
                    Text(str.close)
                }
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
        // Top Header
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(54.dp)
                .padding(horizontal = 6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(
                onClick = {
                    if (isInTaskChat) viewModel.selectBotTask(null) else viewModel.closeBotCenter()
                }
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                    contentDescription = str.close,
                    tint = MaterialTheme.colorScheme.onBackground
                )
            }

            val isFullAuto = state.settings.toolPolicy == ToolPolicy.FULL_AUTO
            val isZhHeader = str.lang == AppLang.ZH
            val autoChip: @Composable () -> Unit = {
                Surface(
                    color = if (isFullAuto) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier
                        .padding(end = 4.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .clickable {
                            val next = if (isFullAuto) ToolPolicy.AUTO else ToolPolicy.FULL_AUTO
                            viewModel.updateSettings(state.settings.copy(toolPolicy = next))
                        }
                ) {
                    Text(
                        text = if (isFullAuto) {
                            if (isZhHeader) "⚡自动授权:开" else "⚡FullAuto:ON"
                        } else {
                            if (isZhHeader) "自动授权:关" else "FullAuto:OFF"
                        },
                        fontSize = 11.sp,
                        fontWeight = if (isFullAuto) FontWeight.SemiBold else FontWeight.Normal,
                        color = if (isFullAuto) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp)
                    )
                }
            }

            if (selectedTask != null) {
                Column(modifier = Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = "#${selectedTask.id} ${selectedTask.title}",
                            fontSize = 15.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onBackground,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        BotStatusBadge(
                            str = str,
                            status = selectedTask.status,
                            unverified = selectedTask.resultText.startsWith("【任务目标尚未核实") ||
                                selectedTask.lastStep.contains("未核实") ||
                                selectedTask.lastStep.contains("unverified", ignoreCase = true)
                        )
                    }
                }
                autoChip()
                val stepsCount = remember(selectedTask.stepsLogJson) { selectedTask.parseStepsLog().size }
                TextButton(onClick = { showStepsDialog = true }) {
                    Text(str.e2BotStepsBtn(stepsCount), fontSize = 12.sp)
                }
                IconButton(onClick = { viewModel.openNewBotTaskChat() }) {
                    Icon(
                        imageVector = Icons.Default.Add,
                        contentDescription = str.e2BotNewTaskBtn,
                        tint = MaterialTheme.colorScheme.onBackground
                    )
                }
            } else if (isNewTaskMode) {
                Text(
                    text = str.e2BotNewTaskTitle,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onBackground,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                autoChip()
                TextButton(onClick = { viewModel.selectBotTask(null) }) {
                    Text(str.e2BotAllTasksBtn, fontSize = 13.sp)
                }
            } else {
                Text(
                    text = str.e2BotCenterTitle,
                    fontSize = 17.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onBackground,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                autoChip()
                Button(
                    onClick = { viewModel.openNewBotTaskChat() },
                    shape = RoundedCornerShape(14.dp),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                    modifier = Modifier.padding(end = 6.dp)
                ) {
                    Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(modifier = Modifier.width(4.dp))
                    Text(str.e2BotNewTaskBtn, fontSize = 12.5.sp)
                }
            }
        }

        HorizontalDivider(color = MaterialTheme.colorScheme.surfaceVariant, thickness = 0.5.dp)

        if (isInTaskChat) {
            E2BotTaskChatBoxContent(
                str = str,
                state = state,
                task = selectedTask,
                isNewTaskMode = isNewTaskMode,
                viewModel = viewModel,
                onOpenSettings = onOpenSettings
            )
        } else {
            E2BotTaskListContent(
                str = str,
                tasks = state.botTasks,
                onNewTask = { viewModel.openNewBotTaskChat() },
                onSelectTask = { viewModel.selectBotTask(it) },
                onCancelTask = { viewModel.cancelBotTask(it) },
                // GPT-6.3 ASTRA [E2-V2-WORKSPACE] BEGIN
                // Purpose: prompt before deleting task files
                onDeleteTask = { deleteId = it }
                // GPT-6.3 ASTRA [E2-V2-WORKSPACE] END
            )
        }
    }
}

@Composable
private fun E2BotTaskListContent(
    str: UiStrings,
    tasks: List<E2BotTask>,
    onNewTask: () -> Unit,
    onSelectTask: (Long) -> Unit,
    onCancelTask: (Long) -> Unit,
    onDeleteTask: (Long) -> Unit
) {
    if (tasks.isEmpty()) {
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
                    .size(60.dp)
                    .border(1.dp, MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(18.dp))
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        painter = painterResource(id = R.drawable.ic_e2_logo),
                        contentDescription = "E2Bot",
                        tint = MaterialTheme.colorScheme.onBackground,
                        modifier = Modifier.size(36.dp)
                    )
                }
            }
            Spacer(modifier = Modifier.height(14.dp))
            Text(
                text = str.e2BotEmptyHint,
                fontSize = 14.sp,
                lineHeight = 21.sp,
                textAlign = TextAlign.Center,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(modifier = Modifier.height(20.dp))
            Button(
                onClick = onNewTask,
                shape = RoundedCornerShape(20.dp),
                contentPadding = PaddingValues(horizontal = 20.dp, vertical = 10.dp)
            ) {
                Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.width(6.dp))
                Text(str.e2BotNewTaskTitle, fontSize = 14.sp)
            }
        }
        return
    }

    val fmt = remember { SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()) }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        items(items = tasks, key = { it.id }) { task ->
            Surface(
                color = MaterialTheme.colorScheme.surface,
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .border(
                        width = 1.dp,
                        color = if (task.status == E2BotTaskStatus.WAITING_USER || task.status == E2BotTaskStatus.INTERRUPTED)
                            MaterialTheme.colorScheme.primary
                        else MaterialTheme.colorScheme.surfaceVariant,
                        shape = RoundedCornerShape(14.dp)
                    )
                    .clip(RoundedCornerShape(14.dp))
                    .clickable { onSelectTask(task.id) }
            ) {
                Column(modifier = Modifier.padding(14.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = "#${task.id} ${task.title}",
                            fontWeight = FontWeight.SemiBold,
                            fontSize = 15.sp,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        BotStatusBadge(
                            str = str,
                            status = task.status,
                            unverified = task.resultText.startsWith("【任务目标尚未核实") ||
                                task.lastStep.contains("未核实") ||
                                task.lastStep.contains("unverified", ignoreCase = true)
                        )
                    }

                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = task.prompt,
                        fontSize = 13.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )

                    Spacer(modifier = Modifier.height(8.dp))
                    val subLine = when (task.status) {
                        E2BotTaskStatus.WAITING_USER, E2BotTaskStatus.INTERRUPTED -> task.waitingReason.ifBlank { task.lastStep }
                        E2BotTaskStatus.COMPLETED -> task.resultText.replace('\n', ' ').ifBlank { task.lastStep }
                        E2BotTaskStatus.FAILED, E2BotTaskStatus.CANCELLED -> task.resultText.ifBlank { task.lastStep }
                        else -> task.lastStep
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = subLine,
                            fontSize = 12.sp,
                            color = if (task.status == E2BotTaskStatus.FAILED) MaterialTheme.colorScheme.error
                            else MaterialTheme.colorScheme.primary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = fmt.format(Date(task.updatedAt)) + if (task.countedRequests > 0) {
                                val prefix = if (task.tokenUsage.estimated) "≈" else ""
                                " · $prefix${task.tokenUsage.total} tokens" + if (task.partialUsage) "*" else ""
                            } else "",
                            fontSize = 11.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        if (task.status.isTerminal) {
                            Spacer(modifier = Modifier.width(6.dp))
                            IconButton(
                                onClick = { onDeleteTask(task.id) },
                                modifier = Modifier.size(26.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Delete,
                                    contentDescription = str.e2BotDeleteTaskDesc,
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(16.dp)
                                )
                            }
                        }
                    }

                    if (!task.status.isTerminal) {
                        Spacer(modifier = Modifier.height(6.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.End,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            if (task.status == E2BotTaskStatus.WAITING_USER || task.status == E2BotTaskStatus.INTERRUPTED) {
                                TextButton(onClick = { onSelectTask(task.id) }) {
                                    Text(str.e2BotHandleNowBtn, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                                }
                            }
                            TextButton(onClick = { onCancelTask(task.id) }) {
                                Text(str.e2BotStopBtn, fontSize = 12.sp, color = MaterialTheme.colorScheme.error)
                            }
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun E2BotTaskChatBoxContent(
    str: UiStrings,
    state: ChatUiState,
    task: E2BotTask?,
    isNewTaskMode: Boolean,
    viewModel: ChatViewModel,
    onOpenSettings: (Int) -> Unit
) {
    val context = LocalContext.current
    val keyboardController = LocalSoftwareKeyboardController.current
    val speakingTag by viewModel.ttsController.speakingTag.collectAsState()

    val asrController = remember { E2AsrController(context) }
    val isListening by asrController.isListening.collectAsState()
    DisposableEffect(Unit) {
        onDispose { asrController.stopListening() }
    }

    // Per-task isolated input draft keyed by selectedBotTaskId
    var inputText by rememberSaveable(state.selectedBotTaskId) { mutableStateOf("") }
    var voicePrefixText by rememberSaveable(state.selectedBotTaskId) { mutableStateOf("") }
    var lastAsrAppliedText by rememberSaveable(state.selectedBotTaskId) { mutableStateOf("") }

    var permTick by remember { mutableIntStateOf(0) }
    DisposableEffect(context) {
        val act = context as? ComponentActivity
        val obs = LifecycleEventObserver { _, ev ->
            if (ev == Lifecycle.Event.ON_RESUME) permTick++
        }
        act?.lifecycle?.addObserver(obs)
        onDispose { act?.lifecycle?.removeObserver(obs) }
    }

    val a11yReady = remember(permTick, task?.updatedAt) {
        E2AccessibilityService.isServiceEnabled(context)
    }
    val shizukuReady = state.shizukuState == com.agent.lite.screen.ShizukuAccessState.ALLOWED
    val overlayReady = remember(permTick, task?.updatedAt) {
        E2FloatingOverlay.canDrawSystemOverlay(context)
    }

    val pickImagesLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickMultipleVisualMedia(4)
    ) { uris ->
        if (uris.isNotEmpty()) viewModel.attachBotFilesFromUris(uris)
    }

    val takePhotoLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.TakePicturePreview()
    ) { bmp ->
        if (bmp != null) viewModel.attachBotCapturedBitmap(bmp)
    }

    val cameraPermLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) takePhotoLauncher.launch(null)
    }

    val pickDocLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) viewModel.attachBotFilesFromUris(listOf(uri))
    }

    fun triggerVoiceRecognition() {
        voicePrefixText = inputText.trim()
        lastAsrAppliedText = inputText
        asrController.startListening(
            lang = state.settings.language,
            onResultText = { recognized, _ ->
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

    val notifPermLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) {}

    val needsApiKey = remember(state.settings) {
        val url = state.settings.baseUrl.trim().lowercase()
        val localUrl = url.startsWith("http://127.0.0.1") ||
            url.startsWith("http://localhost") ||
            url.startsWith("http://192.168.") ||
            url.startsWith("http://10.")
        !ModelsV2.hasPrimary() && ((state.settings.apiKey.isBlank() && !localUrl) || state.settings.modelName.isBlank())
    }

    val liveStreamingText = if (task != null && state.botStreamingSlice.taskId == task.id) {
        state.botStreamingSlice.content
    } else {
        ""
    }
    val isTaskRunning = task != null && (task.status == E2BotTaskStatus.RUNNING || task.status == E2BotTaskStatus.QUEUED)
    val isTaskPaused = task != null && (task.status == E2BotTaskStatus.WAITING_USER || task.status == E2BotTaskStatus.INTERRUPTED)

    val listState = rememberLazyListState()
    LaunchedEffect(state.botChatMessages.size, liveStreamingText, isTaskRunning, task?.lastStep) {
        val totalCount = state.botChatMessages.size +
            (if (liveStreamingText.isNotEmpty()) 1 else 0) +
            (if (isTaskRunning) 1 else 0)
        if (totalCount > 0) {
            listState.animateScrollToItem(totalCount - 1)
        }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        // 1. Dedicated Task Chat Message Stream
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
        ) {
            if (isNewTaskMode && state.botChatMessages.isEmpty()) {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(28.dp),
                    verticalArrangement = Arrangement.Center,
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Text(
                        text = "🤖 ${str.e2BotNewChatWelcomeTitle}",
                        fontSize = 19.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onBackground
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = str.e2BotNewChatWelcomeSub,
                        fontSize = 13.sp,
                        lineHeight = 20.sp,
                        textAlign = TextAlign.Center,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(modifier = Modifier.height(22.dp))

                    if (needsApiKey) {
                        Button(onClick = { onOpenSettings(0) }, shape = RoundedCornerShape(20.dp)) {
                            Text(str.goConfigKeyBtn)
                        }
                    } else {
                        for (tip in str.e2BotQuickPrompts) {
                            Surface(
                                color = MaterialTheme.colorScheme.surface,
                                shape = RoundedCornerShape(12.dp),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 4.dp)
                                    .clickable { inputText = tip }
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
            } else {
                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    items(items = state.botChatMessages, key = { msg -> msg.id }) { msg ->
                        val msgSpeakTag = "bot_msg_${msg.id}"
                        MessageItemView(
                            str = str,
                            msg = msg,
                            isSpeaking = speakingTag == msgSpeakTag,
                            onToggleSpeak = { viewModel.toggleSpeakMessage(msgSpeakTag, msg.content) },
                            onCopy = { textToCopy -> copyToClipboard(context, textToCopy, str.copiedToast) },
                            onOpenMemorySettings = { onOpenSettings(3) }
                        )
                    }

                    if (liveStreamingText.isNotEmpty()) {
                        item(key = "bot_streaming_bubble") {
                            AssistantBubble(
                                str = str,
                                text = liveStreamingText,
                                isStreaming = true,
                                isSpeaking = false,
                                onToggleSpeak = {},
                                onCopy = { copyToClipboard(context, liveStreamingText, str.copiedToast) },
                                onCopyCode = { code -> copyToClipboard(context, code, str.copiedToast) }
                            )
                        }
                    }

                    if (task != null && (task.status == E2BotTaskStatus.RUNNING || task.status == E2BotTaskStatus.QUEUED)) {
                        item(key = "bot_running_status") {
                            StatusIndicatorRow(
                                statusText = "${task.lastStep} · ${str.e2BotSafeLeaveTip}"
                            )
                        }
                    }
                }
            }
        }

        // 2. Inline Action / Waiting / Interrupted / Error Cards inside THIS task's chat box
        if (task != null) {
            // Codex: use persisted per-task totals, never count streaming text a second time.
            val zh = str.lang == AppLang.ZH
            val taskVirtualPreview = state.botVirtualPreview?.takeIf { it.taskId == task.id }
            if (taskVirtualPreview != null) {
                VirtualDisplayPreviewCard(isZh = zh, preview = taskVirtualPreview)
            }
            // GPT-6.3 ASTRA [E2-V2-UI] BEGIN
            // Purpose: Integrate V2 ui
            TaskDetailsV2(zh,task)
            val usage = task.tokenUsage
            // GPT-6.3 ASTRA [E2-V2-UI] END
            val label = when {
                task.partialUsage -> if (zh) "升级后累计" else "Since upgrade"
                else -> if (zh) "任务累计" else "Task total"
            }
            val approx = if (usage.estimated) "≈" else ""
            val usageText = when {
                task.countedRequests == 0 && task.partialUsage -> if (zh) "历史 Token 用量未记录" else "Past token usage unavailable"
                task.countedRequests == 0 -> if (zh) "Token 用量将在模型回复后更新" else "Token usage updates after each response"
                else -> {
                    val detail = if (zh) "输入 ${usage.input} · 输出 ${usage.output}" else "In ${usage.input} · Out ${usage.output}"
                    "$label $approx${usage.total} tokens · $detail"
                }
            }
            Text(
                text = usageText,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            when (task.status) {
                E2BotTaskStatus.WAITING_USER -> {
                    Surface(
                        color = MaterialTheme.colorScheme.primaryContainer,
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 4.dp)
                            .border(1.dp, MaterialTheme.colorScheme.primary, RoundedCornerShape(12.dp))
                    ) {
                        Column(
                            modifier = Modifier.padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Text(
                                text = str.e2BotWaitingCardTitle,
                                fontWeight = FontWeight.Bold,
                                fontSize = 14.sp,
                                color = MaterialTheme.colorScheme.onPrimaryContainer
                            )
                            Text(
                                text = task.waitingReason,
                                fontSize = 13.sp,
                                lineHeight = 19.sp,
                                color = MaterialTheme.colorScheme.onPrimaryContainer
                            )

                            val anyDriverReady = shizukuReady || a11yReady
                            if (task.waitKind != E2BotWaitKind.TAINT_CONFIRMATION && (!anyDriverReady || !overlayReady)) {
                                FlowRow(
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    if (!shizukuReady && (
                                            state.shizukuState == com.agent.lite.screen.ShizukuAccessState.PERMISSION_REQUIRED ||
                                                state.shizukuState == com.agent.lite.screen.ShizukuAccessState.PERMISSION_DENIED
                                            )
                                    ) {
                                        Button(
                                            onClick = { viewModel.requestShizukuPermission() },
                                            shape = RoundedCornerShape(8.dp)
                                        ) {
                                            Text(if (zh) "一键授权 Shizuku (推荐)" else "Authorize Shizuku", fontSize = 12.sp)
                                        }
                                    }
                                    if (!anyDriverReady) {
                                        OutlinedButton(
                                            onClick = { E2AccessibilityService.openAccessibilitySettings(context) },
                                            shape = RoundedCornerShape(8.dp)
                                        ) {
                                            Text(str.grantA11yBtn, fontSize = 12.sp)
                                        }
                                    }
                                    if (!overlayReady) {
                                        OutlinedButton(
                                            onClick = { E2FloatingOverlay.openOverlayPermissionSettings(context) },
                                            shape = RoundedCornerShape(8.dp)
                                        ) {
                                            Text(str.grantOverlayBtn, fontSize = 12.sp)
                                        }
                                    }
                                }
                            }

                            if (task.waitKind == E2BotWaitKind.TAINT_CONFIRMATION) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    Button(
                                        onClick = { viewModel.resolveBotTaintConfirmation(task.id, true) },
                                        shape = RoundedCornerShape(10.dp),
                                        modifier = Modifier.weight(1f)
                                    ) {
                                        Text(
                                            text = if (zh) "允许执行并继续" else "Approve & Continue",
                                            fontSize = 12.5.sp
                                        )
                                    }
                                    OutlinedButton(
                                        onClick = { viewModel.resolveBotTaintConfirmation(task.id, false) },
                                        shape = RoundedCornerShape(10.dp)
                                    ) {
                                        Text(if (zh) "跳过该操作" else "Skip Action", fontSize = 12.5.sp)
                                    }
                                }
                            } else {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    Button(
                                        onClick = {
                                            viewModel.grantScreenAndResumeBotTask(task.id) {
                                                (context as? Activity)?.moveTaskToBack(true)
                                            }
                                        },
                                        shape = RoundedCornerShape(10.dp),
                                        modifier = Modifier.weight(1f)
                                    ) {
                                        Text(
                                            text = if (task.waitKind == E2BotWaitKind.SCREEN_PERMISSION)
                                                str.e2BotAllowScreenBtn
                                            else str.e2BotContinueBtn,
                                            fontSize = 12.5.sp
                                        )
                                    }
                                    OutlinedButton(
                                        onClick = { viewModel.cancelBotTask(task.id) },
                                        shape = RoundedCornerShape(10.dp)
                                    ) {
                                        Text(str.e2BotStopBtn, color = MaterialTheme.colorScheme.error, fontSize = 12.5.sp)
                                    }
                                }
                            }
                        }
                    }
                }

                E2BotTaskStatus.INTERRUPTED -> {
                    Surface(
                        color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.85f),
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 4.dp)
                    ) {
                        Column(
                            modifier = Modifier.padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Text(
                                text = str.e2BotInterruptedCardTitle,
                                fontWeight = FontWeight.Bold,
                                fontSize = 14.sp,
                                color = MaterialTheme.colorScheme.onErrorContainer
                            )
                            Text(
                                text = task.waitingReason.ifBlank { task.resultText },
                                fontSize = 13.sp,
                                lineHeight = 19.sp,
                                color = MaterialTheme.colorScheme.onErrorContainer
                            )

                            if (task.waitKind == E2BotWaitKind.SIDE_EFFECT_UNCERTAIN) {
                                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Button(
                                        onClick = { viewModel.resumeInterruptedBotTask(task.id, false) },
                                        shape = RoundedCornerShape(10.dp),
                                        modifier = Modifier.fillMaxWidth()
                                    ) {
                                        Text(str.e2BotSkipUncertainAndContinueBtn, fontSize = 12.5.sp)
                                    }
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                                    ) {
                                        OutlinedButton(
                                            onClick = { viewModel.resumeInterruptedBotTask(task.id, true) },
                                            shape = RoundedCornerShape(10.dp),
                                            modifier = Modifier.weight(1f)
                                        ) {
                                            Text(str.e2BotRetryUncertainStepBtn, fontSize = 12.sp)
                                        }
                                        OutlinedButton(
                                            onClick = { viewModel.cancelBotTask(task.id) },
                                            shape = RoundedCornerShape(10.dp)
                                        ) {
                                            Text(str.e2BotStopBtn, color = MaterialTheme.colorScheme.error, fontSize = 12.sp)
                                        }
                                    }
                                }
                            } else {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    Button(
                                        onClick = { viewModel.resumeInterruptedBotTask(task.id, false) },
                                        shape = RoundedCornerShape(10.dp),
                                        modifier = Modifier.weight(1f)
                                    ) {
                                        Text(str.e2BotResumeCheckpointBtn, fontSize = 12.5.sp)
                                    }
                                    OutlinedButton(
                                        onClick = { viewModel.cancelBotTask(task.id) },
                                        shape = RoundedCornerShape(10.dp)
                                    ) {
                                        Text(str.e2BotStopBtn, color = MaterialTheme.colorScheme.error, fontSize = 12.5.sp)
                                    }
                                }
                            }
                        }
                    }
                }

                E2BotTaskStatus.FAILED -> {
                    val lastAssistantText = state.botChatMessages.lastOrNull { it.role == "assistant" }?.content.orEmpty()
                    if (task.resultText.isNotBlank() && task.resultText != lastAssistantText) {
                        Surface(
                            color = MaterialTheme.colorScheme.errorContainer,
                            shape = RoundedCornerShape(10.dp),
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 4.dp)
                        ) {
                            Text(
                                text = task.resultText,
                                fontSize = 12.5.sp,
                                lineHeight = 18.sp,
                                color = MaterialTheme.colorScheme.onErrorContainer,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
                            )
                        }
                    }
                }

                else -> Unit
            }
        }

        if (!state.botErrorMessage.isNullOrBlank()) {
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
                        text = state.botErrorMessage.orEmpty(),
                        color = MaterialTheme.colorScheme.onErrorContainer,
                        fontSize = 13.sp,
                        lineHeight = 18.sp,
                        modifier = Modifier.weight(1f)
                    )
                    IconButton(
                        onClick = { viewModel.clearBotError() },
                        modifier = Modifier.size(26.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Close,
                            contentDescription = str.close,
                            tint = MaterialTheme.colorScheme.onErrorContainer,
                            modifier = Modifier.size(15.dp)
                        )
                    }
                }
            }
        }

        if (!state.botReceiptBanner.isNullOrBlank()) {
            Surface(
                color = MaterialTheme.colorScheme.primaryContainer,
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 4.dp)
            ) {
                Row(
                    modifier = Modifier.padding(start = 12.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = state.botReceiptBanner.orEmpty(),
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                        fontSize = 12.5.sp,
                        lineHeight = 18.sp,
                        modifier = Modifier.weight(1f)
                    )
                    IconButton(
                        onClick = { viewModel.dismissBotReceipt() },
                        modifier = Modifier.size(26.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Close,
                            contentDescription = str.close,
                            tint = MaterialTheme.colorScheme.onPrimaryContainer,
                            modifier = Modifier.size(15.dp)
                        )
                    }
                }
            }
        }

        // 3. Dedicated Chat Input Bar belonging exclusively to THIS E2Bot task
        val placeholder = when {
            isNewTaskMode -> str.e2BotNewInputPlaceholder
            isTaskPaused -> str.e2BotWaitingInputPlaceholder
            else -> str.e2BotFollowUpPlaceholder
        }

        BottomInputBar(
            str = str,
            text = inputText,
            pendingAttachments = state.botPendingAttachments,
            isGenerating = isTaskRunning,
            isListening = isListening,
            placeholderOverride = placeholder,
            inputEnabled = !isTaskPaused,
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
            onRemoveAttachment = { viewModel.removeBotPendingAttachment(it) },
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
                if (toSend.isNotEmpty() || state.botPendingAttachments.isNotEmpty()) {
                    if (isListening) asrController.stopListening()
                    if (Build.VERSION.SDK_INT >= 33 &&
                        ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
                        PackageManager.PERMISSION_GRANTED
                    ) {
                        notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                    }
                    inputText = ""
                    keyboardController?.hide()
                    viewModel.sendInBotTaskChat(toSend)
                }
            },
            onStop = {
                if (task != null) {
                    viewModel.cancelBotTask(task.id)
                }
            }
        )
    }
}

@Composable
private fun BotStatusBadge(str: UiStrings, status: E2BotTaskStatus, unverified: Boolean = false) {
    val (bg, fg) = when (status) {
        E2BotTaskStatus.QUEUED -> MaterialTheme.colorScheme.surfaceVariant to MaterialTheme.colorScheme.onSurfaceVariant
        E2BotTaskStatus.RUNNING -> MaterialTheme.colorScheme.primaryContainer to MaterialTheme.colorScheme.primary
        E2BotTaskStatus.WAITING_USER -> Color(0xFFFFF3E0) to Color(0xFFE65100)
        E2BotTaskStatus.INTERRUPTED -> MaterialTheme.colorScheme.errorContainer to MaterialTheme.colorScheme.error
        E2BotTaskStatus.COMPLETED -> if (unverified) (Color(0xFFFFF3E0) to Color(0xFFE65100)) else (Color(0xFFE8F5E9) to Color(0xFF2E7D32))
        E2BotTaskStatus.FAILED -> MaterialTheme.colorScheme.errorContainer to MaterialTheme.colorScheme.error
        E2BotTaskStatus.CANCELLED -> MaterialTheme.colorScheme.surfaceVariant to MaterialTheme.colorScheme.onSurfaceVariant
    }

    Surface(
        color = bg,
        shape = RoundedCornerShape(6.dp)
    ) {
        Text(
            // GPT-6.3 ASTRA [E2-V2-UI] BEGIN
            // Purpose: Integrate V2 ui
            text = if (status == E2BotTaskStatus.COMPLETED && unverified) {
                if (str.lang == AppLang.ZH) "待核实" else "Unverified"
            } else {
                str.e2BotStatusLabel(status)
            },
            // GPT-6.3 ASTRA [E2-V2-UI] END
            fontSize = 11.sp,
            fontWeight = FontWeight.SemiBold,
            color = fg,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
        )
    }
}

@Composable
private fun VirtualDisplayPreviewCard(
    isZh: Boolean,
    preview: E2BotVirtualPreview
) {
    var expanded by rememberSaveable { mutableStateOf(true) }
    val imageBitmap = remember(preview.updatedAt, preview.jpegBytes.size) {
        runCatching {
            BitmapFactory.decodeByteArray(preview.jpegBytes, 0, preview.jpegBytes.size)?.asImageBitmap()
        }.getOrNull()
    }
    val timeFmt = remember { SimpleDateFormat("HH:mm:ss", Locale.getDefault()) }

    Surface(
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 4.dp)
            .border(0.8.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.45f), RoundedCornerShape(12.dp))
    ) {
        Column(modifier = Modifier.padding(10.dp)) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { expanded = !expanded },
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = if (isZh) {
                        "🖥 后台虚拟屏实时画面 (Display #${preview.displayId} · 不抢占主屏)"
                    } else {
                        "🖥 Offscreen VirtualDisplay (#${preview.displayId})"
                    },
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.primary
                )
                Text(
                    text = "${timeFmt.format(Date(preview.updatedAt))} ${if (expanded) "▾" else "▸"}",
                    fontSize = 11.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            if (expanded && imageBitmap != null) {
                Spacer(modifier = Modifier.height(8.dp))
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(196.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .background(Color(0xFF101218)),
                    contentAlignment = Alignment.Center
                ) {
                    Image(
                        bitmap = imageBitmap,
                        contentDescription = "Offscreen VirtualDisplay Preview",
                        contentScale = ContentScale.Fit,
                        modifier = Modifier.fillMaxSize()
                    )
                }
            }
        }
    }
}
