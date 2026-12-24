package com.agent.lite.screen

import android.accessibilityservice.AccessibilityServiceInfo
import android.annotation.SuppressLint
import android.app.UiAutomation
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Binder
import android.os.Build
import android.os.HandlerThread
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import androidx.annotation.RequiresApi
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.lang.reflect.InvocationTargetException
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.system.exitProcess

/**
 * Runs inside a Shizuku UserService as Android `shell` (UID 2000) or `root` (UID 0).
 * Combines Freefall's resilient `UiAutomation` connection & VirtualDisplay lease pool
 * with E2 Core's structured UI control-tree extraction + scaled JPEG frame capture.
 *
 * Every entry point honours its `timeoutMillis`: work runs on worker threads and the binder thread
 * gives up after the deadline, so one stuck accessibility query can no longer block every later call.
 */
@RequiresApi(30)
@SuppressLint("PrivateApi", "DiscouragedPrivateApi")
class ShizukuDeviceService() : IE2DeviceControl.Stub() {

    @Volatile
    private var hostContext: android.content.Context? = null

    @androidx.annotation.Keep
    constructor(context: android.content.Context) : this() {
        hostContext = context
    }

    private class AutomationConnection(
        val thread: HandlerThread,
        val automation: UiAutomation
    )

    private val automationLock = Any()
    private var connection: AutomationConnection? = null        // guarded by automationLock
    private var pendingRelease: ScheduledFuture<*>? = null       // guarded by automationLock
    private var automationUsers = 0                              // guarded by automationLock

    private val mainExecutorLock = Any()
    @Volatile
    private var mainExecutor: ExecutorService = newMainExecutor()

    private val virtualLease = VirtualDisplayLease<ShizukuVirtualDisplayController>(SystemClock::elapsedRealtime)
    private val operations = ThreadPoolExecutor(
        MAX_VIRTUAL_WORKERS,
        MAX_VIRTUAL_WORKERS,
        20,
        TimeUnit.SECONDS,
        LinkedBlockingQueue(VIRTUAL_QUEUE_CAPACITY),
        namedThreads("e2core-shizuku-virtual")
    ).apply { allowCoreThreadTimeOut(true) }
    private val reaper = Executors.newSingleThreadScheduledExecutor(namedThreads("e2core-shizuku-idle"))

    init {
        Log.i(TAG, "UserService started uid=${Process.myUid()} pid=${Process.myPid()} sdk=${Build.VERSION.SDK_INT}")
        if (Build.VERSION.SDK_INT >= 33) {
            reaper.scheduleWithFixedDelay({ virtualLease.expire()?.close() }, 10, 10, TimeUnit.SECONDS)
        }
    }

    override fun destroy() {
        Log.i(TAG, "UserService destroy requested")
        if (Build.VERSION.SDK_INT >= 33) {
            runCatching { virtualLease.retire(Long.MAX_VALUE)?.close() }
        }
        synchronized(automationLock) { releaseAutomation() }
        exitProcess(0)
    }

    override fun dumpHierarchyJson(displayId: Int, timeoutMillis: Long): String =
        try {
            runMainOperation(timeoutMillis, "dumpHierarchyJson") {
                withAutomation(
                    operation = "dumpHierarchyJson",
                    canRetry = { it !is IllegalArgumentException }
                ) { automation ->
                    val targetRoot = resolveDisplayRoot(automation, displayId)
                    if (targetRoot == null) {
                        JSONObject()
                            .put("ok", true)
                            .put("hasRoot", false)
                            .put("packageName", "")
                            .put("windowId", -1)
                            .put("nodes", JSONArray())
                            .toString()
                    } else {
                        val nodesArr = JSONArray()
                        val bounds = Rect()
                        targetRoot.getBoundsInScreen(bounds)
                        collectNodesJsonDfs(targetRoot, nodesArr, depth = 0, path = IntArray(0))
                        JSONObject()
                            .put("ok", true)
                            .put("hasRoot", true)
                            .put("packageName", targetRoot.packageName?.toString().orEmpty())
                            .put("windowId", targetRoot.windowId)
                            .put("rootWidth", bounds.right.coerceAtLeast(1))
                            .put("rootHeight", bounds.bottom.coerceAtLeast(1))
                            .put("nodes", nodesArr)
                            .toString()
                    }
                }
            }
        } catch (error: Exception) {
            encodeFailureJson(error).toString()
        }

    override fun captureScreenJpeg(
        maxEdge: Int,
        quality: Int,
        physicalSize: IntArray,
        timeoutMillis: Long
    ): ByteArray =
        try {
            runMainOperation(timeoutMillis, "captureScreenJpeg") {
                withAutomation(
                    operation = "captureScreenJpeg",
                    canRetry = { it !is IllegalArgumentException }
                ) { automation ->
                    val bitmap = automation.takeScreenshot()
                        ?: error("Screen capture returned null (window may have FLAG_SECURE)")
                    try {
                        if (physicalSize.size >= 2) {
                            physicalSize[0] = bitmap.width
                            physicalSize[1] = bitmap.height
                        }
                        encodeScaledJpeg(bitmap, maxEdge.coerceIn(320, 1920), quality.coerceIn(40, 95))
                    } finally {
                        if (!bitmap.isRecycled) bitmap.recycle()
                    }
                }
            }
        } catch (error: Exception) {
            // Only a few exception types survive the Binder boundary; anything else would surface as an
            // opaque failure on the host and wrongly look like a dead service.
            throw toParcelableException(error)
        }

    override fun command(method: String, paramsJson: String, timeoutMillis: Long): String =
        try {
            val parsed = try {
                if (paramsJson.isBlank()) JSONObject() else JSONObject(paramsJson)
            } catch (e: JSONException) {
                throw IllegalArgumentException(e.message ?: "Invalid JSON parameters", e)
            }
            var repaired = false
            runMainOperation(timeoutMillis, method) {
                withAutomation(
                    operation = method,
                    canRetry = ::canRetryCommandAfterReconnect,
                    onRepaired = { repaired = true }
                ) { automation ->
                    FreefallPrimitives.run(automation, method, parsed)
                }
            }
            JSONObject().put("ok", true).put("repaired", repaired).toString()
        } catch (error: Exception) {
            encodeFailureJson(error).toString()
        }

    override fun openVirtualDisplay(
        leaseId: Long,
        width: Int,
        height: Int,
        densityDpi: Int,
        allowSharedWake: Boolean,
        timeoutMillis: Long
    ): Int {
        if (Build.VERSION.SDK_INT < 33) {
            throw IllegalStateException("Virtual display mode requires Android 13 (API 33) or later.")
        }
        return try {
            virtualOperation(timeoutMillis) {
                virtualLease.begin(leaseId)?.close()
                val created = ShizukuVirtualDisplayController.open(width, height, densityDpi, allowSharedWake, hostContext)
                if (!virtualLease.attach(leaseId, created)) {
                    created.close()
                    error("Virtual display startup was cancelled")
                }
                created.displayId
            }
        } catch (error: Exception) {
            closeVirtualDisplay(leaseId)
            throw toParcelableException(error)
        }
    }

    override fun closeVirtualDisplay(leaseId: Long) {
        if (Build.VERSION.SDK_INT < 33) return
        val identity = Binder.clearCallingIdentity()
        try {
            virtualLease.retire(leaseId)?.close()
        } catch (error: Exception) {
            Log.w(TAG, "closeVirtualDisplay($leaseId) failed", error)
        } finally {
            Binder.restoreCallingIdentity(identity)
        }
    }

    override fun isLeaseActive(leaseId: Long): Boolean =
        Build.VERSION.SDK_INT >= 33 && virtualLease.isActive(leaseId)

    override fun virtualCommand(
        leaseId: Long,
        method: String,
        paramsJson: String,
        timeoutMillis: Long
    ): String {
        if (Build.VERSION.SDK_INT < 33) {
            return encodeFailureJson(IllegalStateException("Virtual display mode requires Android 13 or later.")).toString()
        }
        return try {
            virtualOperation(timeoutMillis) {
                var usedAutomation = false
                try {
                    val parsed = if (paramsJson.isBlank()) JSONObject() else JSONObject(paramsJson)
                    virtualLease.acquire(leaseId).runCommand(method, parsed) {
                        if (!usedAutomation) {
                            usedAutomation = true
                            beginAutomationUse()
                        }
                        acquireAutomation()
                    }
                    JSONObject().put("ok", true).toString()
                } catch (error: Exception) {
                    encodeFailureJson(error).toString()
                } finally {
                    if (usedAutomation) endAutomationUse()
                }
            }
        } catch (error: Exception) {
            encodeFailureJson(error).toString()
        }
    }

    override fun captureVirtualJpeg(
        leaseId: Long,
        maxEdge: Int,
        quality: Int,
        physicalSize: IntArray,
        metadata: LongArray,
        timeoutMillis: Long
    ): ByteArray {
        if (Build.VERSION.SDK_INT < 33) {
            throw IllegalStateException("Virtual display mode requires Android 13 or later.")
        }
        return try {
            virtualOperation(timeoutMillis) {
                val bitmap = virtualLease.acquire(leaseId).captureFrame(timeoutMillis, metadata)
                try {
                    if (physicalSize.size >= 2) {
                        physicalSize[0] = bitmap.width
                        physicalSize[1] = bitmap.height
                    }
                    encodeScaledJpeg(bitmap, maxEdge.coerceIn(240, 1920), quality.coerceIn(35, 92))
                } finally {
                    if (!bitmap.isRecycled) bitmap.recycle()
                }
            }
        } catch (error: Exception) {
            throw toParcelableException(error)
        }
    }

    override fun launchOnDisplay(packageOrComponent: String, displayId: Int, timeoutMillis: Long): String =
        try {
            virtualOperation(timeoutMillis) {
                if (displayId > 0 && Build.VERSION.SDK_INT < 33) {
                    error("Virtual display launch requires Android 13 or later.")
                }
                val ok = launchPackageOrComponentOnDisplay(packageOrComponent, displayId)
                JSONObject().put("ok", ok).put("displayId", displayId).toString()
            }
        } catch (e: Exception) {
            encodeFailureJson(e).toString()
        }

    private fun resolveDisplayRoot(automation: UiAutomation, displayId: Int): AccessibilityNodeInfo? {
        if (displayId > 0) {
            val all = runCatching { automation.windowsOnAllDisplays }.getOrNull()
            val winList = all?.get(displayId).orEmpty()
            for (w in winList) {
                if (w.type == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY) continue
                if (w.type == AccessibilityWindowInfo.TYPE_APPLICATION) {
                    w.root?.let { return it }
                }
            }
            return winList.firstOrNull { it.root != null }?.root
        }
        val wins = runCatching { automation.windows }.getOrNull().orEmpty()
        for (w in wins) {
            if (w.type == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY) continue
            if (w.type == AccessibilityWindowInfo.TYPE_APPLICATION) {
                val r = w.root ?: continue
                return r
            }
        }
        return automation.rootInActiveWindow
    }

    private fun collectNodesJsonDfs(
        node: AccessibilityNodeInfo,
        out: JSONArray,
        depth: Int,
        path: IntArray,
        parentSig: String = "",
        siblingSig: String = ""
    ) {
        if (depth > 40 || out.length() >= 360) return
        if (Thread.currentThread().isInterrupted) throw IllegalStateException("dumpHierarchyJson was cancelled")
        val rect = Rect()
        node.getBoundsInScreen(rect)
        val cls = node.className?.toString().orEmpty()
        val vid = node.viewIdResourceName.orEmpty()
        val hint = node.hintText?.toString().orEmpty()

        val pathArr = JSONArray()
        for (p in path) pathArr.put(p)

        out.put(
            JSONObject()
                .put("cls", cls)
                .put("pkg", node.packageName?.toString().orEmpty())
                .put("txt", node.text?.toString().orEmpty())
                .put("desc", node.contentDescription?.toString().orEmpty())
                .put("hint", hint)
                .put("vid", vid)
                .put("l", rect.left)
                .put("t", rect.top)
                .put("r", rect.right)
                .put("b", rect.bottom)
                .put("clk", node.isClickable)
                .put("lclk", node.isLongClickable)
                .put("edt", node.isEditable)
                .put("scr", node.isScrollable)
                .put("chk", node.isCheckable)
                .put("chkd", node.isChecked)
                .put("sel", node.isSelected)
                .put("pwd", node.isPassword)
                .put("vis", node.isVisibleToUser)
                .put("ena", node.isEnabled)
                .put("path", pathArr)
                .put("psig", parentSig)
                .put("ssig", siblingSig)
        )

        val count = node.childCount
        val myParentSig = "$cls/$vid"
        var prevNeighborSig = ""
        for (i in 0 until count) {
            val child = node.getChild(i) ?: continue
            val childSig = if (child.isPassword) "" else {
                child.viewIdResourceName.orEmpty() + "/" + child.text?.toString().orEmpty().take(48)
            }
            val nextPath = IntArray(path.size + 1)
            System.arraycopy(path, 0, nextPath, 0, path.size)
            nextPath[path.size] = i
            collectNodesJsonDfs(child, out, depth + 1, nextPath, myParentSig, prevNeighborSig)
            prevNeighborSig = childSig
        }
    }

    private fun encodeScaledJpeg(src: Bitmap, maxEdge: Int, quality: Int): ByteArray {
        val longest = max(src.width, src.height).coerceAtLeast(1)
        val target = if (longest <= maxEdge) {
            src
        } else {
            val scale = maxEdge.toFloat() / longest.toFloat()
            val w = (src.width * scale).roundToInt().coerceAtLeast(1)
            val h = (src.height * scale).roundToInt().coerceAtLeast(1)
            Bitmap.createScaledBitmap(src, w, h, true)
        }
        return try {
            val out = ByteArrayOutputStream()
            target.compress(Bitmap.CompressFormat.JPEG, quality, out)
            out.toByteArray()
        } finally {
            if (target !== src && !target.isRecycled) target.recycle()
        }
    }

    /**
     * Main-display work is serialised on a single worker. When an operation overruns its deadline the
     * worker is abandoned (a fresh one replaces it) and the UiAutomation connection is recycled, so later
     * calls are not queued behind a stuck accessibility query forever.
     */
    private fun <T> runMainOperation(timeoutMillis: Long, operation: String, block: () -> T): T {
        checkPrivilegedUid()
        require(timeoutMillis in 1..MAX_TIMEOUT_MILLIS) { "Invalid timeout" }
        val executor = mainExecutor
        val future = try {
            executor.submit(Callable { block() })
        } catch (e: RejectedExecutionException) {
            throw IllegalStateException("Device control worker is restarting, retry shortly", e)
        }
        try {
            return future.get(timeoutMillis, TimeUnit.MILLISECONDS)
        } catch (error: ExecutionException) {
            throw unwrapExecution(error)
        } catch (error: TimeoutException) {
            future.cancel(true)
            Log.w(TAG, "$operation exceeded $timeoutMillis ms; recycling automation worker")
            synchronized(mainExecutorLock) {
                if (mainExecutor === executor) {
                    mainExecutor = newMainExecutor()
                    executor.shutdownNow()
                }
            }
            synchronized(automationLock) { releaseAutomation() }
            throw IllegalStateException("$operation timed out after $timeoutMillis ms", error)
        } catch (error: InterruptedException) {
            future.cancel(true)
            Thread.currentThread().interrupt()
            throw IllegalStateException("$operation was interrupted", error)
        }
    }

    private fun <T> virtualOperation(timeoutMillis: Long, block: () -> T): T {
        checkPrivilegedUid()
        require(timeoutMillis in 1..MAX_TIMEOUT_MILLIS) { "Invalid timeout" }
        val task = try {
            operations.submit<T> { block() }
        } catch (error: RejectedExecutionException) {
            throw IllegalStateException("Virtual display is busy, retry shortly", error)
        }
        return try {
            task.get(timeoutMillis, TimeUnit.MILLISECONDS)
        } catch (error: ExecutionException) {
            throw unwrapExecution(error)
        } catch (error: TimeoutException) {
            task.cancel(true)
            throw IllegalStateException("Virtual display operation timed out.", error)
        } catch (error: InterruptedException) {
            task.cancel(true)
            Thread.currentThread().interrupt()
            throw IllegalStateException("Virtual display operation cancelled.", error)
        }
    }

    /** Runs on a worker thread; never on a Binder thread, so no calling identity needs clearing. */
    private fun <T> withAutomation(
        operation: String,
        canRetry: (Exception) -> Boolean,
        onRepaired: () -> Unit = {},
        block: (UiAutomation) -> T
    ): T {
        beginAutomationUse()
        try {
            var attempt = 0
            while (true) {
                val automation = acquireAutomation()
                try {
                    return block(automation).also {
                        if (attempt > 0) {
                            Log.i(TAG, "Recovered $operation after UiAutomation reconnect")
                            onRepaired()
                        }
                    }
                } catch (error: Exception) {
                    if (shouldReleaseAutomation(error)) synchronized(automationLock) { releaseAutomation() }
                    if (attempt == 0 && canRetry(error) && !Thread.currentThread().isInterrupted) {
                        attempt++
                        Log.w(TAG, "Retrying $operation after UiAutomation reconnect (${error.message})")
                        continue
                    }
                    throw error
                }
            }
        } finally {
            endAutomationUse()
        }
    }

    private fun beginAutomationUse() = synchronized(automationLock) {
        automationUsers++
        pendingRelease?.cancel(false)
        pendingRelease = null
    }

    private fun endAutomationUse() = synchronized(automationLock) {
        automationUsers = (automationUsers - 1).coerceAtLeast(0)
        if (automationUsers == 0) {
            pendingRelease?.cancel(false)
            pendingRelease = runCatching {
                reaper.schedule({
                    synchronized(automationLock) { if (automationUsers == 0) releaseAutomation() }
                }, IDLE_MILLIS, TimeUnit.MILLISECONDS)
            }.getOrNull()
        }
    }

    private fun acquireAutomation(): UiAutomation = synchronized(automationLock) {
        (connection ?: openAutomation().also { connection = it }).automation
    }

    private fun openAutomation(): AutomationConnection {
        val thread = HandlerThread("e2core-shizuku-automation")
        thread.start()
        return try {
            AutomationConnection(thread, connectUiAutomation(thread.looper))
        } catch (error: Exception) {
            thread.quitSafely()
            throw error
        }
    }

    /** Caller must hold [automationLock]. */
    private fun releaseAutomation() {
        val current = connection ?: return
        connection = null
        runCatching { UiAutomation::class.java.getMethod("disconnect").invoke(current.automation) }
            .onFailure { Log.w(TAG, "UiAutomation disconnect warning", it) }
        current.thread.quitSafely()
    }

    private fun connectUiAutomation(looper: Looper): UiAutomation {
        val connectionType = Class.forName("android.app.IUiAutomationConnection")
        val uiConn = Class.forName("android.app.UiAutomationConnection").getConstructor().newInstance()
        val automation = UiAutomation::class.java
            .getConstructor(Looper::class.java, connectionType)
            .newInstance(looper, uiConn)
        try {
            UiAutomation::class.java
                .getMethod("connect", Int::class.javaPrimitiveType)
                .invoke(automation, FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        } catch (error: InvocationTargetException) {
            val cause = error.targetException
            val detail = cause.message.orEmpty()
            val hint = when {
                detail.contains("already registered", ignoreCase = true) ->
                    " (another UiAutomation client such as uiautomator or another automation app is connected)"
                detail.contains("timeout", ignoreCase = true) || cause.cause is TimeoutException ->
                    " (the system accessibility manager did not answer; try again or restart Shizuku)"
                else -> ""
            }
            throw IllegalStateException("UiAutomation connect failed: ${detail.ifBlank { cause.javaClass.simpleName }}$hint", cause)
        }
        automation.serviceInfo = automation.serviceInfo.apply {
            flags = flags or
                AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or
                AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or
                AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS
        }
        return automation
    }

    companion object {
        private const val TAG = "E2ShizukuDeviceService"
        private const val SHELL_UID = 2000
        private const val ROOT_UID = 0
        private const val MAX_TIMEOUT_MILLIS = 30_000L
        private const val IDLE_MILLIS = 20_000L
        private const val FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES = 0x1
        private const val MAX_VIRTUAL_WORKERS = 4
        private const val VIRTUAL_QUEUE_CAPACITY = 16

        private fun namedThreads(name: String) = ThreadFactory { runnable ->
            Thread(runnable, name).apply { isDaemon = true }
        }

        private fun newMainExecutor(): ExecutorService =
            Executors.newSingleThreadExecutor(namedThreads("e2core-shizuku-main"))

        /** Shizuku started via wireless debugging / ADB runs as shell; Sui or root-mode Shizuku runs as root. */
        private fun checkPrivilegedUid() {
            val uid = Process.myUid()
            require(uid == SHELL_UID || uid == ROOT_UID) {
                "Device control must run as Android shell (UID 2000) or root (UID 0), current UID $uid"
            }
        }

        private fun unwrapExecution(error: ExecutionException): Exception =
            when (val cause = error.cause) {
                is Exception -> cause
                null -> IllegalStateException(error.message ?: "Operation failed", error)
                else -> IllegalStateException(cause.message ?: cause.javaClass.simpleName, cause)
            }

        /** Converts an exception into one of the RuntimeException types that `Parcel.writeException` supports. */
        internal fun toParcelableException(error: Exception): RuntimeException = when (error) {
            is SecurityException,
            is IllegalArgumentException,
            is IllegalStateException,
            is UnsupportedOperationException,
            is NullPointerException -> error
            else -> IllegalStateException(
                error.message?.trim()?.takeIf { it.isNotEmpty() }?.take(300) ?: error.javaClass.simpleName,
                error
            )
        }

        internal fun isInvalidCommandError(error: Exception): Boolean =
            error is IllegalArgumentException || error is NoSuchElementException || error is JSONException

        internal fun shouldReleaseAutomation(error: Exception): Boolean = when {
            error is FreefallPrimitives.Failure -> error.recoverable
            isInvalidCommandError(error) -> false
            else -> true
        }

        internal fun canRetryCommandAfterReconnect(error: Exception): Boolean = when {
            error is FreefallPrimitives.Failure -> !error.dispatched && error.recoverable
            isInvalidCommandError(error) -> false
            else -> true
        }

        internal fun encodeFailureJson(error: Exception, maxChars: Int = 300): JSONObject {
            val dispatched = (error as? FreefallPrimitives.Failure)?.dispatched ?: false
            val recoverable = when {
                error is FreefallPrimitives.Failure -> error.recoverable
                isInvalidCommandError(error) -> false
                else -> true
            }
            val detail = error.message?.trim()?.takeIf { it.isNotEmpty() } ?: error.javaClass.simpleName
            return JSONObject()
                .put("ok", false)
                .put("detail", detail.take(maxChars))
                .put("dispatched", dispatched)
                .put("recoverable", recoverable)
        }

        internal fun launchPackageOrComponentOnDisplay(target: String, displayId: Int): Boolean {
            val clean = target.trim()
            require(clean.matches(Regex("[a-zA-Z0-9_./]{2,160}"))) { "Invalid package or component: $clean" }
            require(displayId >= 0) { "Invalid displayId" }
            val targetArgs = when {
                '/' in clean -> listOf("-n", clean)
                clean == "com.android.settings" -> listOf("-a", "android.settings.SETTINGS")
                else -> {
                    val component = resolveLauncherComponent(clean)
                    if (component != null) {
                        listOf("-n", component)
                    } else {
                        listOf(
                            "-a", "android.intent.action.MAIN",
                            "-c", "android.intent.category.LAUNCHER",
                            "-p", clean
                        )
                    }
                }
            }

            if (displayId > 0) {
                // On offscreen VirtualDisplay: pass NEW_TASK + MULTIPLE_TASK first so an existing main-display
                // task does not steal the launch onto Display 0; if Android still reports reusing an existing task,
                // force-restart onto the virtual display via --activity-clear-task.
                val firstTry = execCommandWithOutput(
                    listOf("am", "start", "--display", displayId.toString(), "--windowingMode", "1", "--activity-new-task", "--activity-multiple-task") + targetArgs
                ).let { res ->
                    if (!res.first && res.second.contains("Unknown option", ignoreCase = true)) {
                        execCommandWithOutput(
                            listOf("am", "start", "--display", displayId.toString(), "--activity-new-task", "--activity-multiple-task") + targetArgs
                        )
                    } else res
                }

                val hijackedToExistingTask = firstTry.second.contains("brought to the front", ignoreCase = true) ||
                    firstTry.second.contains("Activity not started", ignoreCase = true)
                if (firstTry.first && !hijackedToExistingTask) {
                    return true
                }
                val clearTaskTry = execCommandWithOutput(
                    listOf("am", "start", "--display", displayId.toString(), "--activity-new-task", "--activity-clear-task") + targetArgs
                )
                if (clearTaskTry.first) return true
                return execSafeCommand(listOf("am", "start", "--display", displayId.toString()) + targetArgs)
            }

            val launched = execSafeCommand(listOf("am", "start") + targetArgs)
            // `monkey` is slow and disabled on some ROMs; keep it only as the last main-display resort.
            return launched || ('/' !in clean && clean != "com.android.settings" &&
                execSafeCommand(listOf("monkey", "-p", clean, "-c", "android.intent.category.LAUNCHER", "1")))
        }

        private fun resolveLauncherComponent(pkg: String): String? = runCatching {
            val process = ProcessBuilder(
                "cmd", "package", "resolve-activity", "--brief",
                "-a", "android.intent.action.MAIN",
                "-c", "android.intent.category.LAUNCHER",
                pkg
            ).redirectErrorStream(true).start()
            try {
                if (!process.waitFor(2, TimeUnit.SECONDS)) return@runCatching null
                process.inputStream.bufferedReader().readText()
                    .lines()
                    .map { it.trim() }
                    .lastOrNull { '/' in it && !it.startsWith("priority=") }
                    ?.takeIf { it.matches(Regex("[a-zA-Z0-9_./]{3,180}")) }
            } finally {
                if (process.isAlive) process.destroyForcibly()
            }
        }.getOrNull()

        /** `am start` may exit 0 while printing "Error: ..."; treat that as a failure too. */
        private fun execCommandWithOutput(argv: List<String>): Pair<Boolean, String> = runCatching {
            val process = ProcessBuilder(argv)
                .redirectErrorStream(true)
                .start()
            try {
                if (!process.waitFor(4, TimeUnit.SECONDS)) return@runCatching false to "timeout"
                val output = process.inputStream.bufferedReader().readText()
                val ok = process.exitValue() == 0 &&
                    !output.contains("Error:", ignoreCase = false) &&
                    !output.contains("SecurityException", ignoreCase = true)
                ok to output
            } finally {
                if (process.isAlive) process.destroyForcibly()
            }
        }.getOrDefault(false to "exception")

        private fun execSafeCommand(argv: List<String>): Boolean = execCommandWithOutput(argv).first
    }
}
