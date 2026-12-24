package com.agent.lite

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.graphics.Bitmap
import android.graphics.Color
import android.os.DeadObjectException
import android.os.IBinder
import android.view.KeyEvent
import android.view.MotionEvent
import com.agent.lite.screen.ActiveDriverTier
import com.agent.lite.screen.FreefallPrimitives
import com.agent.lite.screen.IE2DeviceControl
import com.agent.lite.screen.PortalDriver
import com.agent.lite.screen.ScreenDriverMode
import com.agent.lite.screen.ScreenDriverRouter
import com.agent.lite.screen.ShizukuAccessState
import com.agent.lite.screen.ShizukuBridge
import com.agent.lite.screen.ShizukuHostManager
import com.agent.lite.screen.ShizukuUnavailableException
import com.agent.lite.screen.VirtualDisplayLease
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.util.concurrent.CopyOnWriteArrayList

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class FreefallScreenEngineTest {

    @Test
    fun virtualDisplayLease_managesAttachAcquireRetireCancellationAndExpiration() {
        var nowMs = 1_000L
        val lease = VirtualDisplayLease<String>(clockMillis = { nowMs }, idleTimeoutMillis = 120_000L)

        // Normal begin -> attach -> acquire -> retire
        assertNull(lease.begin(1L))
        assertFalse(lease.isActive(1L))
        assertTrue(lease.attach(1L, "display_handle_1"))
        assertTrue(lease.isActive(1L))
        assertEquals("display_handle_1", lease.acquire(1L))

        // Not expired before 120s
        nowMs += 60_000L
        assertNull(lease.expire())
        assertTrue(lease.isActive(1L))

        // Expired after 120s idle
        nowMs += 65_000L
        assertEquals("display_handle_1", lease.expire())
        assertFalse(lease.isActive(1L))

        // Pre-attach cancellation guard: retire before attach finishes must reject attach
        assertNull(lease.begin(2L))
        assertNull(lease.retire(2L))
        assertFalse(lease.attach(2L, "display_handle_2"))
    }

    @Test
    fun freefallPrimitives_injectsSteppedTapSwipePinchKeyAndEnforcesPasswordFuse() {
        val motionActions = CopyOnWriteArrayList<Int>()
        val pointerCounts = CopyOnWriteArrayList<Int>()
        val keyCodes = CopyOnWriteArrayList<Int>()
        var lastSetText: String? = null
        var simulatePasswordField = false
        var failMidSwipe = false

        val fakeInjector = object : FreefallPrimitives.InputInjector {
            override fun injectMotion(event: MotionEvent): Boolean {
                if (failMidSwipe && event.actionMasked == MotionEvent.ACTION_MOVE) {
                    return false
                }
                motionActions.add(event.actionMasked)
                pointerCounts.add(event.pointerCount)
                return true
            }

            override fun injectKey(event: KeyEvent): Boolean {
                if (event.action == KeyEvent.ACTION_DOWN) {
                    keyCodes.add(event.keyCode)
                }
                return true
            }

            override fun performGlobal(action: Int): Boolean = action == FreefallPrimitives.GLOBAL_BACK

            override fun setFocusedOrTargetText(
                text: String,
                centerX: Int,
                centerY: Int,
                submitEnter: Boolean
            ): Boolean {
                if (simulatePasswordField) {
                    throw FreefallPrimitives.Failure("PASSWORD_FUSE: target field is a password input", dispatched = false, recoverable = false)
                }
                lastSetText = text
                return true
            }
        }

        // 1. Short Tap
        FreefallPrimitives.run(fakeInjector, "tap", JSONObject().put("x", 320).put("y", 640))
        assertEquals(MotionEvent.ACTION_DOWN, motionActions.first())
        assertEquals(MotionEvent.ACTION_UP, motionActions.last())

        // 2. Two-finger Pinch Zoom-In
        motionActions.clear()
        pointerCounts.clear()
        FreefallPrimitives.run(
            fakeInjector,
            "pinch",
            JSONObject()
                .put("startAX", 400).put("startAY", 800)
                .put("endAX", 200).put("endAY", 600)
                .put("startBX", 600).put("startBY", 1000)
                .put("endBX", 800).put("endBY", 1200)
                .put("duration", 64L)
        )
        assertTrue("Pinch must dispatch 2-pointer move events", pointerCounts.any { it == 2 })
        assertTrue(motionActions.contains(MotionEvent.ACTION_POINTER_DOWN))
        assertTrue(motionActions.contains(MotionEvent.ACTION_POINTER_UP))

        // 3. Key press & Unicode/CJK input
        FreefallPrimitives.run(fakeInjector, "keyboard/key", JSONObject().put("key_code", KeyEvent.KEYCODE_ENTER))
        assertTrue(keyCodes.contains(KeyEvent.KEYCODE_ENTER))

        FreefallPrimitives.run(fakeInjector, "keyboard/input", JSONObject().put("text", "你好 Freefall 引擎"))
        assertEquals("你好 Freefall 引擎", lastSetText)

        // 4. Password safety fuse blocks input without dispatching
        simulatePasswordField = true
        val pwdErr = runCatching {
            FreefallPrimitives.run(fakeInjector, "keyboard/input", JSONObject().put("text", "secret123"))
        }.exceptionOrNull() as? FreefallPrimitives.Failure
        assertNotNull(pwdErr)
        assertFalse(pwdErr!!.dispatched)
        assertTrue(pwdErr.message!!.startsWith("PASSWORD_FUSE"))

        // 5. Partial delivery failure marks dispatched = true & sends ACTION_CANCEL
        simulatePasswordField = false
        failMidSwipe = true
        motionActions.clear()
        val swipeErr = runCatching {
            FreefallPrimitives.run(
                fakeInjector,
                "swipe",
                JSONObject()
                    .put("startX", 500).put("startY", 1400)
                    .put("endX", 500).put("endY", 400)
                    .put("duration", 96L)
            )
        }.exceptionOrNull() as? FreefallPrimitives.Failure
        assertNotNull(swipeErr)
        assertTrue("Mid-gesture failure must set dispatched=true to prevent duplicate side-effect replay", swipeErr!!.dispatched)
        assertTrue("Mid-gesture failure must inject ACTION_CANCEL cleanup", motionActions.contains(MotionEvent.ACTION_CANCEL))
    }

    @Test
    fun shizukuHostManager_tracksPermissionStatesAndRecoversFromDeadBinder() = runBlocking {
        var installed = false
        var binderAlive = false
        var granted = false
        var throwDeadBinderOnce = true
        var throwAppErrorOnce = false
        var bindCount = 0

        val fakeStub = object : IE2DeviceControl.Stub() {
            override fun destroy() {}
            override fun dumpHierarchyJson(displayId: Int, timeoutMillis: Long): String {
                if (throwDeadBinderOnce) {
                    throwDeadBinderOnce = false
                    throw DeadObjectException("Simulated dead remote process")
                }
                return JSONObject()
                    .put("ok", true)
                    .put("hasRoot", true)
                    .put("packageName", "com.example.demo")
                    .put("windowId", 7)
                    .put("rootWidth", 1080)
                    .put("rootHeight", 2400)
                    .put("nodes", JSONArray())
                    .toString()
            }

            override fun captureScreenJpeg(maxEdge: Int, quality: Int, physicalSize: IntArray, timeoutMillis: Long): ByteArray {
                if (throwAppErrorOnce) {
                    throwAppErrorOnce = false
                    throw IllegalStateException("Screen capture returned null (window may have FLAG_SECURE)")
                }
                return ByteArray(0)
            }
            override fun command(method: String, paramsJson: String, timeoutMillis: Long): String = JSONObject().put("ok", true).toString()
            override fun openVirtualDisplay(leaseId: Long, width: Int, height: Int, densityDpi: Int, allowSharedWake: Boolean, timeoutMillis: Long): Int = 4
            override fun closeVirtualDisplay(leaseId: Long) {}
            override fun virtualCommand(leaseId: Long, method: String, paramsJson: String, timeoutMillis: Long): String = JSONObject().put("ok", true).toString()
            override fun captureVirtualJpeg(leaseId: Long, maxEdge: Int, quality: Int, physicalSize: IntArray, metadata: LongArray, timeoutMillis: Long): ByteArray = ByteArray(0)
            override fun launchOnDisplay(packageOrComponent: String, displayId: Int, timeoutMillis: Long): String = JSONObject().put("ok", true).toString()
            override fun isLeaseActive(leaseId: Long): Boolean = true
        }

        var permCallback: ((Int, Boolean) -> Unit)? = null
        val bridge = object : ShizukuBridge {
            override fun addListeners(
                onPermissionResult: (Int, Boolean) -> Unit,
                onBinderDead: () -> Unit,
                onBinderReceived: () -> Unit
            ) {
                permCallback = onPermissionResult
            }

            override fun isInstalled(): Boolean = installed
            override fun openApp(): Boolean = installed
            override fun isPreV11(): Boolean = false
            override fun pingBinder(): Boolean = binderAlive
            override fun permissionGranted(): Boolean = granted
            override fun requestPermission(requestCode: Int) {
                granted = true
                permCallback?.invoke(requestCode, true)
            }

            override fun bindUserService(connection: ServiceConnection) {
                bindCount++
                connection.onServiceConnected(ComponentName("com.agent.lite", "ShizukuDeviceService"), fakeStub as IBinder)
            }

            override fun unbindUserService(connection: ServiceConnection, remove: Boolean) {}
            override fun isServiceAlive(service: IE2DeviceControl): Boolean = true
        }

        var clock = 10_000L
        val host = ShizukuHostManager(
            bridge = bridge,
            mainDispatcher = Dispatchers.Unconfined,
            ioDispatcher = Dispatchers.Unconfined,
            clockMillis = { clock }
        )

        assertEquals(ShizukuAccessState.NOT_INSTALLED, host.refreshState())
        installed = true
        assertEquals(ShizukuAccessState.SERVER_STOPPED, host.refreshState())
        binderAlive = true
        assertEquals(ShizukuAccessState.PERMISSION_REQUIRED, host.refreshState())

        val afterAuth = host.requestPermissionInteractive()
        assertEquals(ShizukuAccessState.ALLOWED, afterAuth)
        assertTrue(host.supportsVirtualDisplay())

        // First dump throws DeadObjectException -> host automatically unbinds, rebinds UserService, and succeeds!
        val dumped = host.dumpHierarchyJson(displayId = 0)
        assertTrue(dumped.optBoolean("ok"))
        assertEquals("com.example.demo", dumped.optString("packageName"))
        assertEquals(2, bindCount)

        // Application-level error (e.g. FLAG_SECURE) on a live binder must NOT kill or rebind the UserService
        throwAppErrorOnce = true
        val flagSecureErr = runCatching { host.captureMainScreenJpeg() }.exceptionOrNull() as? ShizukuUnavailableException
        assertNotNull(flagSecureErr)
        assertFalse("FLAG_SECURE error should not mark UserService as lost", flagSecureErr!!.serviceLost)
        assertEquals("Alive UserService must not be killed/rebound on FLAG_SECURE", 2, bindCount)
    }

    @Test
    fun screenDriverRouter_enforcesSafetyFuseOnShizukuAndDetectsChangeGatedVisualDiff() = runBlocking {
        val context: Context = RuntimeEnvironment.getApplication()
        var shizukuNodes = JSONArray().put(
            JSONObject()
                .put("cls", "android.widget.Button")
                .put("pkg", "com.demo.shop")
                .put("txt", "搜索商品")
                .put("l", 100).put("t", 200).put("r", 500).put("b", 320)
                .put("clk", true).put("vis", true).put("ena", true)
        )
        var currentFrameColor = Color.rgb(30, 60, 180)
        var drawSplitPattern = false
        val activeLeaseIds = java.util.concurrent.ConcurrentHashMap.newKeySet<Long>()

        val fakeStub = object : IE2DeviceControl.Stub() {
            override fun destroy() {}
            override fun dumpHierarchyJson(displayId: Int, timeoutMillis: Long): String =
                JSONObject()
                    .put("ok", true)
                    .put("hasRoot", true)
                    .put("packageName", "com.demo.shop")
                    .put("windowId", 12)
                    .put("rootWidth", 1080)
                    .put("rootHeight", 2280)
                    .put("nodes", shizukuNodes)
                    .toString()

            override fun captureScreenJpeg(maxEdge: Int, quality: Int, physicalSize: IntArray, timeoutMillis: Long): ByteArray =
                makeTestJpeg(currentFrameColor, drawSplitPattern, physicalSize)

            override fun command(method: String, paramsJson: String, timeoutMillis: Long): String =
                JSONObject().put("ok", true).toString()

            override fun openVirtualDisplay(leaseId: Long, width: Int, height: Int, densityDpi: Int, allowSharedWake: Boolean, timeoutMillis: Long): Int {
                activeLeaseIds.add(leaseId)
                return 5
            }
            override fun closeVirtualDisplay(leaseId: Long) {
                activeLeaseIds.remove(leaseId)
            }
            override fun virtualCommand(leaseId: Long, method: String, paramsJson: String, timeoutMillis: Long): String =
                JSONObject().put("ok", true).toString()

            override fun captureVirtualJpeg(leaseId: Long, maxEdge: Int, quality: Int, physicalSize: IntArray, metadata: LongArray, timeoutMillis: Long): ByteArray =
                makeTestJpeg(currentFrameColor, drawSplitPattern, physicalSize)

            override fun launchOnDisplay(packageOrComponent: String, displayId: Int, timeoutMillis: Long): String =
                JSONObject().put("ok", true).put("displayId", displayId).toString()

            override fun isLeaseActive(leaseId: Long): Boolean = activeLeaseIds.contains(leaseId)
        }

        val readyBridge = object : ShizukuBridge {
            override fun addListeners(onPermissionResult: (Int, Boolean) -> Unit, onBinderDead: () -> Unit, onBinderReceived: () -> Unit) {}
            override fun isInstalled(): Boolean = true
            override fun openApp(): Boolean = true
            override fun isPreV11(): Boolean = false
            override fun pingBinder(): Boolean = true
            override fun permissionGranted(): Boolean = true
            override fun requestPermission(requestCode: Int) {}
            override fun bindUserService(connection: ServiceConnection) {
                connection.onServiceConnected(ComponentName("com.agent.lite", "ShizukuDeviceService"), fakeStub as IBinder)
            }
            override fun unbindUserService(connection: ServiceConnection, remove: Boolean) {}
            override fun isServiceAlive(service: IE2DeviceControl): Boolean = true
        }

        val host = ShizukuHostManager(
            bridge = readyBridge,
            mainDispatcher = Dispatchers.Unconfined,
            ioDispatcher = Dispatchers.Unconfined
        )
        val router = ScreenDriverRouter(
            appContext = context,
            shizukuHost = host,
            settingsProvider = { AppSettings(screenDriverMode = ScreenDriverMode.AUTO, showScreenInkOverlay = false) }
        )

        // 1. Resolves to SHIZUKU_MAIN by default, and upgrades to SHIZUKU_VIRTUAL when task owns a virtual session
        assertEquals(ActiveDriverTier.SHIZUKU_MAIN, router.resolveTier(taskId = 42L))
        val vHandle = host.openVirtualSession()
        router.registerTaskVirtualSession(42L, vHandle)
        assertEquals(ActiveDriverTier.SHIZUKU_VIRTUAL, router.resolveTier(taskId = 42L))

        val snap = router.readScreen(waitMs = 0L, taskId = 42L)
        assertFalse(snap.blockedBySafetyFuse)
        assertEquals(1, snap.nodes.size)
        assertTrue(snap.formattedTree.contains("搜索商品"))

        // 2. Change-gated visual screenshot: 1st frame changed=true, 2nd identical frame changed=false, 3rd distinct pattern changed=true
        val shot1 = router.captureScreenshot(taskId = 42L)
        assertNotNull(shot1)
        assertTrue(shot1!!.visualChanged)

        val shot2 = router.captureScreenshot(taskId = 42L)
        assertNotNull(shot2)
        assertFalse("Identical consecutive frame must be flagged as unchanged by 8x8 dHash gate", shot2!!.visualChanged)

        drawSplitPattern = true
        val shot3 = router.captureScreenshot(taskId = 42L)
        assertNotNull(shot3)
        assertTrue("Visually distinct frame must pass dHash change gate", shot3!!.visualChanged)

        // 3. Payment / Password safety fuse triggers identically on Shizuku VirtualDisplay & blocks screenshot/tap!
        shizukuNodes = JSONArray().put(
            JSONObject()
                .put("cls", "android.widget.EditText")
                .put("pkg", "com.eg.android.AlipayGphone")
                .put("txt", "请输入支付密码")
                .put("pwd", true)
                .put("l", 80).put("t", 600).put("r", 1000).put("b", 760)
                .put("edt", true).put("vis", true).put("ena", true)
        )
        val fusedSnap = router.readScreen(waitMs = 0L, taskId = 42L)
        assertTrue(fusedSnap.blockedBySafetyFuse)
        assertTrue(fusedSnap.formattedTree.contains("【安全护栏拦截】"))

        val tapBlocked = router.tap(nodeId = 1, explicitX = -1, explicitY = -1, longPress = false, taskId = 42L)
        assertTrue(tapBlocked.contains("【安全护栏拦截】"))

        router.unregisterTaskVirtualSession(42L)
        assertEquals(ActiveDriverTier.SHIZUKU_MAIN, router.resolveTier(taskId = 42L))
    }

    @Test
    fun shizukuBindTimeout_hungCallDeadline_andRouterGracefulDiagnostic() = runBlocking {
        val context: Context = RuntimeEnvironment.getApplication()
        var clockMs = 1_000L
        var unbindRemoveCalled = false
        var shouldFailBind = true
        var shouldHangCall = false

        val fakeStub = object : IE2DeviceControl.Stub() {
            override fun destroy() {}
            override fun dumpHierarchyJson(displayId: Int, timeoutMillis: Long): String {
                if (shouldHangCall) {
                    Thread.sleep(2_000L)
                }
                return JSONObject()
                    .put("ok", true)
                    .put("hasRoot", true)
                    .put("packageName", "com.example.chat")
                    .put("windowId", 1)
                    .put("rootWidth", 1080)
                    .put("rootHeight", 2400)
                    .put("nodes", JSONArray())
                    .toString()
            }
            override fun captureScreenJpeg(maxEdge: Int, quality: Int, physicalSize: IntArray, timeoutMillis: Long): ByteArray = ByteArray(0)
            override fun command(method: String, paramsJson: String, timeoutMillis: Long): String = JSONObject().put("ok", true).toString()
            override fun openVirtualDisplay(leaseId: Long, width: Int, height: Int, densityDpi: Int, allowSharedWake: Boolean, timeoutMillis: Long): Int = 6
            override fun closeVirtualDisplay(leaseId: Long) {}
            override fun virtualCommand(leaseId: Long, method: String, paramsJson: String, timeoutMillis: Long): String = JSONObject().put("ok", true).toString()
            override fun captureVirtualJpeg(leaseId: Long, maxEdge: Int, quality: Int, physicalSize: IntArray, metadata: LongArray, timeoutMillis: Long): ByteArray = ByteArray(0)
            override fun launchOnDisplay(packageOrComponent: String, displayId: Int, timeoutMillis: Long): String = JSONObject().put("ok", true).toString()
            override fun isLeaseActive(leaseId: Long): Boolean = false
        }

        val bridge = object : ShizukuBridge {
            override fun addListeners(onPermissionResult: (Int, Boolean) -> Unit, onBinderDead: () -> Unit, onBinderReceived: () -> Unit) {}
            override fun isInstalled(): Boolean = true
            override fun openApp(): Boolean = true
            override fun isPreV11(): Boolean = false
            override fun pingBinder(): Boolean = true
            override fun permissionGranted(): Boolean = true
            override fun requestPermission(requestCode: Int) {}
            override fun bindUserService(connection: ServiceConnection) {
                if (!shouldFailBind) {
                    connection.onServiceConnected(ComponentName("com.agent.lite", "ShizukuDeviceService"), fakeStub as IBinder)
                }
            }
            override fun unbindUserService(connection: ServiceConnection, remove: Boolean) {
                if (remove) unbindRemoveCalled = true
            }
            override fun isServiceAlive(service: IE2DeviceControl): Boolean = true
        }

        val host = ShizukuHostManager(
            bridge = bridge,
            mainDispatcher = Dispatchers.Unconfined,
            ioDispatcher = Dispatchers.Unconfined,
            bindTimeoutMillis = 120L,
            clockMillis = { clockMs },
            callGraceMillis = 80L
        )
        val router = ScreenDriverRouter(
            appContext = context,
            shizukuHost = host,
            settingsProvider = { AppSettings(screenDriverMode = ScreenDriverMode.AUTO, showScreenInkOverlay = false) }
        )

        // 1. Bind timeout cleans up half-bound connection (remove=true), enters cooldown, and router returns clean diagnostic instead of crashing chat
        val snapOnTimeout = router.readScreen(waitMs = 0L)
        assertTrue("Timed-out bind must unbind with remove=true to clean stale UserService", unbindRemoveCalled)
        assertFalse("Host must enter cooldown after bind timeout", host.isUsable())
        assertTrue("Router must return readable diagnostic instead of throwing", snapOnTimeout.formattedTree.contains("Timed out binding Shizuku UserService"))

        val tapOnTimeout = router.tap(nodeId = 1, explicitX = 100, explicitY = 200, longPress = false)
        assertTrue(tapOnTimeout.contains("Timed out binding Shizuku UserService"))

        // 2. Once Shizuku service binds normally, cooldown clears and hung Binder call is bounded by client deadline
        clockMs += ShizukuHostManager.FAILURE_COOLDOWN_MILLIS + 100L
        assertTrue(host.isUsable())
        shouldFailBind = false
        val okSnap = router.readScreen(waitMs = 0L)
        assertEquals("com.example.chat", okSnap.packageName)

        unbindRemoveCalled = false
        shouldHangCall = true
        val hungErr = runCatching { host.dumpHierarchyJson(0, timeoutMs = 80L) }.exceptionOrNull() as? ShizukuUnavailableException
        assertNotNull("Hung Binder call must time out on host instead of blocking forever", hungErr)
        assertTrue("Hung UserService must be killed via remove=true", unbindRemoveCalled)

        // 3. PortalDriver rejects {"status":"error"} instead of treating missing "ok" key as true
        var portalBody = """{"status":"error","message":"failed"}"""
        val mockPortalClient = okhttp3.OkHttpClient.Builder()
            .addInterceptor { chain ->
                okhttp3.Response.Builder()
                    .request(chain.request())
                    .protocol(okhttp3.Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(okhttp3.ResponseBody.create(null, portalBody))
                    .build()
            }
            .build()
        val portal = PortalDriver(mockPortalClient)
        assertFalse(portal.postCommand(8080, "", "/tap", JSONObject()))
        portalBody = """{"status":"success"}"""
        assertTrue(portal.postCommand(8080, "", "/tap", JSONObject()))
    }

    @Test
    fun virtualDisplay_triggersInRegularChatAndE2Bot_andPreservesStreamedUxReplies(): Unit = runBlocking {
        val context: Context = RuntimeEnvironment.getApplication()
        val activeLeases = java.util.concurrent.ConcurrentHashMap.newKeySet<Long>()
        val launchedTargets = CopyOnWriteArrayList<Pair<String, Int>>()
        var previewFramesEmitted = 0

        val fakeStub = object : IE2DeviceControl.Stub() {
            override fun destroy() {}
            override fun dumpHierarchyJson(displayId: Int, timeoutMillis: Long): String =
                JSONObject()
                    .put("ok", true)
                    .put("hasRoot", true)
                    .put("packageName", "com.android.settings")
                    .put("windowId", 99)
                    .put("rootWidth", 1080)
                    .put("rootHeight", 2280)
                    .put(
                        "nodes",
                        JSONArray().put(
                            JSONObject()
                                .put("cls", "android.widget.EditText")
                                .put("pkg", "com.android.settings")
                                .put("txt", "")
                                .put("hint", "搜索设置项")
                                .put("l", 60).put("t", 120).put("r", 1020).put("b", 220)
                                .put("edt", true).put("clk", true).put("vis", true).put("ena", true)
                        )
                    )
                    .toString()

            override fun captureScreenJpeg(maxEdge: Int, quality: Int, physicalSize: IntArray, timeoutMillis: Long): ByteArray =
                makeTestJpeg(Color.DKGRAY, false, physicalSize)

            override fun command(method: String, paramsJson: String, timeoutMillis: Long): String =
                JSONObject().put("ok", true).toString()

            override fun openVirtualDisplay(leaseId: Long, width: Int, height: Int, densityDpi: Int, allowSharedWake: Boolean, timeoutMillis: Long): Int {
                activeLeases.add(leaseId)
                return 8
            }

            override fun closeVirtualDisplay(leaseId: Long) {
                activeLeases.remove(leaseId)
            }

            override fun virtualCommand(leaseId: Long, method: String, paramsJson: String, timeoutMillis: Long): String =
                JSONObject().put("ok", true).toString()

            override fun captureVirtualJpeg(leaseId: Long, maxEdge: Int, quality: Int, physicalSize: IntArray, metadata: LongArray, timeoutMillis: Long): ByteArray =
                makeTestJpeg(Color.rgb(20, 110, 200), true, physicalSize)

            override fun launchOnDisplay(packageOrComponent: String, displayId: Int, timeoutMillis: Long): String {
                launchedTargets.add(packageOrComponent to displayId)
                return JSONObject().put("ok", true).put("displayId", displayId).toString()
            }

            override fun isLeaseActive(leaseId: Long): Boolean = activeLeases.contains(leaseId)
        }

        val readyBridge = object : ShizukuBridge {
            override fun addListeners(onPermissionResult: (Int, Boolean) -> Unit, onBinderDead: () -> Unit, onBinderReceived: () -> Unit) {}
            override fun isInstalled(): Boolean = true
            override fun openApp(): Boolean = true
            override fun isPreV11(): Boolean = false
            override fun pingBinder(): Boolean = true
            override fun permissionGranted(): Boolean = true
            override fun requestPermission(requestCode: Int) {}
            override fun bindUserService(connection: ServiceConnection) {
                connection.onServiceConnected(ComponentName("com.agent.lite", "ShizukuDeviceService"), fakeStub as IBinder)
            }
            override fun unbindUserService(connection: ServiceConnection, remove: Boolean) {}
            override fun isServiceAlive(service: IE2DeviceControl): Boolean = true
        }

        val host = ShizukuHostManager(
            bridge = readyBridge,
            mainDispatcher = Dispatchers.Unconfined,
            ioDispatcher = Dispatchers.Unconfined
        )
        var currentMode = ScreenDriverMode.SHIZUKU_VIRTUAL
        val router = ScreenDriverRouter(
            appContext = context,
            shizukuHost = host,
            settingsProvider = { AppSettings(screenDriverMode = currentMode, e2BotUseVirtualDisplay = true, showScreenInkOverlay = false) }
        )
        router.onVirtualPreviewFrame = { _, _, _, _, _ -> previewFramesEmitted++ }

        // 1. Self-test creates, verifies, and cleanly closes VirtualDisplay
        val selfTestMsg = router.runVirtualDisplaySelfTest(isZh = true)
        assertTrue("Self-test must report Display #8 success: $selfTestMsg", selfTestMsg.contains("Display #8"))
        assertTrue("Self-test must clean up its temporary lease", activeLeases.isEmpty())

        // 2. Regular chat negative scope (-1L) with SHIZUKU_VIRTUAL automatically opens VirtualDisplay (#8) instead of hijacking main screen
        assertEquals(ActiveDriverTier.SHIZUKU_VIRTUAL, router.resolveTier(taskId = -1L))
        val launchOut = router.launchApp("设置", "com.android.settings", "系统设置", taskId = -1L)
        assertNotNull(launchOut)
        assertTrue(launchOut!!.contains("Display #8"))
        assertTrue(launchedTargets.contains("com.android.settings" to 8))

        // 3. E2Bot positive taskId (77L) in AUTO mode also launches onto VirtualDisplay & emits live preview frame
        currentMode = ScreenDriverMode.AUTO
        val botLaunchOut = router.launchApp("设置", "com.android.settings", "系统设置", taskId = 77L)
        assertNotNull(botLaunchOut)
        assertTrue(botLaunchOut!!.contains("Display #8"))
        assertTrue("Virtual preview frame must be emitted after launchApp", previewFramesEmitted > 0)

        // 4. Shizuku VirtualDisplay readScreen (hint-only EditText) + inputText(submitEnter = true) marks textExecuted & submitExecuted
        val obs = ScreenObservation(strict = true, verify = true)
        val initialSnap = router.readScreen(waitMs = 0L, taskId = 77L)
        obs.observe(initialSnap)
        obs.begin()
        obs.submitRequested = true
        val inputOut = router.inputText(nodeId = 1, text = "蓝牙", submitEnter = true, observation = obs, taskId = 77L)
        assertTrue("Expected input success, got: $inputOut", inputOut.contains("蓝牙"))
        assertTrue(obs.textExecuted && obs.textConfirmed && obs.submitExecuted)
        assertNotNull(obs.inputStatus)
        assertFalse("Submitted Shizuku input must not be falsely marked FAILED", obs.inputStatus == com.e2core.contracts.model.Status.FAILED)

        // 5. Search-box prefix/whitespace readback confirms cleanly while mismatched text stays unconfirmed
        val a11yObs = ScreenObservation(strict = true, verify = true)
        a11yObs.textExecuted = true
        a11yObs.confirmText("蓝牙", " 搜索: 蓝牙 ")
        assertTrue(a11yObs.textConfirmed)
        a11yObs.confirmText("蓝牙", "Wi-Fi")
        assertFalse(a11yObs.textConfirmed)

        // 6. RunLedger preserves substantive streamed AI replies instead of wiping them out with a stub
        val ledger = RunLedger(context, 0L, "ux_run", "帮我点击一下按钮")
        ledger.record(ToolCallItem("t1", "ui_tap", "{}"), "已点击节点 [#1]", com.e2core.contracts.model.Status.UNKNOWN, 12L)
        val fullStreamedReply = "我已经帮你点击了屏幕上的确认按钮，如果需要继续操作下一步请随时告诉我。"
        assertEquals(fullStreamedReply, ledger.evaluate(fullStreamedReply))

        router.unregisterTaskVirtualSession(-1L)?.let { host.closeVirtualSession(it.leaseId) }
        router.unregisterTaskVirtualSession(77L)?.let { host.closeVirtualSession(it.leaseId) }
    }

    private fun makeTestJpeg(baseColor: Int, splitGradient: Boolean, sizeOut: IntArray): ByteArray {
        val bmp = Bitmap.createBitmap(180, 160, Bitmap.Config.ARGB_8888)
        for (y in 0 until 160) {
            for (x in 0 until 180) {
                val c = if (splitGradient && (x / 22 + y / 20) % 2 == 0) Color.WHITE else baseColor
                bmp.setPixel(x, y, c)
            }
        }
        if (sizeOut.size >= 2) {
            sizeOut[0] = bmp.width
            sizeOut[1] = bmp.height
        }
        val out = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.JPEG, 85, out)
        bmp.recycle()
        return out.toByteArray()
    }
}
