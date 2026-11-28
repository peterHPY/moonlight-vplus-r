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

import com.limelight.nvstream.Ds5HapticsPcmFrame
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt
import kotlin.math.PI

/**
 * DS5 触觉 PCM 分析器 —— 从鸿蒙 Moonlight 的 0x0E 正式链路 1:1 移植。
 *
 * 输入：主机下发的 48 kHz / 2ch / 16bit 原始触觉 PCM（约 200 包/秒 × 240 帧）。
 * 输出：20 ms（960 帧）窗口的特征帧，交给 RazerKishiHapticsRenderer 组装 20B 报告。
 *
 * 初始版本 1:1 移植自 hap-build/moonlight-harmony/nativelib/src/main/cpp/callbacks.cpp
 * 的 PcmAccumulator + BridgeClDs5HapticsPcm（v71）。该算法原本面向「以 legacy rumble
 * 驱动 0x0E」，在真机上表现为力度无层次、拖尾、脆感丢失，因此按
 * docs/DS5-HAPTICS-RECONSTRUCTION.md 的 P1 方案改写为：
 *   一阶低通分频 → 噪声门 → dB 对数幅度映射（-60..0 dBFS）→ 相对基线 jump 瞬态增强
 *   → 每窗 4 点 Goertzel 绝对谱幅（45/110/220/380 Hz，与 0x0E 可发声区间对齐，
 *   不做窗内 max 归一化）。
 * 与上面推导相关的关键常量见下方 companion object；改动前先读该文档第 4 章。
 */
internal class Ds5HapticsAnalyzer {

    /** 20 ms 窗口产出的特征帧，字段名与鸿蒙 Ds5PcmFrameData 对齐。 */
    data class Features(
        val controllerNumber: Short,
        val flags: Byte,
        val frameCount: Int,
        val presentationTimeUs: Long,
        val leftRms: Double,       // 整形后低频包络 0..1（→ 重马达）
        val rightRms: Double,      // 整形后高频包络 0..1（→ 轻马达）
        val leftLowRatio: Double,
        val rightLowRatio: Double,
        val attack: Double,
        val texture: Double,
        val bandAmp: DoubleArray,  // 4 子带频谱权重 0..1
        val silent: Boolean
    ) {
        /** 流结束 / 不连续时用的静音帧。 */
        companion object {
            fun silentFrame(controllerNumber: Short, flags: Byte, presentationTimeUs: Long) = Features(
                controllerNumber, flags, 0, presentationTimeUs,
                0.0, 0.0, 0.0, 0.0, 0.0, 0.0, DoubleArray(4), true
            )
        }
    }

    companion object {
        const val PCM_WINDOW_FRAMES = 960            // 20 ms @ 48 kHz
        private const val PCM_LOWPASS_ALPHA = 0.021f   // ~160 Hz 触觉分频点

        /**
         * 幅度映射的满刻度参考：-60 dBFS → 0，0 dBFS → 1。
         * 6 bit 幅度正好约 1 dB/级，与触觉可辨差（~1–1.5 dB）同量级；
         * 旧的 `raw*6 → ^0.6 → 0.95 软膝` 会让输入只有 ~31.6 dB 动态就顶到 63。
         */
        private const val PCM_FULL_SCALE_DB = 60.0
        private const val PCM_DEADZONE_RAW = 0.004     // 噪声门（≈ -48 dBFS）
        private const val PCM_MIN_ENVELOPE = 0.0005

        // 相对基线跃升瞬态增强：改 dB 映射后不再需要大幅抬升，只保留「冲击更重」的倾向。
        private const val PCM_JUMP_KNEE = 3.0
        private const val PCM_JUMP_DEADZONE = 4.5      // 雨滴实测最大 3.34，落在死区
        private const val PCM_JUMP_SCALE = 0.2
        private const val PCM_TRANSIENT_BOOST = 0.30
        private const val PCM_BASE_RISE = 0.010
        private const val PCM_BASE_FALL = 0.050

        private const val PCM_BANDS = 4

        /**
         * 分析频带 —— 按 Kishi 0x0E 真正能发出的区间（索引 0..127 ≈ 30–400 Hz）重新选点。
         * 旧点 50/180/550/1300 Hz 会把 550/1300 Hz 的内容映射到 129/205 Hz，
         * 听感上「玻璃/雨滴」全变成中频嗡鸣。
         */
        private val PCM_BAND_HZ = floatArrayOf(45.0f, 110.0f, 220.0f, 380.0f)
        private val PCM_BAND_PREEMP = floatArrayOf(1.0f, 1.05f, 1.10f, 1.15f)
        private val bandCoeff = FloatArray(PCM_BANDS).also { coeff ->
            for (k in 0 until PCM_BANDS) {
                coeff[k] = (2.0 * cos(2.0 * PI * PCM_BAND_HZ[k].toDouble() / 48000.0)).toFloat()
            }
        }
    }

    /** 每窗口累加量；IIR / Goertzel 状态跨窗口保留，避免 20 ms 边界 DC 阶跃误判。 */
    private var frames = 0
    private var presentationTimeUs = 0L
    private val sumSq = DoubleArray(2)
    private val lowSq = DoubleArray(2)
    private val highSq = DoubleArray(2)
    private val crossings = IntArray(2)
    private val lowpass = FloatArray(2)
    private val previous = FloatArray(2)
    private val gPrev = Array(2) { DoubleArray(PCM_BANDS) }
    private val gPrev2 = Array(2) { DoubleArray(PCM_BANDS) }

    private val prevRms = FloatArray(2)
    private var hasHistory = false
    private var lowBaseline = 0.004
    private var highBaseline = 0.004

    /** 只清每窗口累加量；低通/过零检测状态跨窗口存活，Goertzel 每窗重建保证频谱是「这一窗」的。 */
    private fun resetWindow() {
        frames = 0
        for (c in 0..1) {
            sumSq[c] = 0.0
            lowSq[c] = 0.0
            highSq[c] = 0.0
            crossings[c] = 0
            gPrev[c].fill(0.0)
            gPrev2[c].fill(0.0)
        }
    }

    /** 流边界（STREAM_END / DISCONTINUITY）：立即静音 + 清状态。 */
    fun resetStream() {
        resetWindow()
        hasHistory = false
        lowpass.fill(0.0f)
        previous.fill(0.0f)
        prevRms.fill(0.0f)
        gPrev.forEach { it.fill(0.0) }
        gPrev2.forEach { it.fill(0.0) }
        lowBaseline = PCM_DEADZONE_RAW
        highBaseline = PCM_DEADZONE_RAW
    }

    private fun updateBaseline(base: Double, band: Double): Double {
        val a = if (band > base) PCM_BASE_RISE else PCM_BASE_FALL
        return max(PCM_DEADZONE_RAW, base + (band - base) * a)
    }

    /**
     * 幅度 → 0..1 的对数映射：-60 dBFS 为 0、0 dBFS 为 1。
     * 替换原来的「×6 增益 + ^0.6 感知扩展 + 0.95 软膝」——那条曲线在
     * 输入 RMS ≈ 0.153（-16 dBFS）就削顶，导致撞击/爆炸/引擎全部恒为 63，
     * 力度层次完全消失，同时把 -40 dBFS 以下的细节整体抬升 20 dB 以上。
     */
    private fun levelOf(rms: Double): Double {
        if (!rms.isFinite() || rms <= PCM_DEADZONE_RAW) return 0.0
        val db = 20.0 * ln(rms)
        return (db + PCM_FULL_SCALE_DB).coerceIn(0.0, PCM_FULL_SCALE_DB) / PCM_FULL_SCALE_DB
    }

    /**
     * 喂入一包主机 PCM；累计满 960 帧时返回特征帧，否则返回 null。
     * 与鸿蒙 BridgeClDs5HapticsPcm 的窗口逻辑一致。
     */
    fun submit(frame: Ds5HapticsPcmFrame): Features? {
        if (frame.sampleRate != 48000 || frame.channelCount.toInt() != 2 ||
            frame.bitsPerSample.toInt() != 16 || frame.frameCount == 0
        ) return null

        val pcm = frame.pcm
        if (pcm.size < frame.frameCount * 4) return null
        if (frames == 0) presentationTimeUs = frame.presentationTimeUs

        val n = frame.frameCount
        for (i in 0 until n) {
            val off = i * 4
            for (c in 0..1) {
                val p = off + c * 2
                // signed 16-bit little-endian
                val raw = ((pcm[p].toInt() and 0xFF) or (pcm[p + 1].toInt() shl 8)).toShort()
                val x = raw.toFloat() / 32768.0f
                lowpass[c] += PCM_LOWPASS_ALPHA * (x - lowpass[c])
                val low = lowpass[c]
                val high = x - low
                sumSq[c] += x.toDouble() * x
                lowSq[c] += low.toDouble() * low
                highSq[c] += high.toDouble() * high
                if ((x >= 0.0f) != (previous[c] >= 0.0f)) crossings[c]++
                previous[c] = x
                // 4 子带 Goertzel 滑动状态（对原始全频带采样更新）
                for (k in 0 until PCM_BANDS) {
                    val s = x + bandCoeff[k] * gPrev[c][k].toFloat() - gPrev2[c][k].toFloat()
                    gPrev2[c][k] = gPrev[c][k]
                    gPrev[c][k] = s.toDouble()
                }
            }
            frames++
        }

        if (frames < PCM_WINDOW_FRAMES) return null

        val out = flush(frame)
        resetWindow()
        return out
    }

    /** 把当前窗口算成特征帧（对应鸿蒙 BridgeClDs5HapticsPcm 后半段）。 */
    private fun flush(src: Ds5HapticsPcmFrame): Features {
        val f = frames.toDouble()
        var attack = 0.0
        var texture = 0.0
        var leftLowRatio = 0.0
        var rightLowRatio = 0.0
        for (c in 0..1) {
            val rms = sqrt(sumSq[c] / f)
            val bandTotal = lowSq[c] + highSq[c]
            val lowRatio = if (bandTotal > 1e-12) lowSq[c] / bandTotal else 0.0
            if (c == 0) leftLowRatio = lowRatio else rightLowRatio = lowRatio
            val delta = rms - prevRms[c]
            attack = max(attack, if (hasHistory) min(1.0, delta / 0.02) else 0.0)
            val zcr = crossings[c].toDouble() * 48000.0 / f
            texture = max(texture, min(1.0, zcr / 3000.0))
            prevRms[c] = rms.toFloat()
        }

        // 低/高频带能量 → 重/轻马达（v18：DS5 双通道内容近乎相同，必须分频）
        val lowBand = sqrt((lowSq[0] + lowSq[1]) / (2.0 * f))
        val highBand = sqrt((highSq[0] + highSq[1]) / (2.0 * f))

        lowBaseline = updateBaseline(lowBaseline, lowBand)
        highBaseline = updateBaseline(highBaseline, highBand)
        val jumpLow = lowBand / lowBaseline
        val jumpHigh = highBand / highBaseline
        val boostLow = if (jumpLow > PCM_JUMP_DEADZONE && lowBand > PCM_DEADZONE_RAW)
            min(1.0, max(0.0, (jumpLow - PCM_JUMP_KNEE) * PCM_JUMP_SCALE)) else 0.0
        val boostHigh = if (jumpHigh > PCM_JUMP_DEADZONE && highBand > PCM_DEADZONE_RAW)
            min(1.0, max(0.0, (jumpHigh - PCM_JUMP_KNEE) * PCM_JUMP_SCALE)) else 0.0

        // dB 映射：弱档不再被抬 20 dB，强档也不再提前削顶
        val leftRms = min(1.0, levelOf(lowBand) + boostLow * PCM_TRANSIENT_BOOST)
        val rightRms = min(1.0, levelOf(highBand) + boostHigh * PCM_TRANSIENT_BOOST)

        // 4 子带：绝对谱幅（相对满刻度），不再按窗内最大值归一化。
        // 渲染器按 sqrt(Σw²) 归一后分配到各谱线，既保留谱形也保留总能量。
        // 每窗 Goertzel 已重置，|X| ≈ A·N/2（A 为该频点正弦幅度）。
        val bandAmp = DoubleArray(PCM_BANDS)
        for (k in 0 until PCM_BANDS) {
            var magSum = 0.0
            for (c in 0..1) {
                val re = gPrev[c][k]
                val im = gPrev2[c][k]
                val power = max(0.0, re * re + im * im - bandCoeff[k].toDouble() * re * im)
                magSum += sqrt(power)
            }
            val amp = (magSum / 2.0) * 2.0 / f
            bandAmp[k] = min(1.0, amp * PCM_BAND_PREEMP[k].toDouble())
        }

        hasHistory = true
        val silent = leftRms < PCM_MIN_ENVELOPE && rightRms < PCM_MIN_ENVELOPE
        return Features(
            src.controllerNumber, src.flags, frames, presentationTimeUs,
            leftRms, rightRms, leftLowRatio, rightLowRatio,
            max(0.0, attack), texture, bandAmp, silent
        )
    }
}
