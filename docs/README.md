# CodeTern 文档

CodeTern 0.3.0 是一款独立维护的非官方 Android 客户端，通过 SSH 管理远端 Codex 会话。项目基于 [GHub](https://github.com/iawnix/GHub)，遵循 [GPL-3.0-only](../LICENSE) 许可。

## 使用 CodeTern

- [0.3.0 变更与迁移](releases/v0.3.0.md)说明现有用户如何保留本地数据。
- [安装与升级](getting-started.md#安装)介绍独立安装和从旧版 GHub Preview 升级的方法。
- [快速开始与常见问题](getting-started.md)介绍服务器配置、项目与会话、文件和终端。
- [连接与同步](connection-recovery.md)说明重连、后台保持、草稿和缓存的工作方式。
- [阅读、选择与复制](conversation-reading.md)说明跨屏拖选与单条回复的边界。
- [SSH 迁移](ssh-portability.md)说明配置导入、加密备份与恢复策略。

## 参与开发

- [贡献指南](../CONTRIBUTING.md)说明如何反馈问题、提交 Pull Request 和维护文档。
- [开发指南](development.md)介绍安装包的区别、构建环境、模块结构和离线界面预览。
- [测试指南](verification.md)列出电脑端界面测试、设备验证、SSH 集成测试和 CI 覆盖范围。
- [界面设计](ui-design.md)整理导航、排版、交互和适配约定。
- [协议实现](protocol.md)介绍 App Server 接口、会话生命周期和兼容策略。
- [发布指南](releasing.md)说明版本号、签名和 GitHub Release 草稿流程。

## 技术记录

- [0.3.0 本地联调、实测数据与最新交接](handoff-local-validation.md)
- [弱网会话交接与云端复测](handoff-session-recovery.md#云端续开发)
- [崩溃诊断与列表标识](crash-investigation.md)
- [选择面板设计记录](ui-review-0.1.28.md)
- [Termux 组件与本地修改](../terminal/UPSTREAM.md)
- [第三方组件许可](../THIRD_PARTY_NOTICES.md)
