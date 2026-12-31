# CodeTern 发布指南

[发布工作流](../.github/workflows/release.yml)只在本仓库创建 GitHub Release 草稿。正式包使用 `dev.codetern.app`。当前开发版本为 `0.3.0`，对应 `versionCode 67`。推送普通分支不会创建发行版。

**正式证书尚未创建。** 在维护者独立准备正式签名材料、核实公开指纹并配置本仓库之前，工作流无法生成发布草稿。请勿把本地自用包、迁移包、测试包或其他项目的证书用于公开发布。

## 独立维护与来源

仓库归属、许可证和 Android 安装身份分别处理。CodeTern 基于 GHub 0.1.64 继续开发。公开源码时保留 [GPL-3.0-only](../LICENSE)、原有版权声明、[修改日期和第三方归属](../THIRD_PARTY_NOTICES.md)，同时更新应用内使用的[声明副本](../licenses/THIRD_PARTY_NOTICES.md)。发布 APK 时在同一下载页提供对应版本的完整可构建源码，包含项目脚本与终端组件修改。具体条件见 [GPLv3 第 4 至 6 条](https://spdx.org/licenses/GPL-3.0-only.html)。

独立项目位于 [csdstar/codeTern](https://github.com/csdstar/codeTern)。从这里克隆时 `origin/main` 即独立主线。原 fork 保留用于回溯提交和原有评审，两者不共享发布流程。

GitHub 也提供 [Leave fork network](https://docs.github.com/en/pull-requests/how-tos/work-with-forks/detaching-a-fork)。自助退出有仓库可见性、大小和下游 fork 限制，操作不可逆，可能损失 issue、PR、星标等仓库元数据。退出前先核对 GitHub 页面列出的影响。解除关联后，来源和许可声明仍需保留。

## 首次配置

维护者应离线保管并独立备份 CodeTern 正式签名密钥及恢复资料。后续覆盖升级需要保持签名身份。密钥、口令和本地路径都不应出现在仓库文件、更新说明或工作流日志中。

在本仓库的 **Settings → Secrets and variables → Actions** 配置以下项目。

| 类型 | 名称 | 内容 |
|---|---|---|
| Repository variable | `CODETERN_RELEASE_CERT_SHA256` | 独立核实的正式签名证书 SHA-256 公开指纹，64 位十六进制，允许每两个字符间用冒号分隔 |
| Secret | `CODETERN_RELEASE_KEYSTORE_BASE64` | 正式签名密钥库的 Base64 编码 |
| Secret | `CODETERN_RELEASE_STORE_PASSWORD` | 密钥库口令 |
| Secret | `CODETERN_RELEASE_KEY_ALIAS` | 正式签名密钥别名 |
| Secret | `CODETERN_RELEASE_KEY_PASSWORD` | 密钥口令 |

从维护者保管的公开证书取得指纹。请独立复核指纹后固定仓库变量，避免把待发布 APK 自报的指纹当作信任依据。APK 文件的 SHA-256 校验和与证书指纹用途不同。若指纹不匹配，应先查明原因，保留原有指纹配置。

## 准备标签

1. 在 [应用构建配置](../app/build.gradle.kts) 更新 `versionName` 并递增 `versionCode`。确认默认 `appVariant` 为 `public`。
2. 在 `docs/releases/v<版本>.md` 写清变更、兼容范围和已知问题。保留 [GPL-3.0-only](../LICENSE)、[第三方声明](../THIRD_PARTY_NOTICES.md) 和 [终端组件修改记录](../terminal/UPSTREAM.md)。
3. 按[测试指南](verification.md)检查变更。核实仓库归属、目标提交和版本后，由获授权的维护者向本仓库推送对应的 `v主版.次版.修订版` 标签。建议限制发布标签的创建和修改权限。

## 工作流检查

- [常规检查](../.github/workflows/check.yml)中的 JVM 测试、Lint 和编译必须成功。发布流程显式设置 `allow_device_failures: false`，设备验证通过后才能准备草稿。维护者仍须检查 API 29、35 的设备报告和 API 35 的 Release 运行报告。设备测试使用独立的 `qa` 包，Release 测试同时设置 `-PtestBuildType=release`。
- 工作流核对标签、检出提交和源码版本，固定使用默认的 `-PappVariant=public`，运行 Release 单测、Lint 及构建。仅接受本次构建在固定输出位置生成的 `app-release-unsigned.apk`，拒绝外部变体和签名覆盖。没有上传本地 APK 或指定其他构建目录的入口。
- 签名材料仅交给单独的签名步骤，临时密钥库在该步骤退出时清除。签名前后均检查清单包名和 `debuggable=false`。最终核对版本名、版本号、签名有效性、单一签名证书及其固定指纹，并拒绝标准 Android 调试证书。即使 `local`、`legacy` 或 `qa` 使用 Release 优化，也不能替代正式包。
- 源码包从标签对应的提交归档，核验许可证及第三方声明。草稿附件只取本次验证的产物。测试报告和 R8 映射单独保存在 Actions 运行记录中。

## 人工公开前复核

| 草稿附件 | 用途 |
|---|---|
| `codetern.apk` | 已核对正式证书、版本和清单的 Android 安装包 |
| `codetern-source.tar.gz` | 同一提交的对应源码，含终端组件修改、GPL 许可证和第三方声明 |
| `SHA256SUMS` | 上述两个文件的 SHA-256 校验和 |

1. 确认草稿属于 CodeTern 仓库，标签指向已审核的提交。核对更新说明、公开证书指纹及全部附件，删除可能暴露设备、用户或本机路径的信息。
2. 下载草稿附件并运行 `sha256sum -c SHA256SUMS`。使用 Android SDK 的 `apksigner verify --verbose --print-certs codetern.apk` 复核证书 SHA-256，并用 `apkanalyzer manifest` 复核包名、版本和调试标志。
3. 检查模拟器报告。若出现基础设施故障，在隔离测试环境补测并记录结果。未排除回归前保留草稿。验证全新安装和启动，已有同签名正式版本时还应验证覆盖升级与数据保留。
4. 确认检查通过后，由维护者在本仓库的 Releases 页面手动公开。工作流不会自动公开或设置为最新版本。
