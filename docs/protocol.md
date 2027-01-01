# App Server 协议实现

CodeTern 通过 SSH 使用 Codex 的 `app-server proxy` 访问远端 daemon。协议逻辑位于 [`codex-client`](../codex-client/src/main/kotlin/dev/remotegpt/client)，官方接口参考见 [Codex App Server](https://developers.openai.com/codex/app-server/)。

## 版本与传输

客户端接受 Codex CLI / App Server **0.164.0 及更新的 0.x 版本**，包含 `0.180.0` 和 `0.180.0-alpha.5.1`。CodeTern 用 CLI `--version` 校验可执行文件，并从 `initialize` 的 `appServerVersion` 或 `userAgent` 校验实际连接的 App Server。Codex 0.180.0 的 `initialize` 返回 `codexHome`、`platformFamily`、`platformOs` 和 `userAgent`。握手后读取的 `daemon version` 及其 `appServerVersion` 用于诊断默认服务。

默认控制 Socket 通常是 `~/.codex/app-server-control/app-server-control.sock`。在 Codex 0.180.0 的 Linux 实现中，该链接指向 `/tmp/codex-daemon-<uid>/` 下的实际监听地址。ChatGPT 桌面端和 Codex daemon 可以持有默认控制 Socket，并在同一远端用户下共用 `~/.codex`。CodeTern 先通过 SSH 建立代理并初始化，成功后即可使用对应的 App Server。默认 Socket 不可用时，可从 CodeTern 确认 `daemon bootstrap`。在配置成功或遇到 Socket 已占用时，CodeTern 在短时间内探测同一路径，最多三次。Socket 权限不足或代理握手失败时显示错误，等待手动重试。自定义 Socket 通过 `--sock` 传入远端代理。

传输过程如下：

```text
SSH exec: codex app-server proxy [--sock PATH]
  → HTTP WebSocket Upgrade
  → WebSocket text frame 中的 JSON-RPC 消息
  → initialize 响应
  → initialized 通知
```

proxy 通道使用原始字节流，无 PTY；stderr 单独读取。终端功能另行申请 PTY。

在开发机上，`codex --remote unix://` 连接默认共享 Socket，`codex --remote unix:///absolute/path/to/app-server.sock` 连接指定的 Socket。CodeTern 经 SSH 使用相应的 App Server。

请求包含 `id`、`method`、`params`，按 App Server 格式省略 `jsonrpc` 字段。服务端请求具有 `id`，通知没有 `id`；客户端分别处理响应、审批请求和通知。

## 接口映射

| 能力 | 接口 |
|---|---|
| 初始化、账户、额度、模型 | `initialize`、`initialized`、`account/read`、`account/rateLimits/read`、`model/list` |
| 会话列表与元数据 | `thread/list`、`thread/loaded/list`、`thread/read`、`thread/name/set` |
| 新建与订阅 | `thread/start`、`thread/resume` |
| 历史分页 | `thread/turns/list`，首屏优先使用 `itemsView: summary`，向上翻页每次 8 轮 |
| 轮内详情及输出 | `thread/items/list`、`thread/items/read`，成功输出可按需加载 |
| 权限 | `thread/settings/update`、`thread/settings/updated`，结果不确定时手动核对 `thread/resume` 返回的审批和沙箱设置 |
| 状态核对 | `thread/turns/list(limit=1, sortDirection=desc, itemsView=notLoaded)` |
| 归档与恢复 | `thread/archive`、`thread/unarchive` |
| 对话、排队与引导 | `turn/start`、`turn/interrupt`、`turn/steer`、`thread/queue/*` |
| 计划模式 | `collaborationMode/list`、`turn/start.collaborationMode` |
| 会话目标 | `thread/goal/get`、`thread/goal/set`、`thread/goal/clear`、`thread/goal/updated`、`thread/goal/cleared` |
| 流式状态 | `thread/status/changed`、`turn/*`、`item/*` |
| 命令与文件审批 | `item/commandExecution/requestApproval`、`item/fileChange/requestApproval` |
| 用户提问与回答 | `item/tool/requestUserInput`，通过原请求 ID 返回 `answers` |
| 动态工具接续 | `item/tool/call`，显示工具名称和接续提示，由提供工具的客户端处理 |
| 审批与提问同步 | `serverRequest/resolved` |

枚举沿用实际 schema，例如 `approvalPolicy: on-request`、`sandbox: workspace-write`。扩展字段可被忽略，未知时间线类型显示占位内容。除动态工具调用外，暂未接入的服务端交互请求返回协议错误，用户可转到 CLI 处理。握手声明 `experimentalApi: true`，以使用计划模式接口；可选能力按连接探测，不支持时保留普通会话功能。

`turn/steer` 将输入注入当前活动轮次，并使用 `expectedTurnId` 防止把内容发送到已经变化的轮次。原始提问快照会保留，便于中断后编辑。跟随会话的普通消息优先使用 `thread/queue/add`。客户端在重连、恢复或收到 `thread/queue/changed` 时重新读取队列。

[ThreadQueueAddParams](https://github.com/openai/codex/blob/main/codex-rs/app-server-protocol/src/protocol/v2/thread.rs#L984-L1001) 允许提交输入和消息 ID，没有模型、思考强度和协作模式字段。因此，带设置的输入将保存当时选用的模型和强度，留在本机队列，待该会话明确报告 `completed` 后通过 `turn/start` 发送。旧服务器拒绝队列方法时也使用本机队列。同一成功轮次至多认领一条待发消息，已有本机待发项时后续消息按顺序追加。只读、同步未完成、已有正文草稿或发送结果不确定时暂停自动发送。

本地队列按连接、会话和订阅代次隔离。断线或写入冲突后保留原队列供手动处理，恢复读写不会重放队列。只有对应轮次明确完成，输入框空闲且没有其他待确认操作时，才允许自动发送队首消息。发送前保存草稿及请求标识。结果未知时保持锁定，需先核对远端历史。编辑服务端队列中的消息时先确认原记录已删除，避免把已开始执行的内容放回输入框。

### 额度、分支与跨端工具

- 打开已连接服务器的「远端环境」时，按 [App Server 协议](https://developers.openai.com/codex/app-server/) 请求 `account/rateLimits/read`。优先使用 `rateLimitsByLimitId` 的可用周期，缺失时回退 `rateLimits`。在对应服务器的当前连接中保留额度信息。接口失败不影响连接状态。
- 依据 [Thread 元数据](https://github.com/openai/codex/blob/main/codex-rs/app-server-protocol/schema/typescript/v2/Thread.ts) 中的 `forkedFromId` 关联分支。只对 Codex 工作树路径归组。来源不在本页时优先使用已有元数据，一次最多补读 4 个来源，只调用 `thread/read`。拒绝 ID 不一致的响应，找不到可验证的根项目时保留实际目录。列表分组不修改会话的 `cwd`。
- 共享服务可能把同一个 `item/tool/call` 交给多个客户端。手机仅显示经过检查的工具名和处理提示，保留原客户端的响应机会，不泄露参数。

### 会话状态和客户端命令

`/status`、`/model`、`/permissions` 和别名 `/approvals` 在手机端路由到面板。它们不会变成 `turn/start` 的正文。计划、目标沿用原有命令处理。有对应 UI 但未接入命令的项目，以及其他已识别的 CLI 专用命令，保留输入并说明限制。文件路径、代码和普通文字仍可作为提示词。参见 [Codex CLI 命令](https://developers.openai.com/codex/cli/slash-commands/)。

- `thread/tokenUsage/updated` 的 `tokenUsage.last.totalTokens` 为最近一次报告，`modelContextWindow` 为窗口，`total.totalTokens` 单独作为累计量。正常窗口下，原始占用为最近报告除以窗口，CLI 可用比例为 `(窗口 - 最近报告) / (窗口 - 12000)`，限制在 0 至 100%。缺失数据不外推。整理开始和完成分别使旧值进入整理中和等待新报告的状态。
- `account/read` 使用 `refreshToken=false`。前台当前主机的 ChatGPT 登录可按 15 分钟间隔补读额度，`account/rateLimits/updated` 主动更新，不因打开面板或收到正文增量而重复请求。按服务端实际周期显示，经过重置时刻后等待新数据。
- 只读轮询不能建立独立写入进程的用量、问题或审批订阅。切换账号、连接或会话后，旧报告不会作为当前窗口占用展示。

### 用户问答

同一套卡片区分两种来源。`isBlocking` 表示当前任务是否等待，不能据此推断该走哪条提交路径。缺失该字段按阻塞处理。两个入口都不预选或定时提交，审批始终单独处理。

| 来源 | 提交方式 | 跳过 |
| --- | --- | --- |
| [`item/tool/requestUserInput`](https://github.com/openai/codex/blob/main/codex-rs/app-server-protocol/schema/typescript/v2/ToolRequestUserInputParams.ts) | 回应原 JSON-RPC 请求，保留每题的 ID 和字符串数组 | 显式选择后该题的数组为 `[]` |
| `agentMessage.questions` | 只对进行中轮次的有效问题开放，封装为用户输入并用 `turn/steer` 限定目标轮次 | 不发送被跳过的题，全部跳过仅在本机记录 |

**直接请求**使用 [ToolRequestUserInputResponse](https://github.com/openai/codex/blob/main/codex-rs/app-server-protocol/schema/typescript/v2/ToolRequestUserInputResponse.ts)。一个选项只发原标签，选项后的补充采用 [Codex TUI 的 `user_note: ` 约定](https://github.com/openai/codex/blob/main/codex-rs/tui/src/bottom_pane/request_user_input/mod.rs#L807-L841)。无选项或 `isOther` 为真时沿用上游 GHub 的单字符串自定义回答格式。`isSecret` 题目使用遮挡显示并禁用语音，不保存页面答案或选项。提交之后由原请求的连接标识和请求 ID 防止重发，等待 `serverRequest/resolved`。另一端先回答、回合中断和重新连接仍遵循请求生命周期。

**异步问题**使用 [Codex TUI 的题目标识](https://github.com/openai/codex/blob/main/codex-rs/tui/src/bottom_pane/async_questions/state.rs#L17-L57)，保留原始消息 ID 和从零开始的数组下标。已收到的回复、已在本机跳过的题目和对应的直接请求优先于异步卡片。提交前重新核对会话、订阅、轮次及题目列表。只使用带 `expectedTurnId` 的引导，[返回的 `turnId`](https://github.com/openai/codex/blob/main/codex-rs/app-server-protocol/schema/typescript/v2/TurnSteerResponse.ts) 缺失或不匹配时标记为送达不明。服务端不支持时请回原客户端处理。不会静默创建新轮次。另一端回答尚未同步时，没有跨客户端的原子去重保证。

[异步回答包装](https://github.com/openai/codex/blob/main/codex-rs/tui/src/async_question_reply.rs)以 `<send_user_message_question_reply>` 开头，历史记录显示问题、答案与标签后附加的正文。解析同时兼容旧单对象，无法识别时保留原文。异步发送状态与普通草稿分开，仅记录题目标识和投递状态。进程中断后尚未确认的投递需手动核对。若历史中出现这一组全部已答题的 ID，本机继续尊重当时跳过的题目。历史回显不能证明是哪一端发出，因此不会据此认定本机发送成功。已发送的回答作为会话正文保存在历史中。

普通问答表单仅在页面状态中保留，按题恢复，每张卡片最多保存 32,768 个 UTF-16 单元（含题号与所选标签）。保密题和超过剩余容量的整条回答会略过。未确认的异步回答在原卡片失去答题资格时可手动复制，不进入普通消息草稿。

Android 语音入口通过 [RecognizerIntent](https://developer.android.com/reference/android/speech/RecognizerIntent#EXTRA_PREFER_OFFLINE) 调用可用的系统服务。请求优先离线识别，服务可能忽略该选项。应用不申请录音权限，不向识别器传递问题或草稿。

## 会话生命周期

### 已有会话

新连接先核实账户。`account: null` 与布尔值 `requiresOpenaiAuth: true` 同时出现才确认退出。明确的自定义提供方、API key 等缺少稳定账号标识的连接按登录变更轮换本地缓存标识，不读取密钥。仅工作区路由就绪的通知会触发身份细化。

第一次打开已有会话时，客户端调用 `thread/resume(excludeTurns=true)`，接收订阅通知并单独读取摘要。同一连接内复用已建立的订阅。重连先核实账户，再核对正文。若刚才的权限变更结果未知，先由用户手动触发核对。

缓存包含足够多的完整摘要时，可在恢复前后读取 `notLoaded` 轮头。只有轮头和恢复响应的非空 `itemsRevision` 一致、顺序和状态也匹配才复用正文。无版本号、截断或边界不连续时重取最近的完整摘要页。首屏默认 4 轮，阅读位置较近时最多 16 轮。摘要模式向上每页 8 轮。按需调用 `thread/items/list` 每页最多 16 项，可用时延迟获取命令与 MCP 成功输出。用户主动加载完整历史使用更小的全文页，可取消。失败的传输只以完整页为单位恢复，不在半个 JSON 帧中继续。

桌面端或 CLI 与手机连接同一个用户的共享 App Server 时，可订阅同一持久化会话，继续处理原任务和审批。若另一进程持有写入权，沿用 `isThreadWriterConflict()` 识别 `thread/` 或 `turn/` 请求返回的 `already has an active writer`。普通的 `thread-store conflict` 仍按原错误处理。

`ThreadProblem.writerConflict` 标记当前会话只读。打开及手动刷新优先读取最近 4 轮摘要，附近有阅读位置时可扩大到 16 轮。前台通常每 6 秒用 1 轮摘要探测最新状态。过期或更换连接后直接重读一页。服务端返回空页时，仅在没有后续游标、且另一次 `notLoaded` 查询也证实没有轮次后，才清除旧正文。手动刷新会复核最新一轮已展开的详情，先读最多 16 项。

前台选中的只读会话可能继续保存工具调用，而问答摘要完全不变。遇到运行中或状态待确认的最新轮次，客户端会检查一页详情。已有内容超过 16 项、估算载荷超过 12,288 个字符，或正在分段翻页时，后续详情留给用户手动查看。载荷阈值用于判断已读内容的大小，不能限制服务端新增内容的字节数。自动核对使用延迟取回命令和 MCP 输出选项，检查间隔在内容不变时从 12 秒逐步延长至 60 秒。用户主动操作优先，离开当前页面后停止发起详情检查。旧协议明确不支持详情接口时，仅允许用户主动请求回退到单轮完整记录。离开会话后，状态检查仅请求 `itemsView: notLoaded`，沿用既有调度与失败退避。持有者尚未保存的输出、审批及问题可能不可见。其他进程读到的 `interrupted` 可能只表示尚未写完，暂按未知处理。

普通 `codex` 通常从新会话开始。普通 `codex resume <ID>` 在 CLI 使用的后端加载旧会话，是否与 CodeTern 使用同一个 daemon 取决于 CLI 版本、启动选项和环境。使用 `--no-daemon` 会启动独立后端。CodeTern 通过 SSH 运行 `codex app-server proxy`，可选 `--sock` 指定控制套接字。手机没有接管终端或复用 CLI 的 PTY。一个 App Server 可以服务多个客户端，同一个持久化会话的写入则由服务端实例持有。不同后端即使共享同一用户、工作目录和 CODEX_HOME，也可能竞争同一个 writer。

建议在远端开发机上以与 CodeTern 相同的用户、CODEX_HOME 和控制套接字运行以下命令。先用 `codex resume --help` 检查版本，默认套接字写作 `unix://`，自定义套接字写作 `unix:///绝对路径`。这指向运行 CLI 的那台机器。

```sh
codex --remote unix://
codex resume --remote unix:// "$THREAD_ID"
```

同一服务上的客户端可一起订阅。由一个客户端发送或审批后，另一端可能已收到状态变化，请先核对再操作。共享服务不保证同一轮允许并发启动两次。普通 CLI 已在执行实验时，让它继续运行即可，不需要停进程、删锁或编辑 rollout。等正常释放后在手机点「重试读写」。其他客户端结束一轮不一定会释放 writer。

在两个独立 0.165.0 App Server、一个隔离的 CODEX_HOME 和本地模拟模型上，第二个服务的 `thread/resume` 返回 -32600 和 `already has an active writer`，`thread/read` 与 `thread/turns/list` 仍可以读到落盘内容。运行中的轮次在所有者上为 inProgress，在另一服务上可能是 interrupted，完成落盘后两端均读到 completed 和回复。所有者退出后重试恢复成功。同一服务上的两个 WebSocket 客户端恢复成功，能共同收到完成推送。其他版本的锁、历史可见性与状态字段可能变化。

CodeTern 仅在明确的写入冲突下降级。只读会话不订阅、不提交审批、不启动或停止任务。前台轮询选中会话最近一轮的正文，轮次变化时补读最新一页。切走后使用状态核对接口，保留待确认状态的调度，确认完成后更新未读标记，不启动队列。显示的内容可能落后于实时流，跨进程的 interrupted 按进度待确认处理。网络故障时保留已有缓存。返回会话、刷新与轮询不反复请求 writer。点击「重试读写」才在该模式下再次恢复，成功后重新同步历史、队列和目标。重启应用会重新判断权限。

参考 [App Server 协议](https://developers.openai.com/codex/app-server)、[CLI 参数](https://developers.openai.com/codex/cli/reference/) 和 [Codex 服务端恢复测试](https://github.com/openai/codex/blob/rust-v0.165.0/codex-rs/app-server/tests/suite/v2/thread_resume.rs#L361-L397)及 [CLI 启动策略](https://github.com/openai/codex/blob/rust-v0.165.0/codex-rs/tui/src/daemon_startup.rs#L61-L88)。

只读会话保留草稿，暂停发送、队列、停止、审批和修改操作。同一应用进程内，切换会话、重连和刷新都不会为它请求写入权限。「重试读写」会发起 `thread/resume`，成功订阅后重新核对历史，旧连接或旧订阅的响应不能覆盖当前会话。重启应用后首次打开会话会按正常流程重新判断写入权限。

### 会话原用的模型提供方不可用

[App Server 协议](https://learn.chatgpt.com/docs/app-server)描述了 `modelProviderMismatch` 拒绝恢复或继续输入时仍可分页查看已保存的会话。另一种情形是上次使用的提供方在远端配置中被移除。在两个独立的本机测试进程中，先用临时提供方完成一轮并正常退出，再用缺少该提供方的服务打开同一会话。0.165.0 的 `thread/resume` 返回 -32600 和提供方未找到的配置错误，0.180.0-alpha.5.1 则返回 -32600 与 `data.type=modelProviderNotConfigured`。两者都允许通过 `thread/turns/list` 读回这一轮问答。

客户端只保留已知错误类型，旧版文本兼容仅用于对应的恢复错误。提供方冲突和写入锁复用相同的只读检查和历史刷新机制，界面分别说明原因。不会修改远端配置、切换提供方、复制会话或自动重发。恢复原提供方后可点「重试读写」。若连历史也无法读取，保留本机已有内容并标记刷新失败。

### 首条消息之前

新会话可能尚未生成 rollout。此时 `thread/read` 能返回元数据，`thread/resume` 或 `thread/turns/list` 可能返回 `no rollout found`、`not materialized yet`。

客户端保存 `awaitingFirstMessage` 标记，直接呈现空会话，并在列表刷新时保留该记录。首条消息确认后清除标记，建立所需订阅并补齐历史。

旧记录缺少本地标记时，`CodexApi.resumeOrReadEmpty` 依次核对元数据和历史错误来识别空会话。若另一客户端已发送消息，则重新订阅原 ID。尚未持久化的空会话可能随 daemon 重启消失。

### 失效记录

当恢复和元数据查询都确认会话不可用时，返回 `ThreadUnavailable`。界面保留草稿与缓存，显示重新检查和返回项目入口。会话错误只影响对应会话；传输故障交由连接恢复流程处理。

## 消息与审批一致性

- 每次连接建立独立 epoch，审批响应同时核对请求 ID 和 epoch。
- `serverRequest/resolved` 关闭其他客户端上的同一审批；已提交审批保持提交状态，等待服务端结果。
- 历史、最终条目与流式增量按 thread / turn / item ID 合并，最终条目替换对应增量。
- 完成事件触发历史校验；历史请求与事件处理通过本地屏障协调。
- `turn/start` 发出后若响应丢失，草稿标记为「发送状态待确认」，待用户核对历史。`clientUserMessageId` 用于关联消息，重试决策仍由发送状态决定。

连接调度、缓存与后台资源管理见[连接与同步](connection-recovery.md)。

## 模型与思考强度

`model/list` 按 `nextCursor` 分页。客户端使用 [Model 定义](https://github.com/openai/codex/blob/main/codex-rs/app-server-protocol/schema/typescript/v2/Model.ts) 中的 `model`、`displayName`、`isDefault`、`hidden`、`supportedReasoningEfforts` 和 `defaultReasoningEffort`。强度兼容字符串和含 `reasoningEffort` 的对象，按原顺序去重，显示和发送均保留原值。默认强度必须属于当前模型声明的档位。

`thread/start` 和 `thread/resume` 返回的 `model` 与 `reasoningEffort` 映射到会话配置。列表刷新缺少相应字段时保留已确认的设置。模型已变化时丢弃旧强度。普通 [turn/start](https://github.com/openai/codex/blob/main/codex-rs/app-server-protocol/schema/typescript/v2/TurnStartParams.ts) 在跟随会话时省略覆盖参数，切换模型时只使用新模型支持的强度。协作模式将解析后的设置填入 `collaborationMode.settings`。

## 状态观察

未打开会话的状态通过 `thread/loaded/list`、`thread/read` 和不含条目正文的 `thread/turns/list` 查询。列表发现负责标题、目录等元数据，打开会话时再加载正文。各主机的观察循环独立于当前页面和归档筛选。

## 协议变更的验证

调整兼容范围或接入新接口时，先核对目标 CLI 导出的 schema，再运行协议单元测试、独立 daemon / SSH 集成测试和相关 Android 流程。测试命令见[测试指南](verification.md)。

[protocol-samples.json](protocol-samples.json) 保存了使用示例 ID 和路径的模拟消息，可与 `ProtocolTest` 和 `scripts/probe.py` 对照阅读。`initialize` 中的 `clientInfo.name` 沿用协议标识 `remote_gpt_android`，`title` 为 `CodeTern`，`version` 取客户端版本。该标识与 Android 应用 ID 相互独立。

### 动态工具调用记录

Codex App Server 可将 `item/tool/call` 发给会话的多个订阅者，并用一个响应完成这次调用。CodeTern 显示命名空间、工具名和接续提示，将响应留给提供该工具的客户端。提示不显示工具参数。若暂时没有可处理的客户端，可在 CodeTern 选择「停止任务」结束当前轮次。

`dynamicToolCall` 通过 `item/started`、`item/completed` 与历史轮次中的条目统一解析。界面显示工具命名空间和名称、JSON 参数、执行状态、耗时和返回内容；`success: false` 即使伴随 `status: completed` 也标记为失败。文本结果可查看和复制，图片、音频结果显示可复制的地址，未知内容类型保留为 JSON。结构化详情参与缓存和内存预算；旧版缓存中只有占位提示的记录需要联网刷新会话后恢复详情。

字段依据本机 Codex 0.166.0 导出的 `ThreadItem.dynamicToolCall` 与 `DynamicToolCallOutputContentItem`。这里支持执行记录展示；服务端要求客户端执行工具的请求仍按现有支持范围处理。

`contextCompaction` 是仅含 ID 和类型的上下文整理标记，按开始/完成事件显示「正在整理上下文」或「上下文已整理」，在执行记录中按已支持类型展示。旧缓存中的占位文本也按类型替换，离线可显示正确状态；活动轮次的历史快照不会使已确认完成的整理记录回退为进行中。

## 停止后修改输入

只有最新且已确认 `interrupted` 的轮次提供编辑入口。点击用户消息下方的铅笔后，原文与附件载入底部现有输入框，顶部显示编辑提示与取消入口；模型和附件沿用普通输入模式。发送按钮沿用原来的圆形箭头，位置和尺寸保持一致；编辑状态下其无障碍名称为「修改后重发」（English: “Edit and resend”）。顶部提示允许随语言和字号换行。原消息始终保留，取消编辑或重发成功后恢复普通草稿，重发会创建新轮次。原始消息和执行记录保留，停止前产生的文件改动不会回滚。

本机发送的输入保存原始文本、附件、模型和思考级别快照；编辑草稿与普通输入框草稿分别持久化，取消或发送编辑稿不会覆盖普通草稿。旧消息或其他客户端发送的消息缺少快照时，保留历史文本和明确记录的图片路径，不从正文猜测附件元数据。

发送前校验远程附件可读性和最新轮次状态；会话已被其他客户端推进时，保留编辑稿并阻止重发。发送中锁定输入，交付不确定或应用在发送中退出后，需刷新历史并确认后才能解锁。服务端核对和 `turn/start` 是两次请求，不能保证跨客户端的原子比较与发送；服务端的活动轮次约束仍是最后一道检查。

会话页的渲染条目按用户消息、助手 Markdown 块、执行摘要、图片、文件摘要和回复操作拆分，外层列表直接测量这些条目。流式回复新增助手消息时，已有助手消息保持原顺序和可见性；命令、推理和工具事件继续集中在可展开的执行摘要中。Markdown 块的边界在后台解析，未变化的块保留稳定 key，自动跟随以最后一个真实条目为目标，不再依赖末尾占位条目。

### 计划模式与目标

依据本机 Codex 0.170.0 `generate-ts --experimental` 导出的协议接入。连接后通过 `collaborationMode/list` 获取支持的模式；单独输入 `/plan` 打开「执行 / 计划」选择面板，与输入选项和计划标识共用入口，不发送消息、不自动切换模式，保留附件。`/plan 内容` 则切换到计划模式并发送该内容。切回执行通过模式面板或「开始执行」完成，不提供 `/default` 命令；`default` 仅为内部协议值。模式随每个会话的草稿和提交快照持久化，编辑中断消息保留原模式。发送使用 `collaborationMode: {mode, settings: {model, reasoning_effort, developer_instructions: null}}`，不使用提示词模拟。未主动选择模式时省略该字段，保持原有继承行为。

计划条目与助手正文一样按 Markdown 块显示，不再折入工具摘要。计划模式下，已有完成计划且输入框为空时显示「开始执行」，点击后切换执行模式并发送明确的执行请求。

`/goal [目标内容]` 打开目标面板，带参数时预填内容，由用户保存。目标读写使用独立接口，不自动发送聊天消息；显式操作携带 `origin: user`。支持目标内容、可选正整数 token 预算、暂停、启用和清除。预算留空不修改已有预算；暂停目标不等于中断当前轮次。目标正文和状态以远端为准，不从本地缓存推断运行状态。

打开目标面板、恢复会话及周期性发现时读取目标，实时消费更新和清除通知；连接实例与版本检查防止旧读取覆盖新通知。旧服务器不支持接口时提示不可用，普通对话继续工作。未知斜杠文字与文件路径仍按普通文本处理，只有完整匹配的 `/plan`、`/goal` 被解释为客户端命令。

### 思考等级与权限

思考等级使用模型返回的 `supportedReasoningEfforts` 生成离散滑块，滑块只包含服务器实际支持的档位。未选择覆盖时保留“跟随会话/模型默认”，不会把默认值伪装成一个等级。权限面板通过 `thread/settings/update` 更新后续回合的 `approvalPolicy` 和 `sandboxPolicy`，提供只读、工作区可写、完全访问，以及需要询问、自动允许和仅不受信任命令询问。旧服务器不支持该接口时由 RPC 错误处理，不改变现有单次审批卡片。
