package com.agent.lite.screen

import android.annotation.SuppressLint
import android.app.UiAutomation
import android.content.AttributionSource
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.hardware.display.VirtualDisplayConfig
import android.media.Image
import android.media.ImageReader
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Process
import android.os.SystemClock
import android.util.Log
import android.view.Display
import android.view.InputDevice
import android.view.InputEvent
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import androidx.annotation.RequiresApi
import org.json.JSONObject
import java.lang.reflect.InvocationTargetException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Headless offscreen [VirtualDisplay] controller owned by `com.android.shell` (UID 2000),
 * adapted from Freefall's `ShizukuVirtualDisplay` and enhanced with full Unicode/CJK text
 * input via `UiAutomation.getWindowsOnAllDisplays()`.
 */
@RequiresApi(33)
@SuppressLint("PrivateApi", "DiscouragedPrivateApi", "BlockedPrivateApi", "SoonBlockedPrivateApi")
internal class ShizukuVirtualDisplayController private constructor(
    val width: Int,
    val height: Int,
    private val readerThread: HandlerThread,
    private val virtualDisplay: VirtualDisplay,
    private val frameState: FrameState,
    private val inputManager: Any,
    private val powerManager: Any?
) {
    private class FrameState {
        @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
        val lock = Object()
        private var source: ImageReader? = null
        private var redrawFor = 0L
        var image: Image? = null
        var sequence = 0L
        var lastInputSequence = 0L
        var lastInputNanos = 0L
        var closed = false

        fun newSurface(width: Int, height: Int, thread: HandlerThread): Surface =
            synchronized(lock) {
                check(!closed)
                image?.close()
                image = null
                source?.close()
                val reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 3)
                source = reader
                reader.setOnImageAvailableListener(::accept, Handler(thread.looper))
                reader.surface
            }

        fun needsRedraw(): Boolean =
            synchronized(lock) {
                val barrier = lastInputNanos
                if (closed || barrier == 0L || redrawFor == barrier || System.nanoTime() - barrier < 350_000_000L) return false
                if (sequence > lastInputSequence && (image?.timestamp ?: 0L) > barrier) return false
                redrawFor = barrier
                true
            }

        private fun accept(reader: ImageReader) {
            synchronized(lock) {
                if (closed || reader !== source) return
                val latest = reader.acquireLatestImage() ?: return
                image?.close()
                image = latest
                sequence++
                lock.notifyAll()
            }
        }

        fun close() {
            synchronized(lock) {
                closed = true
                image?.close()
                image = null
                source?.close()
                source = null
                lock.notifyAll()
            }
        }
    }

    val displayId: Int = virtualDisplay.display.displayId
    private val closed = AtomicBoolean(false)
    private var sharedPowerGroup = true

    private fun prime(allowSharedWake: Boolean) {
        val infoType = Class.forName("android.view.DisplayInfo")
        val info = infoType.getDeclaredConstructor().newInstance()
        val valid = Display::class.java.getMethod("getDisplayInfo", infoType).invoke(virtualDisplay.display, info) as Boolean
        val group = runCatching { infoType.getField("displayGroupId").getInt(info) }.getOrDefault(0)
        check(valid && displayId > Display.DEFAULT_DISPLAY && group >= 0) {
            "Android did not create a valid virtual display."
        }
        sharedPowerGroup = group == 0
        val unlockedFlag = runCatching { Display::class.java.getField("FLAG_ALWAYS_UNLOCKED").getInt(null) }.getOrDefault(0)
        val hasAlwaysUnlocked = unlockedFlag != 0 && (virtualDisplay.display.flags and unlockedFlag != 0)
        ensureAwake(allowSharedWake)
        Log.i(TAG, "Virtual display ready id=$displayId (${width}x$height) group=$group alwaysUnlocked=$hasAlwaysUnlocked flags=0x${Integer.toHexString(virtualDisplay.display.flags)}")
    }

    fun captureFrame(timeoutMillis: Long, metadata: LongArray): Bitmap {
        ensureAwake(allowSharedWake = true)
        val started = SystemClock.uptimeMillis()
        val deadline = started + timeoutMillis.coerceAtMost(FIRST_FRAME_TIMEOUT_MILLIS)
        if (frameState.needsRedraw()) {
            virtualDisplay.surface = frameState.newSurface(width, height, readerThread)
        }
        synchronized(frameState.lock) {
            while (!frameState.closed) {
                val firstBuffer = frameState.sequence == 1L && frameState.image != null
                if (frameState.image != null && !firstBuffer) break
                val limit = if (firstBuffer) minOf(deadline, started + 300L) else deadline
                val remaining = limit - SystemClock.uptimeMillis()
                if (remaining <= 0) break
                frameState.lock.wait(remaining)
            }
            val image = frameState.image
                ?: throw IllegalStateException("Virtual display #$displayId produced no frame within ${timeoutMillis}ms")
            if (metadata.size >= 4) {
                metadata[0] = frameState.sequence
                metadata[1] = image.timestamp
                metadata[2] = frameState.lastInputSequence
                metadata[3] = frameState.lastInputNanos
            }
            return imageToBitmap(image, width, height)
        }
    }

    @Synchronized
    fun runCommand(method: String, params: JSONObject, automationProvider: (() -> UiAutomation?)? = null) {
        ensureAwake(allowSharedWake = true)
        val injector = DisplayInputInjector(displayId, inputManager, closed, automationProvider)
        try {
            FreefallPrimitives.run(injector, method, params)
        } catch (error: FreefallPrimitives.Failure) {
            if (error.dispatched || !error.recoverable) throw error
            Thread.sleep(RETRY_SETTLE_MILLIS)
            ensureAwake(allowSharedWake = true)
            FreefallPrimitives.run(injector, method, params)
        }
        synchronized(frameState.lock) {
            frameState.lastInputSequence = frameState.sequence
            frameState.lastInputNanos = System.nanoTime()
        }
    }

    fun close() {
        if (!closed.compareAndSet(false, true)) return
        frameState.close()
        runCatching { virtualDisplay.release() }.onFailure { Log.w(TAG, "Virtual display release failed", it) }
        readerThread.quitSafely()
    }

    private fun ensureAwake(allowSharedWake: Boolean = true) {
        check(!closed.get() && !Thread.currentThread().isInterrupted) { "Virtual display is closed" }
        if (isDisplayInteractive(powerManager, displayId, virtualDisplay.display)) return
        check(!sharedPowerGroup || allowSharedWake) {
            "The virtual display shares the phone's power state. Wake the phone and try again."
        }
        val pm = powerManager
        if (pm != null) {
            runCatching { wakeDisplay(pm, displayId) }
            val deadline = SystemClock.uptimeMillis() + WAKE_TIMEOUT_MILLIS
            while (!isDisplayInteractive(pm, displayId, virtualDisplay.display) && SystemClock.uptimeMillis() < deadline) {
                check(!closed.get())
                Thread.sleep(25)
            }
        }
    }

    private class ShellContext(base: Context?) : ContextWrapper(base) {
        override fun getPackageName(): String = SHELL_PACKAGE
        override fun getOpPackageName(): String = SHELL_PACKAGE
        override fun getApplicationContext(): Context = this
        override fun getAttributionSource(): AttributionSource =
            AttributionSource.Builder(Process.myUid()).setPackageName(SHELL_PACKAGE).build()

        override fun getMainExecutor(): java.util.concurrent.Executor {
            val baseCtx = baseContext
            if (baseCtx != null) {
                runCatching { return baseCtx.mainExecutor }
            }
            val looper = android.os.Looper.getMainLooper()
            return if (looper != null) {
                val handler = Handler(looper)
                java.util.concurrent.Executor { cmd -> handler.post(cmd) }
            } else {
                java.util.concurrent.Executor { cmd -> cmd.run() }
            }
        }
    }

    private class DisplayInputInjector(
        private val displayId: Int,
        private val inputManager: Any,
        private val closed: AtomicBoolean,
        private val automationProvider: (() -> UiAutomation?)?
    ) : FreefallPrimitives.InputInjector {
        private val setDisplayIdMethod = InputEvent::class.java.getMethod("setDisplayId", Int::class.javaPrimitiveType)
        private val injectMethod = inputManager.javaClass.getMethod(
            "injectInputEvent",
            InputEvent::class.java,
            Int::class.javaPrimitiveType
        )

        override fun injectMotion(event: MotionEvent): Boolean = inject(event)
        override fun injectKey(event: KeyEvent): Boolean = inject(event)

        override fun performGlobal(action: Int): Boolean = when (action) {
            FreefallPrimitives.GLOBAL_BACK -> sendKeyCode(KeyEvent.KEYCODE_BACK)
            FreefallPrimitives.GLOBAL_HOME -> sendKeyCode(KeyEvent.KEYCODE_HOME)
            FreefallPrimitives.GLOBAL_RECENTS -> sendKeyCode(KeyEvent.KEYCODE_APP_SWITCH)
            else -> false
        }

        override fun setFocusedOrTargetText(text: String, centerX: Int, centerY: Int, submitEnter: Boolean): Boolean {
            val automation = automationProvider?.invoke() ?: return false
            val windows = runCatching { automation.windowsOnAllDisplays.get(displayId) }.getOrNull().orEmpty()
            val root = windows.firstOrNull { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }?.root
                ?: windows.firstOrNull()?.root
                ?: return false

            var target: AccessibilityNodeInfo? = null
            if (centerX >= 0 && centerY >= 0) {
                var bestDist = Int.MAX_VALUE
                fun dfs(cur: AccessibilityNodeInfo, d: Int) {
                    if (d > 38) return
                    if (cur.isVisibleToUser && cur.isEditable) {
                        val r = Rect()
                        cur.getBoundsInScreen(r)
                        val dx = r.centerX() - centerX
                        val dy = r.centerY() - centerY
                        val dist = dx * dx + dy * dy
                        if (dist <= 14_400 && dist < bestDist) {
                            bestDist = dist
                            target = cur
                        }
                    }
                    for (i in 0 until cur.childCount) {
                        cur.getChild(i)?.let { dfs(it, d + 1) }
                    }
                }
                dfs(root, 0)
            }
            if (target == null) {
                target = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)?.takeIf { it.isEditable }
                    ?: findFirstEditableInTree(root, 0)
            }
            val field = target ?: return false
            if (field.isPassword) {
                throw FreefallPrimitives.Failure("PASSWORD_FUSE: target field is a password input", dispatched = false, recoverable = false)
            }
            field.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            val args = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
            }
            val ok = field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
            if (ok && submitEnter) {
                SystemClock.sleep(80L)
                val imeSubmitted = Build.VERSION.SDK_INT >= 30 &&
                    field.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
                if (!imeSubmitted) {
                    sendKeyCode(KeyEvent.KEYCODE_ENTER)
                }
            }
            return ok
        }

        private fun findFirstEditableInTree(node: AccessibilityNodeInfo, depth: Int): AccessibilityNodeInfo? {
            if (depth > 38) return null
            if (node.isVisibleToUser && node.isEditable) return node
            for (i in 0 until node.childCount) {
                val ch = node.getChild(i) ?: continue
                val found = findFirstEditableInTree(ch, depth + 1)
                if (found != null) return found
            }
            return null
        }

        private fun sendKeyCode(keyCode: Int): Boolean {
            val now = SystemClock.uptimeMillis()
            val down = KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0, 0, KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD)
            val up = KeyEvent(now, SystemClock.uptimeMillis(), KeyEvent.ACTION_UP, keyCode, 0, 0, KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD)
            if (!inject(down)) return false
            if (!inject(up)) {
                throw FreefallPrimitives.Failure("the key was only partly delivered", dispatched = true, recoverable = true)
            }
            return true
        }

        private fun inject(event: InputEvent): Boolean =
            try {
                check(!closed.get() && !Thread.currentThread().isInterrupted) { "Virtual input was cancelled." }
                setDisplayIdMethod.invoke(event, displayId)
                injectMethod.invoke(inputManager, event, INJECT_MODE_WAIT_FOR_RESULT) as Boolean
            } catch (error: InvocationTargetException) {
                throw error.targetException
            }
    }

    companion object {
        private const val TAG = "E2VirtualDisplay"
        private const val SHELL_PACKAGE = "com.android.shell"
        private const val DISPLAY_NAME = "e2core-virtual"
        private const val INJECT_MODE_WAIT_FOR_RESULT = 1
        private const val FIRST_FRAME_TIMEOUT_MILLIS = 3_500L
        private const val WAKE_TIMEOUT_MILLIS = 1_500L
        private const val RETRY_SETTLE_MILLIS = 50L

        private val TIER1_FULL_FLAG_NAMES = listOf(
            "VIRTUAL_DISPLAY_FLAG_PUBLIC",
            "VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY",
            "VIRTUAL_DISPLAY_FLAG_SUPPORTS_TOUCH",
            "VIRTUAL_DISPLAY_FLAG_ROTATES_WITH_CONTENT",
            "VIRTUAL_DISPLAY_FLAG_DESTROY_CONTENT_ON_REMOVAL",
            "VIRTUAL_DISPLAY_FLAG_TRUSTED",
            "VIRTUAL_DISPLAY_FLAG_OWN_DISPLAY_GROUP",
            "VIRTUAL_DISPLAY_FLAG_OWN_FOCUS",
            "VIRTUAL_DISPLAY_FLAG_STEAL_TOP_FOCUS_DISABLED",
            "VIRTUAL_DISPLAY_FLAG_ALWAYS_UNLOCKED",
            "VIRTUAL_DISPLAY_FLAG_TOUCH_FEEDBACK_DISABLED"
        )

        private val TIER2_TRUSTED_TOUCH_FLAG_NAMES = listOf(
            "VIRTUAL_DISPLAY_FLAG_PUBLIC",
            "VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY",
            "VIRTUAL_DISPLAY_FLAG_SUPPORTS_TOUCH",
            "VIRTUAL_DISPLAY_FLAG_ROTATES_WITH_CONTENT",
            "VIRTUAL_DISPLAY_FLAG_DESTROY_CONTENT_ON_REMOVAL",
            "VIRTUAL_DISPLAY_FLAG_TRUSTED",
            "VIRTUAL_DISPLAY_FLAG_OWN_FOCUS",
            "VIRTUAL_DISPLAY_FLAG_TOUCH_FEEDBACK_DISABLED"
        )

        private val TIER3_COMPAT_TOUCH_FLAG_NAMES = listOf(
            "VIRTUAL_DISPLAY_FLAG_PUBLIC",
            "VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY",
            "VIRTUAL_DISPLAY_FLAG_SUPPORTS_TOUCH",
            "VIRTUAL_DISPLAY_FLAG_ROTATES_WITH_CONTENT",
            "VIRTUAL_DISPLAY_FLAG_DESTROY_CONTENT_ON_REMOVAL"
        )

        private val TIER4_BASIC_PUBLIC_FLAG_NAMES = listOf(
            "VIRTUAL_DISPLAY_FLAG_PUBLIC",
            "VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY"
        )

        fun open(
            width: Int,
            height: Int,
            densityDpi: Int,
            allowSharedWake: Boolean,
            hostContext: Context? = null
        ): ShizukuVirtualDisplayController {
            require(width in 320..2400 && height in 320..2600) { "Invalid virtual display dimensions" }
            require(densityDpi in 120..640) { "Invalid virtual display density" }

            val frameState = FrameState()
            val readerThread = HandlerThread("e2core-virtual-display")
            var opened: VirtualDisplay? = null
            return try {
                readerThread.start()
                val callbackHandler = Handler(readerThread.looper)
                val surface = frameState.newSurface(width, height, readerThread)
                val virtualDisplay = createVirtualDisplayProgressive(
                    width = width,
                    height = height,
                    densityDpi = densityDpi,
                    surface = surface,
                    callbackHandler = callbackHandler,
                    hostContext = hostContext
                )
                opened = virtualDisplay
                val inputManager = obtainInputManager()
                val powerManager = runCatching { obtainPowerManager() }.getOrNull()
                ShizukuVirtualDisplayController(
                    width = width,
                    height = height,
                    readerThread = readerThread,
                    virtualDisplay = virtualDisplay,
                    frameState = frameState,
                    inputManager = inputManager,
                    powerManager = powerManager
                ).apply { prime(allowSharedWake) }
            } catch (error: Throwable) {
                frameState.close()
                runCatching { opened?.release() }
                runCatching { readerThread.quitSafely() }
                if (error is SecurityException) {
                    throw IllegalStateException("ROM blocked Shizuku VirtualDisplay creation (${error.message ?: "SecurityException"}).", error)
                }
                throw error
            }
        }

        private fun collectFlags(names: List<String>): Int {
            var combined = 0
            for (name in names) {
                combined = combined or runCatching {
                    DisplayManager::class.java.getField(name).getInt(null)
                }.getOrDefault(0)
            }
            return combined
        }

        private fun resolveSystemBaseContext(hostContext: Context?): Context? {
            if (hostContext != null) return hostContext
            return runCatching {
                val atClass = Class.forName("android.app.ActivityThread")
                val existing = runCatching { atClass.getMethod("currentActivityThread").invoke(null) }.getOrNull()
                    ?: runCatching {
                        if (android.os.Looper.getMainLooper() == null) {
                            @Suppress("DEPRECATION")
                            android.os.Looper.prepareMainLooper()
                        }
                        atClass.getMethod("systemMain").invoke(null)
                    }.getOrNull()
                existing?.let { atClass.getMethod("getSystemContext").invoke(it) as? Context }
            }.getOrNull()
        }

        private fun createVirtualDisplayProgressive(
            width: Int,
            height: Int,
            densityDpi: Int,
            surface: Surface,
            callbackHandler: Handler,
            hostContext: Context?
        ): VirtualDisplay {
            val baseCtx = resolveSystemBaseContext(hostContext)
            val shellCtx = ShellContext(baseCtx)
            val flagTiers = listOf(
                "tier1-full" to collectFlags(TIER1_FULL_FLAG_NAMES),
                "tier2-trusted" to collectFlags(TIER2_TRUSTED_TOUCH_FLAG_NAMES),
                "tier3-compat" to collectFlags(TIER3_COMPAT_TOUCH_FLAG_NAMES),
                "tier4-basic" to collectFlags(TIER4_BASIC_PUBLIC_FLAG_NAMES)
            ).distinctBy { it.second }

            var lastError: Throwable? = null
            for ((tierName, flags) in flagTiers) {
                try {
                    val vd = createVirtualDisplayOnce(shellCtx, width, height, densityDpi, surface, flags, callbackHandler)
                    Log.i(TAG, "Created VirtualDisplay via $tierName (flags=0x${Integer.toHexString(flags)}, id=${vd.display.displayId})")
                    return vd
                } catch (t: Throwable) {
                    val unwrapped = (t as? InvocationTargetException)?.targetException ?: t
                    lastError = unwrapped
                    Log.w(TAG, "VirtualDisplay $tierName (flags=0x${Integer.toHexString(flags)}) rejected by ROM: ${unwrapped.javaClass.simpleName}: ${unwrapped.message}")
                }
            }
            throw lastError ?: IllegalStateException("Android refused to create a virtual display across all flag tiers.")
        }

        private fun createVirtualDisplayOnce(
            context: Context,
            width: Int,
            height: Int,
            densityDpi: Int,
            surface: Surface,
            flags: Int,
            callbackHandler: Handler
        ): VirtualDisplay {
            val dm = runCatching {
                context.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
            }.getOrNull() ?: run {
                val ctor = DisplayManager::class.java.getDeclaredConstructor(Context::class.java)
                ctor.isAccessible = true
                ctor.newInstance(context)
            }
            return try {
                if (Build.VERSION.SDK_INT >= 34) {
                    val config = VirtualDisplayConfig.Builder(DISPLAY_NAME, width, height, densityDpi)
                        .setSurface(surface)
                        .setFlags(flags)
                        .build()
                    val created = runCatching {
                        dm.createVirtualDisplay(config, callbackHandler, null)
                    }.getOrNull() ?: run {
                        @Suppress("DEPRECATION")
                        dm.createVirtualDisplay(DISPLAY_NAME, width, height, densityDpi, surface, flags, null, callbackHandler)
                    }
                    checkNotNull(created) { "Android refused to create a virtual display." }
                } else {
                    @Suppress("DEPRECATION")
                    checkNotNull(dm.createVirtualDisplay(DISPLAY_NAME, width, height, densityDpi, surface, flags, null, callbackHandler)) {
                        "Android refused to create a virtual display."
                    }
                }
            } catch (error: InvocationTargetException) {
                throw error.targetException
            }
        }

        private fun obtainInputManager(): Any =
            try {
                Class.forName("android.hardware.input.InputManagerGlobal").getMethod("getInstance").invoke(null)!!
            } catch (_: Throwable) {
                Class.forName("android.hardware.input.InputManager").getMethod("getInstance").invoke(null)!!
            }

        private fun obtainPowerManager(): Any {
            val serviceManager = Class.forName("android.os.ServiceManager")
            val binder = serviceManager.getMethod("getService", String::class.java).invoke(null, "power") as IBinder
            val stub = Class.forName("android.os.IPowerManager\$Stub")
            return stub.getMethod("asInterface", IBinder::class.java).invoke(null, binder)!!
        }

        private fun isDisplayInteractive(powerManager: Any?, displayId: Int, display: Display): Boolean {
            if (powerManager != null) {
                val interactive = runCatching {
                    powerManager.javaClass
                        .getMethod("isDisplayInteractive", Int::class.javaPrimitiveType)
                        .invoke(powerManager, displayId) as Boolean
                }.getOrNull()
                if (interactive != null) return interactive
            }
            return display.state == Display.STATE_ON
        }

        private fun wakeDisplay(powerManager: Any, displayId: Int) {
            powerManager.javaClass.getMethod(
                "wakeUpWithDisplayId",
                Long::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                String::class.java,
                String::class.java,
                Int::class.javaPrimitiveType
            ).invoke(powerManager, SystemClock.uptimeMillis(), 0, DISPLAY_NAME, SHELL_PACKAGE, displayId)
        }

        private fun imageToBitmap(image: Image, width: Int, height: Int): Bitmap {
            val plane = image.planes[0]
            val buffer = plane.buffer.duplicate().apply { rewind() }
            val pixelStride = plane.pixelStride
            val rowStride = plane.rowStride
            val rowPadding = rowStride - pixelStride * width
            val padded = Bitmap.createBitmap(width + rowPadding / pixelStride, height, Bitmap.Config.ARGB_8888)
            padded.copyPixelsFromBuffer(buffer)
            if (rowPadding == 0) return padded
            val cropped = Bitmap.createBitmap(padded, 0, 0, width, height)
            padded.recycle()
            return cropped
        }
    }
}
