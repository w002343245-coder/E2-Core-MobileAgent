package com.agent.lite.screen

import android.app.UiAutomation
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.util.Base64
import android.view.InputDevice
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.accessibility.AccessibilityNodeInfo
import org.json.JSONObject

/**
 * Frame-stepped touch, multi-touch pinch, keycode, text, and global navigation primitives
 * adapted from Freefall's `ShizukuPrimitives` using `org.json` and hardened with E2 Core's
 * password-field safety fuse.
 */
internal object FreefallPrimitives {
    private const val SHORT_TAP_MILLIS = 50L
    private const val LONG_PRESS_MILLIS = 620L
    private const val FRAME_MILLIS = 16L
    private const val PINCH_SETTLE_MILLIS = 32L

    const val GLOBAL_BACK = 1
    const val GLOBAL_HOME = 2
    const val GLOBAL_RECENTS = 3
    const val GLOBAL_NOTIFICATIONS = 4
    const val GLOBAL_QUICK_SETTINGS = 5

    private val allowedGlobals = setOf(
        GLOBAL_BACK,
        GLOBAL_HOME,
        GLOBAL_RECENTS,
        GLOBAL_NOTIFICATIONS,
        GLOBAL_QUICK_SETTINGS
    )

    private val allowedKeys = setOf(
        KeyEvent.KEYCODE_ENTER,
        KeyEvent.KEYCODE_DEL,
        KeyEvent.KEYCODE_FORWARD_DEL,
        KeyEvent.KEYCODE_TAB,
        KeyEvent.KEYCODE_ESCAPE,
        KeyEvent.KEYCODE_SPACE,
        KeyEvent.KEYCODE_MOVE_HOME,
        KeyEvent.KEYCODE_MOVE_END,
        KeyEvent.KEYCODE_PAGE_UP,
        KeyEvent.KEYCODE_PAGE_DOWN,
        KeyEvent.KEYCODE_DPAD_UP,
        KeyEvent.KEYCODE_DPAD_DOWN,
        KeyEvent.KEYCODE_DPAD_LEFT,
        KeyEvent.KEYCODE_DPAD_RIGHT,
        KeyEvent.KEYCODE_DPAD_CENTER
    )

    class Failure(
        detail: String,
        val dispatched: Boolean = false,
        val recoverable: Boolean = true
    ) : Exception(detail)

    interface InputInjector {
        fun injectMotion(event: MotionEvent): Boolean
        fun injectKey(event: KeyEvent): Boolean
        fun performGlobal(action: Int): Boolean
        fun setFocusedOrTargetText(text: String, centerX: Int = -1, centerY: Int = -1, submitEnter: Boolean = false): Boolean
    }

    class UiAutomationInjector(private val automation: UiAutomation) : InputInjector {
        override fun injectMotion(event: MotionEvent): Boolean = automation.injectInputEvent(event, true)
        override fun injectKey(event: KeyEvent): Boolean = automation.injectInputEvent(event, true)
        override fun performGlobal(action: Int): Boolean = automation.performGlobalAction(action)

        override fun setFocusedOrTargetText(text: String, centerX: Int, centerY: Int, submitEnter: Boolean): Boolean {
            val root = automation.rootInActiveWindow
                ?: throw Failure("no active window was available", dispatched = false, recoverable = true)

            var field: AccessibilityNodeInfo? = null
            if (centerX >= 0 && centerY >= 0) {
                field = findEditableNear(root, centerX, centerY)
            }
            if (field == null) {
                field = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)?.takeIf { it.isEditable }
                    ?: findFirstEditable(root)
            }
            val targetField = field
                ?: throw Failure("no editable text field is focused", dispatched = false, recoverable = false)

            if (targetField.isPassword) {
                throw Failure("PASSWORD_FUSE: target field is a password input", dispatched = false, recoverable = false)
            }

            targetField.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            val arguments = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
            }
            val ok = targetField.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, arguments)
            if (ok && submitEnter && Build.VERSION.SDK_INT >= 30) {
                SystemClock.sleep(90L)
                targetField.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
            }
            return ok
        }

        private fun findEditableNear(node: AccessibilityNodeInfo, cx: Int, cy: Int, depth: Int = 0): AccessibilityNodeInfo? {
            if (depth > 38) return null
            var best: AccessibilityNodeInfo? = null
            var bestDist = Int.MAX_VALUE
            fun dfs(cur: AccessibilityNodeInfo, d: Int) {
                if (d > 38) return
                if (cur.isVisibleToUser && cur.isEditable) {
                    val r = android.graphics.Rect()
                    cur.getBoundsInScreen(r)
                    val dx = r.centerX() - cx
                    val dy = r.centerY() - cy
                    val dist = dx * dx + dy * dy
                    if (dist <= 3600 && dist < bestDist) {
                        bestDist = dist
                        best = cur
                    }
                }
                for (i in 0 until cur.childCount) {
                    val ch = cur.getChild(i) ?: continue
                    dfs(ch, d + 1)
                }
            }
            dfs(node, 0)
            return best
        }

        private fun findFirstEditable(node: AccessibilityNodeInfo, depth: Int = 0): AccessibilityNodeInfo? {
            if (depth > 38) return null
            if (node.isVisibleToUser && node.isEditable) return node
            for (i in 0 until node.childCount) {
                val ch = node.getChild(i) ?: continue
                val found = findFirstEditable(ch, depth + 1)
                if (found != null) return found
            }
            return null
        }
    }

    fun run(automation: UiAutomation, method: String, params: JSONObject) =
        run(UiAutomationInjector(automation), method, params)

    fun run(injector: InputInjector, method: String, params: JSONObject) {
        when (method) {
            "tap" -> {
                val x = params.getInt("x")
                val y = params.getInt("y")
                val longPress = params.optBoolean("longPress", false)
                val dur = params.optLong("duration", if (longPress) LONG_PRESS_MILLIS else SHORT_TAP_MILLIS)
                    .coerceIn(20L, 2_000L)
                gesture(injector, x, y, x, y, dur)
            }

            "swipe" -> {
                val duration = params.optLong("duration", 320L)
                require(duration in 1..2_500) { "Invalid swipe duration" }
                gesture(
                    injector,
                    params.getInt("startX"),
                    params.getInt("startY"),
                    params.getInt("endX"),
                    params.getInt("endY"),
                    duration
                )
            }

            "pinch" -> {
                val duration = params.optLong("duration", 360L)
                require(duration in 1..2_500) { "Invalid pinch duration" }
                pinch(
                    injector,
                    params.getInt("startAX"),
                    params.getInt("startAY"),
                    params.getInt("endAX"),
                    params.getInt("endAY"),
                    params.getInt("startBX"),
                    params.getInt("startBY"),
                    params.getInt("endBX"),
                    params.getInt("endBY"),
                    duration
                )
            }

            "global" -> {
                val action = params.getInt("action")
                require(action in allowedGlobals) { "Unsupported global action: $action" }
                if (!injector.performGlobal(action)) {
                    throw Failure("the system refused global action $action", dispatched = false, recoverable = true)
                }
            }

            "keyboard/key" -> {
                val code = params.getInt("key_code")
                require(code in allowedKeys) { "Unsupported key_code: $code" }
                sendKey(injector, code)
            }

            "keyboard/input" -> {
                val rawText = if (params.has("base64_text")) {
                    String(Base64.decode(params.getString("base64_text"), Base64.DEFAULT), Charsets.UTF_8)
                } else {
                    params.getString("text")
                }
                val clearOrSet = params.optBoolean("clear", true)
                val submit = params.optBoolean("submit", false)
                val cx = params.optInt("centerX", -1)
                val cy = params.optInt("centerY", -1)
                input(injector, rawText, clearOrSet, cx, cy, submit)
            }

            else -> throw IllegalArgumentException("Unsupported command: $method")
        }
    }

    private fun sendKey(injector: InputInjector, code: Int) {
        val now = SystemClock.uptimeMillis()
        key(injector, KeyEvent(now, now, KeyEvent.ACTION_DOWN, code, 0), dispatched = false)
        try {
            key(injector, KeyEvent(now, SystemClock.uptimeMillis(), KeyEvent.ACTION_UP, code, 0), dispatched = true)
        } catch (error: Failure) {
            throw error
        } catch (_: Exception) {
            throw Failure("the key was only partly delivered", dispatched = true, recoverable = true)
        }
    }

    private fun gesture(
        injector: InputInjector,
        startX: Int,
        startY: Int,
        endX: Int,
        endY: Int,
        durationMillis: Long
    ) {
        val downTime = SystemClock.uptimeMillis()
        if (!inject(injector, motion(downTime, downTime, MotionEvent.ACTION_DOWN, startX.toFloat(), startY.toFloat()))) {
            throw Failure("touch was not accepted", dispatched = false, recoverable = true)
        }
        var x = startX.toFloat()
        var y = startY.toFloat()
        try {
            val steps = (durationMillis / FRAME_MILLIS).coerceAtLeast(1)
            for (step in 1..steps) {
                val due = downTime + durationMillis * step / steps
                SystemClock.sleep((due - SystemClock.uptimeMillis()).coerceAtLeast(0))
                x = startX + (endX - startX) * step.toFloat() / steps
                y = startY + (endY - startY) * step.toFloat() / steps
                if (step < steps && (startX != endX || startY != endY)) {
                    check(inject(injector, motion(downTime, SystemClock.uptimeMillis(), MotionEvent.ACTION_MOVE, x, y)))
                }
            }
            check(inject(injector, motion(downTime, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, x, y)))
        } catch (_: Exception) {
            inject(injector, motion(downTime, SystemClock.uptimeMillis(), MotionEvent.ACTION_CANCEL, x, y))
            throw Failure("the gesture was only partly delivered", dispatched = true, recoverable = true)
        }
    }

    private fun pinch(
        injector: InputInjector,
        startAX: Int,
        startAY: Int,
        endAX: Int,
        endAY: Int,
        startBX: Int,
        startBY: Int,
        endBX: Int,
        endBY: Int,
        durationMillis: Long
    ) {
        val propA = MotionEvent.PointerProperties().apply {
            id = 0
            toolType = MotionEvent.TOOL_TYPE_FINGER
        }
        val propB = MotionEvent.PointerProperties().apply {
            id = 1
            toolType = MotionEvent.TOOL_TYPE_FINGER
        }
        val oneProp = arrayOf(propA)
        val twoProps = arrayOf(propA, propB)
        var ax = startAX.toFloat()
        var ay = startAY.toFloat()
        var bx = startBX.toFloat()
        var by = startBY.toFloat()
        var activePointers = 0
        val downTime = SystemClock.uptimeMillis()
        if (!inject(injector, multiMotion(downTime, downTime, MotionEvent.ACTION_DOWN, oneProp, arrayOf(pointerCoords(ax, ay))))) {
            throw Failure("touch was not accepted", dispatched = false, recoverable = true)
        }
        activePointers = 1
        try {
            SystemClock.sleep(FRAME_MILLIS)
            val pointerDown = MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)
            check(
                inject(
                    injector,
                    multiMotion(downTime, SystemClock.uptimeMillis(), pointerDown, twoProps, arrayOf(pointerCoords(ax, ay), pointerCoords(bx, by)))
                )
            )
            activePointers = 2
            val moveStart = SystemClock.uptimeMillis()
            val steps = (durationMillis / FRAME_MILLIS).coerceAtLeast(1)
            for (step in 1..steps) {
                val due = moveStart + durationMillis * step / steps
                SystemClock.sleep((due - SystemClock.uptimeMillis()).coerceAtLeast(0))
                val fraction = step.toFloat() / steps
                ax = startAX + (endAX - startAX) * fraction
                ay = startAY + (endAY - startAY) * fraction
                bx = startBX + (endBX - startBX) * fraction
                by = startBY + (endBY - startBY) * fraction
                check(
                    inject(
                        injector,
                        multiMotion(downTime, SystemClock.uptimeMillis(), MotionEvent.ACTION_MOVE, twoProps, arrayOf(pointerCoords(ax, ay), pointerCoords(bx, by)))
                    )
                )
            }
            SystemClock.sleep(PINCH_SETTLE_MILLIS)
            check(
                inject(
                    injector,
                    multiMotion(downTime, SystemClock.uptimeMillis(), MotionEvent.ACTION_MOVE, twoProps, arrayOf(pointerCoords(ax, ay), pointerCoords(bx, by)))
                )
            )
            val pointerUp = MotionEvent.ACTION_POINTER_UP or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)
            check(
                inject(
                    injector,
                    multiMotion(downTime, SystemClock.uptimeMillis(), pointerUp, twoProps, arrayOf(pointerCoords(ax, ay), pointerCoords(bx, by)))
                )
            )
            activePointers = 1
            SystemClock.sleep(FRAME_MILLIS)
            check(
                inject(
                    injector,
                    multiMotion(downTime, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, oneProp, arrayOf(pointerCoords(ax, ay)))
                )
            )
        } catch (_: Exception) {
            val cancelProps = if (activePointers >= 2) twoProps else oneProp
            val cancelCoords = if (activePointers >= 2) arrayOf(pointerCoords(ax, ay), pointerCoords(bx, by)) else arrayOf(pointerCoords(ax, ay))
            inject(injector, multiMotion(downTime, SystemClock.uptimeMillis(), MotionEvent.ACTION_CANCEL, cancelProps, cancelCoords))
            throw Failure("the pinch gesture was only partly delivered", dispatched = true, recoverable = true)
        }
    }

    private fun pointerCoords(x: Float, y: Float) = MotionEvent.PointerCoords().apply {
        this.x = x
        this.y = y
        pressure = 1f
        size = 1f
    }

    private fun multiMotion(
        downTime: Long,
        eventTime: Long,
        action: Int,
        properties: Array<MotionEvent.PointerProperties>,
        coords: Array<MotionEvent.PointerCoords>
    ) = MotionEvent.obtain(
        downTime, eventTime, action, properties.size, properties, coords,
        0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0
    )

    private fun motion(downTime: Long, eventTime: Long, action: Int, x: Float, y: Float) =
        MotionEvent.obtain(downTime, eventTime, action, x, y, 0).apply {
            source = InputDevice.SOURCE_TOUCHSCREEN
        }

    private fun inject(injector: InputInjector, event: MotionEvent): Boolean =
        try {
            injector.injectMotion(event)
        } finally {
            event.recycle()
        }

    private fun key(injector: InputInjector, event: KeyEvent, dispatched: Boolean) {
        val sourced = KeyEvent.changeFlags(event, event.flags).apply { source = InputDevice.SOURCE_KEYBOARD }
        if (!injector.injectKey(sourced)) {
            val detail = if (dispatched) "the key was only partly delivered" else "the key was not accepted"
            throw Failure(detail, dispatched = dispatched, recoverable = true)
        }
    }

    private fun input(
        injector: InputInjector,
        text: String,
        preferSetText: Boolean,
        centerX: Int,
        centerY: Int,
        submitEnter: Boolean
    ) {
        if (preferSetText) {
            val replaced = try {
                injector.setFocusedOrTargetText(text, centerX, centerY, submitEnter)
            } catch (e: Failure) {
                if (e.message?.startsWith("PASSWORD_FUSE") == true) throw e
                false
            }
            if (replaced) return
        }
        // Fallback to KeyCharacterMap keystroke injection (ideal for VirtualDisplay or custom inputs)
        val events = KeyCharacterMap.load(KeyCharacterMap.VIRTUAL_KEYBOARD).getEvents(text.toCharArray())
            ?: throw Failure("these characters cannot be typed via virtual keymap; focus an editable box first", dispatched = false, recoverable = false)
        var sentAny = false
        for (event in events) {
            val sourced = KeyEvent.changeFlags(event, event.flags).apply { source = InputDevice.SOURCE_KEYBOARD }
            val accepted = try {
                injector.injectKey(sourced)
            } catch (error: Exception) {
                if (sentAny) throw Failure("typing was only partly delivered", dispatched = true, recoverable = true)
                throw error
            }
            if (!accepted) {
                val detail = if (sentAny) "typing was only partly delivered" else "typing was not accepted"
                throw Failure(detail, dispatched = sentAny, recoverable = true)
            }
            sentAny = true
        }
        if (submitEnter) {
            SystemClock.sleep(60L)
            sendKey(injector, KeyEvent.KEYCODE_ENTER)
        }
    }
}
