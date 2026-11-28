package com.limelight.binding.input.driver

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.view.InputDevice
import android.widget.Toast
import com.limelight.utils.CompletionSignal
import kotlin.concurrent.withLock

import com.limelight.LimeLog
import com.limelight.R
import com.limelight.binding.input.haptics.*
import com.limelight.binding.input.driver.wireless.dualsense.DualSenseWirelessBridgeFailure
import com.limelight.binding.input.driver.wireless.dualsense.HciDualSenseWirelessBridgeHost
import com.limelight.binding.input.driver.wireless.dualsense.DualSenseWirelessBridgeListener
import com.limelight.binding.input.driver.wireless.dualsense.DualSenseWirelessBridgeManager
import com.limelight.binding.input.driver.wireless.dualsense.DualSenseWirelessBridgeState
import com.limelight.binding.input.driver.wireless.hci.AndroidKeystoreHciLinkKeyStore
import com.limelight.binding.input.driver.wireless.hci.EphemeralHciLinkKeyStore
import com.limelight.binding.input.driver.wireless.hci.HciAdapterBootstrap
import com.limelight.binding.input.driver.wireless.hci.HciAdapterCapabilities
import com.limelight.binding.input.driver.wireless.hci.HciDiscoveredDevice
import com.limelight.binding.input.driver.wireless.hci.HciLinkKeyStore
import com.limelight.binding.input.driver.wireless.hci.HciUsbDeviceProbe
import com.limelight.binding.input.driver.wireless.hci.HciUsbTransportFactory
import com.limelight.preferences.PreferenceConfiguration

class UsbDriverService : Service(), UsbDriverListener {

    private data class StartRequest(val claimAllAvailableOverride: Boolean?)

    private var usbManager: UsbManager? = null
    private var prefConfig: PreferenceConfiguration? = null
    @Volatile private var started = false
    private var receiverRegistered = false

    // v11 频响标定：adb 广播触发，独立于 USB 事件接收器（必须 RECEIVER_EXPORTED 才能收到 adb 广播）。
    private var sweepReceiverRegistered = false
    /** v17 诊断：Kishi 波形候选只在 (试运行状态/实例/布局) 变化时打印一次，避免每次发现都刷屏。 */
    private val loggedKishiCandidates = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private var hapticSweep: KishiHapticsSweep? = null
    private val sweepReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                ACTION_HAPTIC_SWEEP -> handleHapticSweepCommand(intent)
                ACTION_HAPTIC_SWEEP_STOP -> stopHapticSweep()
                ACTION_HAPTIC_EQ_ON -> setHapticEq(true)
                ACTION_HAPTIC_EQ_OFF -> setHapticEq(false)
                ACTION_HAPTIC_EQ_TOGGLE -> setHapticEq(null)
                ACTION_HAPTIC_DEVICE_EQ_ON -> setHapticDeviceEq(true)
                ACTION_HAPTIC_DEVICE_EQ_OFF -> setHapticDeviceEq(false)
                ACTION_HAPTIC_DEVICE_EQ_TOGGLE -> setHapticDeviceEq(null)
                ACTION_HAPTIC_DS5TARGET_ON -> setHapticDs5Target(true)
                ACTION_HAPTIC_DS5TARGET_OFF -> setHapticDs5Target(false)
                ACTION_HAPTIC_DS5TARGET_TOGGLE -> setHapticDs5Target(null)
                ACTION_HAPTIC_IMPACT_ON -> setHapticImpact(true)
                ACTION_HAPTIC_IMPACT_OFF -> setHapticImpact(false)
                ACTION_HAPTIC_IMPACT_TOGGLE -> setHapticImpact(null)
                ACTION_HAPTIC_IMPACTWIDE_ON -> setHapticImpactWideband(true)
                ACTION_HAPTIC_IMPACTWIDE_OFF -> setHapticImpactWideband(false)
                ACTION_HAPTIC_IMPACTWIDE_TOGGLE -> setHapticImpactWideband(null)
                ACTION_HAPTIC_HARMONIC_ON -> setHapticHarmonic(true)
                ACTION_HAPTIC_HARMONIC_OFF -> setHapticHarmonic(false)
                ACTION_HAPTIC_HARMONIC_TOGGLE -> setHapticHarmonic(null)
                ACTION_HAPTIC_OFFICIALMATH_ON -> setHapticOfficialMath(true)
                ACTION_HAPTIC_OFFICIALCOMP_ON -> setHapticOfficialComp(true)
                ACTION_HAPTIC_OFFICIALCOMP_OFF -> setHapticOfficialComp(false)
                ACTION_HAPTIC_OFFICIALCOMP_TOGGLE -> setHapticOfficialComp(null)
                ACTION_HAPTIC_FRAMETIME_10 -> setHapticFrameTime(10)
                ACTION_HAPTIC_FRAMETIME_40 -> setHapticFrameTime(40)
                ACTION_HAPTIC_COMPTABLE_1 -> setHapticCompTable(1)
                ACTION_HAPTIC_COMPTABLE_2 -> setHapticCompTable(2)
                ACTION_HAPTIC_COMPTABLE_3 -> setHapticCompTable(3)
                ACTION_HAPTIC_COMPTABLE_4 -> setHapticCompTable(4)
                ACTION_HAPTIC_COMPTABLE_5 -> setHapticCompTable(5)
                ACTION_HAPTIC_COMPTABLE_6 -> setHapticCompTable(6)
                ACTION_HAPTIC_COMPTABLE_7 -> setHapticCompTable(7)
                ACTION_HAPTIC_OFFICIALMATH_OFF -> setHapticOfficialMath(false)
                ACTION_HAPTIC_OFFICIALMATH_TOGGLE -> setHapticOfficialMath(null)
                ACTION_CHROMA_NORM_MAX -> setChromaBrightness(0)
                ACTION_CHROMA_NORM_RAW -> setChromaBrightness(1)
                ACTION_CHROMA_NORM_PEAK -> setChromaBrightness(2)
                ACTION_CHROMA_SMOOTH_ON -> setChromaSmoothing(true)
                ACTION_CHROMA_SMOOTH_OFF -> setChromaSmoothing(false)
                ACTION_CHROMA_DIAG -> logChromaStatus()
                ACTION_HAPTIC_AMP_DB_ON -> setHapticAmpDbLaw(true)
                ACTION_HAPTIC_AMP_DB_OFF -> setHapticAmpDbLaw(false)
                ACTION_HAPTIC_AMP_DB_TOGGLE -> setHapticAmpDbLaw(null)
                ACTION_HAPTIC_TRANSIENT_ON -> setHapticTransients(true)
                ACTION_HAPTIC_TRANSIENT_OFF -> setHapticTransients(false)
                ACTION_HAPTIC_TRANSIENT_TOGGLE -> setHapticTransients(null)
                ACTION_HAPTIC_SUBWIN_FREQ_ON -> setHapticSubwindowFrequency(true)
                ACTION_HAPTIC_SUBWIN_FREQ_OFF -> setHapticSubwindowFrequency(false)
                ACTION_HAPTIC_SUBWIN_FREQ_TOGGLE -> setHapticSubwindowFrequency(null)
                ACTION_HAPTIC_DRX_ON -> setHapticDrx(true)
                ACTION_HAPTIC_DRX_OFF -> setHapticDrx(false)
                ACTION_HAPTIC_DRX_TOGGLE -> setHapticDrx(null)
                ACTION_HAPTIC_CONTINUITY_ON -> setHapticContinuity(true)
                ACTION_HAPTIC_CONTINUITY_OFF -> setHapticContinuity(false)
                ACTION_HAPTIC_CONTINUITY_TOGGLE -> setHapticContinuity(null)
                ACTION_HAPTIC_INV_ON -> setHapticInverse(true)
                ACTION_HAPTIC_INV_OFF -> setHapticInverse(false)
                ACTION_HAPTIC_INV_TOGGLE -> setHapticInverse(null)
                ACTION_HAPTIC_IMU_DUMP_START -> startHapticImuDump()
                ACTION_HAPTIC_IMU_DUMP_STOP -> stopHapticImuDump()
                ACTION_TABLET_ACCEL_START -> startTabletAccelDump()
                ACTION_TABLET_ACCEL_STOP -> stopTabletAccelDump()
                ACTION_DS5_TEST_START -> startDs5HapticTest(intent)
                ACTION_DS5_TEST_STOP -> stopDs5HapticTest()
                ACTION_PCM_REPLAY_START -> startPcmReplay(intent)
                ACTION_PCM_REPLAY_STOP -> stopPcmReplay()
                ACTION_HAPTIC_UPSTREAM_ON -> setUpstreamWaveformTrial(true)
                ACTION_HAPTIC_UPSTREAM_OFF -> setUpstreamWaveformTrial(false)
                ACTION_HAPTIC_RAW_TONE -> triggerRawTone()
                ACTION_HAPTIC_PCM_DUMP_START -> startHapticPcmDump()
                ACTION_HAPTIC_PCM_DUMP_STOP -> stopHapticPcmDump()
            }
        }
    }
    @Volatile private var claimAllAvailableOverride: Boolean? = null
    @Volatile private var wirelessBridge: DualSenseWirelessBridgeManager? = null
    @Volatile private var wirelessBridgeDeviceId: Int? = null
    @Volatile private var wirelessDiscoveryStarted = false
    @Volatile private var wirelessConnectAttempted = false

    /** 雷蛇 0x0E 触感：USB 授权去重（同一设备 60s 内不重复弹窗）。 */
    private val razerPermissionAskedAt = HashMap<String, Long>()

    private val receiver = UsbEventReceiver()
    private val binder = UsbDriverBinder()

    private val controllers = ArrayList<AbstractController>()
    private val controllersLock = Any()
    private val sessionLock = forwardingLock
    private val controllerDevices = mutableMapOf<AbstractController, String>()
    private val sessionOwner = UsbDriverSessionOwner()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val sessionHandoff = UsbDriverSessionHandoff<StartRequest>()
    private val stopCallbacks = mutableListOf<() -> Unit>()
    private var stopResult = UsbDriverStopResult().apply { finish() }

    @Volatile private var listener: ControllerDriverListener? = null
    @Volatile private var stateListener: UsbDriverStateListener? = null

    private val waveformRegistry = HapticBackendRegistry()
    private val waveformRoutes = HapticRouteCatalog(ControllerDriverIdAllocator::allocate)
    private val waveformPermissionRequests = mutableSetOf<Int>()

    /** Rates waveform-channel rebuilds per device so failures cannot loop the USB lifecycle. */
    private class WaveformPacing(val attempts: Int, val blockedUntilMs: Long)
    private val waveformPacing = java.util.concurrent.ConcurrentHashMap<String, WaveformPacing>()
    private val waveformRetryRunnables = java.util.concurrent.ConcurrentHashMap<String, Runnable>()

    override fun onSystemWaveformSinkAvailable(route: HapticRouteSnapshot, sink: WaveformHapticsSink,
                                              onAssociationLost: () -> Unit) {
        listener?.onSystemWaveformSinkAvailable(route, sink, onAssociationLost)
    }

    override fun onSystemWaveformSinkGone(routeId: Int) {
        waveformRoutes.snapshots().firstOrNull { it.id == routeId }?.let { route ->
            val state = when {
                forwardingReservations.contains(route.device.instance) -> HapticAvailability.BUSY
                route.capability.availability == HapticAvailability.FAILED -> HapticAvailability.FAILED
                route.capability.availability == HapticAvailability.NEEDS_ASSOCIATION -> HapticAvailability.NEEDS_ASSOCIATION
                else -> HapticAvailability.DISCONNECTED
            }
            publishWaveform(route, state)
        }
        listener?.onSystemWaveformSinkGone(routeId)
    }

    private fun publishWaveform(route: HapticRouteSnapshot, state: HapticAvailability) {
        waveformRoutes.update(route.id, route.capability.copy(availability = state))?.let {
            listener?.onWaveformRouteChanged(it)
        }
    }

    override fun reportControllerState(
        controllerId: Int, buttonFlags: Int,
        leftStickX: Float, leftStickY: Float,
        rightStickX: Float, rightStickY: Float,
        leftTrigger: Float, rightTrigger: Float
    ) {
        listener?.reportControllerState(
            controllerId, buttonFlags,
            leftStickX, leftStickY, rightStickX, rightStickY,
            leftTrigger, rightTrigger
        )
    }

    override fun reportControllerMotion(controllerId: Int, motionType: Byte, x: Float, y: Float, z: Float) {
        listener?.reportControllerMotion(controllerId, motionType, x, y, z)
    }

    override fun reportControllerMotionFrame(
        controllerId: Int, gx: Float, gy: Float, gz: Float, ax: Float, ay: Float, az: Float
    ) {
        listener?.reportControllerMotionFrame(controllerId, gx, gy, gz, ax, ay, az)
    }

    override fun reportControllerBattery(
        controllerId: Int,
        batteryState: Byte,
        batteryPercentage: Byte
    ) {
        listener?.reportControllerBattery(controllerId, batteryState, batteryPercentage)
    }

    override fun reportControllerTouch(
        controllerId: Int,
        eventType: Byte,
        pointerId: Int,
        x: Float,
        y: Float
    ) {
        listener?.reportControllerTouch(controllerId, eventType, pointerId, x, y)
    }

    override fun isControllerReady(controllerId: Int): Boolean =
        listener?.isControllerReady(controllerId) ?: false

    override fun onDualSenseNativeHapticsSinkAvailable(
        controllerId: Int,
        sink: DualSenseNativeHapticsSink
    ) {
        val route = waveformRoutes.snapshots().firstOrNull { it.id == controllerId }
        if (route == null) { sink.stop(); return }
        val candidate = waveformRegistry.discover(route.device)
            .singleOrNull { it.capability.backendId == route.capability.backendId }
        if (candidate == null) { sink.stop(); return }
        val availability = HapticActivationPolicy.evaluate(candidate, Build.VERSION.SDK_INT,
            prefConfig?.allowExperimentalHaptics == true, hasPermission = true, uniqueDevice = true,
            reserved = forwardingReservations.contains(route.device.instance))
        if (availability != HapticAvailability.INITIALIZING) {
            publishWaveform(route, availability)
            sink.stop()
            return
        }
        listener?.onDualSenseNativeHapticsSinkAvailable(controllerId, sink)
    }

    override fun onDualSenseNativeHapticsSinkGone(controllerId: Int) {
        waveformRoutes.snapshots().firstOrNull { it.id == controllerId }?.let {
            publishWaveform(it, HapticAvailability.DISCONNECTED)
        }
        listener?.onDualSenseNativeHapticsSinkGone(controllerId)
    }

    override fun deviceRemoved(controller: AbstractController) {
        val suppressCallback = sessionLock.withLock {
            synchronized(controllersLock) {
                controllers.remove(controller)
            }
            sessionHandoff.isStoppingController(controller.getControllerId())
        }
        try {
            // Removal can precede deviceAdded(). Keep the path available so the
            // listener can retire an initial slot even without a controller context.
            if (!suppressCallback) listener?.deviceRemoved(controller)
        } finally {
            synchronized(controllersLock) { controllerDevices.remove(controller) }
        }
        if (controller is UsbWaveformController && started) mainHandler.post {
            sessionLock.withLock {
                if (started) usbManager?.let { manager ->
                    manager.deviceList[controller.route.device.instance]?.let { discoverWaveformRoutes(manager, it) }
                }
            }
        }
    }

    override fun deviceAdded(controller: AbstractController) {
        listener?.deviceAdded(controller)
    }

    inner class UsbEventReceiver : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            runCatching {
                val action = intent.action

                if (action == UsbManager.ACTION_USB_DEVICE_ATTACHED) {
                    @Suppress("DEPRECATION")
                    val device: UsbDevice? = intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)

                    Handler(Looper.getMainLooper()).postDelayed({
                        device?.let { handleUsbDeviceStateSafely(it) }
                    }, 1000)
                } else if (action == UsbManager.ACTION_USB_DEVICE_DETACHED) {
                    @Suppress("DEPRECATION")
                    val device: UsbDevice? = intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
                    // 释放鸿蒙移植链路的 0x0E 触感 / Chroma 灯效资源
                    if (device != null && RazerKishiFeatureHub.isRazerKishi(device)) {
                        RazerKishiFeatureHub.getInstance().detach()
                    }
                    device?.let(::forwardingDeviceDetached)
                    val removedRouteIds = ArrayList<Int>()
                    val companions = sessionLock.withLock {
                        val companions = synchronized(controllersLock) {
                            controllers.filter { it is UsbWaveformController && controllerDevices[it] == device?.deviceName }
                        }
                        device?.let { detached ->
                            waveformRoutes.remove(detached.deviceName).forEach { route ->
                                waveformPermissionRequests.remove(route.id)
                                removedRouteIds.add(route.id)
                            }
                            // A replug is a fresh attempt; forget any failure backoff.
                            waveformPacing.remove(detached.deviceName)
                        }
                        // Removing one of two identical devices can make the remaining route unambiguous.
                        mainHandler.post {
                            usbManager?.deviceList?.values?.forEach { remaining ->
                                sessionLock.withLock { if (started) discoverWaveformRoutes(usbManager!!, remaining) }
                            }
                        }
                        if (device?.deviceId == wirelessBridgeDeviceId) {
                            stopWirelessBridgeLocked(adapterPresent = false)
                        }
                        companions
                    }
                    // Both notifications and stop may synchronously re-enter the service.
                    // Release sessionLock before invoking any waveform teardown callbacks.
                    removedRouteIds.forEach { listener?.onWaveformRouteGone(it) }
                    companions.forEach { it.stop() }
                } else if (action == ACTION_USB_PERMISSION) {
                    try {
                        @Suppress("DEPRECATION")
                        val device: UsbDevice? =
                            intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
                        // The prompt has settled; forget the in-flight request so a later
                        // discovery may prompt again instead of being wedged by the dedupe set.
                        device?.deviceName?.let { instance ->
                            waveformRoutes.snapshots()
                                .filter { it.device.instance == instance }
                                .forEach { waveformPermissionRequests.remove(it.id) }
                        }
                        if (intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)) {
                            device?.let { handleUsbDeviceStateSafely(it) }
                        }
                    } finally {
                        notifyPermissionPromptCompleted()
                    }
                }
            }.onFailure {
                LimeLog.warning("Unable to process USB permission result: ${it.message}")
            }
        }
    }

    inner class UsbDriverBinder : Binder() {
        fun setListener(listener: UsbDriverListener?) {
            sessionLock.withLock {
                if (sessionOwner.hasActiveSession()) {
                    LimeLog.warning("Ignoring legacy USB listener update while a stream session owns the driver")
                    return
                }
                setListenerLocked(listener)
            }
        }

        fun setStateListener(stateListener: UsbDriverStateListener?) {
            sessionLock.withLock {
                if (sessionOwner.hasActiveSession()) {
                    LimeLog.warning("Ignoring legacy USB state-listener update while a stream session owns the driver")
                    return
                }
                this@UsbDriverService.stateListener = stateListener
            }
        }

        fun start() {
            sessionLock.withLock {
                if (sessionOwner.hasActiveSession()) {
                    LimeLog.warning("Ignoring legacy USB start while a stream session owns the driver")
                    return
                }
                this@UsbDriverService.start(claimAllAvailableOverride = null)
            }
        }

        fun attachSession(
            listener: UsbDriverListener?,
            stateListener: UsbDriverStateListener
        ): Long {
            return sessionLock.withLock {
                if (sessionOwner.hasActiveSession()) {
                    LimeLog.warning("Replacing an active USB driver session with a new stream session")
                }
                val token = sessionOwner.acquire()
                setListenerLocked(listener)
                this@UsbDriverService.stateListener = stateListener
                this@UsbDriverService.start(claimAllAvailableOverride = null)
                token
            }
        }

        fun updateSessionListener(token: Long, listener: UsbDriverListener?) {
            sessionLock.withLock {
                if (sessionOwner.owns(token)) {
                    setListenerLocked(listener)
                }
            }
        }

        fun releaseSession(token: Long, onReleased: () -> Unit = {}) {
            sessionLock.withLock {
                if (!sessionOwner.release(token)) {
                    mainHandler.post { onReleased() }
                    return
                }
                setListenerLocked(null)
                stateListener = null
                sessionHandoff.cancelPendingStart()
                this@UsbDriverService.stop(onReleased)
            }
        }

        /**
         * Temporarily claims every supported USB controller for the shortcut test screen.
         * Returns true when at least one controller has started and will report readiness through
         * [UsbDriverListener.deviceAdded]. A live stream session keeps exclusive ownership.
         */
        fun startForDiagnostics(): Boolean {
            return sessionLock.withLock {
                if (sessionOwner.hasActiveSession()) {
                    return@withLock false
                }
                this@UsbDriverService.start(claimAllAvailableOverride = true)
                synchronized(controllersLock) { controllers.isNotEmpty() } ||
                    (sessionHandoff.isStopping && sessionHandoff.pendingStartMatches {
                        it.claimAllAvailableOverride == true
                    })
            }
        }

        /** Returns whether a claimed controller is still active or initializing. */
        fun hasActiveControllers(): Boolean {
            return sessionLock.withLock {
                synchronized(controllersLock) { controllers.isNotEmpty() } ||
                    wirelessBridge?.state == DualSenseWirelessBridgeState.ACTIVE ||
                    (sessionHandoff.isStopping && sessionHandoff.pendingStartMatches {
                        it.claimAllAvailableOverride == true
                    })
            }
        }

        fun dualSenseWirelessBridgeState(): String =
            wirelessBridge?.state?.name ?: DualSenseWirelessBridgeState.DETACHED.name

        fun retryDualSenseWirelessDiscovery(): Boolean {
            return sessionLock.withLock {
                val bridge = wirelessBridge ?: return@withLock false
                if (bridge.state != DualSenseWirelessBridgeState.READY) return@withLock false
                wirelessDiscoveryStarted = true
                wirelessConnectAttempted = false
                bridge.startDiscovery()
            }
        }

        fun stop(onStopped: () -> Unit = {}) {
            sessionLock.withLock {
                if (sessionOwner.hasActiveSession()) {
                    LimeLog.warning("Ignoring legacy USB stop while a stream session owns the driver")
                    mainHandler.post { onStopped() }
                    return
                }
                sessionHandoff.cancelPendingStart()
                this@UsbDriverService.stop(onStopped)
            }
        }
    }

    private fun setListenerLocked(listener: UsbDriverListener?) {
        this.listener = listener

        if (listener != null) {
            waveformRoutes.snapshots().forEach(listener::onWaveformRouteChanged)
            val controllerSnapshot = synchronized(controllersLock) {
                controllers.toList()
            }
            for (controller in controllerSnapshot) {
                if (controller is UsbWaveformController) controller.announce()
                else listener.deviceAdded(controller)
            }
        }
    }

    private fun handleUsbDeviceState(device: UsbDevice) {
        val mgr = usbManager ?: return
        val config = prefConfig ?: return

        // 每次设备事件都顺手清掉“实例已不在场、路由却还挂着”的陈旧波形路由：
        // Android 的 attach/detach 广播会与真实插入顺序错位（实测同一台 DS5 在
        // 005→006→002 三次重枚举后，波形触觉卡片残留 3 条同型号条目）。
        purgeStaleWaveformRoutes(mgr)

        // 雷蛇 Kishi Ultra：挂载鸿蒙移植的 0x0E PCM 震动 + DS5 灯光同步链路。
        // 只接管触感/灯效输出端；这里刻意 **不 return**，让后续的手柄输入驱动
        // 挂载流程照常执行（Kishi 的按键走 V+ 既有 USB/InputDevice 体系）。
        // 与 V+ 原有 55AA Kishi 波形路由的互斥在 discoverWaveformRoutes() 内处理。
        if (RazerKishiFeatureHub.isRazerKishi(device)) {
            val hub = RazerKishiFeatureHub.getInstance()
            if (prefConfig?.razer0eHaptics != true) {
                // 开关关闭：完全不接管 0x0E，也不申请 USB 授权（用户要求：关闭时就是无震动）
                hub.hapticsEnabled = false
                hub.detach()
            } else if (!mgr.hasPermission(device)) {
                val now = SystemClock.elapsedRealtime()
                val last = razerPermissionAskedAt[device.deviceName] ?: 0L
                if (now - last > 60_000L) {
                    razerPermissionAskedAt[device.deviceName] = now
                    LimeLog.info("RazerKishiHub: 申请 USB 授权（每次重新插拔需确认一次）")
                    requestUsbPermission(mgr, device, "Razer Kishi haptics")
                }
            } else {
                razerPermissionAskedAt.remove(device.deviceName)
                hub.hapticsEnabled = true
                hub.applyPcmMode(true)
                // 0x0E 接管成功后摘掉上游 55AA Kishi 波形路由：授权弹窗期间 discovery
                // 会先建出一条 55AA route（它假设 interface 3 + 64B OUT，而真机 Ultra 的
                // HD 触感在 interface 4，建 sink 必然失败），不清理的话卡片会一直显示
                // “波形输出失败”。
                if (hub.attach(mgr, device) && !hub.isUpstreamWaveformTrial()) {
                    dropUpstreamKishiWaveformRoute(device)
                }
            }
        }

        val companionOwnsDevice = discoverWaveformRoutes(mgr, device)
        if (forwardingReservations.contains(device.deviceName) || companionOwnsDevice) return
        if (synchronized(controllersLock) { controllerDevices.values.contains(device.deviceName) }) return

        if (config.dualSenseWirelessBridge && handleWirelessBridgeAdapter(mgr, device)) {
            return
        }

        // The service is also bound when only the wireless bridge is enabled. Do not claim
        // ordinary gamepads unless the existing USB driver preference is independently enabled.
        if (!config.usbDriver) return

        if (shouldClaimDevice(device, claimAllAvailableOverride ?: config.bindAllUsb)) {
            if (!mgr.hasPermission(device)) {
                try {
                    notifyPermissionPromptStarting()

                    var intentFlags = 0
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        intentFlags = intentFlags or PendingIntent.FLAG_MUTABLE
                    }

                    val i = Intent(ACTION_USB_PERMISSION)
                    i.setPackage(packageName)

                    mgr.requestPermission(device, PendingIntent.getBroadcast(this, 0, i, intentFlags))
                } catch (e: RuntimeException) {
                    LimeLog.warning("Unable to request USB controller permission: ${e.message}")
                    Handler(Looper.getMainLooper()).post {
                        runCatching {
                            Toast.makeText(
                                this,
                                this.getText(R.string.error_usb_prohibited),
                                Toast.LENGTH_LONG
                            ).show()
                        }
                    }
                    notifyPermissionPromptCompleted()
                }
                return
            }

            val connection = runCatching { mgr.openDevice(device) }
                .onFailure {
                    LimeLog.warning("Unable to open USB controller: ${it.message}")
                }
                .getOrNull()
            if (connection == null) {
                return
            }

            val controller = runCatching {
                when {
                    XboxOneController.canClaimDevice(device) ->
                        XboxOneController(device, connection, ControllerDriverIdAllocator.allocate(), this)
                    Xbox360Controller.canClaimDevice(device) ->
                        Xbox360Controller(device, connection, ControllerDriverIdAllocator.allocate(), this)
                    Xbox360WirelessDongle.canClaimDevice(device) ->
                        Xbox360WirelessDongle(device, connection, ControllerDriverIdAllocator.allocate(), this)
                    SwitchProController.canClaimDevice(device) ->
                        SwitchProController(device, connection, ControllerDriverIdAllocator.allocate(), this)
                    DualSenseUsbController.canClaimDevice(device) ->
                        DualSenseUsbController(device, connection,
                            waveformRoutes.snapshots().firstOrNull { it.device.instance == device.deviceName }
                                ?.let(::renewWaveformRoute)?.id
                                ?: ControllerDriverIdAllocator.allocate(), this)
                    Dualshock4Controller.canClaimDevice(device) ->
                        Dualshock4Controller(device, connection, ControllerDriverIdAllocator.allocate(), this)
                    else -> null
                }
            }.onFailure {
                LimeLog.warning("Unable to initialize USB controller: ${it.message}")
            }.getOrNull()

            if (controller == null) {
                runCatching { connection.close() }
                return
            }
            // start() can announce the controller before returning. Publish its path first
            // so the listener can reject a source already leased to USB/IP.
            synchronized(controllersLock) { controllerDevices[controller] = device.deviceName }
            if (!runCatching { controller.start() }.getOrDefault(false)) {
                synchronized(controllersLock) { controllerDevices.remove(controller) }
                runCatching { connection.close() }
                return
            }

            val retained = synchronized(controllersLock) {
                if (started) {
                    controllers.add(controller)
                    controllerDevices[controller] = device.deviceName
                    true
                } else {
                    false
                }
            }
            if (!retained) {
                runCatching { controller.stop() }.onFailure {
                    LimeLog.warning("Unable to stop stale USB controller: ${it.message}")
                }
                synchronized(controllersLock) { controllerDevices.remove(controller) }
            }
        }
    }

    private fun handleWirelessBridgeAdapter(mgr: UsbManager, device: UsbDevice): Boolean {
        val descriptor = HciUsbDeviceProbe.probe(device) ?: return false
        val currentDeviceId = wirelessBridgeDeviceId
        if (currentDeviceId != null) {
            if (currentDeviceId != device.deviceId) {
                LimeLog.warning("Ignoring additional USB HCI adapter while DualSense bridge is active")
            }
            return true
        }

        if (!mgr.hasPermission(device)) {
            requestUsbPermission(mgr, device, "DualSense wireless bridge")
            return true
        }

        val connection = runCatching { mgr.openDevice(device) }
            .onFailure {
                LimeLog.warning("Unable to open DualSense bridge adapter: ${it.message}")
            }
            .getOrNull() ?: return true

        val keyStore: HciLinkKeyStore = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            AndroidKeystoreHciLinkKeyStore(this)
        } else {
            EphemeralHciLinkKeyStore()
        }
        val manager = DualSenseWirelessBridgeManager(
            controllerListener = this,
            linkKeyStore = keyStore,
            hostFactory = { bootstrapListener ->
                HciDualSenseWirelessBridgeHost(
                    HciAdapterBootstrap(
                        HciUsbTransportFactory.create(connection, descriptor),
                        bootstrapListener
                    )
                )
            },
            listener = wirelessBridgeListener
        )
        wirelessBridgeDeviceId = device.deviceId
        wirelessBridge = manager
        wirelessDiscoveryStarted = false
        wirelessConnectAttempted = false
        LimeLog.info(
            "DualSense bridge adapter claimed: " +
                "%04X:%04X profile=%s".format(
                    descriptor.vendorId,
                    descriptor.productId,
                    descriptor.profile
                )
        )
        if (!manager.start()) {
            stopWirelessBridge(adapterPresent = true)
        }
        return true
    }

    private fun requestUsbPermission(mgr: UsbManager, device: UsbDevice, purpose: String) {
        try {
            notifyPermissionPromptStarting()
            var intentFlags = 0
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                intentFlags = intentFlags or PendingIntent.FLAG_MUTABLE
            }
            val intent = Intent(ACTION_USB_PERMISSION).apply { setPackage(packageName) }
            mgr.requestPermission(
                device,
                PendingIntent.getBroadcast(this, device.deviceId, intent, intentFlags)
            )
        } catch (e: RuntimeException) {
            LimeLog.warning("Unable to request USB permission for $purpose: ${e.message}")
            notifyPermissionPromptCompleted()
        }
    }

    private val wirelessBridgeListener = object : DualSenseWirelessBridgeListener {
        override fun onAdapterReady(capabilities: HciAdapterCapabilities) {
            val version = capabilities.localVersion
            LimeLog.info(
                "DualSense bridge adapter ready: acl_mtu=${capabilities.aclDataPacketLength} " +
                    "acl_slots=${capabilities.aclPacketCredits} " +
                    "page_scan=${capabilities.pageScanEnabled} " +
                    "manufacturer=${version?.manufacturerId ?: "unknown"} " +
                    "hci_revision=${version?.hciRevision ?: "unknown"}"
            )
        }

        override fun onStateChanged(state: DualSenseWirelessBridgeState) {
            LimeLog.info("DualSense wireless bridge state: $state")
            runCatching { stateListener?.onDualSenseWirelessBridgeStateChanged(state.name) }
            if (state == DualSenseWirelessBridgeState.READY) {
                Handler(Looper.getMainLooper()).post(::driveWirelessBridge)
            }
        }

        override fun onDeviceFound(device: HciDiscoveredDevice) {
            LimeLog.info(
                "DualSense wireless candidate: ${device.name ?: "unnamed"} " +
                    "address=**:**:**:${device.address.toString().takeLast(8)}"
            )
        }

        override fun onFailure(failure: DualSenseWirelessBridgeFailure) {
            LimeLog.warning("DualSense wireless bridge ${failure.stage} failure: $failure")
        }
    }

    private fun driveWirelessBridge() {
        sessionLock.withLock {
            if (!started || prefConfig?.dualSenseWirelessBridge != true) return
            val bridge = wirelessBridge ?: return
            if (bridge.state != DualSenseWirelessBridgeState.READY) return
            val candidates = bridge.discoveredDevices()
            if (candidates.isEmpty()) {
                if (!wirelessDiscoveryStarted) {
                    wirelessDiscoveryStarted = true
                    bridge.startDiscovery()
                }
                return
            }
            if (!wirelessConnectAttempted) {
                wirelessConnectAttempted = true
                bridge.connect(candidates.first().address.value)
            }
        }
    }

    private fun stopWirelessBridge(adapterPresent: Boolean) {
        sessionLock.withLock { stopWirelessBridgeLocked(adapterPresent) }
    }

    private fun stopWirelessBridgeLocked(adapterPresent: Boolean) {
        val bridge = wirelessBridge
        wirelessBridge = null
        wirelessBridgeDeviceId = null
        wirelessDiscoveryStarted = false
        wirelessConnectAttempted = false
        runCatching { bridge?.close(adapterPresent) }.onFailure {
            LimeLog.warning("Unable to stop DualSense wireless bridge: ${it.message}")
        }
        runCatching {
            stateListener?.onDualSenseWirelessBridgeStateChanged(
                DualSenseWirelessBridgeState.DETACHED.name
            )
        }
    }

    private fun handleUsbDeviceStateSafely(device: UsbDevice) {
        if (!sessionLock.tryLock()) {
            Handler(Looper.getMainLooper()).postDelayed(
                { handleUsbDeviceStateSafely(device) },
                USB_SESSION_RETRY_DELAY_MS
            )
            return
        }

        try {
            if (!started) {
                return
            }
            runCatching { handleUsbDeviceState(device) }.onFailure {
                LimeLog.warning("Unable to process USB controller: ${it.message}")
            }
        } finally {
            sessionLock.unlock()
        }
    }

    /** Runs for every attached USB device, independently of input-driver preferences. */
    private fun discoverWaveformRoutes(mgr: UsbManager, device: UsbDevice): Boolean {
        // 0x0E 已接管时，先摘掉可能在此之前（授权弹窗期间）建出来的上游 55AA 路由。
        // v16：55AA 原始 PCM 试运行期间反而要保留/重建上游路由，所以跳过这一步。
        if (RazerKishiFeatureHub.isRazerKishi(device) &&
            RazerKishiFeatureHub.getInstance().hasAttachedSink() &&
            !RazerKishiFeatureHub.getInstance().isUpstreamWaveformTrial()) {
            dropUpstreamKishiWaveformRoute(device)
        }
        val identity = UsbWaveformBackends.identity(device)
        if (waveformRoutes.snapshots().any { it.device.instance == identity.instance && it.device != identity }) {
            waveformRoutes.remove(identity.instance).forEach {
                waveformPermissionRequests.remove(it.id)
                listener?.onWaveformRouteGone(it.id)
            }
            waveformPacing.remove(identity.instance)
            val oldOwners = synchronized(controllersLock) {
                controllers.filter { controllerDevices[it] == identity.instance }
            }
            if (oldOwners.isNotEmpty()) {
                oldOwners.forEach { owner ->
                    owner.stopWithResult { result ->
                        if (result.isSuccess) mainHandler.post { handleUsbDeviceStateSafely(device) }
                    }
                }
                return true
            }
        }
        // 鸿蒙移植：0x0E 已接管该雷蛇设备的触感时，排除 V+ 原有的 55AA Kishi
        // 波形后端，避免两个 sink 抢同一个 USB 接口（55AA 在鸿蒙侧实测全静音）。
        // 用 hasAttachedSink() 而不是 isKishiHapticsTakenOver()：真机 Ultra 的 55AA
        // 必然建 sink 失败，必须在 0x0E claim 成功后就立刻让路，否则会先留下一条
        // “波形输出失败”的残留路由。
        val allCandidates = waveformRegistry.discover(identity)
        if (RazerKishiFeatureHub.isRazerKishi(device)) {
            val trial = RazerKishiFeatureHub.getInstance().isUpstreamWaveformTrial()
            val signature = "trial=$trial|${identity.instance}|" + allCandidates.joinToString(";") {
                "${it.capability.backendId}:${it.layoutMatches}:${it.interfaceId}:${it.endpointAddress}"
            }
            if (loggedKishiCandidates.add(signature)) {
                LimeLog.info("USB waveform: Kishi 候选 ${allCandidates.size} 个 " +
                    allCandidates.joinToString("；") {
                        "${it.capability.backendId} layout=${it.layoutMatches} " +
                            "iface=${it.interfaceId} ep=${it.endpointAddress?.let { a -> "0x%02x".format(a) } ?: "-"}"
                    })
            }
        }
        val hub = RazerKishiFeatureHub.getInstance()
        val candidates = if (!hub.isUpstreamWaveformTrial() && hub.hasAttachedSink())
            allCandidates.filter { it.capability.backendId != KishiUsbHapticProfile.id }
        else allCandidates
        // One output companion per device: an ambiguous claim opens nothing rather than
        // guessing between competing protocols.
        val selected = candidates.singleOrNull {
            it.ownership == HapticBackendOwnership.OUTPUT_COMPANION &&
                it.capability.output == HapticOutput.WAVEFORM_STREAM && it.layoutMatches
        }
        val unique = mgr.deviceList.values.count {
            it.vendorId == device.vendorId && it.productId == device.productId
        } == 1
        var companionOwnsDevice = false
        for (candidate in candidates) {
            val route = waveformRoutes.discover(identity, candidate.capability)
            val state = if (candidate.layoutMatches && selected == null) HapticAvailability.NEEDS_ASSOCIATION
                else HapticActivationPolicy.evaluate(candidate, Build.VERSION.SDK_INT,
                prefConfig?.allowExperimentalHaptics == true, mgr.hasPermission(device), unique,
                forwardingReservations.contains(device.deviceName))
            if (!unique) {
                val ambiguous = synchronized(controllersLock) {
                    controllers.filter { it is UsbWaveformController &&
                        it.getVendorId() == device.vendorId && it.getProductId() == device.productId }
                }
                ambiguous.forEach { controller ->
                    val existing = (controller as UsbWaveformController).route
                    publishWaveform(existing, HapticAvailability.NEEDS_ASSOCIATION)
                    controller.stop()
                }
            }
            val alreadyOwned = synchronized(controllersLock) { controllers.any { it.getControllerId() == route.id } }
            if (alreadyOwned) {
                companionOwnsDevice = companionOwnsDevice || candidate.ownership == HapticBackendOwnership.OUTPUT_COMPANION
                continue
            }
            val reportedState = if (candidate.ownership == HapticBackendOwnership.INPUT_DRIVER &&
                state == HapticAvailability.INITIALIZING) HapticAvailability.UNSUPPORTED_PATH else state
            publishWaveform(route, reportedState)
            // The existing driver owns combined input/UAC devices. Discovery never steals its interfaces.
            if (candidate.ownership != HapticBackendOwnership.OUTPUT_COMPANION) continue
            if (candidate != selected) continue
            if (state == HapticAvailability.NEEDS_PERMISSION) {
                if (waveformPermissionRequests.add(route.id)) requestUsbPermission(mgr, device, "Controller waveform haptics")
            }
            if (state != HapticAvailability.INITIALIZING) continue
            val pacing = waveformPacing[identity.instance]
            if (pacing != null) {
                if (pacing.attempts >= MAX_WAVEFORM_BUILDS_PER_DEVICE) {
                    // Failure budget exhausted for this session. Stick at FAILED until the
                    // device is re-enumerated (replug/identity change) or the USB session
                    // restarts — both clear pacing — instead of cycling the channel forever.
                    publishWaveform(route, HapticAvailability.FAILED)
                    continue
                }
                val nowMs = SystemClock.elapsedRealtime()
                if (nowMs < pacing.blockedUntilMs) {
                    scheduleWaveformRetry(identity.instance, pacing.blockedUntilMs - nowMs)
                    publishWaveform(route, HapticAvailability.FAILED)
                    continue
                }
            }
            val activeRoute = renewWaveformRoute(route) ?: continue
            val sink = UsbWaveformBackends.create(mgr, device, candidate) { capability ->
                // Worker callbacks are connection-scoped. Ignore completions after detach/replacement.
                mainHandler.post {
                    var failedCompanion: UsbWaveformController? = null
                    sessionLock.withLock {
                        if (!started) return@post
                        val companion = synchronized(controllersLock) {
                            controllers.firstOrNull {
                                it.getControllerId() == activeRoute.id && it is UsbWaveformController && !it.isStopping
                            } as? UsbWaveformController
                        } ?: return@post
                        if (capability.availability == HapticAvailability.READY) waveformPacing.remove(device.deviceName)
                        waveformRoutes.update(activeRoute.id, capability)?.let { listener?.onWaveformRouteChanged(it) }
                        // A finished sink cannot recover in place. Release its companion so the
                        // removal path re-runs discovery; creation pacing bounds repeat attempts.
                        if (capability.availability == HapticAvailability.FAILED) failedCompanion = companion
                    }
                    // Stop outside sessionLock: teardown callbacks re-enter the service.
                    failedCompanion?.stop()
                }
            }
            if (sink == null) { publishWaveform(activeRoute, HapticAvailability.UNSUPPORTED_PATH); continue }
            val companion = UsbWaveformController(activeRoute, sink, this) { reopenWaveformRoute(activeRoute.id) }
            synchronized(controllersLock) {
                controllers.add(companion)
                controllerDevices[companion] = device.deviceName
            }
            publishWaveform(activeRoute, HapticAvailability.NEEDS_ASSOCIATION)
            armWaveformPacing(device.deviceName)
            companion.start()
            companionOwnsDevice = true
        }
        return companionOwnsDevice
    }

    /**
     * 清理“USB 实例已经不在场、路由却还挂在目录/控制器表里”的陈旧波形路由。
     *
     * 系统的 attach/detach 广播偶尔会与真实插入顺序错位，旧实例的路由既不会被
     * detach 分支清掉、也等不到后续的 gone 回调；点开“波形触觉”卡片就会看到
     * 同一台手柄重复多行（实测 DS5 重枚举三次后残留 3 行）。这里以
     * [UsbManager.getDeviceList] 为准，把已消失实例的路由统一移除。
     */
    private fun purgeStaleWaveformRoutes(mgr: UsbManager) {
        val present = mgr.deviceList.keys
        val staleInstances = waveformRoutes.snapshots()
            .filter { it.device.transport == HapticTransport.USB && it.device.instance !in present }
            .map { it.device.instance }
            .distinct()
        if (staleInstances.isEmpty()) return
        val removed = ArrayList<HapticRouteSnapshot>()
        for (instance in staleInstances) {
            removed += waveformRoutes.remove(instance)
            waveformPacing.remove(instance)
            waveformRetryRunnables.remove(instance)?.let(mainHandler::removeCallbacks)
        }
        if (removed.isEmpty()) return
        removed.forEach { waveformPermissionRequests.remove(it.id) }
        val owners = synchronized(controllersLock) {
            controllers.filterIsInstance<UsbWaveformController>()
                .filter { controllerDevices[it] in staleInstances }
        }
        if (owners.isNotEmpty()) mainHandler.post { owners.forEach { it.stop() } }
        LimeLog.info("USB waveform: 清理 ${removed.size} 条陈旧路由（实例已不在场: ${staleInstances.joinToString()}）")
        mainHandler.post { removed.forEach { listener?.onWaveformRouteGone(it.id) } }
    }

    /**
     * 0x0E 链路接管雷蛇设备后，移除 V+ 上游的 55AA Kishi 波形路由。
     * 真机 Ultra 的 HD 触感在 interface 4，上游 55AA 假设的 interface 3 建 sink
     * 必然失败；这条残留路由会让卡片显示“波形输出失败”，也会让两个 sink 争接口。
     */
    private fun dropUpstreamKishiWaveformRoute(device: UsbDevice) {
        val removed = waveformRoutes.remove(device.deviceName)
        if (removed.isEmpty()) return
        removed.forEach { waveformPermissionRequests.remove(it.id) }
        waveformPacing.remove(device.deviceName)
        waveformRetryRunnables.remove(device.deviceName)?.let(mainHandler::removeCallbacks)
        val owners = synchronized(controllersLock) {
            controllers.filterIsInstance<UsbWaveformController>()
                .filter { controllerDevices[it] == device.deviceName }
        }
        if (owners.isNotEmpty()) mainHandler.post { owners.forEach { it.stop() } }
        LimeLog.info("USB waveform: 0x0E 已接管 ${device.deviceName}，移除上游路由 ${removed.map { it.id }}")
        mainHandler.post { removed.forEach { listener?.onWaveformRouteGone(it.id) } }
    }

    private fun renewWaveformRoute(route: HapticRouteSnapshot): HapticRouteSnapshot? =
        waveformRoutes.renew(route.id)?.also {
            waveformPermissionRequests.remove(route.id)
            listener?.onWaveformRouteGone(route.id)
            listener?.onWaveformRouteChanged(it)
        }

    private fun reopenWaveformRoute(routeId: Int) {
        mainHandler.post {
            sessionLock.withLock {
                if (!started) return@withLock
                val route = waveformRoutes.snapshots().firstOrNull { it.id == routeId } ?: return@withLock
                val owner = synchronized(controllersLock) { controllers.firstOrNull { it.getControllerId() == routeId } }
                    ?: return@withLock
                waveformRoutes.remove(route.device.instance).forEach {
                    waveformPermissionRequests.remove(it.id)
                    listener?.onWaveformRouteGone(it.id)
                }
                owner.stopWithResult { result ->
                    if (result.isSuccess) mainHandler.post {
                        usbManager?.deviceList?.get(route.device.instance)?.let(::handleUsbDeviceStateSafely)
                    }
                }
            }
        }
    }

    /**
     * Backoff between waveform-channel rebuilds of one device, counted per creation since the
     * last READY report or physical re-enumeration: the first build is immediate, and each
     * consecutive build without a working channel waits longer (5s, 10s, 20s, 40s, then 60s).
     * A single transient failure still retries on the next discovery; a persistently broken
     * device converges to one attempt per minute and, once [MAX_WAVEFORM_BUILDS_PER_DEVICE]
     * builds have failed, the route parks at FAILED until re-enumeration or a USB session
     * restart clears the budget.
     */
    private fun armWaveformPacing(instance: String) {
        val delays = longArrayOf(0L, 5_000L, 10_000L, 20_000L, 40_000L, 60_000L)
        val attempts = waveformPacing[instance]?.attempts ?: 0
        val delay = delays[attempts.coerceAtMost(delays.lastIndex)]
        waveformPacing[instance] = WaveformPacing(attempts + 1, SystemClock.elapsedRealtime() + delay)
    }

    private fun scheduleWaveformRetry(instance: String, delayMs: Long) {
        waveformRetryRunnables.remove(instance)?.let(mainHandler::removeCallbacks)
        val runnable = Runnable { retryWaveformDiscovery(instance) }
        waveformRetryRunnables[instance] = runnable
        mainHandler.postDelayed(runnable, delayMs.coerceIn(1L, 60_000L))
    }

    private fun retryWaveformDiscovery(instance: String) {
        waveformRetryRunnables.remove(instance)
        sessionLock.withLock {
            if (!started) return
            usbManager?.let { manager ->
                manager.deviceList[instance]?.let { discoverWaveformRoutes(manager, it) }
            }
        }
    }

    private fun notifyPermissionPromptStarting() {
        runCatching { stateListener?.onUsbPermissionPromptStarting() }.onFailure {
            LimeLog.warning("Unable to notify USB permission start: ${it.message}")
        }
    }

    private fun notifyPermissionPromptCompleted() {
        runCatching { stateListener?.onUsbPermissionPromptCompleted() }.onFailure {
            LimeLog.warning("Unable to notify USB permission completion: ${it.message}")
        }
    }

    private fun notifyDriverStartCompleted() {
        runCatching { stateListener?.onUsbDriverStartCompleted() }.onFailure {
            LimeLog.warning("Unable to notify USB driver start completion: ${it.message}")
        }
    }

    private fun start(claimAllAvailableOverride: Boolean?) {
        if (usbManager == null) {
            notifyDriverStartCompleted()
            return
        }

        val request = StartRequest(claimAllAvailableOverride)
        if (sessionHandoff.queueStart(request)) {
            return
        }

        if (started) {
            if (this.claimAllAvailableOverride == claimAllAvailableOverride) {
                notifyDriverStartCompleted()
                return
            }
            sessionHandoff.setPendingStart(request)
            stop()
            return
        }

        startNow(request)
    }

    @SuppressLint("UnspecifiedRegisterReceiverFlag")
    private fun startNow(request: StartRequest) {
        this.claimAllAvailableOverride = request.claimAllAvailableOverride
        prefConfig = PreferenceConfiguration.readPreferences(this)
        // 鸿蒙移植：同步 0x0E PCM 震动 / DS5 灯光开关到接入枢纽（每次串流启动刷新）
        prefConfig?.let { cfg ->
            val hub = RazerKishiFeatureHub.getInstance()
            // USB 触感链始终开启：雷蛇手柄没有 Android 振动通道，关了链路就彻底不震。
            // 开关只决定是否消费 PCM 高清触觉（关闭时保留主机 rumble 基础震动）。
            hub.hapticsEnabled = cfg.razer0eHaptics
            hub.applyPcmMode(cfg.razer0eHaptics)
            hub.setChromaEnabled(cfg.ds5LedSync)
        }
        started = true

        val filter = IntentFilter()
        filter.addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
        filter.addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        filter.addAction(ACTION_USB_PERMISSION)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(receiver, filter, RECEIVER_NOT_EXPORTED)
            } else {
                registerReceiver(receiver, filter)
            }
            receiverRegistered = true
        } catch (e: RuntimeException) {
            LimeLog.warning("Unable to register USB controller receiver: ${e.message}")
            started = false
            this.claimAllAvailableOverride = null
            notifyDriverStartCompleted()
            return
        }

        // v11：频响标定广播接收器（调试用途，允许 adb shell 广播触发）
        registerSweepReceiver()

        val mgr = usbManager!!
        for (dev in mgr.deviceList.values) {
            // Inspect every device here. handleUsbDeviceState() performs the HCI probe before
            // applying the ordinary gamepad claim policy, so an adapter that was already attached
            // when streaming started must not be filtered out by shouldClaimDevice().
            handleUsbDeviceStateSafely(dev)
        }
        notifyDriverStartCompleted()
    }

    @SuppressLint("UnspecifiedRegisterReceiverFlag")
    private fun registerSweepReceiver() {
        if (sweepReceiverRegistered) return
        val filter = IntentFilter(ACTION_HAPTIC_SWEEP)
        filter.addAction(ACTION_HAPTIC_SWEEP_STOP)
        filter.addAction(ACTION_HAPTIC_EQ_ON)
        filter.addAction(ACTION_HAPTIC_EQ_OFF)
        filter.addAction(ACTION_HAPTIC_EQ_TOGGLE)
        filter.addAction(ACTION_HAPTIC_DEVICE_EQ_ON)
        filter.addAction(ACTION_HAPTIC_DEVICE_EQ_OFF)
        filter.addAction(ACTION_HAPTIC_DEVICE_EQ_TOGGLE)
        filter.addAction(ACTION_HAPTIC_DS5TARGET_ON)
        filter.addAction(ACTION_HAPTIC_DS5TARGET_OFF)
        filter.addAction(ACTION_HAPTIC_DS5TARGET_TOGGLE)
        filter.addAction(ACTION_HAPTIC_IMPACT_ON)
        filter.addAction(ACTION_HAPTIC_IMPACT_OFF)
        filter.addAction(ACTION_HAPTIC_IMPACT_TOGGLE)
        filter.addAction(ACTION_HAPTIC_IMPACTWIDE_ON)
        filter.addAction(ACTION_HAPTIC_IMPACTWIDE_OFF)
        filter.addAction(ACTION_HAPTIC_IMPACTWIDE_TOGGLE)
        filter.addAction(ACTION_HAPTIC_HARMONIC_ON)
        filter.addAction(ACTION_HAPTIC_HARMONIC_OFF)
        filter.addAction(ACTION_HAPTIC_HARMONIC_TOGGLE)
        filter.addAction(ACTION_HAPTIC_OFFICIALMATH_ON)
        filter.addAction(ACTION_HAPTIC_OFFICIALMATH_OFF)
        filter.addAction(ACTION_HAPTIC_OFFICIALMATH_TOGGLE)
        filter.addAction(ACTION_HAPTIC_OFFICIALCOMP_ON)
        filter.addAction(ACTION_HAPTIC_OFFICIALCOMP_OFF)
        filter.addAction(ACTION_HAPTIC_OFFICIALCOMP_TOGGLE)
        filter.addAction(ACTION_HAPTIC_FRAMETIME_10)
        filter.addAction(ACTION_HAPTIC_FRAMETIME_40)
        filter.addAction(ACTION_HAPTIC_COMPTABLE_1)
        filter.addAction(ACTION_HAPTIC_COMPTABLE_2)
        filter.addAction(ACTION_HAPTIC_COMPTABLE_3)
        filter.addAction(ACTION_HAPTIC_COMPTABLE_4)
        filter.addAction(ACTION_HAPTIC_COMPTABLE_5)
        filter.addAction(ACTION_HAPTIC_COMPTABLE_6)
        filter.addAction(ACTION_HAPTIC_COMPTABLE_7)
        filter.addAction(ACTION_CHROMA_NORM_MAX)
        filter.addAction(ACTION_CHROMA_NORM_RAW)
        filter.addAction(ACTION_CHROMA_NORM_PEAK)
        filter.addAction(ACTION_CHROMA_SMOOTH_ON)
        filter.addAction(ACTION_CHROMA_SMOOTH_OFF)
        filter.addAction(ACTION_CHROMA_DIAG)
        filter.addAction(ACTION_HAPTIC_AMP_DB_ON)
        filter.addAction(ACTION_HAPTIC_AMP_DB_OFF)
        filter.addAction(ACTION_HAPTIC_AMP_DB_TOGGLE)
        filter.addAction(ACTION_HAPTIC_TRANSIENT_ON)
        filter.addAction(ACTION_HAPTIC_TRANSIENT_OFF)
        filter.addAction(ACTION_HAPTIC_TRANSIENT_TOGGLE)
        filter.addAction(ACTION_HAPTIC_SUBWIN_FREQ_ON)
        filter.addAction(ACTION_HAPTIC_SUBWIN_FREQ_OFF)
        filter.addAction(ACTION_HAPTIC_SUBWIN_FREQ_TOGGLE)
        filter.addAction(ACTION_HAPTIC_DRX_ON)
        filter.addAction(ACTION_HAPTIC_DRX_OFF)
        filter.addAction(ACTION_HAPTIC_DRX_TOGGLE)
        filter.addAction(ACTION_HAPTIC_CONTINUITY_ON)
        filter.addAction(ACTION_HAPTIC_CONTINUITY_OFF)
        filter.addAction(ACTION_HAPTIC_CONTINUITY_TOGGLE)
        filter.addAction(ACTION_HAPTIC_INV_ON)
        filter.addAction(ACTION_HAPTIC_INV_OFF)
        filter.addAction(ACTION_HAPTIC_INV_TOGGLE)
        filter.addAction(ACTION_HAPTIC_IMU_DUMP_START)
        filter.addAction(ACTION_HAPTIC_IMU_DUMP_STOP)
        filter.addAction(ACTION_TABLET_ACCEL_START)
        filter.addAction(ACTION_TABLET_ACCEL_STOP)
        filter.addAction(ACTION_DS5_TEST_START)
        filter.addAction(ACTION_DS5_TEST_STOP)
        filter.addAction(ACTION_PCM_REPLAY_START)
        filter.addAction(ACTION_PCM_REPLAY_STOP)
        filter.addAction(ACTION_HAPTIC_UPSTREAM_ON)
        filter.addAction(ACTION_HAPTIC_UPSTREAM_OFF)
        filter.addAction(ACTION_HAPTIC_RAW_TONE)
        filter.addAction(ACTION_HAPTIC_PCM_DUMP_START)
        filter.addAction(ACTION_HAPTIC_PCM_DUMP_STOP)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                // adb shell 广播来自其他 UID，必须显式导出才收得到。
                registerReceiver(sweepReceiver, filter, RECEIVER_EXPORTED)
            } else {
                registerReceiver(sweepReceiver, filter)
            }
            sweepReceiverRegistered = true
        } catch (e: RuntimeException) {
            LimeLog.warning("Unable to register haptic sweep receiver: ${e.message}")
        }
    }

    /** 频响标定：解析 adb 广播参数并启动扫频。 */
    /** v33：平板加速度计 CSV 落盘（测 DS5 传函用）。 */
    private fun startTabletAccelDump() {
        val dir = getExternalFilesDir(null) ?: filesDir
        val stamp = java.text.SimpleDateFormat("yyyyMMdd_HHmmss", java.util.Locale.US)
            .format(java.util.Date())
        val file = java.io.File(dir, "tablet_accel_$stamp.csv")
        if (TabletAccelDump.start(this, file, 120)) {
            LimeLog.info("HapticAccel: 开始录制平板加速度 ${file.absolutePath}（最长 120s）")
        } else {
            LimeLog.warning("HapticAccel: 平板加速度录制启动失败")
        }
    }

    private fun stopTabletAccelDump() {
        val result = TabletAccelDump.stop()
        if (result != null) {
            LimeLog.info("HapticAccel: 平板加速度录制结束 $result")
        } else {
            LimeLog.warning("HapticAccel: 没有正在进行的平板加速度录制")
        }
    }

    /** v33：给活动 DS5 注入合成激励（mode=sweep|tone，extras：start_hz/end_hz/hz/ms/amp）。 */
    private fun startDs5HapticTest(intent: Intent) {
        val mode = intent.getStringExtra("mode") ?: "sweep"
        val startHz = intent.getDoubleExtra("start_hz", 30.0)
        val endHz = intent.getDoubleExtra("end_hz", 400.0)
        val hz = intent.getDoubleExtra("hz", 60.0)
        val durationMs = intent.getIntExtra("ms", 15000)
        val amp = intent.getDoubleExtra("amp", 0.35)
        val ok = Ds5HapticTest.start(mode, startHz, endHz, hz, durationMs, amp)
        if (ok) {
            LimeLog.info("HapticDs5Test: 合成激励已启动 mode=$mode ${startHz}->${endHz}Hz hz=$hz ms=$durationMs amp=$amp")
        }
    }

    private fun stopDs5HapticTest() {
        Ds5HapticTest.stop()
        LimeLog.info("HapticDs5Test: 合成激励停止")
    }

    private fun startPcmReplay(intent: Intent) {
        val mode = intent.getStringExtra("mode") ?: "kishi"
        val path = intent.getStringExtra("path") ?: ""
        val gain = intent.getDoubleExtra("gain", 1.0)
        val loops = intent.getIntExtra("loops", 1)
        val ok = PcmReplayTest.start(mode, path, gain, loops)
        if (ok) {
            LimeLog.info("PcmReplay: 真实 PCM 回放已启动 mode=$mode path=$path gain=$gain loops=$loops")
        }
    }

    private fun stopPcmReplay() {
        PcmReplayTest.stop()
        LimeLog.info("PcmReplay: 真实 PCM 回放停止")
    }

    private fun handleHapticSweepCommand(intent: Intent) {
        val sink = RazerKishiFeatureHub.getInstance().debugSink()
        if (sink == null) {
            LimeLog.warning("HapticSweep: 0x0E 链路未接管（未串流或 Kishi 未连接），忽略本次扫频")
            return
        }
        stopHapticSweep()
        val params = KishiHapticsSweep.Params(
            mode = intent.getStringExtra("mode") ?: "freq",
            amp = intent.getIntExtra("amp", 40),
            onMs = intent.getIntExtra("onMs", 300),
            gapMs = intent.getIntExtra("gapMs", 150),
            startIndex = intent.getIntExtra("start", 0),
            endIndex = intent.getIntExtra("end", 127),
            step = intent.getIntExtra("step", 1),
            fixedIndex = intent.getIntExtra("index", 10),
            ampStart = intent.getIntExtra("ampStart", 4),
            ampEnd = intent.getIntExtra("ampEnd", 60),
            ampStep = intent.getIntExtra("ampStep", 4)
        )
        val sweep = KishiHapticsSweep(this, sink)
        hapticSweep = sweep
        sweep.start(params)
    }

    /**
     * 频响校正开关（adb 广播，仅调试用途）：[enabled] 为 null 时取反。
     * 用于真机 A/B 对比“标定 EQ”与“平坦处理”的手感差异。
     */
    private fun setHapticEq(enabled: Boolean?) {
        val sink = RazerKishiFeatureHub.getInstance().debugSink()
        if (sink == null) {
            LimeLog.warning("HapticEq: 0x0E 链路未接管（未串流或 Kishi 未连接），忽略本次切换")
            return
        }
        sink.setEqEnabled(enabled ?: !sink.isEqEnabled())
    }

    /**
     * v25 设备频响补偿开关（adb 广播，仅调试用途）：[enabled] 为 null 时取反。
     * 用于真机 A/B 对比“按实测器件曲线修平”与“官方线性幅度直通”的手感差异。
     */
    private fun setHapticDeviceEq(enabled: Boolean?) {
        val sink = RazerKishiFeatureHub.getInstance().debugSink()
        if (sink == null) {
            LimeLog.warning("HapticDeviceEq: 0x0E 链路未接管（未串流或 Kishi 未连接），忽略本次切换")
            return
        }
        sink.setDeviceEqEnabled(enabled ?: !sink.isDeviceEqEnabled())
    }

    /**
     * v34 实验开关（adb 广播，仅调试用途）：[enabled] 为 null 时取反。
     * DS5 目标模式：按实测 DS5/Kishi 频响差异曲线补偿 Kishi 的低频过量。
     */
    private fun setHapticDs5Target(enabled: Boolean?) {
        val sink = RazerKishiFeatureHub.getInstance().debugSink()
        if (sink == null) {
            LimeLog.warning("HapticDs5Target: 0x0E 链路未接管（未串流或 Kishi 未连接），忽略本次切换")
            return
        }
        sink.setDs5Target(enabled ?: !sink.isDs5Target())
    }

    /**
     * v36 实验开关（adb 广播，仅调试用途）：[enabled] 为 null 时取反。
     * 落地（impact）补偿：检测到孤立大冲击时临时放松 46.9 Hz 的衰减。
     */
    private fun setHapticImpact(enabled: Boolean?) {
        val sink = RazerKishiFeatureHub.getInstance().debugSink()
        if (sink == null) {
            LimeLog.warning("HapticImpact: 0x0E 链路未接管（未串流或 Kishi 未连接），忽略本次切换")
            return
        }
        sink.setImpactBoost(enabled ?: !sink.isImpactBoost())
    }

    /** v46：冲击宽带化开关（null=取反）。 */
    private fun setHapticImpactWideband(enabled: Boolean?) {
        val sink = RazerKishiFeatureHub.getInstance().debugSink()
        if (sink == null) {
            LimeLog.warning("HapticImpactWide: 0x0E 链路未接管（未串流或 Kishi 未连接），忽略本次设置")
            return
        }
        val target = enabled ?: !sink.isImpactWideband()
        sink.setImpactWideband(target)
    }

    /** v59：持续低频谐波增强开关（null=取反）。 */
    private fun setHapticHarmonic(enabled: Boolean?) {
        val sink = RazerKishiFeatureHub.getInstance().debugSink()
        if (sink == null) {
            LimeLog.warning("HapticHarmonic: 0x0E 链路未接管（未串流或 Kishi 未连接），忽略本次设置")
            return
        }
        val target = enabled ?: !sink.isHarmonicEnabled()
        sink.setHarmonicEnabled(target)
    }

    /** v64：官方数学路径开关（null=取反）。 */
    private fun setHapticOfficialMath(enabled: Boolean?) {
        val sink = RazerKishiFeatureHub.getInstance().debugSink()
        if (sink == null) {
            LimeLog.warning("HapticOfficialMath: 0x0E 链路未接管（未串流或 Kishi 未连接），忽略本次设置")
            return
        }
        val target = enabled ?: !sink.isOfficialMathEnabled()
        sink.setOfficialMathEnabled(target)
    }

    /** v64.3：官方数学路径的 DS5 补偿开关（null=取反）。 */
    private fun setHapticOfficialComp(enabled: Boolean?) {
        val sink = RazerKishiFeatureHub.getInstance().debugSink()
        if (sink == null) {
            LimeLog.warning("HapticOfficialComp: 0x0E 链路未接管（未串流或 Kishi 未连接），忽略本次切换")
            return
        }
        val target = enabled ?: !sink.isOfficialDeviceCompEnabled()
        sink.setOfficialDeviceCompEnabled(target)
    }

    /** v65/v66：DS5 补偿表版本切换（1=旧表，2=重新标定表，3/4/5=v66 高频修剪表）。 */
    private fun setHapticCompTable(version: Int) {
        val sink = RazerKishiFeatureHub.getInstance().debugSink()
        if (sink == null) {
            LimeLog.warning("HapticCompTable: 0x0E 链路未接管（未串流或 Kishi 未连接），忽略本次切换")
            return
        }
        sink.setCompTableVersion(version)
    }

    /** v64.4：官方路径帧长时间字段 A/B（10 = ms，40 = 0.25 ms）。 */
    private fun setHapticFrameTime(units: Int) {
        val sink = RazerKishiFeatureHub.getInstance().debugSink()
        if (sink == null) {
            LimeLog.warning("HapticFrameTime: 0x0E 链路未接管（未串流或 Kishi 未连接），忽略本次切换")
            return
        }
        sink.setOfficialFrameTimeUnits(units)
    }

    /** adb 调试：切换雷蛇灯效亮度输出模式（0=max 1=raw 2=peak）。 */
    private fun setChromaBrightness(mode: Int) {
        val hub = RazerKishiFeatureHub.getInstance()
        hub.setChromaBrightnessMode(mode)
        LimeLog.info("HapticChroma: 亮度输出模式 -> $mode")
    }

    /** adb 调试：颜色时间平滑开关。 */
    private fun setChromaSmoothing(on: Boolean) {
        val hub = RazerKishiFeatureHub.getInstance()
        hub.setChromaSmoothing(on)
        LimeLog.info("HapticChroma: 颜色平滑 ${if (on) "开启" else "关闭"}")
    }

    /** adb 调试：打印当前灯效状态。 */
    private fun logChromaStatus() {
        val st = RazerKishiFeatureHub.getInstance().getChromaStatus()
        LimeLog.info("HapticChroma: 状态 $st")
    }

    /**
     * v26 实验开关（adb 广播，仅调试用途）：[enabled] 为 null 时取反。
     * 用于 A/B 对比「官方线性 RMS 幅度律」与「v2 的 dB 域均匀幅度律」。
     */
    private fun setHapticAmpDbLaw(enabled: Boolean?) {
        val sink = RazerKishiFeatureHub.getInstance().debugSink()
        if (sink == null) {
            LimeLog.warning("HapticAmpLaw: 0x0E 链路未接管（未串流或 Kishi 未连接），忽略本次切换")
            return
        }
        sink.setAmpDbLaw(enabled ?: !sink.isAmpDbLaw())
    }

    /**
     * v26 实验开关（adb 广播，仅调试用途）：[enabled] 为 null 时取反。
     * 打开 0x0E 报告里的瞬态槽（Transients=2），用于验证其位布局与手感。
     */
    private fun setHapticTransients(enabled: Boolean?) {
        val sink = RazerKishiFeatureHub.getInstance().debugSink()
        if (sink == null) {
            LimeLog.warning("HapticTransient: 0x0E 链路未接管（未串流或 Kishi 未连接），忽略本次切换")
            return
        }
        sink.setTransientsEnabled(enabled ?: !sink.isTransientsEnabled())
    }

    /**
     * v27 实验开关（adb 广播，仅调试用途）：[enabled] 为 null 时取反。
     * 让 0x0E 的每个 keyframe 用独立候选频率，做帧内频率滑动纹理的 A/B。
     */
    private fun setHapticSubwindowFrequency(enabled: Boolean?) {
        val sink = RazerKishiFeatureHub.getInstance().debugSink()
        if (sink == null) {
            LimeLog.warning("HapticSubwinFreq: 0x0E 链路未接管（未串流或 Kishi 未连接），忽略本次切换")
            return
        }
        sink.setSubwindowFrequency(enabled ?: !sink.isSubwindowFrequency())
    }

    private fun setHapticDrx(enabled: Boolean?) {
        val sink = RazerKishiFeatureHub.getInstance().debugSink()
        if (sink == null) {
            LimeLog.warning("HapticDrx: 0x0E 链路未接管（未串流或 Kishi 未连接），忽略本次切换")
            return
        }
        val target = enabled ?: !sink.isDrxEnabled()
        sink.setDrxEnabled(target)
    }

    private fun setHapticContinuity(enabled: Boolean?) {
        val sink = RazerKishiFeatureHub.getInstance().debugSink()
        if (sink == null) {
            LimeLog.warning("HapticContinuity: 0x0E 链路未接管（未串流或 Kishi 未连接），忽略本次切换")
            return
        }
        val target = enabled ?: !sink.isContinuityEnabled()
        sink.setContinuityEnabled(target)
    }

    private fun setHapticInverse(enabled: Boolean?) {
        val sink = RazerKishiFeatureHub.getInstance().debugSink()
        if (sink == null) {
            LimeLog.warning("HapticInverse: 0x0E 链路未接管（未串流或 Kishi 未连接），忽略本次切换")
            return
        }
        val target = enabled ?: !sink.isInverseEncoding()
        sink.setInverseEncoding(target)
    }

    /**
     * v22 探针：在 0x0E 的 HD 触感端点（iface 4 / EP 0x05，64B）发 8 秒 55AA 原始 PCM
     * 测试音（150Hz / 4kHz），验证该端点是否能直接吃 OEM 客户端 式裸 PCM 帧。
     */
    private fun triggerRawTone() {
        val sink = RazerKishiFeatureHub.getInstance().debugSink()
        if (sink == null) {
            LimeLog.warning("HapticRawTone: 0x0E 链路未接管（未串流或 Kishi 未连接），忽略本次测试音")
            return
        }
        sink.startRawToneTest(8000)
        LimeLog.info("HapticRawTone: 55AA 原始 PCM 测试音已触发（8s）")
    }

    /**
     * v24 调参：把主机送来的 DS5 触感 PCM 落盘成 WAV（48 kHz / 16 bit / stereo，最长 30 s），
     * 供离线做感知编码原型与设备模型拟合。文件在应用外部私有目录，可用 adb pull 取回：
     *   /sdcard/Android/data/com.limelight.vplus_debug/files/ds5_haptics_*.wav
     */
    /** v31：DS5 自带 IMU（加速度 + 陀螺）落盘，用于建立 DS5 触感传函参考。 */
    private fun startHapticImuDump() {
        val dir = getExternalFilesDir(null) ?: filesDir
        val stamp = java.text.SimpleDateFormat("yyyyMMdd_HHmmss", java.util.Locale.US)
            .format(java.util.Date())
        val file = java.io.File(dir, "ds5_imu_$stamp.csv")
        if (!Ds5ImuDump.start(file, 60)) {
            LimeLog.warning("HapticImuDump: 启动失败（DS5 未连接或已有录制进行中）")
            return
        }
        LimeLog.info("HapticImuDump: 开始录制 DS5 IMU（最长 60s；广播 HAPTIC_IMU_DUMP_STOP 可提前结束）")
    }

    private fun stopHapticImuDump() {
        val summary = Ds5ImuDump.stop()
        if (summary == null) {
            LimeLog.warning("HapticImuDump: 当前没有进行中的录制")
        } else {
            LimeLog.info("HapticImuDump: 录制完成 $summary")
        }
    }

    private fun startHapticPcmDump() {
        val hub = RazerKishiFeatureHub.getInstance()
        val sink = hub.debugSink()
        val dir = getExternalFilesDir(null) ?: filesDir
        val stamp = java.text.SimpleDateFormat("yyyyMMdd_HHmmss", java.util.Locale.US)
            .format(java.util.Date())
        var started = false
        // v32：命令侧 PCM 落盘。挂在 ControllerHandler.handleDs5HapticsPcm 入口，
        // 插 DS5 时也能录到主机送给 DS5 触感通道的原始 PCM（DS5 传函标定用）。
        val cmdFile = java.io.File(dir, "ds5_cmd_$stamp.wav")
        if (Ds5CommandPcmDump.start(cmdFile, 60)) {
            started = true
            LimeLog.info("HapticPcmDump: 开始录制命令侧 PCM ${cmdFile.absolutePath}" +
                "（最长 60s；广播 HAPTIC_PCM_DUMP_STOP 可提前结束）")
        }
        // 插着 Kishi 时，同时录 0x0E 编码器的输入（旧行为保持）
        if (sink != null) {
            val kishiFile = java.io.File(dir, "ds5_haptics_$stamp.wav")
            if (sink.startPcmDump(kishiFile, 30)) {
                started = true
                LimeLog.info("HapticPcmDump: 开始录制 Kishi 0x0E 输入 ${kishiFile.absolutePath}（最长 30s）")
            } else {
                LimeLog.warning("HapticPcmDump: Kishi 0x0E 录制启动失败（可能已有录制在进行）")
            }
        }
        if (!started) {
            LimeLog.warning("HapticPcmDump: 录制启动失败（已有录制在进行）")
        }
    }

    private fun stopHapticPcmDump() {
        val hub = RazerKishiFeatureHub.getInstance()
        val cmd = Ds5CommandPcmDump.stop()
        val kishi = hub.debugSink()?.stopPcmDump()
        if (cmd != null) {
            LimeLog.info("HapticPcmDump: 命令侧录制完成 $cmd")
        }
        if (kishi != null) {
            LimeLog.info("HapticPcmDump: Kishi 0x0E 录制完成 $kishi")
        }
        if (cmd == null && kishi == null) {
            LimeLog.warning("HapticPcmDump: 当前没有进行中的录制")
        }
    }

    /**
     * v16 原始 PCM 直通试运行（OEM 客户端 路线）开关：
     *  开 → 允许上游 interface 3 的 55AA 波形路由建立并接收主机 PCM，同时抑制 0x0E 写帧；
     *  关 → 移除上游路由、恢复 0x0E 输出。
     * 无论开关都重新跑一遍设备发现，让路由状态立即生效。
     */
    private fun setUpstreamWaveformTrial(enabled: Boolean) {
        val hub = RazerKishiFeatureHub.getInstance()
        hub.setUpstreamWaveformTrial(enabled)
        LimeLog.info("HapticUpstream: 55AA 原始 PCM 试运行 ${if (enabled) "开启" else "关闭"}" +
            "（0x0E 输出${if (enabled) "已抑制" else "已恢复"}）")
        val mgr = getSystemService(Context.USB_SERVICE) as? UsbManager ?: return
        if (!enabled) {
            mgr.deviceList.values
                .filter { RazerKishiFeatureHub.isRazerKishi(it) }
                .forEach { dropUpstreamKishiWaveformRoute(it) }
        }
        // 重新走一遍发现：开启时建 55AA 路由，关闭时按默认规则让 0x0E 优先。
        mgr.deviceList.values.forEach { handleUsbDeviceStateSafely(it) }
    }

    /** 停止正在进行的频响标定。 */
    private fun stopHapticSweep() {
        val sweep = hapticSweep
        hapticSweep = null
        if (sweep != null) {
            sweep.stop()
            LimeLog.info("HapticSweep: 已请求停止扫频")
        }
    }

    private fun stop(onStopped: () -> Unit = {}) {
        if (sessionHandoff.isStopping) {
            stopCallbacks += onStopped
            return
        }

        if (!started) {
            mainHandler.post { onStopped() }
            return
        }

        stopCallbacks += onStopped
        stopResult = UsbDriverStopResult()

        started = false
        waveformRoutes.clear().forEach { listener?.onWaveformRouteGone(it.id) }
        waveformPermissionRequests.clear()
        waveformPacing.clear()
        waveformRetryRunnables.values.forEach(mainHandler::removeCallbacks)
        waveformRetryRunnables.clear()

        if (receiverRegistered) {
            runCatching { unregisterReceiver(receiver) }.onFailure {
                LimeLog.warning("Unable to unregister USB controller receiver: ${it.message}")
            }
            receiverRegistered = false
        }

        // v11：停止标定并注销扫频广播接收器
        stopHapticSweep()
        if (sweepReceiverRegistered) {
            runCatching { unregisterReceiver(sweepReceiver) }.onFailure {
                LimeLog.warning("Unable to unregister haptic sweep receiver: ${it.message}")
            }
            sweepReceiverRegistered = false
        }

        stopWirelessBridge(adapterPresent = true)

        val controllersToStop = synchronized(controllersLock) {
            controllers.toList().also { controllers.clear() }
        }
        claimAllAvailableOverride = null

        if (controllersToStop.isEmpty()) {
            finishStopLocked(sessionHandoff.takePendingStart())
            return
        }

        val generation = sessionHandoff.beginStop(
            controllersToStop.map(AbstractController::getControllerId)
        )
        for (controller in controllersToStop) {
            val controllerId = controller.getControllerId()
            runCatching {
                controller.stopWithResult { result ->
                    onControllerStopCompleted(generation, controllerId, result.exceptionOrNull())
                }
            }.onFailure {
                LimeLog.warning("Unable to stop USB controller: ${it.message}")
                onControllerStopCompleted(generation, controllerId, it)
            }
        }
    }

    private fun onControllerStopCompleted(generation: Long, controllerId: Int, error: Throwable? = null) {
        sessionLock.withLock {
            if (error != null) stopResult.failed(error)
            val completion = sessionHandoff.completeController(generation, controllerId)
            if (completion.finished) finishStopLocked(completion.pendingStart)
        }
    }

    private fun finishStopLocked(restart: StartRequest?) {
        stopResult.finish()
        if (restart != null) startNow(restart)

        val callbacks = stopCallbacks.toList()
        stopCallbacks.clear()
        callbacks.forEach { callback ->
            mainHandler.post {
                runCatching(callback).onFailure {
                    LimeLog.warning("USB driver stop callback failed: ${it.message}")
                }
            }
        }
    }

    override fun onCreate() {
        sessionLock.withLock { forwardingServices.add(this) }
        this.usbManager = getSystemService(Context.USB_SERVICE) as UsbManager
        this.prefConfig = PreferenceConfiguration.readPreferences(this)
    }

    override fun onDestroy() {
        sessionLock.withLock {
            sessionOwner.reset()
            sessionHandoff.cancelPendingStart()
            listener = null
            stateListener = null
            // Remain discoverable until old connections are closed, even if a new
            // service instance has already been created for the next Activity.
            stop { forwardingLock.withLock { forwardingServices.remove(this) } }
        }
    }

    override fun onBind(intent: Intent): IBinder {
        return binder
    }

    interface UsbDriverStateListener {
        fun onUsbPermissionPromptStarting()
        fun onUsbPermissionPromptCompleted()
        fun onDualSenseWirelessBridgeStateChanged(state: String) = Unit
        fun onUsbDriverStartCompleted() = Unit
    }

    companion object {
        // Shared with session startup so a late permission callback or a replacement
        // service cannot reclaim a device while its exporter owns it.
        private val forwardingReservations = UsbForwardingReservations()
        private val forwardingLock = forwardingReservations.lock
        private val forwardingServices = mutableSetOf<UsbDriverService>()

        fun forwardingDeviceDetached(device: UsbDevice) {
            forwardingReservations.deviceDetached(device.deviceName)
        }

        class ForwardingReservation internal constructor(
            private val lease: UsbForwardingReservations.Lease
        ) {
            val ready get() = lease.ready

            fun restoreWhenReady(onFailure: (Throwable) -> Unit) {
                lease.restoreWhenReady(::restoreDrivers, onFailure)
            }

            fun restore() = lease.restore(::restoreDrivers)

            private fun restoreDrivers(path: String) {
                forwardingServices.forEach { service ->
                    service.mainHandler.post {
                        service.usbManager?.deviceList?.get(path)?.let {
                            service.handleUsbDeviceStateSafely(it)
                        }
                    }
                }
            }
        }

        /** Snapshot paths before retiring contexts and stopping physical drivers. */
        fun controllerIdsForDevice(path: String): Set<Int> = forwardingLock.withLock {
            forwardingServices.flatMap { service ->
                synchronized(service.controllersLock) {
                    service.controllerDevices.filterValues { it == path }.keys.map { it.getControllerId() }
                }
            }.toSet()
        }

        fun devicePathForController(controller: AbstractController): String? = forwardingLock.withLock {
            forwardingServices.firstNotNullOfOrNull { service ->
                synchronized(service.controllersLock) { service.controllerDevices[controller] }
            }
        }

        /** Called on the export worker; ready completes only after local USB release. */
        fun reserveForForwarding(device: UsbDevice): ForwardingReservation {
            val lease: UsbForwardingReservations.Lease
            val stops = mutableListOf<CompletionSignal>()
            val controllersToStop = mutableListOf<AbstractController>()
            forwardingLock.withLock {
                lease = forwardingReservations.reserve(device.deviceName)
                forwardingServices.forEach { service ->
                    if (service.sessionHandoff.isStopping) {
                        stops.add(service.stopResult.completion)
                    } else {
                        synchronized(service.controllersLock) {
                            val matches = service.controllers.filter {
                                service.controllerDevices[it] == device.deviceName
                            }
                            controllersToStop.addAll(matches)
                            service.controllers.removeAll(matches.toSet())
                        }
                    }
                }
            }
            // Drivers may join threads which call back into the service. Never stop
            // them under the session lock.
            controllersToStop.forEach { controller ->
                val stopped = CompletionSignal()
                stops.add(stopped)
                try {
                    controller.stopWithResult { result ->
                        result.fold({ stopped.complete() }, { stopped.completeExceptionally(it) })
                    }
                } catch (error: Exception) {
                    stopped.completeExceptionally(error)
                }
            }
            lease.awaitStops(stops)
            return ForwardingReservation(lease)
        }

        private const val ACTION_USB_PERMISSION = "com.limelight.USB_PERMISSION"

        // v11 频响标定（adb 触发，仅调试用途）：固定幅度逐频点扫描 / 固定频点扫幅度
        private const val ACTION_HAPTIC_SWEEP = "com.limelight.binding.input.driver.HAPTIC_SWEEP"
        private const val ACTION_HAPTIC_SWEEP_STOP = "com.limelight.binding.input.driver.HAPTIC_SWEEP_STOP"

        // v12 频响校正 A/B（adb 触发，仅调试用途）
        private const val ACTION_HAPTIC_EQ_ON = "com.limelight.binding.input.driver.HAPTIC_EQ_ON"
        private const val ACTION_HAPTIC_EQ_OFF = "com.limelight.binding.input.driver.HAPTIC_EQ_OFF"
        private const val ACTION_HAPTIC_EQ_TOGGLE = "com.limelight.binding.input.driver.HAPTIC_EQ_TOGGLE"
        // v25 设备频响补偿 A/B（adb 触发，仅调试用途）
        private const val ACTION_HAPTIC_DEVICE_EQ_ON = "com.limelight.binding.input.driver.HAPTIC_DEVICE_EQ_ON"
        private const val ACTION_HAPTIC_DEVICE_EQ_OFF = "com.limelight.binding.input.driver.HAPTIC_DEVICE_EQ_OFF"
        private const val ACTION_HAPTIC_DEVICE_EQ_TOGGLE = "com.limelight.binding.input.driver.HAPTIC_DEVICE_EQ_TOGGLE"
        private const val ACTION_HAPTIC_DS5TARGET_ON = "com.limelight.binding.input.driver.HAPTIC_DS5TARGET_ON"
        private const val ACTION_HAPTIC_DS5TARGET_OFF = "com.limelight.binding.input.driver.HAPTIC_DS5TARGET_OFF"
        private const val ACTION_HAPTIC_DS5TARGET_TOGGLE = "com.limelight.binding.input.driver.HAPTIC_DS5TARGET_TOGGLE"
        private const val ACTION_HAPTIC_IMPACT_ON = "com.limelight.binding.input.driver.HAPTIC_IMPACT_ON"
        private const val ACTION_CHROMA_NORM_MAX = "com.limelight.binding.input.driver.CHROMA_NORM_MAX"
        private const val ACTION_CHROMA_NORM_RAW = "com.limelight.binding.input.driver.CHROMA_NORM_RAW"
        private const val ACTION_CHROMA_NORM_PEAK = "com.limelight.binding.input.driver.CHROMA_NORM_PEAK"
        private const val ACTION_CHROMA_SMOOTH_ON = "com.limelight.binding.input.driver.CHROMA_SMOOTH_ON"
        private const val ACTION_CHROMA_SMOOTH_OFF = "com.limelight.binding.input.driver.CHROMA_SMOOTH_OFF"
        private const val ACTION_CHROMA_DIAG = "com.limelight.binding.input.driver.CHROMA_DIAG"
        private const val ACTION_HAPTIC_IMPACT_OFF = "com.limelight.binding.input.driver.HAPTIC_IMPACT_OFF"
        private const val ACTION_HAPTIC_IMPACT_TOGGLE = "com.limelight.binding.input.driver.HAPTIC_IMPACT_TOGGLE"
        private const val ACTION_HAPTIC_IMPACTWIDE_ON = "com.limelight.binding.input.driver.HAPTIC_IMPACTWIDE_ON"
        private const val ACTION_HAPTIC_IMPACTWIDE_OFF = "com.limelight.binding.input.driver.HAPTIC_IMPACTWIDE_OFF"
        private const val ACTION_HAPTIC_IMPACTWIDE_TOGGLE = "com.limelight.binding.input.driver.HAPTIC_IMPACTWIDE_TOGGLE"
        private const val ACTION_HAPTIC_HARMONIC_ON = "com.limelight.binding.input.driver.HAPTIC_HARMONIC_ON"
        private const val ACTION_HAPTIC_HARMONIC_OFF = "com.limelight.binding.input.driver.HAPTIC_HARMONIC_OFF"
        private const val ACTION_HAPTIC_HARMONIC_TOGGLE = "com.limelight.binding.input.driver.HAPTIC_HARMONIC_TOGGLE"
        private const val ACTION_HAPTIC_OFFICIALMATH_ON = "com.limelight.binding.input.driver.HAPTIC_OFFICIALMATH_ON"
        private const val ACTION_HAPTIC_OFFICIALMATH_OFF = "com.limelight.binding.input.driver.HAPTIC_OFFICIALMATH_OFF"
        private const val ACTION_HAPTIC_OFFICIALMATH_TOGGLE = "com.limelight.binding.input.driver.HAPTIC_OFFICIALMATH_TOGGLE"
        private const val ACTION_HAPTIC_OFFICIALCOMP_ON = "com.limelight.binding.input.driver.HAPTIC_OFFICIALCOMP_ON"
        private const val ACTION_HAPTIC_OFFICIALCOMP_OFF = "com.limelight.binding.input.driver.HAPTIC_OFFICIALCOMP_OFF"
        private const val ACTION_HAPTIC_OFFICIALCOMP_TOGGLE = "com.limelight.binding.input.driver.HAPTIC_OFFICIALCOMP_TOGGLE"
        private const val ACTION_HAPTIC_FRAMETIME_10 = "com.limelight.binding.input.driver.HAPTIC_FRAMETIME_10"
        private const val ACTION_HAPTIC_FRAMETIME_40 = "com.limelight.binding.input.driver.HAPTIC_FRAMETIME_40"

        private const val ACTION_HAPTIC_COMPTABLE_1 = "com.limelight.binding.input.driver.HAPTIC_COMPTABLE_1"
        private const val ACTION_HAPTIC_COMPTABLE_2 = "com.limelight.binding.input.driver.HAPTIC_COMPTABLE_2"
        private const val ACTION_HAPTIC_COMPTABLE_3 = "com.limelight.binding.input.driver.HAPTIC_COMPTABLE_3"
        private const val ACTION_HAPTIC_COMPTABLE_4 = "com.limelight.binding.input.driver.HAPTIC_COMPTABLE_4"
        private const val ACTION_HAPTIC_COMPTABLE_5 = "com.limelight.binding.input.driver.HAPTIC_COMPTABLE_5"
        private const val ACTION_HAPTIC_COMPTABLE_6 = "com.limelight.binding.input.driver.HAPTIC_COMPTABLE_6"
        private const val ACTION_HAPTIC_COMPTABLE_7 = "com.limelight.binding.input.driver.HAPTIC_COMPTABLE_7"
        private const val ACTION_HAPTIC_AMP_DB_ON = "com.limelight.binding.input.driver.HAPTIC_AMP_DB_ON"
        private const val ACTION_HAPTIC_AMP_DB_OFF = "com.limelight.binding.input.driver.HAPTIC_AMP_DB_OFF"
        private const val ACTION_HAPTIC_AMP_DB_TOGGLE = "com.limelight.binding.input.driver.HAPTIC_AMP_DB_TOGGLE"
        private const val ACTION_HAPTIC_TRANSIENT_ON = "com.limelight.binding.input.driver.HAPTIC_TRANSIENT_ON"
        private const val ACTION_HAPTIC_TRANSIENT_OFF = "com.limelight.binding.input.driver.HAPTIC_TRANSIENT_OFF"
        private const val ACTION_HAPTIC_TRANSIENT_TOGGLE = "com.limelight.binding.input.driver.HAPTIC_TRANSIENT_TOGGLE"
        private const val ACTION_HAPTIC_SUBWIN_FREQ_ON = "com.limelight.binding.input.driver.HAPTIC_SUBWIN_FREQ_ON"
        private const val ACTION_HAPTIC_SUBWIN_FREQ_OFF = "com.limelight.binding.input.driver.HAPTIC_SUBWIN_FREQ_OFF"
        private const val ACTION_HAPTIC_SUBWIN_FREQ_TOGGLE = "com.limelight.binding.input.driver.HAPTIC_SUBWIN_FREQ_TOGGLE"
        private const val ACTION_HAPTIC_DRX_ON = "com.limelight.binding.input.driver.HAPTIC_DRX_ON"
        private const val ACTION_HAPTIC_DRX_OFF = "com.limelight.binding.input.driver.HAPTIC_DRX_OFF"
        private const val ACTION_HAPTIC_DRX_TOGGLE = "com.limelight.binding.input.driver.HAPTIC_DRX_TOGGLE"
        private const val ACTION_HAPTIC_CONTINUITY_ON = "com.limelight.binding.input.driver.HAPTIC_CONTINUITY_ON"
        private const val ACTION_HAPTIC_CONTINUITY_OFF = "com.limelight.binding.input.driver.HAPTIC_CONTINUITY_OFF"
        private const val ACTION_HAPTIC_CONTINUITY_TOGGLE = "com.limelight.binding.input.driver.HAPTIC_CONTINUITY_TOGGLE"
        private const val ACTION_HAPTIC_INV_ON = "com.limelight.binding.input.driver.HAPTIC_INV_ON"
        private const val ACTION_HAPTIC_INV_OFF = "com.limelight.binding.input.driver.HAPTIC_INV_OFF"
        private const val ACTION_HAPTIC_INV_TOGGLE = "com.limelight.binding.input.driver.HAPTIC_INV_TOGGLE"
        // v31 调参：DS5 自带 IMU 落盘（adb 触发，仅调试用途；与 PCM dump 可同时开）
        private const val ACTION_HAPTIC_IMU_DUMP_START = "com.limelight.binding.input.driver.HAPTIC_IMU_DUMP_START"
        private const val ACTION_HAPTIC_IMU_DUMP_STOP = "com.limelight.binding.input.driver.HAPTIC_IMU_DUMP_STOP"
        private const val ACTION_TABLET_ACCEL_START = "com.limelight.binding.input.driver.TABLET_ACCEL_START"
        private const val ACTION_TABLET_ACCEL_STOP = "com.limelight.binding.input.driver.TABLET_ACCEL_STOP"
        private const val ACTION_DS5_TEST_START = "com.limelight.binding.input.driver.DS5_TEST_START"
        private const val ACTION_DS5_TEST_STOP = "com.limelight.binding.input.driver.DS5_TEST_STOP"
        private const val ACTION_PCM_REPLAY_START = "com.limelight.binding.input.driver.PCM_REPLAY_START"
        private const val ACTION_PCM_REPLAY_STOP = "com.limelight.binding.input.driver.PCM_REPLAY_STOP"
        private const val ACTION_HAPTIC_UPSTREAM_ON = "com.limelight.binding.input.driver.HAPTIC_UPSTREAM_ON"
        private const val ACTION_HAPTIC_UPSTREAM_OFF = "com.limelight.binding.input.driver.HAPTIC_UPSTREAM_OFF"
        private const val ACTION_HAPTIC_RAW_TONE = "com.limelight.binding.input.driver.HAPTIC_RAW_TONE"
        // v24 调参：DS5 触感 PCM 落盘（adb 触发，仅调试用途）
        private const val ACTION_HAPTIC_PCM_DUMP_START = "com.limelight.binding.input.driver.HAPTIC_PCM_DUMP_START"
        private const val ACTION_HAPTIC_PCM_DUMP_STOP = "com.limelight.binding.input.driver.HAPTIC_PCM_DUMP_STOP"

        /** Channel builds allowed per device between successes; the route parks at FAILED beyond this. */
        private const val MAX_WAVEFORM_BUILDS_PER_DEVICE = 5
        private const val USB_SESSION_RETRY_DELAY_MS = 50L

        @JvmStatic
        fun isRecognizedInputDevice(device: UsbDevice): Boolean {
            for (id in InputDevice.getDeviceIds()) {
                val inputDev = InputDevice.getDevice(id) ?: continue

                if (inputDev.vendorId == device.vendorId &&
                    inputDev.productId == device.productId
                ) {
                    return true
                }
            }
            return false
        }

        @JvmStatic
        fun kernelSupportsXboxOne(): Boolean {
            val kernelVersion = System.getProperty("os.version")
            LimeLog.info("Kernel Version: $kernelVersion")

            return when {
                kernelVersion == null -> true
                kernelVersion.startsWith("2.") || kernelVersion.startsWith("3.") -> false
                kernelVersion.startsWith("4.4.") || kernelVersion.startsWith("4.9.") -> false
                else -> true
            }
        }

        @JvmStatic
        fun kernelSupportsXbox360W(): Boolean {
            val kernelVersion = System.getProperty("os.version")
            if (kernelVersion != null) {
                if (kernelVersion.startsWith("2.") || kernelVersion.startsWith("3.") ||
                    kernelVersion.startsWith("4.0.") || kernelVersion.startsWith("4.1.")
                ) {
                    return false
                }
            }
            return true
        }

        @JvmStatic
        fun shouldClaimDevice(device: UsbDevice, claimAllAvailable: Boolean): Boolean {
            return ((!kernelSupportsXboxOne() || !isRecognizedInputDevice(device) || claimAllAvailable) && XboxOneController.canClaimDevice(device)) ||
                    ((!isRecognizedInputDevice(device) || claimAllAvailable) && Xbox360Controller.canClaimDevice(device)) ||
                    ((!kernelSupportsXbox360W() || claimAllAvailable) && Xbox360WirelessDongle.canClaimDevice(device)) ||
                    ((!isRecognizedInputDevice(device) || claimAllAvailable) && SwitchProController.canClaimDevice(device)) ||
                    ((!isRecognizedInputDevice(device) || claimAllAvailable) && DualSenseUsbController.canClaimDevice(device)) ||
                    ((!isRecognizedInputDevice(device) || claimAllAvailable) && Dualshock4Controller.canClaimDevice(device))
        }
    }
}

// Service callers take sessionLock first. Intrinsic synchronization keeps this helper safe in isolation.
internal class UsbDriverSessionOwner {
    private var nextToken = 0L
    private var activeToken: Long? = null

    @Synchronized
    fun acquire(): Long {
        val token = ++nextToken
        activeToken = token
        return token
    }

    @Synchronized
    fun owns(token: Long): Boolean = activeToken == token

    @Synchronized
    fun hasActiveSession(): Boolean = activeToken != null

    @Synchronized
    fun release(token: Long): Boolean {
        if (activeToken != token) return false
        activeToken = null
        return true
    }

    @Synchronized
    fun reset() {
        activeToken = null
    }
}
