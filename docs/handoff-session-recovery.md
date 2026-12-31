# CodeTern 弱网会话开发报告与交接

2026-12-31 按维护者要求在断网前暂停。独立仓库 [csdstar/codeTern](https://github.com/csdstar/codeTern) 的 main 已集成原三条开发线。代码检查点为 `be3556e`，未发布 0.3.0。请从这个版本继续，不要重复合入旧 wip 分支。原贡献及包名详见[上次交接](handoff-2026-12-31.md)。本轮没有向 GHub 提交独立功能。

## 已交付源码

- 以完整轮次优先读最近 4 轮摘要，向上每页 8 轮，详情分页，支持按需取回输出、取消加载和滚动定位。通过 revision 与前后轮头校验重用缓存。只读浏览不接管写入者。
- Room v5 加密历史、离线阅读、断线保存、账号校验和过期标记。状态面板区分当前上下文、累计消耗和账户额度。已知客户端命令在本机处理。
- [三款终端图标](../app/design/brand/candidates.png)保留可编辑矢量和原设计。当前暂用 C，等维护者决定。

## 上游和独立项目的边界

| 原贡献 | 最后提交 | 范围 |
| --- | --- | --- |
| [GHub #28](https://github.com/iawnix/GHub/pull/28) | `cef8673` | 跨段选择、原文、折叠、主题和 ANSI |
| [GHub #29](https://github.com/iawnix/GHub/pull/29) | `8f01278` | 复用 #25 的写入冲突判定，落盘快照、前台只读轮询及手动重试 |
| [GHub #30](https://github.com/iawnix/GHub/pull/30) | `ae92917` | SSH 导入、#22 v1 兼容、加密备份和系统目录选择 |

[原 #24 已关联](https://github.com/iawnix/GHub/pull/24#issuecomment-8243931895)。上一阶段六种合并顺序的树一致，`c2e6592` 保留原项目和独立项目历史。没有关闭原 PR 或改动旧分支。独立仓库从 `ed0ff1d` 继续，保留 GPL 和作者归属。原工作区的 `origin` 仍指向 GHub-fork，独立项目远程名为 `codetern`。新克隆直接从独立仓库的 main 建开发分支。

## 集成和后续迭代

| 检查点 | 已完成工作 |
| --- | --- |
| `05859a4` | 整合缓存、分页、状态三条开发线，处理 resume 期间到达的事件。首轮集成 432 项 JVM 通过 |
| `58e4d00`、`9ef3642` | 把可选预读的超时限制到传输阶段。身份核验前阻止写入，退休旧连接，断线提交最后快照 |
| `692cb47`、`f442af0`、`f7ac4c8` | 终端图标、同步权限与状态、处理粘贴命令的隐藏字符 |
| `bfb2705` | 近处阅读锚点初读 4 至 16 轮，深处提供按需定位。批量读取可取消并限制内存 |
| `6dcec8e`、`be3556e` | 权限变更待确认时暂停投递，处理明细翻页遇到完成事件的游标和输出覆盖。仍有下方待修时序 |

## 协议与数据保护

- 查看 `HistoryWindow.kt`、`HistoryPaging.kt`、`HistoryItems.kt`、`SavedHistory.kt` 和 `WorkbenchViewModel.kt`。通过 `thread/resume` 跳过完整轮体，再用 `thread/turns/list` 的 `summary` 取首屏。展开使用 `thread/items/list`，支持时用 `thread/items/read` 补延迟输出。大段用户正文、模型回答和旧服务端内联结果仍可能很大。限首屏仅影响客户端读取，不修改远端上下文。
- 只在缓存完整、前后 `notLoaded` 轮头和恢复响应的非空版本都能核对时复用。缺失版本、截断、回滚和不连续游标都应重验。断帧重取当前页，已经完整落盘的轮次可离线读。无法在半条 JSON 内继续。独立进程持有写锁时只能读取已保存记录，不能把它当作实时审批流。
- `ConversationStore.kt` 使用 Android Keystore 保护密钥和 AES-GCM 加密历史项，缓存按服务器、SSH 路线、用户、Codex 路径、Socket 及可核验身份分区。保留最近 64 轮以内，单会话上限 16 MiB，容量预算 64 MiB、128 个会话、30 天。极长输出和差异保留有限内容并标记截断。旧缓存、索引和草稿不能视作全库加密。匿名认证方式缺少稳定身份，断线期间换 API Key 无从判断，建议按账户分开服务器配置。
- 参见 [App Server](https://developers.openai.com/codex/app-server/) 和 [CLI 命令](https://developers.openai.com/codex/cli/slash-commands/)。`/status` 打开会话状态，`/permissions` 和 `/approvals` 打开权限入口。另有模型、计划、目标等本地入口。CLI 命令依赖具体客户端支持。
- `thread/tokenUsage/updated` 的 `last.totalTokens` 和 `modelContextWindow` 用于上下文，剩余比例按 CLI 的 12000 Token 预留基线估算。`total.totalTokens` 仅作累计量。两版本临时会话中，窗口 258400、单次 22395，累计从 22395 变为 44790。
- `account/read` 核对认证类型，`account/rateLimits/read` 和 `account/rateLimits/updated` 提供周期、剩余量和重置时间。前台 ChatGPT 账户按 15 分钟间隔补查，支持手动刷新。离线标过期，无数据标未知。隔离实例未登录，额度接口拒绝读取。真实付费账户额度未验收。

## 实验报告

### 本地原生 App Server

两版 CLI 都只使用临时目录和合成记录。限速代理设置 150 ms 和 256 KiB/s。208 轮，每轮两条各 32 KiB 命令输出。对照旧首屏 20 轮 full 与新首屏 4 轮 summary，计入恢复、通知及 WebSocket 帧，排除握手、SSH/TCP 开销、Android 渲染和随后完整校验。下表为单次观察，不能外推公网性能。

| 版本和场景 | 旧方案字节 | 新方案字节 | 旧耗时 ms | 新耗时 ms |
| --- | ---: | ---: | ---: | ---: |
| 0.180.0-alpha.5.1 首读 | 1,344,653 | 8,070 | 6,815 | 1,296 |
| 同版本复开 | 1,343,996 | 7,413 | 5,483 | 344 |
| 首次读帧中断加重连 | 1,348,254 | 11,670 | 5,852 | 685 |
| 翻页中断、重验及重取 | 2,686,673 | 17,488 | 11,032 | 713 |
| 同版本仅 2 轮大输出 | 137,946 | 5,900 | 1,034 | 534 |
| 0.165.0 首读 | 1,338,322 | 5,989 | 6,071 | 1,268 |
| 同版本复开 | 1,337,876 | 5,332 | 5,451 | 339 |

两种分页方式分别用 11 和 27 页核对全部 208 轮的 ID、顺序、状态和对话。两版 Kotlin 临时直连探针均顺序读回 8 轮，另一进程恢复同一会话返回 `-32600 active writer`，仍可读 4 轮摘要再单轮刷新。0.165 内联输出，0.180 有 2 条延迟输出可取回。Kotlin 探针只用于本机验证。仓库内可复跑以下合成测试。

```sh
python scripts/test_history_benchmark.py
python scripts/history_benchmark.py --codex <native-codex> --temp-root <short-temp-dir> --turns 2 208 --output-kib 32 --latency-ms 150 --kib-per-second 256
python scripts/history_details_probe.py --help
```

### Android 端

隔离 API 35 模拟器的 `HistoryWireDeviceTest` 用合成响应及模拟链路延迟，终点是 Compose 中最后一条回复可见。与上表分开计量。

| 数据 | full | summary |
| --- | ---: | ---: |
| 3 轮小回复 | 396 ms | 383 ms |
| 1000 轮数据的首屏 | 5573 ms | 430 ms |
| 长会话响应字节 | 1,319,740 | 918 |
| 长会话解析与合并 | 74.2 ms | 2.3 ms |
| 长会话 Compose 阶段 | 294 ms | 266 ms |
| 长会话本次分配字节 | 4,338,992 | 2,134,688 |

首屏主要改善来自减少传输。分配量不能代表峰值常驻内存。早一轮离线实验 32 轮初次显示 1847 ms，同一 ViewModel 重进 467 ms，重建后 632 ms，均无 RPC。20 MiB 合成缓存输入未修改时写入 0 字节，变更一项时更新 556 字节的行。重建 ViewModel 不等于整机重启。

## 验证状态与剩余工作

最新 QA 构建和测试 APK 编译通过，Android Lint 0 错误、84 警告。JVM 客户端 176 项通过、10 项跳过，应用 283 项通过。设备阶段前两次定向测试分别通过 24 和 28 项，第二次另有 1 项缺少夹具。未操作真机、用户服务器或真实科研任务，未验证本版签名安装包升级。

API 35 隔离模拟器全套 155 项已结束，历时 692.506 秒。149 项通过，6 项需要 SSH 测试环境而跳过，0 项失败。跳过范围包括命令输出重连、停止编辑重发、远端项目创建、后台会话、连接既有守护进程和远端终端审批。

全套测试中再次测得千轮首屏 5383 ms 与 283 ms，短会话 258 ms 与 264 ms。32 轮离线首次 863 ms，重进 316 ms，重建后 567 ms。这些结果受测试顺序和预热影响，保留上面的独立测量供交叉对照。

### 下一次开发的优先顺序

1. `WorkbenchViewModel.applyPermissions` 收到不相关的完整策略通知会推进 `settingsVersions`，超时仍应视为未确认。通用历史刷新失败会经 `withStaleThread` 清掉正在处理的权限请求。用挂起 RPC、旧策略通知、读取失败再成功的序列回归，核实不能发消息、自动出队或二次保存，直到重新确认。
2. `SavedHistory` 对同一轮增量只取摘要。已展开的 interrupted 轮继续落盘命令时，手刷可能仍保留旧明细。手刷要能重新读取该轮，过期或跨代恢复须禁止单轮 peek。合法空回滚需重新确认，错误和无效数据不能清空历史。
3. `establishAccount` 区分无法识别响应和明确退出。身份不确定时保持只读并保留离线历史。换号时清空旧模型和强度，处理撤销持久化失败。补账号切换、锚点、过期和清理竞态测试。
4. 用 JDK 21、Android SDK 36 和已有隔离 API 35 模拟器重新跑以下命令，复查主机 UI、Python 脚本及 CI。更新用户指南与旧协议说明。准备独立和兼容 APK 时核验 0.2.0 证书与应用 ID，不改包名、不清数据。不得把未验证的检查点作为正式发行版。

```sh
./gradlew -PappVariant=qa :codex-client:test :app:testDebugUnitTest :app:lintDebug :app:assembleDebug :app:assembleDebugAndroidTest
./gradlew -PappVariant=qa :app:connectedDebugAndroidTest
```

再次开发时保持只读观察与写入分离，避免自动重放用户消息。仅使用隔离测试数据，不触及真实私钥、账户、设备或远端实验。不要强推、清理旧分支或覆盖旧交接记录。
