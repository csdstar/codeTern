# CodeTern 开发指南

## 构建环境

| 依赖 | 版本 |
|---|---|
| JDK | 21 |
| Android SDK Platform | 36 |
| Android SDK Build Tools | 35.0.0 |
| 最低运行版本 | Android 10 / API 29 |

项目使用 Gradle Wrapper 管理 Gradle 版本。Android Studio 可直接打开仓库根目录。

命令行构建时配置 JDK 和 SDK 路径：

```sh
export JAVA_HOME=/path/to/jdk-21
export ANDROID_HOME=/path/to/android-sdk
export PATH="$JAVA_HOME/bin:$ANDROID_HOME/platform-tools:$PATH"
```

也可以在本机 `local.properties` 中设置 `sdk.dir=/path/to/android-sdk`。

## 构建与安装

CodeTern 0.3.0 的四种安装包均显示为 **CodeTern**。Gradle 的 `appVariant` 属性决定应用 ID，`Debug` 和 `Release` 决定构建类型。两者可以分别指定。

| Gradle 参数 | 应用 ID | 用途 |
|---|---|---|
| 省略 `appVariant` | `dev.codetern.app` | 独立正式包，为未来发布预留 |
| `-PappVariant=local` | `dev.codetern.local` | 本机独立安装，使用调试签名，可与旧版和正式包共存 |
| `-PappVariant=legacy` | `dev.remotegpt.preview` | 从旧版 GHub Preview 原位升级，要求签名一致且版本代码允许升级 |
| `-PappVariant=qa` | `dev.codetern.qa` | 仅供自动化测试和开发验证，数据可随测试清空 |

没有空闲手机时，可先运行[电脑端界面测试](verification.md#在电脑上检查界面)。

开发与测试只用 `qa`。以下命令需要 Python 3 和 Android SDK Command-line Tools 中的 `apkanalyzer`。运行前请确认仅连接了目标测试模拟器。

```sh
./gradlew -PappVariant=qa :app:assembleDebug :app:assembleDebugAndroidTest &&
  python3 scripts/qa_apks.py debug &&
  adb install -r app/build/outputs/apk/debug/app-debug.apk
```

QA 的测试 APK 使用 `dev.codetern.qa.test`。各安装包的 Activity 和测试类仍位于 `dev.remotegpt.app` 命名空间。切换安装包后请重新构建，同一构建类型的输出文件会共用路径。需要保留旧数据时，先阅读[安装与升级说明](getting-started.md#安装)。

Release 构建与签名见[发布指南](releasing.md)，日常检查见[测试指南](verification.md)。

## 项目结构

| 目录 | 职责 |
|---|---|
| `app/` | Compose 界面、ViewModel、Room 缓存、凭据存储、文件选择与系统集成 |
| `codex-client/` | 纯 JVM 的 SSH、App Server 协议、会话同步和 SFTP |
| `terminal/` | Termux 终端模拟器、渲染与 SSH PTY 适配 |
| `scripts/` | 协议探针、隔离测试环境、设备测试与图标生成 |
| `docs/` | 使用、设计、协议、测试和发布文档 |
| `licenses/` | 随应用分发的第三方许可证 |

协议行为从 [CodexApi](../codex-client/src/main/kotlin/dev/remotegpt/client/CodexApi.kt) 和[协议文档](protocol.md)开始阅读；界面入口为 [Workbench](../app/src/main/java/dev/remotegpt/app/ui/Workbench.kt)。连接与资源生命周期主要由 [WorkbenchViewModel](../app/src/main/java/dev/remotegpt/app/WorkbenchViewModel.kt) 管理。

## 离线界面预览

Debug 构建中的 `DesignPreviewActivity` 使用实际组件和示例数据展示界面。可在 Android Studio 打开 [DesignPreviewActivity.kt](../app/src/debug/java/dev/remotegpt/app/DesignPreviewActivity.kt) 查看 Compose Preview，也可在模拟器中启动：

```sh
adb shell am force-stop dev.codetern.qa
adb shell am start -n dev.codetern.qa/dev.remotegpt.app.DesignPreviewActivity \
  --es theme light --es screen code
```

切换场景时先结束预览进程，再使用新的参数启动。`theme` 支持 `light` 和 `dark`。

| `screen` | 内容 |
|---|---|
| `projects`、`sessions` | 项目与会话列表 |
| `chat`、`reference` | 聊天和完整输入布局 |
| `workspace`、`approval` | 工作区操作和审批 |
| `questions`、`questions-multi` | 单题和多题问答预览，提交只改变预览状态 |
| `status`、`markdown`、`math`、`code` | 状态、Markdown、数学公式、命令与代码阅读 |
| `picker-model`、`picker-effort`、`picker-model-long`、`picker-model-running` | 模型与英文强度滑杆、长列表、任务运行时的下一条设置 |
| `picker-hosts`、`picker-projects` | 服务器和项目选择 |
| `terminal`、`terminal-multi` | 终端和多会话切换 |
| `hosts`、`settings` | 服务器列表与设置 |
| `host`、`host-editor` | 服务器概览与基础配置 |
| `icons` | 应用内的 Phosphor 图标集 |
| `host-editor-auth`、`host-editor-jumps`、`host-editor-remote` | 认证、跳板机与远端配置 |

预览入口仅打包到 Debug APK，数据来自本地示例。文档截图可使用上述场景生成，公开前请检查画面中是否包含私人信息。

## 修改界面和资源

组件、颜色与交互规则见[界面设计](ui-design.md)。新增文字时同步维护中英文字符串资源。应用内图标来源与生成方式见 [Phosphor 记录](../app/design/phosphor/UPSTREAM.md)。CodeTern 启动图标的源文件为 [codetern-icon.svg](../app/design/brand/codetern-icon.svg)，可在[品牌资源目录](../app/design/brand/)中查看预览。

`dist/` 用于本地 APK、截图和验证报告，`.remote-gpt/` 用于本机开发资料；两个目录均由 Git 忽略。公开文档中的图片放在 `docs/images/`。
