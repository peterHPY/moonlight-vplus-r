/*
 * SPDX-License-Identifier: GPL-3.0-only
 *
 * Moonlight V+ — Razer Kishi Ultra port (Android).
 * Copyright (C) 2026 peterHPY
 *
 * Portions of this file are derived from AlkaidLab/moonlight-harmony (GPL-3.0),
 * entry/src/main/ets/service/usbdriver/RazerKishi*.ets.
 * The 0x0E output-report frame encoding is based on the protocol reverse
 * engineering published in Mokomis/rumblebridge (MIT, Copyright (c) 2026 Mokomis).
 *
 * This program is free software: you can redistribute it and/or modify it under
 * the terms of the GNU General Public License as published by the Free Software
 * Foundation, version 3. It is distributed WITHOUT ANY WARRANTY; see LICENSE.txt.
 */

package com.limelight.binding.input.haptics

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbInterface
import android.os.SystemClock
import com.limelight.LimeLog
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * DS5 灯条颜色 → 雷蛇 Kishi Ultra Chroma 灯同步 —— 从鸿蒙 Moonlight 1:1 移植。
 *
 * 链路：主机 0x5502 下发 RGB → ControllerRumbleManager.handleSetControllerLED
 *      → 本类 onHostLed() → 锁定 0x0F/0x03 SetChromaFrame 17B 帧
 *      → HID SET_REPORT(0x300) → 设备回 status=0x2 SUCCESS。
 *
 * 鸿蒙侧真机验证（绝区零 v3.1+ 经 Sunshine 串流）：666 种不同 RGB、
 * 黄/青渐变动画、8221 帧 SUCCESS、tx 单调递增、零报错。
 *
 * 协议（鸿蒙 RazerKishiChroma.ets，真机逐帧 GET_REPORT 锁定）：
 *  - 命令：class 0x0F / command_id 0x03，即公开 Chroma 的 SetChromaFrame。
 *  - 负载：`[00 00 00 00 03] + RGB×4`（17B，4 个 zone 同色）。
 *  - 传输：Razer Protocol2.5 90B feature report，HID SET_REPORT 0x21/0x09/0x0300。
 *  - 90B 报告布局：0=status(NEW), 1=transactionId, 2..3=remaining,
 *    4=protocolType, 5=payloadLen, 6=commandClass, 7=commandId,
 *    8..87=payload, 88=CRC(2..87 逐字节 XOR), 89 保留。
 *
 * 关键点（鸿蒙侧踩过坑，勿改）：
 *  ① 忽略主机 (0,0,0) 占位心跳（Sunshine/Ds5Sidecar 每 ~0.5s 发一次，
 *     占全部包约 96%），它是「无灯效数据」不是灭灯，否则开开关不到 1 秒灯就被刷黑。
 *  ② 主机色是相对亮度（如玩家1 只有 (0,0,64)），保持色相把最大分量提到 255，
 *     否则「匹配上了但暗到看不见」。
 *  ③ 刻意排除 0x0E Interhaptics 触感 class，不碰已认可的震动链路。
 *
 * v40 改动（排查「影之刃零常亮、剑星一闪一闪」）：
 *  - 发送线程化 + 只保最新色（旧的直接覆盖），不再因为 pushing 忙而丢色后
 *    又把 lastPushedRgb 标记成已发，避免设备停在旧色上跳变。
 *  - 亮度输出模式可切换（max 逐帧归一 / raw 主机原值 / peak 峰值保持归一），
 *    用 adb 广播 A/B，默认仍是 max（与旧行为一致）。
 *  - 颜色时间平滑（默认关）：tau≈150ms 的指数平滑，用于快速变色场景防闪烁。
 *  - 每秒打一条「灯光流」汇总（包/黑/变/发/收/拒/换），用于对比不同游戏主机
 *    实际下发的灯色速率与模式。
 */
class RazerKishiChroma private constructor() {

    companion object {
        private const val TAG = "RazerChroma"
        const val RAZER_VENDOR_ID = 0x1532
        private val KISHI_PRODUCT_IDS = setOf(0x0719, 0x071a, 0x0721, 0x0724)

        private const val SET_REPORT_BM_REQUEST_TYPE = 0x21
        private const val SET_REPORT_B_REQUEST = 0x09
        private const val GET_REPORT_BM_REQUEST_TYPE = 0xA1
        private const val GET_REPORT_B_REQUEST = 0x01
        private const val SET_REPORT_FEATURE_W_VALUE = 0x0300
        private const val SET_REPORT_OUTPUT_W_VALUE = 0x0202
        private const val REPORT25_LENGTH = 90
        private const val CONTROL_TIMEOUT_MS = 100
        private const val RESPONSE_DELAY_MS = 3L
        private const val KEEPALIVE_MS = 1000L
        private const val USB_CLASS_HID = 0x03

        /** 0x0F/0x03 是命令号，真机响应锁定，不是逆向常量。 */
        private val LOCKED_COMMAND = ChromaCommand(0x0F, 0x03, intArrayOf())

        /** 亮度输出模式。 */
        const val BRIGHTNESS_MAX = 0
        const val BRIGHTNESS_RAW = 1
        const val BRIGHTNESS_PEAK = 2
        private const val PEAK_DECAY_TAU_MS = 1500.0

        /** 颜色平滑时间常数。 */
        private const val SMOOTH_TAU_MS = 150.0

        @Volatile private var instance: RazerKishiChroma? = null
        fun getInstance(): RazerKishiChroma = instance ?: synchronized(this) {
            instance ?: RazerKishiChroma().also { instance = it }
        }

        fun isRazerDevice(device: UsbDevice): Boolean =
            device.vendorId == RAZER_VENDOR_ID && KISHI_PRODUCT_IDS.contains(device.productId)

        private fun packRgb(r: Int, g: Int, b: Int): Int =
            ((r and 0xFF) shl 16) or ((g and 0xFF) shl 8) or (b and 0xFF)

        private fun rgbHex(packed: Int): String = "#%06X".format(packed and 0xFFFFFF)

        private fun brightnessName(mode: Int): String = when (mode) {
            BRIGHTNESS_RAW -> "raw"
            BRIGHTNESS_PEAK -> "peak"
            else -> "max"
        }

        /** SetChromaFrame 负载：5B 头 + 4 个 zone 的 RGB。 */
        private fun colorFramePayload(packed: Int): ByteArray {
            val r = ((packed shr 16) and 0xFF).toByte()
            val g = ((packed shr 8) and 0xFF).toByte()
            val b = (packed and 0xFF).toByte()
            val out = ByteArray(17)
            out[0] = 0; out[1] = 0; out[2] = 0; out[3] = 0; out[4] = 3
            for (i in 0..3) {
                out[5 + i * 3] = r
                out[6 + i * 3] = g
                out[7 + i * 3] = b
            }
            return out
        }
    }

    private data class ChromaCommand(val commandClass: Int, val commandId: Int, val payload: IntArray)

    private val lock = Any()

    @Volatile private var attached = false
    @Volatile private var enabled = false
    private var connection: UsbDeviceConnection? = null
    private var protocolInterfaceId = 0
    private var transactionId = 0x1E

    /** 主机最近一次非黑灯色（原始值）。 */
    private var lastRgb = 0

    // 主机包统计
    private var hostPacketCount = 0L
    private var blackPacketCount = 0L
    private var colorChangeCount = 0L
    private var lastChangeMs = 0L

    // 秒级汇总窗口
    private var winStartMs = 0L
    private var winPackets = 0L
    private var winBlack = 0L
    private var winChanges = 0L
    private var winSends = 0L
    private var winAccepts = 0L
    private var winRejects = 0L
    private var winReplaced = 0L

    // 发送统计
    private var sentFrames = 0L
    private var acceptedFrames = 0L
    private var rejectedFrames = 0L
    private var lastQueuedRgb = -1

    /** 亮度/平滑模式（可在运行中通过 adb 广播切换）。 */
    @Volatile private var brightnessMode = BRIGHTNESS_MAX
    @Volatile private var smoothingEnabled = false
    private var peakComponent = 1.0
    private var peakMs = 0L
    private var smoothedRgb = -1
    private var lastSmoothMs = 0L

    /** 发送槽：容量 1，始终保留最新目标色；发送线程负责出队（不阻塞主机回调）。 */
    private val outgoing = ArrayBlockingQueue<Int>(1)
    @Volatile private var senderThread: Thread? = null
    @Volatile private var keepaliveThread: Thread? = null

    /** 设备到达时由 UsbDriverService 调用；只记录连接，不立刻发帧。 */
    @Synchronized
    fun attach(conn: UsbDeviceConnection, device: UsbDevice) {
        if (!isRazerDevice(device)) return
        val iface = findProtocolInterface(device) ?: run {
            LimeLog.info("$TAG: 未找到 Razer Protocol2.5 接口，灯效不可用")
            return
        }
        connection = conn
        protocolInterfaceId = iface.id
        attached = true
        LimeLog.info("$TAG: 已连接 iface=$protocolInterfaceId")
        startSender()
        if (enabled) startKeepalive()
    }

    /**
     * 定位 Razer Protocol2.5 接口（与鸿蒙 RazerKishiChroma.attach 打分一致）：
     * HID 类 + 只要 OUT 端点 + 包长 < 64B（排除 64B 的 0x0E 触感接口，往它发设置
     * 类命令会让设备停止播放触感帧）+ interrupt 类型；优先 0x02 地址与 16B 包长。
     * 真机命中 iface 3（Protocol2.5, OUT 0x02/16B）；iface 0 是手柄输入，发进去无效。
     */
    private fun findProtocolInterface(device: UsbDevice): UsbInterface? {
        var best: UsbInterface? = null
        var bestScore = -1000
        for (i in 0 until device.interfaceCount) {
            val iface = device.getInterface(i)
            if (iface.interfaceClass != USB_CLASS_HID) continue
            for (e in 0 until iface.endpointCount) {
                val ep = iface.getEndpoint(e)
                if (ep.direction != UsbConstants.USB_DIR_OUT) continue
                if (ep.maxPacketSize >= 64) continue        // 排除 64B 触感接口
                if (ep.type != UsbConstants.USB_ENDPOINT_XFER_INT) continue
                var score = 10
                if (ep.address == 0x02) score += 8
                if (ep.maxPacketSize == 16) score += 4
                if (iface.interfaceSubclass == 0) score += 1
                if (score > bestScore) {
                    bestScore = score
                    best = iface
                    LimeLog.info("$TAG: 候选 iface=${iface.id} OUT=0x${ep.address.toString(16)}/" +
                        "${ep.maxPacketSize}B score=$score")
                }
            }
        }
        return best
    }

    @Synchronized
    fun detach() {
        attached = false
        connection = null
        stopKeepalive()
        senderThread?.interrupt()
        senderThread = null
        LimeLog.info("$TAG: 设备已移除")
    }

    /**
     * 开关：开启即用最近主机色接管雷蛇原灯效并跟随主机下发色；
     * 关闭发全零释放接管，把灯交还设备自管。
     */
    @Synchronized
    fun setEnabled(on: Boolean) {
        if (enabled == on) return
        enabled = on
        LimeLog.info("$TAG: 匹配 DS5 灯光 ${if (on) "开启" else "关闭"}")
        if (!on) {
            stopKeepalive()
            lastQueuedRgb = -1
            // 发全零帧释放接管
            pushColor(0, force = true, release = true)
        } else {
            startKeepalive()
            if (lastRgb != 0) pushColor(lastRgb, force = true)
        }
    }

    fun isEnabled(): Boolean = enabled

    /**
     * 主机 0x5502 灯色落点（对应 ControllerRumbleManager.handleSetControllerLED 的分发）。
     * 全黑包只计数、不覆盖 lastRgb、不触发转发。
     */
    fun onHostLed(controllerNumber: Short, r: Byte, g: Byte, b: Byte) {
        val packed = packRgb(r.toInt() and 0xFF, g.toInt() and 0xFF, b.toInt() and 0xFF)
        val now = SystemClock.elapsedRealtime()
        synchronized(lock) {
            hostPacketCount++
            winPackets++
            if (packed == 0) {
                // 全黑是占位心跳（Sunshine/Ds5Sidecar 每 ~0.5s 一发），不是「灭灯」。
                // 必须直接 return 出本方法：以前只跳出 synchronized 块，下面还会把 0
                // 推给设备，导致灯被刷黑、下一拍 keepalive 又点回来 → 约 1~2Hz 闪烁。
                blackPacketCount++
                winBlack++
                maybeLogWindowLocked(now)
                return
            }
            if (packed != lastRgb) {
                val dt = if (lastChangeMs == 0L) -1L else now - lastChangeMs
                lastRgb = packed
                lastChangeMs = now
                colorChangeCount++
                winChanges++
                LimeLog.info("$TAG: 主机灯色变化 cn=$controllerNumber rgb=${rgbHex(packed)} " +
                    "dt=${if (dt >= 0) "${dt}ms" else "-"} 第 $hostPacketCount 包 enabled=$enabled")
            }
            maybeLogWindowLocked(now)
        }
        if (enabled && attached) pushColor(packed, force = false)
    }

    /** 设置页手动测色用。 */
    fun testColor(r: Int, g: Int, b: Int) {
        val packed = packRgb(r, g, b)
        synchronized(lock) { lastRgb = packed }
        LimeLog.info("$TAG: 手动测色 ${rgbHex(packed)} 模式=${brightnessName(brightnessMode)}")
        pushColor(packed, force = true)
    }

    /** adb 调试：切换亮度输出模式（0=max 1=raw 2=peak）。 */
    fun setBrightnessMode(mode: Int) {
        val m = when (mode) {
            BRIGHTNESS_RAW, BRIGHTNESS_PEAK -> mode
            else -> BRIGHTNESS_MAX
        }
        brightnessMode = m
        synchronized(lock) {
            peakComponent = 1.0
            peakMs = 0L
            lastQueuedRgb = -1
        }
        LimeLog.info("$TAG: 亮度输出模式 ${brightnessName(m)}")
        if (lastRgb != 0) pushColor(lastRgb, force = true)
    }

    fun getBrightnessMode(): Int = brightnessMode

    /** adb 调试：颜色时间平滑（防快速变色闪烁）。 */
    fun setSmoothingEnabled(on: Boolean) {
        smoothingEnabled = on
        synchronized(lock) {
            smoothedRgb = -1
            lastSmoothMs = 0L
            lastQueuedRgb = -1
        }
        LimeLog.info("$TAG: 颜色平滑 ${if (on) "开启" else "关闭"}")
        if (lastRgb != 0) pushColor(lastRgb, force = true)
    }

    fun isSmoothingEnabled(): Boolean = smoothingEnabled

    /** adb 调试：立即打印一次状态汇总。 */
    fun logStatus() {
        LimeLog.info("$TAG: 状态 ${getStatusText()}")
    }

    /** 计算输出色并放入发送槽；颜色未变化时去重（force 跳过）。 */
    private fun pushColor(packed: Int, force: Boolean, release: Boolean = false) {
        if (!attached) return
        val out = synchronized(lock) {
            if (release) {
                smoothedRgb = 0
                0
            } else {
                applySmoothingLocked(normalizeLocked(packed))
            }
        }
        synchronized(lock) {
            if (!force && out == lastQueuedRgb) return
            lastQueuedRgb = out
        }
        enqueue(out)
    }

    /** 发送槽只保留最新一帧：容量 1，新色覆盖未发出的旧色，避免积压造成跳变。 */
    private fun enqueue(out: Int) {
        if (!outgoing.offer(out)) {
            outgoing.poll()
            outgoing.offer(out)
            synchronized(lock) { winReplaced++ }
        }
    }

    /** 按当前模式计算输出色（调用方需持有 lock）。 */
    private fun normalizeLocked(packed: Int): Int {
        val r = (packed shr 16) and 0xFF
        val g = (packed shr 8) and 0xFF
        val b = packed and 0xFF
        val m = max(max(r, g), b)
        if (m == 0) return 0
        return when (brightnessMode) {
            BRIGHTNESS_RAW -> packed
            BRIGHTNESS_PEAK -> {
                val now = SystemClock.elapsedRealtime()
                val dt = if (peakMs == 0L) 1.0e9 else (now - peakMs).toDouble()
                peakMs = now
                peakComponent = max(peakComponent * exp(-dt / PEAK_DECAY_TAU_MS), m.toDouble())
                    .coerceAtLeast(1.0)
                val k = 255.0 / peakComponent
                packScaled(r, g, b, k)
            }
            else -> {
                if (m >= 255) packed else packScaled(r, g, b, 255.0 / m)
            }
        }
    }

    private fun packScaled(r: Int, g: Int, b: Int, k: Double): Int = packRgb(
        (r * k).roundToInt().coerceIn(0, 255),
        (g * k).roundToInt().coerceIn(0, 255),
        (b * k).roundToInt().coerceIn(0, 255)
    )

    /** 指数平滑：快速变色时输出渐变，避免设备端逐帧跳变看起来像闪烁（调用方持有 lock）。 */
    private fun applySmoothingLocked(out: Int): Int {
        val now = SystemClock.elapsedRealtime()
        if (!smoothingEnabled) {
            smoothedRgb = out
            lastSmoothMs = now
            return out
        }
        if (smoothedRgb < 0) {
            smoothedRgb = out
            lastSmoothMs = now
            return out
        }
        val dt = if (lastSmoothMs == 0L) 1.0e9 else (now - lastSmoothMs).toDouble()
        lastSmoothMs = now
        val alpha = (1.0 - exp(-dt / SMOOTH_TAU_MS)).coerceIn(0.05, 1.0)
        val sr = (smoothedRgb shr 16) and 0xFF
        val sg = (smoothedRgb shr 8) and 0xFF
        val sb = smoothedRgb and 0xFF
        val tr = (out shr 16) and 0xFF
        val tg = (out shr 8) and 0xFF
        val tb = out and 0xFF
        val packed = packRgb(
            (sr + (tr - sr) * alpha).roundToInt().coerceIn(0, 255),
            (sg + (tg - sg) * alpha).roundToInt().coerceIn(0, 255),
            (sb + (tb - sb) * alpha).roundToInt().coerceIn(0, 255)
        )
        smoothedRgb = packed
        return packed
    }

    /** 每满 1s 打一条灯色流汇总，用于判断主机下发模式（常亮/动画/闪烁）。 */
    private fun maybeLogWindowLocked(now: Long) {
        if (winStartMs == 0L) winStartMs = now
        val elapsed = now - winStartMs
        if (elapsed < 1000L) return
        LimeLog.info("$TAG: 灯光流 窗=${elapsed}ms 包=$winPackets 黑=$winBlack 变=$winChanges " +
            "发=$winSends 收=$winAccepts 拒=$winRejects 换=$winReplaced " +
            "最新=${rgbHex(lastRgb)} 模式=${brightnessName(brightnessMode)} " +
            "平滑=${if (smoothingEnabled) "on" else "off"}")
        winStartMs = now
        winPackets = 0
        winBlack = 0
        winChanges = 0
        winSends = 0
        winAccepts = 0
        winRejects = 0
        winReplaced = 0
    }

    /** 独立发送线程：把槽里的最新色发出去，主机回调永远不会被 USB 阻塞。 */
    private fun startSender() {
        if (senderThread != null) return
        senderThread = Thread({
            while (!Thread.currentThread().isInterrupted) {
                val target = try {
                    outgoing.poll(KEEPALIVE_MS, TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                }
                if (target == null) continue
                val ok = sendColorFrame(target)
                synchronized(lock) {
                    sentFrames++
                    winSends++
                    if (ok) {
                        acceptedFrames++
                        winAccepts++
                    } else {
                        rejectedFrames++
                        winRejects++
                    }
                }
            }
        }, "RazerChromaSender").apply { isDaemon = true; start() }
    }

    private fun sendColorFrame(out: Int): Boolean {
        if (!attached || connection == null) return false
        val payload = colorFramePayload(out).map { it.toInt() and 0xFF }.toIntArray()
        return sendCommand(ChromaCommand(LOCKED_COMMAND.commandClass,
            LOCKED_COMMAND.commandId, payload))
    }

    /** 构造 Protocol2.5 90B feature report。 */
    private fun buildReport(cmd: ChromaCommand): ByteArray {
        val r = ByteArray(REPORT25_LENGTH)
        transactionId = (transactionId + 1) and 0xFF
        if (transactionId == 0) transactionId = 0x1F
        r[0] = 0                       // status: NEW command
        r[1] = transactionId.toByte()
        // r[2..3] remaining packets = 0, r[4] protocol type = 0
        val payload = cmd.payload
        val len = minOf(payload.size, 80)
        r[5] = len.toByte()
        r[6] = cmd.commandClass.toByte()
        r[7] = cmd.commandId.toByte()
        for (i in 0 until len) r[8 + i] = (payload[i] and 0xFF).toByte()
        var crc = 0
        for (i in 2..87) crc = crc xor (r[i].toInt() and 0xFF)
        r[88] = (crc and 0xFF).toByte()
        return r
    }

    /**
     * 发一条 SetChromaFrame，写完用 GET_REPORT 读回 status（0x02 = 设备已接受）。
     * 通道依次降级：Feature(0x0300) → Output(0x0202)。
     * 响应通道不可读时退化为「传输成功」，不当成设备确认。
     */
    private fun sendCommand(cmd: ChromaCommand): Boolean {
        val conn = connection ?: return false
        if (!attached) return false
        val report = buildReport(cmd)
        val wValues = intArrayOf(SET_REPORT_FEATURE_W_VALUE, SET_REPORT_OUTPUT_W_VALUE)
        var anySent = false
        var responseReadable = false
        for (wValue in wValues) {
            try {
                val ret = conn.controlTransfer(
                    SET_REPORT_BM_REQUEST_TYPE, SET_REPORT_B_REQUEST,
                    wValue, protocolInterfaceId, report, REPORT25_LENGTH, CONTROL_TIMEOUT_MS
                )
                if (ret <= 0) continue
                anySent = true
                Thread.sleep(RESPONSE_DELAY_MS)
                val resp = ByteArray(REPORT25_LENGTH)
                val got = conn.controlTransfer(
                    GET_REPORT_BM_REQUEST_TYPE, GET_REPORT_B_REQUEST,
                    SET_REPORT_FEATURE_W_VALUE, protocolInterfaceId,
                    resp, REPORT25_LENGTH, CONTROL_TIMEOUT_MS
                )
                if (got > 0) {
                    responseReadable = true
                    val status = resp[0].toInt() and 0xFF
                    if (status == 0x02) {
                        if (acceptedFrames <= 3 || acceptedFrames % 50L == 0L) {
                            LimeLog.info("$TAG: 灯效帧 SUCCESS tx=$acceptedFrames " +
                                "wIndex=$protocolInterfaceId txid=${resp[1].toInt() and 0xFF}")
                        }
                        return true
                    }
                    LimeLog.warning("$TAG: 灯效命令被拒 status=$status wIndex=$protocolInterfaceId")
                }
            } catch (e: Exception) {
                LimeLog.warning("$TAG: SET_REPORT(0x${wValue.toString(16)}) 异常: ${e.message}")
            }
        }
        return !responseReadable && anySent
    }

    /** 自定义帧需要周期刷新，否则会被设备自身灯效覆盖。 */
    private fun startKeepalive() {
        if (keepaliveThread != null) return
        keepaliveThread = Thread({
            while (!Thread.currentThread().isInterrupted) {
                try {
                    Thread.sleep(KEEPALIVE_MS)
                    if (!enabled || !attached) continue
                    val target = synchronized(lock) { lastQueuedRgb }
                    if (target > 0) {
                        enqueue(target)
                    } else if (lastRgb != 0) {
                        pushColor(lastRgb, force = true)
                    }
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                } catch (e: Exception) {
                    LimeLog.warning("$TAG: keepalive 异常: ${e.message}")
                }
            }
        }, "RazerChromaKeepalive").apply { isDaemon = true; start() }
    }

    private fun stopKeepalive() {
        keepaliveThread?.interrupt()
        keepaliveThread = null
    }

    /** 设置页状态文本（纯读，不触发 USB 操作）。 */
    fun getStatusText(): String = synchronized(lock) {
        val link = if (attached) "已连接 iface=$protocolInterfaceId" else "未检测到 Protocol2.5 接口"
        "主机${rgbHex(lastRgb)} | $link | " +
            "成功 $acceptedFrames/$sentFrames 帧 | 拒 $rejectedFrames | " +
            "黑包 $blackPacketCount/$hostPacketCount 变 $colorChangeCount | " +
            "模式 ${brightnessName(brightnessMode)} 平滑 ${if (smoothingEnabled) "on" else "off"}"
    }
}
