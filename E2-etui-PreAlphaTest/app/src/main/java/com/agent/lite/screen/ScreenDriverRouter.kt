package com.agent.lite.screen

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Rect
import android.os.SystemClock
import android.util.Base64
import android.util.Log
import android.view.KeyEvent
import com.agent.lite.AppSettings
import com.agent.lite.AppStorage
import com.agent.lite.E2AccessibilityService
import com.agent.lite.E2FloatingOverlay
import com.agent.lite.IndexedUiNode
import com.agent.lite.RawUiNodeData
import com.agent.lite.ScreenObservation
import com.agent.lite.ScreenSnapshotResult
import com.agent.lite.ScreenTreeExtractor
import com.e2core.contracts.model.Status
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs

enum class ScreenDriverMode {
    AUTO,
    SHIZUKU_MAIN,
    SHIZUKU_VIRTUAL,
    ACCESSIBILITY,
    PORTAL
}

enum class ActiveDriverTier {
    SHIZUKU_VIRTUAL,
    SHIZUKU_MAIN,
    ACCESSIBILITY,
    PORTAL,
    NONE
}

data class CapturedFrameResult(
    val jpegBytes: ByteArray,
    val width: Int,
    val height: Int,
    val displayId: Int,
    val dHash: Long,
    val hammingDiff: Int,
    val visualChanged: Boolean,
    val savedFile: File?
)

/**
 * 3-Tier Adaptive Screen Automation Router inspired by Freefall:
 * - Tier 1 (`SHIZUKU_VIRTUAL`, Android 13+): Offscreen headless VirtualDisplay for background E2Bot tasks (zero main-screen hijack).
 * - Tier 2 (`SHIZUKU_MAIN`, Android 11+): UID 2000/0 Shizuku `UiAutomation` + 16ms frame-stepped `MotionEvent`/`KeyEvent` injection (never killed by OEM Accessibility battery rules).
 * - Tier 3 (`ACCESSIBILITY` / `PORTAL`): Automatic seamless fallback to `E2AccessibilityService` or loopback `127.0.0.1` Portal HTTP server.
 *
 * Preserves 100% of E2 Core's `ScreenTreeExtractor` password/payment safety fuses and `ScreenObservation` structural grounding across every tier.
 */
class ScreenDriverRouter(
    private val appContext: Context,
    val shizukuHost: ShizukuHostManager = ShizukuHostManager.getShared(appContext),
    private val portalDriver: PortalDriver = PortalDriver(),
    private val settingsProvider: () -> AppSettings = { AppStorage.getShared(appContext).loadSettings() }
) {
    // Per-display cached node index (`displayId == 0` for main screen, `> 0` for virtual displays)
    private val displayNodeCaches = ConcurrentHashMap<Int, ConcurrentHashMap<Int, IndexedUiNode>>()
    // Per-display last known foreground package
    private val displayPackages = ConcurrentHashMap<Int, String>()
    // Per-display perceptual 64-bit 8x8 dHash for change-gated visual capture
    private val displayLastHashes = ConcurrentHashMap<Int, Long>()
    // Active task/session scopeId -> VirtualSessionHandle registry (positive = E2Bot taskId, negative = chat session scope)
    private val taskVirtualSessions = ConcurrentHashMap<Long, ShizukuHostManager.VirtualSessionHandle>()
    // Last elapsedRealtime when a scope's virtual display lease was confirmed alive
    private val virtualSessionVerifiedAt = ConcurrentHashMap<Long, Long>()

    @Volatile
    var lastVirtualDisplayError: String = ""
        private set

    @Volatile
    var onVirtualPreviewFrame: ((taskId: Long, displayId: Int, width: Int, height: Int, jpegBytes: ByteArray) -> Unit)? = null

    private fun effectiveVirtualScopeId(taskId: Long?): Long? = when {
        taskId != null && taskId != 0L -> taskId
        settingsProvider().screenDriverMode == ScreenDriverMode.SHIZUKU_VIRTUAL -> DEFAULT_CHAT_VIRTUAL_SCOPE_ID
        else -> null
    }

    fun registerTaskVirtualSession(taskId: Long, handle: ShizukuHostManager.VirtualSessionHandle) {
        if (taskId != 0L) {
            taskVirtualSessions[taskId] = handle
            virtualSessionVerifiedAt[taskId] = SystemClock.elapsedRealtime()
            lastVirtualDisplayError = ""
        }
    }

    fun getTaskVirtualSession(taskId: Long?): ShizukuHostManager.VirtualSessionHandle? {
        val scopeId = effectiveVirtualScopeId(taskId) ?: return null
        return taskVirtualSessions[scopeId]
    }

    fun unregisterTaskVirtualSession(taskId: Long): ShizukuHostManager.VirtualSessionHandle? {
        if (taskId == 0L) return null
        virtualSessionVerifiedAt.remove(taskId)
        val removed = taskVirtualSessions.remove(taskId)
        if (removed != null) {
            displayNodeCaches.remove(removed.displayId)
            displayPackages.remove(removed.displayId)
            displayLastHashes.remove(removed.displayId)
        }
        return removed
    }

    /**
     * Ensures [taskId] (positive E2Bot taskId or negative regular-chat session scope) holds a live offscreen
     * VirtualDisplay lease, transparently re-opening one if an earlier lease expired during a long idle gap.
     * Returns `null` if Shizuku VirtualDisplay is unsupported or cannot be opened on this device/ROM.
     */
    suspend fun ensureTaskVirtualSession(
        taskId: Long,
        reopenIfExpired: Boolean = true
    ): ShizukuHostManager.VirtualSessionHandle? {
        if (taskId == 0L || !shizukuHost.supportsVirtualDisplay()) {
            if (!shizukuHost.supportsVirtualDisplay()) {
                lastVirtualDisplayError = if (android.os.Build.VERSION.SDK_INT < 33) {
                    "Android 13 (API 33) required"
                } else {
                    "Shizuku not authorized (${shizukuHost.refreshState()})"
                }
            }
            return null
        }
        val existing = taskVirtualSessions[taskId]
        if (existing != null) {
            val now = SystemClock.elapsedRealtime()
            val lastOk = virtualSessionVerifiedAt[taskId] ?: 0L
            if (shizukuHost.isUsable() && now - lastOk < LEASE_RECHECK_INTERVAL_MS) {
                return existing
            }
            val stillActive = runCatching { shizukuHost.isVirtualLeaseActive(existing.leaseId) }.getOrDefault(false)
            if (stillActive) {
                virtualSessionVerifiedAt[taskId] = SystemClock.elapsedRealtime()
                return existing
            }
            val prevPkg = displayPackages[existing.displayId]
            Log.w(TAG, "VirtualDisplay lease ${existing.leaseId} for scope $taskId is no longer active; cleaning up")
            unregisterTaskVirtualSession(taskId)
            if (!reopenIfExpired) return null
            return openAndRegisterVirtualSession(taskId, prevPkg)
        }
        if (!reopenIfExpired) return null
        return openAndRegisterVirtualSession(taskId, prevPkg = null)
    }

    private suspend fun openAndRegisterVirtualSession(
        taskId: Long,
        prevPkg: String?
    ): ShizukuHostManager.VirtualSessionHandle? {
        val handle = try {
            shizukuHost.openVirtualSession()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val msg = e.message?.trim().orEmpty().ifBlank { e.javaClass.simpleName }
            lastVirtualDisplayError = msg
            Log.w(TAG, "openVirtualSession failed for scope $taskId: $msg")
            return null
        }
        registerTaskVirtualSession(taskId, handle)
        if (!prevPkg.isNullOrBlank() && prevPkg != "unknown") {
            val relaunched = runCatching { shizukuHost.launchOnDisplay(prevPkg, handle.displayId) }.getOrDefault(false)
            if (relaunched) {
                displayPackages[handle.displayId] = prevPkg
                delay(320L)
            }
        }
        return handle
    }

    private fun touchVirtualSession(taskId: Long?) {
        val scopeId = effectiveVirtualScopeId(taskId) ?: return
        if (taskVirtualSessions.containsKey(scopeId)) {
            virtualSessionVerifiedAt[scopeId] = SystemClock.elapsedRealtime()
        }
    }

    fun getCachedNode(nodeId: Int, taskId: Long? = null): IndexedUiNode? {
        val vSession = getTaskVirtualSession(taskId)
        if (vSession != null) {
            return displayNodeCaches[vSession.displayId]?.get(nodeId)
        }
        return displayNodeCaches[0]?.get(nodeId) ?: E2AccessibilityService.instance?.getCachedNode(nodeId)
    }

    /**
     * Resolves the currently active screen driver tier for a given task context.
     * When Shizuku recently suffered a bind/service failure (`!shizukuHost.isUsable()`), prefers an active
     * Accessibility fallback during the cooldown window, while still retrying Shizuku if no fallback exists.
     */
    suspend fun resolveTier(taskId: Long? = null): ActiveDriverTier {
        val scopeId = effectiveVirtualScopeId(taskId)
        if (scopeId != null && taskVirtualSessions.containsKey(scopeId)) {
            val live = ensureTaskVirtualSession(scopeId, reopenIfExpired = true)
            if (live != null) {
                return ActiveDriverTier.SHIZUKU_VIRTUAL
            }
        }
        val settings = settingsProvider()
        return when (settings.screenDriverMode) {
            ScreenDriverMode.SHIZUKU_VIRTUAL -> {
                val targetScope = scopeId ?: DEFAULT_CHAT_VIRTUAL_SCOPE_ID
                if (shizukuHost.supportsVirtualDisplay() &&
                    ensureTaskVirtualSession(targetScope, reopenIfExpired = true) != null
                ) {
                    ActiveDriverTier.SHIZUKU_VIRTUAL
                } else {
                    resolveShizukuOrAccessibilityTier()
                }
            }

            ScreenDriverMode.AUTO,
            ScreenDriverMode.SHIZUKU_MAIN -> resolveShizukuOrAccessibilityTier()

            ScreenDriverMode.ACCESSIBILITY -> {
                if (E2AccessibilityService.awaitConnectedInstance(appContext, maxWaitMs = 800L) != null) ActiveDriverTier.ACCESSIBILITY
                else ActiveDriverTier.NONE
            }

            ScreenDriverMode.PORTAL -> {
                if (portalDriver.ping(settings.portalPort, settings.portalToken)) ActiveDriverTier.PORTAL
                else resolveShizukuOrAccessibilityTier()
            }
        }
    }

    private suspend fun resolveShizukuOrAccessibilityTier(): ActiveDriverTier {
        if (shizukuHost.isUsable()) return ActiveDriverTier.SHIZUKU_MAIN
        if (E2AccessibilityService.awaitConnectedInstance(appContext, maxWaitMs = 600L) != null) {
            return ActiveDriverTier.ACCESSIBILITY
        }
        return if (shizukuHost.isReady()) ActiveDriverTier.SHIZUKU_MAIN else ActiveDriverTier.NONE
    }

    fun isAnyDriverConnectedSync(taskId: Long? = null): Boolean {
        if (getTaskVirtualSession(taskId) != null && shizukuHost.isUsable()) return true
        val mode = settingsProvider().screenDriverMode
        return when (mode) {
            ScreenDriverMode.ACCESSIBILITY -> E2AccessibilityService.instance != null
            else -> shizukuHost.isUsable() || E2AccessibilityService.instance != null ||
                shizukuHost.isReady() || mode == ScreenDriverMode.PORTAL
        }
    }

    suspend fun peekCurrentPackage(taskId: Long? = null): String {
        val vSession = getTaskVirtualSession(taskId)
        if (vSession != null && shizukuHost.isUsable()) {
            val dumped = runCatching { shizukuHost.dumpHierarchyJson(vSession.displayId, 2_500L) }.getOrNull()
            if (dumped?.optBoolean("ok", false) == true) {
                touchVirtualSession(taskId)
                val pkg = dumped.optString("packageName").trim()
                if (pkg.isNotEmpty()) {
                    displayPackages[vSession.displayId] = pkg
                    return pkg
                }
            } else if (dumped != null && isLeaseInactiveDetail(dumped.optString("detail"))) {
                ensureTaskVirtualSession(taskId ?: -1L, reopenIfExpired = true)
            }
            return displayPackages[vSession.displayId].orEmpty()
        }
        if (shizukuHost.isUsable() && settingsProvider().screenDriverMode != ScreenDriverMode.ACCESSIBILITY) {
            val dumped = runCatching { shizukuHost.dumpHierarchyJson(0, 2_500L) }.getOrNull()
            val pkg = dumped?.optString("packageName").orEmpty().trim()
            if (pkg.isNotEmpty()) {
                displayPackages[0] = pkg
                return pkg
            }
        }
        return E2AccessibilityService.instance?.peekForegroundPackage().orEmpty()
    }

    suspend fun readScreen(
        waitMs: Long = 400L,
        forbidSelfPackage: Boolean = false,
        taskId: Long? = null,
        isZh: Boolean = true,
        publishObserved: Boolean = true
    ): ScreenSnapshotResult {
        val tier = resolveTier(taskId)
        val vSession = getTaskVirtualSession(taskId)
        val dm = appContext.resources.displayMetrics
        val defaultW = vSession?.width ?: dm.widthPixels.coerceAtLeast(1)
        val defaultH = vSession?.height ?: dm.heightPixels.coerceAtLeast(1)

        return when (tier) {
            ActiveDriverTier.SHIZUKU_VIRTUAL -> {
                val handle = vSession!!
                try {
                    val snap = readShizukuScreen(
                        displayId = handle.displayId,
                        fallbackW = handle.width,
                        fallbackH = handle.height,
                        waitMs = waitMs.coerceAtMost(1_500L),
                        forbidSelfPackage = false, // Virtual display never hosts E2 Core's user chat!
                        publishObserved = publishObserved,
                        taskId = taskId
                    )
                    refreshVirtualPreviewQuietly(taskId, handle)
                    snap
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (taskId != null && isLeaseInactiveDetail(e.message.orEmpty())) {
                        val reopened = ensureTaskVirtualSession(taskId, reopenIfExpired = true)
                        if (reopened != null) {
                            return readShizukuScreen(
                                displayId = reopened.displayId,
                                fallbackW = reopened.width,
                                fallbackH = reopened.height,
                                waitMs = 120L,
                                forbidSelfPackage = false,
                                publishObserved = publishObserved,
                                taskId = taskId
                            )
                        }
                    }
                    shizukuFailureSnapshot(handle.displayId, handle.width, handle.height, e, isZh)
                }
            }

            ActiveDriverTier.SHIZUKU_MAIN -> {
                try {
                    readShizukuScreen(
                        displayId = 0,
                        fallbackW = defaultW,
                        fallbackH = defaultH,
                        waitMs = waitMs,
                        forbidSelfPackage = forbidSelfPackage,
                        publishObserved = publishObserved,
                        taskId = null
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    val a11y = E2AccessibilityService.awaitConnectedInstance(appContext, maxWaitMs = 600L)
                    if (a11y != null) {
                        Log.w(TAG, "Shizuku readScreen failed (${e.message}); falling back to Accessibility")
                        val snap = a11y.readCurrentScreen(0L, forbidSelfPackage = forbidSelfPackage)
                        if (publishObserved) a11y.publishObserved(snap)
                        snap
                    } else {
                        shizukuFailureSnapshot(0, defaultW, defaultH, e, isZh)
                    }
                }
            }

            ActiveDriverTier.ACCESSIBILITY -> {
                val svc = E2AccessibilityService.awaitConnectedInstance(appContext)
                if (svc != null) {
                    val snap = svc.readCurrentScreen(waitMs, forbidSelfPackage = forbidSelfPackage)
                    if (publishObserved) svc.publishObserved(snap)
                    snap
                } else {
                    unavailableSnapshot(defaultW, defaultH, isZh)
                }
            }

            ActiveDriverTier.PORTAL -> {
                if (waitMs > 0L) delay(waitMs.coerceIn(50L, 2_500L))
                val s = settingsProvider()
                val pair = portalDriver.fetchRawNodes(s.portalPort, s.portalToken)
                if (pair == null) {
                    unavailableSnapshot(defaultW, defaultH, isZh, portalFailed = true)
                } else {
                    val (fgPkg, rawNodes) = pair
                    val snap = ScreenTreeExtractor.buildSnapshot(fgPkg, defaultW, defaultH, rawNodes)
                    if (publishObserved) cacheNodes(0, if (snap.blockedBySafetyFuse) emptyList() else snap.nodes)
                    displayPackages[0] = fgPkg
                    snap
                }
            }

            ActiveDriverTier.NONE -> unavailableSnapshot(defaultW, defaultH, isZh)
        }
    }

    suspend fun readScreenForVerification(
        waitMs: Long = 180L,
        forbidSelfPackage: Boolean = false,
        taskId: Long? = null
    ): ScreenSnapshotResult? {
        val tier = resolveTier(taskId)
        if (tier == ActiveDriverTier.NONE) return null
        return runCatching {
            readScreen(
                waitMs = waitMs,
                forbidSelfPackage = forbidSelfPackage,
                taskId = taskId,
                publishObserved = false
            )
        }.getOrNull()
    }

    suspend fun tap(
        nodeId: Int,
        explicitX: Int,
        explicitY: Int,
        longPress: Boolean,
        forbidSelfPackage: Boolean = false,
        observation: ScreenObservation? = null,
        taskId: Long? = null,
        isZh: Boolean = true
    ): String {
        val tier = resolveTier(taskId)
        if (tier == ActiveDriverTier.NONE) return driverMissingMessage(isZh)

        val settings = settingsProvider()
        if (tier == ActiveDriverTier.ACCESSIBILITY) {
            return tapViaAccessibility(nodeId, explicitX, explicitY, longPress, forbidSelfPackage, observation, settings, isZh)
        }

        val vSession = getTaskVirtualSession(taskId)
        val displayId = if (tier == ActiveDriverTier.SHIZUKU_VIRTUAL && vSession != null) vSession.displayId else 0
        val forbidSelf = forbidSelfPackage && displayId == 0

        try {
            val quickCheck = quickInspectForTier(tier, vSession, forbidSelf, taskId, isZh)
            if (quickCheck.blockedBySafetyFuse) return quickCheck.fuseReason
            if (forbidSelf && quickCheck.packageName == appContext.packageName) {
                return "已拦截：当前前台为 E2 Core 自身界面而非外部目标应用，请先调用 open_app 打开目标应用。"
            }

            val screenW = quickCheck.screenWidth.coerceAtLeast(1)
            val screenH = quickCheck.screenHeight.coerceAtLeast(1)
            val cache = displayNodeCaches[displayId]

            var resolvedNode: IndexedUiNode? = null
            val tx: Int
            val ty: Int
            if (nodeId > 0) {
                val target = if (observation?.strict == true && observation.observed != null) {
                    observation.resolve(nodeId, quickCheck) ?: run {
                        val cached = cache?.get(nodeId)
                        val unlabeledSource = cached != null &&
                            cached.viewId.isBlank() &&
                            cached.source?.text.isNullOrBlank() &&
                            cached.source?.contentDesc.isNullOrBlank()
                        val allowFallback = cached != null && unlabeledSource &&
                            quickCheck.nodes.any {
                                it.shortType == cached.shortType &&
                                    abs(it.centerX - cached.centerX) <= 24 &&
                                    abs(it.centerY - cached.centerY) <= 24
                            }
                        if (allowFallback) cached else return "定位失败 ${observation.status}，请重新读屏"
                    }
                } else {
                    cache?.get(nodeId) ?: quickCheck.nodes.firstOrNull { it.id == nodeId }
                        ?: return "未找到节点 #$nodeId，请先重新调用 ui_read_screen 获取最新控件树编号。"
                }
                resolvedNode = target
                tx = target.centerX.coerceIn(1, screenW - 1)
                ty = target.centerY.coerceIn(1, screenH - 1)
            } else {
                if (explicitX < 0 || explicitY < 0) {
                    return "参数错误：请提供有效的 node_id（如 3）或屏幕像素坐标 x, y。"
                }
                tx = explicitX.coerceIn(1, screenW - 1)
                ty = explicitY.coerceIn(1, screenH - 1)
            }

            val params = JSONObject()
                .put("x", tx)
                .put("y", ty)
                .put("longPress", longPress)
                .put("duration", if (longPress) 620L else 50L)

            var failDetail = ""
            val ok = when (tier) {
                ActiveDriverTier.SHIZUKU_VIRTUAL -> {
                    val res = shizukuHost.runVirtualCommand(vSession!!.leaseId, "tap", params)
                    failDetail = res.optString("detail")
                    if (res.optBoolean("ok", false)) {
                        touchVirtualSession(taskId)
                        refreshVirtualPreviewQuietly(taskId, vSession)
                        true
                    } else {
                        handlePossibleExpiredVirtualLease(taskId, failDetail, isZh)?.let { return it }
                        false
                    }
                }
                ActiveDriverTier.SHIZUKU_MAIN -> {
                    E2FloatingOverlay.setHiddenDuringGesture(true)
                    val res = try {
                        shizukuHost.runMainCommand("tap", params)
                    } finally {
                        E2FloatingOverlay.setHiddenDuringGesture(false)
                    }
                    failDetail = res.optString("detail")
                    res.optBoolean("ok", false)
                }
                ActiveDriverTier.PORTAL -> {
                    portalDriver.postCommand(settings.portalPort, settings.portalToken, "/tap", params)
                }
            }

            if (ok && displayId == 0) {
                E2InkOverlay.showTapRipple(
                    appContext,
                    tx,
                    ty,
                    bounds = resolvedNode?.bounds,
                    label = resolvedNode?.label?.ifBlank { "#${resolvedNode.id}" } ?: "($tx,$ty)",
                    enabled = settings.showScreenInkOverlay
                )
            }

            return if (ok) {
                if (resolvedNode != null) {
                    "已点击节点 [#${resolvedNode.id}] ${resolvedNode.label.ifBlank { resolvedNode.shortType }}"
                } else {
                    "已在坐标 ($tx, $ty) 执行${if (longPress) "长按" else "点击"}"
                }
            } else {
                val suffix = if (failDetail.isNotBlank()) "（$failDetail）" else "（系统拒绝注入手势）"
                if (resolvedNode != null) "点击节点 [#${resolvedNode.id}] 失败$suffix"
                else "坐标点击执行失败$suffix"
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return recoverOrFormatActionFailure(tier, taskId, e, observation, isZh) { a11y ->
                tapViaAccessibility(nodeId, explicitX, explicitY, longPress, forbidSelfPackage, observation, settings, isZh, a11y)
            }
        }
    }

    private suspend fun tapViaAccessibility(
        nodeId: Int,
        explicitX: Int,
        explicitY: Int,
        longPress: Boolean,
        forbidSelfPackage: Boolean,
        observation: ScreenObservation?,
        settings: AppSettings,
        isZh: Boolean,
        existingSvc: E2AccessibilityService? = null
    ): String {
        val svc = existingSvc ?: E2AccessibilityService.awaitConnectedInstance(appContext)
            ?: return driverMissingMessage(isZh)
        syncMainCacheToAccessibilityIfNeeded(svc, nodeId)
        val cached = if (nodeId > 0) svc.getCachedNode(nodeId) else null
        val out = svc.performTap(nodeId, explicitX, explicitY, longPress, forbidSelfPackage, observation)
        if (out.startsWith("已")) {
            val rx = cached?.centerX ?: explicitX
            val ry = cached?.centerY ?: explicitY
            E2InkOverlay.showTapRipple(
                appContext,
                rx,
                ry,
                bounds = cached?.bounds,
                label = cached?.label?.ifBlank { "#$nodeId" } ?: "($rx,$ry)",
                enabled = settings.showScreenInkOverlay
            )
        }
        return out
    }

    suspend fun inputText(
        nodeId: Int,
        text: String,
        submitEnter: Boolean,
        forbidSelfPackage: Boolean = false,
        observation: ScreenObservation? = null,
        taskId: Long? = null,
        isZh: Boolean = true
    ): String {
        if (text.isEmpty()) return "参数错误: text 不能为空"
        val tier = resolveTier(taskId)
        if (tier == ActiveDriverTier.NONE) return driverMissingMessage(isZh)

        val settings = settingsProvider()
        if (tier == ActiveDriverTier.ACCESSIBILITY) {
            val svc = E2AccessibilityService.awaitConnectedInstance(appContext) ?: return driverMissingMessage(isZh)
            syncMainCacheToAccessibilityIfNeeded(svc, nodeId)
            return svc.performInputText(nodeId, text, submitEnter, forbidSelfPackage, observation)
        }

        val vSession = getTaskVirtualSession(taskId)
        val displayId = if (tier == ActiveDriverTier.SHIZUKU_VIRTUAL && vSession != null) vSession.displayId else 0
        val forbidSelf = forbidSelfPackage && displayId == 0
        var tappedFocus = false

        try {
            val quickCheck = quickInspectForTier(tier, vSession, forbidSelf, taskId, isZh)
            if (quickCheck.blockedBySafetyFuse) return quickCheck.fuseReason
            if (forbidSelf && quickCheck.packageName == appContext.packageName) {
                return "已拦截：当前前台为 E2 Core 自身界面而非外部目标应用，请先调用 open_app 打开目标应用。"
            }

            val cache = displayNodeCaches[displayId]
            var cx = -1
            var cy = -1
            if (nodeId > 0) {
                val target = if (observation?.strict == true && observation.observed != null) {
                    observation.resolve(nodeId, quickCheck)
                        ?: cache?.get(nodeId)?.takeIf {
                            it.viewId.isBlank() && it.source?.text.isNullOrBlank() && it.source?.contentDesc.isNullOrBlank()
                        }
                        ?: return "定位失败 ${observation.status}，请重新读屏"
                } else {
                    cache?.get(nodeId) ?: quickCheck.nodes.firstOrNull { it.id == nodeId }
                }
                if (target != null) {
                    cx = target.centerX
                    cy = target.centerY
                    // Tap target box first to focus / expand inner EditText (common in search bars)
                    val tapParams = JSONObject().put("x", cx).put("y", cy).put("duration", 45L)
                    when (tier) {
                        ActiveDriverTier.SHIZUKU_VIRTUAL -> {
                            val tapRes = shizukuHost.runVirtualCommand(vSession!!.leaseId, "tap", tapParams)
                            if (!tapRes.optBoolean("ok", false)) {
                                handlePossibleExpiredVirtualLease(taskId, tapRes.optString("detail"), isZh)?.let { return it }
                            }
                        }
                        ActiveDriverTier.SHIZUKU_MAIN -> shizukuHost.runMainCommand("tap", tapParams)
                        ActiveDriverTier.PORTAL -> portalDriver.postCommand(settings.portalPort, settings.portalToken, "/tap", tapParams)
                    }
                    tappedFocus = true
                    delay(220L)
                }
            }

            val b64 = Base64.encodeToString(text.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
            val inputParams = JSONObject()
                .put("base64_text", b64)
                .put("text", text)
                .put("clear", true)
                .put("submit", submitEnter)
                .put("centerX", cx)
                .put("centerY", cy)

            val (ok, detail) = when (tier) {
                ActiveDriverTier.SHIZUKU_VIRTUAL -> {
                    val res = shizukuHost.runVirtualCommand(vSession!!.leaseId, "keyboard/input", inputParams)
                    val d = res.optString("detail")
                    if (res.optBoolean("ok", false)) {
                        touchVirtualSession(taskId)
                        refreshVirtualPreviewQuietly(taskId, vSession)
                        true to d
                    } else {
                        handlePossibleExpiredVirtualLease(taskId, d, isZh)?.let { return it }
                        false to d
                    }
                }
                ActiveDriverTier.SHIZUKU_MAIN -> {
                    val res = shizukuHost.runMainCommand("keyboard/input", inputParams)
                    res.optBoolean("ok", false) to res.optString("detail")
                }
                ActiveDriverTier.PORTAL -> {
                    val pOk = portalDriver.postCommand(settings.portalPort, settings.portalToken, "/keyboard/input", inputParams)
                    if (pOk && submitEnter) {
                        portalDriver.postCommand(
                            settings.portalPort,
                            settings.portalToken,
                            "/keyboard/key",
                            JSONObject().put("key_code", KeyEvent.KEYCODE_ENTER)
                        )
                    }
                    pOk to ""
                }
            }

            if (detail.startsWith("PASSWORD_FUSE")) {
                return "【安全护栏拦截】目标输入框为密码框，禁止自动填入内容。"
            }
            observation?.textExecuted = ok
            if (ok) {
                if (observation?.verify == true) {
                    observation.inputConfirmed = true
                }
                if (submitEnter) {
                    observation?.submitExecuted = true
                }
            }
            if (ok && displayId == 0 && cx >= 0 && cy >= 0) {
                E2InkOverlay.showTapRipple(
                    appContext,
                    cx,
                    cy,
                    label = "✎ ${text.take(10)}",
                    enabled = settings.showScreenInkOverlay
                )
            }

            return if (ok) {
                "已在输入框填入文本：「$text」${if (submitEnter) "（并已触发回车提交）" else ""}"
            } else {
                "向目标控件写入文本失败${if (detail.isNotBlank()) "（$detail）" else "（请先点击激活输入框后再试）"}"
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val effectiveErr = if (tappedFocus && e is ShizukuUnavailableException && !e.inputUncertain) {
                ShizukuUnavailableException(e.message ?: "Shizuku failed after focus tap", inputUncertain = true, serviceLost = e.serviceLost, cause = e)
            } else e
            return recoverOrFormatActionFailure(tier, taskId, effectiveErr, observation, isZh) { a11y ->
                syncMainCacheToAccessibilityIfNeeded(a11y, nodeId)
                a11y.performInputText(nodeId, text, submitEnter, forbidSelfPackage, observation)
            }
        }
    }

    suspend fun swipe(
        direction: String,
        startX: Int,
        startY: Int,
        endX: Int,
        endY: Int,
        durationMs: Long,
        forbidSelfPackage: Boolean = false,
        taskId: Long? = null,
        isZh: Boolean = true
    ): String {
        val tier = resolveTier(taskId)
        if (tier == ActiveDriverTier.NONE) return driverMissingMessage(isZh)

        val settings = settingsProvider()
        if (tier == ActiveDriverTier.ACCESSIBILITY) {
            return swipeViaAccessibility(direction, startX, startY, endX, endY, durationMs, forbidSelfPackage, settings, isZh)
        }

        val vSession = getTaskVirtualSession(taskId)
        val displayId = if (tier == ActiveDriverTier.SHIZUKU_VIRTUAL && vSession != null) vSession.displayId else 0
        val forbidSelf = forbidSelfPackage && displayId == 0

        try {
            val quickCheck = quickInspectForTier(tier, vSession, forbidSelf, taskId, isZh)
            if (quickCheck.blockedBySafetyFuse) return quickCheck.fuseReason
            if (forbidSelf && quickCheck.packageName == appContext.packageName) {
                return "已拦截：当前前台为 E2 Core 自身界面而非外部目标应用，请先调用 open_app 打开目标应用。"
            }

            val w = quickCheck.screenWidth.coerceAtLeast(1)
            val h = quickCheck.screenHeight.coerceAtLeast(1)
            val coords = computeSwipeCoords(direction, startX, startY, endX, endY, w, h)
                ?: return "参数错误：direction 请传 'up'（上滑翻下页）、'down'（下滑回上页）、'left' 或 'right'，或显式传入起止坐标。"

            val dur = durationMs.coerceIn(150L, 1_500L)
            val params = JSONObject()
                .put("startX", coords[0])
                .put("startY", coords[1])
                .put("endX", coords[2])
                .put("endY", coords[3])
                .put("duration", dur)

            var failDetail = ""
            val ok = when (tier) {
                ActiveDriverTier.SHIZUKU_VIRTUAL -> {
                    val res = shizukuHost.runVirtualCommand(vSession!!.leaseId, "swipe", params)
                    failDetail = res.optString("detail")
                    if (res.optBoolean("ok", false)) {
                        touchVirtualSession(taskId)
                        refreshVirtualPreviewQuietly(taskId, vSession)
                        true
                    } else {
                        handlePossibleExpiredVirtualLease(taskId, failDetail, isZh)?.let { return it }
                        false
                    }
                }
                ActiveDriverTier.SHIZUKU_MAIN -> {
                    E2FloatingOverlay.setHiddenDuringGesture(true)
                    val res = try {
                        shizukuHost.runMainCommand("swipe", params)
                    } finally {
                        E2FloatingOverlay.setHiddenDuringGesture(false)
                    }
                    failDetail = res.optString("detail")
                    res.optBoolean("ok", false)
                }
                ActiveDriverTier.PORTAL -> {
                    portalDriver.postCommand(settings.portalPort, settings.portalToken, "/swipe", params)
                }
            }

            if (ok && displayId == 0) {
                E2InkOverlay.showGestureTrail(
                    appContext,
                    coords[0],
                    coords[1],
                    coords[2],
                    coords[3],
                    label = "Swipe $direction",
                    enabled = settings.showScreenInkOverlay
                )
            }

            return if (ok) {
                "已执行滑动手势：(${coords[0]}, ${coords[1]}) -> (${coords[2]}, ${coords[3]})"
            } else {
                "执行滑动手势失败${if (failDetail.isNotBlank()) "（$failDetail）" else ""}"
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return recoverOrFormatActionFailure(tier, taskId, e, null, isZh) { a11y ->
                swipeViaAccessibility(direction, startX, startY, endX, endY, durationMs, forbidSelfPackage, settings, isZh, a11y)
            }
        }
    }

    private suspend fun swipeViaAccessibility(
        direction: String,
        startX: Int,
        startY: Int,
        endX: Int,
        endY: Int,
        durationMs: Long,
        forbidSelfPackage: Boolean,
        settings: AppSettings,
        isZh: Boolean,
        existingSvc: E2AccessibilityService? = null
    ): String {
        val svc = existingSvc ?: E2AccessibilityService.awaitConnectedInstance(appContext)
            ?: return driverMissingMessage(isZh)
        val out = svc.performSwipe(direction, startX, startY, endX, endY, durationMs, forbidSelfPackage)
        if (out.startsWith("已执行滑动")) {
            val coords = computeSwipeCoords(
                direction,
                startX,
                startY,
                endX,
                endY,
                appContext.resources.displayMetrics.widthPixels.coerceAtLeast(1),
                appContext.resources.displayMetrics.heightPixels.coerceAtLeast(1)
            )
            if (coords != null) {
                E2InkOverlay.showGestureTrail(
                    appContext,
                    coords[0],
                    coords[1],
                    coords[2],
                    coords[3],
                    label = "Swipe $direction",
                    enabled = settings.showScreenInkOverlay
                )
            }
        }
        return out
    }

    suspend fun pinch(
        zoomIn: Boolean,
        centerX: Int = -1,
        centerY: Int = -1,
        spanPx: Int = -1,
        durationMs: Long = 360L,
        forbidSelfPackage: Boolean = false,
        taskId: Long? = null,
        isZh: Boolean = true
    ): String {
        val tier = resolveTier(taskId)
        if (tier == ActiveDriverTier.NONE) return driverMissingMessage(isZh)

        val vSession = getTaskVirtualSession(taskId)
        val displayId = if (tier == ActiveDriverTier.SHIZUKU_VIRTUAL && vSession != null) vSession.displayId else 0
        val forbidSelf = forbidSelfPackage && displayId == 0
        val settings = settingsProvider()

        try {
            val quickCheck = quickInspectForTier(tier, vSession, forbidSelf, taskId, isZh)
            if (quickCheck.blockedBySafetyFuse) return quickCheck.fuseReason
            if (forbidSelf && quickCheck.packageName == appContext.packageName) {
                return "已拦截：当前前台为 E2 Core 自身界面而非外部目标应用，请先调用 open_app 打开目标应用。"
            }

            val coords = computePinchCoords(zoomIn, centerX, centerY, spanPx, quickCheck.screenWidth, quickCheck.screenHeight)
            val dur = durationMs.coerceIn(180L, 1_500L)
            val params = JSONObject()
                .put("startAX", coords[0]).put("startAY", coords[1])
                .put("endAX", coords[2]).put("endAY", coords[3])
                .put("startBX", coords[4]).put("startBY", coords[5])
                .put("endBX", coords[6]).put("endBY", coords[7])
                .put("duration", dur)

            val ok = when (tier) {
                ActiveDriverTier.SHIZUKU_VIRTUAL -> {
                    val res = shizukuHost.runVirtualCommand(vSession!!.leaseId, "pinch", params)
                    if (res.optBoolean("ok", false)) {
                        touchVirtualSession(taskId)
                        refreshVirtualPreviewQuietly(taskId, vSession)
                        true
                    } else {
                        handlePossibleExpiredVirtualLease(taskId, res.optString("detail"), isZh)?.let { return it }
                        false
                    }
                }
                ActiveDriverTier.SHIZUKU_MAIN -> {
                    E2FloatingOverlay.setHiddenDuringGesture(true)
                    val res = try {
                        shizukuHost.runMainCommand("pinch", params)
                    } finally {
                        E2FloatingOverlay.setHiddenDuringGesture(false)
                    }
                    res.optBoolean("ok", false)
                }
                ActiveDriverTier.ACCESSIBILITY -> {
                    val svc = E2AccessibilityService.awaitConnectedInstance(appContext) ?: return driverMissingMessage(isZh)
                    svc.performPinchGesture(coords[0], coords[1], coords[2], coords[3], coords[4], coords[5], coords[6], coords[7], dur)
                }
                ActiveDriverTier.PORTAL -> false
                ActiveDriverTier.NONE -> false
            }

            if (ok && displayId == 0) {
                E2InkOverlay.showGestureTrail(
                    appContext,
                    coords[0], coords[1], coords[2], coords[3],
                    coords[4], coords[5], coords[6], coords[7],
                    label = if (zoomIn) "Zoom In" else "Zoom Out",
                    enabled = settings.showScreenInkOverlay
                )
            }

            return if (ok) {
                "已执行双指${if (zoomIn) "放大" else "缩小"}手势：中心 (${coords[8]}, ${coords[9]})"
            } else {
                "执行双指缩放手势失败（建议在设置中开启 Shizuku 特权屏幕引擎以获得完整多指触控支持）"
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return recoverOrFormatActionFailure(tier, taskId, e, null, isZh) { a11y ->
                val qc = a11y.readCurrentScreen(0L, forbidSelfPackage = forbidSelfPackage)
                if (qc.blockedBySafetyFuse) return@recoverOrFormatActionFailure qc.fuseReason
                if (forbidSelfPackage && qc.packageName == appContext.packageName) {
                    return@recoverOrFormatActionFailure "已拦截：当前前台为 E2 Core 自身界面而非外部目标应用，请先调用 open_app 打开目标应用。"
                }
                val c = computePinchCoords(zoomIn, centerX, centerY, spanPx, qc.screenWidth, qc.screenHeight)
                val dur = durationMs.coerceIn(180L, 1_500L)
                val ok = a11y.performPinchGesture(c[0], c[1], c[2], c[3], c[4], c[5], c[6], c[7], dur)
                if (ok) "已执行双指${if (zoomIn) "放大" else "缩小"}手势：中心 (${c[8]}, ${c[9]})"
                else "执行双指缩放手势失败"
            }
        }
    }

    private fun computePinchCoords(
        zoomIn: Boolean,
        centerX: Int,
        centerY: Int,
        spanPx: Int,
        rawW: Int,
        rawH: Int
    ): IntArray {
        val w = rawW.coerceAtLeast(320)
        val h = rawH.coerceAtLeast(320)
        val cx = if (centerX >= 0) centerX.coerceIn(80, w - 80) else w / 2
        val cy = if (centerY >= 0) centerY.coerceIn(80, h - 80) else h / 2
        val outerHalf = (if (spanPx > 60) spanPx / 2 else (minOf(w, h) * 0.30f).toInt())
            .coerceIn(90, minOf(cx - 10, w - cx - 10, cy - 10, h - cy - 10).coerceAtLeast(90))
        val innerHalf = (outerHalf * 0.28f).toInt().coerceAtLeast(24)
        val (startHalf, endHalf) = if (zoomIn) innerHalf to outerHalf else outerHalf to innerHalf
        return intArrayOf(
            cx - startHalf, cy - startHalf / 2,
            cx - endHalf, cy - endHalf / 2,
            cx + startHalf, cy + startHalf / 2,
            cx + endHalf, cy + endHalf / 2,
            cx, cy
        )
    }

    suspend fun pressKey(
        keyName: String,
        forbidSelfPackage: Boolean = false,
        taskId: Long? = null,
        isZh: Boolean = true
    ): String {
        val clean = keyName.trim().lowercase()
        if (clean == "back") {
            return systemNav("back", taskId, isZh)
        }
        val keyCode = when (clean) {
            "enter", "search", "submit" -> KeyEvent.KEYCODE_ENTER
            "backspace", "del" -> KeyEvent.KEYCODE_DEL
            "forward_del", "delete" -> KeyEvent.KEYCODE_FORWARD_DEL
            "tab" -> KeyEvent.KEYCODE_TAB
            "escape", "esc" -> KeyEvent.KEYCODE_ESCAPE
            "space" -> KeyEvent.KEYCODE_SPACE
            "up", "dpad_up" -> KeyEvent.KEYCODE_DPAD_UP
            "down", "dpad_down" -> KeyEvent.KEYCODE_DPAD_DOWN
            "left", "dpad_left" -> KeyEvent.KEYCODE_DPAD_LEFT
            "right", "dpad_right" -> KeyEvent.KEYCODE_DPAD_RIGHT
            "center", "dpad_center" -> KeyEvent.KEYCODE_DPAD_CENTER
            "move_home", "line_home" -> KeyEvent.KEYCODE_MOVE_HOME
            "move_end", "line_end" -> KeyEvent.KEYCODE_MOVE_END
            "page_up" -> KeyEvent.KEYCODE_PAGE_UP
            "page_down" -> KeyEvent.KEYCODE_PAGE_DOWN
            else -> return "参数错误：不支持的按键名称 '$keyName'（支持 enter, backspace, delete, tab, escape, space, up, down, left, right, page_up, page_down, back）"
        }

        val tier = resolveTier(taskId)
        if (tier == ActiveDriverTier.NONE) return driverMissingMessage(isZh)

        val vSession = getTaskVirtualSession(taskId)
        val displayId = if (tier == ActiveDriverTier.SHIZUKU_VIRTUAL && vSession != null) vSession.displayId else 0
        val forbidSelf = forbidSelfPackage && displayId == 0

        try {
            if (forbidSelf && peekCurrentPackage(taskId) == appContext.packageName) {
                return "已拦截：当前前台为 E2 Core 自身界面而非外部目标应用。"
            }

            val params = JSONObject().put("key_code", keyCode)
            val settings = settingsProvider()
            val ok = when (tier) {
                ActiveDriverTier.SHIZUKU_VIRTUAL -> {
                    val res = shizukuHost.runVirtualCommand(vSession!!.leaseId, "keyboard/key", params)
                    if (res.optBoolean("ok", false)) {
                        touchVirtualSession(taskId)
                        refreshVirtualPreviewQuietly(taskId, vSession)
                        true
                    } else {
                        handlePossibleExpiredVirtualLease(taskId, res.optString("detail"), isZh)?.let { return it }
                        false
                    }
                }
                ActiveDriverTier.SHIZUKU_MAIN -> {
                    shizukuHost.runMainCommand("keyboard/key", params).optBoolean("ok", false)
                }
                ActiveDriverTier.PORTAL -> {
                    portalDriver.postCommand(settings.portalPort, settings.portalToken, "/keyboard/key", params)
                }
                ActiveDriverTier.ACCESSIBILITY -> {
                    val svc = E2AccessibilityService.awaitConnectedInstance(appContext)
                    svc != null && keyCode == KeyEvent.KEYCODE_ENTER && svc.performImeEnterOnFocused()
                }
                ActiveDriverTier.NONE -> false
            }

            return if (ok) {
                "已发送按键：$clean (keyCode=$keyCode)"
            } else {
                "发送按键 $clean 失败（原生无障碍仅支持回车与系统导航，开启 Shizuku 引擎可支持完整物理键盘按键注入）"
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return recoverOrFormatActionFailure(tier, taskId, e, null, isZh) { a11y ->
                if (keyCode == KeyEvent.KEYCODE_ENTER && a11y.performImeEnterOnFocused()) {
                    "已发送按键：$clean (keyCode=$keyCode)"
                } else {
                    shizukuFailureMessage(e, isZh)
                }
            }
        }
    }

    suspend fun systemNav(
        actionName: String,
        taskId: Long? = null,
        isZh: Boolean = true
    ): String {
        val clean = actionName.trim().lowercase()
        val globalCode = when (clean) {
            "back" -> FreefallPrimitives.GLOBAL_BACK
            "home" -> FreefallPrimitives.GLOBAL_HOME
            "recents" -> FreefallPrimitives.GLOBAL_RECENTS
            "notifications" -> FreefallPrimitives.GLOBAL_NOTIFICATIONS
            "quick_settings" -> FreefallPrimitives.GLOBAL_QUICK_SETTINGS
            else -> return "不支持的系统导航动作: $actionName（可选：back, home, recents, notifications, quick_settings）"
        }

        val tier = resolveTier(taskId)
        if (tier == ActiveDriverTier.NONE) return driverMissingMessage(isZh)

        val vSession = getTaskVirtualSession(taskId)
        val params = JSONObject().put("action", globalCode)
        val settings = settingsProvider()

        try {
            val ok = when (tier) {
                ActiveDriverTier.SHIZUKU_VIRTUAL -> {
                    val res = shizukuHost.runVirtualCommand(vSession!!.leaseId, "global", params)
                    if (res.optBoolean("ok", false)) {
                        touchVirtualSession(taskId)
                        refreshVirtualPreviewQuietly(taskId, vSession)
                        true
                    } else {
                        handlePossibleExpiredVirtualLease(taskId, res.optString("detail"), isZh)?.let { return it }
                        false
                    }
                }
                ActiveDriverTier.SHIZUKU_MAIN -> {
                    shizukuHost.runMainCommand("global", params).optBoolean("ok", false)
                }
                ActiveDriverTier.ACCESSIBILITY -> {
                    val svc = E2AccessibilityService.awaitConnectedInstance(appContext) ?: return driverMissingMessage(isZh)
                    return svc.performSystemNavigation(clean)
                }
                ActiveDriverTier.PORTAL -> {
                    portalDriver.postCommand(settings.portalPort, settings.portalToken, "/global", params)
                }
                ActiveDriverTier.NONE -> false
            }

            return if (ok) "已执行系统动作：$clean" else "执行系统动作失败：$clean"
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return recoverOrFormatActionFailure(tier, taskId, e, null, isZh) { a11y ->
                a11y.performSystemNavigation(clean)
            }
        }
    }

    suspend fun captureScreenshot(
        taskId: Long? = null,
        isZh: Boolean = true
    ): CapturedFrameResult? {
        val tier = resolveTier(taskId)
        if (tier == ActiveDriverTier.NONE) return null

        val vSession = getTaskVirtualSession(taskId)
        var displayId = if (tier == ActiveDriverTier.SHIZUKU_VIRTUAL && vSession != null) vSession.displayId else 0
        val settings = settingsProvider()

        val captured: Pair<ByteArray, Pair<Int, Int>> = when (tier) {
            ActiveDriverTier.SHIZUKU_VIRTUAL -> {
                try {
                    val quickCheck = readShizukuScreen(vSession!!.displayId, vSession.width, vSession.height, 0L, false, publishObserved = false, taskId = taskId)
                    if (quickCheck.blockedBySafetyFuse) throw SecurityException(quickCheck.fuseReason)
                    shizukuHost.captureVirtualJpeg(vSession.leaseId, maxEdge = 1080, quality = 78).also {
                        touchVirtualSession(taskId)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: SecurityException) {
                    throw e
                } catch (e: Exception) {
                    if (taskId != null && isLeaseInactiveDetail(e.message.orEmpty())) {
                        ensureTaskVirtualSession(taskId, reopenIfExpired = true)
                    }
                    Log.w(TAG, "captureVirtualJpeg failed: ${e.message}")
                    return null
                }
            }
            ActiveDriverTier.SHIZUKU_MAIN -> {
                try {
                    val dm = appContext.resources.displayMetrics
                    val quickCheck = readShizukuScreen(0, dm.widthPixels.coerceAtLeast(1), dm.heightPixels.coerceAtLeast(1), 0L, false, publishObserved = false, taskId = null)
                    if (quickCheck.blockedBySafetyFuse) throw SecurityException(quickCheck.fuseReason)
                    E2FloatingOverlay.setHiddenDuringGesture(true)
                    try {
                        shizukuHost.captureMainScreenJpeg(maxEdge = 1080, quality = 78)
                    } finally {
                        E2FloatingOverlay.setHiddenDuringGesture(false)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: SecurityException) {
                    throw e
                } catch (e: Exception) {
                    val serviceLost = (e as? ShizukuUnavailableException)?.serviceLost != false
                    val a11y = if (serviceLost) E2AccessibilityService.awaitConnectedInstance(appContext, maxWaitMs = 600L) else null
                    if (a11y != null) {
                        val qc = a11y.readCurrentScreen(0L, forbidSelfPackage = false)
                        if (qc.blockedBySafetyFuse) throw SecurityException(qc.fuseReason)
                        displayId = 0
                        a11y.captureScreenJpegCompat(maxEdge = 1080, quality = 78) ?: return null
                    } else {
                        Log.w(TAG, "captureMainScreenJpeg failed: ${e.message}")
                        return null
                    }
                }
            }
            ActiveDriverTier.ACCESSIBILITY -> {
                val svc = E2AccessibilityService.awaitConnectedInstance(appContext) ?: return null
                val quickCheck = svc.readCurrentScreen(0L, forbidSelfPackage = false)
                if (quickCheck.blockedBySafetyFuse) throw SecurityException(quickCheck.fuseReason)
                svc.captureScreenJpegCompat(maxEdge = 1080, quality = 78) ?: return null
            }
            ActiveDriverTier.PORTAL -> {
                val quickCheck = readScreen(waitMs = 0L, forbidSelfPackage = false, taskId = taskId, isZh = isZh, publishObserved = false)
                if (quickCheck.blockedBySafetyFuse) throw SecurityException(quickCheck.fuseReason)
                val bytes = portalDriver.captureScreenshotJpeg(settings.portalPort, settings.portalToken) ?: return null
                val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
                bytes to (opts.outWidth.coerceAtLeast(1) to opts.outHeight.coerceAtLeast(1))
            }
            ActiveDriverTier.NONE -> return null
        }

        val (jpegBytes, dims) = captured
        if (jpegBytes.isEmpty()) return null

        if (tier == ActiveDriverTier.SHIZUKU_VIRTUAL && taskId != null && vSession != null) {
            onVirtualPreviewFrame?.invoke(taskId, vSession.displayId, dims.first, dims.second, jpegBytes)
        }

        val hash = computePerceptualDHash(jpegBytes)
        val prevHash = displayLastHashes.put(displayId, hash)
        val hamming = if (prevHash == null) 64 else java.lang.Long.bitCount(prevHash xor hash)
        val changed = prevHash == null || hamming >= DHASH_CHANGE_THRESHOLD

        val savedFile = runCatching {
            val scopeDirName = when {
                taskId != null && taskId > 0L -> taskId.toString()
                taskId != null && taskId < 0L -> "session_${-taskId}"
                else -> "main_screen"
            }
            val shotDir = File(appContext.filesDir, "workspace/tasks/$scopeDirName/screenshots")
            shotDir.mkdirs()
            val out = File(shotDir, "frame_${System.currentTimeMillis()}.jpg")
            out.writeBytes(jpegBytes)
            out
        }.getOrNull()

        return CapturedFrameResult(
            jpegBytes = jpegBytes,
            width = dims.first,
            height = dims.second,
            displayId = displayId,
            dHash = hash,
            hammingDiff = hamming,
            visualChanged = changed,
            savedFile = savedFile
        )
    }

    /**
     * Launches an installed app either onto an offscreen VirtualDisplay (`displayId > 0`)
     * without disturbing the user's physical main screen, or returns `null` so the caller uses main-screen launch.
     */
    suspend fun launchApp(
        targetQuery: String,
        resolvedPackage: String?,
        resolvedLabel: String?,
        taskId: Long? = null
    ): String? {
        if (resolvedPackage.isNullOrBlank()) return null
        val scopeId = effectiveVirtualScopeId(taskId) ?: return null
        val settings = settingsProvider()
        val shouldUseVirtual = taskVirtualSessions.containsKey(scopeId) ||
            settings.screenDriverMode == ScreenDriverMode.SHIZUKU_VIRTUAL ||
            (scopeId > 0L && settings.e2BotUseVirtualDisplay && settings.screenDriverMode == ScreenDriverMode.AUTO)
        val vSession = if (shouldUseVirtual) {
            ensureTaskVirtualSession(scopeId, reopenIfExpired = true)
        } else null
        if (vSession != null && shizukuHost.isReady()) {
            val ok = runCatching { shizukuHost.launchOnDisplay(resolvedPackage, vSession.displayId) }.getOrDefault(false)
            if (ok) {
                touchVirtualSession(scopeId)
                displayPackages[vSession.displayId] = resolvedPackage
                // Poll briefly until the newly launched window attaches to the VirtualDisplay & renders its first frame
                for (attempt in 0 until 3) {
                    delay(260L)
                    val hasWindow = runCatching {
                        shizukuHost.dumpHierarchyJson(vSession.displayId, 2_000L).optBoolean("hasRoot", false)
                    }.getOrDefault(false)
                    if (hasWindow) break
                }
                val capturedPreview = refreshVirtualPreviewQuietly(scopeId, vSession)
                if (!capturedPreview) {
                    delay(260L)
                    refreshVirtualPreviewQuietly(scopeId, vSession)
                }
                val label = resolvedLabel?.takeIf { it.isNotBlank() } ?: targetQuery
                return "已成功打开应用: $label ($resolvedPackage) [后台虚拟屏幕 Display #${vSession.displayId}]"
            }
        }
        return null
    }

    /**
     * Interactive 1-tap diagnostic verifying whether Android 13+ Shizuku VirtualDisplay can be created
     * and kept alive on the current device/ROM.
     */
    suspend fun runVirtualDisplaySelfTest(isZh: Boolean = true): String {
        if (android.os.Build.VERSION.SDK_INT < 33) {
            return if (isZh) "当前系统版本低于 Android 13 (API 33)，不支持后台离屏虚拟屏（将自动使用主屏模式）。"
            else "Offscreen VirtualDisplay requires Android 13 (API 33) or newer."
        }
        val st = shizukuHost.refreshState()
        if (st != ShizukuAccessState.ALLOWED) {
            return if (isZh) "Shizuku 尚未就绪或未授权（当前状态：$st），请先启动并授权 Shizuku。"
            else "Shizuku is not authorized (state: $st). Start and authorize Shizuku first."
        }
        var handle: ShizukuHostManager.VirtualSessionHandle? = null
        return try {
            val opened = shizukuHost.openVirtualSession()
            handle = opened
            val active = shizukuHost.isVirtualLeaseActive(opened.leaseId)
            lastVirtualDisplayError = ""
            if (opened.displayId > 0 && active) {
                if (isZh) {
                    "✓ 后台虚拟屏自检通过：成功创建独立离屏虚拟屏幕 Display #${opened.displayId}（${opened.width}×${opened.height}），不会抢占主屏幕！"
                } else {
                    "✓ Offscreen VirtualDisplay verified: Display #${opened.displayId} (${opened.width}x${opened.height}) is active!"
                }
            } else {
                if (isZh) "⚠ 虚拟屏已创建 (Display #${opened.displayId})，但租约状态未激活。"
                else "⚠ VirtualDisplay created (#${opened.displayId}) but lease reported inactive."
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val detail = e.message?.trim().orEmpty().ifBlank { e.javaClass.simpleName }
            lastVirtualDisplayError = detail
            if (isZh) "✕ 后台虚拟屏创建失败：$detail"
            else "✕ Offscreen VirtualDisplay failed: $detail"
        } finally {
            handle?.let { runCatching { shizukuHost.closeVirtualSession(it.leaseId) } }
        }
    }

    suspend fun returnToHostChat(botTaskId: Long? = null): Boolean {
        if (E2AccessibilityService.bringHostChatToFront(appContext, botTaskId)) {
            if (E2AccessibilityService.instance != null) return true
        }
        if (shizukuHost.isUsable()) {
            val component = "${appContext.packageName}/${appContext.packageName}.MainActivity"
            return runCatching { shizukuHost.launchOnDisplay(component, 0) }.getOrDefault(false)
        }
        return false
    }

    private suspend fun quickInspectForTier(
        tier: ActiveDriverTier,
        vSession: ShizukuHostManager.VirtualSessionHandle?,
        forbidSelfPackage: Boolean,
        taskId: Long?,
        isZh: Boolean
    ): ScreenSnapshotResult {
        val dm = appContext.resources.displayMetrics
        return when (tier) {
            ActiveDriverTier.SHIZUKU_VIRTUAL -> {
                val h = vSession!!
                readShizukuScreen(h.displayId, h.width, h.height, 0L, forbidSelfPackage = false, publishObserved = false, taskId = taskId)
            }
            ActiveDriverTier.SHIZUKU_MAIN -> {
                readShizukuScreen(0, dm.widthPixels.coerceAtLeast(1), dm.heightPixels.coerceAtLeast(1), 0L, forbidSelfPackage, publishObserved = false, taskId = null)
            }
            else -> readScreen(waitMs = 0L, forbidSelfPackage = forbidSelfPackage, taskId = taskId, isZh = isZh, publishObserved = false)
        }
    }

    private suspend fun readShizukuScreen(
        displayId: Int,
        fallbackW: Int,
        fallbackH: Int,
        waitMs: Long,
        forbidSelfPackage: Boolean,
        publishObserved: Boolean = true,
        taskId: Long? = null
    ): ScreenSnapshotResult {
        if (waitMs > 0L) {
            delay(waitMs.coerceIn(40L, 2_500L))
        }
        var dumped = shizukuHost.dumpHierarchyJson(displayId, 5_000L)
        if (forbidSelfPackage && dumped.optString("packageName") == appContext.packageName) {
            delay(420L)
            dumped = shizukuHost.dumpHierarchyJson(displayId, 5_000L)
        }

        if (!dumped.optBoolean("ok", false)) {
            val detail = dumped.optString("detail", "服务未响应")
            if (displayId > 0 && taskId != null && isLeaseInactiveDetail(detail)) {
                val reopened = ensureTaskVirtualSession(taskId, reopenIfExpired = true)
                if (reopened != null && reopened.displayId != displayId) {
                    return readShizukuScreen(
                        displayId = reopened.displayId,
                        fallbackW = reopened.width,
                        fallbackH = reopened.height,
                        waitMs = 80L,
                        forbidSelfPackage = false,
                        publishObserved = publishObserved,
                        taskId = taskId
                    )
                }
            }
            return ScreenSnapshotResult(
                blockedBySafetyFuse = false,
                packageName = displayPackages[displayId].orEmpty().ifBlank { "unknown" },
                screenWidth = fallbackW,
                screenHeight = fallbackH,
                nodes = emptyList(),
                formattedTree = "通过 Shizuku 读取屏幕控件树失败：$detail"
            )
        }

        if (displayId > 0) touchVirtualSession(taskId)

        if (!dumped.optBoolean("hasRoot", false)) {
            return ScreenSnapshotResult(
                blockedBySafetyFuse = false,
                packageName = displayPackages[displayId].orEmpty().ifBlank { "unknown" },
                screenWidth = fallbackW,
                screenHeight = fallbackH,
                nodes = emptyList(),
                formattedTree = if (displayId > 0) {
                    "当前后台虚拟屏幕 (Display #$displayId) 尚未打开任何应用窗口，请先调用 open_app 启动目标应用。"
                } else {
                    "无法获取当前活动窗口控件树（屏幕可能处于锁屏或正在切换动画中，请稍后重试）。"
                }
            )
        }

        val fgPkg = dumped.optString("packageName").trim().ifBlank {
            displayPackages[displayId].orEmpty().ifBlank { "unknown" }
        }
        displayPackages[displayId] = fgPkg

        val screenW = dumped.optInt("rootWidth", fallbackW).coerceAtLeast(fallbackW.coerceAtMost(320))
            .let { if (it in 240..4000) maxOf(it, fallbackW) else fallbackW }
        val screenH = dumped.optInt("rootHeight", fallbackH).coerceAtLeast(fallbackH.coerceAtMost(320))
            .let { if (it in 240..5000) maxOf(it, fallbackH) else fallbackH }

        if (forbidSelfPackage && fgPkg == appContext.packageName) {
            if (publishObserved) displayNodeCaches.remove(displayId)
            return ScreenSnapshotResult(
                blockedBySafetyFuse = false,
                packageName = fgPkg,
                screenWidth = screenW,
                screenHeight = screenH,
                nodes = emptyList(),
                formattedTree = "当前前台窗口仍为 E2 Core 自身页面（并非外部目标应用）。请先调用 open_app 打开需要操作的目标应用，不要操作 E2 Core 自身界面。"
            )
        }

        val rawNodes = parseShizukuNodesJson(dumped)
        val winId = dumped.optInt("windowId", -1)
        val snap = ScreenTreeExtractor.buildSnapshot(fgPkg, screenW, screenH, rawNodes).copy(windowId = winId)
        if (publishObserved) {
            cacheNodes(displayId, if (snap.blockedBySafetyFuse) emptyList() else snap.nodes)
        }
        return snap
    }

    private suspend fun handlePossibleExpiredVirtualLease(
        taskId: Long?,
        detail: String,
        isZh: Boolean
    ): String? {
        val scopeId = effectiveVirtualScopeId(taskId) ?: return null
        if (!isLeaseInactiveDetail(detail)) return null
        val reopened = ensureTaskVirtualSession(scopeId, reopenIfExpired = true)
        return if (reopened != null) {
            if (isZh) {
                "后台虚拟屏幕因空闲超时已自动重建 (Display #${reopened.displayId})，请先调用 ui_read_screen 或 open_app 后再继续操作。"
            } else {
                "Offscreen VirtualDisplay was recreated after idle timeout (Display #${reopened.displayId}); call ui_read_screen or open_app before continuing."
            }
        } else {
            if (isZh) "后台虚拟屏幕会话已过期且无法重新创建：$detail" else "Offscreen VirtualDisplay lease expired and could not be reopened: $detail"
        }
    }

    private suspend fun recoverOrFormatActionFailure(
        tier: ActiveDriverTier,
        taskId: Long?,
        error: Exception,
        observation: ScreenObservation?,
        isZh: Boolean,
        accessibilityFallback: suspend (E2AccessibilityService) -> String
    ): String {
        val uncertain = (error as? ShizukuUnavailableException)?.inputUncertain == true
        if (uncertain) {
            observation?.toolStatus = Status.UNKNOWN
            return if (isZh) {
                "Shizuku 服务在执行动作期间中断（${error.message}），无法确认动作是否已生效；请先调用 ui_read_screen 检查当前界面，避免重复操作。"
            } else {
                "Shizuku disconnected mid-action (${error.message}); call ui_read_screen to verify the screen before retrying."
            }
        }

        if (tier == ActiveDriverTier.SHIZUKU_VIRTUAL && taskId != null) {
            handlePossibleExpiredVirtualLease(taskId, error.message.orEmpty(), isZh)?.let { return it }
            if ((error as? ShizukuUnavailableException)?.serviceLost == true) {
                unregisterTaskVirtualSession(taskId)
            }
        }

        if (tier == ActiveDriverTier.SHIZUKU_MAIN && settingsProvider().screenDriverMode != ScreenDriverMode.ACCESSIBILITY) {
            val a11y = E2AccessibilityService.awaitConnectedInstance(appContext, maxWaitMs = 600L)
            if (a11y != null) {
                Log.w(TAG, "Shizuku action failed before dispatch (${error.message}); falling back to Accessibility")
                return accessibilityFallback(a11y)
            }
        }

        observation?.toolStatus = Status.FAILED
        return shizukuFailureMessage(error, isZh)
    }

    private fun syncMainCacheToAccessibilityIfNeeded(svc: E2AccessibilityService, nodeId: Int) {
        if (nodeId <= 0 || svc.getCachedNode(nodeId) != null) return
        val cached = displayNodeCaches[0]?.values?.toList().orEmpty()
        if (cached.isEmpty()) return
        val dm = appContext.resources.displayMetrics
        svc.publishObserved(
            ScreenSnapshotResult(
                blockedBySafetyFuse = false,
                packageName = displayPackages[0].orEmpty(),
                screenWidth = dm.widthPixels.coerceAtLeast(1),
                screenHeight = dm.heightPixels.coerceAtLeast(1),
                nodes = cached,
                formattedTree = ""
            )
        )
    }

    private fun shizukuFailureSnapshot(
        displayId: Int,
        w: Int,
        h: Int,
        error: Exception,
        isZh: Boolean
    ): ScreenSnapshotResult = ScreenSnapshotResult(
        blockedBySafetyFuse = false,
        packageName = displayPackages[displayId].orEmpty().ifBlank { "unknown" },
        screenWidth = w,
        screenHeight = h,
        nodes = emptyList(),
        formattedTree = shizukuFailureMessage(error, isZh)
    )

    private fun shizukuFailureMessage(error: Exception, isZh: Boolean): String {
        val detail = error.message?.trim().orEmpty().ifBlank { error.javaClass.simpleName }
        return if (isZh) {
            "Shizuku 特权屏幕服务调用失败（$detail）。请确认 Shizuku（无线调试/Root）处于运行状态，或在「设置 -> 插件 -> 跨应用屏幕自动化」同时开启原生无障碍服务作为热备回退。"
        } else {
            "Shizuku screen service failed ($detail). Verify Shizuku is running or enable E2 Core Accessibility Service as an automatic fallback."
        }
    }

    private suspend fun refreshVirtualPreviewQuietly(
        taskId: Long?,
        handle: ShizukuHostManager.VirtualSessionHandle
    ): Boolean {
        if (taskId == null || taskId <= 0L || onVirtualPreviewFrame == null) return false
        return runCatching {
            val (bytes, dims) = shizukuHost.captureVirtualJpeg(handle.leaseId, maxEdge = 540, quality = 68)
            if (bytes.isNotEmpty()) {
                touchVirtualSession(taskId)
                onVirtualPreviewFrame?.invoke(taskId, handle.displayId, dims.first, dims.second, bytes)
                true
            } else false
        }.getOrDefault(false)
    }

    private fun cacheNodes(displayId: Int, nodes: List<IndexedUiNode>) {
        val map = displayNodeCaches.getOrPut(displayId) { ConcurrentHashMap() }
        map.clear()
        for (n in nodes) {
            map[n.id] = n
        }
    }

    private fun unavailableSnapshot(
        w: Int,
        h: Int,
        isZh: Boolean,
        portalFailed: Boolean = false
    ): ScreenSnapshotResult = ScreenSnapshotResult(
        blockedBySafetyFuse = false,
        packageName = "unknown",
        screenWidth = w,
        screenHeight = h,
        nodes = emptyList(),
        formattedTree = if (portalFailed) {
            if (isZh) "无法连接本地 Portal 服务 (127.0.0.1)，请检查端口或切换至「智能优选 / Shizuku / 原生无障碍」模式。"
            else "Cannot reach local Portal HTTP server on 127.0.0.1."
        } else {
            driverMissingMessage(isZh)
        }
    )

    fun driverMissingMessage(isZh: Boolean): String {
        val zombie = E2AccessibilityService.isZombieDisconnected(appContext)
        val shizukuState = shizukuHost.refreshState()
        return when {
            shizukuState == ShizukuAccessState.PERMISSION_REQUIRED || shizukuState == ShizukuAccessState.PERMISSION_DENIED -> {
                if (isZh) {
                    "检测到本机已启动 Shizuku 服务，但尚未授权给 E2 Core。请在 E2 Core「设置 -> 插件 -> 跨应用屏幕自动化」点击「一键授权 Shizuku」（或开启无障碍服务）后再试。"
                } else {
                    "Shizuku is running on this device, please tap 'Authorize Shizuku' in E2 Core Settings -> Plugins -> Cross-App UI Automation (or enable Accessibility)."
                }
            }
            zombie -> {
                if (isZh) {
                    "检测到系统无障碍服务处于「假开启（已掉线）」状态。强烈建议在设置中开启「Shizuku 特权屏幕引擎」（彻底免除掉线问题），或前往系统无障碍设置将 E2 Core 关闭再重开一次。"
                } else {
                    "E2 Core Accessibility Service is in a disconnected zombie state. Enable Shizuku Screen Engine in Settings for zero-drop control, or toggle E2 Core Accessibility OFF and ON."
                }
            }
            else -> {
                if (isZh) {
                    "尚未启用任何屏幕自动化驱动。请在 E2 Core「设置 -> 插件 -> 跨应用屏幕自动化」授权「Shizuku 特权引擎」（推荐，支持后台虚拟屏与防掉线）或开启「原生无障碍服务」。"
                } else {
                    "No screen automation driver is active. Authorize Shizuku Engine (recommended) or enable E2 Core Accessibility Service in Settings -> Plugins."
                }
            }
        }
    }

    companion object {
        private const val TAG = "E2ScreenRouter"
        const val DHASH_CHANGE_THRESHOLD = 4
        const val DEFAULT_CHAT_VIRTUAL_SCOPE_ID = -999_999L
        private const val LEASE_RECHECK_INTERVAL_MS = 15_000L

        internal fun isLeaseInactiveDetail(detail: String): Boolean =
            (detail.contains("lease", ignoreCase = true) && detail.contains("not active", ignoreCase = true)) ||
                detail.contains("Virtual display is closed", ignoreCase = true)

        internal fun parseShizukuNodesJson(dumped: JSONObject): List<RawUiNodeData> {
            val arr = dumped.optJSONArray("nodes") ?: return emptyList()
            val out = ArrayList<RawUiNodeData>(arr.length())
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val pathArr = obj.optJSONArray("path")
                val pathList = if (pathArr != null) {
                    List(pathArr.length()) { idx -> pathArr.optInt(idx) }
                } else emptyList()

                out.add(
                    RawUiNodeData(
                        className = obj.optString("cls"),
                        packageName = obj.optString("pkg"),
                        text = obj.optString("txt"),
                        contentDesc = obj.optString("desc"),
                        hintText = obj.optString("hint"),
                        viewIdName = obj.optString("vid"),
                        bounds = Rect(
                            obj.optInt("l", 0),
                            obj.optInt("t", 0),
                            obj.optInt("r", 0),
                            obj.optInt("b", 0)
                        ),
                        clickable = obj.optBoolean("clk", false),
                        longClickable = obj.optBoolean("lclk", false),
                        editable = obj.optBoolean("edt", false),
                        scrollable = obj.optBoolean("scr", false),
                        checkable = obj.optBoolean("chk", false),
                        checked = obj.optBoolean("chkd", false),
                        selected = obj.optBoolean("sel", false),
                        isPassword = obj.optBoolean("pwd", false),
                        visible = obj.optBoolean("vis", true),
                        enabled = obj.optBoolean("ena", true),
                        path = pathList,
                        parentSignature = obj.optString("psig"),
                        siblingSignature = obj.optString("ssig")
                    )
                )
            }
            return out
        }

        internal fun computeSwipeCoords(
            direction: String,
            startX: Int,
            startY: Int,
            endX: Int,
            endY: Int,
            w: Int,
            h: Int
        ): IntArray? {
            if (startX >= 0 && startY >= 0 && endX >= 0 && endY >= 0) {
                return intArrayOf(
                    startX.coerceIn(1, (w - 1).coerceAtLeast(1)),
                    startY.coerceIn(1, (h - 1).coerceAtLeast(1)),
                    endX.coerceIn(1, (w - 1).coerceAtLeast(1)),
                    endY.coerceIn(1, (h - 1).coerceAtLeast(1))
                )
            }
            return when (direction.trim().lowercase()) {
                "up", "scroll_down" -> intArrayOf(w / 2, (h * 0.76f).toInt(), w / 2, (h * 0.24f).toInt())
                "down", "scroll_up" -> intArrayOf(w / 2, (h * 0.26f).toInt(), w / 2, (h * 0.78f).toInt())
                "left" -> intArrayOf((w * 0.85f).toInt(), h / 2, (w * 0.15f).toInt(), h / 2)
                "right" -> intArrayOf((w * 0.15f).toInt(), h / 2, (w * 0.85f).toInt(), h / 2)
                else -> null
            }
        }

        /**
         * 64-bit 8x8 horizontal difference hash (dHash) for fast, allocation-light visual change gating
         * inspired by `walidboulanouar/freefall`'s Change-Gated Capture pipeline.
         */
        internal fun computePerceptualDHash(jpegBytes: ByteArray): Long {
            val decoded = runCatching {
                BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size)
            }.getOrNull() ?: return jpegBytes.contentHashCode().toLong()

            val tiny = try {
                Bitmap.createScaledBitmap(decoded, 9, 8, true)
            } finally {
                if (!decoded.isRecycled) decoded.recycle()
            }

            return try {
                computeDHashFrom9x8Bitmap(tiny)
            } finally {
                if (!tiny.isRecycled) tiny.recycle()
            }
        }

        internal fun computeDHashFrom9x8Bitmap(bitmap9x8: Bitmap): Long {
            var hash = 0L
            var bit = 0
            for (y in 0 until 8) {
                var prevLum = luminance(bitmap9x8.getPixel(0, y))
                for (x in 1..8) {
                    val curLum = luminance(bitmap9x8.getPixel(x, y))
                    if (curLum > prevLum) {
                        hash = hash or (1L shl bit)
                    }
                    prevLum = curLum
                    bit++
                }
            }
            return hash
        }

        private fun luminance(argb: Int): Int =
            (Color.red(argb) * 299 + Color.green(argb) * 587 + Color.blue(argb) * 114) / 1000
    }
}
