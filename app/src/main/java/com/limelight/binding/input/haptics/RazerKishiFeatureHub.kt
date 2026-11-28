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

import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import com.limelight.LimeLog
import com.limelight.nvstream.Ds5HapticsPcmFrame

/**
 * 雷蛇 Kishi Ultra 功能接入枢纽 —— 本次从鸿蒙 Moonlight 移植的三块能力的统一入口。
 *
 * 收口内容：
 *  ① PCM 震动（完整 0x0E 软件合成链路）：Ds5HapticsAnalyzer →
 *     RazerKishiHapticsRenderer → RazerKishiHapticsSink0E（20B 包络 / OUT 0x05）。
 *  ② DS5 灯光同步：RazerKishiChroma（0x0F/0x03 SetChromaFrame / SET_REPORT 0x300）。
 *  ③ 雷蛇 HID 设备生命周期：attach/detach 由 UsbDriverService 驱动；
 *     手柄输入仍由 V+ 既有 UsbDriverService / ControllerHandler 体系处理
 *     （Android 侧 Kishi 走标准 InputDevice + USB 驱动，无需照搬鸿蒙 ArkTS 解析器）。
 *
 * 与 V+ 原有 [KishiUsbHapticsSink]（55 AA 协议）的关系：
 *  0x0E 是本次移植的正式链路（鸿蒙 v71 真机定案），55 AA 协议在鸿蒙侧
 *  v23~v30 实测全静音、已作废。因此 hub 接管后，V+ 原有 Kishi waveform route
 *  应让路（见 UsbDriverService.discoverWaveformRoutes 的 0x0E 让路闸门），
 *  避免两个 sink 抢同一个 USB 接口导致输入/触感异常。
 *
 * 线程：所有入口都可能来自 common-c 回调线程 / USB 广播主线程，
 * 内部只做轻量转发，USB 写操作在 sink 自己的线程里串行执行。
 */
class RazerKishiFeatureHub private constructor() {

    companion object {
        private const val TAG = "RazerKishiHub"

        @Volatile private var instance: RazerKishiFeatureHub? = null
        fun getInstance(): RazerKishiFeatureHub = instance ?: synchronized(this) {
            instance ?: RazerKishiFeatureHub().also { instance = it }
        }

        /** 雷蛇 Kishi Ultra 系列 VID/PID（与 HapticBackendRegistry 一致）。 */
        fun isRazerKishi(device: UsbDevice): Boolean =
            device.vendorId == RazerKishiHapticsSink0E.RAZER_VENDOR_ID &&
                setOf(0x0719, 0x071a, 0x0721, 0x0724).contains(device.productId)
    }

    /** 0x0E 触感链路开关（默认开：这是本次移植的正式链路）。 */
    @Volatile var hapticsEnabled: Boolean = true

    /**
     * 是否消费主机下发的 DS5 PCM 高清触觉。关掉只是退回「基础 rumble 震动」
     *（0x0E 仍然发帧，否则雷蛇手柄会一点震动都没有——它没有 Android 振动通道）。
     */
    @Volatile var pcmHapticsEnabled: Boolean = true
    /** DS5 灯光同步开关（默认关，由设置页开启后接管雷蛇原灯效）。 */
    @Volatile private var chromaOn: Boolean = false
    val chromaEnabled: Boolean get() = chromaOn

    @Volatile private var sink: RazerKishiHapticsSink0E? = null
    @Volatile private var attachedDevice: String? = null
    private val chroma = RazerKishiChroma.getInstance()

    /** DS5 游戏 → 触控模式自动切换器（休眠时无开销，由 Game 绑定 sink）。 */

    /** 是否已有雷蛇设备被 0x0E 链路接管（供 V+ 原 Kishi route 让路判断）。
     *  只有「已经成功写出过帧」才算接管，否则让 V+ 原生 Kishi route 继续兜底。 */
    fun isKishiHapticsTakenOver(): Boolean = hapticsEnabled && sink?.isOperational == true

    /**
     * 0x0E sink 是否已经挂上（已 claim USB 接口、正在收帧，但可能还没写出第一帧）。
     * 上游 55AA 波形路由在真机 Ultra 上必然建 sink 失败（它假设 interface 3，
     * 实际 HD 触感在 interface 4），所以只要 0x0E 已接管成功，就该立刻让它让路，
     * 不必等 [isKishiHapticsTakenOver] 的“首帧成功”条件——否则授权/首帧之间
     * 会先建出一条必然失败的路由，卡片会一直显示“波形输出失败”。
     */
    fun hasAttachedSink(): Boolean = hapticsEnabled && sink != null

    /** 频响标定/诊断用：当前已接管的 0x0E 输出端（未接管时为 null）。 */
    internal fun debugSink(): RazerKishiHapticsSink0E? = sink

    /**
     * v16：原始 PCM 试运行（OEM 客户端 路线）。开着时：
     *  ① 上游 interface 3 的 55AA Kishi 波形路由不再让路，允许它建 sink 并接收主机 PCM；
     *  ② 0x0E 通道停止写帧，避免两条链路同时驱动同一组执行器。
     * 关闭后恢复“0x0E 优先 + 上游 55AA 让路”的默认行为。
     */
    @Volatile private var upstreamWaveformTrial = false

    fun setUpstreamWaveformTrial(enabled: Boolean) {
        upstreamWaveformTrial = enabled
        sink?.setOutputSuppressed(enabled)
    }

    fun isUpstreamWaveformTrial(): Boolean = upstreamWaveformTrial

    /**
     * 雷蛇设备在场但没有接管 0x0E（用户关了开关 / 链路未就绪）。此时必须让
     * Android 的普通震动（InputDevice vibrator）兜底，否则会一点震动都没有。
     */
    @Volatile var needsAndroidRumbleFallback: Boolean = false
        private set

    fun setAndroidRumbleFallback(needed: Boolean) {
        needsAndroidRumbleFallback = needed
    }

    /**
     * 设备到达：由 UsbDriverService.handleUsbDeviceState() 调用。
     * 返回 true 表示该雷蛇设备已由本 hub 接管触感链路。
     */
    fun attach(manager: UsbManager, device: UsbDevice): Boolean {
        if (!isRazerKishi(device)) return false
        if (sink?.isAttached == true && attachedDevice == device.deviceName) return true
        detach()

        var tookOver = false
        if (hapticsEnabled) {
            val s = RazerKishiHapticsSink0E(manager)
            tookOver = s.attach(device)
            if (tookOver) {
                sink = s
                s.renderer.plainRumble = !pcmHapticsEnabled
                s.openEncoderEnabled = true
                needsAndroidRumbleFallback = false
                LimeLog.info("$TAG: 0x0E PCM 震动链路已接管 ${device.deviceName}（自研开源编码器）")
            } else {
                LimeLog.warning("$TAG: 0x0E 触感接口未定位到，PCM 震动不可用")
            }
        }
        // Chroma 灯效：用独立 connection，避免与 0x0E sink 争抢 pipe
        runCatching {
            val conn = manager.openDevice(device)
            if (conn != null) chroma.attach(conn, device)
        }.onFailure { LimeLog.warning("$TAG: Chroma attach 失败: ${it.message}") }
        chroma.setEnabled(chromaEnabled)

        attachedDevice = device.deviceName
        return tookOver
    }

    fun detach() {
        sink?.detach()
        sink = null
        chroma.detach()
        attachedDevice = null
    }

    /** 主机原始 PCM 帧（来自 ControllerHandler.handleDs5HapticsPcm）。 */
    fun onPcmFrame(frame: Ds5HapticsPcmFrame) {
        if (!pcmHapticsEnabled) return
        sink?.submit(frame)
    }


    /** 普通 rumble 双马达（0..65535），走同一 0x0E 通道兜底。 */
    fun onRumble(lowFreqMotor: Int, highFreqMotor: Int) {
        if (!hapticsEnabled) return
        sink?.submitRumble(lowFreqMotor, highFreqMotor)
    }

    /** 主机 0x5502 灯色（来自 ControllerRumbleManager.handleSetControllerLED）。 */
    fun onHostLed(controllerNumber: Short, r: Byte, g: Byte, b: Byte) {
        if (!chromaEnabled) return
        chroma.onHostLed(controllerNumber, r, g, b)
    }

    /** 设置页开关：开启/关闭 DS5 灯光同步。 */
    fun setChromaEnabled(on: Boolean) {
        chromaOn = on
        chroma.setEnabled(on)
    }

    /** 设置页手动测色。 */
    fun testChromaColor(r: Int, g: Int, b: Int) = chroma.testColor(r, g, b)

    fun getChromaStatus(): String = chroma.getStatusText()

    /** adb 调试：亮度输出模式（0=max 1=raw 2=peak）。 */
    fun setChromaBrightnessMode(mode: Int) = chroma.setBrightnessMode(mode)

    /** adb 调试：颜色时间平滑。 */
    fun setChromaSmoothing(on: Boolean) = chroma.setSmoothingEnabled(on)

    /** adb 调试：打印灯效状态。 */
    fun logChromaStatus() = chroma.logStatus()

    /** 供设置页调节 0x0E 震动强度（0..100）。 */
    fun setHapticsStrength(percent: Int) {
        sink?.setHapticsStrength(percent)
    }

    /** 开关切换后同步渲染模式（高清 PCM / 普通马达）。 */
    fun applyPcmMode(enabled: Boolean) {
        pcmHapticsEnabled = enabled
        sink?.renderer?.plainRumble = !enabled
    }
}
