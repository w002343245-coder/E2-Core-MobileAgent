package com.agent.lite

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.app.ActivityManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Path
import android.graphics.Rect
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap

data class RawUiNodeData(
    val className: String,
    val packageName: String,
    val text: String,
    val contentDesc: String,
    val hintText: String,
    val viewIdName: String,
    val bounds: Rect,
    val clickable: Boolean,
    val longClickable: Boolean,
    val editable: Boolean,
    val scrollable: Boolean,
    val checkable: Boolean,
    val checked: Boolean,
    val selected: Boolean,
    val isPassword: Boolean,
    // GPT-6.3 ASTRA [GROUNDING] BEGIN
    // Purpose: E2AccessibilityService adapter
    val visible: Boolean,
    val enabled: Boolean = true,
    val path: List<Int> = emptyList(),
    val parentSignature: String = "",
    val siblingSignature: String = "",
    val focused:Boolean = false
)
    // GPT-6.3 ASTRA [GROUNDING] END

data class IndexedUiNode(
    val id: Int,
    val shortType: String,
    val label: String,
    val viewId: String,
    val bounds: Rect,
    val centerX: Int,
    val centerY: Int,
    val clickable: Boolean,
    val editable: Boolean,
    val scrollable: Boolean,
    // GPT-6.3 ASTRA [GROUNDING] BEGIN
    // Purpose: E2AccessibilityService adapter
    val checked: Boolean,
    val source: RawUiNodeData? = null
)
    // GPT-6.3 ASTRA [GROUNDING] END

data class ScreenSnapshotResult(
    val blockedBySafetyFuse: Boolean,
    val fuseReason: String = "",
    val packageName: String,
    val screenWidth: Int,
    val screenHeight: Int,
    val nodes: List<IndexedUiNode>,
    // GPT-6.3 ASTRA [GROUNDING] BEGIN
    // Purpose: E2AccessibilityService adapter
    val formattedTree: String,
    val windowId: Int = -1
)
    // GPT-6.3 ASTRA [GROUNDING] END

/**
 * Pure, unit-testable UI control tree formatter & financial/password safety fuse.
 */
object ScreenTreeExtractor {

    private const val MAX_INDEXED_NODES = 75

    private val HIGH_RISK_PAYMENT_PHRASES = listOf(
        "请输入支付密码",
        "输入支付密码",
        "指纹支付",
        "面容支付",
        "确认付款",
        "立即支付",
        "转账金额",
        "Enter payment password",
        "Confirm payment"
    )

    private val DEDICATED_PAYMENT_PACKAGES = setOf(
        "com.eg.android.AlipayGphone",
        "com.unionpay"
    )

    fun buildSnapshot(
        foregroundPkg: String,
        screenW: Int,
        screenH: Int,
        rawNodes: List<RawUiNodeData>
    ): ScreenSnapshotResult {
        // 1. Hard Safety Fuse: detect password fields or active payment checkout prompts
        for (n in rawNodes) {
            if (!n.visible) continue
            if (n.isPassword) {
                val msg = "【安全护栏拦截】检测到当前界面包含密码输入框（包名: $foregroundPkg），已自动熔断停止屏幕读取与自动化操作，请由用户本人手动输入。"
                return ScreenSnapshotResult(
                    blockedBySafetyFuse = true,
                    fuseReason = msg,
                    packageName = foregroundPkg,
                    screenWidth = screenW,
                    screenHeight = screenH,
                    nodes = emptyList(),
                    formattedTree = msg
                )
            }
            val combined = "${n.text} ${n.contentDesc}"
            if (HIGH_RISK_PAYMENT_PHRASES.any { phrase -> combined.contains(phrase, ignoreCase = true) } ||
                (foregroundPkg in DEDICATED_PAYMENT_PACKAGES && combined.contains("付款"))
            ) {
                val msg = "【安全护栏拦截】检测到当前处于支付收银或资金确认界面（包名: $foregroundPkg），已自动熔断暂停自动化操作，请由用户本人确认。"
                return ScreenSnapshotResult(
                    blockedBySafetyFuse = true,
                    fuseReason = msg,
                    packageName = foregroundPkg,
                    screenWidth = screenW,
                    screenHeight = screenH,
                    nodes = emptyList(),
                    formattedTree = msg
                )
            }
        }

        // 2. Prune invisible, tiny decorative containers, and deduplicate identical overlapping wrappers
        val indexed = ArrayList<IndexedUiNode>()
        val seenSignatures = HashSet<String>()

        for (n in rawNodes) {
            if (!n.visible) continue
            val w = n.bounds.width()
            val h = n.bounds.height()
            if (w <= 4 || h <= 4) continue
            if (n.bounds.right <= 0 || n.bounds.bottom <= 0 || n.bounds.left >= screenW || n.bounds.top >= screenH) continue

            val primaryLabel = when {
                n.text.isNotBlank() && n.contentDesc.isNotBlank() && !n.text.equals(n.contentDesc, ignoreCase = true) ->
                    "${n.text} (${n.contentDesc})"
                n.text.isNotBlank() -> n.text
                n.contentDesc.isNotBlank() -> n.contentDesc
                n.hintText.isNotBlank() -> "提示:${n.hintText}"
                else -> ""
            }.replace('\n', ' ').trim().take(90)

            val isInteractive = n.clickable || n.editable || n.scrollable || n.checkable || n.longClickable
            if (!isInteractive && primaryLabel.isEmpty()) continue

            val shortType = simplifyClassName(n.className, n.editable, n.clickable)
            val shortViewId = n.viewIdName.substringAfterLast('/').take(32)

            // Skip empty layout wrappers that have neither label nor meaningful viewId unless scrollable
            if (primaryLabel.isEmpty() && shortViewId.isEmpty() && !n.scrollable && !n.editable) continue

            val cx = n.bounds.centerX().coerceIn(0, screenW)
            val cy = n.bounds.centerY().coerceIn(0, screenH)
            val sig = "$shortType|$primaryLabel|$cx|$cy|${n.clickable}|${n.editable}"
            if (!seenSignatures.add(sig)) continue

            indexed.add(
                IndexedUiNode(
                    id = indexed.size + 1,
                    shortType = shortType,
                    label = primaryLabel,
                    viewId = shortViewId,
                    bounds = Rect(n.bounds),
                    centerX = cx,
                    centerY = cy,
                    clickable = n.clickable || n.longClickable,
                    editable = n.editable,
                    scrollable = n.scrollable,
                    // GPT-6.3 ASTRA [GROUNDING] BEGIN
                    // Purpose: E2AccessibilityService adapter
                    checked = n.checked,
                    source = n
                    // GPT-6.3 ASTRA [GROUNDING] END
                )
            )
            if (indexed.size >= MAX_INDEXED_NODES) break
        }

        val rendered = buildString {
            appendLine("当前屏幕状态：前台包名=$foregroundPkg | 分辨率=${screenW}x${screenH} | 识别节点=${indexed.size}")
            if (indexed.isEmpty()) {
                append("（当前窗口未暴露标准无障碍节点，可能为游戏/自绘页面；可尝试按屏幕比例坐标点击或滑动）")
            } else {
                for (item in indexed) {
                    val tags = ArrayList<String>(3)
                    if (item.clickable) tags.add("可点")
                    if (item.editable) tags.add("可输入")
                    if (item.scrollable) tags.add("可滚")
                    if (item.checked) tags.add("已勾选")
                    val tagPart = if (tags.isEmpty()) "" else "[${tags.joinToString(",")}]"
                    val labelPart = if (item.label.isNotEmpty()) " \"${item.label}\"" else ""
                    val idPart = if (item.viewId.isNotEmpty()) " id=${item.viewId}" else ""
                    appendLine("[#${item.id}] ${item.shortType}$tagPart$labelPart$idPart @(${item.centerX},${item.centerY})")
                }
            }
        }.trim()

        return ScreenSnapshotResult(
            blockedBySafetyFuse = false,
            packageName = foregroundPkg,
            screenWidth = screenW,
            screenHeight = screenH,
            nodes = indexed,
            formattedTree = rendered
        )
    }

    private fun simplifyClassName(raw: String, editable: Boolean, clickable: Boolean): String {
        val simple = raw.substringAfterLast('.')
        return when {
            editable || simple.contains("EditText", true) -> "EditText"
            simple.contains("Button", true) -> "Button"
            simple.contains("Switch", true) || simple.contains("Toggle", true) -> "Switch"
            simple.contains("CheckBox", true) -> "CheckBox"
            simple.contains("Image", true) -> "Image"
            simple.contains("Recycler", true) || simple.contains("ListView", true) || simple.contains("ScrollView", true) -> "Scroll"
            simple.contains("TextView", true) -> "Text"
            clickable -> "ClickView"
            else -> simple.ifBlank { "View" }
        }
    }
}

/**
 * Native Android AccessibilityService powering cross-app UI control tree reading & simulated gestures.
 */
class E2AccessibilityService : AccessibilityService() {

    @Volatile private var cachedNodeMap = emptyMap<Int,IndexedUiNode>()

    @Volatile
    private var lastKnownPackage: String = ""

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val pkg = event?.packageName?.toString()
        if (!pkg.isNullOrBlank() && pkg != packageName) {
        // GPT-6.3 ASTRA [E2-V2-EVENT] BEGIN
        // Purpose: dispatch through existing Android components
            if (lastKnownPackage != pkg && event?.eventType==AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED)
                EventsV2.emit(this,"APPLICATION",pkg)
        // GPT-6.3 ASTRA [E2-V2-EVENT] END
            lastKnownPackage = pkg
        }
    }

    override fun onInterrupt() {
        E2FloatingOverlay.dismiss()
    }

    override fun onUnbind(intent: Intent?): Boolean {
        if (instance === this) {
            instance = null
        }
        E2FloatingOverlay.dismiss()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        if (instance === this) {
            instance = null
        }
        E2FloatingOverlay.dismiss()
        super.onDestroy()
    }

    fun getCachedNode(nodeId: Int): IndexedUiNode? = cachedNodeMap[nodeId]

    // GPT-6.3 ASTRA [VERIFICATION] BEGIN
    // Purpose: E2AccessibilityService adapter
    fun currentPackage(): String? = findTargetApplicationRoot()?.packageName?.toString()

    fun peekForegroundPackage(): String {
    // GPT-6.3 ASTRA [VERIFICATION] END
        val livePkg = findTargetApplicationRoot()?.packageName?.toString()?.trim().orEmpty()
        return if (livePkg.isNotEmpty()) livePkg else lastKnownPackage
    }

    suspend fun readCurrentScreen(
        settleWaitMs: Long = 350L,
        forbidSelfPackage: Boolean = false
    ): ScreenSnapshotResult {
        if (settleWaitMs > 0L) {
            delay(settleWaitMs.coerceIn(50L, 2500L))
        }
        val dm = resources.displayMetrics
        val screenW = dm.widthPixels.coerceAtLeast(1)
        val screenH = dm.heightPixels.coerceAtLeast(1)

        var root = findTargetApplicationRoot()
        if (forbidSelfPackage && root?.packageName?.toString() == packageName) {
            // Wait briefly in case transition from E2 Core Task Detail to target app is finishing
            delay(450L)
            root = findTargetApplicationRoot()
        }

        if (root == null) {
            return ScreenSnapshotResult(
                blockedBySafetyFuse = false,
                packageName = lastKnownPackage.ifBlank { "unknown" },
                screenWidth = screenW,
                screenHeight = screenH,
                nodes = emptyList(),
                formattedTree = "无法获取当前活动窗口控件树（屏幕可能处于锁屏或正在切换动画中，请稍后重试）。"
            )
        }

        val fgPkg = root.packageName?.toString()?.takeIf { it.isNotBlank() }
            ?: lastKnownPackage.ifBlank { "unknown" }

        if (forbidSelfPackage && fgPkg == packageName) {
            return ScreenSnapshotResult(
                blockedBySafetyFuse = false,
                packageName = fgPkg,
                screenWidth = screenW,
                screenHeight = screenH,
                nodes = emptyList(),
                formattedTree = "当前前台窗口仍为 E2 Core 自身页面（并非外部目标应用）。请先调用 open_app 打开需要操作的目标应用，不要操作 E2 Core 自身界面。"
            )
        }

        val rawList = ArrayList<RawUiNodeData>(128)
        collectRawNodesDfs(root, rawList, depth = 0)

        // GPT-6.3 ASTRA [GROUNDING] BEGIN
        // Purpose: E2AccessibilityService adapter
        val snapshot = ScreenTreeExtractor.buildSnapshot(fgPkg, screenW, screenH, rawList).copy(windowId = root.windowId)
        // GPT-6.3 ASTRA [GROUNDING] END
        return snapshot
    }
    // GPT [E2-RUNTIME-SIMPLIFY] P0-15 BEGIN
    // Purpose: 仅模型观察更新编号缓存，实时检查和验证使用局部快照。
    internal fun publishObserved(screen:ScreenSnapshotResult) {
        cachedNodeMap = if (screen.blockedBySafetyFuse) emptyMap() else screen.nodes.associateBy { it.id }
    }
    // GPT [E2-RUNTIME-SIMPLIFY] P0-15 END

    // GPT-6.3 ASTRA [GROUNDING] BEGIN
    // Purpose: E2AccessibilityService adapter
    private fun checkedLive(root: AccessibilityNodeInfo, screen: ScreenSnapshotResult,
        target: IndexedUiNode): AccessibilityNodeInfo? {
        val r = target.source ?: return null
        if (root.windowId != screen.windowId || root.packageName?.toString() != screen.packageName) return null
        var live = root
        for (index in r.path) live = live.getChild(index) ?: return null
        if (!live.refresh() || !live.isVisibleToUser || !live.isEnabled || live.isPassword ||
            live.viewIdResourceName.orEmpty() != r.viewIdName || live.className?.toString() != r.className ||
            live.text?.toString().orEmpty() != r.text || live.contentDescription?.toString().orEmpty() != r.contentDesc ||
            live.isEditable != r.editable || live.isClickable != r.clickable) return null
        return live
    }

    suspend fun performTap(
    // GPT-6.3 ASTRA [GROUNDING] END
        nodeId: Int,
        explicitX: Int,
        explicitY: Int,
        // GPT-6.3 ASTRA [GROUNDING] BEGIN
        // Purpose: E2AccessibilityService adapter
        longPress: Boolean,
        forbidSelfPackage: Boolean = false,
        observation: ScreenObservation? = null
        // GPT-6.3 ASTRA [GROUNDING] END
    ): String {
        val dm = resources.displayMetrics
        val screenW = dm.widthPixels.coerceAtLeast(1)
        val screenH = dm.heightPixels.coerceAtLeast(1)

        // Safety pre-check before touching screen
        val quickCheck = readCurrentScreen(settleWaitMs = 0L, forbidSelfPackage = forbidSelfPackage)
        if (quickCheck.blockedBySafetyFuse) return quickCheck.fuseReason
        if (forbidSelfPackage && quickCheck.packageName == packageName) {
            return "已拦截：当前前台为 E2 Core 自身界面而非外部目标应用，请先调用 open_app 打开目标应用。"
        }

        if (nodeId > 0) {
            // GPT-6.3 ASTRA [GROUNDING] BEGIN
            // Purpose: E2AccessibilityService adapter
            val target = if (observation?.strict == true && observation.observed != null) {
                observation.resolve(nodeId, quickCheck) ?: run {
                    val cached = cachedNodeMap[nodeId]
                    val allowIconFallback = cached != null &&
                        cached.viewId.isBlank() &&
                        cached.source?.text.isNullOrBlank() &&
                        cached.source?.contentDesc.isNullOrBlank() &&
                        quickCheck.nodes.any {
                            it.shortType == cached.shortType &&
                                kotlin.math.abs(it.centerX - cached.centerX) <= 28 &&
                                kotlin.math.abs(it.centerY - cached.centerY) <= 28
                        }
                    if (allowIconFallback) cached else return "定位失败 ${observation.status}，请重新读屏"
                }
            } else {
                cachedNodeMap[nodeId]
                    ?: return "未找到节点 #$nodeId，请先重新调用 ui_read_screen 获取最新控件树编号。"
            }
            // GPT-6.3 ASTRA [GROUNDING] END

            // 1) Try reliable semantic AccessibilityNodeInfo click (including parent-row bubbling) first
            val root = findTargetApplicationRoot()
            if (root == null || root.windowId != quickCheck.windowId || root.packageName?.toString() != quickCheck.packageName)
                return "定位失败，窗口已切换，请重新读屏"
            run {
                val liveNode = checkedLive(root, quickCheck, target) ?: findBestMatchingLiveNode(root, target)
                if (liveNode?.isPassword == true) return "【安全护栏拦截】目标控件为密码框，已拒绝自动点击"
                if (liveNode != null) {
                    val action = if (longPress) AccessibilityNodeInfo.ACTION_LONG_CLICK else AccessibilityNodeInfo.ACTION_CLICK
                    if (performActionUpHierarchy(liveNode, action, maxHops = 3)) {
                        return "已点击节点 [#${target.id}] ${target.label.ifBlank { target.shortType }}"
                    }
                } else if (target.label.isNotBlank() || target.viewId.isNotBlank()) {
                    // Named semantic node disappeared between quickCheck and live root traversal
                    val stillInQuickCheck = quickCheck.nodes.any {
                        it.label == target.label &&
                            it.viewId == target.viewId &&
                            kotlin.math.abs(it.centerX - target.centerX) <= 24 &&
                            kotlin.math.abs(it.centerY - target.centerY) <= 24
                    }
                    if (!stillInQuickCheck) return "定位失败，控件已变化，请重新读屏"
                }
            }

            // 2) Fallback to coordinate touch gesture at node center (Compose / Flutter / Mini-program / pure-icon views)
            val ok = dispatchTouchStroke(
                startX = target.centerX.toFloat(),
                startY = target.centerY.toFloat(),
                endX = target.centerX.toFloat(),
                endY = target.centerY.toFloat(),
                durationMs = if (longPress) 620L else 75L
            )
            return if (ok) {
                "已通过手势坐标点击节点 [#${target.id}] (${target.centerX}, ${target.centerY})"
            } else {
                "点击节点 [#${target.id}] 失败（系统拒绝注入手势）"
            }
        }

        // GPT-6.3 ASTRA [GROUNDING] BEGIN
        // Purpose: E2AccessibilityService adapter
        if (explicitX < 0 || explicitY < 0) {
        // GPT-6.3 ASTRA [GROUNDING] END
            return "参数错误：请提供有效的 node_id（如 3）或屏幕像素坐标 x, y。"
        }

        val cx = explicitX.coerceIn(1, screenW - 1)
        val cy = explicitY.coerceIn(1, screenH - 1)
        val ok = dispatchTouchStroke(
            startX = cx.toFloat(),
            startY = cy.toFloat(),
            endX = cx.toFloat(),
            endY = cy.toFloat(),
            durationMs = if (longPress) 620L else 75L
        )
        return if (ok) "已在坐标 ($cx, $cy) 执行${if (longPress) "长按" else "点击"}" else "坐标点击执行失败"
    }

    suspend fun performInputText(
        nodeId: Int,
        text: String,
        // GPT-6.3 ASTRA [GROUNDING] BEGIN
        // Purpose: E2AccessibilityService adapter
        submitEnter: Boolean,
        forbidSelfPackage: Boolean = false,
        observation: ScreenObservation? = null
        // GPT-6.3 ASTRA [GROUNDING] END
    ): String {
        val quickCheck = readCurrentScreen(settleWaitMs = 0L, forbidSelfPackage = forbidSelfPackage)
        if (quickCheck.blockedBySafetyFuse) return quickCheck.fuseReason
        if (forbidSelfPackage && quickCheck.packageName == packageName) {
            return "已拦截：当前前台为 E2 Core 自身界面而非外部目标应用，请先调用 open_app 打开目标应用。"
        }

        val root = findTargetApplicationRoot()
            ?: return "无法获取当前屏幕窗口，输入失败"

        // GPT-6.3 ASTRA [GROUNDING] BEGIN
        // Purpose: E2AccessibilityService adapter
        var targetLive: AccessibilityNodeInfo? = null
        if (nodeId > 0) {
            val match = (if (observation?.strict == true && observation.observed != null) {
                observation.resolve(nodeId, quickCheck) ?: cachedNodeMap[nodeId]?.takeIf {
                    it.viewId.isBlank() && it.source?.text.isNullOrBlank() && it.source?.contentDesc.isNullOrBlank()
                }
            } else {
                cachedNodeMap[nodeId] ?: quickCheck.nodes.firstOrNull { it.id == nodeId }
            }) ?: return "定位失败，请重新读屏"
            if (root.windowId != quickCheck.windowId || root.packageName?.toString() != quickCheck.packageName)
                return "定位失败，窗口已切换，请重新读屏"
            targetLive = checkedLive(root, quickCheck, match) ?: findBestMatchingLiveNode(root, match)
            if (targetLive == null || !targetLive.isEditable) return "定位失败，请先点击并重新读取输入框。"
        }

        if (targetLive == null) {
            targetLive = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                ?: findFirstEditableLiveNode(root)
        }

        if (targetLive == null) {
            return "未在当前屏幕找到可输入的文本框，请先调用 ui_tap 点击搜索框或输入框后再试。"
        }

        if (targetLive.isPassword) {
            return "【安全护栏拦截】目标输入框为密码框，禁止自动填入内容。"
        }

        targetLive.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        targetLive.performAction(AccessibilityNodeInfo.ACTION_CLICK)

        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        var ok = targetLive.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)

        // Clipboard paste fallback for custom WebView / Mini-program inputs
        if (!ok) {
            runCatching {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("e2core.input", text))
                ok = targetLive.performAction(AccessibilityNodeInfo.ACTION_PASTE)
            }
        }

        // GPT-6.3 ASTRA [GROUNDING] BEGIN
        // Purpose: E2AccessibilityService adapter
        // GPT [E2-RUNTIME-SIMPLIFY] P0-18 BEGIN
        // Purpose: 仅在显式请求且回读匹配后尝试回车。
        observation?.textExecuted = ok
        if (!ok) return "向目标控件写入文本失败（应用拒绝写入）"
        delay(75L)
        val actual = if (targetLive.refresh() && !targetLive.isPassword) targetLive.text?.toString() else null
        observation?.confirmText(text, actual)
        val confirmed = observation?.textConfirmed ?: (actual == text || actual?.trim() == text.trim())
        // Custom WebView / Compose inputs often accept ACTION_SET_TEXT (ok == true) without echoing Accessibility text
        val customSilentEcho = actual.isNullOrBlank()
        if (!confirmed && !customSilentEcho) {
            return "已请求输入，未能确认文本一致（回读：${actual.orEmpty().take(24)}），未提交。"
        }
        if (!submitEnter) {
            return if (confirmed) "已确认文本填写完成，未提交。" else "已在输入框填入文本：「$text」，未提交。"
        }
        val entered = Build.VERSION.SDK_INT >= 30 &&
            (targetLive.isFocused || targetLive.performAction(AccessibilityNodeInfo.ACTION_FOCUS)) &&
            targetLive.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
        observation?.submitExecuted = entered
        return if (entered) "文本已填入并触发回车提交，请检查提交结果。" else "文本已填入，当前输入框未响应回车动作（可点击搜索/发送按钮提交）。"
        // GPT [E2-RUNTIME-SIMPLIFY] P0-18 END
    }

    suspend fun performSwipe(
        direction: String,
        startX: Int,
        startY: Int,
        endX: Int,
        endY: Int,
        durationMs: Long,
        forbidSelfPackage: Boolean = false
    ): String {
        val quickCheck = readCurrentScreen(settleWaitMs = 0L, forbidSelfPackage = forbidSelfPackage)
        if (quickCheck.blockedBySafetyFuse) return quickCheck.fuseReason
        if (forbidSelfPackage && quickCheck.packageName == packageName) {
            return "已拦截：当前前台为 E2 Core 自身界面而非外部目标应用，请先调用 open_app 打开目标应用。"
        }

        val dm = resources.displayMetrics
        val w = dm.widthPixels.coerceAtLeast(1)
        val h = dm.heightPixels.coerceAtLeast(1)

        val coords: IntArray = if (startX >= 0 && startY >= 0 && endX >= 0 && endY >= 0) {
            intArrayOf(
                startX.coerceIn(1, w - 1),
                startY.coerceIn(1, h - 1),
                endX.coerceIn(1, w - 1),
                endY.coerceIn(1, h - 1)
            )
        } else {
            when (direction.trim().lowercase()) {
                // "up" = finger drags upward (scrolls page content down, most common)
                "up", "scroll_down" -> intArrayOf(w / 2, (h * 0.76f).toInt(), w / 2, (h * 0.24f).toInt())
                // "down" = finger drags downward (scrolls page content up)
                "down", "scroll_up" -> intArrayOf(w / 2, (h * 0.26f).toInt(), w / 2, (h * 0.78f).toInt())
                "left" -> intArrayOf((w * 0.85f).toInt(), h / 2, (w * 0.15f).toInt(), h / 2)
                "right" -> intArrayOf((w * 0.15f).toInt(), h / 2, (w * 0.85f).toInt(), h / 2)
                else -> return "参数错误：direction 请传 'up'（上滑翻下页）、'down'（下滑回上页）、'left' 或 'right'，或显式传入起止坐标。"
            }
        }

        val dur = durationMs.coerceIn(150L, 1200L)
        val ok = dispatchTouchStroke(
            startX = coords[0].toFloat(),
            startY = coords[1].toFloat(),
            endX = coords[2].toFloat(),
            endY = coords[3].toFloat(),
            durationMs = dur
        )
        return if (ok) {
            "已执行滑动手势：(${coords[0]}, ${coords[1]}) -> (${coords[2]}, ${coords[3]})"
        } else {
            "执行滑动手势失败"
        }
    }

    fun performSystemNavigation(actionName: String): String {
        val actionCode = when (actionName.trim().lowercase()) {
            "back" -> GLOBAL_ACTION_BACK
            "home" -> GLOBAL_ACTION_HOME
            "recents" -> GLOBAL_ACTION_RECENTS
            "notifications" -> GLOBAL_ACTION_NOTIFICATIONS
            "quick_settings" -> GLOBAL_ACTION_QUICK_SETTINGS
            else -> return "不支持的系统导航动作: $actionName（可选：back, home, recents, notifications, quick_settings）"
        }
        val ok = performGlobalAction(actionCode)
        return if (ok) "已执行系统动作：$actionName" else "执行系统动作失败：$actionName"
    }

    fun performImeEnterOnFocused(): Boolean {
        if (Build.VERSION.SDK_INT < 30) return false
        val root = findTargetApplicationRoot() ?: return false
        val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: findFirstEditableLiveNode(root) ?: return false
        return focused.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
    }

    suspend fun performPinchGesture(
        sAX: Int,
        sAY: Int,
        eAX: Int,
        eAY: Int,
        sBX: Int,
        sBY: Int,
        eBX: Int,
        eBY: Int,
        durationMs: Long
    ): Boolean {
        val pA = Path().apply {
            moveTo(sAX.toFloat(), sAY.toFloat())
            lineTo(eAX.toFloat(), eAY.toFloat())
        }
        val pB = Path().apply {
            moveTo(sBX.toFloat(), sBY.toFloat())
            lineTo(eBX.toFloat(), eBY.toFloat())
        }
        val dur = durationMs.coerceIn(180L, 1_500L)
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(pA, 0L, dur))
            .addStroke(GestureDescription.StrokeDescription(pB, 0L, dur))
            .build()

        E2FloatingOverlay.setHiddenDuringGesture(true)
        delay(25L)
        val deferred = CompletableDeferred<Boolean>()
        val accepted = try {
            dispatchGesture(
                gesture,
                object : GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) {
                        deferred.complete(true)
                    }
                    override fun onCancelled(gestureDescription: GestureDescription?) {
                        deferred.complete(false)
                    }
                },
                null
            )
        } catch (_: Exception) {
            false
        }
        if (!accepted) {
            E2FloatingOverlay.setHiddenDuringGesture(false)
            return false
        }
        val res = withTimeoutOrNull(dur + 1500L) { deferred.await() } ?: false
        E2FloatingOverlay.setHiddenDuringGesture(false)
        return res
    }

    suspend fun captureScreenJpegCompat(maxEdge: Int = 1080, quality: Int = 78): Pair<ByteArray, Pair<Int, Int>>? {
        if (Build.VERSION.SDK_INT < 30) return null
        E2FloatingOverlay.setHiddenDuringGesture(true)
        delay(35L)
        val deferred = CompletableDeferred<Pair<ByteArray, Pair<Int, Int>>?>()
        try {
            takeScreenshot(
                android.view.Display.DEFAULT_DISPLAY,
                mainExecutor,
                object : TakeScreenshotCallback {
                    override fun onSuccess(screenshot: ScreenshotResult) {
                        val res = runCatching {
                            val hw = android.graphics.Bitmap.wrapHardwareBuffer(screenshot.hardwareBuffer, screenshot.colorSpace)
                            screenshot.hardwareBuffer.close()
                            if (hw == null) return@runCatching null
                            val sw = hw.copy(android.graphics.Bitmap.Config.ARGB_8888, false)
                            hw.recycle()
                            val srcW = sw.width
                            val srcH = sw.height
                            val longest = kotlin.math.max(srcW, srcH).coerceAtLeast(1)
                            val scaled = if (longest <= maxEdge) {
                                sw
                            } else {
                                val r = maxEdge.toFloat() / longest.toFloat()
                                android.graphics.Bitmap.createScaledBitmap(
                                    sw,
                                    (srcW * r).toInt().coerceAtLeast(1),
                                    (srcH * r).toInt().coerceAtLeast(1),
                                    true
                                )
                            }
                            val baos = java.io.ByteArrayOutputStream()
                            scaled.compress(android.graphics.Bitmap.CompressFormat.JPEG, quality.coerceIn(40, 95), baos)
                            if (scaled !== sw && !scaled.isRecycled) scaled.recycle()
                            if (!sw.isRecycled) sw.recycle()
                            baos.toByteArray() to (srcW to srcH)
                        }.getOrNull()
                        deferred.complete(res)
                    }

                    override fun onFailure(errorCode: Int) {
                        deferred.complete(null)
                    }
                }
            )
        } catch (_: Exception) {
            E2FloatingOverlay.setHiddenDuringGesture(false)
            return null
        }
        val out = withTimeoutOrNull(4_500L) { deferred.await() }
        E2FloatingOverlay.setHiddenDuringGesture(false)
        return out
    }

    private suspend fun dispatchTouchStroke(
        startX: Float,
        startY: Float,
        endX: Float,
        endY: Float,
        durationMs: Long
    ): Boolean {
        val path = Path().apply {
            moveTo(startX, startY)
            if (startX != endX || startY != endY) {
                lineTo(endX, endY)
            }
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()

        // Temporarily hide overlay pill during touch injection so Android 12+ never blocks overlapping touches
        E2FloatingOverlay.setHiddenDuringGesture(true)
        delay(25L)

        val deferred = CompletableDeferred<Boolean>()
        val accepted = try {
            dispatchGesture(
                gesture,
                object : GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) {
                        deferred.complete(true)
                    }

                    override fun onCancelled(gestureDescription: GestureDescription?) {
                        deferred.complete(false)
                    }
                },
                null
            )
        } catch (_: Exception) {
            false
        }

        if (!accepted) {
            E2FloatingOverlay.setHiddenDuringGesture(false)
            return false
        }

        val result = withTimeoutOrNull(durationMs + 1500L) { deferred.await() } ?: false
        E2FloatingOverlay.setHiddenDuringGesture(false)
        return result
    }

    private fun findTargetApplicationRoot(): AccessibilityNodeInfo? {
        // Prefer top interactive TYPE_APPLICATION window that isn't our own overlay window
        runCatching {
            val winList = windows
            if (!winList.isNullOrEmpty()) {
                for (w in winList) {
                    if (w.type == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY) continue
                    if (w.type == AccessibilityWindowInfo.TYPE_APPLICATION) {
                        val r = w.root ?: continue
                        return r
                    }
                }
            }
        }
        return rootInActiveWindow
    }

    private fun collectRawNodesDfs(
        node: AccessibilityNodeInfo,
        // GPT-6.3 ASTRA [GROUNDING] BEGIN
        // Purpose: E2AccessibilityService adapter
        out: MutableList<RawUiNodeData>,
        depth: Int,
        path: List<Int> = emptyList(),
        parent: String = "",
        sibling: String = ""
        // GPT-6.3 ASTRA [GROUNDING] END
    ) {
        if (depth > 40 || out.size >= 360) return
        val rect = Rect()
        node.getBoundsInScreen(rect)
        val hint = if (Build.VERSION.SDK_INT >= 26) node.hintText?.toString().orEmpty() else ""

        out.add(
            RawUiNodeData(
                className = node.className?.toString().orEmpty(),
                packageName = node.packageName?.toString().orEmpty(),
                text = node.text?.toString().orEmpty(),
                contentDesc = node.contentDescription?.toString().orEmpty(),
                hintText = hint,
                viewIdName = node.viewIdResourceName.orEmpty(),
                bounds = rect,
                clickable = node.isClickable,
                longClickable = node.isLongClickable,
                editable = node.isEditable,
                scrollable = node.isScrollable,
                checkable = node.isCheckable,
                checked = node.isChecked,
                selected = node.isSelected, focused = node.isFocused,
                isPassword = node.isPassword,
                // GPT-6.3 ASTRA [GROUNDING] BEGIN
                // Purpose: E2AccessibilityService adapter
                visible = node.isVisibleToUser,
                enabled = node.isEnabled, path = path, parentSignature = parent, siblingSignature = sibling
                // GPT-6.3 ASTRA [GROUNDING] END
            )
        )

        val count = node.childCount
        val parentSig = node.className?.toString().orEmpty() + "/" + node.viewIdResourceName.orEmpty()
        var prevNeighborSig = ""
        for (i in 0 until count) {
            val child = node.getChild(i) ?: continue
            // GPT-6.3 ASTRA [GROUNDING] BEGIN
            // Purpose: E2AccessibilityService adapter
            val currentChildSig = if (child.isPassword) "" else {
                child.viewIdResourceName.orEmpty() + "/" + child.text?.toString().orEmpty().take(48)
            }
            collectRawNodesDfs(child, out, depth + 1, path + i, parentSig, prevNeighborSig)
            prevNeighborSig = currentChildSig
            // GPT-6.3 ASTRA [GROUNDING] END
        }
    }

    private fun findBestMatchingLiveNode(
        root: AccessibilityNodeInfo,
        target: IndexedUiNode
    ): AccessibilityNodeInfo? {
        var best: AccessibilityNodeInfo? = null
        var bestDist = Int.MAX_VALUE

        fun dfs(cur: AccessibilityNodeInfo, depth: Int) {
            if (depth > 40) return
            if (cur.isVisibleToUser) {
                val r = Rect()
                cur.getBoundsInScreen(r)
                val dx = r.centerX() - target.centerX
                val dy = r.centerY() - target.centerY
                val distSq = dx * dx + dy * dy
                // GPT [E2-RUNTIME-SIMPLIFY] P0-16 BEGIN
                // Purpose: 先约束语义和类型，再比较距离，拒绝歧义。
                val raw = target.source
                val id = raw?.viewIdName.orEmpty()
                val labelMatches = raw != null && raw.text == cur.text?.toString().orEmpty() &&
                    raw.contentDesc == cur.contentDescription?.toString().orEmpty()
                if (distSq <= 2500 && cur.isEnabled && !cur.isPassword && labelMatches &&
                    raw != null && raw.packageName == cur.packageName?.toString() &&
                    raw.className == cur.className?.toString() && raw.editable == cur.isEditable &&
                    (id.isNotEmpty() || raw.text.isNotBlank() || raw.contentDesc.isNotBlank() || (raw.clickable && distSq <= 400)) &&
                    (id.isEmpty() || id == cur.viewIdResourceName)) {
                    if (distSq == bestDist) best = null
                    if (distSq < bestDist) {
                        bestDist = distSq
                        best = cur
                    }
                }
                // GPT [E2-RUNTIME-SIMPLIFY] P0-16 END
            }
            for (i in 0 until cur.childCount) {
                val ch = cur.getChild(i) ?: continue
                dfs(ch, depth + 1)
            }
        }

        dfs(root, 0)
        return best
    }

    private fun findFirstEditableLiveNode(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        if (root.isVisibleToUser && root.isEditable) return root
        for (i in 0 until root.childCount) {
            val ch = root.getChild(i) ?: continue
            val found = findFirstEditableLiveNode(ch)
            if (found != null) return found
        }
        return null
    }

    private fun performActionUpHierarchy(
        start: AccessibilityNodeInfo,
        action: Int,
        maxHops: Int
    ): Boolean {
        var cur: AccessibilityNodeInfo? = start
        var hop = 0
        while (cur != null && hop <= maxHops) {
            val canDo = when (action) {
                AccessibilityNodeInfo.ACTION_LONG_CLICK -> cur.isLongClickable
                AccessibilityNodeInfo.ACTION_CLICK -> cur.isClickable
                else -> true
            }
            if (canDo && cur.performAction(action)) {
                return true
            }
            cur = cur.parent
            hop++
        }
        return false
    }

    companion object {
        @Volatile
        var instance: E2AccessibilityService? = null
            private set

        fun isLiveConnected(): Boolean = instance != null

        fun isEnabledInSystemSettings(context: Context): Boolean {
            val enabledServices = runCatching {
                Settings.Secure.getString(
                    context.contentResolver,
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
                )
            }.getOrNull().orEmpty()
            val expected = "${context.packageName}/${E2AccessibilityService::class.java.name}"
            val shortExpected = "${context.packageName}/.${E2AccessibilityService::class.java.simpleName}"
            return enabledServices.contains(expected, ignoreCase = true) ||
                enabledServices.contains(shortExpected, ignoreCase = true)
        }

        /**
         * True when the OS Accessibility toggle looks ON in Settings, yet the actual Binder connection
         * died (typically after APK reinstall or aggressive OEM battery killer).
         */
        fun isZombieDisconnected(context: Context): Boolean =
            instance == null && isEnabledInSystemSettings(context)

        /**
         * Returns true ONLY when the AccessibilityService is actively bound and ready to execute actions.
         */
        fun isServiceEnabled(context: Context): Boolean =
            instance != null

        suspend fun awaitConnectedInstance(context: Context, maxWaitMs: Long = 1000L): E2AccessibilityService? {
            instance?.let { return it }
            if (!isEnabledInSystemSettings(context)) return null
            var waited = 0L
            while (waited < maxWaitMs) {
                delay(100L)
                waited += 100L
                instance?.let { return it }
            }
            return instance
        }

        fun isIgnoringBatteryOptimizations(context: Context): Boolean {
            val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return true
            return pm.isIgnoringBatteryOptimizations(context.packageName)
        }

        @android.annotation.SuppressLint("BatteryLife")
        fun requestIgnoreBatteryOptimizations(context: Context) {
            val direct = runCatching {
                val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                    data = Uri.parse("package:${context.packageName}")
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(intent)
                true
            }.getOrDefault(false)
            if (!direct) {
                runCatching {
                    val fallback = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    context.startActivity(fallback)
                }
            }
        }

        fun openAccessibilitySettings(context: Context) {
            runCatching {
                val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(intent)
            }
        }

        /**
         * Smoothly brings E2 Core's chat window back to the foreground after cross-app UI operations finish.
         * Uses the bound AccessibilityService context when available so Android 10–15 Background Activity Launch
         * restrictions do not block returning to the chat page.
         */
        fun bringHostChatToFront(context: Context, botTaskId: Long? = null): Boolean {
            val appPkg = context.packageName
            val liveSvc = instance
            if (botTaskId == null && liveSvc?.peekForegroundPackage() == appPkg) {
                return true
            }
            if (botTaskId == null) {
                runCatching {
                    val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
                    am?.appTasks?.firstOrNull()?.moveToFront()
                }
            }
            val launchCtx: Context = liveSvc ?: context.applicationContext
            return runCatching {
                val intent = Intent(launchCtx, MainActivity::class.java).apply {
                    if (botTaskId != null && botTaskId > 0L) {
                        action = "com.agent.lite.AUTO_RETURN_E2BOT_$botTaskId"
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                        putExtra(MainActivity.EXTRA_OPEN_BOT_TASK_ID, botTaskId)
                    } else {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
                    }
                }
                launchCtx.startActivity(intent)
                true
            }.getOrDefault(false)
        }
    }
}
