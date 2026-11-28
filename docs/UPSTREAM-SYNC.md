# 跟随上游更新（自动同步 + 云端编译）

本仓库是 [qiin2333/moonlight-vplus](https://github.com/qiin2333/moonlight-vplus) 的分支，
在 `v12.15.33` 之上叠加了雷蛇 Kishi Ultra 的移植代码。上游发新版本后，用两条 GitHub
Actions 流水线保持同步并自动产出 APK，不需要本地编译。

## 仓库结构

- `main` = 上游某个 release tag 的完整历史 + 两个移植提交（`feat(kishi): …`、`docs: …`）
- 移植改动集中在 18 个文件：5 个新文件（`app/src/main/java/com/limelight/binding/input/haptics/`）
  + 上游 8 个文件的少量插入 + 文档（`NOTICE.md`、`README-PORT.md`、
  `docs/PORT-NOTES-12.15.33.md`）
- 上游历史完整保留，因此 `git merge` 一个新 tag 只会带上上游自己的改动

## 1. 自动同步（`Sync upstream`）

- 触发：每天 03:17 UTC 自动运行，也可在 Actions 页面手动 `Run workflow`
- 动作：
  1. 拉取上游所有 tag，挑出**最新的正式版**（跳过 `-rc/-beta/-alpha`）
  2. 若当前 `main` 已经包含该 tag → 直接结束
  3. 否则新建 `sync/upstream-<tag>` 分支并 `git merge` 该 tag
  4. 合并干净 → 推送分支并开 PR（标题 `chore: sync upstream <tag>`）
  5. 有冲突 → 中止合并、同时开一个 issue，列出冲突文件
- 冲突只可能出现在我们改动过的那 18 个文件上（上游碰巧也改了同一段代码），
  按 issue 里的命令在本地解一次即可，下次同步继续自动跑

## 2. 云端编译（`Android CI`，上游自带）

PR 和 `main` 的每次推送都会跑，纯 GitHub 托管 runner，无需自备机器：

- `AUDIO_HAPTICS_SDK_REF` 固定为 `b3f97c3b…`（audio-haptics SDK 的 CI 版本）
- 自动安装 `platforms;android-36`、`platforms;android-36.1`、`build-tools;36.0.0`、
  `ndk;28.2.13676358`、`cmake;3.22.1`
- 产出 debug APK（`app-nonroot-debug-apk` 工件）并校验 PyroWave / USB-IP 原生库已打包

PR 上跑绿了再合并，就等于“上游新版本 + 我的代码”能一起编译通过。

## 3. 自动发版（`Publish APK`）

`Android CI` 在 `main` 上成功后自动触发：

- 下载当次 CI 的 APK
- 删除旧的 `razer-latest` release，用同一个 tag 重建
- release 说明里写入上游基线 tag、移植提交、APK 大小与 SHA-256

固定下载地址：

```
https://github.com/peterHPY/moonlight-vplus-razer/releases/latest
```

APK 是 debug 签名（上游正式签名密钥没有给本 fork），和目前真机验证用的是同一个签名，
可以直接覆盖安装升级。

## 手动流程（想在本机编译时）

```bash
git fetch upstream --tags
git switch -c sync/upstream-vX.Y.Z
git merge vX.Y.Z                     # 有冲突就解
# 按 README-PORT.md 准备 SDK / audio-haptics SDK，然后：
./gradlew :app:assembleNonRootDebug
```

## 已知限制

- 上游若改动 `ControllerHandler.kt` / `UsbDriverService.kt` 这类我们插入过代码的文件，
  需要人工解冲突（同步任务会开 issue 提示）
- `usbip-backend`、HarmonyOS 相关的上游 workflow 在本 fork 中是关闭状态：它们需要上游
  的自托管环境或密钥，与本移植无关
- release 通道仅 debug 签名；如需正式签名，需要在仓库 Secrets 里配置上游的签名变量
