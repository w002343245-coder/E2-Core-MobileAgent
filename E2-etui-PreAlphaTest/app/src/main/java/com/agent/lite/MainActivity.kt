package com.agent.lite

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb

private val DeepSeekBlue = Color(0xFF4D6BFE)

private val LightColors = lightColorScheme(
    primary = DeepSeekBlue,
    onPrimary = Color.White,
    primaryContainer = Color(0xFFEEF2FF),
    onPrimaryContainer = Color(0xFF1B2559),
    background = Color(0xFFFFFFFF),
    onBackground = Color(0xFF1A1C1E),
    surface = Color(0xFFF6F7FA),
    onSurface = Color(0xFF1A1C1E),
    surfaceVariant = Color(0xFFEBEEF3),
    onSurfaceVariant = Color(0xFF5F6368)
)

private val DarkColors = darkColorScheme(
    primary = Color(0xFF6B85FF),
    onPrimary = Color.White,
    primaryContainer = Color(0xFF28335A),
    onPrimaryContainer = Color(0xFFE4E9FF),
    background = Color(0xFF121316),
    onBackground = Color(0xFFE6E8EC),
    surface = Color(0xFF1C1E24),
    onSurface = Color(0xFFE6E8EC),
    surfaceVariant = Color(0xFF272A33),
    onSurfaceVariant = Color(0xFF9AA0A6)
)

class MainActivity : ComponentActivity() {

    private val vm: ChatViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        // GPT-6.3 ASTRA [E2-V2-EVENT] BEGIN
        // Purpose: Integrate V2 event
        super.onCreate(savedInstanceState)
        EventsV2.start(applicationContext)
        // GPT-6.3 ASTRA [E2-V2-EVENT] END
        enableEdgeToEdge()
        if (savedInstanceState == null) {
            handleIncomingIntent(intent)
        }
        setContent {
            val state by vm.uiState.collectAsState()
            val systemDark = isSystemInDarkTheme()
            val useDark = when (state.settings.themeMode) {
                ThemeMode.SYSTEM -> systemDark
                ThemeMode.LIGHT -> false
                ThemeMode.DARK -> true
            }

            LaunchedEffect(useDark) {
                val transparent = Color.Transparent.toArgb()
                if (useDark) {
                    enableEdgeToEdge(
                        statusBarStyle = SystemBarStyle.dark(transparent),
                        navigationBarStyle = SystemBarStyle.dark(transparent)
                    )
                } else {
                    enableEdgeToEdge(
                        statusBarStyle = SystemBarStyle.light(transparent, transparent),
                        navigationBarStyle = SystemBarStyle.light(transparent, transparent)
                    )
                }
            }

            val colors = if (useDark) DarkColors else LightColors
            MaterialTheme(colorScheme = colors) {
                ChatScreen(viewModel = vm)
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    private fun handleIncomingIntent(intent: Intent?) {
        if (intent == null) return

        // 0. Deep-link from E2Bot task notification tap -> open exact Task Detail
        val botTaskId = intent.getLongExtra(EXTRA_OPEN_BOT_TASK_ID, -1L)
        if (botTaskId > 0L) {
            vm.openBotCenter(botTaskId)
            return
        }
        if (intent.getBooleanExtra(EXTRA_OPEN_BOT_CENTER, false)) {
            vm.openBotCenter(null)
            return
        }

        // 1. Deep-link from Scheduled Task notification tap
        val targetSessionId = intent.getLongExtra(EXTRA_OPEN_SESSION_ID, -1L)
        if (targetSessionId > 0L) {
            vm.openScheduledSessionFromNotification(targetSessionId)
            return
        }

        // 2. Quick Settings Tile launch -> ensure ready chat window
        if (intent.getBooleanExtra(EXTRA_FROM_TILE, false)) {
            return
        }

        when (intent.action) {
            // 3. Global cross-app text selection ("E2 Core")
            Intent.ACTION_PROCESS_TEXT -> {
                val selected = intent.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT)?.toString()?.trim().orEmpty()
                if (selected.isNotEmpty()) {
                    vm.receiveExternalDraft(text = selected, startFreshChat = true)
                }
            }

            // 4. System Share Sheet target (Text, Image, or PDF)
            Intent.ACTION_SEND -> {
                val sharedText = intent.getStringExtra(Intent.EXTRA_TEXT)?.trim().orEmpty()
                val streamUri: Uri? = if (Build.VERSION.SDK_INT >= 33) {
                    intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(Intent.EXTRA_STREAM)
                }
                if (sharedText.isNotEmpty()) {
                    vm.receiveExternalDraft(text = sharedText, startFreshChat = true)
                }
                if (streamUri != null) {
                    vm.attachFilesFromUris(listOf(streamUri))
                }
            }
        }
    }

    companion object {
        const val EXTRA_OPEN_SESSION_ID = "extra_open_session_id"
        const val EXTRA_FROM_TILE = "extra_from_tile"
        const val EXTRA_OPEN_BOT_TASK_ID = "extra_open_bot_task_id"
        const val EXTRA_OPEN_BOT_CENTER = "extra_open_bot_center"
    }
}
