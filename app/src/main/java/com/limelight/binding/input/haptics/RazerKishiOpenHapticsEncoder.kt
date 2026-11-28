/*
 * SPDX-License-Identifier: GPL-3.0-only
 *
 * Moonlight V+ — Razer Kishi Ultra port (Android).
 * Copyright (C) 2026 peterHPY
 *
 * 本文件是**独立编写**的开源 0x0E 触感编码器，不包含任何 Razer / Interhaptics
 * 专有代码，也不链接 OEM SDK 库 / OEM 编码库。它只使用公开逆向资料
 * （Mokomis/rumblebridge, MIT）与本项目自行反汇编得到的**协议事实**：
 *
 *   20B 报告 = 5B 头 [02][len][00][01][0E] + 15B MSB-first 位流（len = 4 + 帧长）；
 *   位流 = 7bit durationMs
 *        + 每声道（N band 槽：1bit present → 4×(6bit 幅度 + 7bit 频率)；
 *               1bit 结束标记；M transient 槽：1bit present → 6bit 幅度 + 7bit 频率 + 7bit 帧内时间）；
 *   频率索引 i → Hz ≈ 30 + 2.9134·i（设备 report: FrequencyMin=30 / FrequencyMax=400）；
 *   Kishi Ultra(Kishi Ultra) 的 device report 为 Bands=1 / Points=4 / Transients=2，
 *   因此默认位流是 7 + 2×(1+52+2) = 117 bit，正好 15 字节。
 *
 * 信号链（对标官方 Interhaptics 编码器的公开结构，但每一步都是本项目自己实现）：
 *   1. DC 阻断 + 30–420 Hz 带限；
 *   2. 3 个带通包络组（30–80 / 80–180 / 180–400 Hz），每带 RBJ 带通 + 双时间常数包络；
 *   3. 10 ms 帧内 4 个 2.5 ms 子窗，每个子窗挑选最强的带，得到 4 个真实包络 keyframe；
 *   4. 对数幅度（dB）域软膝压缩器（threshold / ratio / makeup，含攻放）；
 *   5. 频率 EQ 表 + 输出频率边缘滚降（30/400 Hz 两端各 50 Hz 线性过渡）；
 *   6. 瞬态检测（子窗间 dB 突增）→ 2 个瞬态槽（默认关闭，格式待真机验证）；
 *   7. 2048 点 Hann-FFT 谱峰（抛物线插值）给频率码。
 *
 * This program is free software: you can redistribute it and/or modify it under
 * the terms of the GNU General Public License as published by the Free Software
 * Foundation, version 3. It is distributed WITHOUT ANY WARRANTY; see LICENSE.txt.
 */

package com.limelight.binding.input.haptics

import android.os.SystemClock
import com.limelight.LimeLog
import com.limelight.nvstream.Ds5HapticsPcmFrame
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan

/**
 * 主机动效 PCM（DualSense authored haptics，48 kHz / 2ch / 16bit）→ 雷蛇 Kishi
 * 0x0E 触感帧的开源编码器。
 *
 * 与旧链路（[Ds5HapticsAnalyzer] + [RazerKishiHapticsRenderer]）的区别：
 *  - 旧链路每 20 ms 只产出 1 个幅度、4 个固定 Goertzel 频带塞进 4 个 keyframe；
 *  - 本编码器把 10 ms 切成 4 个 2.5 ms 子窗，每个子窗一个 (amplitude, frequency)
 *    keyframe（keyframe 是帧内时间上的包络采样点，不是同时发声的频带）；
 *  - 幅度用 -60 dB..0 dB 的对数映射（6bit 用满、约 1 dB/档），并经过
 *    带通包络组 → 压缩器 → EQ/边缘滚降 的整形，不再按窗内最大值归一化。
 *
 * 输出仍是标准 0x0E 报告，USB 层无需改动（仍走 interrupt OUT 0x05）。
 */
internal class RazerKishiOpenHapticsEncoder {

    companion object {
        private const val TAG = "RazerKishiOpenEnc"
        const val REPORT_CAPACITY = 64
        /**
         * 编码窗长度（v10 起 10 ms）。主机 PCM 到达后最多再等一个窗口就编码，
         * 相比 v9 的 20 ms 把“等窗填满”的固有延迟减半。
         */
        const val FRAME_MS = 10
        const val SAMPLE_RATE = 48000
        const val FRAME_SAMPLES = SAMPLE_RATE * FRAME_MS / 1000   // 480
        private const val KEYFRAME_COUNT = 4
        private const val SUB_SAMPLES = FRAME_SAMPLES / KEYFRAME_COUNT   // 120 = 2.5 ms

        /** 设备 report：FrequencyMin 30 / FrequencyMax 400。 */
        private const val FREQ_MIN = 30.0
        private const val FREQ_MAX = 400.0
        private const val FREQ_RANGE = FREQ_MAX - FREQ_MIN

        /**
         * 幅度量化：-60 dB 以下算静音，-60..0 dB 线性铺满 63 档（≈1 dB/档，6bit 用满）。
         * 这是 v2 版本（用户确认游戏内手感最接近 DS5）的映射，v7 起恢复。
         */
        private const val MIN_LEVEL_DB = -60.0
        /** 噪声门：低于这个电平直接判静音。 */
        private const val NOISE_GATE_DB = -54.0

        // ---- 音乐（持续音频）抑制：区分“游戏音效灌进触感声道”与“真实触感冲击” ----
        /**
         * 菜单音乐在触感声道里表现为：电平连续、几乎没有“安静间隙”，
         * 而真实触感（枪声/脚步/爆炸）是 burst：相对稳态底噪有 8~20 dB 的 excess。
         * 用「稳态底噪跟随」判据：地板慢慢爬到持续电平上，超出地板的部分才放行，
         * 于是持续播放的音乐被压到门限以下，冲击仍按原幅度通过。
         */
        private const val STEADY_FLOOR_RISE = 0.10      // 地板向上升的速率（≈200 ms 收敛）
        private const val STEADY_FLOOR_FALL = 0.30      // 电平掉到地板下时快速跟随
        private const val MUSIC_ATTEN_DB = 42.0         // 稳态音频最大衰减（足以压到噪声门以下）
        private const val MUSIC_ATTEN_RANGE_DB = 10.0   // 高出地板这么多 dB 就完全放行（冲击/瞬态）
        /** 超过这个电平就不再当“音乐底噪”处理（保护游戏内的强持续震动）。 */
        private const val MUSIC_ATTEN_MAX_LEVEL_DB = -14.0
        /** 电平从 MAX_LEVEL 往下再降这么多 dB 时抑制量到达满值。 */
        private const val MUSIC_ATTEN_LEVEL_SLOPE_DB = 8.0

        // ---- 环境底噪抑制（v13）----
        // 游戏环境音/音乐底噪灌进触感声道后，表现为「持续、低电平、几乎无起伏」；
        // 真实触感（脚步/枪声/碰撞）一定带上升沿。这里用 120 ms 电平历史的起伏度
        // + 绝对电平判定底噪：持续且安静的内容压到噪声门以下；检测到上升沿时
        // 放行几帧，保证冲击首帧原样通过。
        /** 电平历史窗口（帧数，10 ms/帧）。 */
        private const val AMBIENT_HISTORY_FRAMES = 12
        /** 窗口内电平起伏（max-min）小于该值视为持续音。 */
        private const val AMBIENT_STEADY_RANGE_DB = 3.0
        /** 只有中低电平（窗口均值 ≤ 该值）才按底噪处理，避免误伤强持续震动。 */
        private const val AMBIENT_MAX_LEVEL_DB = -26.0
        /** 从 AMBIENT_MAX_LEVEL_DB 再降这么多 dB，抑制量到达满值。 */
        private const val AMBIENT_LEVEL_SLOPE_DB = 10.0
        /** 底噪最大衰减（足以压到噪声门以下）。 */
        private const val AMBIENT_ATTEN_DB = 38.0
        /** 出现上升沿时放行的帧数（保证冲击首帧原样通过）。 */
        private const val AMBIENT_ONSET_PASS_FRAMES = 3
        /** 上升沿阈值：相对上一帧升高这么多 dB 视为新冲击。 */
        private const val AMBIENT_ONSET_RISE_DB = 5.0

        // ---- v54：持续低频轰鸣保护 + 低频瞬态保留 ----
        // 音乐门/环境门按「稳态 + 中等偏弱电平」把持续低频当成背景音乐压掉（音乐门实测可达约
        // -26 dB、地板约 200 ms 爬满），而剑星冲刺/滑行、引擎低音这类连续轰鸣是游戏内真手感，
        // DS5 会一直响到底。低频主导帧把两门合计衰减限制在 LOW_BAND_MAX_ATTEN_DB 以内，
        // 保住轰鸣时长；更安静的底噪（< LOW_BAND_SHIELD_MIN_LEVEL_DB）与冲击帧不豁免。
        private const val LOW_BAND_MAX_ATTEN_DB = 8.0
        private const val LOW_BAND_SHIELD_MIN_LEVEL_DB = -30.0
        /** 低频均匀幅度路径要求的最低平稳段帧数（3 帧 = 30 ms）。瞬态/连击帧走原路径。 */
        private const val LOW_UNIFORM_MIN_STEADY = 3

        // ---- v56：持续低频“转子马达感”收敛 ----
        // 实测主机持续轰鸣（20–60 Hz 占 52%）时我们的选频会跳到 84–98 Hz、幅度逐帧 1↔27 抖动，
        // 听感是“转子马达转得很急”；DS5 对同一段 PCM 是 20–60 Hz 的缓慢轰鸣（机械惯性平滑）。
        // 因此把非冲击、低起伏、可听电平的低频帧固定在最慢候选频段（≤70 Hz）并用更重的幅度
        // 平滑（τ≈160 ms）；冲击/连击帧（rise 大或 t>0）完全不走这条路径。
        private const val LOW_RUMBLE_MAX_HZ = 70.0
        private const val LOW_RUMBLE_RISE_DB = 6.0
        private const val LOW_RUMBLE_MIN_LEVEL_DB = -30.0

        /** v57：低频持续内容结束后的释放尾巴帧数（14×10 ms ≈ 140 ms，覆盖 DS5 实测 121–138 ms）。 */
        private const val LOW_TAIL_FRAMES = 14
        /** v57：释放尾巴每帧的幅度衰减系数。v58 调到 0.82（衰减到 10% 约 13 帧 ≈130 ms，
         *  对齐 DS5 实测 121–138 ms；0.78 时只有 ~80 ms，尾巴偏短）。 */
        private const val LOW_TAIL_DECAY = 0.82

        /** v58：持续低频轰鸣的 2 倍频分量幅度比例（−6 dB）。主机 830 ms 轰鸣段实测
         *  20–60 Hz 占 52%、60–120 Hz 占 33%——DS5 的「转子感」里有相当一部分是
         *  基频之上的谐波；我们只发单音会让纹理偏薄、偏“铁棒”。 */
        private const val LOW_RUMBLE_HARMONIC_AMP = 0.5

        /** v62：宽带替换帧（剑星冲刺等被 v61 钉成 47 Hz 单音的内容）的分音幅度。
         *  主机 PCM 在 60–120 / 120–240 Hz 都有相当能量（830 ms 轰鸣段实测 33% / 10%），
         *  只发基频会让纹理偏“单音”；把奇数 keyframe 换成 2 倍频（−6 dB）、
         *  第 3 个 keyframe 换成 3 倍频（−10 dB），10 ms 内形成“基频+2 次+3 次”三个分音。 */
        private const val LOW_SUBST_HARMONIC_AMP = 0.5
        private const val LOW_SUBST_THIRD_AMP = 0.35

        /** 频率估计：2048 点（42.7 ms）历史 + Hann 窗 + 抛物线插值。 */
        private const val FFT_SIZE = 2048
        private const val FFT_BINS = FFT_SIZE / 2
        private const val FREQ_SMOOTH = 0.55
        private const val FREQ_MIN_PEAK_DB = -48.0

        // ---- 官方（KishiBridgePC `denise_encoder.cpp` → `kishi::analyze`）风格分析 ----
        // 由 KishiBridgePC.exe 的 COFF 符号 + 反汇编还原（符号未剥离，2026-11 逆向）：
        //  - 每次分析 120 个 int16（2.5 ms @48k）；
        //  - 幅度 = round(min(1, 7 × RMS × binFactor) × 63)，binFactor 按所选频点分档；
        //  - 频率只从 10 个候选点里选（bin × 3000/64 = 46.875·bin Hz，上限 400 Hz）。
        // v23 作为实验路径接入：官方是「线性 RMS 幅度 + 候选点选频」，不是我们原来的
        // 「带通包络 + dB 压缩 + EQ」。0x0E 报告封装不变。
        private const val OFFICIAL_RMS_GAIN = 7.0
        // ---- v28：动态范围扩展（冲击强调）----
        // 目的：DS5 的触感是 48 kHz 全带宽波形，攻击/落地的 >420 Hz 成分我们无法表达；
        // 用低电平略压、高电平抬升的扩展曲线把「动态对比」补回来：走路等稳态低电平变轻，
        // 攻击/落地冲击更实。阈值与增益来自 4 段真实语料的离线评测（walk/attack/landing/menu）。
        // v29：真机 A/B 后用户认为 +1.55 的冲击抬升太冲/太硬 → 高电平侧关闭（×1.0），
        // 只保留低电平 ×0.75，让走路/稳态更轻，不动攻击与落地。
        private const val DRX_LOW_DB = -40.0
        private const val DRX_HIGH_DB = -30.0
        private const val DRX_LOW_GAIN = 0.75
        private const val DRX_HIGH_GAIN = 1.0
        private const val OFFICIAL_FREQ_STEP_HZ = 46.875   // 3000/64
        private const val OFFICIAL_FREQ_BINS = 10
        private const val OFFICIAL_FREQ_MAX_HZ = 400.0
        /** 选频用的历史窗长（20 ms @48k）。 */
        private const val OFFICIAL_FREQ_WINDOW = 960

        // ---- v64：官方 Kishi 编码器数学（clean-room 重写，离线 byte-exact 验证）----
        // 依据官方 OEM 编码库 反汇编 + clean-room 参考实现 official_math.py，
        // 用 p15 业务 profile（1 band 30–400、window_length 0.02 s、阈值 0.006、
        // 默认 compressor 1.0/0.5/0.5/γ=3）对官方真值 dump 验证：
        //   3 kHz 语料 walk/attack/landing/menu/ds5_* 全部 1207/1207 帧 byte-exact 100%；
        //   48 kHz（每窗 480 样本）同样 100%。说明这条链就是官方编码器本身。
        // 关键参数：hist=round(0.033*rate)+1、amp/freq 窗=round(0.02*rate)、
        // freq FFT 补零到 2 的幂（48k→1024 点，bin=46.875 Hz）。
        private const val OFFICIAL_WINDOW_LEN = 0.02
        private const val OFFICIAL_AMP_WIN = 960          // round(48000 * 0.02)
        private const val OFFICIAL_FRQ_WIN = 960
        private const val OFFICIAL_FFT_N = 1024           // next_pow2(960)
        private const val OFFICIAL_HIST_LEN = 1585        // round(0.033*48000)+1
        private const val OFFICIAL_AMP_THRESHOLD = 0.006
        private const val OFFICIAL_AMP_LIMIT = 1.0
        private const val OFFICIAL_AMP_COMP = 0.5
        private const val OFFICIAL_AMP_RATIO = 0.5
        private const val OFFICIAL_GAMMA = 3.0
        private const val OFFICIAL_BAND_FMIN = 30.0
        private const val OFFICIAL_BAND_FMAX = 400.0
        // v67：高频修剪门控。单帧高频点按（菜单/UI 反馈）不修剪，
        // 连续多帧的高频爆发（冲刺“尖锐”）才逐渐修剪到底。
        private const val OFFICIAL_HF_GATE_IDX = 70          // freq idx ≥70 → ≥234 Hz
        private const val OFFICIAL_HF_GATE_SCALE_FIRST = 0.10
        private const val OFFICIAL_HF_GATE_SCALE_SECOND = 0.55

        // ---- 设备频响补偿（v25）----
        // 用 _tmp/device_model.json（Kishi Ultra + 平板机械响应：双手握持抬离桌面、486 Hz 加速度计扫频）
        // 的反曲线，把「47 Hz 谐振 +10 dB、170–240 Hz 弱区 −2~−3 dB、250–400 Hz 衰减 −3~−6 dB」拉平。
        // 增益夹在 [-6, +2.5] dB：47 Hz 不硬砍（否则 6bit 幅度在小音量下量化损失变大），
        // 弱区只提 2.5 dB（再高会先撞 63 饱和）。索引 = 46.875 × (1..8)。
        private val DEVICE_EQ_GAIN_DB = doubleArrayOf(
            -6.0, -4.59, -1.98, 2.5, 1.98, -2.32, 2.5, 2.5
        )

        // ---- v34：DS5 目标模式（默认关）----
        // 用 2026-11-27 22:49 平板同姿态实测（DS5 单音 vs Kishi 单音，均折合满量程）
        // 的「Kishi/DS5 幅度比」反曲线：Kishi 低频严重过量（40 Hz +25.6 dB、30 Hz +16.9 dB、
        // 50 Hz +11.7 dB），75–220 Hz 与 DS5 接近（±5 dB），整体只高 5.1 dB（90 Hz 参考）。
        // 打开后用它替代 DEVICE_EQ_GAIN_DB，让设备实际加速度形状去逼近 DS5。
        // 索引 = 46.875 × (1..8)，按对数频率插值；表夹在 [-16, +2] dB。
        private val DS5_TARGET_GAIN_DB = doubleArrayOf(
            -15.7, -5.7, -12.2, -7.7, -0.4, -0.4, -0.4, -0.4
        )

        /**
         * v65：用官方数学链 + 平板加速度计重新标定的 DS5 补偿表。
         * 方法：9 个单音（40/50/63/80/100/125/160/200/234 Hz）分别喂 DS5 与 Kishi，
         * 取平板加速度计同频带响应比（Kishi/DS5），在 46.875 Hz 网格插值得到
         * 「在旧表已生效的基础上还差多少 dB」，与旧表相减得到本表。
         * 默认不启用，HAPTIC_COMPTABLE_2 广播切换后实测/试听再决定是否设为默认。
         */
        private val DS5_TARGET_GAIN_DB_V2 = doubleArrayOf(
            -21.6, -7.6, -18.2, -11.4, -0.4, -0.4, -0.4, -0.4
        )

        /**
         * v66：高频修剪表（只动 375 Hz 一格）。冲刺 PCM 分析显示：尖锐段是
         * 2–5 帧的 375 Hz 爆发（amp 46–51，两声道同时），其余时间主要是 94/234 Hz。
         * 只压 375 Hz 这一格，尽量不影响冲刺的身体感和其他内容。
         */
        private val DS5_TARGET_GAIN_DB_V3 = doubleArrayOf(
            -21.6, -7.6, -18.2, -11.4, -0.4, -0.4, -0.4, -18.0
        )

        /** v66：高频倾斜表（234 Hz 起渐进衰减，中等强度），A/B 用。 */
        private val DS5_TARGET_GAIN_DB_V4 = doubleArrayOf(
            -21.6, -7.6, -18.2, -11.4, -6.0, -9.0, -12.0, -18.0
        )

        /** v66：更激进的高频衰减（234/281/328/375 全压），A/B 用。 */
        private val DS5_TARGET_GAIN_DB_V5 = doubleArrayOf(
            -21.6, -7.6, -18.2, -11.4, -14.0, -18.0, -22.0, -26.0
        )

        // ---- v36：落地（impact）补偿（默认开）----
        // DS5 目标表为了修掉走路 40–50 Hz 过量，把 46.9 Hz 压了 15.7 dB；但落地是
        // 「孤立 + 大电平 + 低频主导」的冲击（语料 landing 75% 能量在 25–60 Hz），
        // 压完就几乎不震。这里只在检测到冲击时把 bin1 放松回 −5 dB（其余 bin 保持
        // DS5 表不变），保证中频攻击完全不受影响。
        // 触发条件：帧电平 ≥ −22 dB 且比上一帧跃升 ≥ 12 dB（走路语料最高 −24 dB，
        // 永远够不到；攻击帧间上升沿中位数只有 0.3 dB，基本不触发）。
        private const val IMPACT_TRIGGER_DB = -22.0
        private const val IMPACT_RISE_DB = 12.0
        private const val IMPACT_HOLD_FRAMES = 8
        private val IMPACT_EQ_DB = doubleArrayOf(
            -3.0, -5.7, -12.2, -7.7, -0.4, -0.4, -0.4, -0.4
        )

        /** v37：落地保持期额外线性增益（在 IMPACT_EQ 之外再乘），用于补回冲击能量。 */
        private const val IMPACT_GAIN = 2.5
        // ---- v39：47 Hz 电平相关「软膝盖」（替代硬触发）----
        /** 软膝盖起点电平：低于此值时 47 Hz 保持 DS5 表的 −15.7 dB（走路/安静不变）。 */
        private const val IMPACT_KNEE_LOW_DB = -26.0
        /** 软膝盖终点电平：达到此值时 47 Hz 放松到 [IMPACT_KNEE_BIN1_DB]。 */
        private const val IMPACT_KNEE_HIGH_DB = -20.0
        /** 软膝盖终点时 46.875 Hz 那格的目标衰减（dB）。 */
        private const val IMPACT_KNEE_BIN1_DB = -3.0
        /** 软膝盖同时叠加的线性增益上限（1.0 = 不额外放大）。 */
        private const val IMPACT_KNEE_GAIN = 2.0

        /** v47：软膝盖终点时 93.75 Hz（第二候选频点）的目标衰减（dB）。落地宽频冲击常落在 94 Hz，
         *  只放开 46.9 Hz 会把它们留在 −5.7 dB，听感偏弱；这里同步放开（其余频点仍按 DS5 表）。 */
        private const val IMPACT_KNEE_BIN2_DB = -1.0
    // v44：落地冲击后的机械尾音。DS5 实测（平板加速度计、真实落地 PCM 直驱）：冲击峰值约
    // 0.55 m/s²、起振 30–40 ms、衰减到 10% 约 120–140 ms；而我们的 0x0E 冲击帧只有 1–2 帧
    // （20 ms）就归零，听起来是「哒」而不是「咚」。PCM 已安静后补一段 45 ms 时间常数衰减的
    // 47 Hz 尾音，幅度从冲击峰值起，低于 2 档即停止（不会永久残留底噪）。
    private const val IMPACT_TAIL_MS = 140.0
    // v47：DS5 实测冲击衰减到 10% 约 121–138 ms；τ=55 ms 时 10% 落在约 127 ms，比 45 ms 更接近。
    private const val IMPACT_TAIL_TAU_MS = 55.0
    private const val IMPACT_TAIL_MIN_AMP = 2
    // v46：冲击宽带化。DS5 落地频谱是 30–80 Hz 的宽频冲击，我们目前只打 46.875 Hz 单音，
    // 听感偏「嗡嗡」而不是「咚」。开启后冲击帧的奇数 keyframe 换成 2 倍频（≈93.75 Hz）、
    // 幅度 60%，让一个 10 ms 帧里同时有两个频点，频谱更接近宽频冲击；尾音同理。
    private const val IMPACT_WIDE_HARMONIC = 2.0
    private const val IMPACT_WIDE_AMP = 0.60
    // v49：平稳段低频抬升。实测（注入 8 s 稳态 60 Hz 正弦）发现电平 −28 dBFS 的持续低频内容
    // 会被 DS5 目标表（46.9 Hz −15.7 dB 来自稳态单音）压到 amp 0–2，几乎不出振动；而 DS5 用
    // 同一段 PCM 会有明显连续轰鸣。只在「平稳段 + 低频主导 + 非冲击」时抬升 6 dB，走路（中频
    // 主导）与瞬态冲击不受影响。
    private const val STEADY_LOW_LIFT_DB = 6.0

    /** v50：低频持续内容的帧级幅度平滑系数；v56 从 0.12 降到 0.06（τ≈160 ms）。 */
    private const val LOW_AMP_SMOOTH = 0.06

    /** v50：低频选频用的长窗倍数（2×960 = 40 ms，相位敏感度更低）。 */
    private const val LOW_FREQ_WINDOW_FACTOR = 2

    /** v51：低频自相关估频的降采样倍数（48 kHz → 6 kHz）。 */
    private const val LOW_FREQ_DECIMATION = 8

    /** v51：自相关最少样本数（6 kHz 下 96 点 = 16 ms）。 */
    private const val LOW_FREQ_MIN_SAMPLES = 96

    /** v51：自相关峰最小归一化相关值，低于它认为没有明确周期（噪声/静音）。 */
    private const val LOW_FREQ_MIN_CORR = 0.55

    private const val LOW_FREQ_MIN_HZ = 30.0
    private const val LOW_FREQ_MAX_HZ = 200.0

    // ---- v61：宽带持续音的「低频替换」 ----
    // 剑星地面冲刺实测（2026-11-28 13:34 日志）：30–80 Hz（band0）与 180–400 Hz（band2）能量相当
    // （e0≈110…310、e2≈120…344），不满足 lowDominant（band0 ≥ band2×1.2），于是选频按最强带落到
    // 94/98/124 Hz 甚至 349/364 Hz 的单音上——349/364 Hz 满幅（amp 57–61）单音听感「尖锐」，
    // 94–124 Hz 单音听感「转得急」，与 DS5 宽带直驱那层绵延的低频轰鸣不一致。
    // 这里对「低起伏 + 可听电平 + band0 仍有 ≥LOW_SUBST_BAND_SHARE 能量占比」的帧，不再看哪个带
    // 最强，一律把基频钳到 44–70 Hz（与 v56/v60 低频持续路径同一频段），并用 LOW_SUBST_GAIN_DB
    // 把幅度补回来（基频换到 47 Hz 后 DS5 表 −15.7 dB + bin1 0.55 因子会压掉近 16 dB）。
    // 上升沿（脚步/起跳/落地起振）不满足 rise 条件，保留原有中频纹理与冲击手感。
    private const val LOW_SUBST_RISE_DB = 8.0
    private const val LOW_SUBST_BAND_SHARE = 0.30
    // v63：取消 v61 的 +12 dB 替换增益。v61 用增益补偿 47 Hz 的 DS5 EQ 损失，
    // 结果影之刃零的连击轰鸣也被放大 4 倍（用户反馈「连续攻击的震动变重了」）。
    // 实测影之刃零连击帧与剑星冲刺帧的逐帧特征几乎重合（e0/(e0+e2) 0.48 vs 0.45、
    // lvl -18.8 vs -20.5 dB），任何阈值都无法区分，因此不再用内容相关的增益补偿，
    // 只保留频段替换（抑制 349/364 Hz 高尖单音），响度交给 v62 分音与全局电平。
    private const val LOW_SUBST_GAIN_DB = 0.0

        // ---- v30：设备逆模型编码（device-inverse encoding）----
        // 目标（用户 2026-11-27 指令）：不要让 amp 线性跟随输入 RMS，而是让设备的实际
        // 加速度 a(f, amp) = freq_g(f) × amp_scale(amp) 去跟随原始触感 PCM 的带限包络。
        // 做法：targetG = INV_TARGET_SCALE × 子窗 RMS（门限之后）；在 8 个候选频点里挑
        // 「与目标谱重心最近且设备能给到该幅度」的点；用实测 amp→g 曲线反解 6bit 幅度，
        // 再用一阶 sigma-delta 抖动补量化。默认关闭（保持 v29 手感），HAPTIC_INV_* 广播切换。
        private const val INV_TARGET_SCALE = 24.0
        private val INV_FREQ_HZ = doubleArrayOf(
            46.875, 93.75, 140.625, 187.5, 234.375, 281.25, 328.125, 375.0
        )
        /** 上列频点在 amp=40 时的实测 RMS 加速度（g），来自 _tmp/device_model.json。 */
        private val INV_FREQ_G40 = doubleArrayOf(
            2.5375, 1.3885, 1.0291, 0.4960, 0.6523, 1.0701, 0.5984, 0.5482
        )
        /** 实测 amp→相对 scale（amp=40 记 1.0，59 Hz 扫幅拟合，amp<4 线性外推）。 */
        private val INV_AMP = doubleArrayOf(
            0.0, 4.0, 8.0, 12.0, 16.0, 20.0, 24.0, 28.0, 32.0,
            36.0, 40.0, 44.0, 48.0, 52.0, 56.0, 60.0, 63.0
        )
        private val INV_AMP_SCALE = doubleArrayOf(
            0.0, 0.1001, 0.2079, 0.2792, 0.367, 0.4557, 0.5888, 0.6278,
            0.7111, 0.7925, 1.0, 0.9939, 1.026, 1.1027, 1.2649, 1.2455, 1.2455
        )

        /** 带限（DC 阻断 + 30–420 Hz）。 */
        private const val HP_FC = 30.0
        private const val LP_FC = 420.0
        private const val BIQUAD_Q = 0.70710678

        private const val ATTACK_COEF = 0.12    // ≈1.4 ms @48k
        private const val RELEASE_COEF = 0.006  // ≈15 ms @48k

        // ---- 带通包络组（analyser 侧 3 个 underlying band，对标官方 profile）----
        private const val BAND_COUNT = 3
        private val BAND_LOW = doubleArrayOf(30.0, 80.0, 180.0)
        private val BAND_HIGH = doubleArrayOf(80.0, 180.0, 400.0)

        // ---- 压缩器（dB 域软膝：threshold / ratio / makeup）----
        private const val COMP_THRESHOLD_DB = -18.0
        private const val COMP_RATIO = 3.0
        /** v2 用户认可版本使用的 makeup（+6 dB），v7 起恢复。 */
        private const val COMP_MAKEUP_DB = 6.0
        private const val COMP_ATTACK_COEF = 0.50
        private const val COMP_RELEASE_COEF = 0.05

        // ---- 连续流（DS5 的触感是连续 PCM 流，Kishi 的 0x0E 也必须连续喂） ----
        /** 停止出帧只允许发生在“PCM 已经不再送来”之后，避免每个脚步之间断流。 */
        private const val DIAG_FRAMES = 8
        private const val STREAM_HOLD_MS = 260L
        /** 幅度包络释放：has content 消失后按这个时间常数衰减到 0（而不是硬切）。 */
        private const val AMP_RELEASE_MS = 90.0
        /** USB 线程取帧的最大延迟，超出视为丢帧（但仍补发静音帧保持流）。 */
        private const val FRAME_MAX_AGE_MS = 60L
        /** 静音填充帧只在声音刚消失后这一小段时间内补，之后停发（避免常驻零帧把设备吊在发声状态）。 */
        private const val SILENCE_HOLD_MS = 120L

        // ---- 自适应帧时长（0x0E 帧头 7bit duration）----
        // v10 起编码窗本身已经是 10 ms，点击的“收紧”由窗口长度天然提供，
        // 因此 duration 恒等于 FRAME_MS；仍然记录静音间隔 [lastGapMs] 方便判读。

        // ---- 频率 EQ（v12：真机频响标定结果）----
        // 2026-11-26 用平板自带加速度计（lsm6dsv，~486 Hz）在“双手握持、抬离桌面”姿态下
        // 扫 index 0..126（每档固定 amp=40、300 ms、2 轮取均值/保守值），得到整机
        // index→RMS 响应；这里给出其反曲线的 70%（留 30% 余量，避免过度矫正），
        // 并夹在 [-7, +3] dB（+ 端受 6bit amp 饱和限制）。谐振峰 47.5 Hz 附近最多 −7 dB，
        // 170–220 Hz 弱区 +2~3 dB。若换设备/换夹具需重新标定。
        private val EQ_FREQ_HZ = doubleArrayOf(
            30.0, 35.8, 41.7, 47.5, 53.3, 59.1, 65.0, 76.6, 88.3, 99.9, 111.6, 123.2,
            134.9, 146.5, 158.2, 169.8, 181.5, 193.1, 204.8, 216.5, 228.1, 239.8,
            251.4, 263.1, 274.7, 286.4, 298.0, 309.7, 321.3, 333.0, 344.6, 356.3,
            368.0, 379.6, 391.3, 397.1
        )
        private val EQ_GAIN_DB = doubleArrayOf(
            2.7, -1.1, -5.6, -7.0, -4.1, -4.4, -3.7, -2.7, -2.8, -2.8, -2.5, -2.7,
            -1.8, -0.8, 0.6, 1.8, 2.9, 2.7, 2.5, 2.3, 1.7, 1.5,
            0.8, -0.0, -0.9, -1.1, -0.8, -0.7, 1.4, 1.7, 1.1, 1.2,
            3.0, 3.0, 3.0, 3.0
        )

        /** 输出频率边缘滚降：两端各 50 Hz 线性过渡（官方 profile 的 50 Hz 滚降带）。 */
        private const val EDGE_ROLLOFF_HZ = 50.0
        private const val EDGE_FLOOR_DB = -18.0

        /** 瞬态检测：子窗之间 dB 突增阈值与最短静默参考。 */
        private const val TRANSIENT_RISE_DB = 10.0
        private const val TRANSIENT_MIN_DB = -36.0
        private const val TRANSIENT_MAX = 2
        private const val TRANSIENT_SLOTS = 2

        private const val LN10 = 2.302585092994046

        private val HANN = DoubleArray(FFT_SIZE) { i ->
            0.5 - 0.5 * cos(2.0 * PI * i / (FFT_SIZE - 1))
        }
    }

    /** 用户总强度 0..100（与 renderer.strength 同步）。 */
    @Volatile var strength: Int = 100

    /** 帧内 4 点包络开关。关闭时退化为“每帧单值”（对照组）。 */
    @Volatile var highResolution: Boolean = true

    /** 多带分析开关：关掉后退化为单带（整段 30–420 Hz）包络。 */
    @Volatile var multibandEnabled: Boolean = true

    /** 压缩器开关。 */
    @Volatile var compressorEnabled: Boolean = true

    /** 频率 EQ + 边缘滚降开关。 */
    @Volatile var eqEnabled: Boolean = true

    /**
     * 瞬态槽开关。默认 **关闭**：device report 的 Transients=2 语义尚未在真机上
     * 逐位验证，写错格式会让整帧被设备丢弃；等真机对比过再打开（打开后帧变长）。
     */
    @Volatile var transientsEnabled: Boolean = false

    /**
     * v23 实验开关：官方风格分析（KishiBridgePC `denise_encoder` 反汇编还原）。
     * 打开后幅度改用「每子窗 RMS × 7 × binFactor」线性映射，频率改用 10 个
     * 候选频点（46.875 Hz 网格）的加窗 DFT 选峰；仍走同一 0x0E 报告封装。
     * 关闭则回到 v22 的「带通包络 + dB 压缩/EQ」路径，便于 A/B。
     */
    @Volatile var officialAnalysis: Boolean = true

    /**
     * v64：官方 Kishi 编码器数学路径开关（默认开）。
     * 打开后每帧走 clean-room 官方链（36/20 ms 窗 + Butterworth 2 阶带通 +
     * (max-min)/2 幅度 + 压缩器 + 频带权重 + 46.875 Hz 网格选频），完全绕开
     * v23–v63 的门控/EQ/平稳段/谐波等经验链；关闭则回到 v63 旧链（A/B 用）。
     */
    @Volatile var officialMathEnabled: Boolean = true

    /**
     * v64：官方数学之上是否叠加 v34 设备反曲线 [DS5_TARGET_GAIN_DB]。
     * 官方的 amp 是给 DS5 音圈的值；Kishi 在 30–50 Hz 过量 10–25 dB，
     * 叠加反曲线后再吃 6bit 量化，听感才可能和 DS5 同量级。默认开。
     */
    @Volatile var officialDeviceCompEnabled: Boolean = true

    /**
     * v64.4：官方数学路径写入帧头的时间字段值。历史链路写 10（按 ms 解释），
     * 官方编码器写 round(duration*4000)=40（按 0.25 ms 解释）。两者对设备的
     * 实际驱动时长差 4 倍，需实测确定设备固件语义。
     */
    @Volatile var frameTimeUnits: Int = 10

    /**
     * v25 设备频响补偿开关：官方风析路径下用实测器件反曲线（[DEVICE_EQ_GAIN_DB]）
     * 修平 47 Hz 谐振与高频衰减，避免 40–60 Hz 过猛、100–240 Hz 偏轻。默认开。
     */
    @Volatile var deviceEqEnabled: Boolean = true

    /**
     * v34 实验开关：DS5 目标模式。用实测 DS5/Kishi 频响差异表 [DS5_TARGET_GAIN_DB]
     * 替代 v25 设备补偿，让 Kishi 的实际加速度形状逼近 DS5（重点打压 30–50 Hz 低频过量）。
     * 默认关，HAPTIC_DS5TARGET_* 广播切换。
     */
    // v35 起默认开启：2026-11-27 用户实测「好了很多」，作为新基线。
    @Volatile var ds5TargetMode: Boolean = true

    /** v65/v66：补偿表版本。1=旧表；2=重新标定表；3/4/5=v66 高频修剪表。
     *  v66.1 起默认 4：用户 2026-11-28 在剑星地面冲刺实测「就这个定稿了」——
     *  ct4 把 234/281/328/375 Hz 分别压 −6/−9/−12/−18 dB，低频 30–120 Hz 不动。 */
    @Volatile var compTableVersion: Int = 1

    /** v36 落地补偿开关：检测到孤立大冲击时临时放松 46.9 Hz 的衰减。默认开。 */
    @Volatile var impactBoostEnabled: Boolean = true

    /** v36：上一帧的电平（dBFS），用于检测冲击跃升。 */
    private var prevFrameMaxDb: Double = -120.0
    /** v54：整帧（10 ms）RMS 电平，用于区分「持续轰鸣」与「打击瞬态」。 */
    private var prevFrameRmsDb: Double = -120.0

    /** v36：落地补偿剩余保持帧数（>0 时使用 IMPACT_EQ_DB）。 */
    private var impactHoldFrames: Int = 0
    // v44：冲击尾音状态
    private var impactTailPeak = 0
    private var impactTailStartMs = 0L
    private var impactTailFreqIdx = 0
    // v46：冲击宽带化开关（adb 可切）
    @Volatile
    var impactWideband: Boolean = true

    /** v59：持续低频谐波增强开关（默认开）。关掉后 v58 的持续低频轰鸣只发基频，
     *  用于同一姿态 replay 的 A/B 对比（验证 60–120 Hz 频带是否真的被抬起来）。 */
    @Volatile var harmonicEnabled: Boolean = true

    /** v38 冲击诊断日志限速（仅调试，不影响手感）。 */
    private var lastImpactDiagLogMs: Long = 0L

    /**
     * v26 实验开关：幅度映射改回 v2 用户认可过的 dB 域均匀映射（-60..0 dB 铺满 63 档），
     * 但保留 v23 的官方候选频点选频与 v25 设备补偿，用于和官方线性 RMS 律做 A/B。
     */
    @Volatile var ampDbLaw: Boolean = false
    /** v28：动态范围扩展（冲击强调）。 */
    @Volatile var drxEnabled: Boolean = true
    /**
     * v29 连续性模式：对幅度做「快起慢落」平滑 + 频率滞回，减少 10 ms 帧之间的
     * 幅度/音调突跳，让持续攻击听起来更像 DS5 的连续宽带振动而不是断续颗粒。
     */
    @Volatile var continuityEnabled: Boolean = true

    /** 连续性模式用的上一帧幅度（每声道 4 个 keyframe）。 */
    private val prevAmpL = IntArray(KEYFRAME_COUNT)
    private val prevAmpR = IntArray(KEYFRAME_COUNT)

    /** 连续性模式用的频率滞回状态。 */
    private var lastFreqHz = 0.0

    /** v48：持续平稳段计数（相邻帧电平变化 ≤2.5 dB 时累加），用于更重的幅度平滑、频率锁定与幅度抖动。 */
    private var steadyRunFrames = 0

    /** v48：平稳段 6bit 幅度抖动的误差累积（sub-LSB 时间平均，减轻挡位跳变造成的颗粒感）。 */
    private val steadyResL = DoubleArray(KEYFRAME_COUNT)
    private val steadyResR = DoubleArray(KEYFRAME_COUNT)

    /** v49：平稳段真正锁定的频率。v48 的锁频实现有 bug——officialFrequency 每帧都会覆盖
     *  lastFreqHz，导致「锁定」用的就是本帧新估计，频率仍在 47~99 Hz 之间游走。这里用独立
     *  字段存锁定值，平稳段期间完全不再更新。 */
    private var lockedFreqHz = 0.0

    /** v50：低频持续内容（非冲击）用的帧级幅度平滑状态。2.5 ms 子窗 RMS 在 47–60 Hz 只有
     *  0.12–0.15 个周期，随相位剧烈起伏；改用 10 ms 帧级 RMS 并把 4 个 keyframe 取同一幅度，
     *  消除 400 Hz 幅度调制造成的「生硬不均匀」。 */
    private var lowAmpL = 0.0
    private var lowAmpR = 0.0

    /** v57：均匀幅度路径的帧级 sub-LSB 抖动误差累积。6 bit 幅度在安静段只有 1–3 档，
     *  直接 round 会让电平只有几个台阶；把余量带到下一帧，长期平均得到分数档位，
     *  减少低电平持续震动的颗粒感（抖动率 100 Hz，低于器件机械带宽）。 */
    private var lowFracL = 0.0
    private var lowFracR = 0.0

    /** v57：低频释放尾巴状态。内容停止后不能 10 ms 直接归零，否则「绵延感」断掉。 */
    private var lowTailAmpL = 0.0
    private var lowTailAmpR = 0.0
    private var lowTailLeft = 0
    private var lowTailFreqIdx = 0

    /** v58：释放尾巴诊断日志的“已开始”标记（每段尾巴只打一条开始/一条结束，避免刷屏）。 */
    private var lowTailLogged = false

    /** v52：低频自相关估频的慢速平滑值（每帧 0.08，τ≈125 ms）。噪声型低频（冲刺/滑行）
     *  的自相关周期逐帧抖动，若直接进 FREQ_SMOOTH=0.55 的快速平滑，eq 仍会随频率摆动；
     *  单独用一条慢支路把低频主频钉住。 */
    private var lowFreqSmoothed = 0.0

    /** v61：本帧是否走了「宽带低频替换」路径（用于幅度补偿、门限保护与释放尾巴）。 */
    private var lowSubstituteActive = false

    /**
     * v27 实验开关：每个 keyframe 用各自的候选频点（按该子窗结束的 20 ms 窗选频），
     * 而不是整帧共用一个频率。0x0E 的 4 个 keyframe 本来就带独立 freq 字段，
     * 这样能在 10 ms 内做出频率滑动/纹理（脚步的“沙沙”感），仍然保持 117 bit 帧长。
     */
    @Volatile var subwindowFrequency: Boolean = false

    /**
     * v30 实验开关：设备逆模型编码（见 [INV_TARGET_SCALE]）。默认关闭。
     */
    @Volatile var inverseEncoding: Boolean = false
    /** 逆模型编码的 6bit 幅度一阶 sigma-delta 抖动累积器（每声道）。 */
    private var invDitherL = 0.0
    private var invDitherR = 0.0

    // ---- v24 调参：触感 PCM 落盘（48 kHz / 16 bit / stereo WAV）----
    // 目的：把 DS5 送来的真实触感 PCM 原样录下来，离线做「感知编码原型 / 设备模型拟合」，
    // 不再靠 logcat 里的 RMS 猜内容。dump 与正常编码互不影响（只是多写一份文件）。
    private var pcmDump: java.io.BufferedOutputStream? = null
    private var pcmDumpFile: java.io.File? = null
    private var pcmDumpBytes: Long = 0
    private var pcmDumpLimitBytes: Long = 0
    private val pcmDumpChunk = ByteArray(8192)
    private var pcmDumpChunkPos = 0

    /** 最近一帧渲染出的双通道峰值（0..63），供日志/心跳使用。 */
    @Volatile var currentLow: Int = 0
        private set
    @Volatile var currentHigh: Int = 0

    /** 最近一次实际发出去的帧的左右幅度（只用于日志，避免和并发窗口读数串台）。 */
    @Volatile var lastReportLow: Int = 0
    @Volatile var lastReportHigh: Int = 0
        private set
    @Volatile var lastFrequencyHz: Double = 0.0
        private set
    /** 最近一帧的谱峰频率（未做重心平滑），与 [lastFrequencyHz] 一起用于日志对照。 */
    @Volatile var lastPeakHz: Double = 0.0
        private set
    /** 最近一帧使用的带序号（0..2）与瞬态个数，供日志使用。 */
    @Volatile var lastBand: Int = 0
        private set
    @Volatile var lastTransientCount: Int = 0
        private set
    /** 最近一帧整形前的原始输入电平（dBFS，双声道各自最大值），用于真机标定门限。 */
    @Volatile var lastInputDbLow: Double = MIN_LEVEL_DB
        private set
    @Volatile var lastInputDbHigh: Double = MIN_LEVEL_DB
        private set

    /** 最近一帧实际写进帧头的时长（ms），供日志判读自适应 duration 是否生效。 */
    @Volatile var lastDurationMs: Int = FRAME_MS
        private set
    /** 最近一帧之前的静音间隔（ms），供日志判读点击判定。 */
    @Volatile var lastGapMs: Long = -1L
        private set

    // ---- 连续流状态 ----
    /** 最近一次收到主机 PCM 的时刻（elapsedRealtime）。 */
    private var lastSubmitMs = 0L
    /** 最后一次“有内容”的窗口时间戳：静音填充帧只在这之后的 [SILENCE_HOLD_MS] 内补发。 */
    private var lastContentMs = 0L
    /** 诊断：只打前几帧的声道信息（channelCount / 每声道 RMS），用于确认取的是 haptic 声道。 */
    private var diagnosticFrames = 0
    /** 上一帧写出的 4×2 keyframe，用于释放期按指数衰减（避免硬切 0 造成“时有时无”）。 */
    private val prevKeyframes = IntArray(KEYFRAME_COUNT * 2)
    private var prevKeyframeMs = 0L
    /** 静音填充帧缓存（amp 全 0，只维持流不断）。 */
    private var silenceReport: ByteArray? = null

    // ---- 输入累积 ----
    private val accL = DoubleArray(FRAME_SAMPLES)
    private val accR = DoubleArray(FRAME_SAMPLES)
    private var accCount = 0
    private val lock = Any()

    // ---- 分析历史（频率需要比 10 ms 更长的窗，2048 点 = 42.7 ms）----
    private val histL = DoubleArray(FFT_SIZE)
    private val histR = DoubleArray(FFT_SIZE)
    private var histPos = 0
    private var histFilled = 0

    // ---- v64 官方数学路径的临时缓冲（每帧覆盖，避免分配）----
    private val offScratch = DoubleArray(OFFICIAL_HIST_LEN)
    private val offFiltered = DoubleArray(OFFICIAL_HIST_LEN)
    private val offRe = DoubleArray(OFFICIAL_FFT_N)
    private val offIm = DoubleArray(OFFICIAL_FFT_N)
    private val offChAmpIdx = IntArray(2)
    private val offChFreqIdx = IntArray(2)
    private val offChFreqHz = DoubleArray(2)
    private val offHfRun = IntArray(2)
    private var officialLogFrames = 0

    // ---- 逐声道带限滤波器 ----
    private val hpL = OnePoleHighPass(20.0)
    private val hpR = OnePoleHighPass(20.0)
    private val hp2L = OnePoleHighPass(20.0)
    private val hp2R = OnePoleHighPass(20.0)
    private val lpL = Biquad.lowPass(LP_FC)
    private val lpR = Biquad.lowPass(LP_FC)

    // ---- 带通包络组：2 声道 × 3 带 ----
    private val bandFilters = Array(2) { c ->
        Array(BAND_COUNT) { b ->
            val fc = sqrt(BAND_LOW[b] * BAND_HIGH[b])
            Biquad.bandPass(fc, BAND_LOW[b], BAND_HIGH[b])
        }
    }
    private val bandEnv = Array(2) { DoubleArray(BAND_COUNT) }

    // ---- 压缩器状态 ----
    private var compGainReductionDb = 0.0

    // ---- 稳态（音乐）抑制状态：每声道一个缓慢跟随的“持续电平地板” ----
    private val steadyFloorDb = doubleArrayOf(MIN_LEVEL_DB, MIN_LEVEL_DB)
    /** 最近一帧对稳态音频施加的衰减量（dB，负值），供真机日志判读。 */
    @Volatile var lastMusicAttenDb: Double = 0.0
        private set

    // ---- 环境底噪抑制状态（v13）----
    private val levelHistory = Array(2) { DoubleArray(AMBIENT_HISTORY_FRAMES) { MIN_LEVEL_DB } }
    private var levelHistoryPos = 0
    private val prevLevelDb = doubleArrayOf(MIN_LEVEL_DB, MIN_LEVEL_DB)
    private val ambientAttenDb = DoubleArray(2)
    private val ambientPassFrames = IntArray(2)
    /** 最近一帧对持续底噪施加的衰减量（dB，负值），供真机日志判读。 */
    @Volatile var lastAmbientAttenDb: Double = 0.0
        private set

    // ---- 频率/包络状态 ----
    private var freqSmoothed = 0.0
    private val prevSubDb = Array(2) { DoubleArray(KEYFRAME_COUNT) { MIN_LEVEL_DB } }

    private var pendingReport: ByteArray? = null
    private var pendingAtMs = 0L

    // ---- 事件驱动 + 延迟埋点（v10）----
    /** 编码完成即唤醒 USB 线程（其等待替代固定 20→10 ms 定时器，帧一到就发）。 */
    private val frameLock = java.util.concurrent.locks.ReentrantLock()
    private val frameCond = frameLock.newCondition()
    @Volatile private var frameSeq = 0L
    /** 最近一帧编码完成的时刻（elapsedRealtime）。 */
    @Volatile var lastFrameAtMs: Long = 0L
        private set
    /** 最近一帧覆盖的窗口里“第一个 PCM 包到达”的时刻，用于统计端到端延迟。 */
    @Volatile var lastFrameWindowStartMs: Long = 0L
        private set
    private var windowStartMs = 0L

    private fun signalFrameReady(nowMs: Long) {
        frameLock.lock()
        try {
            frameSeq++
            lastFrameAtMs = nowMs
            frameCond.signalAll()
        } finally {
            frameLock.unlock()
        }
    }

    fun frameSeqSnapshot(): Long {
        frameLock.lock()
        try {
            return frameSeq
        } finally {
            frameLock.unlock()
        }
    }

    /**
     * USB 线程等待新帧：最多等 [timeoutMs]，有新帧会提前返回。
     * 返回当前帧序号，调用方把它作为下一次的 lastSeen。
     */
    fun awaitFrame(lastSeen: Long, timeoutMs: Long): Long {
        frameLock.lock()
        try {
            if (frameSeq != lastSeen) return frameSeq
            frameCond.awaitNanos(timeoutMs.coerceAtLeast(1L) * 1_000_000L)
            return frameSeq
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            return frameSeq
        } finally {
            frameLock.unlock()
        }
    }

    /** 供 USB 层判断“这段 PCM 还在有效期内”。 */
    val effectUntilMs: Long get() = pendingAtMs + FRAME_MS.toLong() * 3

    /** 主机 PCM 流开始/结束/不连续时清状态。 */
    fun reset() {
        synchronized(lock) {
            accCount = 0
            histPos = 0
            histFilled = 0
            compGainReductionDb = 0.0
            freqSmoothed = 0.0
            steadyFloorDb[0] = MIN_LEVEL_DB
            steadyFloorDb[1] = MIN_LEVEL_DB
            lastMusicAttenDb = 0.0
            prevFrameRmsDb = -120.0
            steadyRunFrames = 0
            for (c in 0..1) {
                for (i in 0 until AMBIENT_HISTORY_FRAMES) levelHistory[c][i] = MIN_LEVEL_DB
                prevLevelDb[c] = MIN_LEVEL_DB
                ambientAttenDb[c] = 0.0
                ambientPassFrames[c] = 0
            }
            levelHistoryPos = 0
            lastAmbientAttenDb = 0.0
            lastDurationMs = FRAME_MS
            lastGapMs = -1L
            for (c in 0..1) {
                for (k in 0 until KEYFRAME_COUNT) prevSubDb[c][k] = MIN_LEVEL_DB
                for (b in 0 until BAND_COUNT) bandEnv[c][b] = 0.0
            }
            currentLow = 0
            currentHigh = 0
            lastFrequencyHz = 0.0
            lastPeakHz = 0.0
            lastBand = 0
            lastTransientCount = 0
            lastInputDbLow = MIN_LEVEL_DB
            lastInputDbHigh = MIN_LEVEL_DB
            pendingReport = null
            pendingAtMs = 0L
            lastSubmitMs = 0L
            lastContentMs = 0L
            prevKeyframeMs = 0L
            windowStartMs = 0L
            lastFrameWindowStartMs = 0L
            for (i in prevKeyframes.indices) prevKeyframes[i] = 0
            silenceReport = null
        }
        hpL.reset(); hpR.reset(); hp2L.reset(); hp2R.reset()
        lpL.reset(); lpR.reset()
        for (c in 0..1) for (b in 0 until BAND_COUNT) bandFilters[c][b].reset()
    }

    /**
     * 送一包主机 PCM（48 kHz / 2ch / 16bit LE，先 haptic-left 后 haptic-right）。
     * 每累计满 10 ms（[FRAME_MS]）就在调用线程编码一帧，并立即唤醒 USB 线程发送。
     */
    fun submit(frame: Ds5HapticsPcmFrame) {
        if (frame.sampleRate != SAMPLE_RATE) return
        val ch = frame.channelCount.toInt()
        if (ch <= 0) return
        lastSubmitMs = SystemClock.elapsedRealtime()
        val pcm = frame.pcm

        // DualSense 的 USB 音频是 4ch（speaker L/R + haptic L/R），而 common-c 的
        // LI_DS5_HAPTICS_PCM_FRAME 文档写的是“已混成 haptic L/R”。两种都可能出现：
        // ch>=4 时取第 3/4 声道（索引 2/3）即 haptic 声道，否则取前两声道。
        val leftIndex = if (ch >= 4) 2 else 0
        val rightIndex = if (ch >= 4) 3 else 1

        if (diagnosticFrames < DIAG_FRAMES) {
            diagnosticFrames++
            val sums = DoubleArray(min(ch, 4))
            val counts = IntArray(min(ch, 4))
            val framesProbe = min(frame.frameCount, pcm.size / (2 * ch))
            for (i in 0 until framesProbe) {
                val base = i * ch * 2
                for (c in sums.indices) {
                    val v = readS16(pcm, base + c * 2) / 32768.0
                    sums[c] += v * v
                    counts[c]++
                }
            }
            val rms = sums.indices.joinToString(",") { c ->
                val n = max(counts[c], 1)
                "ch${c}=%.1f".format(10.0 * log10(max(sums[c] / n, 1e-12)))
            }
            LimeLog.info("$TAG: DS5PCM 首帧 ch=$ch rate=${frame.sampleRate} frames=${frame.frameCount} " +
                "len=${pcm.size} flags=${frame.flags} seq=${frame.sequenceNumber} rms[$rms] " +
                "取声道=${leftIndex}/${rightIndex}")
        }

        val frames = min(frame.frameCount, pcm.size / (2 * ch))
        for (i in 0 until frames) {
            val base = i * ch * 2
            val l: Double
            val r: Double
            if (ch >= 2) {
                l = readS16(pcm, base + leftIndex * 2) / 32768.0
                r = readS16(pcm, base + rightIndex * 2) / 32768.0
            } else {
                l = readS16(pcm, base) / 32768.0
                r = l
            }
            appendPcmDump(l, r)
            pushSample(l, r)
        }
    }

    /**
     * USB 帧循环取一帧；v10 起由 [awaitFrame] 事件驱动（帧一编码完就取），超时才用 [FRAME_MS] 兜底。
     *
     * 主机侧触感是一条**连续 PCM 流**，所以只要 PCM 还在送来（[STREAM_HOLD_MS] 内），
     * 就始终返回一帧：有内容时返回编码帧，内容刚消失时返回指数衰减帧，
     * 完全静音时返回 amp=0 的填充帧维持流不断。只有 PCM 真的停了才返回 null。
     * 之前的“静音即不出帧”会让每个脚步之间断流，表现为震动时有时无。
     */
    fun render(nowMs: Long): ByteArray? {
        synchronized(lock) {
            val pending = pendingReport
            pendingReport = null
            if (pending != null && nowMs - pendingAtMs <= FRAME_MAX_AGE_MS) return pending

            if (nowMs - lastSubmitMs > STREAM_HOLD_MS) return null
            if (nowMs - lastContentMs > SILENCE_HOLD_MS) return null
            return silenceReport ?: buildSilenceReport().also { silenceReport = it }
        }
    }

    // ------------------------------------------------------------------
    // v24 调参：触感 PCM dump（WAV）
    // ------------------------------------------------------------------

    /**
     * 开始把触感 PCM 落盘（48 kHz / 16 bit / stereo WAV）。
     * 写入的是从主机 PCM 里取出的 haptic L/R **原始值**（高通/低通之前），
     * 这样离线分析能看到「主机到底送了什么」，而不是我们滤波后的结果。
     *
     * @param file 目标文件（应用外部私有目录下）
     * @param maxSeconds 最长录制秒数，到点自动停（默认 30 s ≈ 11.5 MB）
     * @return 是否成功开始（已有录制在跑或文件打不开时返回 false）
     */
    fun startPcmDump(file: java.io.File, maxSeconds: Int = 30): Boolean {
        synchronized(lock) {
            if (pcmDump != null) return false
            file.parentFile?.mkdirs()
            val out = runCatching {
                java.io.BufferedOutputStream(java.io.FileOutputStream(file), 64 * 1024)
            }.getOrNull() ?: run {
                LimeLog.warning("$TAG: PCM dump 无法创建文件 ${file.absolutePath}")
                return false
            }
            runCatching { writeWavHeader(out) }.onFailure {
                runCatching { out.close() }
                LimeLog.warning("$TAG: PCM dump 写 WAV 头失败 ${it.message}")
                return false
            }
            pcmDump = out
            pcmDumpFile = file
            pcmDumpBytes = 0
            pcmDumpLimitBytes = SAMPLE_RATE.toLong() * 2 * 2 * maxSeconds
            pcmDumpChunkPos = 0
            LimeLog.info("$TAG: PCM dump 开始 ${file.absolutePath}（最长 ${maxSeconds}s，" +
                "48kHz/16bit/stereo）t0Ms=${SystemClock.elapsedRealtime()}")
            return true
        }
    }

    /** 停止并收尾 dump（回填 WAV 头里的长度字段）。返回写入的文件路径；没有录制时返回 null。 */
    fun stopPcmDump(): String? {
        synchronized(lock) {
            val out = pcmDump ?: return null
            val file = pcmDumpFile
            val dataBytes = pcmDumpBytes
            pcmDump = null
            pcmDumpFile = null
            runCatching { flushPcmDumpChunkLocked(); out.flush(); out.close() }
            if (file != null) {
                runCatching {
                    java.io.RandomAccessFile(file, "rw").use { raf ->
                        val data = dataBytes.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                        raf.seek(4); writeLe32(raf, 36 + data)   // RIFF chunk size
                        raf.seek(40); writeLe32(raf, data)       // data chunk size
                    }
                }.onFailure { LimeLog.warning("$TAG: PCM dump 回填 WAV 头失败 ${it.message}") }
            }
            LimeLog.info("$TAG: PCM dump 完成 frames=${dataBytes / 4} bytes=$dataBytes " +
                "file=${file?.absolutePath}")
            return file?.absolutePath
        }
    }

    /** 是否正在 dump（调试用）。 */
    fun isPcmDumpActive(): Boolean = synchronized(lock) { pcmDump != null }

    /** 把一帧立体声采样追加到 dump；缓冲区满时刷盘，达到时长上限时自动收尾。 */
    private fun appendPcmDump(l: Double, r: Double) {
        synchronized(lock) {
            val out = pcmDump ?: return
            val li = (l * 32767.0).roundToInt().coerceIn(-32768, 32767)
            val ri = (r * 32767.0).roundToInt().coerceIn(-32768, 32767)
            val buf = pcmDumpChunk
            var pos = pcmDumpChunkPos
            buf[pos++] = (li and 0xFF).toByte()
            buf[pos++] = ((li shr 8) and 0xFF).toByte()
            buf[pos++] = (ri and 0xFF).toByte()
            buf[pos++] = ((ri shr 8) and 0xFF).toByte()
            pcmDumpChunkPos = pos
            pcmDumpBytes += 4
            if (pos >= buf.size) {
                runCatching { out.write(buf, 0, pos) }
                pcmDumpChunkPos = 0
            }
            if (pcmDumpBytes >= pcmDumpLimitBytes) {
                LimeLog.info("$TAG: PCM dump 达到时长上限，自动停止")
                stopPcmDump()
            }
        }
    }

    private fun flushPcmDumpChunkLocked() {
        val out = pcmDump ?: return
        if (pcmDumpChunkPos > 0) {
            runCatching { out.write(pcmDumpChunk, 0, pcmDumpChunkPos) }
            pcmDumpChunkPos = 0
        }
    }

    private fun writeWavHeader(out: java.io.OutputStream) {
        val header = ByteArray(44)
        "RIFF".toByteArray(Charsets.US_ASCII).copyInto(header, 0)
        header[4] = 0; header[5] = 0; header[6] = 0; header[7] = 0   // RIFF size（stop 时回填）
        "WAVE".toByteArray(Charsets.US_ASCII).copyInto(header, 8)
        "fmt ".toByteArray(Charsets.US_ASCII).copyInto(header, 12)
        putLe32(header, 16, 16)                       // fmt chunk size
        header[20] = 1; header[21] = 0                // PCM
        header[22] = 2; header[23] = 0                // channels
        putLe32(header, 24, SAMPLE_RATE)              // sample rate
        putLe32(header, 28, SAMPLE_RATE * 2 * 2)      // byte rate
        header[32] = 4; header[33] = 0                // block align
        header[34] = 16; header[35] = 0               // bits per sample
        "data".toByteArray(Charsets.US_ASCII).copyInto(header, 36)
        putLe32(header, 40, 0)                        // data size（stop 时回填）
        out.write(header, 0, header.size)
    }

    private fun putLe32(buf: ByteArray, off: Int, v: Int) {
        buf[off] = (v and 0xFF).toByte()
        buf[off + 1] = ((v shr 8) and 0xFF).toByte()
        buf[off + 2] = ((v shr 16) and 0xFF).toByte()
        buf[off + 3] = ((v shr 24) and 0xFF).toByte()
    }

    private fun writeLe32(raf: java.io.RandomAccessFile, v: Int) {
        raf.write(v and 0xFF)
        raf.write((v shr 8) and 0xFF)
        raf.write((v shr 16) and 0xFF)
        raf.write((v shr 24) and 0xFF)
    }

    // ------------------------------------------------------------------
    // 内部
    // ------------------------------------------------------------------

    private fun readS16(b: ByteArray, off: Int): Int =
        ((b[off].toInt() and 0xFF) or (b[off + 1].toInt() shl 8)).toShort().toInt()

    private fun pushSample(rawL: Double, rawR: Double) {
        // 前级高通/低通只服务旧链；官方数学链必须吃原始 PCM（与官方编码器输入一致）。
        var l = hpL.process(rawL)
        l = hp2L.process(l)
        l = lpL.process(l)
        var r = hpR.process(rawR)
        r = hp2R.process(r)
        r = lpR.process(r)
        // v64：保持滤波器状态推进（便于运行时 A/B 切回旧链不产生瞬态），但官方数学取原始样本。
        val official = officialMathEnabled
        val lAcc = if (official) rawL else l
        val rAcc = if (official) rawR else r
        synchronized(lock) {
            if (accCount == 0) windowStartMs = lastSubmitMs
            accL[accCount] = lAcc
            accR[accCount] = rAcc
            accCount++
            if (accCount >= FRAME_SAMPLES) {
                accCount = 0
                encodeWindow()
            }
        }
    }

    private fun encodeWindow() {
        if (officialMathEnabled) {
            encodeOfficialWindow()
            return
        }
        appendHistory(accL, accR)

        // 1) 带通包络组：2 声道 × 3 带 × 4 个 2.5 ms 子窗
        val subDb = Array(2) { Array(BAND_COUNT) { DoubleArray(KEYFRAME_COUNT) } }
        if (multibandEnabled) {
            for (c in 0..1) {
                val src = if (c == 0) accL else accR
                for (b in 0 until BAND_COUNT) {
                    val bp = bandFilters[c][b]
                    var env = bandEnv[c][b]
                    for (k in 0 until KEYFRAME_COUNT) {
                        val start = k * SUB_SAMPLES
                        val end = start + SUB_SAMPLES
                        for (n in start until end) {
                            val rect = abs(bp.process(src[n]))
                            env += (rect - env) * if (rect > env) ATTACK_COEF else RELEASE_COEF
                        }
                        subDb[c][b][k] = toDb(env)
                    }
                    bandEnv[c][b] = env
                }
            }
        } else {
            // 退化路径：单带（整段带限信号）
            for (c in 0..1) {
                val src = if (c == 0) accL else accR
                var env = bandEnv[c][0]
                for (k in 0 until KEYFRAME_COUNT) {
                    val start = k * SUB_SAMPLES
                    val end = start + SUB_SAMPLES
                    for (n in start until end) {
                        val rect = abs(src[n])
                        env += (rect - env) * if (rect > env) ATTACK_COEF else RELEASE_COEF
                    }
                    for (b in 0 until BAND_COUNT) subDb[c][b][k] = toDb(env)
                }
                bandEnv[c][0] = env
            }
        }

        // 2) 每个子窗挑选最强带 → 幅度；整帧最强带决定频率搜索范围
        val frameBandEnergy = DoubleArray(BAND_COUNT)
        for (c in 0..1) {
            for (b in 0 until BAND_COUNT) {
                for (k in 0 until KEYFRAME_COUNT) {
                    frameBandEnergy[b] += max(0.0, subDb[c][b][k] - MIN_LEVEL_DB)
                }
            }
        }
        var dominantBand = 0
        for (b in 1 until BAND_COUNT) {
            if (frameBandEnergy[b] > frameBandEnergy[dominantBand]) dominantBand = b
        }

        // v48：持续平稳段检测。剑星跳跃冲刺这类长时间连续震动，DS5 是宽带直驱、听起来像
        // 转子马达一样均匀；我们逐帧 RMS 起伏 + 6bit 挡位 + 候选频点切换会显得生硬有颗粒。
        // 用「相邻帧电平变化 ≤2.5 dB 且电平 ≥ −42 dB」判定平稳段，累加计数；平稳段用更重的
        // 幅度平滑（上 0.35 / 下 0.20）、锁定频率、并对 6bit 幅度做 sub-LSB 抖动。
        // v54：平稳段判据改用整帧（10 ms = 480 样本）RMS，不再用 2.5 ms 子窗峰值。
        // v49 实测：子窗在 47–60 Hz 上随相位起伏 6–10 dB，导致 v48/v49 的「电平稳定」判据
        // 永不成立（锁频/稳态抬升/均匀幅度全部空转）；整帧 RMS 对持续轰鸣稳定，
        // 对连击/砸地这类瞬态仍有明显帧间跳变，正好用来区分「持续轰鸣」与「打击瞬态」。
        var frameRmsMax = 0.0
        for (c in 0..1) {
            val src = if (c == 0) accL else accR
            var sum = 0.0
            for (n in 0 until FRAME_SAMPLES) {
                val x = src[n]
                sum += x * x
            }
            frameRmsMax = max(frameRmsMax, sqrt(sum / FRAME_SAMPLES))
        }
        val frameRmsDbNow = 20.0 * ln(max(frameRmsMax, 1e-9)) / LN10
        val frameRmsDeltaDb = abs(frameRmsDbNow - prevFrameRmsDb)
        val steadyNow = frameRmsDeltaDb <= 4.0 && frameRmsDbNow >= -45.0
        steadyRunFrames = if (steadyNow) (steadyRunFrames + 1).coerceAtMost(50) else 0
        prevFrameRmsDb = frameRmsDbNow

        // 频率估计：v23 官方风格只用 10 个候选点（46.875·bin）；旧路径用 30–400 Hz 能量重心
        // v50：低频持续内容用 40 ms 长窗选频。20 ms 窗在 60 Hz 只有 1.2 个周期，能量在 46.875/93.75
        // 两个候选间随相位摇摆（实测 47–99 Hz 游走），音量因此忽大忽小；长窗降低泄漏、把频率钉住。
        val lowDominantForFreq = frameBandEnergy[0] >= frameBandEnergy[2] * 1.2
        val freqHz = if (officialAnalysis) {
            if (lowDominantForFreq && steadyRunFrames >= LOW_UNIFORM_MIN_STEADY && !subwindowFrequency) {
                // v51：低频持续内容用自相关估频（对幅度调制/相位不敏感），再走下面的平滑与候选格点；
                // v50 的 40 ms 长窗 DFT 仍会因 60 Hz 在 46.875/93.75 两格之间跳变，eq 一跳 10 dB，
                // 表现为持续震动忽大忽小。自相关在离线校验里对 60 Hz 正弦逐帧输出恒为 60.0 Hz。
                // v53：噪声型低频（冲刺/滑行）的相关性常常低于阈值 → lowBandFrequency 返回 0。
                // 此时若已有上一次低频主频就保持它（不退回逐帧跳动的 DFT 选频），避免 eq 随频率
                // 在 -15.7/-5.7 dB 之间摆动造成音量突跳；只有从「非低频内容」进入低频时才重新估。
                var lf = lowBandFrequency()
                if (lf <= 0.0 && lowFreqSmoothed > 0.0) lf = lowFreqSmoothed
                if (lf > 0.0) {
                    lowFreqSmoothed = if (lowFreqSmoothed <= 0.0) {
                        lf
                    } else {
                        lowFreqSmoothed * 0.92 + lf * 0.08
                    }
                    lowFreqSmoothed
                } else {
                    officialFrequency(histL, histR)
                }
            } else {
                // 离开低频内容后清掉低频主频记忆，下一段低频重新估计。
                // v54：低频瞬态帧（未达平稳段，如连击/砸地）只是暂时不用长窗选频，
                // 不能清掉记忆——它们回到逐帧官方选频，保留攻击的频域纹理。
                if (!lowDominantForFreq) lowFreqSmoothed = 0.0
                officialFrequency(histL, histR)
            }
        } else {
            estimateFrequency(histL, histR, FREQ_MIN, FREQ_MAX)
        }
        if (freqHz > 0.0) {
            freqSmoothed = if (freqSmoothed <= 0.0) freqHz
            else freqSmoothed * (1.0 - FREQ_SMOOTH) + freqHz * FREQ_SMOOTH
        }
        if (steadyRunFrames >= 4) {
            // v49：平稳段锁定频率。v48 记录日志发现锁频无效：诊断里的 f 仍在 47–99 Hz 之间游走，
            // 原因是 officialFrequencyWindow 每帧都会刷新 lastFreqHz，等于锁了「本帧新估计」。
            // 这里改用独立的 lockedFreqHz：进入平稳段时取当前频率记下，之后整段不再更新；
            // 离开平稳段清零。频率稳定后，器件的 47 Hz 谐振/94 Hz 响应差异不会再造成音量忽大忽小。
            if (lockedFreqHz <= 0.0) lockedFreqHz = if (freqSmoothed > 0.0) freqSmoothed else 60.0
            freqSmoothed = lockedFreqHz
        } else {
            lockedFreqHz = 0.0
        }
        // v56：持续低频轰鸣固定在最慢频段，避免选频跳到 94/140 Hz 造成“转得急”的高频嗡感。
        // v60：去掉「帧间起伏 ≤6 dB」条件——剑星地面连续冲刺时帧级 RMS 起伏经常超过 6 dB，
        // 旧条件一失效就退回 DFT 选频，主频漂到 97~123 Hz（Kishi 在 94 Hz 附近比 47 Hz 响约
        // 10 dB），听感就是「某一段冲刺特别尖锐」。现在只要低频主导且电平可闻就钉在 44–70 Hz；
        // 电平不够（安静底噪）仍不介入，冲击帧有自己独立的宽带/膝点路径。
        val lowRumbleFreq = lowDominantForFreq &&
            frameRmsDbNow >= LOW_RUMBLE_MIN_LEVEL_DB - 6.0
        // v61：冲刺实测显示这些帧并不满足「低频主导」（band0 与 band2 能量相当），所以
        // lowRumbleFreq 对它们不成立；补充「宽带替换」条件：低起伏 + 可听电平 + band0 仍有
        // ≥30% 能量占比 → 同样钉到 44–70 Hz，并在幅度端补 LOW_SUBST_GAIN_DB（见 subRms）。
        val maxBandEnergy = frameBandEnergy.max()
        val lowSubstitute = !lowDominantForFreq &&
            frameRmsDeltaDb <= LOW_SUBST_RISE_DB &&
            frameRmsDbNow >= LOW_RUMBLE_MIN_LEVEL_DB &&
            maxBandEnergy > 0.0 &&
            frameBandEnergy[0] >= maxBandEnergy * LOW_SUBST_BAND_SHARE
        if (lowRumbleFreq || lowSubstitute) {
            val slowHz = if (freqSmoothed > 0.0) freqSmoothed.coerceIn(44.0, LOW_RUMBLE_MAX_HZ) else 46.875
            freqSmoothed = slowHz
            lockedFreqHz = slowHz
        }
        lowSubstituteActive = lowSubstitute
        val freqIndex = freqToIndex(if (freqSmoothed > 0.0) freqSmoothed else FREQ_MIN)
        // v27：每 keyframe 独立选频（窗口分别结束在第 k 个子窗末尾，长 20 ms）
        val keyframeFreqIdx = IntArray(KEYFRAME_COUNT) { freqIndex }
        if (subwindowFrequency && officialAnalysis) {
            for (k in 0 until KEYFRAME_COUNT) {
                val endOffset = (KEYFRAME_COUNT - 1 - k) * SUB_SAMPLES
                val hz = officialFrequencyWindow(endOffset)
                if (hz > 0.0) keyframeFreqIdx[k] = freqToIndex(hz)
            }
        }

        val amps = Array(2) { IntArray(KEYFRAME_COUNT) }
        val transientAmp = Array(2) { IntArray(TRANSIENT_MAX) }
        val transientFreq = Array(2) { IntArray(TRANSIENT_MAX) }
        val transientTime = Array(2) { IntArray(TRANSIENT_MAX) }
        val transientCount = IntArray(2)
        var totalTransients = 0
        val rawMaxDb = doubleArrayOf(MIN_LEVEL_DB, MIN_LEVEL_DB)

        // 先求每子窗最强带的电平，得到整帧峰值 → 用它更新“持续电平地板”
        val rawBestDb = Array(2) { DoubleArray(KEYFRAME_COUNT) { MIN_LEVEL_DB } }
        for (c in 0..1) {
            for (k in 0 until KEYFRAME_COUNT) {
                var band = 0
                for (b in 1 until BAND_COUNT) {
                    if (subDb[c][b][k] > subDb[c][band][k]) band = b
                }
                val rawDb = subDb[c][band][k]
                rawBestDb[c][k] = rawDb
                if (rawDb > rawMaxDb[c]) rawMaxDb[c] = rawDb
            }
        }

        // v39 落地补偿：把 47 Hz 的固定 −15.7 dB 衰减改成「随电平连续变化的软膝盖」。
        // 实测（v38 诊断，2026-11-28 07:27）：游戏内落地帧是 lvl≈−22…−20 dB、47 Hz、低频主导；
        // 走路是 124–235 Hz 的中频、其低频帧电平 ≤ −28 dB。原来的硬触发（≥−22 且 rise≥12）
        // 永远差一点点不满足，所以改成只看「电平 + 低频主导」：−26 dB 以下完全不动，
        // −26…−20 dB 之间把 47 Hz 那格从 −15.7 dB 线性放开到 −3.0 dB，并叠加一点线性增益。
        // 不做静音/抑制：只在冲击瞬间让落地更实。
        val frameLevelDb = maxOf(rawMaxDb[0], rawMaxDb[1])
        val frameRiseDb = frameLevelDb - prevFrameMaxDb
        val lowDominant = frameBandEnergy[0] >= frameBandEnergy[2] * 1.2
        val impactKneeT = if (impactBoostEnabled && ds5TargetMode && lowDominant &&
            frameLevelDb >= IMPACT_KNEE_LOW_DB) {
            ((frameLevelDb - IMPACT_KNEE_LOW_DB) / (IMPACT_KNEE_HIGH_DB - IMPACT_KNEE_LOW_DB))
                .coerceIn(0.0, 1.0)
        } else {
            0.0
        }
        impactHoldFrames = if (impactKneeT > 0.0) 1 else 0
        prevFrameMaxDb = frameLevelDb

        // 稳态音频抑制：地板慢爬、冲击快落，超出地板 ≥ MUSIC_ATTEN_RANGE_DB 的部分完全放行；
        // 另外只对“中等及偏弱电平”的持续音频下手（菜单音乐多在 -26 dB 左右），
        // 强电平持续震动（引擎/枪声尾音）保持原样，避免误伤游戏内重手感。
        val musicAttenDb = DoubleArray(2)
        for (c in 0..1) {
            val level = rawMaxDb[c]
            val floor = steadyFloorDb[c]
            val excess = (level - floor).coerceAtLeast(0.0)
            val steadyFactor = (1.0 - excess / MUSIC_ATTEN_RANGE_DB).coerceIn(0.0, 1.0)
            val levelFactor = ((MUSIC_ATTEN_MAX_LEVEL_DB - level) / MUSIC_ATTEN_LEVEL_SLOPE_DB)
                .coerceIn(0.0, 1.0)
            musicAttenDb[c] = -MUSIC_ATTEN_DB * steadyFactor * levelFactor
            val coef = if (level > floor) STEADY_FLOOR_RISE else STEADY_FLOOR_FALL
            steadyFloorDb[c] = (floor + (level - floor) * coef).coerceAtLeast(MIN_LEVEL_DB)
        }
        lastMusicAttenDb = min(musicAttenDb[0], musicAttenDb[1])

        // 环境底噪抑制（v13）：持续 + 低电平 + 起伏小 = 游戏环境音/音乐底噪，压到噪声门以下；
        // 检测到上升沿（脚步/枪声首帧）时放行 AMBIENT_ONSET_PASS_FRAMES 帧，保住冲击手感。
        for (c in 0..1) {
            val level = rawMaxDb[c]
            val rise = level - prevLevelDb[c]
            if (rise >= AMBIENT_ONSET_RISE_DB) {
                ambientPassFrames[c] = AMBIENT_ONSET_PASS_FRAMES
                ambientAttenDb[c] = 0.0
            } else if (ambientPassFrames[c] > 0) {
                ambientPassFrames[c]--
            }

            var lo = Double.MAX_VALUE
            var hi = -Double.MAX_VALUE
            for (v in levelHistory[c]) {
                if (v < lo) lo = v
                if (v > hi) hi = v
            }
            val steady = (hi - lo) <= AMBIENT_STEADY_RANGE_DB
            val mean = (lo + hi) * 0.5
            val target = if (steady && ambientPassFrames[c] == 0) {
                val lf = ((AMBIENT_MAX_LEVEL_DB - mean) / AMBIENT_LEVEL_SLOPE_DB).coerceIn(0.0, 1.0)
                -AMBIENT_ATTEN_DB * lf
            } else {
                0.0
            }
            val coef = if (target < ambientAttenDb[c]) 0.5 else 0.15
            ambientAttenDb[c] += (target - ambientAttenDb[c]) * coef

            levelHistory[c][levelHistoryPos] = level
            prevLevelDb[c] = level
        }
        levelHistoryPos = (levelHistoryPos + 1) % AMBIENT_HISTORY_FRAMES
        lastAmbientAttenDb = min(ambientAttenDb[0], ambientAttenDb[1])

        // v54：低频主导的可听持续帧最多保留 LOW_BAND_MAX_ATTEN_DB 衰减。音乐门针对的是
        // 菜单背景音乐，却会把游戏内的持续低频轰鸣一起压掉（前强后弱、比 DS5 短）。
        // 优先恢复音乐门，其次环境门；只作用于电平够响的低频帧。
        // v55：v54 实测发现持续轰鸣常被 v39 软膝盖判成冲击帧（lvl≥-26 且低频主导），
        // 因 impactKneeT<=0 条件而被跳过、仍被音乐门压掉约 26 dB（写帧 amp 只剩 1~4）。
        // 剑星冲刺/引擎低音这类持续低频瞬态与 DS5 直驱共持续，本就不该按“菜单音乐”处理，
        // 故不再排除冲击帧：冲击帧本身瞬态大、音乐门来不及衰减，此处不会额外放大。
        if ((lowDominant || lowSubstituteActive) && frameLevelDb >= LOW_BAND_SHIELD_MIN_LEVEL_DB) {
            val maxAttenDb = -LOW_BAND_MAX_ATTEN_DB
            for (c in 0..1) {
                val total = musicAttenDb[c] + ambientAttenDb[c]
                if (total < maxAttenDb) {
                    val need = maxAttenDb - total
                    val fromMusic = min(need, -musicAttenDb[c]).coerceAtLeast(0.0)
                    musicAttenDb[c] += fromMusic
                    val remain = need - fromMusic
                    if (remain > 0.0) ambientAttenDb[c] = minOf(0.0, ambientAttenDb[c] + remain)
                }
            }
            lastMusicAttenDb = min(musicAttenDb[0], musicAttenDb[1])
            lastAmbientAttenDb = min(ambientAttenDb[0], ambientAttenDb[1])
        }

        for (c in 0..1) {
            val src = if (c == 0) accL else accR
            // 官方路径：门限（音乐/环境抑制）以线性衰减作用到 RMS 上，不再走 dB 压缩/EQ
            val gateLinear = if (officialAnalysis) {
                10.0.pow((musicAttenDb[c] + ambientAttenDb[c]) / 20.0)
            } else {
                1.0
            }
            // v25：设备频响补偿（修平 47 Hz 谐振/高频衰减），只作用在官方分析路径
            val eqLinear = if (officialAnalysis) {
                val eqHz = if (freqSmoothed > 0.0) freqSmoothed else 60.0
                if (impactKneeT > 0.0) {
                    // v39 软膝盖：只放松 46.9 Hz，其余频点与 DS5 表完全一致
                    impactKneeEqLinear(eqHz, impactKneeT)
                } else if (ds5TargetMode) {
                    ds5TargetEqLinear(eqHz)
                } else {
                    deviceEqLinear(eqHz)
                }
            } else {
                1.0
            }
            // v50：帧级（10 ms = 480 样本）RMS。低频持续内容用它定幅度，相位敏感度比 2.5 ms 子窗低一个量级。
            var frameRms = 0.0
            if (lowDominant && impactKneeT <= 0.0) {
                var sumAll = 0.0
                for (n in 0 until FRAME_SAMPLES) {
                    val x = src[n]
                    sumAll += x * x
                }
                frameRms = sqrt(sumAll / FRAME_SAMPLES)
            }
            for (k in 0 until KEYFRAME_COUNT) {
                val rawDb = rawBestDb[c][k]
                val shapedDb = shapeDb(
                    rawDb + musicAttenDb[c] + ambientAttenDb[c],
                    if (freqSmoothed > 0.0) freqSmoothed else 60.0
                )
                if (!officialAnalysis || ampDbLaw) {
                    // 旧路径 / v26 A/B：dB 域均匀映射（v2 用户认可手感）
                    amps[c][k] = dbToAmp(shapedDb)
                } else {
                    val start = k * SUB_SAMPLES
                    val end = start + SUB_SAMPLES
                    var sum = 0.0
                    for (n in start until end) {
                        val x = src[n]
                        sum += x * x
                    }
                    val rawRms = sqrt(sum / SUB_SAMPLES)
                    // v28：动态范围扩展按「滤波前、门限前」的原始子窗电平决定增益
                    val drx = if (drxEnabled) {
                        drxGain(20.0 * ln(max(rawRms, 1e-9)) / LN10)
                    } else {
                        1.0
                    }
                    if (inverseEncoding) {
                        // v30：目标 = 原始带限 PCM 的包络（门限之后），再按实测器件传函反解
                        val targetG = INV_TARGET_SCALE * rawRms * gateLinear
                        var cent = 0.0
                        var centW = 0.0
                        for (b in 0 until BAND_COUNT) {
                            val p = 10.0.pow(subDb[c][b][k] / 10.0)
                            cent += p * (BAND_LOW[b] + BAND_HIGH[b]) * 0.5
                            centW += p
                        }
                        if (centW > 1e-12) cent /= centW
                        val fHz = chooseInverseFreq(cent, targetG)
                        keyframeFreqIdx[k] = freqToIndex(fHz)
                        val targetAmp = invDevAmpScale(targetG / max(devFreqG(fHz), 1e-9))
                        var d = if (c == 0) invDitherL else invDitherR
                        d += targetAmp
                        val q = d.roundToInt().coerceIn(0, 63)
                        d -= q
                        if (c == 0) invDitherL = d.coerceIn(-2.0, 2.0) else invDitherR = d.coerceIn(-2.0, 2.0)
                        amps[c][k] = q
                    } else {
                        // v37：落地保持期再乘一个线性增益，把冲击能量补回来
                        val impactGain =
                            if (impactKneeT > 0.0) 1.0 + impactKneeT * (IMPACT_KNEE_GAIN - 1.0) else 1.0
                        val steadyLift =
                            if (continuityEnabled && steadyRunFrames >= 4 && lowDominant &&
                                impactKneeT <= 0.0) {
                                10.0.pow(STEADY_LOW_LIFT_DB / 20.0)
                            } else {
                                1.0
                            }
                        // v50：低频持续内容（非冲击）改用帧级 RMS + 4 个 keyframe 同一幅度 + ~60 ms 平滑。
                        // 旧路径每个 keyframe 用 2.5 ms 子窗 RMS，在 47–60 Hz 上相位差就能把 4 档幅度
                        // 拉成忽大忽小（400 Hz 调制）→ 生硬、不连续；DS5 是连续波形直驱，不会有这种调制。
                        // 冲击帧（impactKneeT > 0）不走这里，落地起振/尾音手感保持不变。
                        // v54：连续攻击/砸地这类低频瞬态帧没有达到平稳段（steadyRunFrames < 3），
                        // 必须保留逐 keyframe 的原始幅度；否则会被 10 ms 帧 RMS + 慢平滑压成一块，
                        // 表现为「连击的连续震动变差、最后一击砸地没有冲击感」（影之刃零实测）。
                        // v56：持续低频轰鸣（低起伏、可听、非冲击）即使帧级 RMS 有小抖动也走均匀幅度
                        // 路径，否则逐 2.5 ms 子窗幅度差会把 47 Hz 载波调制成 400 Hz 的“急转”质感。
                        // 攻击/连击帧 rise 大或 t>0，仍走逐 keyframe 原路径。
                        val lowRumble = lowDominant && impactKneeT <= 0.0 &&
                            frameRiseDb <= LOW_RUMBLE_RISE_DB &&
                            frameLevelDb >= LOW_RUMBLE_MIN_LEVEL_DB
                        val lowUniformFrame = lowRumble &&
                            (steadyRunFrames >= LOW_UNIFORM_MIN_STEADY || frameLevelDb <= -14.0)
                        if (!lowUniformFrame) {
                            lowAmpL = -1.0
                            lowAmpR = -1.0
                            lowFracL = 0.0
                            lowFracR = 0.0
                        }
                        if (lowUniformFrame) {
                            val tgt = officialAmp(
                                frameRms * gateLinear * eqLinear * drx * steadyLift,
                                if (freqSmoothed > 0.0) freqSmoothed else 60.0,
                            ).toDouble()
                            // v57：帧级一阶 sigma-delta 抖动，把 6 bit 台阶摊平；4 个 keyframe 同值，
                            // 抖动只发生在帧边界（100 Hz），不引入 400 Hz 幅度调制。
                            if (c == 0) {
                                if (lowAmpL < 0.0) lowAmpL = tgt
                                lowAmpL += (tgt - lowAmpL) * LOW_AMP_SMOOTH
                                val want = lowAmpL + lowFracL
                                val q = want.roundToInt().coerceIn(0, 63)
                                lowFracL = (want - q).coerceIn(-0.5, 0.5)
                                amps[c][k] = q
                            } else {
                                if (lowAmpR < 0.0) lowAmpR = tgt
                                lowAmpR += (tgt - lowAmpR) * LOW_AMP_SMOOTH
                                val want = lowAmpR + lowFracR
                                val q = want.roundToInt().coerceIn(0, 63)
                                lowFracR = (want - q).coerceIn(-0.5, 0.5)
                                amps[c][k] = q
                            }
                            if (c == 0) prevAmpL[k] = amps[c][k] else prevAmpR[k] = amps[c][k]
                            continue
                        }
                        // v61：宽带低频替换帧的幅度补偿。基频被钉到 47 Hz 后，DS5 目标表在
                        // 46.9 Hz 的 −15.7 dB 与 bin1 的 0.55 因子会压掉近 16 dB；补回
                        // LOW_SUBST_GAIN_DB 后，实测满幅单音帧（原 amp≈60）替换后约 amp 20–30，
                        // 可听且不撞 63。
                        val substGain = if (lowSubstituteActive) 10.0.pow(LOW_SUBST_GAIN_DB / 20.0) else 1.0
                        val subRms = rawRms * gateLinear * eqLinear * drx * impactGain * steadyLift * substGain
                        amps[c][k] = officialAmp(subRms, if (freqSmoothed > 0.0) freqSmoothed else 60.0)
                        if (continuityEnabled) {
                            val prev = if (c == 0) prevAmpL[k] else prevAmpR[k]
                            val target = amps[c][k]
                            // v43：冲击起振帧不参与平滑。v42 replay 实测（DS5 原始 PCM 直驱
                            // vs 我们 0x0E 编码）显示：同一段落地 PCM，DS5 的加速度峰值 ≈0.45 m/s²、
                            // 起振 ~10 ms；而我们经「软膝盖」后电平已对齐（预测 0.45 m/s²），
                            // 剩下的差距主要是 0.60 系数的起振爬升把前 1–2 帧削掉。冲击帧直接
                            // 取目标幅度（0→目标一步到位），衰减仍走 0.28 慢放，保持尾音与底噪抑制。
                            val attackBypass = impactKneeT > 0.0 && target > prev
                            // v48：平稳段（连续震动）用更重的平滑与 sub-LSB 抖动，模仿转子马达的连续均匀感
                            // v50：平稳段重平滑只作用于低频持续内容，避免改动走路/中频手感。
                            val steadyRumble = !attackBypass && steadyRunFrames >= 4 && lowDominant
                            val coef = when {
                                attackBypass -> 1.0
                                steadyRumble && target > prev -> 0.35
                                steadyRumble -> 0.20
                                target > prev -> 0.60
                                else -> 0.28
                            }
                            var smoothed = prev + (target - prev) * coef
                            if (target < prev) {
                                // v35 修复：释放方向每帧至少降 1 档。否则 prev=1、target=0 时
                                // smoothed=0.72、roundToInt()=1，会让 1 档永久卡住，表现为
                                // 「走路停下后一直微微震动/底噪」。与静音衰减的 floor 修复同理。
                                smoothed = min(floor(smoothed) + 1.0, (prev - 1).toDouble())
                            }
                            val resArr = if (c == 0) steadyResL else steadyResR
                            if (steadyRumble) {
                                val want = smoothed + resArr[k]
                                val q = want.roundToInt().coerceIn(0, 63)
                                resArr[k] = (want - q).coerceIn(-0.6, 0.6)
                                amps[c][k] = q
                            } else {
                                resArr[k] = 0.0
                                amps[c][k] = smoothed.roundToInt().coerceIn(0, 63)
                            }
                        }
                        if (c == 0) prevAmpL[k] = amps[c][k] else prevAmpR[k] = amps[c][k]
                    }
                }

                // 瞬态检测：相对上一子窗突增
                if (transientsEnabled && transientCount[c] < TRANSIENT_MAX) {
                    val prev = prevSubDb[c][k]
                    if (shapedDb >= TRANSIENT_MIN_DB && shapedDb - prev >= TRANSIENT_RISE_DB) {
                        transientAmp[c][transientCount[c]] = dbToAmp(shapedDb)
                        transientFreq[c][transientCount[c]] = freqIndex
                        transientTime[c][transientCount[c]] = k * (FRAME_MS / KEYFRAME_COUNT)
                        transientCount[c]++
                        totalTransients++
                    }
                }
                prevSubDb[c][k] = shapedDb
            }
        }

        // v58：持续低频轰鸣加 2 倍频分量（−6 dB），补足 DS5 轰鸣段 60–120 Hz 的能量。
        // 只作用于平稳低频路径（非冲击、低起伏、可听电平），奇数 keyframe 换成 2 倍频，
        // 10 ms 内形成「基频 + 谐波」双音；冲击帧/走路/中频路径完全不动。
        var lowHarmonicUsed = false
        val lowRumbleFrame = lowDominant && impactKneeT <= 0.0 &&
            frameRiseDb <= LOW_RUMBLE_RISE_DB && frameLevelDb >= LOW_RUMBLE_MIN_LEVEL_DB
        val lowUniformNow = lowRumbleFrame &&
            (steadyRunFrames >= LOW_UNIFORM_MIN_STEADY || frameLevelDb <= -14.0)
        if (harmonicEnabled && officialAnalysis && !inverseEncoding && lowUniformNow) {
            val baseHz = if (freqSmoothed > 0.0) freqSmoothed else 60.0
            val harmIdx = freqToIndex((baseHz * 2.0).coerceAtMost(234.375))
            var changed = false
            for (c in 0..1) {
                for (k in 1 until KEYFRAME_COUNT step 2) {
                    val a = (amps[c][k] * LOW_RUMBLE_HARMONIC_AMP).roundToInt().coerceIn(0, 63)
                    if (a > 0) {
                        amps[c][k] = a
                        keyframeFreqIdx[k] = harmIdx
                        changed = true
                    }
                }
            }
            lowHarmonicUsed = changed
        }

        // v62：宽带替换帧（v61 把宽带冲刺内容钉成 44–70 Hz 基频）补 2 次/3 次分音。
        // v61 消掉了 349/364 Hz 的高尖单音，但代价是把 60–120 / 120–240 Hz 的能量也一并丢了，
        // 冲刺听起来可能偏“单音”。这里把奇数 keyframe 换成 2 倍频（−6 dB）、
        // 第 3 个 keyframe 换成 3 倍频（−10 dB），10 ms 内形成三个谐波分音；
        // keyframe 顺序 47 / 94 / 141 / 94，纹理更接近 DS5 的宽带轰鸣。
        if (harmonicEnabled && officialAnalysis && !inverseEncoding &&
            lowSubstituteActive
        ) {
            val baseHz = if (freqSmoothed > 0.0) freqSmoothed else 47.0
            val h2 = freqToIndex((baseHz * 2.0).coerceAtMost(234.375))
            val h3 = freqToIndex((baseHz * 3.0).coerceAtMost(234.375))
            for (c in 0..1) {
                for (k in 1 until KEYFRAME_COUNT step 2) {
                    val a = (amps[c][k] * LOW_SUBST_HARMONIC_AMP).roundToInt().coerceIn(0, 63)
                    if (a > 0) {
                        amps[c][k] = a
                        keyframeFreqIdx[k] = h2
                        lowHarmonicUsed = true
                    }
                }
                val a3 = (amps[c][2] * LOW_SUBST_THIRD_AMP).roundToInt().coerceIn(0, 63)
                if (a3 > 0) {
                    amps[c][2] = a3
                    keyframeFreqIdx[2] = h3
                    lowHarmonicUsed = true
                }
            }
        }

        // v44：冲击尾音。真实落地在 PCM 上通常只有 10–30 ms 冲击，随后很快安静；DS5 的音圈
        // 质量块会继续惯性衰减 ~120 ms，而我们的幅度已经归零。这里在冲击帧记录峰值，之后按指数
        // 衰减补低频尾音，把「哒」变「咚」；只在真实内容低于尾音时才补（max 比较），不掩盖新内容。
        val tailNow = SystemClock.elapsedRealtime()
        if (impactKneeT > 0.0) {
            impactTailPeak = maxOf(amps[0].max(), amps[1].max())
            impactTailStartMs = tailNow
            val tailHz = if (freqSmoothed > 0.0) freqSmoothed else 60.0
            impactTailFreqIdx = freqToIndex(tailHz)
            if (impactWideband) {
                // 奇数 keyframe 换成 2 倍频、幅度 60%，10 ms 帧内得到双频点宽频冲击
                val harmIdx = freqToIndex((tailHz * IMPACT_WIDE_HARMONIC).coerceAtMost(234.375))
                for (c2 in 0..1) {
                    for (k in 1 until KEYFRAME_COUNT step 2) {
                        amps[c2][k] = (amps[c2][k] * IMPACT_WIDE_AMP).roundToInt().coerceIn(0, 63)
                        keyframeFreqIdx[k] = harmIdx
                    }
                }
            }
        } else if (impactTailStartMs > 0L) {
            val elapsed = tailNow - impactTailStartMs
            if (elapsed <= IMPACT_TAIL_MS.toLong()) {
                val tailAmp = (impactTailPeak * exp(-elapsed.toDouble() / IMPACT_TAIL_TAU_MS)).toInt()
                if (tailAmp >= IMPACT_TAIL_MIN_AMP) {
                    for (c in 0..1) {
                        for (k in 0 until KEYFRAME_COUNT) {
                            if (amps[c][k] < tailAmp) amps[c][k] = tailAmp
                            if (amps[c][k] > 0) {
                                keyframeFreqIdx[k] = if (impactWideband && k % 2 == 1) {
                                    freqToIndex((if (freqSmoothed > 0.0) freqSmoothed else 60.0) * IMPACT_WIDE_HARMONIC)
                                } else {
                                    impactTailFreqIdx
                                }
                            }
                        }
                    }
                } else {
                    impactTailStartMs = 0L
                    impactTailPeak = 0
                }
            } else {
                impactTailStartMs = 0L
                impactTailPeak = 0
            }
        }

        // v57：低频持续内容（冲刺/滑行轰鸣）结束后的释放尾巴。内容一停我们 10 ms 就归零，
        // 而 DS5 的音圈质量块会继续惯性衰减 ~120–140 ms（replay 实测衰减到 10% 为 121–138 ms），
        // 听感上就是「断」与「绵延」的差别。只在完全安静的帧补尾巴，遇到新内容/冲击立即让位。
        var lowTailUsed = false
        val frameMaxAmpNow = maxOf(amps[0].max(), amps[1].max())
        if (officialAnalysis && !inverseEncoding) {
            if (lowTailLeft > 0) {
                if (frameMaxAmpNow > 0) {
                    if (lowTailLogged) {
                        LimeLog.info("$TAG: 低频释放尾巴 结束（新内容接管）")
                        lowTailLogged = false
                    }
                    lowTailLeft = 0
                    lowTailAmpL = 0.0
                    lowTailAmpR = 0.0
                } else {
                    lowTailLeft--
                    lowTailAmpL *= LOW_TAIL_DECAY
                    lowTailAmpR *= LOW_TAIL_DECAY
                    val aL = lowTailAmpL.roundToInt().coerceIn(0, 63)
                    val aR = lowTailAmpR.roundToInt().coerceIn(0, 63)
                    if (maxOf(aL, aR) >= 1) {
                        for (k in 0 until KEYFRAME_COUNT) {
                            amps[0][k] = aL
                            amps[1][k] = aR
                            keyframeFreqIdx[k] = lowTailFreqIdx
                        }
                        lowTailUsed = true
                        if (!lowTailLogged) {
                            lowTailLogged = true
                            LimeLog.info("$TAG: 低频释放尾巴 开始 amp=${maxOf(aL, aR)} left=$lowTailLeft f=$lowTailFreqIdx")
                        }
                    } else {
                        if (lowTailLogged) {
                            LimeLog.info("$TAG: 低频释放尾巴 结束（衰减到 0）")
                            lowTailLogged = false
                        }
                        lowTailLeft = 0
                    }
                }
            } else if (impactKneeT <= 0.0 && (lowDominant || lowSubstituteActive) && frameMaxAmpNow > 0 &&
                frameLevelDb >= LOW_BAND_SHIELD_MIN_LEVEL_DB) {
                lowTailLogged = false
                lowTailAmpL = amps[0].max().toDouble()
                lowTailAmpR = amps[1].max().toDouble()
                lowTailFreqIdx = freqIndex
                lowTailLeft = LOW_TAIL_FRAMES
            }
        }

        // v38 诊断（只记录，不改手感）：把可能被误判成/应判成冲击的响帧逐条打出来，
        // 用真实游戏日志核对「触发条件、实际幅度、低频占比」是否正确。限速 50 ms。
        if (frameLevelDb >= IMPACT_TRIGGER_DB - 8.0) {
            val nowDiag = SystemClock.elapsedRealtime()
            if (nowDiag - lastImpactDiagLogMs >= 50) {
                lastImpactDiagLogMs = nowDiag
                LimeLog.info("$TAG: 冲击诊断 lvl=%.1f rise=%.1f e0=%.0f e2=%.0f low=%b sub=%b st=%d t=%.2f gain=%.2f m=%.1f a=%.1f f=%.0fHz amp=%d/%d".format(
                    frameLevelDb, frameRiseDb, frameBandEnergy[0], frameBandEnergy[2],
                    lowDominant, lowSubstituteActive, steadyRunFrames, impactKneeT,
                    1.0 + impactKneeT * (IMPACT_KNEE_GAIN - 1.0),
                    lastMusicAttenDb, lastAmbientAttenDb,
                    if (freqSmoothed > 0.0) freqSmoothed else 0.0,
                    maxOf(amps[0].max(), amps[1].max()), amps[0].max()))
            }
        }

        lastBand = dominantBand
        lastTransientCount = totalTransients
        lastInputDbLow = rawMaxDb[0]
        lastInputDbHigh = rawMaxDb[1]
        lastFrequencyHz = if (freqSmoothed > 0.0) freqSmoothed else 0.0

        val keyframes = IntArray(KEYFRAME_COUNT * 2)
        val maxAmp = IntArray(2)
        for (c in 0..1) {
            for (k in 0 until KEYFRAME_COUNT) {
                keyframes[k * 2 + c] = if (highResolution) amps[c][k] else (amps[c].maxOrNull() ?: 0)
                maxAmp[c] = max(maxAmp[c], keyframes[k * 2 + c])
            }
        }
        currentLow = maxAmp[0]
        currentHigh = maxAmp[1]

        val now = SystemClock.elapsedRealtime()
        // gap 必须在下面更新 lastContentMs 之前取：它是“上一段有内容帧”到现在的间隔。
        val gapMs = if (lastContentMs == 0L) Long.MAX_VALUE else now - lastContentMs
        if (currentLow <= 0 && currentHigh <= 0) {
            // 内容刚断：上一帧按指数衰减继续发几帧，避免硬切 0 造成“时有时无”。
            // 衰减到全 0 后返回 null，由 render() 用静音帧维持流（直到 PCM 停送）。
            val dt = (now - prevKeyframeMs).coerceIn(0L, 500L).toDouble()
            val decay = exp(-dt / AMP_RELEASE_MS)
            var any = false
            for (i in prevKeyframes.indices) {
                // 用 floor 而不是 roundToInt：round(0.895 × 2) = 2、round(0.895 × 1) = 1，
                // 衰减会在 1~2 档“卡住”永远不归零。输入早已静音时仍每帧发 amp=1~2 的
                // 残帧，用户听到的就是“走路停下后一直不停的低频底噪”。floor 保证任何
                // 正值每帧至少降 1，必然收敛到 0（约 0.3 s 后进入静音帧）。
                val v = floor(prevKeyframes[i] * decay).toInt()
                keyframes[i] = v
                // 关键：衰减必须逐帧累积。之前只把衰减结果写进 keyframes、没回写
                // prevKeyframes，于是每帧都从同一个旧值乘 0.8 → 幅度永远停在原来的
                // ~80%（菜单里表现为“停不下来”的持续震动，in=-60dB 却一直 amp≈30）。
                prevKeyframes[i] = v
                if (v > 0) any = true
            }
            if (!any) {
                prevKeyframeMs = 0L
                pendingReport = null
                pendingAtMs = 0L
                return
            }
            currentLow = maxOf(keyframes[0], keyframes[2], keyframes[4], keyframes[6])
            currentHigh = maxOf(keyframes[1], keyframes[3], keyframes[5], keyframes[7])
            prevKeyframeMs = now
            lastContentMs = now
        } else {
            for (i in keyframes.indices) prevKeyframes[i] = keyframes[i]
            prevKeyframeMs = now
            lastContentMs = now
        }

        lastReportLow = currentLow
        lastReportHigh = currentHigh

        // duration 恒为窗口长度；v10 用 10 ms 窗口本身缩短脉冲时间形状。
        val durationMs = FRAME_MS
        lastDurationMs = durationMs
        lastGapMs = if (gapMs == Long.MAX_VALUE) -1L else gapMs
        pendingReport = buildReport(
            durationMs, keyframes, freqIndex,
            if ((subwindowFrequency || inverseEncoding || impactTailStartMs > 0L || lowTailUsed || lowHarmonicUsed) && officialAnalysis) keyframeFreqIdx else null,
            if (transientsEnabled) transientCount else IntArray(2),
            transientAmp, transientFreq, transientTime
        )
        pendingAtMs = now
        lastFrameWindowStartMs = windowStartMs
        signalFrameReady(now)
    }

    // ------------------------------------------------------------------
    // v64：官方 Kishi 编码器数学（clean-room 重写）
    // 官方链（EncodeUnderlyingBands）：带通 → (max-min)/2 幅度 → 阈值归一化 →
    // 压缩器 → 频带梯形权重 → 6bit 量化；频率 = 尾部 20 ms 补零 FFT 峰值 bin。
    // ------------------------------------------------------------------
    /** 官方 Butterworth 2 阶带通 biquad 系数（Iir 库语义，单次正向滤波）。 */
    private class OffBiquad(
        val b0: Double,
        val b1: Double,
        val b2: Double,
        val a1: Double,
        val a2: Double
    )

    private val offSections: Array<OffBiquad> by lazy { buildOfficialBandpass() }

    /** 按官方 Iir::Butterworth::BandPassBase::setup(order=2) 的公式算 30–400 Hz 带通。 */
    private fun buildOfficialBandpass(): Array<OffBiquad> {
        val rate = SAMPLE_RATE.toDouble()
        val w1 = max(2.0 * PI * OFFICIAL_BAND_FMIN / rate, 1e-8)
        val w2 = min(2.0 * PI * OFFICIAL_BAND_FMAX / rate, PI - 1e-8)
        val a = cos(0.5 * (w1 + w2)) / cos(0.5 * (w2 - w1))
        val wt = 1.0 / tan(0.5 * (w2 - w1))
        val k1 = wt * wt * (a * a - 1.0) - 1.0
        val k2 = 1.0 + wt * wt * (a * a - 1.0)
        val t = 2.0 * wt * a
        // order=2 的 Butterworth 低通原型只有 1 个极对：θ = π/2 + π/(2·order) = 3π/4
        val theta = PI / 2.0 + PI / 4.0
        val sRe = cos(theta)
        val sIm = sin(theta)
        // g = (1+s)/(1-s)
        val gDen = (1.0 - sRe) * (1.0 - sRe) + sIm * sIm
        val gRe = (1.0 - sRe * sRe - sIm * sIm) / gDen
        val gIm = (sIm * (1.0 - sRe) + (1.0 + sRe) * sIm) / gDen
        // inner = 4·K2·(g²+1) + 8·K1·g
        val g2Re = gRe * gRe - gIm * gIm
        val g2Im = 2.0 * gRe * gIm
        val inRe = 4.0 * k2 * (g2Re + 1.0) + 8.0 * k1 * gRe
        val inIm = 4.0 * k2 * g2Im + 8.0 * k1 * gIm
        // r = sqrt(inner)（复开方，主值）
        val inMag = sqrt(inRe * inRe + inIm * inIm)
        val rRe = sqrt(max((inMag + inRe) * 0.5, 0.0))
        val rIm = sqrt(max((inMag - inRe) * 0.5, 0.0)) * (if (inIm < 0.0) -1.0 else 1.0)
        // D = 2(wt+1) + 2(wt-1)·g
        val dRe = 2.0 * (wt + 1.0) + 2.0 * (wt - 1.0) * gRe
        val dIm = 2.0 * (wt - 1.0) * gIm
        val dDen = dRe * dRe + dIm * dIm
        val numRe = t * (1.0 + gRe)
        val numIm = t * gIm

        fun pole(nRe: Double, nIm: Double): OffBiquad {
            val pRe = (nRe * dRe + nIm * dIm) / dDen
            val pIm = (nIm * dRe - nRe * dIm) / dDen
            // 分子 1 - z^-2 → b0=1,b1=0,b2=-1；分母 1 + c·z^-1 + d·z^-2
            return OffBiquad(1.0, 0.0, -1.0, -2.0 * pRe, pRe * pRe + pIm * pIm)
        }

        val secs = arrayOf(
            pole(numRe + rRe, numIm + rIm),
            pole(numRe - rRe, numIm - rIm)
        )
        // 增益归一化：|H(w0)| = 1（w0 = 2·atan(sqrt(tan(w1/2)·tan(w2/2))))，只缩放第 1 个 biquad
        val w0 = 2.0 * atan(sqrt(tan(w1 / 2.0) * tan(w2 / 2.0)))
        val zRe = cos(-w0)
        val zIm = sin(-w0)
        val z2Re = zRe * zRe - zIm * zIm
        val z2Im = 2.0 * zRe * zIm
        var hRe = 1.0
        var hIm = 0.0
        for (s in secs) {
            val nRe = s.b0 + s.b1 * zRe + s.b2 * z2Re
            val nIm = s.b1 * zIm + s.b2 * z2Im
            val ddRe = 1.0 + s.a1 * zRe + s.a2 * z2Re
            val ddIm = s.a1 * zIm + s.a2 * z2Im
            val dd = ddRe * ddRe + ddIm * ddIm
            val qRe = (nRe * ddRe + nIm * ddIm) / dd
            val qIm = (nIm * ddRe - nRe * ddIm) / dd
            val tRe = hRe * qRe - hIm * qIm
            hIm = hRe * qIm + hIm * qRe
            hRe = tRe
        }
        val hMag = max(sqrt(hRe * hRe + hIm * hIm), 1e-12)
        val g = 1.0 / hMag
        val s0 = secs[0]
        secs[0] = OffBiquad(s0.b0 * g, s0.b1 * g, s0.b2 * g, s0.a1, s0.a2)
        return secs
    }

    /** 官方 PassBandFilter：biquad 级联、单次正向滤波（DF1，零初态）。 */
    private fun officialBandPass(src: DoubleArray, n: Int, dst: DoubleArray) {
        for (si in offSections.indices) {
            val s = offSections[si]
            var x1 = 0.0
            var x2 = 0.0
            var y1 = 0.0
            var y2 = 0.0
            for (i in 0 until n) {
                val xi = if (si == 0) src[i] else dst[i]
                val yi = s.b0 * xi + s.b1 * x1 + s.b2 * x2 - s.a1 * y1 - s.a2 * y2
                x2 = x1
                x1 = xi
                y2 = y1
                y1 = yi
                dst[i] = yi
            }
        }
    }

    /** 官方 FilterTools::Compress（默认压缩机：limit 1.0 / comp 0.5 / ratio 0.5 / γ 3，log 开）。 */
    private fun officialCompress(x: Double): Double {
        val span = OFFICIAL_AMP_COMP + (OFFICIAL_AMP_LIMIT - OFFICIAL_AMP_COMP) * OFFICIAL_AMP_RATIO
        val v = when {
            x <= OFFICIAL_AMP_COMP -> x
            x >= OFFICIAL_AMP_LIMIT -> span
            else -> OFFICIAL_AMP_COMP + (x - OFFICIAL_AMP_COMP) * OFFICIAL_AMP_RATIO
        }
        return ln((OFFICIAL_AMP_LIMIT / span) * v * OFFICIAL_GAMMA + 1.0)
    }

    /** 官方 band_weight：频带梯形权重（fmin/fmax 外 50 Hz 线性过渡）。 */
    private fun officialBandWeight(freq: Double): Double {
        if (freq >= OFFICIAL_BAND_FMAX + 50.0) return 0.0
        val lo = max(OFFICIAL_BAND_FMIN - 50.0, 0.0)
        if (freq <= lo) return 0.0
        if (freq < OFFICIAL_BAND_FMIN) return (freq - lo) / (OFFICIAL_BAND_FMIN - lo)
        if (freq <= OFFICIAL_BAND_FMAX) return 1.0
        return 1.0 + (freq - OFFICIAL_BAND_FMAX) / (-50.0)
    }

    /** 官方单声道分析 → [offChAmpIdx]/[offChFreqIdx]/[offChFreqHz]。 */
    private fun officialAnalyseChannel(c: Int) {
        val n = min(histFilled, OFFICIAL_HIST_LEN)
        if (n <= 0) {
            offChAmpIdx[c] = 0
            offChFreqIdx[c] = 0
            offChFreqHz[c] = 0.0
            return
        }
        val hist = if (c == 0) histL else histR
        var pos = histPos - n
        if (pos < 0) pos += FFT_SIZE
        for (i in 0 until n) {
            offScratch[i] = hist[pos]
            pos++
            if (pos == FFT_SIZE) pos = 0
        }
        officialBandPass(offScratch, n, offFiltered)

        // 幅度：尾部 trunc(rate·window) = 960 样本的 (max-min)/2
        val ampStart = if (n > OFFICIAL_AMP_WIN) n - OFFICIAL_AMP_WIN else 0
        var mn = Double.MAX_VALUE
        var mx = -Double.MAX_VALUE
        for (i in ampStart until n) {
            val v = offFiltered[i]
            if (v < mn) mn = v
            if (v > mx) mx = v
        }
        val ampRaw = 0.5 * (mx - mn)

        // 频率：尾部 min(960, n) 样本补零到 2 的幂后取 FFT 峰值 bin
        val cnt = min(n, OFFICIAL_FRQ_WIN)
        val startF = n - cnt
        var p = 1
        while (p < cnt) p = p shl 1
        val re: DoubleArray
        val im: DoubleArray
        if (p == OFFICIAL_FFT_N) {
            offRe.fill(0.0)
            offIm.fill(0.0)
            re = offRe
            im = offIm
        } else {
            re = DoubleArray(p)
            im = DoubleArray(p)
        }
        for (i in 0 until cnt) re[i] = offFiltered[startF + i]
        fft(re, im)
        var bestK = 0
        var bestMag = -1.0
        val bins = max(1, p / 2)
        for (k in 0 until bins) {
            val mag = 2.0 * sqrt(re[k] * re[k] + im[k] * im[k])
            if (mag > bestMag) {
                bestMag = mag
                bestK = k
            }
        }
        val freq = bestK * SAMPLE_RATE.toDouble() / p

        val fClamped = freq.coerceIn(OFFICIAL_BAND_FMIN, OFFICIAL_BAND_FMAX)
        offChFreqHz[c] = freq
        offChFreqIdx[c] = (127.0 * (fClamped - OFFICIAL_BAND_FMIN) /
            (OFFICIAL_BAND_FMAX - OFFICIAL_BAND_FMIN)).toInt().coerceIn(0, 127)
        // v67：连续高频帧计数（单帧点按 vs 持续爆发）
        val hfNow = offChFreqIdx[c] >= OFFICIAL_HF_GATE_IDX && ampRaw >= OFFICIAL_AMP_THRESHOLD
        offHfRun[c] = if (hfNow) min(offHfRun[c] + 1, 16) else 0
        if (ampRaw < OFFICIAL_AMP_THRESHOLD) {
            offChAmpIdx[c] = 0
        } else {
            var v = (ampRaw - OFFICIAL_AMP_THRESHOLD) / (1.0 - OFFICIAL_AMP_THRESHOLD)
            v = officialCompress(v)
            v *= officialBandWeight(freq)
            if (officialDeviceCompEnabled) {
                // v67：ct6 = ct4 高频修剪 + 持续帧门控（单帧高频点按保持不变）
                if (compTableVersion >= 6) {
                    val scale = when {
                        offHfRun[c] == 0 -> 0.0
                        offHfRun[c] == 1 -> OFFICIAL_HF_GATE_SCALE_FIRST
                        offHfRun[c] == 2 -> OFFICIAL_HF_GATE_SCALE_SECOND
                        else -> 1.0
                    }
                    v *= ds5TargetGatedEqLinear(freq, scale)
                } else {
                    v *= ds5TargetEqLinear(freq)
                }
            }
            v = v.coerceIn(0.0, 1.0)
            offChAmpIdx[c] = floor(v * 63.0 + 0.5).toInt().coerceIn(0, 63)
        }
    }

    /**
     * v64：官方数学编码一帧（10 ms）。
     *
     * 每帧取各声道最近 [OFFICIAL_HIST_LEN] 个 48 k 样本，按官方链算出
     * (amp, freq)，再写进 0x0E 报告（4 个 keyframe 同值；设备 report 只有 1 个 band 槽）。
     * 官方每帧每 actuator 的 freq 可以不同，我们的 0x0E 帧（单 band 槽）只带一个 freq
     * 字段，取幅度较大的那个声道的频点。
     */
    private fun encodeOfficialWindow() {
        appendHistory(accL, accR)
        officialAnalyseChannel(0)
        officialAnalyseChannel(1)
        val now = SystemClock.elapsedRealtime()
        val ampL = offChAmpIdx[0]
        val ampR = offChAmpIdx[1]
        val freqIdx = if (ampR > ampL) offChFreqIdx[1] else offChFreqIdx[0]
        val keyframes = IntArray(KEYFRAME_COUNT * 2) { if ((it and 1) == 0) ampL else ampR }
        val keyframeFreq = IntArray(KEYFRAME_COUNT) { freqIdx }

        lastContentMs = now
        prevKeyframeMs = now
        lastReportLow = ampL
        lastReportHigh = ampR
        lastDurationMs = FRAME_MS
        lastGapMs = -1L
        // v64.2：官方每个 actuator 有独立 freq，这里按声道分别写（不再取 louder 声道共用）
        val chFreq = Array(2) { c ->
            IntArray(KEYFRAME_COUNT) { offChFreqIdx[c] }
        }
        pendingReport = buildReport(
            frameTimeUnits, keyframes, freqIdx, keyframeFreq,
            IntArray(2),
            Array(2) { IntArray(TRANSIENT_MAX) },
            Array(2) { IntArray(TRANSIENT_MAX) },
            Array(2) { IntArray(TRANSIENT_MAX) },
            chFreq
        )
        pendingAtMs = now
        lastFrameWindowStartMs = windowStartMs
        signalFrameReady(now)

        if (officialLogFrames < 80 || officialLogFrames % 200 == 0) {
            LimeLog.info(
                "$TAG: 官方数学 L amp=$ampL f=%.1f→${offChFreqIdx[0]} | R amp=$ampR f=%.1f→${offChFreqIdx[1]} | 帧 idx=$freqIdx"
                    .format(offChFreqHz[0], offChFreqHz[1])
            )
        }
        officialLogFrames++
    }


    /**
     * v64.1 调试：离线跑一遍官方数学链，逐帧写文件（供与 clean-room 参考实现对照）。
     * 不依赖串流/USB；由 [com.limelight.HapticProbeReceiver] 广播触发。
     *
     * 输入：48 kHz / 2ch / 16bit LE raw PCM；每 480 个样本（10 ms）编码一帧。
     * 输出每行：fi ampL ampR fidxL fidxR hzL hzR hex
     */
    fun debugOfflineProbe(pcmFile: java.io.File, outFile: java.io.File, gain: Double = 1.0): Int {
        reset()
        val pcm = pcmFile.readBytes()
        val nSamples = pcm.size / 4
        lastSubmitMs = SystemClock.elapsedRealtime()
        var acc = 0
        var fi = 0
        java.io.BufferedWriter(
            java.io.OutputStreamWriter(java.io.FileOutputStream(outFile), Charsets.UTF_8)
        ).use { out ->
            for (i in 0 until nSamples) {
                val base = i * 4
                val l = readS16(pcm, base) / 32768.0 * gain
                val r = readS16(pcm, base + 2) / 32768.0 * gain
                pushSample(l, r)
                acc++
                if (acc >= FRAME_SAMPLES) {
                    acc = 0
                    val rep = pendingReport
                    pendingReport = null
                    if (rep != null) {
                        out.write(
                            String.format(
                                java.util.Locale.US, "%d %d %d %d %d %.3f %.3f %s",
                                fi, offChAmpIdx[0], offChAmpIdx[1],
                                offChFreqIdx[0], offChFreqIdx[1],
                                offChFreqHz[0], offChFreqHz[1], hexOf(rep)
                            )
                        )
                        out.newLine()
                        fi++
                    }
                }
            }
        }
        return fi
    }

    private fun hexOf(bytes: ByteArray): String {
        val sb = StringBuilder(bytes.size * 2)
        for (b in bytes) {
            val v = b.toInt() and 0xFF
            sb.append("0123456789abcdef"[v ushr 4]).append("0123456789abcdef"[v and 0xF])
        }
        return sb.toString()
    }

    /** amp 全 0 的填充帧：只用来维持 0x0E 流不断，让设备不进入静默/重同步。 */
    private fun buildSilenceReport(): ByteArray {
        lastReportLow = 0
        lastReportHigh = 0
        lastDurationMs = FRAME_MS
        lastGapMs = -1L
        return buildReport(
        FRAME_MS,
        IntArray(KEYFRAME_COUNT * 2),
        freqToIndex(FREQ_MIN),
        null,
        IntArray(2),
        Array(2) { IntArray(TRANSIENT_MAX) },
        Array(2) { IntArray(TRANSIENT_MAX) },
        Array(2) { IntArray(TRANSIENT_MAX) }
        )
    }

    private fun appendHistory(l: DoubleArray, r: DoubleArray) {
        for (i in l.indices) {
            histL[histPos] = l[i]
            histR[histPos] = r[i]
            histPos = (histPos + 1) % FFT_SIZE
            if (histFilled < FFT_SIZE) histFilled++
        }
    }

    /**
     * 2048 点 Hann-FFT 频谱分析。
     *
     * 返回 [minHz, maxHz] 内的**能量重心**（centroid, Hz），同时把谱峰频率写进
     * [lastPeakHz] 供日志对照。用重心而不是单一谱峰：DS5 的触感多是宽带脉冲
     * （脚步、爆炸、碰撞），谱峰会在基波/谐波/噪声 bin 之间跳（真机反馈
     * “有些频点还没对上”），重心则稳定跟随整体能量分布，更接近原始波形的厚度。
     * 返回 0 表示窗口里没有可辨认的能量。
     */
    private fun estimateFrequency(l: DoubleArray, r: DoubleArray, minHz: Double, maxHz: Double): Double {
        if (histFilled < FFT_SIZE / 2) return 0.0
        val re = DoubleArray(FFT_SIZE)
        val im = DoubleArray(FFT_SIZE)
        var wi = histPos
        for (i in 0 until FFT_SIZE) {
            re[i] = (l[wi] + r[wi]) * 0.5 * HANN[i]
            wi = (wi + 1) % FFT_SIZE
        }
        fft(re, im)
        val mag = DoubleArray(FFT_BINS)
        for (b in 0 until FFT_BINS) {
            mag[b] = sqrt(re[b] * re[b] + im[b] * im[b])
        }
        val minBin = max(1, floor(minHz * FFT_SIZE / SAMPLE_RATE).toInt())
        val maxBin = min(FFT_BINS - 2, ceil(maxHz * FFT_SIZE / SAMPLE_RATE).toInt())
        if (maxBin <= minBin) return 0.0

        var sumMag = 0.0
        var sumWeighted = 0.0
        var bestBin = -1
        var bestMag = 0.0
        for (b in minBin..maxBin) {
            sumMag += mag[b]
            sumWeighted += mag[b] * (b * SAMPLE_RATE / FFT_SIZE)
            if (mag[b] > bestMag) {
                bestMag = mag[b]
                bestBin = b
            }
        }
        if (bestBin < 0 || sumMag <= 1e-12) return 0.0
        if (toDb(bestMag / FFT_SIZE) < FREQ_MIN_PEAK_DB) {
            lastPeakHz = 0.0
            return 0.0
        }

        // 谱峰（抛物线插值，仅日志用）
        val left = mag[bestBin - 1]
        val center = mag[bestBin]
        val right = mag[bestBin + 1]
        val denom = left - 2.0 * center + right
        val delta = if (abs(denom) > 1e-12) 0.5 * (left - right) / denom else 0.0
        lastPeakHz = (bestBin + delta.coerceIn(-0.5, 0.5)) * SAMPLE_RATE / FFT_SIZE

        return sumWeighted / sumMag
    }

    /**
     * 官方风格幅度映射（KishiBridgePC `kishi::analyze` 反汇编还原）：
     *   amp = round(clamp(7 × RMS × binFactor, 0, 1) × 63)
     * binFactor 按所选频点档位：最低档（46.875 Hz）0.55、≤ 375 Hz 0.96、再高 0.90。
     *
     * 与旧 [dbToAmp] 的区别：这是**线性 RMS** 直达幅度档，没有 -60 dB 对数铺满、
     * 没有压缩器/频率 EQ；官方就是这样把 DS5 的触感 PCM 直接折算成 63 档。
     */
    private fun officialAmp(rms: Double, freqHz: Double): Int {
        val bin = (freqHz / OFFICIAL_FREQ_STEP_HZ).roundToInt().coerceIn(1, OFFICIAL_FREQ_BINS)
        val factor = when {
            bin == 1 -> 0.55
            bin <= 8 -> 0.96
            else -> 0.90
        }
        val v = (OFFICIAL_RMS_GAIN * rms * factor).coerceIn(0.0, 1.0)
        return (v * 63.0 * strength / 100.0).roundToInt().coerceIn(0, 63)
    }

    /**
     * v28 动态范围扩展曲线：输入电平（dBFS，频带内 RMS）→ 增益。
     * -40 dB 以下 ×0.75（稳态脚步/环境底噪更轻），-30 dB 以上 ×1.55（冲击/落地更实），
     * 中间线性过渡，保证不会出现台阶感。
     */
    private fun drxGain(levelDb: Double): Double {
        if (levelDb <= DRX_LOW_DB) return DRX_LOW_GAIN
        if (levelDb >= DRX_HIGH_DB) return DRX_HIGH_GAIN
        val t = (levelDb - DRX_LOW_DB) / (DRX_HIGH_DB - DRX_LOW_DB)
        return if (t < 0.5) {
            DRX_LOW_GAIN + (1.0 - DRX_LOW_GAIN) * (t * 2.0)
        } else {
            1.0 + (DRX_HIGH_GAIN - 1.0) * ((t - 0.5) * 2.0)
        }
    }

    /**
     * v25 设备频响补偿：按实测反曲线给当前输出频率一个线性增益。
     * 频率落在 46.875×(1..8) 网格上时直接查表，中间按线性插值（对数频率轴）。
     */
    private fun deviceEqLinear(freqHz: Double): Double {
        if (!deviceEqEnabled || freqHz <= 0.0) return 1.0
        val pos = freqHz / OFFICIAL_FREQ_STEP_HZ - 1.0     // 0.0 ≈ 46.875 Hz
        val i = floor(pos).toInt().coerceIn(0, DEVICE_EQ_GAIN_DB.size - 2)
        val t = (pos - i).coerceIn(0.0, 1.0)
        val db = DEVICE_EQ_GAIN_DB[i] + (DEVICE_EQ_GAIN_DB[i + 1] - DEVICE_EQ_GAIN_DB[i]) * t
        return 10.0.pow(db / 20.0)
    }

    /** v66：按版本取当前 DS5 补偿表（1=旧表，2=重新标定表，3/4/5=v66 高频修剪表）。 */
    private fun compTableFor(version: Int): DoubleArray = when (version) {
        3 -> DS5_TARGET_GAIN_DB_V3
        4, 6 -> DS5_TARGET_GAIN_DB_V4
        5 -> DS5_TARGET_GAIN_DB_V5
        2 -> DS5_TARGET_GAIN_DB_V2
        else -> DS5_TARGET_GAIN_DB
    }

    /**
     * v34 DS5 目标模式：按实测 DS5/Kishi 幅度比反曲线给线性增益，让输出加速度形状逼近 DS5。
     * 频率落在 46.875×(1..8) 网格上时直接查表，中间按对数频率线性插值。
     */
    private fun ds5TargetEqLinear(freqHz: Double): Double {
        if (!ds5TargetMode || freqHz <= 0.0) return 1.0
        val table = compTableFor(compTableVersion)
        val pos = freqHz / OFFICIAL_FREQ_STEP_HZ - 1.0
        val i = floor(pos).toInt().coerceIn(0, table.size - 2)
        val t = (pos - i).coerceIn(0.0, 1.0)
        val db = table[i] + (table[i + 1] - table[i]) * t
        return 10.0.pow(db / 20.0)
    }

    /**
     * v67：ct4 高频修剪 + 持续帧门控。scale=0 → 不修剪（按 base 表），
     * scale=1 → 按 ct4 表修剪到底。
     * v67.1：ct7 用 v64 旧表（V1）作 base —— 菜单点按/低频主体恢复到 v64 响度；
     * ct6 仍用 ct2 表作 base。
     */
    private fun ds5TargetGatedEqLinear(freqHz: Double, scale: Double): Double {
        if (!ds5TargetMode || freqHz <= 0.0) return 1.0
        val base = if (compTableVersion == 7) DS5_TARGET_GAIN_DB else DS5_TARGET_GAIN_DB_V2
        val trim = DS5_TARGET_GAIN_DB_V4
        val pos = freqHz / OFFICIAL_FREQ_STEP_HZ - 1.0
        val i = floor(pos).toInt().coerceIn(0, base.size - 2)
        val t = (pos - i).coerceIn(0.0, 1.0)
        val db0 = base[i] + (trim[i] - base[i]) * scale
        val db1 = base[i + 1] + (trim[i + 1] - base[i + 1]) * scale
        val db = db0 + (db1 - db0) * t
        return 10.0.pow(db / 20.0)
    }

    /**
     * v39 落地软膝盖：46.875 Hz 那格从 DS5 表的 −15.7 dB 按 t 线性放开到 −3.0 dB，
     * 其余频点保持 DS5 表不变（走路/中频攻击的补偿曲线完全不动）。
     */
    private fun impactKneeEqLinear(freqHz: Double, t: Double): Double {
        if (freqHz <= 0.0) return 1.0
        val table = compTableFor(compTableVersion)
        val pos = freqHz / OFFICIAL_FREQ_STEP_HZ - 1.0
        val i = floor(pos).toInt().coerceIn(0, table.size - 2)
        val frac = (pos - i).coerceIn(0.0, 1.0)
        val bin1 = table[0] + (IMPACT_KNEE_BIN1_DB - table[0]) * t
        // v47：第二候选频点（93.75 Hz）在冲击时同样放开，其余频点保持 DS5 表。
        val bin2 = table[1] + (IMPACT_KNEE_BIN2_DB - table[1]) * t
        val dbI = when (i) {
            0 -> bin1
            1 -> bin2
            else -> table[i]
        }
        val dbNext = when (i + 1) {
            0 -> bin1
            1 -> bin2
            else -> table[i + 1]
        }
        val db = dbI + (dbNext - dbI) * frac
        return 10.0.pow(db / 20.0)
    }

    // ---- v30：设备逆模型（实测 amp→g 曲线 + 候选频点响应）----

    /** 候选频点在 amp=40 时的加速度（g，线性插值）。 */
    private fun devFreqG(freqHz: Double): Double {
        if (freqHz <= INV_FREQ_HZ[0]) return INV_FREQ_G40[0]
        if (freqHz >= INV_FREQ_HZ[INV_FREQ_HZ.size - 1]) return INV_FREQ_G40[INV_FREQ_G40.size - 1]
        var i = 0
        while (i < INV_FREQ_HZ.size - 2 && freqHz > INV_FREQ_HZ[i + 1]) i++
        val t = (freqHz - INV_FREQ_HZ[i]) / (INV_FREQ_HZ[i + 1] - INV_FREQ_HZ[i])
        return INV_FREQ_G40[i] + (INV_FREQ_G40[i + 1] - INV_FREQ_G40[i]) * t
    }

    /** 实测 amp→相对 scale（以 amp=40 为 1，线性插值）。 */
    private fun devAmpScale(amp: Double): Double {
        if (amp <= INV_AMP[0]) return 0.0
        if (amp >= INV_AMP[INV_AMP.size - 1]) return INV_AMP_SCALE[INV_AMP_SCALE.size - 1]
        var i = 0
        while (i < INV_AMP.size - 2 && amp > INV_AMP[i + 1]) i++
        val t = (amp - INV_AMP[i]) / (INV_AMP[i + 1] - INV_AMP[i])
        return INV_AMP_SCALE[i] + (INV_AMP_SCALE[i + 1] - INV_AMP_SCALE[i]) * t
    }

    /** devAmpScale 的逆：给定目标 scale 反解 6bit 幅度（amp<4 按实测斜率线性外推）。 */
    private fun invDevAmpScale(scale: Double): Double {
        if (scale <= 0.0) return 0.0
        if (scale < INV_AMP_SCALE[1]) return scale * INV_AMP[1] / INV_AMP_SCALE[1]
        if (scale >= INV_AMP_SCALE[INV_AMP_SCALE.size - 1]) return 63.0
        var i = 1
        while (i < INV_AMP_SCALE.size - 2 && scale > INV_AMP_SCALE[i + 1]) i++
        val d = INV_AMP_SCALE[i + 1] - INV_AMP_SCALE[i]
        val t = if (d <= 1e-9) 0.0 else (scale - INV_AMP_SCALE[i]) / d
        return INV_AMP[i] + (INV_AMP[i + 1] - INV_AMP[i]) * t
    }

    /**
     * v30 选频：在 8 个候选点里挑一个既贴近目标谱重心、又能用 6bit 幅度覆盖目标加速度的点。
     * 代价 = |ln(f/centroid)| + 不可达/量化过大惩罚。
     */
    private fun chooseInverseFreq(centroidHz: Double, targetG: Double): Double {
        var best = INV_FREQ_HZ[0]
        var bestCost = Double.MAX_VALUE
        for (i in INV_FREQ_HZ.indices) {
            val f = INV_FREQ_HZ[i]
            val gmax = devFreqG(f) * devAmpScale(63.0)
            var cost = if (centroidHz > 1.0) abs(ln(f / centroidHz)) else abs(ln(f / 60.0))
            if (targetG > 0.75 * gmax) {
                cost += 4.0 * ln(targetG / (0.75 * gmax)) + 2.0
            } else {
                val oneLsb = devFreqG(f) * 0.025   // amp=1 对应的加速度（实测斜率）
                if (oneLsb > 1e-9 && targetG < 3.0 * oneLsb) {
                    cost += 0.8 * ln(3.0 * oneLsb / max(targetG, 1e-9))
                }
            }
            if (cost < bestCost) {
                best = f
                bestCost = cost
            }
        }
        return best
    }

    /**
     * 官方风格选频：只在 `46.875 × bin`（bin = 1..10，≤ 400 Hz）里挑 DFT 能量最强的点。
     * 窗长 20 ms（960 samples，Hann 窗），用旋转递推算 cos/sin 避开每点三角函数的开销。
     * 返回 0.0 表示能量不足（调用方保持上一次频率）。
     */
    @Suppress("UNUSED_PARAMETER")
    private fun officialFrequency(l: DoubleArray, r: DoubleArray): Double =
        officialFrequencyWindow(0)

    /**
     * v51：低频（30–200 Hz）自相关估频。
     *
     * 20 ms DFT 在 60 Hz 上只有 1.2 个周期，能量会在 46.875/93.75 两个候选之间随相位/幅度调制跳变，
     * 而 DS5 目标表在这两格的衰减差 10 dB → 输出幅度忽大忽小。自相关用归一化相关系数找周期，
     * 对幅度调制和相位都不敏感（离线校验：60 Hz 正弦逐帧稳定输出 60.0 Hz）。
     * 为了省算力先把历史降采样 8 倍（6 kHz），在 lag 30…200（30–200 Hz）里找峰。
     *
     * @return 估计频率（Hz）；相关性不足（噪声/静音）时返回 0.0，调用方回退到 DFT 选频。
     */
    private fun lowBandFrequency(): Double {
        val dec = LOW_FREQ_DECIMATION
        val n = min(histFilled, FFT_SIZE) / dec
        if (n < LOW_FREQ_MIN_SAMPLES) return 0.0
        val start = ((histPos - n * dec) % FFT_SIZE + FFT_SIZE) % FFT_SIZE
        val x = DoubleArray(n)
        var mean = 0.0
        for (i in 0 until n) {
            val idx = (start + i * dec) % FFT_SIZE
            x[i] = (histL[idx] + histR[idx]) * 0.5
            mean += x[i]
        }
        mean /= n
        var energy = 0.0
        for (i in 0 until n) {
            x[i] -= mean
            energy += x[i] * x[i]
        }
        if (energy < 1e-10) return 0.0
        val sampleRate = SAMPLE_RATE.toDouble() / dec
        val minLag = max(2, (sampleRate / LOW_FREQ_MAX_HZ).toInt())
        val maxLag = min(n - LOW_FREQ_MIN_SAMPLES / 4, ceil(sampleRate / LOW_FREQ_MIN_HZ).toInt())
        if (maxLag <= minLag) return 0.0
        var bestLag = 0
        var best = -1.0
        for (lag in minLag..maxLag) {
            var dot = 0.0
            var e1 = 0.0
            var e2 = 0.0
            val count = n - lag
            for (i in 0 until count) {
                val a = x[i]
                val b = x[i + lag]
                dot += a * b
                e1 += a * a
                e2 += b * b
            }
            val norm = dot / sqrt(max(e1, 1e-12) * max(e2, 1e-12))
            if (norm > best) {
                best = norm
                bestLag = lag
            }
        }
        if (bestLag <= 0 || best < LOW_FREQ_MIN_CORR) return 0.0
        return (sampleRate / bestLag).coerceIn(LOW_FREQ_MIN_HZ, LOW_FREQ_MAX_HZ)
    }

    /**
     * 官方风格选频（可指定分析窗结束位置，供 v27 每 keyframe 独立选频）。
     * [endOffset] 是分析窗末尾距当前帧末尾的采样数（0 = 当前帧末尾）。
     */
    private fun officialFrequencyWindow(
        endOffset: Int,
        countOverride: Int = OFFICIAL_FREQ_WINDOW,
    ): Double {
        val count = min(countOverride, histFilled)
        if (count < countOverride / 2) return 0.0
        var bestHz = 0.0
        var bestEnergy = 0.0
        for (bin in 1..OFFICIAL_FREQ_BINS) {
            val hz = OFFICIAL_FREQ_STEP_HZ * bin
            if (hz > OFFICIAL_FREQ_MAX_HZ) break
            val w = 2.0 * PI * hz / SAMPLE_RATE
            val cosw = cos(w)
            val sinw = sin(w)
            var cw = 1.0
            var sw = 0.0
            var re = 0.0
            var im = 0.0
            var idx = ((histPos - endOffset - count) % FFT_SIZE + FFT_SIZE) % FFT_SIZE
            for (n in 0 until count) {
                val win = 0.5 - 0.5 * cos(2.0 * PI * n / (count - 1))
                val x = (histL[idx] + histR[idx]) * 0.5 * win
                re += x * cw
                im -= x * sw
                // 旋转递推：c(n+1) = c·cosw − s·sinw，s(n+1) = s·cosw + c·sinw
                val nc = cw * cosw - sw * sinw
                sw = sw * cosw + cw * sinw
                cw = nc
                idx = (idx + 1) % FFT_SIZE
            }
            val energy = re * re + im * im
            if (energy > bestEnergy) {
                bestEnergy = energy
                bestHz = hz
            }
        }
        if (bestEnergy <= 1e-9) return 0.0
        if (continuityEnabled && !subwindowFrequency && lastFreqHz > 0.0 && lastFreqHz != bestHz) {
            if (freqEnergy(lastFreqHz, count, endOffset) >= 0.72 * bestEnergy) bestHz = lastFreqHz
        }
        lastFreqHz = bestHz
        lastPeakHz = bestHz
        return bestHz
    }

    /** 指定频率在「最近 count 个历史采样、结束于 endOffset」窗口里的加窗能量（频率滞回用）。 */
    private fun freqEnergy(hz: Double, count: Int, endOffset: Int): Double {
        val w = 2.0 * PI * hz / SAMPLE_RATE
        val cosw = cos(w)
        val sinw = sin(w)
        var cw = 1.0
        var sw = 0.0
        var re = 0.0
        var im = 0.0
        var idx = ((histPos - endOffset - count) % FFT_SIZE + FFT_SIZE) % FFT_SIZE
        for (n in 0 until count) {
            val win = 0.5 - 0.5 * cos(2.0 * PI * n / (count - 1))
            val x = (histL[idx] + histR[idx]) * 0.5 * win
            re += x * cw
            im -= x * sw
            val nc = cw * cosw - sw * sinw
            sw = sw * cosw + cw * sinw
            cw = nc
            idx = (idx + 1) % FFT_SIZE
        }
        return re * re + im * im
    }

    /**
     * dB 域整形：压缩器 → 频率 EQ → 输出频率边缘滚降。
     * 这一层完全决定了“填什么”(即每帧幅度)，是听感的主要来源。
     */
    private fun shapeDb(db: Double, freqHz: Double): Double {
        var out = db

        // 1) 软膝压缩器（dB 域，gain reduction 带攻放）
        if (compressorEnabled) {
            val over = out - COMP_THRESHOLD_DB
            val targetGr = if (over > 0.0) over * (1.0 - 1.0 / COMP_RATIO) else 0.0
            compGainReductionDb += (targetGr - compGainReductionDb) *
                (if (targetGr > compGainReductionDb) COMP_ATTACK_COEF else COMP_RELEASE_COEF)
            out = out - compGainReductionDb + COMP_MAKEUP_DB
        }

        // 2) 频率 EQ（dB 增益按 log 频率线性插值）
        if (eqEnabled) {
            out += eqGainDb(freqHz)
            out += edgeRolloffDb(freqHz)
        }

        return out
    }

    private fun eqGainDb(freqHz: Double): Double {
        val f = freqHz.coerceIn(EQ_FREQ_HZ.first(), EQ_FREQ_HZ.last())
        for (i in 0 until EQ_FREQ_HZ.size - 1) {
            val f0 = EQ_FREQ_HZ[i]
            val f1 = EQ_FREQ_HZ[i + 1]
            if (f <= f1) {
                val t = (ln(f) - ln(f0)) / (ln(f1) - ln(f0))
                return EQ_GAIN_DB[i] + (EQ_GAIN_DB[i + 1] - EQ_GAIN_DB[i]) * t
            }
        }
        return EQ_GAIN_DB.last()
    }

    /** 输出频率两端各 50 Hz 线性滚降（与官方 profile 的滚降带一致）。 */
    private fun edgeRolloffDb(freqHz: Double): Double {
        if (freqHz <= 0.0) return 0.0
        val lowW = ((freqHz - FREQ_MIN) / EDGE_ROLLOFF_HZ).coerceIn(0.0, 1.0)
        val highW = ((FREQ_MAX - freqHz) / EDGE_ROLLOFF_HZ).coerceIn(0.0, 1.0)
        val w = min(lowW, highW)
        if (w >= 1.0) return 0.0
        val db = 20.0 * log10(max(w, 1e-3))
        return max(db, EDGE_FLOOR_DB)
    }

    private fun freqToIndex(hz: Double): Int {
        if (!hz.isFinite() || hz <= 0.0) return 0
        return ((hz - FREQ_MIN) / FREQ_RANGE * 127.0).roundToInt().coerceIn(0, 127)
    }

    private fun toDb(x: Double): Double = if (x <= 1e-7) MIN_LEVEL_DB else 20.0 * ln(x) / LN10

    /**
     * dB → 0..63 幅度档位。
     *
     * 用**线性振幅**映射（`10^(dB/20)`），而不是把 -60..0 dB 均匀铺满 63 档：
     * 6 bit 幅度的物理意义就是线性振幅，DS5 播放 -24 dBFS 的触感只有约 6% 振幅；
     * 之前按 dB 均匀铺满会把游戏菜单里 -26 dB 的音乐放成 55% 振幅，听起来就是“乱震”。
     */
    private fun dbToAmp(db: Double): Int {
        if (db < NOISE_GATE_DB) return 0
        // v2（用户认可的手感）映射：-60..0 dB 均匀铺满 63 档（≈1 dB/档）。
        val norm = ((db - MIN_LEVEL_DB) / -MIN_LEVEL_DB).coerceIn(0.0, 1.0)
        val gain = strength / 100.0
        return (63.0 * norm * gain).roundToInt().coerceIn(0, 63)
    }

    /**
     * 打包 0x0E 报告（位流与 rumblebridge / OEM 客户端 官方解码器逐位一致）：
     * 7bit duration
     * + 每声道：1bit band present（**恒为 1**）+ 4×(6bit amp + 7bit freq)
     * + 每声道：2bit transient 槽 present（[transientsEnabled] 时才是 1 + 6bit amp + 7bit freq + 7bit time）
     * = 117 bit（瞬态关闭）→ 15 字节帧，报告长度 20B。
     *
     * 注意：官方结构里**没有** “无更多 band 槽” 这一位。早先多写这一位会让每声道
     * 从 55bit 变成 56bit，右声道在设备上整体错位一位（present/keyframe 全乱）。
     */
    private fun buildReport(
        durationMs: Int,
        keyframes: IntArray,
        freqIndex: Int,
        keyframeFreq: IntArray?,
        transientCount: IntArray,
        transientAmp: Array<IntArray>,
        transientFreq: Array<IntArray>,
        transientTime: Array<IntArray>,
        channelFreq: Array<IntArray>? = null
    ): ByteArray {
        val buffer = ByteArray(REPORT_CAPACITY)
        // 头：报告号 2 / 长度占位 / 0 / 1 / 命令 0x0E
        buffer[0] = 2
        buffer[2] = 0
        buffer[3] = 1
        buffer[4] = 0x0E
        val writer = BitWriter(buffer, 40)
        writer.put(durationMs.coerceIn(0, 127), 7)

        for (c in 0 until 2) {
            // ---- band 槽：设备 report 只给 1 个槽；present 恒 1（present=0 时设备不读 keyframe，后续位错位）----
            writer.put(1, 1)
            for (k in 0 until KEYFRAME_COUNT) {
                writer.put(keyframes[k * 2 + c].coerceIn(0, 63), 6)
                val kf = channelFreq?.get(c)?.get(k)
                    ?: keyframeFreq?.get(k) ?: freqIndex
                writer.put(kf.coerceIn(0, 127), 7)
            }

            // ---- transient 槽：固定 2 个，每个 1bit present（不连续则 0）----
            for (t in 0 until TRANSIENT_SLOTS) {
                if (t < transientCount[c]) {
                    writer.put(1, 1)
                    writer.put(transientAmp[c][t].coerceIn(0, 63), 6)
                    writer.put(transientFreq[c][t].coerceIn(0, 127), 7)
                    writer.put(transientTime[c][t].coerceIn(0, (durationMs - 1).coerceAtLeast(0)), 7)
                } else {
                    writer.put(0, 1)
                }
            }
        }

        val frameBits = writer.bitsWritten - 40
        val frameBytes = (frameBits + 7) / 8
        buffer[1] = (4 + frameBytes).toByte()
        return buffer.copyOf(5 + frameBytes)
    }

    /** 频点索引 → 设备实际振动频率（设备报告 30–400 Hz 线性映射，rumblebridge 实测吻合）。 */
    fun indexToHz(index: Int): Double =
        FREQ_MIN + FREQ_RANGE * index.coerceIn(0, 127) / 127.0

    /**
     * 频响标定用：固定幅度 + 固定频点的扫频帧（4 个 keyframe 同值，瞬态槽全 0）。
     * 位流与 [buildReport] 完全一致，只绕过 PCM 分析，让外部（加速度计）测器件响应。
     */
    fun buildSweepReport(amp: Int, freqIndex: Int, durationMs: Int = FRAME_MS): ByteArray {
        val a = amp.coerceIn(0, 63)
        val idx = freqIndex.coerceIn(0, 127)
        val keyframes = IntArray(KEYFRAME_COUNT * 2) { a }
        return buildReport(
            durationMs.coerceIn(1, 127),
            keyframes,
            idx,
            null,
            IntArray(2),
            Array(2) { IntArray(TRANSIENT_MAX) },
            Array(2) { IntArray(TRANSIENT_MAX) },
            Array(2) { IntArray(TRANSIENT_MAX) }
        )
    }

    // ------------------------------------------------------------------
    // DSP 基元
    // ------------------------------------------------------------------

    /** 一阶高通（DC 阻断）。 */
    private class OnePoleHighPass(fc: Double) {
        private val a = exp(-2.0 * PI * fc / SAMPLE_RATE)
        private var xPrev = 0.0
        private var yPrev = 0.0
        fun reset() { xPrev = 0.0; yPrev = 0.0 }
        fun process(x: Double): Double {
            val y = a * (yPrev + x - xPrev)
            xPrev = x
            yPrev = y
            return y
        }
    }

    /** RBJ 双二阶（低通 / 带通）。 */
    private class Biquad private constructor(
        private val b0: Double, private val b1: Double, private val b2: Double,
        private val a1: Double, private val a2: Double
    ) {
        private var x1 = 0.0
        private var x2 = 0.0
        private var y1 = 0.0
        private var y2 = 0.0

        fun reset() { x1 = 0.0; x2 = 0.0; y1 = 0.0; y2 = 0.0 }

        fun process(x: Double): Double {
            val y = b0 * x + b1 * x1 + b2 * x2 - a1 * y1 - a2 * y2
            x2 = x1; x1 = x
            y2 = y1; y1 = y
            return y
        }

        companion object {
            fun lowPass(fc: Double): Biquad {
                val w0 = 2.0 * PI * fc / SAMPLE_RATE
                val cosw = cos(w0)
                val alpha = sin(w0) / (2.0 * BIQUAD_Q)
                val a0 = 1.0 + alpha
                return Biquad(
                    (1.0 - cosw) / 2.0 / a0,
                    (1.0 - cosw) / a0,
                    (1.0 - cosw) / 2.0 / a0,
                    -2.0 * cosw / a0,
                    (1.0 - alpha) / a0
                )
            }

            /** RBJ 带通（constant 0 dB peak gain），Q 由带宽 (fHigh-fLow) 决定。 */
            fun bandPass(fc: Double, fLow: Double, fHigh: Double): Biquad {
                val w0 = 2.0 * PI * fc / SAMPLE_RATE
                val bw = max(1.0, fHigh - fLow)
                val q = (fc / bw).coerceIn(0.3, 8.0)
                val cosw = cos(w0)
                val alpha = sin(w0) / (2.0 * q)
                val a0 = 1.0 + alpha
                return Biquad(
                    alpha / a0,
                    0.0,
                    -alpha / a0,
                    -2.0 * cosw / a0,
                    (1.0 - alpha) / a0
                )
            }
        }
    }

    /** 迭代 radix-2 FFT（原地）。 */
    private fun fft(re: DoubleArray, im: DoubleArray) {
        val n = re.size
        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while (j and bit != 0) {
                j = j xor bit
                bit = bit shr 1
            }
            j = j xor bit
            if (i < j) {
                val tr = re[i]; re[i] = re[j]; re[j] = tr
                val ti = im[i]; im[i] = im[j]; im[j] = ti
            }
        }
        var len = 2
        while (len <= n) {
            val ang = -2.0 * PI / len
            val wr = cos(ang)
            val wi = sin(ang)
            var i = 0
            while (i < n) {
                var curR = 1.0
                var curI = 0.0
                val half = len / 2
                for (k in 0 until half) {
                    val ur = re[i + k]
                    val ui = im[i + k]
                    val vr = re[i + k + half] * curR - im[i + k + half] * curI
                    val vi = re[i + k + half] * curI + im[i + k + half] * curR
                    re[i + k] = ur + vr
                    im[i + k] = ui + vi
                    re[i + k + half] = ur - vr
                    im[i + k + half] = ui - vi
                    val nr = curR * wr - curI * wi
                    curI = curR * wi + curI * wr
                    curR = nr
                }
                i += len
            }
            len = len shl 1
        }
    }

    private class BitWriter(private val buffer: ByteArray, private val startBit: Int) {
        var bitsWritten = startBit
            private set

        fun put(value: Int, count: Int) {
            for (i in count - 1 downTo 0) {
                if ((value shr i) and 1 != 0) {
                    val idx = bitsWritten / 8
                    if (idx < buffer.size) {
                        buffer[idx] = (buffer[idx].toInt() or (0x80 shr (bitsWritten % 8))).toByte()
                    }
                }
                bitsWritten++
            }
        }
    }
}
