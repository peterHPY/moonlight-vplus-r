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

import kotlin.math.exp
import kotlin.math.min
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * 雷蛇 Kishi Ultra 0x0E 触感渲染器 —— 从鸿蒙 Moonlight v71 定案链路 1:1 移植。
 *
 * 输入：Ds5HapticsAnalyzer 产出的 20 ms 特征帧。
 * 输出：20B 输出报告 `[02][13][00][01][0E][15B 位流]`，交给 USB 层写 OUT 0x05。
 *
 * 协议要点（鸿蒙侧真机锁定，勿改）：
 *  - 触感接口是 id4「Razer HD Haptics Specifications」(IN 0x85 / OUT 0x05 / 64B)。
 *  - **必须发 20B 包络**；64B 裸 PCM 帧会被设备整帧丢弃。
 *  - 5B 头固定 02 13 00 01 0E；之后 15B 是 MSB-first 位流：
 *      7bit durationMs | 通道×(1bit 有频带 + 4×(6bit 幅度 + 7bit 频率)
 *                       + 1bit 无更多频带 + 1bit 无瞬态)
 *
 * 算法链（鸿蒙 RazerKishiHaptics.ets）：
 *  感知档位换算 → v58 瞬态峰值锁定 + 170ms 余震（低频线性 / 高频 k² 快落）
 *  → 4 子带频谱谐波映射 → 确定性 jitter 颗粒 → 单侧补底 → BitWriter 打包。
 *
 * ⚠️ 已作废、禁止重新引入的实现：
 *  - `55 AA` + 48B PCM + XOR（Android 开源版 OEM 客户端 抄错协议，鸿蒙 v23~v30 全静音）。
 *  - 私有 OEM 编码库 / OEM 编码器 编码器（v52~v57 体感更低 + 无再分发授权）。
 */
internal class RazerKishiHapticsRenderer {

    companion object {
        const val REPORT_LENGTH = 20
        const val FRAME_MS = 20
        private const val PCM_HOLD_MS = 90
        /** 释放时间常数：攻击立即、衰减 ~40 ms，替代旧版 170 ms 峰值锁定的长拖尾。 */
        private const val RELEASE_TAU_MS = 40.0
        private const val DEFAULT_HEAVY_FREQ = 10
        private const val DEFAULT_LIGHT_FREQ = 35
        private const val TEXTURE_JITTER = 0.40
        /** 静音→有声的第一帧（点击）用 10 ms duration，让马达停得干脆（A3）。 */
        private const val CLICK_DURATION_MS = 10
        /** 只有这一档以下的首帧才当「点击」处理，强起振仍保持 20 ms 连续。 */
        private const val CLICK_LEVEL_MAX = 45

        private val HD_HEAVY_FREQS = intArrayOf(5, 10, 10, 35)
        private val HD_LIGHT_FREQS = intArrayOf(10, 35, 35, 35)

        /**
         * PCM 谱线频点 —— 与分析器的 45/110/220/380 Hz 四个频带一一对应
         * （索引→Hz ≈ 29.8 + 2.92·i）。旧的 [5,16,34,60] 只覆盖 45–205 Hz，
         * 300–400 Hz 的「玻璃/金属脆感」完全没用上。
         */
        private val PCM_SPECTRAL_HEAVY = intArrayOf(5, 27, 65, 120)    // 44 / 109 / 220 / 380 Hz
        private val PCM_SPECTRAL_LIGHT = intArrayOf(8, 32, 72, 118)    // 53 / 123 / 240 / 374 Hz
    }

    /** 用户总强度 0..100（对应鸿蒙 strength 滑块）。 */
    @Volatile var strength: Int = 100

    /**
     * 普通马达震动模式（关闭 0x0E 高清开关时使用）：单频、强幅度、量化阶梯、
     * 快速收尾，手感更「硬、粗、有颗粒感」，与 PCM 高清触感明显区分。
     */
    @Volatile var plainRumble: Boolean = false
    /** 重/轻马达频率索引（对应鸿蒙 heavyFreq / lightFreq 设置）。 */
    var heavyFreq: Int = DEFAULT_HEAVY_FREQ
    var lightFreq: Int = DEFAULT_LIGHT_FREQ

    /** 最近一帧渲染出的双通道幅度（0..63），供 USB 层决定是否发静音收尾。 */
    @Volatile var currentLow: Int = 0
        private set
    @Volatile var currentHigh: Int = 0
        private set
    /** 效果到期时间（elapsedRealtime）；到点后 USB 层应停止 20ms 帧流。 */
    @Volatile var effectUntilMs: Long = 0L
        private set

    // 释放包络状态（攻击立即、衰减指数）
    private var releaseLow = 0.0
    private var releaseHigh = 0.0
    private var lastFrameMs = 0L
    private var frameSerial = 1

    // 本帧音色（来自 DS5 分析帧）
    private var tone = 0.0
    private var texture = 0.0
    private var attack = 0.0
    private var pcmSpectral = false
    private var bandAmp = DoubleArray(4)

    /** 本帧建议的 duration(ms)：点击帧 10 ms，持续段 20 ms（A3）。 */
    @Volatile private var nextDurationMs = FRAME_MS
    /** 上一帧是否有内容，用于识别「静音→有声」的点击帧（A3）。 */
    private var lastFrameHadContent = false

    private fun clampUnit(v: Double): Double = if (!v.isFinite() || v <= 0.0) 0.0 else min(1.0, v)
    private fun jitter(): Double {
        frameSerial = (frameSerial * 75 + 74) % 65537
        return frameSerial / 65537.0
    }

    /**
     * 1:1 对应鸿蒙 RazerKishiHaptics.renderPcmFrame()：
     * 把分析后的特征帧转成 0..63 双马达幅度，并维护瞬态锁定/余震。
     * 返回 true 表示本帧有效（应发一帧报告）；false 表示静音/流结束。
     */
    fun renderPcmFrame(f: Ds5HapticsAnalyzer.Features, nowMs: Long): Boolean {
        if (f.silent) {
            currentLow = 0
            currentHigh = 0
            effectUntilMs = 0
            releaseLow = 0.0
            releaseHigh = 0.0
            lastFrameMs = 0L
            lastFrameHadContent = false
            nextDurationMs = FRAME_MS
            return false
        }

        val gain = strength / 100.0
        val targetLow = f.leftRms * 63.0 * gain
        val targetHigh = f.rightRms * 63.0 * gain

        // 攻击立即、释放 40 ms 指数：既吸收 USB 20 ms 帧抖动，又不会像旧版
        // 170 ms 峰值锁定那样把连续事件糊成一片（半个 GSync 周期都锁死）。
        val dt = if (lastFrameMs > 0L) (nowMs - lastFrameMs).coerceIn(1L, 120L) else FRAME_MS.toLong()
        lastFrameMs = nowMs
        val decay = exp(-dt / RELEASE_TAU_MS)
        releaseLow = if (targetLow >= releaseLow) targetLow else max(targetLow, releaseLow * decay)
        releaseHigh = if (targetHigh >= releaseHigh) targetHigh else max(targetHigh, releaseHigh * decay)
        val low = releaseLow.roundToInt().coerceIn(0, 63)
        val high = releaseHigh.roundToInt().coerceIn(0, 63)

        // 左右完全独立：旧版「单侧补底 60%」与「镜像到两侧」会把 DS5 的左右
        // 触感信息抹平（两颗不对称 VCM 的空间感正是靠 L/R 差异），故 PCM 路径不再补底。

        val lowRatio = (f.leftLowRatio + f.rightLowRatio) * 0.5
        tone = 1.0 - clampUnit(lowRatio)
        texture = clampUnit(f.texture)
        attack = clampUnit(f.attack)
        val incoming = f.bandAmp
        pcmSpectral = incoming.size == 4
        bandAmp = if (pcmSpectral) incoming.copyOf() else DoubleArray(4)

        currentLow = low
        currentHigh = high
        effectUntilMs = nowMs + PCM_HOLD_MS

        // A3：帧自带 duration，设备按它播完就收。静音→有声的第一帧（点击）写 10 ms，
        // 让「咔哒」之后立刻静下来；持续段仍写 20 ms，与发送节奏对齐避免断续。
        val level = max(low, high)
        nextDurationMs = if (!lastFrameHadContent && level in 1..CLICK_LEVEL_MAX) {
            CLICK_DURATION_MS
        } else {
            FRAME_MS
        }
        lastFrameHadContent = level > 0
        return true
    }

    /** 渲染普通 rumble（0..65535 双马达），复用同一 20B 报告通道。 */
    fun renderRumble(lowFreqMotor: Int, highFreqMotor: Int, nowMs: Long): Boolean {
        fun level(v: Int): Int {
            if (v <= 0) return 0
            // 主机 rumble 常见强度只有 0x1000~0x3000（约 6%~19%），线性换算到 63 档后
            // 只剩 4~12 档，手柄几乎感觉不到。普通震动这条路要「一按就有明显震动」，
            // 因此用 0.30 次幂曲线把中低段整体抬上来，并给明确的可感下限。
            val norm = (v.coerceIn(0, 65535) / 65535.0)
            val scaled = 63.0 * (strength / 100.0) * Math.pow(norm, 0.30)
            val r = scaled.roundToInt()
            if (r <= 0) return 0
            if (plainRumble) {
                // 普通马达：量化成 4 档（16/32/48/63），产生明显的阶梯颗粒感
                val step = 16
                val q = ((r + step / 2) / step) * step
                return min(63, max(step, q))
            }
            if (r < 16) return 16   // SOFT_KNEE_LEVEL：弱的非零请求也要明显可感
            return min(63, r)
        }
        currentLow = level(lowFreqMotor)
        currentHigh = level(highFreqMotor)
        pcmSpectral = false
        bandAmp = DoubleArray(4)
        tone = 0.0
        texture = 0.0
        attack = 0.0
        // 普通马达要「硬」：主机一停就收，不留余震尾巴；高清路径保留 90ms 平滑余震。
        effectUntilMs = nowMs + if (plainRumble) 40 else PCM_HOLD_MS
        nextDurationMs = FRAME_MS
        lastFrameHadContent = currentLow > 0 || currentHigh > 0
        return currentLow > 0 || currentHigh > 0
    }

    /** 静音收尾帧（全 0 幅度），主机停发后由 USB 层发一次。 */
    fun silenceReport(): ByteArray = buildFrameReport(0, 0, FRAME_MS)

    /** 满幅样本帧（仅用于日志对照，不影响当前渲染状态）。 */
    fun sampleFullReport(): ByteArray = buildFrameReport(63, 63, FRAME_MS)

    /**
     * 构造当前状态的 20B 输出报告。
     * A1：两声道都无内容时返回 null —— 全静音帧不下发（帧自带 duration，设备会自行播完收尾）。
     */
    fun buildReport(durationMs: Int = nextDurationMs): ByteArray? =
        if (currentLow <= 0 && currentHigh <= 0) {
            null
        } else {
            buildFrameReport(currentLow, currentHigh, durationMs)
        }

    /**
     * 1:1 对应鸿蒙 buildFrameReport()：把双马达幅度 + 4 谐波权重打包成
     * `[02][13][00][01][0E][15B]`。hd=false 时与 rumblebridged.c send_frame() 逐字节一致。
     */
    private fun buildFrameReport(low: Int, high: Int, durationMs: Int): ByteArray {
        val report = ByteArray(REPORT_LENGTH)
        report[0] = 2
        report[1] = (4 + 15).toByte()
        report[2] = 0
        report[3] = 1
        report[4] = 0x0E

        val amps = intArrayOf(low.coerceIn(0, 63), high.coerceIn(0, 63))
        val freqs = intArrayOf(heavyFreq, lightFreq)
        // 仅普通 rumble / HD 路径镜像补底；PCM 路径保持左右独立（见 renderPcmFrame）。
        if (!pcmSpectral) {
            // 单马达驱动时镜像到两侧（两个独立 if，与 rumblebridged.c 严格一致）
            if (high == 0) {
                amps[1] = low
                freqs[1] = heavyFreq
            }
            if (low == 0) {
                amps[0] = high
                freqs[0] = lightFreq
            }
            // 明显偏弱的一侧按较强侧 60% 补底，保证两只手都能感知
            if (amps[0] > 0 && amps[1] > 0) {
                if (amps[1] * 100 < amps[0] * 35) amps[1] = (amps[0] * 0.6).roundToInt()
                else if (amps[0] * 100 < amps[1] * 35) amps[0] = (amps[1] * 0.6).roundToInt()
            }
        }

        val hd = tone > 0.01 || texture > 0.01 || attack > 0.01
        val jitterSample = if (hd) jitter() else 0.0
        val weights = if (hd) doubleArrayOf(
            1.0 - 0.25 * tone,
            1.0,
            0.55 + 0.45 * tone,
            (0.25 + 0.70 * tone) * (1 - TEXTURE_JITTER * texture * jitterSample)
        ) else DoubleArray(4) { 1.0 }

        // 仅真实 DS5 PCM 频谱才用 PCM_SPECTRAL 谐波映射，否则保留 rumble/HD 频点
        val useSpectral = pcmSpectral && bandAmp.size == 4
        val spectralWeights = if (useSpectral) normalizeBands(bandAmp) else null
        val writer = BitWriter(report, 40)   // 5 字节头之后（按 bit 计）
        writer.put(durationMs, 7)
        for (c in 0..1) {
            // A2：present 位按声道独立 —— 单侧静音时该声道 present=0（位流结构仍固定 55 bit，
            // 与 OEM 客户端 官方解码器 decode15BytePayload() 一致），不再「0 幅度 + 有效频率」占位。
            writer.put(if (amps[c] > 0) 1 else 0, 1)
            val bandFreqs = when {
                useSpectral -> if (c == 0) PCM_SPECTRAL_HEAVY else PCM_SPECTRAL_LIGHT
                hd -> if (c == 0) HD_HEAVY_FREQS else HD_LIGHT_FREQS
                else -> intArrayOf(freqs[c], freqs[c], freqs[c], freqs[c])
            }
            for (i in 0..3) {
                val w = when {
                    spectralWeights != null -> spectralWeights[i]
                    hd -> weights[i]
                    else -> 1.0
                }
                val bandAmpValue = (amps[c] * w).roundToInt().coerceIn(0, 63)
                writer.put(bandAmpValue, 6)     // 0..63
                writer.put(bandFreqs[i], 7)     // 0..127
            }
            writer.put(0, 1)                // 无更多频带
            writer.put(0, 1)                // 无瞬态
        }
        return report
    }

    /**
     * 把分析器的绝对谱幅换算成 Σw² = 1 的谱线权重：
     * 单条谱线时 w=1（满幅），四条等强时各 0.5（总 RMS 与单谱线满幅相同），
     * 既保留谱形（不再按窗内最大值归一化），也保证总能量由 amps[c] 决定。
     */
    private fun normalizeBands(amp: DoubleArray): DoubleArray {
        var sumSq = 0.0
        for (v in amp) sumSq += v * v
        val norm = kotlin.math.sqrt(sumSq)
        if (norm <= 1e-9) return DoubleArray(amp.size) { 0.5 }
        return DoubleArray(amp.size) { i -> min(1.0, amp[i] / norm) }
    }

    /** MSB-first 位流写入器（对应 rumblebridged.c 的 put_bits）。 */
    private class BitWriter(private val buffer: ByteArray, private val startBit: Int) {
        private var bit = startBit
        fun put(value: Int, count: Int) {
            for (i in count - 1 downTo 0) {
                val b = (value shr i) and 1
                if (b != 0) buffer[bit / 8] = (buffer[bit / 8].toInt() or (0x80 shr (bit % 8))).toByte()
                bit++
            }
        }
    }
}
