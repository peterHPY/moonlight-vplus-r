# Security Policy

## 报告问题

- 本 fork 的移植代码、更新通道、CI 配置相关问题：请使用 GitHub 的私密漏洞报告
  （Security → Advisories → *Report a vulnerability*），或直接联系仓库维护者。
  请不要先开公开 issue。
- 上游 Moonlight V+ / Moonlight 自身的问题，请报给对应上游项目。

## 发布与供应链

- 发版只从受保护分支 `rebuilt` 产出；PR 必须通过 `lint-and-tests` 与 `build-apks`
  两项检查，分支禁止强推和删除。
- 所有第三方 GitHub Actions 都钉在 commit SHA 上，不使用浮动 tag。
- 发版 workflow 绑定 `production` 环境，需要维护者人工审批才会创建 release。
- App 内更新优先使用 CNB 镜像、GitHub release 兜底，并校验 release 公布的 SHA-256。
- 签名密钥只存放在 GitHub Actions Secrets（`DEBUG_KEYSTORE_B64`），仓库中没有任何
  密钥、令牌或个人数据（历史已在 2026-11-29 重写清理）。
- 建议仓库维护者定期轮换 GitHub PAT 与 CNB Token。

## 签名与包名

- 应用 ID：`com.limelight.vplusr`（中性名称，与上游 `com.limelight.qiin` 不冲突）。
- 发布 APK 使用本 fork 独立生成的签名密钥，证书 SHA-256：
  `37:00:A2:D6:FE:3D:98:30:58:53:5D:AA:BA:A5:5A:A9:42:2E:0E:E0:46:74:E6:6C:58:50:ED:FE:D7:43:7A:8A`
- 该密钥不同于上游官方签名，与上游 APK 不能互相覆盖升级。

## 许可与商标

- 本项目以 GPL-3.0 发布，基于 [qiin2333/moonlight-vplus](https://github.com/qiin2333/moonlight-vplus)。
- 本项目是个人移植，不隶属于 Razer、Sony 或其他厂商；“Razer”“Kishi”“DualSense”
  等商标归各自所有者。
