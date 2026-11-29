# 跟随上游更新（自动同步 + 云端编译 + 发版）

本仓库是 [qiin2333/moonlight-vplus](https://github.com/qiin2333/moonlight-vplus) 的
GPL-3.0 分支，在 `v12.15.33` 之上叠加了雷蛇 Kishi Ultra 的触感移植代码。

- 仓库：`peterHPY/moonlight-vplus-r`
- 工作 / 默认分支：`rebuilt`

## 分支与保护

- `rebuilt` = 上游历史 + 移植提交，是默认分支，受分支保护：必须通过
  `lint-and-tests`、`build-apks` 两项检查，禁止强推与删除，要求线性历史。
- 上游同步与发版都走受控流程（PR / 带人工审批的 workflow）；
  上游代码不会在无人确认的情况下直接进入 `rebuilt`。

## 1. 自动同步（`Sync upstream`）

- 触发：每天 03:17 UTC 自动运行，也可在 Actions 页面手动 `Run workflow`
- 动作：
  1. 拉取上游所有 tag，只挑**最新正式版**（跳过 `-rc/-beta/-alpha`）
  2. 若 `rebuilt` 已包含该 tag → 直接结束
  3. 否则新建 `sync/upstream-<tag>` 分支并 `git merge` 该 tag
  4. 合并干净 → 用 `SYNC_PAT` 推送分支并向 `rebuilt` 开 PR
  5. 有冲突 → 中止合并、开 issue 列出冲突文件（不会产生半成品提交）
- PR 由维护者 review、CI 通过后合并；冲突只可能出现在本移植改过的文件上，
  按 issue 里的命令在本地解一次即可。

## 2. 云端编译（`Android CI`）

PR / `rebuilt` 推送 / tag 推送都会编译，纯 GitHub 托管 runner：

- 用仓库 Secret `DEBUG_KEYSTORE_B64` 还原本 fork 的签名密钥，构建前导出
  `DEBUG_KEYSTORE_PATH`；构建后用 `keytool` 校验 APK 签名证书
  （SHA-256 必须是 `37:00:A2:D6:…:7A:8A`，不符则 CI 失败）
- 版本号戳成 `<上游基线>.<CI run number>`（例如 `12.16-rc1.24`）
- 自动安装 `platforms;android-36`、`build-tools;36.x`、`ndk`、`cmake`，校验
  PyroWave / USB-IP 原生库已打包，产物为 `app-nonroot-debug-apk` 工件
- 第三方 Actions 全部钉 commit SHA（不使用浮动 tag）

## 3. 发版（`Publish APK`）

`Android CI` 在 `rebuilt` 上成功后才触发：

- **需要 `production` 环境人工审批**（Settings → Environments），不审批不会发布
- 发布 `v<version>` GitHub release，资产名 `Moonlight-VPlus-R-<version>.apk`
- release 说明 = 上游 release notes 原文 + “本分支改动”中文列表 + 构建信息
- 若配置了 `CNB_TOKEN`，同一 APK 会镜像到 CNB release 仓库
  `hpy-moonlight/moonlight-vplus-razer-release`（国内下载更快）

## 4. 下载与 App 内更新

- GitHub：[`peterHPY/moonlight-vplus-r/releases/latest`](https://github.com/peterHPY/moonlight-vplus-r/releases/latest)
- CNB：[`hpy-moonlight/moonlight-vplus-razer-release`](https://cnb.cool/hpy-moonlight/moonlight-vplus-razer-release/-/releases)
- App 内 `UpdateMetadataClient.fetchForChinese()` 先读本 fork 的 CNB release 页面，
  失败回退 GitHub release；`UpdateManager` 下载时优先 CNB CDN、GitHub 兜底，
  并按 release 里公布的 SHA-256 校验。

## 5. 签名

- 本 fork 使用独立生成的签名密钥（非上游正式密钥），证书 SHA-256：
  `37:00:A2:D6:FE:3D:98:30:58:53:5D:AA:BA:A5:5A:A9:42:2E:0E:E0:46:74:E6:6C:58:50:ED:FE:D7:43:7A:8A`
- 密钥只存在于 GitHub Actions Secrets `DEBUG_KEYSTORE_B64`（本地备份不入库）
- 本地构建若要与 CI 包互相覆盖升级，需设置同一把密钥：

```bash
DEBUG_KEYSTORE_PATH=/path/to/debug.keystore ./gradlew :app:assembleNonRootDebug
```

不设置时回退到 AGP 默认 debug keystore（只能覆盖安装用同一默认密钥构建的包）。

## 6. 手动流程（想在本机编译时）

```bash
git fetch upstream --tags
git switch -c sync/upstream-vX.Y.Z
git merge vX.Y.Z                     # 有冲突就解
# 按 README-PORT.md 准备 SDK / audio-haptics SDK，然后：
./gradlew :app:assembleNonRootDebug
```

## 已知限制

- 上游若改动 `ControllerHandler.kt` / `UsbDriverService.kt` 这类本移植插入过代码的文件，
  需要人工解冲突（同步任务会开 issue 提示）
- `usbip-backend`、HarmonyOS 相关的上游 workflow 在本 fork 中是关闭状态：它们需要上游
  的自托管环境或密钥，与本移植无关
- 发布通道只使用本 fork 的 debug 签名密钥；如要正式发布签名，需要另行配置签名 Secrets
