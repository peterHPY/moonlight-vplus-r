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
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.os.SystemClock
import com.limelight.LimeLog
import com.limelight.nvstream.Ds5HapticsPcmFrame
import java.io.File
import java.util.ArrayDeque
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 雷蛇 Kishi Ultra 0x0E 触感 USB 输出端 —— 从鸿蒙 Moonlight v71 定案链路移植。
 *
 * 与 V+ 自带的 [KishiUsbHapticsSink]（55 AA + 48B PCM + XOR）是**两条不同协议**：
 * 鸿蒙侧 v23~v30 实测 55AA 协议全静音，v71 起彻底删除；本类走已真机验证的
 * 0x0E 20B 包络软件合成链路，是本次「PCM 震动完整移植」的正式输出端。
 *
 * 接口识别（鸿蒙 RazerKishiHaptics.scoreHapticsInterface 真机锁定）：
 *   HID class(0x03)，且同时具备 interrupt IN + OUT 端点，OUT 最大包长 ≥ 20B。
 *   真机上只有 id4「Razer HD Haptics Specifications」(IN 0x85 / OUT 0x05 / 64B) 满足，
 *   因此无需 PID 白名单即可精确定位；刻意避开 id3 Protocol2.5（留给 Chroma 灯效）。
 *
 * 发送：interrupt OUT bulkTransfer 优先，失败时 HID SET_REPORT(0x0202) 兜底；
 *   优先不 claim 接口（避免抢走手柄输入接口），首轮写失败才 claim 后重试。
 *   20ms 帧流由内部线程驱动，效果到期自动发一帧静音收尾。
 *
 * 自愈：连续 10 帧写失败后 detach，并用最近一次成功挂载的设备/连接自动重挂
 *   （带退避 1.5s×次数、上限 12s，最多 8 次），等价于用户「切手柄模式」的恢复动作。
 */
internal class RazerKishiHapticsSink0E(private val manager: UsbManager) {

    companion object {
        private const val TAG = "RazerKishiHaptics0E"
        const val RAZER_VENDOR_ID = 0x1532
        private const val USB_CLASS_HID = 0x03
        private const val REPORT_LENGTH = 20
        private const val ANSWER_LENGTH = 64
        private const val FRAME_MS = 10L              // v10：10 ms 帧流（原 20 ms）
        private const val OUT_TIMEOUT_MS = 100
        private const val IN_TIMEOUT_MS = 6

        private const val SET_REPORT_BM_REQUEST_TYPE = 0x21
        private const val SET_REPORT_B_REQUEST = 0x09
        private const val SET_REPORT_W_VALUE = 0x0202     // Output report, report ID 2

        private const val FAILURE_DETACH_THRESHOLD = 10
        /** 设备枚举后需要稳定窗口（鸿蒙侧经验值：控制器会异步读报告描述符）。 */
        private const val ATTACH_DELAY_MS = 900L
        private const val MAX_REATTACH_ATTEMPTS = 8
        private const val REATTACH_BASE_DELAY_MS = 1500L
        private const val REATTACH_MAX_DELAY_MS = 12000L
        private const val HEARTBEAT_MS = 3000L
        private const val PCM_GAP_WARN_MS = 1500L
        private const val STREAM_STUCK_MS = 1500L
        private const val BULK_READ_TIMEOUT = 3000

        /** 触感接口评分：HID 类 + interrupt IN/OUT 同时存在。 */
        private fun scoreHapticsInterface(iface: UsbInterface): Int {
            if (iface.interfaceClass != USB_CLASS_HID) return -1
            var inMax = 0
            var outMax = 0
            for (i in 0 until iface.endpointCount) {
                val ep = iface.getEndpoint(i)
                if (ep.type != UsbConstants.USB_ENDPOINT_XFER_INT) continue
                if (ep.direction == UsbConstants.USB_DIR_IN) inMax = maxOf(inMax, ep.maxPacketSize)
                else outMax = maxOf(outMax, ep.maxPacketSize)
            }
            if (inMax == 0 || outMax < REPORT_LENGTH) return -1
            var score = 10
            if (outMax >= 64 && inMax >= 64) score += 5
            if (iface.interfaceSubclass == 0 && iface.interfaceProtocol == 0) score += 2
            return score
        }

        /** 找到最佳触感接口 + 端点（按最大包长优先）。 */
        private fun pick(device: UsbDevice): Pair<UsbInterface, Pair<UsbEndpoint, UsbEndpoint?>>? {
            var best: UsbInterface? = null
            var bestScore = 0
            for (i in 0 until device.interfaceCount) {
                val iface = device.getInterface(i)
                val s = scoreHapticsInterface(iface)
                if (s > bestScore) { bestScore = s; best = iface }
            }
            val iface = best ?: return null
            var out: UsbEndpoint? = null
            var inn: UsbEndpoint? = null
            for (i in 0 until iface.endpointCount) {
                val ep = iface.getEndpoint(i)
                if (ep.type != UsbConstants.USB_ENDPOINT_XFER_INT) continue
                if (ep.direction == UsbConstants.USB_DIR_IN) {
                    if (inn == null || ep.maxPacketSize > inn!!.maxPacketSize) inn = ep
                } else {
                    if (out == null || ep.maxPacketSize > out!!.maxPacketSize) out = ep
                }
            }
            val o = out ?: return null
            return iface to (o to inn)
        }
    }

    private val analyzer = Ds5HapticsAnalyzer()
    val renderer = RazerKishiHapticsRenderer()

    /**
     * 自研开源编码器（4 keyframe 帧内包络 + 对数幅度 + FFT 谱峰）。
     * 开启时 PCM 路径走它，旧 analyzer+renderer 队列只在关闭时作为对照保留。
     */
    private val openEncoder = RazerKishiOpenHapticsEncoder()

    /** true = PCM 走自研编码器；false = 退回旧的 4 频带渲染器。 */
    @Volatile var openEncoderEnabled: Boolean = true

    /** 频响标定（v11）：非 null 时固定发这一组帧，忽略 PCM 编码结果。 */
    private data class ManualFrame(val amp: Int, val freqIndex: Int, val durationMs: Int)

    @Volatile private var manualFrame: ManualFrame? = null

    /**
     * v16 原始 PCM 试运行：true 时完全停止向 0x0E 通道写帧，把设备让给上游
     * interface 3 的 55AA 原始 PCM 路由（[KishiUsbHapticsSink]）独占，避免双路打架。
     */
    @Volatile private var outputSuppressed = false

    // v22：55AA 原始 PCM 试音（OEM 客户端 那条路）。0x0E 使用的 HD 触感接口本身就是
    // 64B interrupt OUT，理论上也可能按首字节区分协议（0x02=参数帧 / 0x55=裸 PCM 帧）；
    // 用 150Hz 测试音验证「iface 4 EP 0x05 能不能直接吃 55AA 4kHz 帧」。
    private val rawToneEncoder = KishiPcmEncoder()
    private val rawToneQueue = ArrayDeque<ByteArray>()
    @Volatile private var rawToneUntilMs = 0L
    private var rawToneSent = 0L

    private val lock = Any()
    @Volatile private var device: UsbDevice? = null
    @Volatile private var connection: UsbDeviceConnection? = null
    @Volatile private var iface: UsbInterface? = null
    @Volatile private var outEndpoint: UsbEndpoint? = null
    @Volatile private var inEndpoint: UsbEndpoint? = null
    @Volatile private var claimed = false
    @Volatile private var attached = false
    @Volatile private var running = false
    @Volatile private var worker: Thread? = null

    @Volatile private var consecutiveFailures = 0
    @Volatile private var lastSendOkMs = 0L
    @Volatile private var lastPcmRecvMs = 0L
    @Volatile private var streamingSinceMs = 0L
    // v10：端到端延迟统计——窗口首个 PCM 包到达 → 帧成功写入 USB。
    private val latRing = IntArray(256)
    private var latCount = 0
    private var latHead = 0
    private var lastLatchedFrameAtMs = 0L
    private var answerLogCount = 0
    private var lastAmpLogMs = 0L
    @Volatile private var setReportWarned = false
    private var reattachAttempts = 0
    private val stopping = AtomicBoolean(false)

    // 最近一次成功挂载的设备（自愈重挂用）
    private var lastDevice: UsbDevice? = null

    val isAttached: Boolean get() = attached

    /** 真正写成功过至少一帧才算可用（用于决定是否让 V+ 原生 Kishi route 让路）。 */
    val isOperational: Boolean get() = attached && lastSendOkMs > 0

    /** 设备到达时调用；返回是否成功定位到触感接口。 */
    fun attach(dev: UsbDevice): Boolean {
        if (dev.vendorId != RAZER_VENDOR_ID) return false
        if (!manager.hasPermission(dev)) {
            LimeLog.info("$TAG: 无 USB 权限，跳过触感挂载")
            return false
        }
        val picked = pick(dev)
        if (picked == null) {
            LimeLog.warning("$TAG: 未找到符合 0x0E 特征的触感接口（HID + INT IN/OUT ≥20B）")
            return false
        }
        val (bestIface, eps) = picked
        val conn = manager.openDevice(dev)
        if (conn == null) {
            LimeLog.warning("$TAG: openDevice 失败（USB 权限未授予或设备被占用）")
            return false
        }

        synchronized(lock) {
            device = dev
            lastDevice = dev
            connection = conn
            iface = bestIface
            outEndpoint = eps.first
            inEndpoint = eps.second
            attached = true
            claimed = false
            consecutiveFailures = 0
            reattachAttempts = 0
        }
        LimeLog.info("$TAG: 0x0E 触感接口已定位 iface=${bestIface.id} " +
            "OUT=0x${eps.first.address.toString(16)} IN=${eps.second?.address?.toString(16) ?: "none"}")
        // 挂载时一次性 claim（force=true 会从内核 HID 驱动接管 id4；该接口只承载触感，
        // 不碰输入接口）。之后一律用 interrupt OUT 写帧。
        if (!ensureClaimed()) {
            LimeLog.warning("$TAG: claimInterface 失败，触感帧可能写不出去")
        }
        startWorker()
        // 自检：等设备枚举稳定（鸿蒙侧 ATTACH_DELAY_MS=900 的经验）后给 400ms 满幅震动，
        // 用于区分「链路没跑通」和「主机没发触感」。能感觉到 = 协议/USB 层通了。
        Thread({
            try {
                Thread.sleep(ATTACH_DELAY_MS)
                if (!attached) return@Thread
                renderer.renderRumble(0xFFFF, 0xFFFF, SystemClock.elapsedRealtime())
                LimeLog.info("$TAG: 自检震动 400ms 满幅（若感觉不到说明 0x0E 帧没被设备接受）")
                Thread.sleep(400)
                renderer.renderRumble(0, 0, SystemClock.elapsedRealtime())
                Thread.sleep(120)
                LimeLog.info("$TAG: 自检结束 写成功=${lastSendOkMs > 0} 报告样本=" + buildSampleHex())
            } catch (_: InterruptedException) {
            }
        }, "RazerKishi0E-SelfTest").apply { isDaemon = true; start() }
        return true
    }

    /** 采样一帧满幅报告的十六进制，便于对照鸿蒙侧抓包。 */
    private fun buildSampleHex(): String =
        renderer.sampleFullReport().joinToString("") { b ->
            ((b.toInt() and 0xFF).toString(16)).padStart(2, '0')
        }

    /** 提交一包主机原始 PCM；累计满 20ms 后编码成 0x0E 报告。 */
    fun submit(frame: Ds5HapticsPcmFrame) {
        if (!attached) return
        // 频响标定期间由标定器独占帧流：主机 PCM 直接丢弃，避免标定波形被真实内容污染。
        if (manualFrame != null) return
        val flags = frame.flags.toInt() and 0xFF
        val streamEnd = 0x02
        val discontinuity = 0x04
        if (flags and (streamEnd or discontinuity) != 0) {
            analyzer.resetStream()
            openEncoder.reset()
            if (!openEncoderEnabled) {
                renderer.renderPcmFrame(
                    Ds5HapticsAnalyzer.Features.silentFrame(frame.controllerNumber,
                        frame.flags, frame.presentationTimeUs), SystemClock.elapsedRealtime())
            }
            return
        }
        val now = SystemClock.elapsedRealtime()
        if (openEncoderEnabled) {
            openEncoder.submit(frame)
            lastPcmRecvMs = now
            return
        }
        val f = analyzer.submit(frame) ?: return
        lastPcmRecvMs = now
        renderer.renderPcmFrame(f, now)
    }

    /** 用户强度同步到两条 PCM 路径（旧渲染器 + 自研编码器）。 */
    fun setHapticsStrength(percent: Int) {
        val v = percent.coerceIn(0, 100)
        renderer.strength = v
        openEncoder.strength = v
    }

    /**
     * 频响标定：以固定幅度、固定频点持续发帧（每 10 ms 一帧），直到 [clearManualFrame]。
     * 标定期间主机的 PCM / rumble 帧都不参与输出。
     */
    fun setManualFrame(amp: Int, freqIndex: Int, durationMs: Int = 10) {
        manualFrame = ManualFrame(
            amp.coerceIn(0, 63),
            freqIndex.coerceIn(0, 127),
            durationMs.coerceIn(1, 127)
        )
    }

    /** 退出频响标定，恢复 PCM → 0x0E 正常渲染。 */
    fun clearManualFrame() {
        manualFrame = null
    }

    /** 标定是否仍在独占帧流。 */
    fun isManualFrameActive(): Boolean = manualFrame != null

    /**
     * v16 原始 PCM 试运行开关：true 时 0x0E 通道停止写帧，把设备让给
     * 上游 interface 3 的 55AA 原始 PCM 路由；false 恢复正常 0x0E 输出。
     */
    fun setOutputSuppressed(suppressed: Boolean) {
        outputSuppressed = suppressed
        LimeLog.info("$TAG: 0x0E 输出${if (suppressed) "已抑制（让路 55AA 原始 PCM）" else "已恢复"}")
    }

    /** 是否处于 0x0E 抑制状态（调试/日志用）。 */
    fun isOutputSuppressed(): Boolean = outputSuppressed

    /** v22 探针：从 0x0E 的 HD 触感端点（iface 4 / EP 0x05，64B）发 55AA 4kHz 原始 PCM 测试音。 */
    fun startRawToneTest(durationMs: Int = 8000) {
        val ep = outEndpoint
        if (ep == null) {
            LimeLog.warning("$TAG: 55AA 原始测试音失败：触感端点未就绪")
            return
        }
        synchronized(rawToneQueue) { rawToneQueue.clear() }
        rawToneSent = 0L
        rawToneUntilMs = SystemClock.elapsedRealtime() + durationMs
        LimeLog.info("$TAG: 55AA 原始 PCM 测试音开始 ${durationMs}ms iface=${iface?.id} ep=0x%02x".format(ep.address))
    }

    /**
     * 生成并发送一帧 55AA 4kHz 原始 PCM。每帧 = 12 stereo 采样（3ms），
     * 与 OEM 客户端 的 64B 帧一致；测试音固定 150Hz（HD 触感最容易听/摸到的频率）。
     */
    private fun pumpRawTone() {
        val conn = connection ?: return
        val ep = outEndpoint ?: return
        val now = SystemClock.elapsedRealtime()
        val pcm = ByteArray(48)
        for (i in 0 until 12) {
            val phase = 2.0 * Math.PI * 150.0 * (((now * 4L + i) % 4000L).toDouble()) / 4000.0
            val value = (Math.sin(phase) * 12000.0).toInt()
            pcm[i * 4] = value.toByte()
            pcm[i * 4 + 1] = (value shr 8).toByte()
            pcm[i * 4 + 2] = value.toByte()
            pcm[i * 4 + 3] = (value shr 8).toByte()
        }
        rawToneEncoder.encode(Ds5HapticsPcmFrame(0, 0, 0, 0, 4000, 12, 2, 16, pcm)) {
            synchronized(rawToneQueue) { rawToneQueue.addLast(it) }
        }
        val frame = synchronized(rawToneQueue) { rawToneQueue.pollFirst() } ?: return
        val sent = conn.bulkTransfer(ep, frame, frame.size, OUT_TIMEOUT_MS)
        if (sent == frame.size) {
            rawToneSent++
            if (rawToneSent == 1L || rawToneSent % 200L == 0L) {
                LimeLog.info("$TAG: 55AA 原始帧已发 $rawToneSent 包（64B/4kHz 150Hz）")
            }
        } else {
            LimeLog.warning("$TAG: 55AA 原始帧发送失败 ret=$sent")
        }
    }

    /** 频点索引 → 名义振动频率（频响标定日志用）。 */
    fun indexToHz(index: Int): Double = openEncoder.indexToHz(index)

    /**
     * 频率响应校正（v12）开关：开着时 [RazerKishiOpenHapticsEncoder] 的 EQ 表
     * 使用真机标定曲线；关掉即回到标定前的平坦处理，方便 adb 广播做实时 A/B。
     */
    fun setEqEnabled(enabled: Boolean): Boolean {
        openEncoder.eqEnabled = enabled
        LimeLog.info("$TAG: 频响校正 EQ ${if (enabled) "开启" else "关闭"}")
        return enabled
    }

    /** 当前频响校正是否开启。 */
    fun isEqEnabled(): Boolean = openEncoder.eqEnabled

    /** v25 设备频响补偿开关（用实测器件反曲线修平 47 Hz 谐振）。 */
    fun setDeviceEqEnabled(enabled: Boolean): Boolean {
        openEncoder.deviceEqEnabled = enabled
        LimeLog.info("$TAG: 设备频响补偿 ${if (enabled) "开启" else "关闭"}")
        return enabled
    }

    /** 当前设备频响补偿是否开启。 */
    fun isDeviceEqEnabled(): Boolean = openEncoder.deviceEqEnabled

    /** v34 DS5 目标模式：按实测 DS5/Kishi 频响差异曲线补偿，把输出形状拉向 DS5。 */
    fun setDs5Target(enabled: Boolean): Boolean {
        openEncoder.ds5TargetMode = enabled
        LimeLog.info("$TAG: DS5 目标模式 ${if (enabled) "开启" else "关闭"}")
        return enabled
    }

    /** 当前 DS5 目标模式是否开启。 */
    fun isDs5Target(): Boolean = openEncoder.ds5TargetMode

    /** v36 落地（impact）补偿开关：冲击时临时放松 46.9 Hz 衰减。 */
    fun setImpactBoost(enabled: Boolean): Boolean {
        openEncoder.impactBoostEnabled = enabled
        LimeLog.info("$TAG: 落地补偿 ${if (enabled) "开启" else "关闭"}")
        return enabled
    }

    /** 当前落地补偿是否开启。 */
    fun isImpactBoost(): Boolean = openEncoder.impactBoostEnabled

    /** v46：冲击宽带化（冲击帧奇数 keyframe 换 2 倍频），默认开。 */
    fun setImpactWideband(enabled: Boolean): Boolean {
        val enc = openEncoder ?: return false
        enc.impactWideband = enabled
        LimeLog.info("RazerKishiHaptics0E: 冲击宽带化 ${if (enabled) "开启" else "关闭"}")
        return true
    }

    fun isImpactWideband(): Boolean = openEncoder?.impactWideband == true

    /** v64：官方数学路径开关（A/B 用；关闭即回 v63 旧链）。 */
    fun setOfficialMathEnabled(enabled: Boolean): Boolean {
        val enc = openEncoder ?: return false
        enc.officialMathEnabled = enabled
        LimeLog.info("RazerKishiHaptics0E: 官方数学 ${if (enabled) "开启" else "关闭（回 v63 旧链）"}")
        return true
    }

    fun isOfficialMathEnabled(): Boolean = openEncoder?.officialMathEnabled == true

    /** v64.3：官方数学路径上的 DS5 目标补偿开关（A/B 用）。 */
    /** v65：DS5 补偿表版本切换（1=旧表，2=2026-11-28 重新标定表）。 */
    fun setCompTableVersion(version: Int): Boolean {
        val enc = openEncoder ?: return false
        enc.compTableVersion = version.coerceIn(1, 7)
        LimeLog.info("RazerKishiHaptics0E: DS5 补偿表 = v" + enc.compTableVersion)
        return true
    }

    fun getCompTableVersion(): Int = openEncoder?.compTableVersion ?: 1

    fun setOfficialDeviceCompEnabled(enabled: Boolean): Boolean {
        val enc = openEncoder ?: return false
        enc.officialDeviceCompEnabled = enabled
        LimeLog.info("RazerKishiHaptics0E: 官方数学 DS5 补偿 ${if (enabled) "开启" else "关闭"}")
        return true
    }

    fun isOfficialDeviceCompEnabled(): Boolean = openEncoder?.officialDeviceCompEnabled == true

    /** v64.4：官方路径帧长时间字段切换（10 = ms 解释，40 = 0.25 ms 解释）。 */
    fun setOfficialFrameTimeUnits(units: Int): Boolean {
        val enc = openEncoder ?: return false
        enc.frameTimeUnits = units
        LimeLog.info("RazerKishiHaptics0E: 官方帧长时间字段 = $units")
        return true
    }

    /** v59：持续低频谐波增强开关（A/B 用）。 */
    fun setHarmonicEnabled(enabled: Boolean): Boolean {
        val enc = openEncoder ?: return false
        enc.harmonicEnabled = enabled
        LimeLog.info("RazerKishiHaptics0E: 低频谐波 ${if (enabled) "开启" else "关闭"}")
        return true
    }

    fun isHarmonicEnabled(): Boolean = openEncoder?.harmonicEnabled == true

    /** v26 A/B：幅度映射切回 dB 域均匀映射（v2 手感）。 */
    fun setAmpDbLaw(enabled: Boolean): Boolean {
        openEncoder.ampDbLaw = enabled
        LimeLog.info("$TAG: 幅度映射 ${if (enabled) "dB 域（v2 手感）" else "官方线性 RMS"}")
        return enabled
    }

    /** 当前幅度映射是否为 dB 域。 */
    fun isAmpDbLaw(): Boolean = openEncoder.ampDbLaw

    /** v26 A/B：0x0E 瞬态槽开关（Transients=2 位布局真机未验证）。 */
    fun setTransientsEnabled(enabled: Boolean): Boolean {
        openEncoder.transientsEnabled = enabled
        LimeLog.info("$TAG: 瞬态槽 ${if (enabled) "开启" else "关闭"}")
        return enabled
    }

    /** 当前瞬态槽是否开启。 */
    fun isTransientsEnabled(): Boolean = openEncoder.transientsEnabled

    /** v27 A/B：每 keyframe 独立频率（帧内频率滑动/纹理）。 */
    fun setSubwindowFrequency(enabled: Boolean): Boolean {
        openEncoder.subwindowFrequency = enabled
        LimeLog.info("$TAG: 每 keyframe 独立频率 ${if (enabled) "开启" else "关闭"}")
        return enabled
    }

    /** 当前是否每 keyframe 独立频率。 */
    fun isSubwindowFrequency(): Boolean = openEncoder.subwindowFrequency

    /** v28：动态范围扩展（冲击强调）开关。 */
    fun setDrxEnabled(enabled: Boolean): Boolean {
        openEncoder.drxEnabled = enabled
        LimeLog.info("$TAG: 冲击强调 DRX ${if (enabled) "开启" else "关闭"}")
        return enabled
    }

    /** 当前是否开启动态范围扩展。 */
    fun isDrxEnabled(): Boolean = openEncoder.drxEnabled

    /** v29：连续性模式（幅度快起慢落 + 频率滞回）。 */
    fun setContinuityEnabled(enabled: Boolean): Boolean {
        openEncoder.continuityEnabled = enabled
        LimeLog.info("$TAG: 连续性模式 ${if (enabled) "开启" else "关闭"}")
        return enabled
    }

    fun isContinuityEnabled(): Boolean = openEncoder.continuityEnabled

    /** v30：设备逆模型编码（默认关闭）。 */
    fun setInverseEncoding(enabled: Boolean): Boolean {
        openEncoder.inverseEncoding = enabled
        LimeLog.info("$TAG: 设备逆模型编码 ${if (enabled) "开启" else "关闭"}")
        return enabled
    }

    fun isInverseEncoding(): Boolean = openEncoder.inverseEncoding

    // ---- v24 调参：触感 PCM 落盘（WAV），仅调试用 ----

    /** 开始录制主机送来的触感 PCM（48 kHz / 16 bit / stereo WAV）。 */
    fun startPcmDump(file: File, maxSeconds: Int = 30): Boolean =
        openEncoder.startPcmDump(file, maxSeconds)

    /** 停止录制并返回文件路径；没有录制时返回 null。 */
    fun stopPcmDump(): String? = openEncoder.stopPcmDump()

    /** 普通 rumble 也走同一 0x0E 通道（与鸿蒙三路混合的兜底一致）。 */
    fun submitRumble(lowFreqMotor: Int, highFreqMotor: Int) {
        if (!attached) return
        renderer.renderRumble(lowFreqMotor, highFreqMotor, SystemClock.elapsedRealtime())
    }

    /** 记录一帧端到端延迟（毫秒）：窗口首个 PCM 到达 → 写入 USB 成功。 */
    private fun recordLatency(ms: Int) {
        if (ms < 0 || ms > 2000) return
        synchronized(latRing) {
            latRing[latHead] = ms
            latHead = (latHead + 1) % latRing.size
            if (latCount < latRing.size) latCount++
        }
    }

    /** 心跳日志用的 p50/p95 摘要。 */
    private fun latencySummary(): String {
        val copy: IntArray
        synchronized(latRing) {
            if (latCount == 0) return "lat n=0"
            copy = IntArray(latCount)
            for (i in 0 until latCount) {
                copy[i] = latRing[(latHead - latCount + i + latRing.size) % latRing.size]
            }
        }
        copy.sort()
        val p50 = copy[((copy.size - 1) * 0.50).toInt()]
        val p95 = copy[((copy.size - 1) * 0.95).toInt()]
        return "lat p50=${p50}ms p95=${p95}ms n=${copy.size}"
    }

    private fun startWorker() {
        if (worker != null) return
        stopping.set(false)
        running = true
        worker = Thread({
            var lastHeartbeat = 0L
            while (!stopping.get() && running) {
                val t0 = SystemClock.elapsedRealtime()
                try {
                    val now = SystemClock.elapsedRealtime()
                    // v22 探针：55AA 原始 PCM 测试音期间独占帧流（不写 0x0E），
                    // 每个 3ms 发一帧 64B/4kHz，直接用 bulkTransfer 走 EP 0x05。
                    if (rawToneUntilMs > 0L) {
                        if (now >= rawToneUntilMs) {
                            rawToneUntilMs = 0L
                            LimeLog.info("$TAG: 55AA 原始 PCM 测试音结束 sent=$rawToneSent")
                        } else {
                            pumpRawTone()
                            val elapsed = SystemClock.elapsedRealtime() - t0
                            if (elapsed < 3) {
                                try {
                                    Thread.sleep(3 - elapsed)
                                } catch (_: InterruptedException) {
                                }
                            }
                            continue
                        }
                    }
                    // 先记下取帧前的序号：这样即使编码刚好发生在 render 之后，
                    // 下一轮也能立刻拿到，不会白等满一个 tick。
                    val seqBefore = if (openEncoderEnabled) openEncoder.frameSeqSnapshot() else 0L
                    // 频响标定期间不消费编码器输出（标定器独占帧流）。
                    // v16：55AA 原始 PCM 试运行期间同样不写 0x0E，把设备让给上游路由。
                    val suppressed = outputSuppressed
                    val manual = if (suppressed) null else manualFrame
                    val openReport = if (!suppressed && manual == null && openEncoderEnabled) openEncoder.render(now) else null
                    val active = !suppressed && (manual != null || openReport != null || now < renderer.effectUntilMs)
                    if (active) {
                        // A1：全静音帧不下发（buildReport 返回 null）。帧自带 duration，
                        // 设备播完后自己收尾，比恒定 50 帧/秒狂发静音帧更接近官方语义。
                        val report = when {
                            manual != null -> openEncoder.buildSweepReport(
                                manual.amp, manual.freqIndex, manual.durationMs)
                            openReport != null -> openReport
                            else -> renderer.buildReport()
                        }
                        if (report == null) {
                            streamingSinceMs = 0L
                        } else if (writeReport(report)) {
                            val wroteAt = SystemClock.elapsedRealtime()
                            lastSendOkMs = wroteAt
                            consecutiveFailures = 0
                            if (streamingSinceMs == 0L) streamingSinceMs = wroteAt
                            if (openReport != null) {
                                // 只对“新编码出来”的帧记延迟（静音填充帧不记）。
                                val frameAt = openEncoder.lastFrameAtMs
                                if (frameAt > 0 && frameAt != lastLatchedFrameAtMs) {
                                    lastLatchedFrameAtMs = frameAt
                                    recordLatency((wroteAt - openEncoder.lastFrameWindowStartMs).toInt())
                                }
                            }
                            if (manual != null) {
                                // 标定帧：只打节流的索引/频率日志，便于和加速度计记录对齐。
                                if (wroteAt - lastAmpLogMs > 400) {
                                    lastAmpLogMs = wroteAt
                                    LimeLog.info("$TAG: 标定帧 amp=${manual.amp}/${manual.amp} " +
                                        "idx=${manual.freqIndex} hz=${openEncoder.indexToHz(manual.freqIndex).toInt()}Hz " +
                                        "dur=${manual.durationMs}ms len=${report.size}")
                                }
                            }
                            // 注意：不要读 openEncoder.lastReportLow/High——USB 线程写帧期间
                            // PCM 线程可能已经编码出下一帧，日志会错位。直接从实际写出的
                            // 报文里解码幅度，日志才和 hex 严格对应。
                            val low: Int
                            val high: Int
                            if (openReport != null) {
                                val frameAmps = decodeReportAmps(report)
                                low = maxOf(frameAmps[0], frameAmps[1], frameAmps[2], frameAmps[3])
                                high = maxOf(frameAmps[4], frameAmps[5], frameAmps[6], frameAmps[7])
                            } else {
                                low = renderer.currentLow
                                high = renderer.currentHigh
                            }
                            if (wroteAt - lastAmpLogMs > 400 && (low > 0 || high > 0)) {
                                lastAmpLogMs = wroteAt
                                LimeLog.info("$TAG: 写帧 amp=$low/$high " +
                                    (if (openReport != null) "enc=open in=${openEncoder.lastInputDbLow.toInt()}/${openEncoder.lastInputDbHigh.toInt()}dB " +
                                        "mute=${openEncoder.lastMusicAttenDb.toInt()}dB " +
                                        "amb=${openEncoder.lastAmbientAttenDb.toInt()}dB " +
                                        "dur=${openEncoder.lastDurationMs}ms gap=${openEncoder.lastGapMs}ms " +
                                        "lat=${(wroteAt - openEncoder.lastFrameWindowStartMs)}ms " +
                                        "f=${openEncoder.lastFrequencyHz.toInt()}Hz " +
                                        "peak=${openEncoder.lastPeakHz.toInt()}Hz " +
                                        "band=${openEncoder.lastBand} tr=${openEncoder.lastTransientCount} "
                                    else "enc=legacy ") +
                                    "len=${report.size} hex=" + report.joinToString("") { b ->
                                        ((b.toInt() and 0xFF).toString(16)).padStart(2, '0')
                                    })
                            }
                        } else {
                            consecutiveFailures++
                        }
                    } else if (streamingSinceMs != 0L) {
                        // 效果到期不再补发静音帧：最后一帧的 duration 到期后设备自然停。
                        streamingSinceMs = 0L
                    }

                    // v67 心跳：完全静默时也能看出断在哪一层
                    if (now - lastHeartbeat >= HEARTBEAT_MS) {
                        lastHeartbeat = now
                        val pcmAge = if (lastPcmRecvMs > 0) now - lastPcmRecvMs else -1
                        LimeLog.info("$TAG: 心跳 attached=$attached failures=$consecutiveFailures " +
                            "距上帧PCM=${pcmAge}ms 距上次写成功=${if (lastSendOkMs > 0) now - lastSendOkMs else -1}ms " +
                            latencySummary())
                    }
                    if (manual == null && lastPcmRecvMs > 0 && now - lastPcmRecvMs > PCM_GAP_WARN_MS && active) {
                        LimeLog.warning("$TAG: PCM 疑似断流 ${now - lastPcmRecvMs}ms")
                        lastPcmRecvMs = 0
                    }

                    if (consecutiveFailures >= FAILURE_DETACH_THRESHOLD) {
                        LimeLog.warning("$TAG: 触感帧连续发送失败，释放接口并自愈重挂（claim 可能被 USB 复位回收）")
                        detachForFailure()
                        break
                    }

                    // v10 事件驱动：新帧编码完会立刻唤醒，取代固定 sleep。
                    val elapsed = SystemClock.elapsedRealtime() - t0
                    val waitMs = (FRAME_MS - elapsed).coerceAtLeast(1L)
                    if (openEncoderEnabled) {
                        openEncoder.awaitFrame(seqBefore, waitMs)
                    } else if (waitMs > 0) {
                        try { Thread.sleep(waitMs) } catch (_: InterruptedException) { break }
                    }
                } catch (e: Exception) {
                    LimeLog.warning("$TAG: 帧循环异常: ${e.message}")
                    try { Thread.sleep(FRAME_MS) } catch (_: InterruptedException) { break }
                }
            }
            running = false
            worker = null
        }, "RazerKishi0E").apply { isDaemon = true; start() }
    }

    /** 发送一帧：只用 interrupt OUT。SET_REPORT 属于「设置类命令」，
     *  鸿蒙侧实测会让设备停止播放帧直到重新插拔，因此只在彻底写不出去时兜底一次。 */
    private fun writeReport(report: ByteArray): Boolean {
        if (tryBulk(report)) return true
        if (trySetReport(report)) {
            if (!setReportWarned) {
                setReportWarned = true
                LimeLog.warning("$TAG: interrupt-OUT 失败，仅此一次改用 SET_REPORT 兜底")
            }
            return true
        }
        return false
    }

    private fun trySetReport(report: ByteArray): Boolean {
        val conn = connection ?: return false
        return try {
            val ret = conn.controlTransfer(
                SET_REPORT_BM_REQUEST_TYPE, SET_REPORT_B_REQUEST,
                SET_REPORT_W_VALUE, iface?.id ?: 0,
                report, report.size, OUT_TIMEOUT_MS
            )
            ret > 0
        } catch (e: Exception) {
            LimeLog.warning("$TAG: SET_REPORT 异常: ${e.message}")
            false
        }
    }

    private fun tryBulk(report: ByteArray): Boolean {
        val conn = connection ?: return false
        val ep = outEndpoint ?: return false
        return try {
            // 设备 OUT 端点是 64B；鸿蒙侧实测直接发 20B 报告即可（64B 裸 PCM 帧会被丢弃）
            val written = conn.bulkTransfer(ep, report, report.size, OUT_TIMEOUT_MS)
            if (written > 0) {
                readAnswer(conn)
                true
            } else {
                false
            }
        } catch (e: Exception) {
            LimeLog.warning("$TAG: interrupt-OUT 异常: ${e.message}")
            false
        }
    }

    /** 设备对每帧都有回答；读出来做链路诊断（前几帧打印，便于对照鸿蒙侧）。 */
    private fun readAnswer(conn: UsbDeviceConnection) {
        val ep = inEndpoint ?: return
        try {
            val answer = ByteArray(ANSWER_LENGTH)
            val n = conn.bulkTransfer(ep, answer, answer.size, IN_TIMEOUT_MS)
            if (n > 0 && answerLogCount < 5) {
                answerLogCount++
                LimeLog.info("$TAG: 设备应答#$answerLogCount=" +
                    answer.take(n).joinToString("") { b ->
                        ((b.toInt() and 0xFF).toString(16)).padStart(2, '0')
                    })
            }
        } catch (_: Exception) { /* 无应答或超时：不影响 OUT 结果 */ }
    }

    /** 内核 HID 驱动占用接口时，才 claim（会与手柄输入接口共存）。 */
    private fun ensureClaimed(): Boolean {
        val conn = connection ?: return false
        val i = iface ?: return false
        return try {
            val ok = conn.claimInterface(i, true)
            if (ok) claimed = true
            ok
        } catch (e: Exception) {
            LimeLog.warning("$TAG: claimInterface 失败: ${e.message}")
            false
        }
    }

    /**
     * 失败后自动重挂：等价于用户手动「切手柄模式」触发的物理重枚举，
     * 但自动完成。带退避与次数上限防死循环；设备真拔出时 detach() 会清掉重挂。
     */
    private fun detachForFailure() {
        val dev = lastDevice
        detachInternal()
        if (dev == null || reattachAttempts >= MAX_REATTACH_ATTEMPTS) return
        reattachAttempts++
        val delay = minOf(REATTACH_BASE_DELAY_MS * reattachAttempts, REATTACH_MAX_DELAY_MS)
        Thread({
            try {
                Thread.sleep(delay)
                if (attached || stopping.get()) return@Thread
                if (attach(dev)) {
                    LimeLog.info("$TAG: 触感自愈重挂成功（第 $reattachAttempts 次）")
                } else {
                    LimeLog.warning("$TAG: 触感自愈重挂未成功（第 $reattachAttempts 次）")
                }
            } catch (_: InterruptedException) { }
        }, "RazerKishi0E-Reattach").apply { isDaemon = true; start() }
    }

    private fun detachInternal() {
        running = false
        stopping.set(true)
        worker?.interrupt()
        worker = null
        val conn = connection
        val i = iface
        if (claimed && conn != null && i != null) {
            try {
                // 释放前发一帧全零，避免手柄停在震动状态
                conn.bulkTransfer(outEndpoint, renderer.silenceReport(),
                    RazerKishiHapticsRenderer.REPORT_LENGTH, OUT_TIMEOUT_MS)
            } catch (_: Exception) { }
            try { conn.releaseInterface(i) } catch (_: Exception) { }
        }
        // 不关闭 connection：它是独立 openDevice 得到的，关闭会干扰其他组件
        synchronized(lock) {
            connection = null
            iface = null
            outEndpoint = null
            inEndpoint = null
            attached = false
            claimed = false
        }
        analyzer.resetStream()
        openEncoder.reset()
    }

    fun detach() {
        synchronized(lock) { lastDevice = null }
        detachInternal()
    }
}

/**
 * 从 50 bit 报文里按 MSB-first 读位（0x0E 位流与官方设备报告同序）。
 * 只用于日志解码，出错时返回 0，不影响发送路径。
 */
private fun readReportBits(report: ByteArray, startBit: Int, count: Int): Int {
    var value = 0
    for (i in 0 until count) {
        val bitPos = startBit + i
        val byteIndex = bitPos ushr 3
        if (byteIndex >= report.size) return value shl (count - i)
        val bit = (report[byteIndex].toInt() ushr (7 - (bitPos and 7))) and 1
        value = (value shl 1) or bit
    }
    return value
}

/**
 * 解码实际写出的 0x0E 帧的 8 个 keyframe 幅度（前 4 个 = 左声道，后 4 个 = 右声道）。
 * 用于把日志和 hex 对齐（避免读 openEncoder 的易变字段造成错位）。
 */
private fun decodeReportAmps(report: ByteArray): IntArray {
    val amps = IntArray(8)
    var pos = 5 * 8 + 7 // 跳过 5 字节报告头 + 7 bit duration
    var idx = 0
    repeat(2) {
        pos += 1 // band present 位
        repeat(4) {
            amps[idx++] = readReportBits(report, pos, 6)
            pos += 13 // 6 bit amp + 7 bit freq
        }
        pos += 2 // 2 个 transient present 位
    }
    return amps
}
