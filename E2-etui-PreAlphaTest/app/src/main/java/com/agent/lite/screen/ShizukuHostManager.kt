package com.agent.lite.screen

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Build
import android.os.DeadObjectException
import android.os.IBinder
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import rikka.shizuku.Shizuku
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

enum class ShizukuAccessState {
    ALLOWED,
    PERMISSION_REQUIRED,
    PERMISSION_DENIED,
    SERVER_STOPPED,
    NOT_INSTALLED,
    PRE_V11,
    UNSUPPORTED_SDK
}

/**
 * @param inputUncertain the call may have reached the device (a gesture/key may have been delivered) before it failed.
 * @param serviceLost the privileged UserService itself is unreachable (bind timeout, process death, hung call),
 *   as opposed to the service answering with a normal operation error.
 */
class ShizukuUnavailableException(
    message: String,
    val inputUncertain: Boolean = false,
    val serviceLost: Boolean = true,
    cause: Throwable? = null
) : Exception(message, cause)

internal interface ShizukuBridge {
    fun addListeners(
        onPermissionResult: (requestCode: Int, granted: Boolean) -> Unit,
        onBinderDead: () -> Unit,
        onBinderReceived: () -> Unit
    )
    fun isSupportedSdk(): Boolean = Build.VERSION.SDK_INT >= 30
    fun isInstalled(): Boolean
    fun openApp(): Boolean
    fun isPreV11(): Boolean
    fun pingBinder(): Boolean
    fun permissionGranted(): Boolean
    fun requestPermission(requestCode: Int)
    fun bindUserService(connection: ServiceConnection)
    fun unbindUserService(connection: ServiceConnection, remove: Boolean = false)
    fun isServiceAlive(service: IE2DeviceControl): Boolean = service.asBinder().isBinderAlive
}

private class AndroidShizukuBridge(
    private val appContext: Context
) : ShizukuBridge {

    private val serviceArgs by lazy {
        Shizuku.UserServiceArgs(ComponentName(appContext.packageName, ShizukuDeviceService::class.java.name))
            .daemon(false)
            .processNameSuffix("e2_device_control")
            .tag("e2core-device-control")
            .version(resolveServiceVersion())
    }

    /**
     * Shizuku reuses a running UserService whose version matches. Deriving the version from the installed
     * APK (versionCode + install time) guarantees a reinstalled build never talks to a stale service process.
     */
    private fun resolveServiceVersion(): Int = runCatching {
        val info = appContext.packageManager.getPackageInfo(appContext.packageName, 0)
        val code = if (Build.VERSION.SDK_INT >= 28) {
            info.longVersionCode
        } else {
            @Suppress("DEPRECATION")
            info.versionCode.toLong()
        }
        ((code * 1_000_003L + info.lastUpdateTime / 1_000L) and 0x7FFF_FFFFL).toInt().coerceAtLeast(1)
    }.getOrDefault(1)

    private var permListener: Shizuku.OnRequestPermissionResultListener? = null
    private var deadListener: Shizuku.OnBinderDeadListener? = null
    private var recvListener: Shizuku.OnBinderReceivedListener? = null

    override fun addListeners(
        onPermissionResult: (requestCode: Int, granted: Boolean) -> Unit,
        onBinderDead: () -> Unit,
        onBinderReceived: () -> Unit
    ) {
        runCatching {
            permListener = Shizuku.OnRequestPermissionResultListener { reqCode, res ->
                onPermissionResult(reqCode, res == PackageManager.PERMISSION_GRANTED)
            }
            deadListener = Shizuku.OnBinderDeadListener { onBinderDead() }
            recvListener = Shizuku.OnBinderReceivedListener { onBinderReceived() }
            Shizuku.addRequestPermissionResultListener(permListener!!)
            Shizuku.addBinderDeadListener(deadListener!!)
            Shizuku.addBinderReceivedListenerSticky(recvListener!!)
        }
    }

    override fun isInstalled(): Boolean =
        try {
            appContext.packageManager.getApplicationInfo(SHIZUKU_PACKAGE, 0)
            true
        } catch (_: PackageManager.NameNotFoundException) {
            false
        }

    override fun openApp(): Boolean {
        val intent = appContext.packageManager.getLaunchIntentForPackage(SHIZUKU_PACKAGE)
            ?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ?: return false
        return runCatching {
            appContext.startActivity(intent)
            true
        }.getOrDefault(false)
    }

    override fun isPreV11(): Boolean = runCatching { Shizuku.isPreV11() }.getOrDefault(false)
    override fun pingBinder(): Boolean = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
    override fun permissionGranted(): Boolean =
        runCatching { Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED }.getOrDefault(false)

    override fun requestPermission(requestCode: Int) {
        runCatching { Shizuku.requestPermission(requestCode) }
    }

    override fun bindUserService(connection: ServiceConnection) {
        Shizuku.bindUserService(serviceArgs, connection)
    }

    override fun unbindUserService(connection: ServiceConnection, remove: Boolean) {
        runCatching { Shizuku.unbindUserService(serviceArgs, connection, remove) }
            .onFailure { Log.w("E2ShizukuHost", "unbindUserService(remove=$remove) failed: ${it.message}") }
    }

    companion object {
        const val SHIZUKU_PACKAGE = "moe.shizuku.privileged.api"
    }
}

/**
 * Host-side Shizuku Binder lifecycle, permission negotiation, UserService auto-recovery,
 * and VirtualDisplay lease coordinator adapted from Freefall's `ShizukuControlHost`.
 *
 * Threading contract: Shizuku always delivers `onServiceConnected` through the **main looper**.
 * Callers must therefore never block the main thread (e.g. `runBlocking`) while a call may need to bind,
 * otherwise binding can only end in a timeout.
 */
class ShizukuHostManager internal constructor(
    private val bridge: ShizukuBridge,
    private val mainDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val bindTimeoutMillis: Long = DEFAULT_BIND_TIMEOUT_MILLIS,
    private val clockMillis: () -> Long = SystemClock::elapsedRealtime,
    private val callGraceMillis: Long = DEFAULT_CALL_GRACE_MILLIS
) {
    constructor(context: Context) : this(
        bridge = AndroidShizukuBridge(context.applicationContext)
    )

    private val bindMutex = Mutex()
    private val leaseCounter = AtomicLong(1L)
    private val callExecutor: ExecutorService = Executors.newCachedThreadPool { runnable ->
        Thread(runnable, "e2core-shizuku-call").apply { isDaemon = true }
    }

    @Volatile
    private var service: IE2DeviceControl? = null
    @Volatile
    private var connection: ServiceConnection? = null
    @Volatile
    private var pendingBinding: CompletableDeferred<IE2DeviceControl>? = null
    private var pendingPermission: CompletableDeferred<Boolean>? = null
    @Volatile
    private var permissionDenied = false
    @Volatile
    private var lastRestartMillis: Long? = null
    @Volatile
    private var lastFailureMillis: Long? = null
    @Volatile
    private var lastFailureReason: String = ""

    private val _accessStateFlow = MutableStateFlow(computeAccessStateSync())
    val accessStateFlow: StateFlow<ShizukuAccessState> = _accessStateFlow.asStateFlow()

    init {
        bridge.addListeners(
            onPermissionResult = { reqCode, granted ->
                if (reqCode == PERMISSION_REQ_CODE) {
                    permissionDenied = !granted
                    pendingPermission?.complete(granted)
                    refreshState()
                }
            },
            onBinderDead = {
                connection = null
                service = null
                pendingPermission?.complete(false)
                pendingBinding?.completeExceptionally(ShizukuUnavailableException("Shizuku server stopped"))
                markFailure("Shizuku server stopped")
                refreshState()
            },
            onBinderReceived = {
                refreshState()
            }
        )
        refreshState()
    }

    fun computeAccessStateSync(): ShizukuAccessState {
        if (!bridge.isSupportedSdk()) return ShizukuAccessState.UNSUPPORTED_SDK
        if (!bridge.pingBinder()) {
            return if (bridge.isInstalled()) ShizukuAccessState.SERVER_STOPPED else ShizukuAccessState.NOT_INSTALLED
        }
        if (bridge.isPreV11()) return ShizukuAccessState.PRE_V11
        return if (bridge.permissionGranted()) {
            ShizukuAccessState.ALLOWED
        } else if (permissionDenied) {
            ShizukuAccessState.PERMISSION_DENIED
        } else {
            ShizukuAccessState.PERMISSION_REQUIRED
        }
    }

    fun refreshState(): ShizukuAccessState {
        val next = computeAccessStateSync()
        _accessStateFlow.value = next
        return next
    }

    /** Shizuku is running and E2 Core holds its permission (says nothing about the UserService health). */
    fun isReady(): Boolean = refreshState() == ShizukuAccessState.ALLOWED

    /**
     * [isReady] and the UserService has not failed recently. Drivers use this to temporarily prefer the
     * Accessibility fallback after a bind timeout / service death instead of failing every call.
     */
    fun isUsable(): Boolean {
        if (!isReady()) return false
        val failedAt = lastFailureMillis ?: return true
        return clockMillis() - failedAt >= FAILURE_COOLDOWN_MILLIS
    }

    fun lastFailureReason(): String = lastFailureReason

    fun supportsVirtualDisplay(): Boolean = Build.VERSION.SDK_INT >= 33 && isReady()

    fun openShizukuApp(): Boolean = bridge.openApp()

    suspend fun requestPermissionInteractive(): ShizukuAccessState = withContext(mainDispatcher) {
        val cur = refreshState()
        if (cur == ShizukuAccessState.ALLOWED) return@withContext cur
        if (cur != ShizukuAccessState.PERMISSION_REQUIRED && cur != ShizukuAccessState.PERMISSION_DENIED) {
            return@withContext cur
        }
        val deferred = CompletableDeferred<Boolean>()
        pendingPermission = deferred
        bridge.requestPermission(PERMISSION_REQ_CODE)
        withTimeoutOrNull(25_000L) { deferred.await() }
        pendingPermission = null
        refreshState()
    }

    suspend fun requireService(): IE2DeviceControl = bindMutex.withLock {
        val st = refreshState()
        if (st != ShizukuAccessState.ALLOWED) {
            throw ShizukuUnavailableException("Shizuku unavailable: $st")
        }
        val existing = service
        if (existing != null && isAlive(existing)) {
            return@withLock existing
        }
        service = null
        connection?.let { old -> bridge.unbindUserService(old, false) }
        connection = null

        val waiter = CompletableDeferred<IE2DeviceControl>()
        pendingBinding = waiter
        val conn = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                if (binder == null) {
                    waiter.completeExceptionally(ShizukuUnavailableException("Shizuku UserService returned a null binder"))
                    return
                }
                val stub = IE2DeviceControl.Stub.asInterface(binder)
                // Late callbacks from an abandoned (timed-out) attempt must not overwrite the current service.
                if (connection === this) service = stub
                waiter.complete(stub)
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                if (connection === this && service != null) {
                    service = null
                    refreshState()
                }
            }
        }
        connection = conn

        // Probe whether the main looper is responsive while we wait: Shizuku posts onServiceConnected there.
        val mainProbe = CompletableDeferred<Unit>()
        val started = clockMillis()
        try {
            withContext(mainDispatcher) { bridge.bindUserService(conn) }
        } catch (e: CancellationException) {
            connection = null
            pendingBinding = null
            throw e
        } catch (e: Exception) {
            connection = null
            pendingBinding = null
            val reason = "Failed to request Shizuku UserService: ${e.message ?: e.javaClass.simpleName}"
            markFailure(reason)
            throw ShizukuUnavailableException(reason, cause = e)
        }
        CoroutineScope(mainDispatcher).launch { mainProbe.complete(Unit) }

        val bound = try {
            withTimeoutOrNull(bindTimeoutMillis) { waiter.await() }
        } catch (e: CancellationException) {
            connection = null
            pendingBinding = null
            bridge.unbindUserService(conn, false)
            throw e
        } catch (e: Exception) {
            connection = null
            pendingBinding = null
            bridge.unbindUserService(conn, false)
            val reason = e.message ?: "Shizuku UserService binding failed"
            markFailure(reason)
            throw (e as? ShizukuUnavailableException) ?: ShizukuUnavailableException(reason, cause = e)
        }
        pendingBinding = null

        if (bound == null) {
            connection = null
            // Kill any half-started UserService so the next attempt starts from a clean process.
            runCatching { withContext(mainDispatcher) { bridge.unbindUserService(conn, true) } }
            val mainBlocked = !mainProbe.isCompleted
            val hint = if (mainBlocked) {
                "main thread was blocked, so Shizuku could not deliver the connection"
            } else {
                "UserService process did not report back; check logcat tags E2ShizukuDeviceService / ShizukuServer"
            }
            val reason = "Timed out binding Shizuku UserService after $bindTimeoutMillis ms ($hint)"
            Log.e(TAG, reason)
            markFailure(reason)
            throw ShizukuUnavailableException(reason)
        }

        Log.i(TAG, "Shizuku UserService bound in ${clockMillis() - started} ms")
        clearFailure()
        bound
    }

    private suspend fun <T> withServiceRecovery(
        allowRetryOnDeadBinder: Boolean,
        callTimeoutMillis: Long,
        block: (IE2DeviceControl) -> T
    ): T = withContext(ioDispatcher) {
        val first = requireService()
        try {
            invokeWithDeadline(first, callTimeoutMillis, sideEffect = !allowRetryOnDeadBinder, block)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (!isDeadBinderFailure(e, first)) throw asShizukuFailure(e)
            dropService(first, kill = false)
            markFailure("Shizuku UserService died: ${e.message ?: e.javaClass.simpleName}")
            if (!allowRetryOnDeadBinder) {
                throw ShizukuUnavailableException(
                    "Shizuku UserService died during the call; the action result is unknown",
                    inputUncertain = true,
                    cause = e
                )
            }
            val lastRestart = lastRestartMillis
            if (lastRestart != null && clockMillis() - lastRestart < RESTART_THROTTLE_MILLIS) {
                throw ShizukuUnavailableException("Shizuku UserService keeps dying; please restart Shizuku", cause = e)
            }
            lastRestartMillis = clockMillis()
            Log.w(TAG, "Shizuku UserService died (${e.message}), rebinding once")
            delay(180L)
            val repaired = requireService()
            try {
                invokeWithDeadline(repaired, callTimeoutMillis, sideEffect = false, block)
            } catch (e2: CancellationException) {
                throw e2
            } catch (e2: Exception) {
                if (isDeadBinderFailure(e2, repaired)) {
                    dropService(repaired, kill = false)
                    markFailure("Shizuku UserService died again: ${e2.message}")
                    throw ShizukuUnavailableException("Shizuku UserService died again after restart", cause = e2)
                }
                throw asShizukuFailure(e2)
            }
        }
    }

    /**
     * Binder calls are blocking and cannot be cancelled. Run them on a dedicated thread and give up after the
     * service-side timeout plus a grace period; a hung service is then killed, which also releases the stuck thread.
     */
    private suspend fun <T> invokeWithDeadline(
        svc: IE2DeviceControl,
        timeoutMillis: Long,
        sideEffect: Boolean,
        block: (IE2DeviceControl) -> T
    ): T {
        val result = CompletableDeferred<T>()
        callExecutor.execute {
            try {
                result.complete(block(svc))
            } catch (t: Throwable) {
                result.completeExceptionally(t)
            }
        }
        val deadline = timeoutMillis.coerceAtLeast(1L) + callGraceMillis
        val outcome = withTimeoutOrNull(deadline) { Result.success(result.await()) }
        if (outcome != null) return outcome.getOrThrow()
        val reason = "Shizuku call did not return within $deadline ms; the UserService was restarted"
        Log.e(TAG, reason)
        dropService(svc, kill = true)
        markFailure(reason)
        throw ShizukuUnavailableException(reason, inputUncertain = sideEffect)
    }

    private suspend fun dropService(svc: IE2DeviceControl, kill: Boolean) {
        withContext(NonCancellable) {
            bindMutex.withLock {
                if (service === svc || service == null) {
                    val conn = connection
                    service = null
                    connection = null
                    if (conn != null) bridge.unbindUserService(conn, kill)
                }
            }
        }
    }

    private fun isAlive(svc: IE2DeviceControl): Boolean =
        runCatching { bridge.isServiceAlive(svc) }.getOrDefault(false)

    private fun isDeadBinderFailure(error: Exception, svc: IE2DeviceControl): Boolean =
        error is DeadObjectException || (error !is ShizukuUnavailableException && !isAlive(svc))

    private fun asShizukuFailure(error: Exception): ShizukuUnavailableException =
        error as? ShizukuUnavailableException
            ?: ShizukuUnavailableException(
                error.message?.takeIf { it.isNotBlank() } ?: error.javaClass.simpleName,
                serviceLost = false,
                cause = error
            )

    private fun markFailure(reason: String) {
        lastFailureMillis = clockMillis()
        lastFailureReason = reason
    }

    private fun clearFailure() {
        lastFailureMillis = null
        lastFailureReason = ""
    }

    suspend fun dumpHierarchyJson(displayId: Int = 0, timeoutMs: Long = 5_000L): JSONObject =
        withServiceRecovery(allowRetryOnDeadBinder = true, callTimeoutMillis = timeoutMs) { svc ->
            JSONObject(svc.dumpHierarchyJson(displayId, timeoutMs))
        }

    suspend fun captureMainScreenJpeg(maxEdge: Int = 1080, quality: Int = 78): Pair<ByteArray, Pair<Int, Int>> =
        withServiceRecovery(allowRetryOnDeadBinder = true, callTimeoutMillis = 6_000L) { svc ->
            val size = IntArray(2)
            val bytes = svc.captureScreenJpeg(maxEdge, quality, size, 6_000L)
            bytes to (size[0] to size[1])
        }

    suspend fun runMainCommand(method: String, params: JSONObject, timeoutMs: Long = 8_000L): JSONObject =
        withServiceRecovery(allowRetryOnDeadBinder = false, callTimeoutMillis = timeoutMs) { svc ->
            JSONObject(svc.command(method, params.toString(), timeoutMs))
        }

    data class VirtualSessionHandle(
        val leaseId: Long,
        val displayId: Int,
        val width: Int,
        val height: Int
    )

    suspend fun openVirtualSession(
        width: Int = 1080,
        height: Int = 2280,
        densityDpi: Int = 420,
        allowSharedWake: Boolean = true
    ): VirtualSessionHandle {
        val leaseId = leaseCounter.getAndIncrement()
        val displayId = withServiceRecovery(allowRetryOnDeadBinder = true, callTimeoutMillis = 10_000L) { svc ->
            svc.openVirtualDisplay(leaseId, width, height, densityDpi, allowSharedWake, 10_000L)
        }
        return VirtualSessionHandle(leaseId, displayId, width, height)
    }

    /**
     * Always runs to completion, even from a cancelled coroutine's `finally`, so displays are not left
     * alive until the idle reaper. If the service process is gone, its displays died with it.
     */
    suspend fun closeVirtualSession(leaseId: Long) {
        if (leaseId <= 0L) return
        withContext(ioDispatcher + NonCancellable) {
            val svc = service?.takeIf { isAlive(it) } ?: return@withContext
            try {
                invokeWithDeadline(svc, 3_000L, sideEffect = false) { it.closeVirtualDisplay(leaseId) }
            } catch (e: Exception) {
                Log.w(TAG, "closeVirtualSession($leaseId) failed: ${e.message}")
            }
        }
    }

    suspend fun isVirtualLeaseActive(leaseId: Long): Boolean =
        withServiceRecovery(allowRetryOnDeadBinder = false, callTimeoutMillis = 2_000L) { svc ->
            svc.isLeaseActive(leaseId)
        }

    suspend fun runVirtualCommand(leaseId: Long, method: String, params: JSONObject, timeoutMs: Long = 8_000L): JSONObject =
        withServiceRecovery(allowRetryOnDeadBinder = false, callTimeoutMillis = timeoutMs) { svc ->
            JSONObject(svc.virtualCommand(leaseId, method, params.toString(), timeoutMs))
        }

    suspend fun captureVirtualJpeg(leaseId: Long, maxEdge: Int = 960, quality: Int = 75): Pair<ByteArray, Pair<Int, Int>> =
        withServiceRecovery(allowRetryOnDeadBinder = false, callTimeoutMillis = 5_000L) { svc ->
            val size = IntArray(2)
            val meta = LongArray(4)
            val bytes = svc.captureVirtualJpeg(leaseId, maxEdge, quality, size, meta, 5_000L)
            bytes to (size[0] to size[1])
        }

    suspend fun launchOnDisplay(packageOrComponent: String, displayId: Int): Boolean =
        withServiceRecovery(allowRetryOnDeadBinder = true, callTimeoutMillis = 6_000L) { svc ->
            JSONObject(svc.launchOnDisplay(packageOrComponent, displayId, 6_000L)).optBoolean("ok", false)
        }

    companion object {
        private const val TAG = "E2ShizukuHost"
        private const val PERMISSION_REQ_CODE = 52_108

        /** Cold-starting the UserService spawns app_process and loads the whole APK; 5 s was too tight. */
        const val DEFAULT_BIND_TIMEOUT_MILLIS = 15_000L
        const val DEFAULT_CALL_GRACE_MILLIS = 3_000L
        const val FAILURE_COOLDOWN_MILLIS = 20_000L
        private const val RESTART_THROTTLE_MILLIS = 2_500L

        @Volatile
        private var shared: ShizukuHostManager? = null

        fun getShared(context: Context): ShizukuHostManager {
            return shared ?: synchronized(this) {
                shared ?: ShizukuHostManager(context.applicationContext).also { shared = it }
            }
        }
    }
}
