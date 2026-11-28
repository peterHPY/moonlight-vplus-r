# Kishi 0x0E 开源编码器：官方编码器逆向 + 自研实现

> 适用对象：Razer Kishi Ultra（1532:071a）0x0E HD 触感通道。
> 相关文档：[`PEASYO-DENISE-ANALYSIS.md`](PEASYO-DENISE-ANALYSIS.md)（OEM 客户端 链路逆向）、
> [`DS5-HAPTICS-RECONSTRUCTION.md`](DS5-HAPTICS-RECONSTRUCTION.md)（DS5 vs Kishi 信号链对比）。
> 许可证：本仓库 GPL-3.0。本文只记录**协议事实与算法结构**，不含任何 Razer / Interhaptics 代码，
> 也不链接 `OEM SDK 库` / `OEM 编码库`。

> **定稿说明（v64–v68）**：本仓库最终发货的是 **§8「定稿实现：官方数学链」**，
> 它是对官方编码器数学的 clean-room 重实现，产出与官方 `OEM 编码库` 逐字节一致。
> §4–§7 描述的是早期自研实验链（3 带 Goertzel + dB 压缩器 + 瞬态检测），
> 现在保留为 `officialMathEnabled=false` 时的 A/B 对照，不再是默认路径。
> DS5 频响补偿与标定方法见
> [`DS5-HAPTICS-CAPTURE-CALIBRATION.md`](DS5-HAPTICS-CAPTURE-CALIBRATION.md)。

## 1. 一句话结论

官方 `OEM 编码库` 的 15 字节 payload = **7 bit 帧时长 + 每声道（1 bit band present +
4 × (6 bit 幅度 + 7 bit 频率) + 2 bit 尾部标志）**，共 117 bit；其中 4 个 `(amp,freq)`
是**同一帧内按时间顺序排列的包络关键帧（keyframe）**，不是 4 个同时发声的频带。

我们此前的渲染器把 4 个 Goertzel 频带当成 4 个"同时发生"的槽塞进这 4 个 keyframe，
于是帧内出现频率跳变，听感是"糊、噪、没有层次"。这是 A1–A3（静音帧不下发、present 位、
自适应时长）之后仍然不像 DS5 的**根本原因**。

因此本轮做的是：按官方编码器的**真实语义**重写一个完全开源的编码器，
`RazerKishiOpenHapticsEncoder.kt`，替换 PCM 路径。

## 2. 位流规格（反汇编确认）

来源：`OEM 编码库`（538,384 B，未 strip）的
`Protocol::BitstreamWriter::*`、`Protocol::ActuatorBitstream::*`、
`Protocol::InterhapticsHapticProtocolBitstream::*`、`Devices::DeviceReport::GenerateBitstreamStructure`。

| 原语 | 行为 |
| --- | --- |
| `WriteBits(v, n)` | MSB-first 打包；溢出返回错误码 `155 (0x9B)` |
| `WriteTime(u8)` | 钳到 `0x7F`，写 **7 bit** |
| `WriteAmplitude(double)` | `round(amp * 63.0)`，钳 63，写 **6 bit**（常量 `0x404F800000000000` = 63.0） |
| `WriteFrequency(f, fmin, fmax)` | `idx = trunc((f - fmin) * 127.0 / (fmax - fmin))`，钳 127，写 **7 bit**（常量 `0x405F800000000000` = 127.0） |
| `WriteFlag(bool)` | 1 bit |

设备 report 给出 `FrequencyMin=30`、`FrequencyMax=400`，所以

```
f(idx) = 30 + (400 - 30) / 127 * idx = 30 + 2.9134 * idx      (idx 0..127)
idx(f) = round((f - 30) / 370 * 127)
```

这正是 rumblebridge 实测"索引 10 ≈ 59 Hz 最狠、索引 35 ≈ 132 Hz 次峰"的线性拟合。

### 帧内结构

`ActuatorBitstream` 的内存布局（反汇编偏移）：

| 偏移 | 内容 |
| --- | --- |
| `0x00` | `vector<optional<tuple<double amp, double freq, u8 timeMs>>>` **transients** |
| `0x28 / 0x2c` | `fmin / fmax` |
| `0x30` | `vector<optional<vector<pair<double amp, double freq>>>>` **bands**（每个 band = 若干 keyframe） |
| `0x48` | `GetKeyframeCount()` 返回的 keyframe 数 |

`ActuatorBitstream::WriteBuffer` 的写出顺序：

1. **bands**：每个 band 先写 1 bit present；present 则把该 band 的每个 keyframe 依次写
   `WriteAmplitude` + `WriteFrequency`（**没有时间位**——band 内 keyframe 均分整帧时长）；
2. **transients**：每个槽先写 1 bit present；present 则 `WriteAmplitude` + `WriteFrequency` +
   `WriteTime`（帧内偏移，ms）。

`GetPayloadSize`：bands 每槽 `+1` bit、每个 present keyframe `+13` bit；transients 缺席 `+1` bit、
present `+21` bit（1+6+7+7）。

`InterhapticsHapticProtocolBitstream::WriteBuffer`：先 `WriteTime(frameLength)`，再逐个 actuator
（stride `0x50`）。所以

```
payload_bits = 7 + Σ_actuator (1 + bands[keyframe] * 13 + transients_flags)
```

设备 report 的 `StreamCharacteristics` 是 `Bands=3, Points=4, Transients=2`；但
`GenerateBitstreamStructure` 是**按 report 的原始字段重建位流结构**的（`ActuatorBitstream(w1,w2,w3)`
= band 槽数 / keyframe 数 / transient 槽数）。实测可工作的帧等价于
**band 槽 = 1、keyframe = 4、transient 槽 = 2**：

```
7 + 2 * (1 + 4*13 + 1 + 1) = 117 bit = 15 B  (120 bit 容量，余 3 bit 填充)
```

和 `0213 0001 0e …` 实测帧、OEM 客户端 `decode15BytePayload`、rumblebridge `stream_frame()` 三者逐位一致。

> 注意 report 里的 `Bands=3` 是编码器内部要分析的"底层频带数"（underlying bands），
> 分析完**合并**成 1 个 band 输出——这才是 `OEM 编码库` 里 `EncodeUnderlyingBands`
> 循环处理多个 band、却只 `AddBand` 若干次的原因。

## 3. 官方编码器做了什么

`Encoder::InterhapticsEncoder::EncodeHapticSignal(double* signal, len, duration, Profile*,
ActuatorBitstream*)`：

```
if (profile->transients_enabled > 0)  EncodeTransients(signal, len, duration, out, profile);
                                      EncodeUnderlyingBands(signal, duration, out, profile);
```

`EncodeUnderlyingBands`（368 行）对每个 underlying band：

1. `FilterTools::PassBandFilter(window, durationSamples, fLow, fHigh, 15)` —— 带通取包络；
2. `SearchMaxAmplitude(window, len, threshold, duration, &amp)`；
3. `SearchMaxFrequency(window, len, minFreq, duration, &freq)`；
4. 频率输出范围重映射（`[fLow,fHigh]` → `[outLow,outHigh]`）；
5. 幅度阈值归一化 `(amp-thr)/(1-thr)`；
6. EQ（`IngestHapticEQ` 注入的频响表，按频率查表乘增益）；
7. `FilterTools::Compress(amp, CompressorProfile)`；
8. 频率边缘滚降：在 `fLow-50` / `fHigh+50` 上各做 50 Hz 线性过渡；
9. `amp *= profileGain * bandVolume`，clamp `[0,1]`；
10. **把同一个 `(amp,freq)` 用 SIMD `dup` 填满 `GetKeyframeCount()` 个 keyframe**，`AddBand()`。

`EncodeTransients`：`FilterTools::StopBandFilter` + `Iir::Cascade` 取瞬态包络 →
`AddTransient((amp, freq, timeMs))`，最多 2 个/帧。

这里有两个**公开实现与官方实现的关键差异**：

* 官方每帧的 4 个 keyframe 是同一个值（`dup`）——也就是说官方在"帧内包络"上并没有比我们
  也好多少，它靠的是 **50 帧/秒 × 帧内常数**；
* 官方真正的信息量在**带通包络 + 压缩器 + EQ + 瞬态**，而不在"4 个频带"。

这解释了为什么 OEM 客户端（直接用官方编码器）手感好，而我们"4 频带塞 keyframe"手感糊：
不是位流写错，是**语义用反了 + 少了压缩/EQ/包络整形**。

## 4. 自研开源编码器设计

文件：`app/src/main/java/com/limelight/binding/input/haptics/RazerKishiOpenHapticsEncoder.kt`
（独立实现，GPL-3.0）。

### 4.1 为什么不直接照抄官方

* 官方 `Profile` 参数（`encoderParamsJson`）由 Razer 服务器 / App 资产下发，我们拿不到；
* 官方是闭源 `.so`，不能进 GPL 仓库；
* 官方逐帧 `dup` 的做法在 20 ms 帧上仍是 50 Hz 包络带宽，我们可以在不违反协议的前提下
  做得更好：**帧内 4 个 keyframe 填 4 个 5 ms 子窗的真实包络值**（协议允许，设备按时间插值）。

### 4.2 信号链

```
主机 PCM (48 kHz / 2ch / 16bit LE)
  → 一阶高通 20 Hz ×2（去 DC / 去亚音）
  → RBJ 低通 420 Hz（DS5 触感带上限，抑制可听噪声）
  → 带通包络组：3 个带（30–80 / 80–180 / 180–400 Hz）× 每声道
        RBJ 带通 → 峰值包络（attack ≈1.4 ms / release ≈15 ms）
  → 20 ms 帧切 4 个 5 ms 子窗，每子窗挑最强带 → 得到 4 个真实包络 keyframe
  → dB 域整形：软膝压缩器（-18 dB / 3:1 / +6 dB makeup，gain reduction 带攻放）
        → 频率 EQ 表（30/60/120/220/320/400 Hz）
        → 输出频率边缘滚降（30 Hz 与 400 Hz 两端各 50 Hz 线性过渡，下限 -18 dB）
  → dB 映射：-60 dB..0 dB → 0..63（1 dB/档，噪声门 -54 dB）
  → 2048 点 Hann-FFT（42.7 ms 历史）在"本帧最强带"的频率范围内取谱峰，
     抛物线插值得亚 bin 频率；谱峰占比 < 6% 或 <-48 dB 时沿用上一帧频率（平滑 0.55）
  → 瞬态检测（子窗 dB 相对上升 ≥10 dB 且 ≥-36 dB）→ 最多 2 个瞬态槽（默认关闭）
  → 位流打包（上一节结构）
  → 0x0E 报告（默认 [02][13][00][01][0E] + 15B payload；开启瞬态后帧变长、长度字节同步）
```

与旧链路的差别：

| 项 | 旧（Ds5HapticsAnalyzer + Renderer） | 新（开源编码器） |
| --- | --- | --- |
| 频率分辨率 | 4 个固定 Goertzel 频点 | 30–400 Hz 全带 FFT 谱峰（≈23 Hz/bin） |
| 帧内包络 | 4 个"频带"塞 4 个槽（同时发声） | 4 个 5 ms 子窗的真实包络点（顺序） |
| 幅度 | `raw*6 → ^0.6`，0.153 即削顶（31.6 dB） | -60..0 dB 对数映射（1 dB/档） |
| 归一化 | 按窗内 max 逐窗归一（破坏绝对对比） | 绝对 dB，不归一 |
| 左右 | 弱侧补底 60% 镜像 | 完全独立 |
| 余震 | 170 ms 峰值锁定 + 90 ms hold | 无锁定；帧 duration 20 ms，静音不下发 |
| 瞬态 | 恒 0 | 保留槽位，默认不下发（待真机验证格式） |

### 4.3 安全默认值

* `highResolution = true`：4 keyframe 用子窗真实值；关掉即退化为"每帧单值"（对照组）。
* `transientsEnabled = false`：`Transients=2` 槽的确切写法只在反汇编里见过，
  真机未验证；写错可能导致整帧被设备丢弃，因此默认按已验证的"无瞬态"发。
* 静音帧不下发（A1），帧自带 `durationMs=20`，设备播完自然静音。

### 4.4 接入点

* `RazerKishiHapticsSink0E.openEncoderEnabled = true`（默认）：PCM 走新编码器；
  置 false 则退回旧的 `analyzer + renderer` 路径（保留作 A/B 对照）。
* `RazerKishiHapticsSink0E.setHapticsStrength()` 同时设置 `renderer.strength` 与
  `openEncoder.strength`。
* USB 层、接口选择、首帧自检、静音/断流处理不变。

### 4.5 官方编码器结构 ↔ 本项目实现对照

| 官方（`OEM 编码库`，反汇编得到的结构） | 本项目实现（`RazerKishiOpenHapticsEncoder.kt`） | 状态 |
| --- | --- | --- |
| `underlying_bands.bands[]`：每带 `frequency_range` / `output_frequency_range` / `amplitude_window_length` / `frequency_window_length` / `minimal_amplitude_threshold` / `volume` | `BAND_COUNT=3` 的带通包络组（`BAND_LOW={30,80,180}`、`BAND_HIGH={80,180,400}`），每带独立 RBJ 带通 + 峰值包络；子窗挑最强带 | ✅ 已实现（单带输出，3 带用于分析/选带） |
| `FilterTools::PassBandFilter` + `SearchMaxAmplitude` + `SearchMaxFrequency` | 每带带通 → 4 子窗包络；频率用该带范围内的 2048 点 FFT 谱峰 + 抛物线插值 | ✅ 等价实现 |
| `FilterTools::Compress(amp, CompressorProfile)`：`amp_limit` / `amp_comp` / `amp_comp_ratio` / `gamma` | dB 域软膝压缩器：`COMP_THRESHOLD_DB=-18`、`COMP_RATIO=3.0`、`COMP_MAKEUP_DB=+6`，gain-reduction 带攻放（0.50 / 0.05） | ✅ 已实现（参数待标定） |
| `haptic_EQ.keyframes`（频率→增益） | `EQ_FREQ_HZ={30,60,120,220,320,400}`、`EQ_GAIN_DB={-1.0,-1.5,0.5,1.0,0.0,-1.5}`，log 频率线性插值 | ✅ 已实现（数值待标定） |
| 输出频率边缘 50 Hz 滚降（频带上下沿过渡带） | `edgeRolloffDb()`：30 Hz 与 400 Hz 两端各 `EDGE_ROLLOFF_HZ=50` 线性过渡，下限 `-18 dB` | ✅ 已实现 |
| `transients.volume/prominence/duration` + `AddTransient(amp, freq, 帧内 time)`（2 槽） | 子窗 dB 突增检测（≥`TRANSIENT_RISE_DB=10` 且 ≥`TRANSIENT_MIN_DB=-36`），最多 2 个槽，写 `1bit present + 6bit amp + 7bit freq + 7bit time`；`transientsEnabled=false` 默认关闭 | ⚠️ 代码已实现，格式待真机验证 |
| `ActuatorBitstream::WriteBuffer`：band 槽写 `amp+freq`（无时间位），transient 槽写 `amp+freq+time` | `buildReport()` 按同一顺序打包；报告长度字节随帧长自适应（默认 15B ↔ 19） | ✅ 逐位兼容 |
| `GenerateBitstreamStructure`：槽数由 device report 的 `StreamCharacteristics` 决定（Kishi：Bands=1 / Points=4 / Transients=2） | 固定 1 个 band 槽 × 4 keyframe × 2 transient 槽 = `7+2×(53+2)=117 bit` | ✅ 与 rumblebridge / OEM 客户端 解码器一致 |

安全开关（都是 `@Volatile`，可在真机上逐项 A/B）：`multibandEnabled=true`（3 带分析）、
`compressorEnabled=true`、`eqEnabled=true`、`highResolution=true`、`transientsEnabled=false`。

## 5. 真机验证清单

1. 装机后看日志：`RazerKishiHaptics0E: 写帧 amp=x/y enc=open f=NNHz hex=…`
   —— `enc=open` 表示走新编码器；`f=` 是当前谱峰频率。
2. `Sunshine` 日志确认 `mode=authored pcm`、`raw-pcm-chunks>0`（P0 已修，见 PEASYO 文档）。
3. 手感对照（同一段游戏音频）：
   * 低鼓/爆炸：下潜更深（60–110 Hz 走满 6 bit），不再"糊成一片"；
   * 金属/枪栓：高频谱峰能到 240–380 Hz，不再全被压到 130 Hz；
   * 左右：单侧事件不再"两边一起响"；
   * 静音间隙：完全静音（无 50 帧/秒静音帧）。
4. 若出现"整段不震"，优先怀疑帧结构被拒：把 `transientsEnabled` 保持 false，
   检查 hex 是否为 `021300010e` 开头、总长 20B。

## 6. 参考

* Mokomis/rumblebridge（MIT）：<https://github.com/Mokomis/rumblebridge> —— 15B 帧与 90B Protocol 2.5 帧的独立实现，本文对位流结构的实测印证来自它。
* AlkaidLab/moonlight-harmony（GPL-3.0）：鸿蒙侧 0x0E 实现与设备行为记录。
* 本文的协议结论来自本仓库对 `OEM 编码库`（Razer/Interhaptics 专有）的**独立反汇编分析**，
  仅使用其中的协议常量与结构语义，未复制任何代码。

## 7. 开源生态与许可证（调研结论）

### 7.1 帧格式已有两份互相独立的开源实现

| 项目 | 许可证 | 与本文的关系 |
| --- | --- | --- |
| Mokomis/rumblebridge | MIT | 单带最小帧（1 band × 4 点、无瞬态），与我们的 117 bit 帧逐位一致 |
| Winkless213/wolverine-ds5 | GPL-3.0 | `sensa_frame.py` 给出**完整**布局：最多 **3 个带 × 4 点**，最多 **2 个瞬态**（6bit 幅度 + 7bit 频率 + 7bit 帧内时间），帧长上限 **52 B** |

wolverine 的解码器读法与我们的写帧完全对应：

```
7bit duration
每声道：for 3 个槽: 1bit present? -> 4 × (6+7)bit   // band 槽
        for 2 个槽: 1bit present? -> (6+7+7)bit     // transient 槽
```

也就是说我们单带帧末尾的两位 = “第 2 个 band 槽缺席” + “第 1 个 transient 槽缺席”。
**由此确认单带帧结构无歧义**；多带/瞬态帧的 `len` 字节应为 `4 + frame_len`（帧长 15..52）。

### 7.2 可复用组件（按许可证）

* **可直接依赖/移植**：rumblebridge（MIT）、wolverine-ds5（GPL-3.0，与本仓库同许可）、
  MPEGGroup/HapticReferenceSoftware（BSD-3，PCM→频带分解 + 关键帧 + 码率控制）、
  meta/haptics-studio（MIT，audio-to-haptics DSP）、AOSP HapticGenerator（Apache-2.0，实时效果链）、
  kissfft/pffft（BSD 系，实时 FFT）。
* **只能读协议事实、不能抄代码**：Geocld/OEM 客户端（**AGPL-3.0**，与 GPL-3.0 单向不兼容）。
* 不宜引入：Essentia（AGPL）、JUCE（AGPL/商业）。

### 7.3 尚未解决、需要真机标定的问题

1. **多带/瞬态帧在 Kishi Ultra 上是否被接受**：现有实测来自 Wolverine V3 Pro（Sage T1），
   Kishi Ultra 是 Kishi Ultra，固件行为未见公开验证 —— 这是 v2 的最大风险。
2. **幅度码预算**：多带时各带 6bit 幅度是否共享 63 的总预算（求和 or 取最大），未验证。
3. **频率码在 150 Hz 以上段的精确映射**：`30 + 2.9·code` 只在少数点被实测。
4. **瞬态 `time_ms` 语义**：帧内相对时间还是绝对、0 是否立即生效。
5. 专利：Go Touch VR / WYVRN 的 US 12,724,488 B2（分层触觉编码）。我们只发固定码本位流、
   不做分层参数化解码，大概率不落入其权利要求，但商用前应自查。

### 7.4 v2 路线（待真机验证后再做）

保持单带 15B 帧作为**已工作的基线**（当前版本），然后按以下顺序叠加：

1. 3 个 band 槽（30–80 / 80–180 / 180–400 Hz），每带 4 个 5 ms 子窗包络点；
2. 2 个 transient 槽（瞬态检测 → amp/freq/帧内时间）；
3. 多带幅度预算与频率码的真机标定（扫频 + 加速度计，或用日志对照官方 App）。

raw PCM 旁路（64B `55 AA … FE 79`，4 kHz 立体声 + XOR）作为“宽频效果最好”的可选模式保留，
但实现必须独立重写（协议事实可参考 MIT/GPL 实现，代码不得来自 AGPL 项目）。

---

## 8. 定稿实现（v64–v68）：官方数学链 clean-room

> 源码：`app/src/main/java/com/limelight/binding/input/haptics/RazerKishiOpenHapticsEncoder.kt`
> （`officialMathEnabled = true` 默认路径）。反汇编规格来源见
> [`ENCODER_MATH`](../_tmp/oracle/ENCODER_MATH_SPEC.md)（本地工程文档）与本节。

### 8.1 管线（逐级与官方 asm 对应）

1. **输入**：48 kHz / 16 bit / stereo 原始 L/R（**不经**旧链的 20 Hz 高通/低通；
   `pushSample()` 里旧滤波器状态照常推进只为 A/B 时无瞬态，官方路径用原始样本）。
2. **历史缓冲**：`HIST_LEN = floor(rate · max(transients.duration, band windows) + 0.5) + 1`
   → 48 kHz 下 **1585** 样本；每 10 ms 追加 480 样本。
3. **带通**：DspFilters/Iir 语义的 Butterworth 2 阶带通，30–400 Hz
   （`w1=2π·30/fs`、`w2=2π·400/fs`；A=cos((w1+w2)/2)/cos((w2−w1)/2)；
   wt=1/tan((w2−w1)/2)；K1=wt²(A²−1)−1；K2=1+wt²(A²−1)；T=2·wt·A；
   原型极点 s=exp(j(π/2+(2k+1)π/4))，g=(1+s)/(1−s)，
   r=√(4K2(g²+1)+8K1g)，p=(T(1+g)±r)/(2(wt+1)+2(wt−1)g)；
   每个极点一个 `b=[1,0,−1]` biquad，增益在 `w0=2·atan(√(tan(w1/2)·tan(w2/2)))`
   归一化且只乘到第一个 biquad；DF-1、单次正向，**无反向滤波**）。
4. **幅度**：尾部 `ceil(rate·0.02)` = **960** 样本（0.02 s = profile 的 `window_length`），
   `amp = (max − min) / 2`（不是 RMS、不是 max|x|、无窗）。
5. **频率**：尾部 `min(960, n)` 样本补零到 2 的幂（48 kHz → **1024** 点）做 FFT，
   bins `0..P/2−1` 严格 `>` 取最大 → `f = k·rate/P` → **46.875 Hz 网格**
   （48 kHz/1024 = 3000/64）。
6. **阈值**：`amp < 0.006` → 幅度记 0，但**频率字段保留**（官方实测大量 amp=0 帧
   仍写 freq=5/21/127）。
7. **归一化 + 压缩**：`n=(amp−0.006)/0.994` →
   `Compress(n)`：`amp_limit=1.0, amp_comp=0.5, amp_comp_ratio=0.5, gamma=3.0`，
   `knee=0.75`；`v≤0.5 → v`；`v≥1.0 → knee`；中间 `0.5+(v−0.5)·0.5`；
   输出 `y = (1.0/0.75)·v`（`log` 标志关闭）。
8. **频率边缘权重**（±50 Hz 梯形）：`freq > 450` 或 `freq ≤ 0` → 0；
   `freq<30 → freq/30`；`30…400 → 1`；`freq>400 → 1−(freq−400)/50`。
9. **输出**：`amp · = 1.0 · 1.0`（profile/underlying/band volume 均为 1.0）→ clamp[0,1]
   → `round(amp·63)`；`freq_idx = trunc(127·(f−30)/370)`（f 先 clamp 到 30/400）。
10. **每声道独立**：L/R 各自分析、各自 4 个 keyframe `(amp,freq)`；
    官方每 actuator 独立频点，不是共用"更响声道"。
11. **DS5 补偿**（可选，默认 `ct1`）：在写 6 bit 前按 `46.875·(i+1)` 网格对 freq
    线性插值乘以 dB 表；`ct1 = [-15.7, -5.7, -12.2, -7.7, -0.4, -0.4, -0.4, -0.4]`。
    标定与其它表见 [`DS5-HAPTICS-CAPTURE-CALIBRATION.md`](DS5-HAPTICS-CAPTURE-CALIBRATION.md)。

### 8.2 帧结构（与官方 Beatrice/Kishi 15 B 业务帧一致）

```
7 bit  frame time（本仓库写 10，即 10 ms；官方 SetFrameLength 单位为 0.25 ms，10 ms=40）
每 actuator（Kishi：1 个 profile band）：
  1 bit  band present flag
  4 × (6 bit amp + 7 bit freq)          # 4 个 keyframe，官方实测 4 份相同
  2 bit  transient present flags（无瞬态时写 2 个 0，**不能提前结束**）
= 7 + 2 × (1 + 52 + 2) = 117 bit = 15 B
```

> 注意：slot（band present flag）数量由 **profile 的 band 数** 决定（p15 单带 → 每声道 1 个），
> 不是 report 的 `StreamCharacteristics.Bands`；transient 槽必须写满 `T` 个 flag。

### 8.3 验证（全部设备侧/离线） 

| 验证 | 结果 |
| --- | --- |
| `official_math.py`（参考实现）vs 官方 dump，48 kHz/3 kHz 语料 | **9648/9648 = 100%** 字节一致；22 个官方 dump 合计 21936/21936 |
| Kotlin 实现 vs 参考实现（设备离线探针） | `v64_probe_48k` 800/800、`corpus walk` 1207/1207、`attack` 1207/1207、`landing` 1203/1203，含 hex 全 0 差异 |
| ksim（Kotlin 路径 Python 复刻）vs 官方 dump | walk 100%、attack 99.92%、landing 95.26%（差异全部是 amp=0 静音帧的 freq 位，不可听） |
| DS5 内容级对照（平板加速度计） | 连续低频 1.04×、attack 总能量 1.06×、能量重心回到低频 |

### 8.4 运行时开关（adb 广播，便于 A/B 与回退）

```
com.limelight.binding.input.driver.HAPTIC_OFFICIALMATH_ON/OFF   # 官方数学链 ↔ 旧自研链
...HAPTIC_OFFICIALCOMP_ON/OFF                                   # DS5 补偿表开/关
...HAPTIC_FRAMETIME_10 / _40                                    # 帧时间字段 10/40
...HAPTIC_COMPTABLE_1 … _7                                      # 补偿表版本
```

另有开发用离线探针 `HapticProbeReceiver`（`com.limelight.vplus_debug.HAPTIC_PROBE`，
extras `pcm`/`out`/`gain`）：不需要串流/真实回放，直接对 48 kHz PCM 逐帧输出
`fi ampL ampR fidxL fidxR hzL hzR hex`，用于和参考实现逐帧比对。


