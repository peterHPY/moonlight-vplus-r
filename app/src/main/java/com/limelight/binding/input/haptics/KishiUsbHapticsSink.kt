package com.limelight.binding.input.haptics

import android.hardware.usb.*
import android.os.SystemClock
import com.limelight.nvstream.Ds5HapticsPcmFrame
import java.nio.ByteBuffer
import java.util.ArrayDeque
import java.util.concurrent.locks.LockSupport

/** Owns a dedicated USB connection. Input interfaces are never claimed or detached. */
@android.annotation.SuppressLint("NewApi") // Created only on API 26+, required for bounded requestWait.
internal class KishiUsbHapticsSink(
    private val manager: UsbManager,
    private val device: UsbDevice,
    private val iface: UsbInterface,
    private val endpoint: UsbEndpoint,
    private val status: (ControllerHapticsCapability) -> Unit
) : WaveformHapticsSink, WaveformPlaybackControl, WaveformChannelTest {
    override val isOperational: Boolean get() = ready && !stopping && !finished
    override val playbackControl: WaveformPlaybackControl get() = this
    override val channelTest: WaveformChannelTest get() = this
    private data class Packet(val data: ByteArray, val queuedAt: Long)
    private val lock = Any()
    private val queue = ArrayDeque<Packet>()
    private val encoder = KishiPcmEncoder()
    private val stoppedCallbacks = mutableListOf<() -> Unit>()
    @Volatile private var stopping = false
    @Volatile private var started = false
    @Volatile private var finished = false
    @Volatile override var playbackActive = false
        private set
    override var onPlaybackChanged: ((Boolean) -> Unit)? = null
    private var worker: Thread? = null
    private var sequence: Int? = null
    private var lastInputAt = 0L
    private val initialized = java.util.concurrent.CountDownLatch(1)
    @Volatile private var ready = false
    @Volatile override var releaseFailure: Throwable? = null
        private set
    @Volatile private var endRequested = false
    private var epoch = 0L
    @Volatile private var testUntil = 0L
    override val isTesting: Boolean get() = testUntil > SystemClock.elapsedRealtime()
    override val canTest: Boolean get() = ready && !stopping && !finished
    private var sentPackets = 0L
    private var droppedPackets = 0L
    private var silencePackets = 0L

    override fun testChannels() = synchronized(lock) {
        if (!ready || stopping || finished) return@synchronized
        queue.clear()
        encoder.reset()
        sequence = null
        epoch++
        endRequested = false
        testUntil = SystemClock.elapsedRealtime() + 800
    }

    override fun cancelTest() = synchronized(lock) {
        if (testUntil == 0L) return@synchronized
        testUntil = 0
        queue.clear()
        encoder.reset()
        sequence = null
        epoch++
        endRequested = true
    }

    override fun start(): Boolean {
        synchronized(lock) {
            if (stopping || finished) return false
            if (started) return ready
            started = true
            worker = Thread(::run, "KishiPcmOutput").apply { start() }
        }
        val success = try {
            initialized.await(1500, java.util.concurrent.TimeUnit.MILLISECONDS) && ready
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
        if (!success) stopping = true
        return success
    }

    override fun submit(frame: Ds5HapticsPcmFrame) {
        synchronized(lock) {
            if (!started || stopping || finished || !encoder.accepts(frame)) return
            if (testUntil != 0L) return
            val now = SystemClock.elapsedRealtime()
            val flags = frame.flags.toInt()
            val restart = flags and (Ds5HapticsPcmFrame.FLAG_STREAM_START.toInt() or
                Ds5HapticsPcmFrame.FLAG_DISCONTINUITY.toInt()) != 0
            if (!restart && sequence?.let { frame.sequenceNumber - it <= 0 } == true) return
            if (flags and (Ds5HapticsPcmFrame.FLAG_STREAM_START.toInt() or
                    Ds5HapticsPcmFrame.FLAG_DISCONTINUITY.toInt()) != 0 ||
                sequence?.let { frame.sequenceNumber != it + 1 } == true || now - lastInputAt > 30) {
                queue.clear()
                encoder.reset()
                epoch++
            }
            sequence = frame.sequenceNumber
            lastInputAt = now
            if (flags and Ds5HapticsPcmFrame.FLAG_STREAM_END.toInt() != 0) {
                queue.clear()
                encoder.reset()
                epoch++
                endRequested = true
                return
            }
            endRequested = false
            encoder.encode(frame) { packet ->
                while (queue.size >= 10) { queue.removeFirst(); droppedPackets++ }
                queue.addLast(Packet(packet, now))
            }
        }
    }

    override fun stop() = stopAndThen {}

    override fun stopAndThen(onStopped: () -> Unit) {
        val immediate = synchronized(lock) {
            if (finished) true else {
                stopping = true
                queue.clear()
                stoppedCallbacks.add(onStopped)
                if (!started) {
                    started = true
                    worker = Thread(::run, "KishiPcmCleanup").apply { start() }
                }
                false
            }
        }
        if (immediate) onStopped()
        worker?.let(LockSupport::unpark)
    }

    private fun playback(value: Boolean) {
        if (playbackActive == value) return
        playbackActive = value
        onPlaybackChanged?.invoke(value)
    }

    private fun run() {
        var connection: UsbDeviceConnection? = null
        var request: UsbRequest? = null
        var claimed = false
        var enabled = false
        try {
            if (stopping) return
            val usb = manager.openDevice(device)
            if (usb == null) {
                com.limelight.LimeLog.warning("KishiPcm: openDevice 返回 null（无 USB 权限或设备已拔出）")
                error("USB open failed")
            }
            connection = usb
            com.limelight.LimeLog.info("KishiPcm: openDevice 成功，准备 claim iface=${iface.id}")
            // OEM 客户端 在真机 Ultra 上用 force=true claim interface 3；这里跟它对齐，
            // 避免内核 HID 驱动残留导致 claim 失败、整个 55AA 路由直接 FAILED。
            val claimOk = usb.claimInterface(iface, true)
            com.limelight.LimeLog.info("KishiPcm: claimInterface(force=true) iface=${iface.id} -> $claimOk")
            check(claimOk) { "Haptic interface busy; kernel driver retained" }
            claimed = true
            val output = UsbRequest()
            request = output
            val initOk = output.initialize(usb, endpoint)
            com.limelight.LimeLog.info("KishiPcm: UsbRequest.initialize ep=0x%02x -> $initOk".format(endpoint.address))
            check(initOk) { "Interrupt request initialization failed" }
            com.limelight.LimeLog.info("KishiPcm: 发送使能命令（Probe：90B/3B feature report 多通道尝试）")
            val enableOk = setLevel(usb, 0)
            com.limelight.LimeLog.info("KishiPcm: 使能命令结果 enableOk=$enableOk，进入发送循环（失败也继续发帧收集诊断）")
            if (stopping) return
            ready = true
            initialized.countDown()
            status(KishiUsbHapticProfile.capability(HapticAvailability.READY, "Experimental transport; hardware validation pending"))
            val buffer = ByteBuffer.allocateDirect(64)
            var deadline = System.nanoTime()
            var lastPacketAt = 0L
            fun write(bytes: ByteArray) {
                buffer.clear()
                buffer.put(bytes).flip()
                check(output.queue(buffer)) { "USB queue failed" }
                check(usb.requestWait(100) === output && buffer.position() == 64) { "USB short or failed transfer" }
            }
            while (!stopping) {
                var packetEpoch = 0L
                val packet = synchronized(lock) {
                    packetEpoch = epoch
                    val now = SystemClock.elapsedRealtime()
                    if (testUntil != 0L) {
                        if (now >= testUntil) cancelTest()
                        else {
                            val channel = if (testUntil - now > 400) 0 else 1
                            val pcm = ByteArray(48)
                            for (i in 0 until 12) {
                                val value = (3000 * kotlin.math.sin(2 * Math.PI * 150 * (now * 4 + i) / 4000)).toInt()
                                pcm[i * 4 + channel * 2] = value.toByte()
                                pcm[i * 4 + channel * 2 + 1] = (value shr 8).toByte()
                            }
                            encoder.encode(Ds5HapticsPcmFrame(0, 0, 0, 0, 4000, 12, 2, 16, pcm)) {
                                queue.addLast(Packet(it, now))
                            }
                        }
                    }
                    while (queue.isNotEmpty() && now - queue.first.queuedAt > 30) {
                        queue.removeFirst()
                        droppedPackets++
                    }
                    queue.pollFirst()
                }
                if (packet == null) {
                    if (enabled && (endRequested || SystemClock.elapsedRealtime() - lastPacketAt >= 30)) {
                        write(KishiPcmEncoder.silence())
                        silencePackets++
                        setLevel(usb, 0)
                        enabled = false
                        playback(false)
                    } else if (enabled) {
                        write(KishiPcmEncoder.silence())
                        silencePackets++
                        LockSupport.parkNanos(3_000_000)
                    }
                    LockSupport.parkNanos(1_000_000)
                    deadline = System.nanoTime()
                    continue
                }
                if (!enabled) {
                    playback(true)
                    val stateOk = setLevel(usb, 1)
                    // OEM 客户端 的 SetHapticIntensity 用 0x64（HIGH）；上游旧值 0x21 是
                    // LOW 档，真机上可能弱到听不出来，这里对齐成 HIGH。
                    val intensityOk = setLevel(usb, 0x64)
                    enabled = true
                    com.limelight.LimeLog.info(
                        "KishiPcm: 55AA 原始 PCM 使能（state=1 -> $stateOk, intensity=0x64 -> $intensityOk）"
                    )
                }
                if (stopping || synchronized(lock) { packetEpoch != epoch } ||
                    SystemClock.elapsedRealtime() - packet.queuedAt > 30) continue
                write(packet.data)
                sentPackets++
                if (sentPackets == 1L || sentPackets % 1200L == 0L) {
                    com.limelight.LimeLog.info("KishiPcm: 已发送 $sentPackets 包 " +
                        "(${packet.data.size}B, 4kHz 原始 PCM) dropped=$droppedPackets")
                }
                lastPacketAt = SystemClock.elapsedRealtime()
                deadline += 3_000_000
                val remaining = deadline - System.nanoTime()
                if (remaining > 0) LockSupport.parkNanos(remaining)
                else deadline = System.nanoTime() // Never burst old packets to catch up.
            }
        } catch (error: Exception) {
            com.limelight.LimeLog.warning("KishiPcm: 55AA 输出失败 ${error.javaClass.simpleName}: ${error.message}")
            if (!stopping) status(KishiUsbHapticProfile.capability(HapticAvailability.FAILED, error.message))
        } finally {
            ready = false
            initialized.countDown()
            runCatching { request?.cancel() }
            runCatching { request?.close() }
            if (claimed) {
                runCatching { connection?.let { setLevel(it, 0) } }
                runCatching { connection?.releaseInterface(iface) }
            }
            runCatching { connection?.close() }.onFailure { releaseFailure = it }
            runCatching { playback(false) }
            val callbacks = synchronized(lock) {
                finished = true
                com.limelight.LimeLog.info("Kishi PCM stopped: sent=$sentPackets dropped=$droppedPackets silence=$silencePackets")
                queue.clear()
                stoppedCallbacks.toList().also { stoppedCallbacks.clear() }
            }
            callbacks.forEach { runCatching(it) }
        }
    }

    /**
     * 发 SetHapticStateControl / SetHapticIntensity。
     *
     * OEM 客户端 发的是 3 字节载荷，但真机 Protocol2.5 接口（iface 3）的 HID feature
     * report 长度是 90B（我们自己的 Chroma 实现就往同一个接口发 90B 帧且已验证
     * 可用）。用 3B 发很可能会被设备 STALL（controlTransfer 返回 -1）。这里依次
     * 尝试：90B 填充版 → 3B feature → 3B output，并把每次返回值打进日志，方便
     * 一次试验就把哪条通道可用试出来。
     */
    private fun setLevel(connection: UsbDeviceConnection, level: Int): Boolean {
        var ok = true
        for (channel in 1..2) {
            val label = "level=0x" + level.toString(16) + " ch=" + channel
            val padded = ByteArray(90)
            padded[0] = 0x00
            padded[1] = channel.toByte()
            padded[2] = level.toByte()
            var ret = controlTransferLogged(connection, 0x0300, padded, "$label 90B feature")
            if (ret <= 0) {
                ret = controlTransferLogged(
                    connection, 0x0300,
                    byteArrayOf(0x00, channel.toByte(), level.toByte()),
                    "$label 3B feature"
                )
            }
            if (ret <= 0) {
                ret = controlTransferLogged(
                    connection, 0x0202,
                    byteArrayOf(0x00, channel.toByte(), level.toByte()),
                    "$label 3B output"
                )
            }
            ok = ok && ret > 0
        }
        return ok
    }

    private fun controlTransferLogged(
        connection: UsbDeviceConnection,
        wValue: Int,
        data: ByteArray,
        label: String,
    ): Int {
        val ret = try {
            connection.controlTransfer(0x21, 9, wValue, iface.id, data, data.size, 1000)
        } catch (e: Exception) {
            -9999
        }
        com.limelight.LimeLog.info(
            "KishiPcm: SET_REPORT $label wValue=0x" + wValue.toString(16) +
                " len=" + data.size + " -> " + ret
        )
        if (ret > 0) {
            val resp = ByteArray(90)
            val got = try {
                connection.controlTransfer(0xA1, 1, 0x0300, iface.id, resp, resp.size, 500)
            } catch (e: Exception) {
                -1
            }
            val head = (0 until minOf(6, resp.size)).joinToString("") { i ->
                val v = resp[i].toInt() and 0xFF
                (if (v < 16) "0" else "") + v.toString(16)
            }
            com.limelight.LimeLog.info("KishiPcm: GET_REPORT($label) -> got=$got head=$head")
        }
        return ret
    }
}
