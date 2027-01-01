# CodeTern 弱网会话开发报告与交接

> 继续开发请先看[本地联调报告与最新交接](handoff-local-validation.md)。这里保留合并前的记录和[云端验收清单](#云端续开发)，其中版本号、待办项和测试数仅适用于各自的检查点。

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

### 断网前的待办（后续进展见云端续开发）

1. `WorkbenchViewModel.applyPermissions` 收到不相关的完整策略通知会推进 `settingsVersions`，超时仍应视为未确认。通用历史刷新失败会经 `withStaleThread` 清掉正在处理的权限请求。用挂起 RPC、旧策略通知、读取失败再成功的序列回归，核实不能发消息、自动出队或二次保存，直到重新确认。
2. `SavedHistory` 对同一轮增量只取摘要。已展开的 interrupted 轮继续落盘命令时，手刷可能仍保留旧明细。手刷要能重新读取该轮，过期或跨代恢复须禁止单轮 peek。合法空回滚需重新确认，错误和无效数据不能清空历史。
3. `establishAccount` 区分无法识别响应和明确退出。身份不确定时保持只读并保留离线历史。换号时清空旧模型和强度，处理撤销持久化失败。补账号切换、锚点、过期和清理竞态测试。
4. 用 JDK 21、Android SDK 36 和已有隔离 API 35 模拟器重新跑以下命令，复查主机 UI、Python 脚本及 CI。更新用户指南与旧协议说明。准备独立和兼容 APK 时核验 0.2.0 证书与应用 ID，不改包名、不清数据。不得把未验证的检查点作为正式发行版。

```sh
./gradlew -PappVariant=qa :codex-client:test :app:testDebugUnitTest :app:lintDebug :app:assembleDebug :app:assembleDebugAndroidTest
./gradlew -PappVariant=qa :app:connectedDebugAndroidTest
```

再次开发时保持只读观察与写入分离，避免自动重放用户消息。仅使用隔离测试数据，不触及真实私钥、账户、设备或远端实验。不要强推、清理旧分支或覆盖旧交接记录。

## 云端续开发

2026-12-31 从 `main` 的 `a248978` 继续，开发分支 `codex/recovery-cloud`。仅使用 `dev.codetern.qa` 和合成会话。保持旧 wip 分支原样，未发布 0.3.0，未接入个人设备、账号或科研服务器。

- 权限变更按请求和订阅确认。通知及刷新失败不再解除写入限制。超时、回执异常或断线后暂停发送，保留草稿与本机队列，需手动核对。
- 只读历史恢复时先取一页。手动刷新和后台轮询分别处理，已展开的最新一轮会重新检查工具，空回滚需独立确认。
- 暂时无法核实身份时保留离线关联。明确退出与换号时撤销旧权限及旧模型列表，隔离迟到的列表写入和旧账号的撤销归档操作。
- 云端 JDK 21、Gradle 8.13、Android SDK 36、Build Tools 35.0.0 可用。此环境无 KVM，Unix Socket 创建受限。主机回归使用 API 35 的 Robolectric 环境，服务器协议用本机回环和一次性合成数据。设备全套的旧检查点不能视为通过。

### 代码与回归检查点

- [第一轮 e705e60](https://github.com/csdstar/codeTern/commit/e705e60255d1eac2386eba5850d60d6be3dd9c52) 修复权限请求被旁路解锁、只读刷新遗漏同轮工具、弱网空页误清历史以及账号混淆。保留现有 UI 的「重新检查」入口。
- [第二轮 57fa069](https://github.com/csdstar/codeTern/commit/57fa069e8881150f6e2f295a1647d93b4dc2493a) 补上应用退出和清理中断场景。发出权限写请求前，用 DataStore 按主机记录待核对的会话 ID。只有收到有效确认、明确拒绝，或用户手动读回两项权限后才清除标记。写入存储期间重新校验连接与订阅，核对时若收到更新则保留暂停。不会重放权限请求。身份变动后先完成清理再绑定，新匿名会话不复用已失效绑定的缓存。
- JVM 常规检查首轮通过 476 项，复查后通过 480 项，最终通过 483 项（客户端 182 项，应用 301 项），常规运行各跳过 10 项 SSH 集成测试。各次结果覆盖相同用例，不能累加。
- Robolectric API 35 最终通过 114 项，包含 7 项迁移与存储、8 项加密历史、4 项历史界面和 3 项状态面板测试。主机模式只替换测试密钥来源，设备仍需单独验证 Android Keystore。
- QA Debug 应用与测试包均构建成功，清单、测试目标及 APK v2 签名校验通过。应用包 SHA-256 为 `da8f9345b43455e339cdf1dd57ccc38b8fedc31c9658bc6514aa67923812e3f3`。该值只对应本次临时调试签名的构建。

### 云端集成验证

- Python 脚本 22 项通过。Lint 首次执行的 Gradle 进程退出，改成单个 worker 后完成，0 个错误、90 条警告。按报告第一定位文件与本轮改动比对，无警告指向本轮修改的文件。包括 51 项未使用资源和第三方 `bcpkix-jdk18on:1.80` 的信任管理器警告，未屏蔽规则。
- 从常规运行跳过的 10 项中，单独选取不要求 Codex 守护进程的 5 项进行 SSH 集成测试。两项 SFTP、错误口令和拒绝主机密钥共 4 项通过，项目伪终端用例 1 项失败。直连和经两级跳板运行系统 `ssh -tt` 均可复现。临时 sshd 日志为 `chown(/dev/pts/0, 1000, 5) failed: Invalid argument`。保留原断言，下一台主机须重新测试 PTY。
- [第三轮 5419689](https://github.com/csdstar/codeTern/commit/5419689accbde31b4e2e78bab8b5a80dab735017) 增加显式的 SSH 子集和报告校验。用 `python3 scripts/ssh_fixture.py --jvm --transport-only --no-pty` 复跑 4 项全部通过，测试名与上面通过的 4 项一致。合并常规 JVM 和 SSH 报告去重，共 487 项通过、1 项环境失败、5 项未执行。Robolectric 和 Python 独立计数。
- 其余 5 项需要代理或共享守护进程。云端创建 Unix Socket 返回 `EPERM`，无法启动官方控制套接字。回环 WebSocket 实验仅验证请求、分页、数据一致性和断流恢复。

### 协议复测

基准代码位于 [d4b5513](https://github.com/csdstar/codeTern/commit/d4b551325a219d2acf744ac6550c406c9b7e93e8)，[复现命令与统计口径](verification.md#云端复现历史读取与断流)。Codex CLI 0.180.0，回环 WebSocket，150 ms/RPC，256 KiB/s，每轮两份 32 KiB 输出。下表为一次运行的观测值，不含 SSH 与 Android 渲染。

| 场景 | 全文，每页 20 轮 | 摘要，首屏 4 轮、向上 8 轮 |
|---|---:|---:|
| 2 轮首读 | 137,311 B，1,030 ms | 5,545 B，552 ms |
| 208 轮首读 | 1,341,498 B，6,679 ms | 7,506 B，1,844 ms |
| 208 轮重开 | 5,507 ms | 381 ms |
| 首屏断流后重开 | 1,344,533 B，5,633 ms | 10,749 B，336 ms |
| 回翻断流后重开 | 2,680,509 B，10,917 ms | 17,133 B，538 ms |

断流行的字节包含中断部分，耗时只计重新读取。六次中断均在目标帧读取 1,024 B 后关闭本客户端。长会话全文 11 页与摘要 27 页的 208 轮问答和顺序一致。首读收发量降低约 99.44%，同时改变了首屏轮数和内容粒度。双客户端补测了 8 轮、4 页详情，命令及 MCP 成功输出延后读取，失败输出直接返回，内容一致。旧历史实际返回的 `-32601` 与 `thread/items/list is not supported yet` 已加入精确兼容测试。

临时实例确认 `thread/settings/update` 成功回执是 `{}`。已保存会话可在新连接读回审批与沙箱。尚未生成记录的空会话可能无法返回两项设置，遇到权限请求结果不明时保持暂停，在原客户端核实后再操作。

### 下一步验收

1. 从 `codex/recovery-cloud` 分支继续，先读[复测指南](verification.md)。常规 JVM 与主机界面检查共用 `:app:testDebugUnitTest` 的结果目录，SSH 专项也会重写客户端报告。分次归档 XML，按测试名去重。云端不要同时启动多个独立 Gradle 会话争用缓存。Lint 资源不足时使用 `--no-daemon --no-parallel --max-workers=1`。
2. 在允许创建 Unix Socket 的隔离 Linux 主机执行 `python3 scripts/ssh_fixture.py --jvm` 和 `python3 scripts/ssh_fixture.py`。确认两级跳板、官方代理、共享守护进程和写入冲突路径，重点复查权限请求超时后的重连。不要把回环协议测量当作 SSH 端到端结果。
3. 在空白 API 35 模拟器执行 `./gradlew -PappVariant=qa :app:connectedDebugAndroidTest`。按[测试指南](verification.md)补跑需要临时服务的专项。旧版设备测试后来完成，149 项通过，6 项跳过。本次已增加设备用例，按当前提交重新统计完整报告。
4. 使用隔离测试数据，在权限请求发出、回执到达前强制结束 QA 应用，重启并重连。验证未核对时无法发送，手动确认前后均无自动重发，草稿和队列保留。补测重启后账号变化、只读会话同轮追加工具及断线回翻。
5. 在另一个可丢弃的测试环境用同一签名、同一应用 ID 的新旧版本验证覆盖升级、Keystore 解密、草稿及阅读位置。QA 包不覆盖个人安装。图标选择和正式发布仍由维护者决定。
