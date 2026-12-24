// GPT-6.3 ASTRA [EXPERIENCE] BEGIN
// Purpose: AlgorithmSettings
package com.agent.lite

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.*

@Composable
internal fun ExperienceSettings(zh: Boolean) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var confirm by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    OutlinedButton(onClick = { confirm = true }, modifier = Modifier.fillMaxWidth()) {
        Text(if (zh) "清除执行经验" else "Clear execution history")
    }
    if (message.isNotBlank()) Text(message)
    if (confirm) AlertDialog(
        onDismissRequest = { confirm = false },
        title = { Text(if (zh) "清除执行经验？对话记忆会保留。" else "Clear execution history? Chat memory is preserved.") },
        confirmButton = {
            TextButton(onClick = {
                confirm = false
                scope.launch {
                    val ok = withContext(Dispatchers.IO) { runCatching { ExperienceDatabase.get(context).clear() }.isSuccess }
                    message = if (ok) { if (zh) "已清除" else "Cleared" } else if (zh) "清除失败" else "Clear failed"
                }
            }) { Text(if (zh) "清除" else "Clear") }
        },
        dismissButton = { TextButton(onClick = { confirm = false }) { Text(if (zh) "取消" else "Cancel") } }
    )
}
// GPT-6.3 ASTRA [EXPERIENCE] END
