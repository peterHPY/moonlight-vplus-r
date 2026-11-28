# Moonlight V+ 12.15.33 + 雷蛇 Kishi 移植说明

## 成品

`Moonlight-Vplus-12.15.33-RazerKishi-HID-PCM0E-DS5LED.apk`

- 大小：41.6 MB，debug 签名（CERT.RSA / CERT.SF / MANIFEST.MF 齐全）
- SHA256：`7d81dd3290c58d850c7b14da836a5ba99eb53e4b05e5a917e676174514623999`
- 基线：`qiin2333/moonlight-vplus` **v12.15.33**（最新稳定 release，2026-11-22）
- 包名：`com.limelight.vplus_debug`，versionCode `121531002`，versionName `12.15.32`（上游 tag 与内部 versionName 相差一位，v12.15.7 也是这样）
- 编译：JDK 17 + Android SDK 36 + NDK 28.2.13676358 + Gradle 9.4.1，`BUILD SUCCESSFUL`

> debug 包与官方 release 包 `com.limelight.qiin` 签名不同，不能覆盖安装；包名带 `_debug` 后缀，可与官方版共存。

## 相对上一版（v12.15.7 包）的差异

基线从 v12.15.7 前进到 v12.15.33，中间 7 个版本的官方改动全部并入，同时保留本移植的三条雷蛇能力链路。

移植落点（与旧包一致）：

**新增 6 个文件**（`app/src/main/java/com/limelight/binding/input/haptics/`）
- `Ds5GameTouchAutoSwitch.kt`、`Ds5HapticsAnalyzer.kt`、`RazerKishiChroma.kt`、
  `RazerKishiFeatureHub.kt`、`RazerKishiHapticsRenderer.kt`、`RazerKishiHapticsSink0E.kt`

**修改 8 个文件**
- `Game.kt`、`binding/input/ControllerHandler.kt`、`binding/input/ControllerRumbleManager.kt`、
  `binding/input/driver/UsbDriverService.kt`、`preferences/PreferenceConfiguration.kt`、
  `res/values/strings.xml`、`res/values-zh-rCN/strings.xml`、`res/xml/preferences.xml`

**三方合并**：base=12.15.7 移植树，ours=雷蛇版，theirs=v12.15.33。仅 `values/strings.xml` 与
`values-zh-rCN/strings.xml` 尾部追加处冲突（我方 DS5/Razer 字符串 vs 新版
`perf_sheet_previous_page` / `perf_sheet_next_page` / `perf_sheet_settings`），双方内容均保留。

## 三条能力链路（与鸿蒙侧同源实现）

1. **Kishi Ultra L4/R4 扩展键**：`ControllerHandler` 按 VID `0x1532` + Kishi PID 声明
   `hasPaddles` / `hasShare`（Android 标准 key layout 无此两键，默认会被丢弃）。
2. **PCM 震动（0x0E）**：
   `Ds5HapticsAnalyzer`（20ms/960 帧窗，4 子带 Goertzel 50/180/550/1300Hz，噪声门 0.004，
   6x 增益，pow(g,0.6)，0.95 软膝，jump 瞬态增强，冲击帧抬底 0.55）
   → `RazerKishiHapticsRenderer`（瞬态锁定 ≥55，170ms 余震，20B 报告 `[02][13][00][01][0E][15B 位流]`）
   → `RazerKishiHapticsSink0E`（id4 "Razer HD Haptics" OUT 0x05，20ms 帧流，10 帧失败自愈重挂）。
   接管时会过滤 V+ 自带的 `KishiPcmEncoder` / `KishiUsbHapticsSink`（其 `55 AA` + 48B PCM + XOR
   是鸿蒙侧实测全静音的作废协议），避免两个 sink 抢同一 USB 接口。
3. **DS5 灯光同步**：`RazerKishiChroma` 把主机 `0x5502` 灯色转 0x0F/0x03 SetChromaFrame 17B →
   Protocol2.5 90B feature report → `SET_REPORT(0x300)`，读回 status=0x02 确认；
   忽略主机 `(0,0,0)` 心跳、亮度归一化 `(0,0,64)→(0,0,255)`、1s keepalive。

## 设置项（设置页「手柄」分组末尾）

| key | 默认 | 作用 |
|---|---|---|
| `title_razer_0e_haptics` / `summary_razer_0e_haptics` | 开 | 雷蛇 Kishi HD 触感（0x0E）；关掉回退 V+ 原生触感后端 |
| `title_ds5_led_sync` / `summary_ds5_led_sync` | 关 | 匹配 DS5 灯光，需手动开启才接管雷蛇原灯效 |
| `title_ds5_touch_auto_switch` / `summary_ds5_touch_auto_switch` | 见设置 | DS5 触控板智能切换 |

## 与上游的一处本地偏差（必须在 36 编译时）

上游 12.15.33 新增的 `binding/input/capture/NativeKeyboardCapture.kt` 使用了 **Android 36.1**
才有的 API（`Build.VERSION_CODES_FULL.BAKLAVA_1`、`LayoutParams.hasKeyboardCapture()` /
`setKeyboardCaptureEnabled()`），而本机 SDK 只有 `platforms/android-36`（SDK 目录原为只读，
`platforms;android-36.1` 安装失败）。因此：

- `app/build.gradle` 的 `compileSdk` 由 36.1 降为 `36`；
- `NativeKeyboardCapture.apply()` 降级为返回 `false` 的空实现（调用方保留原有回退逻辑）。

影响面：仅「窗口级键盘抓取」这一 36.1 新特性在 101/102 等新代号系统上不生效，
与雷蛇触感/灯光无关。若日后装得上 `platforms;android-36.1`，把这两处还原即可。

## 依赖说明

- v12.15.33 的 `settings.gradle` 要求 `audioHapticsSdkDir` 指向 CI pin 的
  `AlkaidLab/moonlight-audio-haptics` 提交 `b3f97c3bb7500ea7b1985aea568e5c7b40308d3b`
  （旧的 0.5.14 release 不含 capability-aware Android renderer，CMake 配置失败）。
  已下载到 `repos/.deps/moonlight-audio-haptics`，并为绕开 Windows 260 字符路径上限
  复制到短路径 `C:\b\ah` 参与构建。
- 三个子模块 pin 与 v12.15.7 完全相同，直接复用已填充的子模块。

## 验证状态

| 项 | 结果 |
|---|---|
| 本地编译出包 | ✅ `BUILD SUCCESSFUL in 2m 1s` |
| 6 个新类进 dex | ✅ 全部命中（classes/2/3/4.dex） |
| 6 个设置字符串进 resources.arsc | ✅ 全部命中 |
| debug 签名 | ✅ 三项齐全 |
| 上游 7 个版本的改动已并入 | ✅ 三方合并，仅 strings.xml 尾部冲突 |
| **真机验证** | ❌ **未做**（本机无安卓设备），触感/灯效需实机确认 |

排障：`adb logcat -s RazerKishi0E RazerKishiHub RazerChroma`，重点看
`0x0E 触感接口已定位` 与 `心跳 failures=`。首次连接可能弹两次 USB 权限（0x0E 与 Chroma 各一次）。

## 复现构建

```bash
export JAVA_HOME=.../android-toolchain/jdk17/jdk-17.0.21+9
export GRADLE_USER_HOME=<工作区>/repos/.gradle-home
export ANDROID_HOME=.../android-toolchain/sdk
export ANDROID_USER_HOME=<工作区>/repos/.android-home
cd <工作区>/repos/vplus-port/target
cmd /c "gradlew.bat -Pandroid.builder.sdkDownload=false :app:assembleNonRootDebug --no-daemon"
# 产物：app/build/outputs/apk/nonRoot/debug/app-nonRoot-debug.apk
```

注：本机沙箱下 `~/.gradle`、`~/.android`、SDK 目录只读，故 gradle home / android home
均搬进工作区；且 cmake+NDK 的编译器探测在沙箱内会卡死，构建需在放开文件系统限制的环境执行。

## 第二轮：SDK 升级 Android 36.1（最终交付包）

- SDK 已补装 `platforms;android-36.1` 与 `build-tools;36.1.0`（用 `repos/_sdk_install.bat`
  批处理规避 `sdkmanager.bat` 的 PowerShell 引号坑；sdkmanager 需在放开文件写入的环境运行）。
- `app/build.gradle` 已恢复上游原版：
  `compileSdk { version = release(36) { it.minorApiLevel = 1 } }`。
- `app/src/main/java/com/limelight/binding/input/capture/NativeKeyboardCapture.kt`
  已恢复上游原版实现（`Build.VERSION_CODES_FULL.BAKLAVA_1` + `hasKeyboardCapture` /
  `setKeyboardCaptureEnabled`），不再使用编译期 stub。
- 重新出包 `BUILD SUCCESSFUL in 2m 7s`，产物
  `out/Moonlight-Vplus-12.15.33-RazerKishi-API36.1.apk`（47,947,597 B，
  SHA256 `17ae2f80c0320c77e276b8630933b172f1cbf9e88cf15b3780c294d51c62eef7`）。
  dex 中 `hasKeyboardCapture` / `setKeyboardCaptureEnabled` 均命中，证明确实按 36.1 编译；
  6 个雷蛇类与 6 个设置字符串仍然齐全。
- 无线安装到平板（OPDxxxx / Android 17 / API 37，SSID HomeWiFi，192.0.2.10）：
  `adb tcpip 5555` → `adb connect 192.0.2.10:5555` →
  `adb -s 192.0.2.10:5555 install -r ...apk` → `Success`；
  `lastUpdateTime=2026-11-25 19:44:00`，`monkey` 冷启 `com.limelight.Game` 无崩溃。
- 触感/灯效的功能性验证仍未做（需要雷蛇 Kishi Ultra 接上平板实测）。

## 三、真机联调：0x0E PCM 触感为什么一开始完全不震（2026-11-25 晚）

在平板上接 Kishi Ultra（1532:071a，接口 2/3/4，触感接口 id4 IN 0x85 / OUT 0x05 64B）
实测排查，一共修了四个真问题：

1. **没有申请 USB 授权**。原实现直接 `attach()`，无权限时静默跳过，链路从未启动。
   现在 `UsbDriverService.handleUsbDeviceState()` 先 `hasPermission`，没有就
   `requestUsbPermission()`，授权广播回来后重新进入状态机再挂载。

2. **每帧先发 SET_REPORT 把设备打死**。鸿蒙侧文档写明：0x0E 接口只允许发流帧，
   查询/设置类命令会让设备停止播放帧直到重新插拔。原实现每帧先试 SET_REPORT，
   失败后才 claim + interrupt OUT，等于持续给设备下发设置类命令 → 写入连续失败
   → 自愈重挂 → 设备反复重新枚举（约 40s 一轮），表现为「插上有一下自检震动，
   之后彻底不震 + 反复弹 USB 授权框」。现在改为：挂载时一次性 claim，
   之后只走 interrupt OUT，SET_REPORT 仅在彻底写不出去时兜底一次。

3. **缺少挂载稳定窗口**。鸿蒙侧有 `ATTACH_DELAY_MS=900`，避开设备枚举后异步读
   报告描述符的窗口；移植时漏了。现在挂载后等 900ms 再发自检 / 触感帧。

4. **主机 rumble 幅度映射过弱**。主机常见强度 0x1000~0x3000（6%~19%），线性映射
   到 63 档只剩 4~12 档，几乎无感。改为感知曲线 `63 × norm^0.45`，非零下限 10。

修完后的判据（logcat `com.limelight.LimeLog`）：
- `0x0E 触感接口已定位 iface=4 OUT=0x5 IN=85`（接口选定正确）
- `设备应答#N=011300010e29fc...`（设备回显同一帧，证明 20B 流帧被接受）
- `自检震动 400ms 满幅` 后 `自检结束 写成功=true`（写路径通）
- 心跳 `failures=0` 持续不涨（无失败/无重枚举）

### 串流中拔插手柄后不震，必须重开串流才恢复

根因在 V+ 核心层而非触感驱动：串流开始后 slot 0 已按默认手柄公告给主机；重插
Kishi 时元数据变化，`ControllerHandler.sendControllerArrivalMetadataLocked()`
会先给主机发移除包再重新公告，Sunshine 收到后销毁虚拟手柄（含震动设备），
触感要等下一次串流重建才恢复。

修复：**类型未变时绝不为重新宣告而重建 slot 0** ——
`controllerNumber == 0 && previousMetadata.type == metadata.type` 时只更新本地
元数据并 `hapticsCoordinator.controllerArrived()`，不向主机发移除包。
（对应鸿蒙端 `fix(stream): never remove controller 0 just to re-announce`。）

### USB 授权框的说明

Android 的 USB 授权按「连接实例」记忆，每次物理重新插拔都必须由用户确认一次，
这是系统行为，应用无法绕过。60s 去重只防重复申请造成的弹窗风暴。
`设置 → 手柄 → 雷蛇 0x0E 高清触感` 关闭后完全不申请 USB 权限（也不再接管），
走系统震动路径，就不会再出现授权框。

### 本轮产物

`out/Moonlight-Vplus-12.15.33-RazerKishi-API36.1-final.apk`
48,663,927 B，SHA256 `c9af4ddf20b04531eb859c1d46f05b99524b8119d2959357cacc30e856ddd2b5`
（compileSdk/targetSdk 36.1，无线安装到 192.0.2.10:5555 成功）。

## 四、第二轮真机问题（21:00 后）

### L4/R4 背键 → DS5 触摸板按下

真机 `getevent` 实测：Kishi Ultra 的 **L4 = BTN_Z**、**R4 = BTN_C**（A 键是 BTN_GAMEPAD）。
鸿蒙侧 HID 报告里对应 u3/u6，语义就是 TOUCHPAD_FLAG。

- `ControllerHandler` 新增 `KEYCODE_BUTTON_Z / KEYCODE_BUTTON_C` 分支，按
  `TOUCHPAD_FLAG` 置位/清除，仅在 `hasKishiTouchpadPaddles` 时生效；
- `ControllerContext.sendControllerArrival()` 为雷蛇声明
  `TOUCHPAD_FLAG` + `LI_CCAP_TOUCHPAD`，主机模拟 DualSense 时即为触摸板按下；
- **不**强制把主机改成 DualSense（用户要求：主机没触摸板就不必生效）。

### 「关掉雷蛇触感开关就没震动」的根因

`dumpsys vibrator_manager` 显示平板只有 `Default HAL Vibrator (id=0)`（机身马达），
**雷蛇手柄在 Android 侧没有振动通道**，所以 Android Vibrator 兜底只会震平板，
震不到手柄。手柄震动只能走 USB 0x0E。

因此开关语义改为：

| 开关 | 行为 |
|---|---|
| 打开 | 0x0E 全量：DS5 PCM 高清触感 + 主机 rumble 直通 + 灯光 |
| 关闭 | 仍走 0x0E，但只做主机 rumble 直通（基础震动），不做 PCM 分析、不点灯 |

实现：`RazerKishiFeatureHub.pcmHapticsEnabled` 只拦 `onPcmFrame`，不影响
`onRumble`；`UsbDriverService` 不再在关闭时 `detach()`。
另外 `attach()` 的返回值现在用于设置 `needsAndroidRumbleFallback`，避免
「刚 attach、还没写出第一帧」时误判为接管失败。

产物：`out/Moonlight-Vplus-12.15.33-RazerKishi-API36.1-r3.apk`

### r4：关闭开关仍不震的最后一处根因

`UsbDriverService.startNow()` 里还留着旧赋值 `hub.hapticsEnabled = cfg.razer0eHaptics`，
开关关闭时整条 USB 触感链（含 sink 挂载）被直接停掉，所以一点震动都没有。
现在拆成两层：

- `hub.hapticsEnabled` 恒为 true（USB 触感链常开，否则手柄没有震动通路）；
- `hub.pcmHapticsEnabled = cfg.razer0eHaptics`（只决定是否消费 DS5 PCM 高清帧）。

`onPcmFrame` 也改为只按 `pcmHapticsEnabled` 拦截，`onRumble` 不再受开关影响。
产物：`out/Moonlight-Vplus-12.15.33-RazerKishi-API36.1-r4.apk`

## 五、Chroma 灯效（22:15 真机通过）

现象：主机 0x5502 灯色包能收到（`主机灯色变化 rgb=#F8DC00 第 N 包`），但手柄灯一直不亮。

根因：Android 版 `RazerKishiChroma.findProtocolInterface()` 直接返回**第一个 HID 接口**
（iface 0 = 手柄输入），把 90B Chroma feature report 发到了错误的接口，设备自然不响应。

修复：按鸿蒙 `RazerKishiChroma.attach()` 的打分规则重写接口定位 ——
HID 类 + 只要 OUT 端点 + 包长 < 64B（排除 0x0E 触感接口）+ interrupt 类型，
优先 `0x02` 端点地址与 16B 包长。真机命中 **iface 3（Protocol2.5, OUT 0x02/16B）**。

同时补了 `灯效帧 SUCCESS tx=N` / `灯效命令被拒 status=X` 日志，便于直接看设备是否接受
（status=0x02 为成功）。真机验证：进游戏后手柄 Chroma 灯条跟随主机 DS5 灯色变化，
主机侧虚拟 DS5 的灯效果也同步改变。

## 六、震动开关的最终语义（用户确认）

- **打开**：0x0E 触感链路工作（主机 rumble + 可用的 DS5 PCM 高清路径 + 灯光）。
- **关闭**：完全不接管 0x0E、不申请 USB 授权，**没有震动**（用户明确选择这样）。

补充事实（Sunshine 主机日志，本机 47989 端口在跑）：
`Sunshine` 当前 `gamepad = ds5`，但
`DualSense audio haptics routes: mode=legacy rumble  raw-pcm-chunks=0  ir-frames-sent=0`
说明主机把触觉音频转成 legacy rumble 包下发，**没有发 raw PCM**。
要让“高清 PCM 触感”真正生效，需要宿主端切到 raw PCM / IR 模式；客户端这边
已具备接收能力（`where` 即 `LI_CCAP_DS5_HAPTICS_PCM 0x200` 能力位，可按开关声明）。

## 七、最终产物

`out/Moonlight-Vplus-12.15.33-RazerKishi-API36.1-final2.apk`
48,665,387 B，SHA256 `57b9c78bb305f846d890efd7b7a38b863a8230715af78b5e3a35d69400f24b81`
compileSdk/targetSdk 36.1，无线安装到 192.0.2.10:5555 成功。

已真机验证：
- 0x0E 震动：开开关 → 有震动（自检 400ms 满幅 + 游戏 rumble）
- 串流中拔插手柄 → 不用重开串流仍有震动（slot 0 不再重建）
- Chroma 灯效：跟随主机 DS5 灯色
- L4/R4 → DS5 触摸板按下（主机为 DualSense 时生效）

未完成 / 需要宿主端配合：
- DS5 PCM 高清触感需要 Sunshine 端从 legacy rumble 切到 raw PCM；
  当前主机没发 PCM，所以“开关开/关”的震动质感差异只能靠 rumble 渲染区分。

## 八、移除「DS5 游戏自动切触控板」（2026-11-25 22:23）

按要求删除我们自己加的这套逻辑，V+ 自带的实现保留，其它功能一概未动。删除范围：

- 新文件 `Ds5GameTouchAutoSwitch.kt`（整文件删除）；
- `RazerKishiFeatureHub`：`touchAutoSwitch` 字段、`onPcmFrame()` 里的自动切换调用、
  `onHostLed()` 里的辅助判活调用，以及仅供它使用的 `hasNonSilentPcm()`；
- `Game.kt`：`ds5TouchAutoSwitch` 字段、tick 定时器、`bindDs5TouchAutoSwitch()`，
  以及会话开始/结束时对它的调用；
- `PreferenceConfiguration`：`ds5TouchAutoSwitch` 字段与读取；
- `preferences.xml`：`checkbox_ds5_touch_auto_switch` 开关项；
- `strings.xml` / `values-zh-rCN/strings.xml`：对应 title/summary 字符串。

验证（解压 dex + resources.arsc 计数）：`ds5_touch_auto_switch`、`Ds5GameTouchAutoSwitch`
均为 0；`checkbox_razer_0e_haptics`、`checkbox_ds5_led_sync`、`RazerKishiHaptics0E`(19)、
`RazerKishiChroma`(21) 全部保留。`BUILD SUCCESSFUL` 并已无线安装。

产物：`out/Moonlight-Vplus-12.15.33-RazerKishi-API36.1-final3.apk`
SHA256 `2a3a26a9ae5cb227f54f79e561afb72e9bdbee594def7d9a58eee0786f1f1009`
