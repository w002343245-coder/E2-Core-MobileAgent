package com.agent.lite

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout

/**
 * Receives scheduled proactive Agent alarms and device boot completion events.
 */
class E2TaskReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        val appCtx = context.applicationContext
        // GPT-6.3 ASTRA [E2-V2-EVENT] BEGIN
        // Purpose: dispatch through existing Android components
        if(action == EventsV2.ALARM) {
            val pending = goAsync()
            CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
                try {
                    kotlinx.coroutines.withTimeoutOrNull(8000L) { EventsV2.alarm(appCtx,intent.dataString.orEmpty()) }
                } catch(e:kotlinx.coroutines.CancellationException) { throw e }
                catch(e:Exception) { android.util.Log.w("EventAlarm",e.javaClass.simpleName) }
                finally { pending.finish() }
            }
            return
        }
        // GPT-6.3 ASTRA [E2-V2-EVENT] END

        if (action == Intent.ACTION_BOOT_COMPLETED) {
            // GPT-6.3 ASTRA [E2-V2-EVENT] BEGIN
            // Purpose: move boot-time SQLite and alarm work off main thread
            val pending = goAsync()
            CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
                try { ScheduledTaskManager.rescheduleAllEnabled(appCtx) }
                catch(e:kotlinx.coroutines.CancellationException) { throw e }
                catch(e:Exception) { android.util.Log.w("EventBoot",e.javaClass.simpleName) }
                finally { pending.finish() }
            }
            // GPT-6.3 ASTRA [E2-V2-EVENT] END
            return
        }

        if (action == ScheduledTaskManager.ACTION_RUN_TASK) {
            val taskId = intent.getLongExtra(ScheduledTaskManager.EXTRA_TASK_ID, -1L)
            if (taskId <= 0L) return

            val pending = goAsync()
            CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
                try {
                    withTimeout(80_000L) {
                        ScheduledTaskManager.executeTaskHeadless(appCtx, taskId)
                    }
                // GPT-6.3 ASTRA [E2-V2-EVENT] BEGIN
                // Purpose: preserve structured cancellation
                } catch(e:kotlinx.coroutines.CancellationException) { throw e }
                catch (_: Exception) {
                // GPT-6.3 ASTRA [E2-V2-EVENT] END
                } finally {
                    runCatching { pending.finish() }
                }
            }
        }
    }
}


