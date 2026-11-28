# 用 Kishi Ultra 还原 DS5 触感：信号链、三维度差距与改造方案

> 目标：PC 端的 DS5 虚拟手柄（Sunshine 的 authored haptics）输出 PCM，Kishi Ultra 用 0x0E 触感帧去还原 DS5 的手感。
> 本文只讨论"驱动方式"，即信号从主机到执行器这一段；不含触发器和灯效。

---

## 0. 结论摘要

1. **现在这套链路根本没有收到 PCM。** Sunshine 日志实测 `mode=legacy rumble raw-pcm-chunks=0`，
   App 端 `setAuthoredPcmHaptics(hapticsSession.nativePcm)` 里 `nativePcm=false`。
   原因是 PCM 协商的门槛（`WaveformHapticsDevices.hasEligibleController` → `HapticBackendRegistry`）
   里，Kishi 的 backend `KishiUsbHapticProfile.probe()` 在真机描述符上匹配失败：
   它要求"接口 id==3、class 3、单端点 64B"，而 Kishi Ultra 真机是 id3 = Protocol2.5（16B）、
   id4 = HD Haptics（64B）。于是主机只下发 0..65535 的双马达档位，
   `Ds5HapticsAnalyzer` 收到的是 `submitRumble()` 的 legacy 值，不是 DS5 PCM。
2. **即使 PCM 通了，0x0E 也不是"音频播放器"，而是"每声道 4 条谱线的加法合成器"**：
   7bit 时长 + 每声道 4×(6bit 幅度 + 7bit 频率)。信息率 5.85 kbit/s，
   对比 DS5 的 48k×16bit×2ch = 1536 kbit/s，差 **262 倍**。物理上不可能 1:1 复现。
3. **当前实现又在本来就窄的格式上，"主动"损失了三样东西**：输入侧 `shape()` 在 raw≈0.153
   就削顶（可用动态范围仅约 31 dB），`maxPow` 逐窗归一化会抹掉绝对谱平衡，
   60% 交叉补底 + 单侧镜像抹掉左右立体声宽度，170 ms 峰值锁定把瞬态拖成余震。
4. **可达目标**：频段覆盖和"谱心随时间的走向"可以做到接近 DS5 的 8 成；
   50–300 Hz 的包络/力度层次能做到 7 成左右；宽带噪声纹理（雪地、雨滴颗粒）
   受固件限制只能近似（4 谱线 + 抖动），这是硬天花板。

---

## 1. 现在的链路：跑的是哪条路（证据）

```
PC 游戏 → Sunshine 虚拟 DS5 (gamepad=ds5)
        ├─ authored PCM 路径：48kHz 立体声 PCM，LI_DS5_HAPTICS_PCM_FRAME
        ├─ authored IR 路径 ：IR/IRV2 参数帧（rms/peak/transient/lowRatio/zcr）
        └─ legacy rumble  ：0..65535 双马达
                     ↓ 客户端能力决定走哪条
App: Game.kt:1323  .setAuthoredPcmHaptics(hapticsSession.nativePcm)
      HostGamepadSelection.kt:14  requestsAuthoredPcm(waveformController, controllerOutputEnabled)
      WaveformHapticsDevices.kt:12 hasEligibleController(...)
      UsbWaveformBackends.kt:23  manager.deviceList.any { HapticBackendRegistry().discover(...) }
      HapticBackendRegistry.kt:57  KishiUsbHapticProfile.probe()  ← 真机匹配失败
```

`KishiUsbHapticProfile` 的探测条件是写死的上游假设：

```kotlin
// HapticBackendRegistry.kt:64-67
val iface = device.interfaces.singleOrNull {
    it.id == 3 && it.alternate == 0 && it.deviceClass == 3 && it.endpoints.size == 1 &&
        it.endpoints[0].let { ep -> ep.isOutput && ep.type == 3 && ep.packetSize == 64 }
}
```

真机（OPDxxxx，`1532:071a`）实测：

| 接口 | 名称 | 端点 | 实际用途 |
|---|---|---|---|
| id2 | Razer Notify | interrupt | 通知 |
| id3 | Razer Protocol2.5 | OUT `0x02`，**16B** | Chroma/设置类 90B feature report |
| id4 | Razer HD Haptics Specifications | OUT `0x05` / IN `0x85`，64B | **0x0E 触感流** |

所以 `probe()` 返回 null → 没有 eligible controller → `nativePcm=false` → Sunshine 走 legacy rumble。
Sunshine 日志原文（2026-11-24 21:48，真实串流会话）：

```
Native DS5 audio endpoint: pad 0 packets=7193 frames=3452640
  speaker(ch1-2)-nonzero=1875384 haptic(ch3-4)-nonzero=1937778 forwarded=3452640
DualSense audio haptics routes: mode=legacy rumble raw-pcm-chunks=0 ir-frames-sent=0
  legacy-chunks=15523 legacy-rumble-sent=796
```

注意第二行的 `haptic(ch3-4)-nonzero≈194 万帧`：**主机侧确实拿到了 DS5 的触感 PCM**，
只是没有路由给我们。这解释了为什么"PCM 震动"这条路怎么调都不对——
它在收一条 200 Hz 级别包络的 legacy rumble，再被当成"PCM"去分析。

> P0 就是修这一条：让 Kishi 0x0E 成为一个 PCM-capable waveform backend，
> 使 `nativePcm=true`，Sunshine 改发 authored PCM。这一步不做，后面所有调参都是空的。

---

## 2. 参考侧：DS5 是怎么被驱动的

- **执行器**：左右握把各一颗独立音圈马达（VCM），且两颗**物理不对称**
  （质量/悬挂不同 → 谐振与效率不同 → 同一段 PCM 在两只手上"音色"本来就不同，
  但这种不对称正是 DS5 空间感的来源之一）。VCM 本质是"喇叭去掉纸盆换成配重"，
  可以复现任意波形，这是它和 LRA（Switch Pro 那种窄带、只能共振）最本质的区别。
- **传输**：USB 走 UAC 等时 OUT，接口 1 alt 1 = **4 ch / 16 bit / 48 kHz**，
  通道顺序 `[speakerL, speakerR, hapticL, hapticR]`，1 ms 一个包、48 帧、384 B；
  客户端 `DualSenseUsbHapticsSink.kt:49-59` 就是这套：
  `FRAMES_PER_PACKET=48`、`PACKET_SIZE=384`、`IO_SLOTS=4`、`PREBUFFER_FRAMES=480`(10 ms)、
  `RING_FRAMES=4800`(100 ms)。蓝牙侧则是 0x35/0x36/0x39 音频+触感报告，48k→45k 重采样、s8 触感打包。
- **频响（实测公开数据）**：以正弦扫频的手感描述——
  - 10–20 Hz 基本察觉不到；
  - **约 60 Hz 是最强点（F0）**；
  - 300 Hz 附近手感像"玻璃/金属共振"；
  - 500 Hz 以上明显变弱，并开始"能听见"。
  → DS5 的可用触感带大致 **20–500 Hz，能量重心 50–300 Hz**。
- **振幅**：16 bit PCM，理论 96 dB，实际机械可用动态约 40–50 dB；
  authored 内容本身已被游戏侧做过 loudness/材质处理，客户端做"透明播放"即可（V+ 就是这么做的）。
- **波形**：采样级任意波形。时间分辨率 20.8 µs，包络带宽等于音频带宽；
  起振只受机械限制（几 ms），衰减完全由内容决定，没有"设备侧强制拖尾"。

---

## 3. 目标侧：Kishi 0x0E 到底是什么格式

来自 [Mokomis/rumblebridge](https://github.com/Mokomis/rumblebridge)（MIT）对固件 2.0.0.0 的逆向，
本仓库实现见 `RazerKishiHapticsRenderer.kt:210-265`：

```
HID output report 2:  [0x02][len=0x13][0x00][fragment=0x01][cmd=0x0E][15B 帧]
15B 帧（MSB-first 位流，共 117 bit）:
  7 bit  durationMs (0..127)
  ×2 声道:
    1 bit  本通道有频带
    4 × (6 bit 幅度 0..63, 7 bit 频率索引 0..127)
    1 bit  无更多频带
    1 bit  无瞬态
```

关键点：

1. **每帧每声道最多 4 条谱线**，幅度 6 bit、频率 7 bit，字面含义是"在这段时间里用 4 个正弦叠加"。
   → 设备侧做的是**加法合成**，不是播放 PCM 波形。相位不可控、噪声不可表达。
2. **频率索引到 Hz 的换算**（rumblebridge 实测标注）：
   索引 10 ≈ 59 Hz 触感最强（约是索引 0 的 9 倍），索引 35 ≈ 132 Hz 是次高峰。
   线性拟合 **f ≈ 29.8 + 2.92·i（Hz）**，即 i∈[0,127] ≈ **30–400 Hz**。
   - 我们现在用的固定频点表（`RazerKishiHapticsRenderer.kt:57-60`）折算成 Hz：
     - heavy `[5,16,34,60]` → 45 / 77 / 129 / 205 Hz
     - light `[10,26,44,80]` → 59 / 106 / 158 / 263 Hz
     → **实际只覆盖了约 45–263 Hz，300–400 Hz 那段"玻璃感"完全没用上。**
3. **时长可以短到 1 ms**（7 bit 0..127）。上游 rumblebridge 用 30 ms，我们移植时用了 20 ms，
   但格式本身支持 5–10 ms 甚至更短——这是提升瞬时分辨率的唯一软件手段（见 P2）。
4. **"无瞬态"位我们恒写 0**（`RazerKishiHapticsRenderer.kt:262`）。
   协议里每声道留了一个瞬态位，语义未公开，很可能是"本帧附带一个冲击"。
   一旦逆向出来，就等于白得一个 DS5 那种"咔哒"的攻击沿。
5. **时长 × 幅度 ≠ 能量线性**：设备是按帧渲染的，帧边界会重新起振；
   20 ms 常数幅度在帧与帧之间切换，本质上给包络加了一个 50 Hz 的"方波台阶"。

---

## 4. 三维度逐项对比

### 4.1 频域

| | DS5 (authored PCM) | Kishi 0x0E（现状） |
|---|---|---|
| 频谱形态 | 连续谱，任意波形 | 每声道 ≤4 条离散谱线 |
| 覆盖范围 | 20–500 Hz（重心 50–300） | 索引 30–400 Hz 可用；**我们只用 45–263** |
| 频率精度 | 任意 | 约 2.92 Hz/步（够用） |
| 分析分辨率 | 不需要分析 | 20 ms 矩形窗 → **Δf = 50 Hz**，Q=f/50；50 Hz 附近 Q≈1 |
| 输入分析带 | — | 固定 50 / 180 / 550 / 1300 Hz（`Ds5HapticsAnalyzer.kt:93`） |
| 映射后落点 | — | 550→129 Hz、1300→205 Hz（重声道）；即高频内容被整体下移 4–6 倍 |

两个硬伤：

1. **20 ms 非重叠窗 + 4 个固定 Goertzel**，Δf=50 Hz，本质上是 **4 个包络计，不是频谱仪**。
   它能回答"这个 20 ms 里低频/中频/高频大概多响"，回答不了"现在的主音是 90 Hz 还是 140 Hz"。
   而 DS5 的材质区分恰恰靠后者（60 Hz 的"闷"、300 Hz 的"脆"）。
2. 输入带 550 / 1300 Hz 的能量被映射到设备根本发不出的频点上（下移到 129/205 Hz），
   **"脆"被改写成"木"**：雪地、玻璃、金属这类高频质感一律会变成中频嗡鸣。

### 4.2 振幅域

| | DS5 | Kishi 0x0E（现状） |
|---|---|---|
| 量化 | 16 bit/样本 | 6 bit/谱线（36 dB 理论） |
| 动态范围 | 机械可用 40–50 dB | **输入侧约 31 dB 后就削顶** |
| 电平映射 | 透明（线性 PCM） | `g=raw×6; e=g^0.6`，软膝 0.95 后饱和 |
| 左右关系 | 两颗不对称 VCM 独立驱动 | low/high 当成"重/轻马达"，且 60% 补底 + 镜像 |
| 空间感 | 靠 L/R 幅度差与音色差 | 被补底与镜像压平 |

`shape()`（`Ds5HapticsAnalyzer.kt:152-159`）的实际曲线：

- 噪声门 `raw ≤ 0.004`；
- `raw = 0.153` 时 `e = (0.153×6)^0.6 ≈ 0.95` → 到膝点；
- `raw` 再大就进 `0.95 + 0.05(1-e^-x)`，**最高只能到 1.0**。

也就是说：**输入 RMS 从 0.004 到 0.153（≈31.6 dB）就走完 0→63 全部 63 级，
超过 0.153 一律是 63**。autor 内容常在 -6…-1 dBFS 附近峰值，于是：
撞击、枪声、引擎轰鸣全部顶到 63，**"力度层次"消失，只剩"有没有"**。
再加上 `pow(g, 0.6)` 把弱信号抬升 20 dB 以上，小声的脚步声也被放大成明显震动。

立体声：`RazerKishiHapticsRenderer.kt:125-126`（单侧补底 60%）、`:230-233`（偏弱侧补底 60%）、
`:221-228`（单侧驱动时镜像到两侧）。DS5 的"左边踩到碎石、右边是风"这类信息被直接抹掉，
两只手永远差不多一样响。

### 4.3 波形/时域

| | DS5 | Kishi 0x0E（现状） |
|---|---|---|
| 时间分辨率 | 20.8 µs（采样级） | 20 ms 帧 |
| 包络带宽 | 全音频带 | ≤25 Hz（Nyquist） |
| 事件定时 | 采样精确 | 帧量化，抖动 0–20 ms |
| 攻击沿 | 几 ms 机械上升 | ≥20 ms，且被软膝压成缓坡 |
| 衰减 | 内容决定 | **170 ms 峰值锁定 + 90 ms hold**（`Renderer.kt:52,160`） |
| 帧边界 | 无 | 50 Hz 台阶（幅度跳变重新起振） |
| 瞬态位 | — | 恒 0，未使用 |

- 170 ms ≈ **8.5 帧**。意思是：一次重击之后，手柄会在 170 ms 内被强制"扶着"保持峰值，
  这段时间里后面所有细节都被压在余震下面。用户感受到的就是"糊、拖尾、慢半拍"。
- 20 ms 帧意味着包络最高只能以 25 Hz 变化。DS5 的"咔哒—余韵"（<10 ms 上升、20–50 ms 衰减）
  在这条链上一定被抹成"轰—嗡"。
- 帧边界台阶：设备每帧重新起振，且相邻帧幅度可能跳变（量化 6 bit），
  等于给信号加了一个 50 Hz 的方波调制——听感上会有"颗粒感/嗡嗡"的底噪。

### 4.4 信息率一览

| 项目 | DS5 PCM | Kishi 0x0E |
|---|---|---|
| 每帧比特 | 48 帧 × 4 ch × 16 bit = 3072 | 117 |
| 帧率 | 1000 Hz | 50 Hz（20 ms） |
| 信息率 | 1.536 Mbit/s | 5.85 kbit/s |
| 比值 | — | **约 1 : 262** |

---

## 5. 这些差距对应到手上是什么感觉

1. **没有层次**：一切中等以上事件都顶到满幅（63），爆炸、脚步、引擎一个力度。
   → "永远在猛震，但分不出轻重"。
2. **糊、拖**：170 ms 锁定 + 20 ms 包络 → 攻击变缓、衰减变长，连续性事件互相糊在一起。
   → "像隔着被子"。
3. **脆感消失**：550/1300 Hz 内容被搬到 129/205 Hz。DS5 的玻璃、金属、雨滴颗粒感
   在 Kishi 上变成中频木头声。→ "闷、闷响"。
4. **没有左右**：60% 补底 + 镜像 → 两只手同响。
   → "立体触感"变成"整体震"。
5. **没有"咔哒"**：瞬态位不用、攻击沿被软化 → 打击感不足，缺 DS5 那种硬边。

---

## 6. 改造方案

### P0 —— 先让 PCM 真的到达客户端（不做这一步，其余全部无意义）

- 把 0x0E sink 注册进 `HapticBackendRegistry` / `UsbWaveformBackends` 作为 PCM-capable backend，
  并修正 `KishiUsbHapticProfile.probe()`：真机是 **id4 / class 3 / endpoint 64B**（不是 id3），
  或者干脆按"存在 vendor-specific 接口 + 64B interrupt OUT/IN"识别。
- 目标：`hasEligibleController=true` → `nativePcm=true` → Sunshine 日志出现
  `mode=authored pcm`、`raw-pcm-chunks>0`，客户端 `handleDs5HapticsPcm()` 有帧。
- 验证：`LimeLog` 打点统计 `PCM frames/s`、`sampleRate/channels/frameCount`，
  与 Sunshine 端 `raw-pcm-chunks` 对账。

### P1 —— 不破坏原内容（去掉当前实现的三种"主动损失"）

1. **改电平映射**：`shape()` 的 `×6` 与 `^0.6` 去掉，改成对数映射：
   `amp = 63 × (dBFS + 60) / 60`（60 dB 输入窗，floor -60 dBFS），
   6 bit 对 60 dB → 约 **1 dB/级**，正好接近触觉 JND，低端不再"一步跳 36 dB"。
2. **去掉 `maxPow` 归一化**（`Analyzer.kt:246-255`）：直接对每带做 dB → 幅度，
   保留绝对谱平衡；只做总能量限幅（soft limiter），不做逐窗重标定。
3. **去掉补底与镜像**（`Renderer.kt:125-126, 221-233`）：PCM 路径 channel = 握把，
   L/R 直接对应左右；只允许在 |L-R| < 3 dB 且总能量低时做轻微一致性处理。
4. **去掉 170 ms 峰值锁定**（`Renderer.kt:132-148`），换成信号相关释放：
   attack 保持 ~20 ms（吸收 USB 抖动），release 30–50 ms（指数），不做 90 ms 硬 hold。
5. 预期：力度层次回来、不再拖尾、左右分开。

### P2 —— 把格式用满（收益从大到小）

1. **提高帧率：20 ms → 5–10 ms 帧，duration 字段同步填 5–10**。
   包络带宽 25 Hz → 50–100 Hz，事件抖动 20 ms → 5–10 ms，帧台阶 50 Hz → 100–200 Hz。
   **这是不改硬件前提下最大的一次性提升**；需真机确认设备是否按短时长渲染
   （看 IN 应答与手感；若设备内部仍按 20 ms 光栅，则退回 10 ms）。
2. **分析换窗**：20 ms Goertzel → **256 点 Hann FFT / hop 128（5.33 ms 窗、2.7 ms 跳）**，
   在 30–400 Hz 内做**谱峰拾取**取 4 个主峰，输出 4 组 (freq, amp)，
   而不是 4 个固定带的能量。这样 4 条谱线携带的是"当前的主导音"，纹理才可能像。
3. **频响标定（把设备当喇叭测一遍）**：在 0x0E 上逐索引扫频（固定幅度、每索引 200 ms），
   用平板加速度计（`adb shell` 读 sensor 或 App 内 `SensorManager`）记录响应，
   得到 `索引 → Hz → 灵敏度` 表；然后：
   - 反向预加重，把 30–400 Hz 拉平；
   - 把 4 条谱线优先放在"设备效率高"的区间；
   - 频点表上限从索引 80 提到 **索引 110–120（≈350–380 Hz）**，补回"脆"。
   （rumblebridge 的 `probe.py` 就是这么测的，可直接借鉴。）
4. **逆向瞬态位**：每声道最后一个 bit 置 1 试跑，观察 IN 应答长度/设备行为/手感；
   若能触发设备侧冲击，就用它做攻击沿，能显著改善"咔哒"。
5. **模拟 DS5 非对称双手**：左右握把给不同的 4 频点组合与 EQ
   （如左手偏低 50–70 Hz +1.5 dB、右手 110–150 Hz +1.5 dB），
   人为制造两颗马达的"音色差"，接近 DS5 双 VCM 的手感差异。
6. （可选）**2 帧前瞻**：用下一帧的能量预测攻击，提前 1 帧抬幅，补偿 5–10 ms 帧延迟。

### 达成度预期（老实说）

| 维度 | 可达成 |
|---|---|
| 力度层次 / 动态 | ~80%（P1 就能拿到大半） |
| 攻击/衰减的时间形状 | ~70%（P2-1 帧率 + P1-4） |
| 左右空间感 | ~75%（P1-3 + P2-5） |
| 50–300 Hz 谱心走向 | ~70%（P2-2） |
| 宽带噪声纹理（雪地/雨滴/沙石颗粒） | ~40%，固件只有 4 条谱线，硬天花板 |
| 极短促"咔哒" | ~60%（P2-4 若逆向成功则 ~80%） |

---

## 7. 真机验证清单（平板不在手边时先备好）

| 实验 | 期望结果 | 判据 |
|---|---|---|
| P0 后抓 `LimeLog` | `PCM frames/s ≈ 50`（20 ms 帧）或 100/200（5/10 ms 帧） | 与 Sunshine `raw-pcm-chunks` 对账 |
| Sunshine 日志 | `mode=authored pcm`、`raw-pcm-chunks>0`、`legacy-rumble-sent=0` | 证明主机走了 PCM |
| 单正弦 60 Hz PCM（-6 dBFS，2 s） | 稳定强震、不饱和 | 输出 amp 落在 45–60 而不是 63 |
| 幅度阶梯（-40,-30,-20,-10,0 dBFS） | 5 档可辨 | 每档差 ~10 级 amp |
| 300 Hz 正弦 / 白噪声 | 前者"脆"，后者"沙" | 检查频点是否落到索引 >100 |
| 左/右单声道脉冲 | 单独一只握把震 | 无补底时另一侧应为 0 |
| 帧率 A/B（20 vs 5 ms） | 5 ms 明显更"跟手" | 同段 PCM 录制对比 |

---

## 8. 代码位置索引

| 主题 | 位置 |
|---|---|
| PCM 协商开关 | `Game.kt:1323`、`HostGamepadSelection.kt:14`、`WaveformHapticsDevices.kt:12` |
| Kishi backend 探测（P0 要改） | `HapticBackendRegistry.kt:57-75`、`UsbWaveformBackends.kt:23` |
| JNI PCM 回调注册 | `callbacks.c:1023`（`ds5HapticsPcm` / `authoredPcmHaptics`） |
| PCM → 特征帧分析 | `Ds5HapticsAnalyzer.kt:73-97`（窗/带/增益）、`:152-159`（shape）、`:240-262`（归一化/冲击） |
| 特征帧 → 0x0E 报告 | `RazerKishiHapticsRenderer.kt:49-60`（帧长/频点表）、`:109-162`（PCM 渲染）、`:210-265`（位流） |
| 帧发送循环 | `RazerKishiHapticsSink0E.kt:57`（`FRAME_MS=20`）、`:244-298`（worker） |
| DS5 参考实现（ISO 直通） | `DualSenseUsbHapticsSink.kt:49-59`（48k/4ch/1ms/384B） |
| 作废的 55AA 方案（仅存档） | `KishiPcmEncoder.kt`（4 kHz 重采样 + XOR 校验，实测全静音） |

---

## 9. 一句话结论

**DS5 是"把任意音频波形直接喂给音圈"；Kishi 0x0E 是"每 20 ms 告诉固件用 4 个正弦、6 档力度去合成"。**
前者可以 1:1 透明还原内容，后者必须做**分析—再合成**。
所以还原 DS5 震感的关键不在"调那几个增益常数"，而在：
**(a) 先把 PCM 真正接到客户端；(b) 用对数幅度 + 绝对谱 + 高帧率把这 4 条谱线的表达能力榨干。**
