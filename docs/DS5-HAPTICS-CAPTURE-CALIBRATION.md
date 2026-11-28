# DS5 触感采集与 Kishi 频响标定

> 适用对象：Razer Kishi Ultra（`1532:071a`）0x0E HD 触感通道 + 本仓库内置的
> 采集/回放工具。目标：用可重复的客观测量，把 Kishi 的触感频响对齐到 DS5，
> 并把"对齐到什么程度、哪里对不齐"写清楚。
>
> 相关文档：[`OPEN-HAPTICS-ENCODER.md`](OPEN-HAPTICS-ENCODER.md)（编码器）、
> [`DS5-HAPTICS-RECONSTRUCTION.md`](DS5-HAPTICS-RECONSTRUCTION.md)（信号链分析）。

---

## 0. 结论摘要

1. **采集**：本仓库自带两条 48 kHz/16 bit PCM 落盘路径（主机命令侧 PCM、Kishi 编码器输入侧
   原始 L/R），以及平板加速度计 CSV 采集，全部通过 adb 广播开关，无需改包。
2. **标定方法**：单音扫频（40–234 Hz，9 个频点），同一段 PCM 分别回放给 Kishi 与 DS5，
   用平板加速度计比较响应，得到 Kishi/DS5 的频响比。
3. **结果**：Kishi 在官方数学链下的原始频响与 DS5 有明显偏差（63 Hz 约 +11.7 dB、
   234 Hz 约 +17.5 dB、40 Hz 约 −2.0 dB，测量重复性约 ±2 dB），据此推导了运行时补偿表
    `ct1…ct7`。
4. **定稿**：主观与客观多轮回放后选定 **ct1**（v64 原始 DS5 补偿表，
   `[-15.7, -5.7, -12.2, -7.7, -0.4, -0.4, -0.4, -0.4]` dB，按 46.875 Hz 网格）。
   菜单点击、地面冲刺尖锐度、走路/攻击/落地包络与 DS5 的对照均以此为基线。
5. **诚实的上限**：平板加速度计有效带宽只到约 243 Hz；每个 46.875 Hz 编码格只有一档增益；
   Kishi 与 DS5 的传振路径（夹持 vs 双 VCM 手柄）不同，所以 40 Hz 与 234 Hz
   不可能同时精确对齐，标定只能把"整体频响形状"拉近，不能做到 1:1。

---

## 1. 采集通道

### 1.1 主机 → DS5 命令侧 PCM（`ds5_cmd_*.wav`）

- 开关：广播 `com.limelight.binding.input.driver.HAPTIC_PCM_DUMP_START`
  / `...HAPTIC_PCM_DUMP_STOP`。
- 落盘位置：App 外部私有目录 `Android/data/com.limelight.vplus_debug/files/`。
- 格式：48 kHz / 16 bit / stereo WAV，最长 60 s（到时限自动停止）。
- 用途：DS5 触感通道的"参考真值"——当用户实际玩同一段内容时，它记录主机**送给 DS5**
  的触感 PCM；把同一段 PCM 回放给 Kishi，就能做同内容、同电位的双轨对比。

### 1.2 Kishi 编码器输入侧 PCM（`ds5_haptics_*.wav`）

- 同一广播触发，最长 30 s；内容是 0x0E 编码器**入口处**的原始 L/R
  （高通/低通和任何分析之前），48 kHz / 16 bit / stereo。
- 用途：确认"编码器收到的是什么"，排查编码前信号被改过（例如旧链路二次滤波）的问题。

### 1.3 平板加速度计（`tablet_accel_*.csv`）

- 开关：广播 `com.limelight.binding.input.driver.TABLET_ACCEL_START`
  / `...TABLET_ACCEL_STOP`。
- 格式：`tablet_accel_<timestamp>.csv`，7 列（t 为设备坐标时间，单位 µs）。
- 采样率随设备/负载变化，实测约 **486 Hz**（nyquist ≈243 Hz）——这是本标定法的硬限制：
  250 Hz 以上的编码格无法客观测量。
- 分析口径：去重力 → 20–200 Hz 带通 → 50 ms 窗 RMS 包络；
  内容对比看包络均值/分位数/互相关，单音对比看该音在 `[0.8f, 1.25f]` 窄带内的中位幅度。

### 1.4 真实内容语料

- 冲激/连续内容用仓库外的语料（走路、攻击、落地、菜单点击、地面冲刺），
  以 30 s 左右的 48 kHz stereo PCM 回放；DS5 侧用同内容录制（例如
  `corpus_ds5/*` 的 250 Hz 加速度计记录）。
- **注意**：不同会话、不同摆放下加速度计记录不能跨设备直接比绝对值
  （曾出现 +19 dB 的荒谬带宽比）；只有"同一会话、同一摆位"的单音记录可以跨设备比较。

---

## 2. 标定方法（单音法）

早期尝试过多音扫频（14 个音、20–400 Hz、1.2 s/音），失败原因：多音区间对齐与
窄带 IIR 数值不稳定，且 243 Hz 以下限制导致上半个扫频无意义。最终采用单音法：

| 项 | 值 |
| --- | --- |
| 频点 | 40 / 50 / 63 / 80 / 100 / 125 / 160 / 200 / 234 Hz |
| 单条 PCM | 0.5 s 静音 + 2.5 s 正弦 + 2.5 s 静音 = 5.5 s，幅度 0.2 |
| 回放 | 广播 `...PCM_REPLAY_START`，extras `mode=kishi\|ds5`、`path=<设备文件>`、`gain`、`loops` |
| 参考 | DS5 平放在桌面对准平板加速度计；Kishi 保持正常夹持姿态 |
| 测量 | 20–200 Hz 带通 → 50 ms RMS 包络 → 取音段中 15–85% 的均值 |
| 指标 | `ratio_dB = 20·log10(Kishi / DS5)`（正 = Kishi 更响） |

单音实测（Kishi 原始频响 / DS5，正值 = Kishi 偏响）：

| 音 (Hz) | 40 | 50 | 63 | 80 | 100 | 125 | 160 | 200 | 234 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| ratio (dB) | −2.0 | +9.5 | +11.7 | +3.7 | +1.0 | +5.9 | +6.0 | +2.7 | +17.5 |

重复性：同音重测差约 1.1–2.4 dB（50 Hz 最差 2.37 dB）。±2 dB 以内的差异视为噪声，
5 dB 以上的偏差按真实频响处理。

音→编码格映射（一个格只有一档补偿增益）：

| 音 (Hz) | 40/50/63 | 80/100 | 125/160 | 200 | 234 |
| --- | --- | --- | --- | --- | --- |
| 编码格 (Hz) | 46.875 | 93.75 | 140.625 | 187.5 | 234.375 |

---

## 3. 补偿表（ct1…ct7）

表是"在官方数学链输出上再叠加的频响补偿"，8 个格对应 46.875/93.75/140.625/187.5/
234.375/281.25/328.125/375 Hz。由"新表 = 旧表 − 实测比值"迭代得到：

| 版本 | 8 格增益 (dB) | 说明 |
| --- | --- | --- |
| `ct1` | `-15.7, -5.7, -12.2, -7.7, -0.4, -0.4, -0.4, -0.4` | v64 原始表，**最终定稿** |
| `ct2` | `-21.6, -7.6, -18.2, -11.4, -0.4, -0.4, -0.4, -0.4` | 内容级整体响度更接近，但 234 Hz 以上未处理 |
| `ct3` | ct2 + 仅压 375 Hz（-18.0） | 冲刺"尖锐"试验档 |
| `ct4` | ct2 + 压 234/281/328/375 Hz（-6/-9/-12/-18） | 冲刺尖锐消除显著，但菜单单帧点击被砍 |
| `ct5` | 高频全压（-14/-18/-22/-26） | 强修剪对照档 |
| `ct6` | ct4 + 连续帧门控（第 1 帧只施加 10%、第 2 帧 55%、第 3 帧起 100%） | 保住菜单单帧点击，压住冲刺连续爆发 |
| `ct7` | ct6 但低频基底换回 v64 表（ct1 响度） | 菜单响度恢复 |

最终选择 **ct1**：官方数学链本身已经把"总响度和能量重心"对齐到 DS5
（连续低频约 1.04×、attack 总能量约 1.06×），再叠加标定表反而会在菜单/连续低频上
引入 2–3 dB 的整体损失；冲刺尖锐度在 ct1 下与 DS5 主观对照一致，不再修剪。

运行时切换（`adb shell am broadcast -a <action>`）：

```
com.limelight.binding.input.driver.HAPTIC_COMPTABLE_1   # ct1（默认）
...HAPTIC_COMPTABLE_2   # ct2
...HAPTIC_COMPTABLE_6   # ct6（门控高频修剪）
...HAPTIC_COMPTABLE_7   # ct7
...HAPTIC_OFFICIALMATH_OFF  # 退回到早期自研实验链（对照用）
```

---

## 4. 内容级验证（同一会话内）

以 30 s 真实内容回放、同一会话加速度计对比（数字为 Kishi / DS5 的能量比或相关系数）：

| 内容 | 结论 |
| --- | --- |
| 走路（连续低频） | 官方链总响度约 **1.04×** DS5；能量占比 65/19/16%（20–60/60–120/120–200 Hz），旧自研链只有 0.48× 且 47% 能量在 120–200 Hz（"干刮"的客观来源） |
| 攻击 | 总能量约 1.06× DS5；包络相关系数约 0.49；峰值略低（官方压缩器限幅保守） |
| 落地 | 包络形状一致，低频主体不受 ct 表影响 |
| 菜单点击 | 44–48 点按结构（2 帧 93.8 Hz + 1 帧 234 Hz + 衰减尾）在 ct1 下总 amp 与 DS5 对照一致 |
| 地面冲刺 | 孤立 2–5 帧 375 Hz/amp≥45 爆发，官方数学链原样保留（与 DS5 对照一致）；ct4/ct6 是"额外修剪"实验档，非默认 |

---

## 5. 复现步骤

```bash
ADB=".../platform-tools/adb.exe"
DEV=192.0.2.10:5555   # 平板无线调试地址（重启后会变）

# 1) 采集 30 s 真实游戏触感 PCM（开始后立即去游戏里操作）
"$ADB" -s $DEV shell am broadcast -a com.limelight.binding.input.driver.HAPTIC_PCM_DUMP_START
"$ADB" -s $DEV shell am broadcast -a com.limelight.binding.input.driver.HAPTIC_PCM_DUMP_STOP
"$ADB" -s $DEV pull /storage/emulated/0/Android/data/com.limelight.vplus_debug/files/ds5_cmd_<ts>.wav

# 2) 单音回放（先把 tone_040.pcm 等 push 到 files/）
"$ADB" -s $DEV shell am broadcast -a com.limelight.binding.input.driver.TABLET_ACCEL_START
"$ADB" -s $DEV shell am broadcast -a com.limelight.binding.input.driver.PCM_REPLAY_START \
  --es mode kishi --es path /storage/emulated/0/Android/data/com.limelight.vplus_debug/files/tone_063.pcm \
  --ei loops 1 --ed gain 1.0
"$ADB" -s $DEV shell am broadcast -a com.limelight.binding.input.driver.TABLET_ACCEL_STOP
"$ADB" -s $DEV pull /storage/emulated/0/Android/data/com.limelight.vplus_debug/files/tablet_accel_<ts>.csv
```

同一段 PCM 换 `mode ds5`（需 DS5 作为触感 sink、且平板平放）重复一遍即可得到参考录。

---

## 6. 已知限制与后续

1. **加速度计带宽**：≈243 Hz 截止，234 Hz 以上只剩一个可信点（234 Hz 本身已接近）。
   要标定 281–375 Hz 需要更高采样率的测量设备（手机/DAQ）。
2. **单格一档增益**：40/50/63 Hz 共用 46.875 Hz 格，三者实测偏差方向不同
   （−2.0/+9.5/+11.7 dB），只能取折中。
3. **传振路径差异**：DS5 是双 VCM + 手柄壳体，Kishi 是单音圈夹持平板；
   外壳加速度计测到的量级不等于手感，标定只能"对齐包络/频带形状"。
4. **电位依赖**：单音在 0.2 幅度下测得，与真实内容的电平/瞬时性不同；
   门控表（ct6）说明"同一频格在不同持续时间下需要不同处理"，纯线性 EQ 无法完全解决。
5. 若后续要再标定，建议顺序：换更高采样率测量 → 按"频格 × 持续时间"二维标定 →
   用 ct6 的门控机制承载（已经支持 per-frame 修剪比例）。
