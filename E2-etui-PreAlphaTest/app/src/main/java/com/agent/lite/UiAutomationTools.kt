package com.agent.lite

import android.content.Context
import com.agent.lite.screen.ActiveDriverTier
import com.agent.lite.screen.ScreenDriverRouter
import org.json.JSONArray
import org.json.JSONObject

/**
 * Exposes cross-app UI control tree reading, visual capture, & gesture simulation tools to the LLM Agent,
 * powered by the 3-tier Freefall-inspired `ScreenDriverRouter` (`SHIZUKU_VIRTUAL` -> `SHIZUKU_MAIN` -> `ACCESSIBILITY` / `PORTAL`).
 */
class UiAutomationTools(
    private val appContext: Context,
    private val screenRouter: ScreenDriverRouter = ScreenDriverRouter(appContext)
) {

    fun handlesTool(name: String): Boolean = name in TOOL_NAMES

    fun buildToolSchemas(settings: AppSettings): List<JSONObject> {
        if (!settings.builtinUiAutomationEnabled) return emptyList()
        return listOf(
            fnSchema(
                name = "ui_read_screen",
                description = "读取当前目标屏幕的控件树（返回应用包名、屏幕分辨率及带 [#编号] 的可点击/可输入/文本节点列表）。跨应用操作或每次点击跳转后，请先调用此工具观察界面。",
                props = JSONObject()
                    .put("wait_ms", prop("integer", "读取前等待页面加载稳定的毫秒数（0~2500，默认 320）")),
                required = emptyList()
            ),
            fnSchema(
                name = "ui_tap",
                description = "模拟点击或长按屏幕控件。优先传入 ui_read_screen 返回的 node_id（如 3）；若页面无节点也可传入像素坐标 x 和 y。",
                props = JSONObject()
                    .put("node_id", prop("integer", "目标控件的编号（如 [#3] 传 3，优先推荐）"))
                    .put("x", prop("integer", "屏幕横坐标像素（未传 node_id 时使用）"))
                    .put("y", prop("integer", "屏幕纵坐标像素（未传 node_id 时使用）"))
                    .put("long_press", prop("boolean", "是否长按（默认 false）")),
                required = emptyList()
            ),
            fnSchema(
                name = "ui_input_text",
                description = "向屏幕上的输入框填入文字（可指定输入框 node_id，或自动寻找当前焦点输入框），支持中英文 Unicode 输入与自动回车/搜索提交。",
                props = JSONObject()
                    .put("text", prop("string", "要输入的文本内容"))
                    .put("node_id", prop("integer", "目标输入框编号（可选）"))
                    .put("submit", prop("boolean", "输入后是否自动触发回车/搜索提交（默认 false，仅明确要求提交时启用）")),
                required = listOf("text")
            ),
            fnSchema(
                name = "ui_swipe",
                description = "在屏幕上模拟手指滑动翻页。常用上滑翻看下方更多内容传 direction='up'，下滑返回顶部传 'down'，左右切页传 'left'/'right'。",
                props = JSONObject()
                    .put("direction", prop("string", "滑动方向：'up'（手指上滑/向下翻页）、'down'（手指下滑）、'left' 或 'right'"))
                    .put("start_x", prop("integer", "自定义起点 X 坐标（可选）"))
                    .put("start_y", prop("integer", "自定义起点 Y 坐标（可选）"))
                    .put("end_x", prop("integer", "自定义终点 X 坐标（可选）"))
                    .put("end_y", prop("integer", "自定义终点 Y 坐标（可选）"))
                    .put("duration_ms", prop("integer", "滑动耗时毫秒数（默认 320）")),
                required = emptyList()
            ),
            fnSchema(
                name = "ui_pinch",
                description = "在屏幕上模拟双指缩放手势（地图、图片、网页或画布放大/缩小）。",
                props = JSONObject()
                    .put("mode", prop("string", "缩放模式：'zoom_in'（双指张开放大）或 'zoom_out'（双指捏合缩小）"))
                    .put("center_x", prop("integer", "缩放中心 X 像素坐标（可选，默认屏幕中心）"))
                    .put("center_y", prop("integer", "缩放中心 Y 像素坐标（可选，默认屏幕中心）"))
                    .put("span_px", prop("integer", "双指最大跨度像素（可选）")),
                required = listOf("mode")
            ),
            fnSchema(
                name = "ui_key",
                description = "向当前焦点窗口发送物理键盘功能键（回车搜索、退格删除、Tab 切换、方向键、Esc 等）。",
                props = JSONObject()
                    .put("key", prop("string", "按键名称：'enter'、'backspace'、'delete'、'tab'、'escape'、'space'、'up'、'down'、'left'、'right'、'page_up'、'page_down' 或 'back'")),
                required = listOf("key")
            ),
            fnSchema(
                name = "ui_screenshot",
                description = "截取当前目标屏幕的高清压缩画面并存入工作区，同时检测画面较上一帧是否发生实质视觉变化（适用于自绘 Canvas、小程序、地图或控件树为空的场景）。",
                props = JSONObject()
                    .put("note", prop("string", "截图用途备注（可选）")),
                required = emptyList()
            ),
            fnSchema(
                name = "ui_nav",
                description = "执行安卓系统级全局导航按键（返回上一级、回到桌面、打开最近任务、下拉通知栏或快捷设置）。",
                props = JSONObject()
                    .put("action", prop("string", "导航动作：'back'（返回）、'home'（桌面）、'recents'（多任务）、'notifications'（通知栏）或 'quick_settings'")),
                required = listOf("action")
            )
        )
    }

    suspend fun execute(
        name: String,
        args: JSONObject,
        isZh: Boolean = true,
        forbidSelfPackage: Boolean = false,
        observation: ScreenObservation? = null,
        taskId: Long? = null
    ): String {
        val tier = screenRouter.resolveTier(taskId)
        if (tier == ActiveDriverTier.NONE) {
            observation?.toolStatus = com.e2core.contracts.model.Status.FAILED
            return screenRouter.driverMissingMessage(isZh)
        }
        val isOffscreenVirtual = tier == ActiveDriverTier.SHIZUKU_VIRTUAL

        fun updateMainHud(status: String) {
            if (!isOffscreenVirtual) {
                E2FloatingOverlay.showOrUpdate(appContext, status, isZh)
            }
        }

        return when (name) {
            "ui_read_screen" -> {
                updateMainHud(if (isZh) "正在读取屏幕控件..." else "Reading screen...")
                val defaultWait = if (tier == ActiveDriverTier.SHIZUKU_MAIN || isOffscreenVirtual) 220L else 380L
                val waitMs = args.optLong("wait_ms", defaultWait).coerceIn(0L, 2500L)
                val snap = screenRouter.readScreen(
                    waitMs = waitMs,
                    forbidSelfPackage = forbidSelfPackage,
                    taskId = taskId,
                    isZh = isZh
                )
                // GPT [E2-RUNTIME-SIMPLIFY] P0-15 BEGIN
                // Purpose: 发布无障碍模型快照。
                if (tier == ActiveDriverTier.ACCESSIBILITY) E2AccessibilityService.instance?.publishObserved(snap)
                observation?.observe(snap)
                // GPT [E2-RUNTIME-SIMPLIFY] P0-15 END
                if (snap.blockedBySafetyFuse && !isOffscreenVirtual) {
                    E2FloatingOverlay.showOrUpdate(
                        appContext,
                        if (isZh) "🔒 敏感页面已自动暂停" else "🔒 Paused on sensitive screen",
                        isZh
                    )
                }
                snap.formattedTree
            }

            "ui_tap" -> {
                val nodeId = args.optInt("node_id", -1)
                val x = args.optInt("x", -1)
                val y = args.optInt("y", -1)
                val longPress = args.optBoolean("long_press", false)
                val targetHint = if (nodeId > 0) {
                    val label = screenRouter.getCachedNode(nodeId, taskId)?.label?.take(12).orEmpty()
                    if (label.isNotBlank()) "#$nodeId($label)" else "#$nodeId"
                } else {
                    "($x,$y)"
                }
                updateMainHud(if (isZh) "点击 $targetHint..." else "Tapping $targetHint...")
                screenRouter.tap(
                    nodeId = nodeId,
                    explicitX = x,
                    explicitY = y,
                    longPress = longPress,
                    forbidSelfPackage = forbidSelfPackage,
                    observation = observation,
                    taskId = taskId,
                    isZh = isZh
                )
            }

            "ui_input_text" -> {
                val text = args.optCleanString("text")
                if (text.isEmpty()) return "参数错误: text 不能为空"
                val nodeId = args.optInt("node_id", -1)
                val submit = args.optBoolean("submit", false)
                observation?.submitRequested = submit
                updateMainHud(if (isZh) "输入「${text.take(10)}」..." else "Typing \"${text.take(10)}\"...")
                screenRouter.inputText(
                    nodeId = nodeId,
                    text = text,
                    submitEnter = submit,
                    forbidSelfPackage = forbidSelfPackage,
                    observation = observation,
                    taskId = taskId,
                    isZh = isZh
                )
            }

            "ui_swipe" -> {
                val dir = args.optCleanString("direction").ifBlank { "up" }
                val sx = args.optInt("start_x", -1)
                val sy = args.optInt("start_y", -1)
                val ex = args.optInt("end_x", -1)
                val ey = args.optInt("end_y", -1)
                val dur = args.optLong("duration_ms", 320L)
                updateMainHud(if (isZh) "滑动屏幕 ($dir)..." else "Swiping ($dir)...")
                screenRouter.swipe(
                    direction = dir,
                    startX = sx,
                    startY = sy,
                    endX = ex,
                    endY = ey,
                    durationMs = dur,
                    forbidSelfPackage = forbidSelfPackage,
                    taskId = taskId,
                    isZh = isZh
                )
            }

            "ui_pinch" -> {
                val mode = args.optCleanString("mode").lowercase().ifBlank { "zoom_in" }
                val zoomIn = mode != "zoom_out" && mode != "out" && mode != "pinch"
                val cx = args.optInt("center_x", -1)
                val cy = args.optInt("center_y", -1)
                val span = args.optInt("span_px", -1)
                updateMainHud(if (isZh) "双指${if (zoomIn) "放大" else "缩小"}..." else "Pinch ($mode)...")
                screenRouter.pinch(
                    zoomIn = zoomIn,
                    centerX = cx,
                    centerY = cy,
                    spanPx = span,
                    forbidSelfPackage = forbidSelfPackage,
                    taskId = taskId,
                    isZh = isZh
                )
            }

            "ui_key" -> {
                val key = args.optCleanString("key")
                if (key.isEmpty()) return "参数错误: key 不能为空"
                updateMainHud(if (isZh) "发送按键 ($key)..." else "Key ($key)...")
                screenRouter.pressKey(
                    keyName = key,
                    forbidSelfPackage = forbidSelfPackage,
                    taskId = taskId,
                    isZh = isZh
                )
            }

            "ui_screenshot" -> {
                updateMainHud(if (isZh) "正在截取屏幕画面..." else "Capturing screenshot...")
                try {
                    val res = screenRouter.captureScreenshot(taskId = taskId, isZh = isZh)
                        ?: return "截取屏幕画面失败（目标窗口可能开启了 FLAG_SECURE 防截屏保护，或当前安卓版本无障碍未支持截图；建议开启 Shizuku 特权引擎）"
                    observation?.toolStatus = com.e2core.contracts.model.Status.VERIFIED
                    val diffTag = if (res.visualChanged) {
                        "画面已更新 (dHash Δ=${res.hammingDiff}/64)"
                    } else {
                        "画面无明显视觉变化 (dHash Δ=${res.hammingDiff}/64，页面可能仍在静止或到底)"
                    }
                    val pathInfo = res.savedFile?.let { " | 工作区文件: screenshots/${it.name}" }.orEmpty()
                    val dispTag = if (res.displayId > 0) "后台虚拟屏 #${res.displayId}" else "主屏幕"
                    "已截取屏幕画面 [$dispTag]：原始分辨率=${res.width}x${res.height} | 大小=${res.jpegBytes.size / 1024}KB | 视觉门控=$diffTag$pathInfo"
                } catch (se: SecurityException) {
                    se.message ?: "【安全护栏拦截】敏感页面禁止截屏"
                } catch (e: Exception) {
                    "截取屏幕画面失败：${e.message}"
                }
            }

            "ui_nav" -> {
                val action = args.optCleanString("action")
                updateMainHud(if (isZh) "系统导航 ($action)..." else "System nav ($action)...")
                screenRouter.systemNav(actionName = action, taskId = taskId, isZh = isZh)
            }

            else -> "未知屏幕自动化工具: $name"
        }
    }

    private fun prop(type: String, desc: String): JSONObject =
        JSONObject().put("type", type).put("description", desc)

    private fun fnSchema(
        name: String,
        description: String,
        props: JSONObject,
        required: List<String>
    ): JSONObject {
        val reqArr = JSONArray()
        for (r in required) reqArr.put(r)
        val params = JSONObject()
            .put("type", "object")
            .put("properties", props)
        if (required.isNotEmpty()) params.put("required", reqArr)
        return JSONObject()
            .put("type", "function")
            .put(
                "function",
                JSONObject()
                    .put("name", name)
                    .put("description", description)
                    .put("parameters", params)
            )
    }

    companion object {
        val TOOL_NAMES = setOf(
            "ui_read_screen",
            "ui_tap",
            "ui_input_text",
            "ui_swipe",
            "ui_pinch",
            "ui_key",
            "ui_screenshot",
            "ui_nav"
        )
    }
}
