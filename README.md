<img src="app/design/brand/codetern-icon-512.png" alt="CodeTern" width="84" height="84" />

# CodeTern

在 Android 手机上接续远端 **Codex** 会话。

CodeTern 通过 SSH 连接 Linux 开发机。你可以在手机上查看长时间运行的任务、搜索对话、补充指令、回答提问、处理审批，或打开同一项目的文件与终端。任务在远端运行。

本项目基于 [iawnix/GHub](https://github.com/iawnix/GHub) 独立维护，采用 [GPL-3.0-only](LICENSE)。CodeTern 与 OpenAI 无隶属关系，也未获其背书。

[快速开始](docs/getting-started.md) · [0.3.0 变更](docs/releases/v0.3.0.md) · [构建与测试](docs/development.md) · [协议](docs/protocol.md) · [贡献指南](CONTRIBUTING.md)

## 功能

- **接续工作**　按服务器和项目管理会话。写入权被其他进程占用时，可以只读浏览已保存的历史，等原进程释放后再重试。
- **弱网阅读**　先显示加密缓存，联网后按轮次核对最近的问答。向上翻页读取早期历史，按需展开工具与长输出。连接中断时保留已保存的内容和阅读位置。
- **会话状态**　点输入框上方的状态栏或输入 `/status`，查看上下文、账户额度、任务进度与权限。未登录、离线或数据不足时显示相应提示。
- **阅读与查找**　在渲染后的回复上跨段、跨屏拖选，公式复制为 LaTeX。支持原文、代码高亮、Diff、折叠执行记录与会话内搜索。[查看操作说明](docs/conversation-reading.md)
- **模型与权限**　在同一面板切换模型和拖动选择推理强度。支持计划模式、会话目标、审批策略和沙箱设置。
- **任务与审批**　跟踪输出和文件改动，回答交互提问，收到任务结束或待处理事项的通知。Android 12 及以上可解锁后直接处理通知中的审批。
- **排队与引导**　使用服务端队列或本机队列，也可以向正在运行的任务补充指令。中断后可修改原输入并重新发送。发送结果不确定时保留草稿，由你核对。
- **SSH 与文件**　支持多级跳板、密钥与密码认证、OpenSSH 配置导入和加密备份。通过 SFTP 上传、下载、预览及编辑文件，保存前检查远端改动。[了解备份与恢复](docs/ssh-portability.md)
- **交互终端**　支持 Vim、tmux、多终端、组合键与修饰键锁定、双指缩放和横屏输入。

## 界面预览

<p>
  <img src="docs/images/codetern-chat.png" alt="会话中的执行摘要、正文高亮和文件增删行" width="250" />
  <img src="docs/images/codetern-models.png" alt="同一面板里的模型列表、思考强度滑杆和当前英文档位" width="250" />
  <img src="docs/images/codetern-status.png" alt="会话状态中的上下文、账户额度与重置时间" width="250" />
</p>

以上是 CodeTern 0.3.0 的 Android 界面。示例中的账户、额度和会话均为测试数据。另见[回答问题](docs/images/codetern-questions.png)、[多题导航](docs/images/codetern-questions-multi.png)、[跨公式选取](docs/images/codetern-selection.png)和[生成说明](docs/images/README.md)。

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
    cli["Codex CLI · --remote unix://"] --> server
    desktop["ChatGPT 桌面端"] --> server
    ssh --> files["SFTP 文件操作"]
    ssh --> terminal["PTY 交互终端"]
```

任务在开发机上运行，手机负责交互和状态同步。SSH 凭据在本机通过 Android Keystore 加密保存。诊断由用户主动导出。连接恢复与后台行为见[连接与同步](docs/connection-recovery.md)。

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

四种构建均显示 **CodeTern**。首次迁移请保留原应用并先导出 [SSH 备份](docs/getting-started.md)。旧版覆盖包可升级签名相同的 GHub Preview 及之前的 CodeTern 兼容包。它不能覆盖上游正式版。跨应用 ID 时，私有数据库与密钥不会自动迁移。

## 参与贡献

欢迎在本项目讨论使用场景、复现条件和改动方案。提交前请阅读[贡献指南](CONTRIBUTING.md)，移除日志、截图中的个人数据和凭据。

## 许可证

CodeTern 最初基于 GHub 0.1.64（`eae987b`），已整合[上游修订 1a8bd1b](https://github.com/iawnix/GHub/commit/1a8bd1bb79224f7de57d054ca2a309affaf0ac7e)。CodeTern 贡献者于 2026 年 12 月 28 日、29 日和 31 日修改了会话界面、连接恢复、文件管理、SSH 配置迁移、应用标识与发布流程。原项目作者和贡献者的权利及许可声明保留。终端组件源自 [Termux](https://github.com/termux/termux-app)，SSH 配置迁移参考并包含 Infinifar 的 [GHub PR #22](https://github.com/iawnix/GHub/pull/22) 相关工作。

本项目按 [GNU GPL 第 3 版](LICENSE) 分发，在法律允许的范围内不提供担保。详情见[第三方声明](THIRD_PARTY_NOTICES.md)、[终端组件说明](terminal/UPSTREAM.md)和[源码与发行要求](docs/releasing.md)。
