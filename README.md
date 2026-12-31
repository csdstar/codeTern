<img src="app/design/brand/codetern-icon-512.png" alt="CodeTern" width="84" height="84" />

# CodeTern

在 Android 手机上接续远端 **Codex** 会话。

CodeTern 通过 SSH 连接 Linux 开发机。你可以在手机上查看长时间运行的任务、搜索对话、补充指令、回答提问、处理审批，或打开同一项目的文件与终端。任务在远端运行。

本项目基于 [iawnix/GHub](https://github.com/iawnix/GHub) 独立维护，采用 [GPL-3.0-only](LICENSE)。CodeTern 与 OpenAI 无隶属关系，也未获其背书。

[快速开始](docs/getting-started.md) · [0.2.0 变更](docs/releases/v0.2.0.md) · [构建与测试](docs/development.md) · [协议](docs/protocol.md) · [贡献指南](CONTRIBUTING.md)

## 功能

- **会话工作台**：按服务器和项目组织会话，支持新建、归档、历史记录、会话内查找、在同一面板切换模型和拖动选择思考强度，以及计划模式（`/plan`）、远端会话目标（`/goal`）和沙箱/审批权限设置。
- **任务与审批**：接收流式回复，查看执行过程、工具调用、命令输出和文件改动，在手机上回答交互提问、处理命令与文件审批；待处理请求滚出视野时提供查看入口。后台时任务完成、失败、待审批和待回答会发送系统通知，Android 12 及以上可解锁后直接处理通知审批，旧版 Android 打开应用确认。
- **排队、引导与修改**：任务运行中可排队发送消息（支持官方队列与本地队列降级，可查看、编辑与删除），或向活动任务发送实时引导；最新任务确认停止后，可修改原输入并重新发送，保留原始记录和未发送草稿。
- **代码阅读**：Markdown、LaTeX 行内与独立公式、语法高亮、Diff、自动换行和全屏阅读，命令、输出、代码、表格与公式均可复制。
- **远程文件**：通过 SFTP 浏览、上传、下载、预览图片和编辑文本，保存时检查远端修改。
- **交互终端**：支持 Vim、tmux、多个终端、组合键与修饰键锁定、双指缩放和横屏输入。
- **连接与输入**：多级 SSH 跳板、密钥与密码认证、断线重连与后台保持、本地草稿，以及图片、拍照和文件附件。
- **Android 原生界面**：Kotlin、Jetpack Compose、Material 3，支持中文、English、深浅色主题和本地存储占用管理。

## 界面预览

<p>
  <img src="docs/images/codetern-chat.png" alt="会话中的执行摘要、正文高亮和文件增删行" width="250" />
  <img src="docs/images/codetern-models.png" alt="同一面板里的模型列表、思考强度滑杆和当前英文档位" width="250" />
  <img src="docs/images/codetern-questions.png" alt="问题卡片的编号选项、补充回答、跳过和发送" width="250" />
</p>

这些是 CodeTern 0.2.0 在电脑上使用示例数据渲染的 Android 界面。另见[多题导航](docs/images/codetern-questions-multi.png)、[跨公式选取](docs/images/codetern-selection.png)和[生成说明](docs/images/README.md)。

## 快速开始

需要 Android 10 或更新版本，以及可通过 SSH 访问、已安装 Codex CLI **0.164.0 或更新的 0.x 版本**的 Linux 主机。

1. 在本仓库根目录按[构建说明](#从源码构建)生成并安装 APK。正式发行包与自用包的应用 ID 和签名相互独立。
2. 在开发机完成 Codex 登录或模型提供方配置。已运行的 App Server 可直接复用。
3. 在 CodeTern 的「设置 → 服务器」中添加或[导入 SSH 连接](docs/ssh-portability.md)，核对主机指纹后连接。
4. 选择项目，打开已有会话或新建会话。

服务 Socket 路径留空时，CodeTern 连接当前持有默认共享 Socket 的 App Server。ChatGPT 桌面端与 Codex daemon 在同一远端用户下默认共用 `~/.codex`。如果默认 Socket 不可用，CodeTern 会引导你运行 `codex app-server daemon bootstrap`，完成后重新连接。`codex app-server daemon version` 可用于查看版本和排障。

在开发机运行 `codex --remote unix://` 也可连接默认共享 Socket。多级跳板、自定义 Socket 和连接排障见[使用指南](docs/getting-started.md)。

## 工作方式

```mermaid
flowchart LR
    app["CodeTern · Android"] --> ssh["SSH"]
    ssh --> proxy["codex app-server proxy"]
    proxy --> server["共享 App Server"]
    cli["Codex CLI"] --> server
    desktop["ChatGPT 桌面端"] --> server
    ssh --> files["SFTP 文件操作"]
    ssh --> terminal["PTY 交互终端"]
```

任务在开发机上运行，手机负责交互和状态同步。SSH 凭据在本机通过 Android Keystore 加密保存；诊断由用户主动导出。连接恢复与后台行为见[连接与同步](docs/connection-recovery.md)。

## 从源码构建

准备 JDK 21、Android SDK Platform 36 和 Build Tools 35.0.0。在项目根目录构建本机独立安装包。

```sh
./gradlew -PappVariant=local :app:assembleRelease
```

Windows 使用 `gradlew.bat`。输出文件位于 `app/build/outputs/apk/release/app-release.apk`。此构建启用优化，使用本机 Android 调试证书签名，不用于正式发布。

| 用途 | 应用 ID | 选择方式 |
| --- | --- | --- |
| 本机独立安装 | `dev.codetern.local` | `-PappVariant=local` |
| 旧开发包原位升级 | `dev.remotegpt.preview` | `-PappVariant=legacy`，需与旧包使用相同证书 |
| 隔离自动化测试 | `dev.codetern.qa` | `-PappVariant=qa`，测试可能清空该包数据 |
| 正式发行 | `dev.codetern.app` | `-PappVariant=public`，需独立发行签名 |

四种构建均显示 **CodeTern**。首次迁移请保留原应用并先导出 [SSH 备份](docs/getting-started.md)。旧版覆盖包仅面向相同签名的 GHub Preview，不能覆盖上游正式版。跨应用 ID 时，私有数据库与密钥不会自动迁移。

## 参与贡献

欢迎在本项目讨论使用场景、复现条件和改动方案。提交前请阅读[贡献指南](CONTRIBUTING.md)，移除日志、截图中的个人数据和凭据。

## 许可证

CodeTern 最初基于 GHub 0.1.64（`eae987b`），已整合[上游修订 1a8bd1b](https://github.com/iawnix/GHub/commit/1a8bd1bb79224f7de57d054ca2a309affaf0ac7e)。CodeTern 贡献者于 2026 年 12 月 28 日、29 日和 31 日修改了会话界面、连接恢复、文件管理、SSH 配置迁移、应用标识与发布流程。原项目作者和贡献者的权利及许可声明保留。终端组件源自 [Termux](https://github.com/termux/termux-app)，SSH 配置迁移参考并包含 Infinifar 的 [GHub PR #22](https://github.com/iawnix/GHub/pull/22) 相关工作。

本项目按 [GNU GPL 第 3 版](LICENSE) 分发，在法律允许的范围内不提供担保。详情见[第三方声明](THIRD_PARTY_NOTICES.md)、[终端组件说明](terminal/UPSTREAM.md)和[源码与发行要求](docs/releasing.md)。
