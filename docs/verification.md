# CodeTern 测试指南

CodeTern 使用 JVM 单元测试、Android 设备测试和隔离 SSH / Codex 集成测试。开发验证只使用 `-PappVariant=qa`，目标包为 `dev.codetern.qa`，测试包为 `dev.codetern.qa.test`。Activity 与测试类仍使用 `dev.remotegpt.app` 命名空间。常规检查与发布前验证共用[检查工作流](../.github/workflows/check.yml)。

## 在电脑上检查界面

不连接手机时，可先在电脑上运行交互回归。使用 JDK 21 和 Android SDK，在项目根目录执行。

```sh
./gradlew -I scripts/host-ui.gradle -PappVariant=qa :app:testDebugUnitTest
```

Windows 下将 `./gradlew` 换成 `.\gradlew.bat`。首次运行需要联网获取 Robolectric 4.18.1、Android 15 测试运行时和字体。Android SDK 及开发依赖准备好后即可重复运行，无需 ADB、模拟器、SSH 连接或模型账户。

- [独立测试脚本](../scripts/host-ui.gradle)只影响指定的 Gradle 调用。它把选中的离线 Android 测试原样复制到构建目录，使用 AndroidJUnit4 在 Robolectric 上运行。测试覆盖模型和强度、问答、公式和跨块选择、归档手势、补丁、搜索和执行状态等。脚本不执行真实服务器或设备集成用例。
- 通过 `--tests '*UserQuestionsDeviceTest'` 或 `--tests '*ConversationLayoutDeviceTest'` 限定某个测试类。在不加过滤的情况下，测试报告生成在 `app/build/reports/tests/testDebugUnitTest/index.html`，五张界面示例生成在 `app/build/reports/host-ui/`。
- `CodexStatusDeviceTest` 和 `HistoryControlsDeviceTest` 检查权限显示、离线提示、分页与延迟输出。`CodeTernMigrationDeviceTest` 和 `HistoryStoreDeviceTest` 复用固定的 v3 数据库结构、Room 迁移与实际正文加密代码。主机专用的 `HistoryTestPlatform` 只在 JVM 内生成临时测试密钥。设备测试始终调用 QA 包的 Android Keystore。主机通过不能证明原签名覆盖安装或硬件密钥访问正常。
- 电脑上的预览使用实色标题栏。系统放大镜、GPU 模糊以及 Windows 上的 Android 文件分享路径交给设备测试覆盖。实际输入法、系统授权、锁屏通知、语音服务和升级后的本机密钥访问也需要设备验证。
- 已缓存依赖时，可以用 `--offline -PhostAndroidJars=/path/to/android-jars` 指定预先准备的 Robolectric Android 运行时 JAR 目录。此目录需要匹配当前 Robolectric 版本及测试和编译所用的 Android API。

## 本地常规检查

先按[开发指南](development.md)配置 JDK 与 Android SDK。核对安装包还需要 Python 3 和 Android SDK Command-line Tools 提供的 `apkanalyzer`。

```sh
./gradlew -PappVariant=qa :codex-client:test :app:testDebugUnitTest :app:lintDebug \
  :app:assembleDebug :app:assembleDebugAndroidTest
python3 -m unittest discover -s scripts -p "test_*.py"
python3 scripts/qa_apks.py debug
```

[安装包检查](../scripts/qa_apks.py)会核对当前构建的元数据、应用与测试 APK 清单、测试运行器和目标应用 ID。切换变体后必须重新构建并检查，避免误用相同路径下的其他 APK。

仅检查会话界面时，可在空白测试模拟器上运行以下使用本地示例数据的用例。它们无需连接 SSH 或配置真实账户。

```sh
./gradlew -PappVariant=qa \
  -Pandroid.testInstrumentationRunnerArguments.class=dev.remotegpt.app.UserQuestionsDeviceTest,dev.remotegpt.app.ConversationLayoutDeviceTest,dev.remotegpt.app.WorkbenchInteractionDeviceTest,dev.remotegpt.app.ConversationSearchDeviceTest,dev.remotegpt.app.RenderedSelectionDeviceTest \
  :app:connectedDebugAndroidTest
```

如需完整的常规设备回归，请只连接可丢弃的测试模拟器。部分测试会写入应用存储、剪贴板或通知。

```sh
./gradlew -PappVariant=qa :app:connectedDebugAndroidTest
```

需要 SSH fixture 参数的用例在常规测试中跳过，按下文运行对应集成流程。报告位于各模块的 `build/reports/`，设备结果位于 `app/build/outputs/androidTest-results/`。

## 进程中断与升级验证

以下流程只使用空白的测试模拟器。先核对 `ANDROID_SERIAL` 和 `adb -s "$ANDROID_SERIAL" shell getprop ro.kernel.qemu`，后者必须返回 `1`。不要在个人设备上执行。两个流程写入不同的离线示例，建议先做 0.2.0 升级测试。主机只负责调用已安装的测试包，不会清空应用数据。

### 升级旧版数据库

从项目根目录执行。历史分支仅加载当前版本提供的测试源码，旧版应用源码和数据库初始化逻辑保持原样。两次构建必须使用相同的既有开发签名。以下示例使用 Bash，`OLD` 需要指向一个尚不存在的临时工作树。

```sh
set -eu
: "${ANDROID_SERIAL:?Choose a disposable emulator}"
: "${OLD:?Choose a new worktree path}"
case "$ANDROID_SERIAL" in emulator-[0-9]*) ;; *) exit 1 ;; esac
test "$(adb -s "$ANDROID_SERIAL" shell getprop ro.kernel.qemu | tr -d '\r')" = 1
git worktree add --detach "$OLD" 3b553de
fixture=$(python3 -c 'import uuid;print(uuid.uuid4())')
gradle_script="$PWD/scripts/upgrade-v020.gradle"
runner=dev.codetern.qa.test/androidx.test.runner.AndroidJUnitRunner
(
  cd "$OLD"
  ./gradlew -I "$gradle_script" -PappVariant=qa :app:assembleDebug :app:assembleDebugAndroidTest
  python3 scripts/qa_apks.py debug
  adb -s "$ANDROID_SERIAL" install -t -r app/build/outputs/apk/debug/app-debug.apk
  adb -s "$ANDROID_SERIAL" install -t -r app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
)
adb -s "$ANDROID_SERIAL" shell am instrument -w -r -e fixtureId "$fixture" \
  -e class dev.remotegpt.app.SeedUpgradeDeviceTest "$runner"
```

确认旧版报告 `OK (1 test)` 后再继续。测试使用不可连接的示例地址，一段与连接无关的随机测试标记用于检查原 Android Keystore 能否解密。

```sh
./gradlew -PappVariant=qa :app:assembleDebug :app:assembleDebugAndroidTest
python3 scripts/qa_apks.py debug
adb -s "$ANDROID_SERIAL" install -t -r app/build/outputs/apk/debug/app-debug.apk
adb -s "$ANDROID_SERIAL" install -t -r app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
python3 scripts/restart_qa.py --verify-upgrade "$fixture"
```

检查旧主机、跳板、Codex 路径、Socket、主题、会话、正文、草稿、队列、回执和密钥标记。旧版没有新阅读锚点，旧游标不应继续使用。

### 权限回执到达前结束进程

已安装最新的两个 QA Debug APK 后执行 `python3 scripts/restart_qa.py --serial "$ANDROID_SERIAL"`。脚本会核对模拟器标识、测试包和目标包。仅在观察到本次运行的特定信号后，才结束 `dev.codetern.qa` 进程。测试使用实际的 DataStore、Room、Android Keystore、权限控制和 JSON-RPC 客户端。内存传输故意不回复设置写入。第二个进程检查离线状态、草稿、队列、阅读位置和另一个处于清理中的账号，模拟一次手动恢复。第三个进程检查已核对状态能否持久保留。不会连接 SSH 或真实账户。这项检查与下文的端到端测试分别计数。

## 会话交互回归

- `ModelSettingsTest`、`ProtocolTest` 分别检查界面设置解析与模拟请求。覆盖跟随会话、模型默认值缺失、自定义强度、失效档位和协作模式。
- `ConversationLayoutDeviceTest`、`WorkbenchInteractionDeviceTest` 验证单一入口、模型切换后面板保持打开、拖动及无障碍调节。设备复核时还可用 `picker-model-long` 和 `picker-model-running` 检查横屏、大字体、列表定位与运行提示。
- `MessageQueueTest`、`InterruptedInputTest` 检查跨会话队列、重复通知、发送结果不确定、引导后修改原始提问、新草稿设置保留和无法读取的旧草稿保护。手工验证时在 A 会话排队，切到 B 输入文字，确认 A 完成后 B 的草稿和模型设置没有变化。
- `UserQuestionsTest`、`QuestionFormTest`、`AsyncQuestionsTest` 和 `ProtocolTest` 检查逐题回答、显式跳过、普通与保密状态恢复、异步题号、部分跳过、回执轮次错误、草稿恢复竞态、旧历史和重复发送。用 `UserQuestionsDeviceTest` 检查选择、折叠、重建、多题导航、单行与换行布局，以及任务提前结束后未确认文字能否复制。设备复核时还需检查键盘弹出、窄屏和语音入口的可用性。
- `ConversationSearchTest`、`RenderedSelectionTest` 覆盖查找定位和部分渲染内容的复制。设备复核时搜索折叠命令内的关键词，再跨段选择公式、普通文字和代码，核对复制结果不含隐藏行。

## 云端复现历史读取与断流

在没有 Unix Socket 的环境中，可以用 Codex 0.180.0 原生可执行文件启动临时本机服务。以下示例只监听 `127.0.0.1` 上由系统分配的端口，为每个服务生成一次性令牌，使用临时目录和本机模拟回复。不要传入已有会话或用户数据目录。

```sh
python3 -B -m unittest discover -s scripts -p 'test_*.py'
python3 -B scripts/history_benchmark.py --loopback --codex /path/to/native/codex \
  --turns 2 208 --output-kib 32 --latency-ms 150 --kib-per-second 256
```

去掉 `--loopback` 时仍通过隔离 Unix Socket 和官方代理测试。每轮生成两条命令输出，默认各 32 KiB。首屏比较全文 20 轮与摘要 4 轮两种请求，不能单独归因于摘要压缩。脚本在目标响应帧中途断开本次客户端，重连时重新读取轮头，随后逐页比对轮次顺序、问答、工具输出与游标。最后一条长会话摘要结果应有 `matches_full=true`、`verified_turns=208`。任何校验失败都会以非零状态退出。

`ms` 从单次恢复请求开始计时，`rx + tx` 是该次统计的 WebSocket 收发字节。`including_disconnect_bytes` 加上前次断开的部分传输。握手、初始化、额外的全页校验、SSH、手机渲染和系统缓冲不在统计范围内。

### 检查 Android 端的性能日志

在已经安装调试 QA 包和配套测试包的隔离模拟器上，把 `QA_SERIAL` 设为该测试机序列号。先确认设备身份，再运行下面的命令。每次将三个类放在同一个测试进程中执行。

```sh
adb -s "$QA_SERIAL" shell am instrument -w -r \
  -e class dev.remotegpt.app.HistoryCacheBenchmarkDeviceTest,dev.remotegpt.app.HistoryWireDeviceTest,dev.remotegpt.app.OfflineHistoryDeviceTest \
  dev.codetern.qa.test/androidx.test.runner.AndroidJUnitRunner
adb -s "$QA_SERIAL" logcat -d -v threadtime -s TestRunner:I
```

确认三项测试通过，并从本次 `compareFirstPageOnSimulatedMobileLink` 启动行取得进程号 `RUN_PID`。只保存该进程的测量行，每次用不同文件。示例按 API 35、三次运行统计。换设备或更换测试包后分开统计。

```sh
adb -s "$QA_SERIAL" logcat -d --pid="$RUN_PID" -s System.out:I | grep 'RESULT ' > run1.log
# 对应的第二次、第三次运行分别保存为 run2.log 和 run3.log
python3 -B scripts/history_device_metrics.py run1.log run2.log run3.log
python3 -B scripts/history_device_metrics.py --api 35 --csv wire run1.log run2.log run3.log > wire.csv
```

建议在这三个类结束后立即保存日志。若等待整套仪器测试结束，日志缓冲区可能已覆盖最早的记录。缺行时将三类作为一批重新测量，不能从其他进程拼接。

每份日志应有 4 条首屏、4 条离线和 15 条缓存测量。脚本检查缺行、重复行、超出格式的字段和离线 RPC 次数。`--csv` 可取 `wire`、`offline` 或 `cache`。只导出限定的测量字段。不要提交原始设备日志。

压测开始时会记录进程实际堆上限。用下面的命令单独核对，单位为字节。它不会改变测量文件的格式。

```sh
adb -s "$QA_SERIAL" logcat -d --pid="$RUN_PID" -s System.out:I | grep -E 'BENCHMARK (cache|wire) max_heap_bytes='
```

堆上限取自 `Runtime.maxMemory()`。模拟器开机完成后再查 `getprop dalvik.vm.heapsize` 可能与当前进程的上限不符。缓存压测会先在进程内构造 1、10、20 MiB 三档完整对话，再验证缓存裁剪与持久化。若发生内存不足，单独保留该批次的失败阶段、堆上限、镜像和屏幕规格。不要把部分成功的读数并入完整样本，也不要据此推断典型增量请求的内存占用。

[`Debug.getRuntimeStat("art.gc.bytes-allocated")`](https://developer.android.com/reference/android/os/Debug#getRuntimeStat(java.lang.String)) 提供应用分配量计数。如果任一差值为负或读不到计数，整次运行的 `allocated_bytes` 标为 `null`，原值保留在 `allocated_raw_delta`。耗时、请求字节和堆前后读数仍独立有效。计数包含应用进程内的测试开销，不能直接用于估算单个会话的常驻内存。

## SSH 与 App Server 集成

Linux 测试主机需要 Python 3、OpenSSH 客户端和服务端，以及兼容版本的 Codex CLI。处理压缩模型请求时需要 Python `zstandard` 包。

```sh
python3 scripts/probe.py                  # 检查当前 daemon 的握手
python3 scripts/probe.py --exercise       # 独立 daemon：审批、接续和断线恢复
python3 scripts/question_probe.py         # 独立 daemon：提问、回答、重连和多端同步
python3 -B scripts/saved_turn_probe.py --codex /path/to/native/codex  # 两个独立 App Server 的只读冲突
python3 -B scripts/saved_turn_probe.py --codex /path/to/native/codex --early-stop  # 停止时原文是否已保存
python3 scripts/ssh_fixture.py            # 经两级 SSH 跳板运行协议流程
python3 scripts/ssh_fixture.py --jvm      # Kotlin SSH、SFTP、PTY 集成测试
python3 scripts/ssh_fixture.py --jvm --transport-only  # 无 Codex daemon 时的 SSH 子集
python3 scripts/test_fixture_safety.py    # 测试环境与清理选择器检查
```

快速停止实验只启动一个隔离的 stdio 服务端，模拟模型不会执行任何任务。每次新建会话，收到 `turn/started` 后分别等 0、5、50、150 毫秒，再调用一次 `turn/interrupt`。每种时间间隔测三次。脚本核对完成事件和历史轮次的 ID 与 `interrupted` 状态，报告摘要、全文及随后 250 毫秒重读摘要时缺少 `userMessage` 的次数。缺行与调度有关，不能固定断言出现比例，也不能把本机保留的输入算作服务端历史。

`saved_turn_probe.py` 创建两个独立的 stdio App Server。它们共用新建的临时目录，使用本机合成模型响应和固定的动态工具结果，不启动真实命令。观察端只尝试一次 `thread/resume`，确认写入冲突后仅翻页读取。脚本检查第 8 轮的工具数量从 1 增至 2、最终回复、回翻顺序和唯一性。0.165.0 与 0.180.0-alpha.5.1 实测均在写入端仍运行时返回过 `interrupted`。此时只读端将最新一轮显示为待确认，手动刷新可核对该轮已保存的工具。请使用原生可执行文件，不要用 npm 启动脚本。此实验不衡量 SSH 性能。

若运行环境无法创建 Unix Socket，可单独使用 `--jvm --transport-only`。该模式在回环地址上启动三个临时 OpenSSH 服务，无需 Codex CLI。仅选择两个 SFTP 用例、项目目录 PTY 用例、错误口令和拒绝主机密钥用例。如果系统 OpenSSH 本身也无法分配伪终端，可显式运行 `python3 scripts/ssh_fixture.py --jvm --transport-only --no-pty` 单独检查剩下的 4 项。两个子集都会检查 XML 报告，缺项、失败或跳过均会报错。子集不会自动降级。完整的 `--jvm` 还检查其余 6 项，所有 11 条用例均须在同一份 XML 中各通过一次。

权限专项在临时服务上建立一条已落盘的记录。冷恢复后先设置并读回测试基线，然后只丢弃与下一次设置请求 ID 匹配的成功响应。测试确认客户端超时后把投递标为未确认，且没有重发这次请求。随后新建双跳 SSH 连接，从同一守护进程读回审批与沙箱设置。临时模型提供方的 ID 须与守护进程可见的配置一致，否则新版 Codex 会拒绝冷恢复。

完整集成脚本创建临时 SSH 密钥、高端口服务和独立 Codex 数据目录，并用本地 Responses fixture 提供确定性模型响应。测试结束后清理临时服务和目录。只读的 `probe.py` 使用当前 daemon，其余流程由脚本创建测试环境。

`ssh_fixture.py` 同时运行审批与问答探针；问答探针仅在私有 fixture 中启用 `default_mode_request_user_input`，不改动用户配置。`UserQuestionsDeviceTest` 验证明确选择后提交、自由输入、页面恢复、秘密答案不保存和历史问答展示。

### 共享控制 Socket 手动验收

使用独立 Linux 测试用户或可丢弃的主机，以及独立 Android 预览包。准备 Codex 0.180.0，在桌面端和 CodeTern 使用同一个测试 SSH 用户。第一至第三项将 CodeTern 的服务 Socket 路径留空。

| 场景 | 操作与预期 |
|---|---|
| 仅 ChatGPT 桌面端 | 通过桌面端 SSH 连接测试主机，创建一条测试会话。确认测试用户仅有桌面端持有默认 Socket。CodeTern 连接后应看到并能打开同一条会话。 |
| 仅 Codex daemon | 退出测试桌面连接并用 `codex app-server daemon bootstrap` 启动常驻服务。在主机用 `codex --remote unix://` 创建测试会话。CodeTern 应能连接并打开该会话。 |
| 默认 Socket 空闲 | 关闭测试桌面连接与测试 daemon。CodeTern 首次连接时应提供配置入口。确认一次后应执行 bootstrap 并自动重连。 |
| 自定义 Socket | 在可丢弃主机上用 `codex app-server --listen unix:///absolute/path/to/app-server.sock` 启动独立监听，在 CodeTern 填入同一个绝对路径。核对 CodeTern 接入指定服务，并确认把路径改成不存在的地址时会提示检查该路径。 |
| 会话写入冲突 | 在测试用户的两个 App Server 进程间共用会话库，使用不同的 Socket。让其中一个持有测试会话的写入权，再让 CodeTern 连另一个 Socket 并打开同一会话。确认 CodeTern 保持在线并显示「只读浏览」。让持有者继续保存消息，检查前台刷新及加载更早记录。切换会话、重连、点刷新图标都应保持只读，不发送草稿或队列，不停止任务、不处理审批。点「重试读写」应仍提示占用。由持有者正常释放写入权后再次点「重试读写」，确认恢复输入框、原草稿及最新消息。 |

如需检查启动竞争，在 CodeTern 显示配置入口后先让另一个 App Server 建立默认监听，再确认配置。预期 CodeTern 在有限次数的探测内复用现在的服务，或给出 Socket 已占用的提示。若设置完成后始终无法探测到监听，应显示服务仍不可达，保留手动重试。记录测试版本、实际 Socket、`daemon version` 结果和 CodeTern 的最终状态。真实 ChatGPT 桌面端场景需要单独完成并记录。

## Android 完整工作流

使用可丢弃的 API 35 模拟器。下列脚本会安装 QA 包并清空 `dev.codetern.qa` 的数据。测试主机还需要 `vim` 和 `tmux`。将示例中的 `ANDROID_SERIAL` 替换为目标测试模拟器的序列号。

```sh
export ADB="$ANDROID_HOME/platform-tools/adb"
export ANDROID_SERIAL=emulator-5556
./gradlew -PappVariant=qa \
  :app:assembleDebug :app:assembleDebugAndroidTest
python3 scripts/device_check.py
```

此流程覆盖 SSH 认证、审批恢复、SFTP 编辑、图片上传、终端输入、Vim / tmux、Activity 重建和后台连接释放。

可通过 `DEVICE_TEST_CLASS` 运行专项：

```sh
DEVICE_TEST_CLASS='dev.remotegpt.app.WorkbenchDeviceTest#workbenchResumesPendingApprovalAndRunsRemoteTerminal' \
  python3 scripts/device_check.py

COMMAND_OUTPUT_FIXTURE=1 \
DEVICE_TEST_CLASS=dev.remotegpt.app.CommandHistoryDeviceTest \
  python3 scripts/device_check.py
```

第二项生成 180 行中文输出，以退出码 7 结束，用于检查失败输出、流式追加和重连历史。

`DEVICE_TEST_CLASS=dev.remotegpt.app.ProjectCreationDeviceTest python3 scripts/device_check.py` 验证添加项目会在服务器创建真实目录、失败时保留表单且不保存虚假入口、重复添加保留已有文件，以及离线重命名。SSH JVM 测试另外覆盖父目录创建、中文/空格/引号路径、文件占用和目录写权限不足。

未打开会话的状态同步另有专项脚本，使用上面构建的 `dev.codetern.qa`。

```sh
python3 scripts/status_device_check.py
```

该专项还验证：会话正文淘汰后先从 Room 恢复再接收下一轮；连续约 16 秒、每 25 毫秒一个增量（共 640 个）的输出在手动刷新和后台恢复时不丢失前缀；流式输出尚未完成时已有周期性磁盘快照；完成后缓存保留旧轮次和完整新回答；清空缓存后重连能恢复全部消息。还会检查隐藏会话的界面发布量、可见流式事件与发布次数，以及空闲 20 秒内的状态/发现请求量和 RPC 字节数。

独立写入进程与 Android 只读客户端的联调也使用隔离模拟器和本机模拟模型。

```sh
DEVICE_TEST_CLASS=dev.remotegpt.app.WriterSyncDeviceTest \
  python3 scripts/status_device_check.py
```

脚本在同一个私有测试目录中启动两个 App Server。独立进程生成 8 轮历史，在最后一轮每次工具结果落盘后等待模拟器确认。Android 通过 SSH 接入另一个进程。检查只读期间没有提交输入、停止任务或变更权限，前台轮询能在轮次不变时发现第二个工具。

测试中继只监听回环地址。看到第二个工具后，脚本切断阅读端的 SSH 连接，保留独立的测试控制连接。模拟器确认已离线、同一会话和草稿仍在后，写入端完成回复，脚本放行重连。检查自动重连后最终消息与断线前已读的两个工具均已恢复，顺序和 ID 完整，没有多请求一次写入权限，向上翻页后问答完整有序。写入进程正常退出后，再从手机端手动恢复读写并核对草稿。

`Reader SSH bytes` 是中继转发的双向 SSH 流字节，含握手、状态核对和读历史，不含 IP/TCP 头及测试控制连接。首次统计到断线，重连统计到回翻校验结束。设备日志的 `Reader recovery` 以发出断流信号为起点，包含测试端同步和等待时间。它们不能直接与协议基准相减。

另用仅在创建时存在的临时提供方生成一轮问答，在缺少该提供方的服务上恢复。检查仍可读取历史、识别为提供方问题、保留未发草稿，且没有发送新的消息。

同步单元测试覆盖活动历史省略未完成条目、请求期间完成事件的合并、缓存截断后的连续分页、v2 游标迁移、正文恢复失败和旧连接事件丢弃，以及持续输出、慢写入和清理缓存时的保存调度。

`ConversationStorageDeviceTest` 在独立数据库中验证 Room v2→v3 升级、旧正文迁移、长文本分块缩短后的清理，以及中途写入失败时整笔事务回滚。`StatePublicationTest` 验证界面节流不阻塞关键状态、多会话增量不使可见输出饿死；`SessionPollScheduleTest` 验证退避、请求合并、优先级、并发预算与模拟一分钟的查询数量。

### Android 10 托管测试机启动检查

部分 Android 10 x86_64 模拟器可能在 `init.ranchu.rc` 设置堆容量前启动主运行时，导致应用只能使用 16 MiB。参阅[运行器问题 #264](https://github.com/ReactiveCircus/android-emulator-runner/issues/264)及[启动竞态分析](https://www.rainforestqa.com/blog/hunting-race-condition-in-android-10-emulator)。

[启动检查](../scripts/ci_android29.py)仅在 GitHub 托管的 API 29 调试包任务中自动执行。入口使用本次运行编号和尝试次数组成的专用 AVD 名称，限定模拟器序列号，并核对控制台名称、虚拟机属性、系统版本、架构和调试能力。先从进程表找出由 init 启动且派生 `system_server` 的主运行时，再按进程号查看启动日志。日志后段的编译器参数不算应用堆上限。

只有主运行时明确收到 `-Xmx16m`、模拟器完成启动且两处启动配置均指向相同的正常容量时，才会在测试安装前请求一次 `ctl.restart zygote`。这是[发送给 Android init 的控制命令](https://android.googlesource.com/platform/system/core/+/refs/heads/main/init/README.md)，不持久化新堆设置。检查会等待新进程、正确的运行时堆容量、包管理器和前台窗口。设备身份不符、恢复超时或恢复结果不符都会使任务失败。没有明确异常证据时保持原状，完整运行原测试。不要在个人设备或有其他工作负载的模拟器上重启运行时。

用 `python3 scripts/test_ci_android29.py` 可在本地测试分支条件。该单元测试使用模拟响应，不连接 ADB。

### 复查小屏上的跨代码块选择

在专用测试模拟器中分别使用 320 × 640 像素、160 dpi 的紧凑屏幕和常规手机尺寸。使用已安装且核对过包名的 QA 调试包与配套测试包，复测时可只运行这个类。

```sh
"$ADB" -s "$ANDROID_SERIAL" shell am instrument -w -r \
  -e class dev.remotegpt.app.RenderedSelectionDeviceTest \
  dev.codetern.qa.test/androidx.test.runner.AndroidJUnitRunner
```

聊天页打开时位于底部，窄屏上代码块前的段落可能已被列表回收。用例从末尾可见的公式长按，沿屏幕上缘自动滚动到首段，再核对复制出的段落、代码预览和原始公式。预览中被省略的代码不能进入这次选择。单独点代码复制按钮仍应得到完整源文。定位失败时区分找不到手势起点、找不到选区工具栏和剪贴板文本不一致三种结果。

同一尺寸还应运行 `OfflineHistoryDeviceTest`。它根据真实布局与输入栏上边缘选取靠近可读区中央的一整行。列表回收后，无障碍节点仍可能暂时存在，不能用节点的枚举顺序代替行的屏幕坐标。重新进入和重建视图模型都要恢复同一条回答，校验保存的轮次与锚点、位置误差和零 RPC。

## Release 运行测试

```sh
ANDROID_SERIAL=emulator-5556 ORG_GRADLE_PROJECT_appVariant=qa \
  python3 scripts/release_device_check.py
```

该脚本使用 `-PappVariant=qa` 构建 Release，先检查目标包和测试包，再安装到测试模拟器。此构建使用调试签名，启用 R8、资源裁剪并设置 `debuggable=false`。脚本通过临时 SSH 服务验证加密密钥、SFTP、PTY 和界面操作。

## CI 覆盖

| 任务 | 环境与内容 |
|---|---|
| `build` | JVM 单元测试、隔离的 SSH/SFTP/PTY 集成测试、Lint、QA 调试包与测试包的构建和清单检查 |
| `device` | API 29、35 模拟器上的 QA 常规设备回归 |
| `release-device` | API 35 上的 QA Release、临时 SSH 与界面检查 |
| `release` | [发布工作流](../.github/workflows/release.yml)由版本标签触发，复用检查流程并准备正式包及发布草稿 |

请在当前 CodeTern 仓库的 Actions 页面查看对应提交的任务状态与测试报告。发布工作流要求模拟器任务通过，发布前仍需检查设备报告。[上游 GHub v0.1.40 的历史运行记录](https://github.com/iawnix/GHub/actions/runs/41294841435)仅供回顾当时的检查流程。

真机体验检查主要关注厂商输入法、TalkBack、相机、Wi-Fi / 蜂窝切换、长时间后台和内存表现。提交这类结果时，请记录设备、系统版本、操作步骤与观察时长，便于复现和比较。

`TaskNotificationTrackerTest` 覆盖重连已在线但请求尚未重放、多个会话独立同步、离线处理请求的撤回，以及新轮次清理旧结果通知。`TaskNotificationDeviceTest` 检查审批动作的解锁要求或打开应用确认、设置页跳转及同一会话重复通知跳转。API 36 可作为 CI 矩阵以外的补充验证。

`DynamicToolTimelineTest` 与缓存测试覆盖动态工具的实时/历史一致性、结构化返回内容、失败结果和旧缓存兼容。`DynamicToolCallDeviceTest` 验证展开查看、参数与结果复制、媒体地址及旧缓存刷新提示。

`ContextCompactionTimelineTest` 和 `ContextCompactionDeviceTest` 覆盖上下文整理的开始/完成状态、实时与历史一致性、旧缓存显示，以及活动历史刷新时保留已完成状态。

`InterruptedInputTest` 覆盖可编辑范围、输入快照、普通草稿保留和缓存恢复；`InterruptedInputDeviceTest` 检查铅笔入口、复用底部输入框、原消息保留、普通草稿恢复、重新发送和交付不确定时的锁定。

`ConversationRowsTest` 验证一轮中的多个助手消息按顺序分别进入列表，后续消息出现时前文不会被重新归入执行摘要，并且回复操作只绑定到最后一条完整助手消息。Markdown 流式界面测试同时覆盖块解析和稳定复用；会话列表直接按助手块测量，长回复不会再作为一个轮次条目整体组合。

停止后修改的真实 SSH 专项使用独立 daemon、本地模型和临时附件：

```sh
ANDROID_SERIAL=emulator-5556 \
DEVICE_TEST_CLASS=dev.remotegpt.app.InterruptedInputSyncDeviceTest \
  python3 scripts/status_device_check.py
```

该专项检查重复停止/发送只执行一次、编辑草稿落盘、附件失效时不发送、原始与修改后的历史均保留，以及其他客户端推进会话后阻止旧编辑稿重发。先按前文构建 QA 包。脚本会清空 `dev.codetern.qa` 的数据，并通过临时 `adb reverse` 端口连接隔离 SSH 服务。fixture 默认模型提供方与测试会话保持一致，兼容要求两者一致的新版 Codex CLI。

`ChatMathParserTest` 覆盖四种公式分隔符、代码/价格排除、列表/表格混排、流式前缀及块复用。`MathRenderingDeviceTest` 验证分数、积分、矩阵的实际像素输出、深浅主题、字号、宽公式与源码复制；Release 设备回归也检查经过 R8 优化后的原生公式画布。

`ConversationActionsDeviceTest` 验证会话复制入口的原文、点击尺寸、勾选反馈、连续点击重新计时、流式内容更新清除反馈、长按提示，以及超长回复的分享引导。公式复制与内容同行，表格全屏入口与原始 Markdown 复制一并覆盖；代码阅读回归检查图标化后的全屏入口。

`StatusIndicatorDeviceTest` 覆盖服务器状态图标的读屏标签、长按说明和行选择，正常连接转失败时的文字提示，以及断网/同步过程中任务完成状态不被覆盖。配合 `HostDetailsDeviceTest`、`OutputVisualizationDeviceTest` 和终端交互测试检查连接操作及状态展示。

核对启动图标时，在测试模拟器桌面和系统应用详情中检查 QA 包的名称为 **CodeTern**，图标与 [codetern-icon.svg](../app/design/brand/codetern-icon.svg) 一致，圆形及圆角方形裁切均保留主体。

核对应用内图标时，按[离线界面预览](development.md#离线界面预览)启动 `DesignPreviewActivity`，使用 `--es screen icons --es theme dark`（以及 `light`）查看完整 Phosphor Bold 图集，在 16dp / 20dp 实际尺寸下核对形状和填充；预览会实例化所有图标，包括不常见页面使用的图标。运行 `python3 scripts/generate_icons.py` 后生成文件应保持一致，常规构建不需要下载图标。

`HostEditorDeviceTest` 覆盖分组编辑共用草稿、缺失私钥跳转认证、无效跳板机定位与删除、未保存凭据的取消/丢弃，保存期间禁用修改和返回、直接打开配置分组时就地保存及返回详情、系统返回与跳板机多层返回路径。`LifecycleDeviceTest` 检查元数据、编辑分组与返回路径恢复及凭据不进入 SavedState；`WorkbenchDeviceTest` 检查编辑/删除另一服务器不影响当前工作区。

服务器布局离线预览使用 `DesignPreviewActivity --es screen host`、`host-editor`、`host-editor-auth`、`host-editor-jumps`、`host-editor-remote`。此前的服务器布局专项在 API 35 模拟器上核对了中英文、深浅主题、320dp 宽度和 200% 字号，未执行真实远端 SSH 用例或真机 TalkBack 检查。

`HostDetailsDeviceTest` 同时验证标题栏单个连接图标按钮的 48dp 点击区域、状态读屏信息、连接/取消/断开/停止重连/初始化操作，以及远端环境详情的展开与关闭。

主题统一的专项回归：`LifecycleDeviceTest` 验证应用深浅／跟随系统模式、系统明暗变化、手动选择优先、系统栏与原生强调色一致，切换时 Activity、编辑分组与未保存凭据保持不变。`TerminalPresentationDeviceTest` 验证弹窗打开时切换主题，终端视图、模拟器、历史输出、滚动位置与锁定修饰键保持不变；还覆盖初始化前 OSC 颜色、自定义颜色跨主题保留、OSC 重置恢复最新主题，以及会话之间颜色隔离。

## 此前的主题统一验证记录

以下结果记录当时的构建，CodeTern 0.2.0 的验证结果以对应提交的报告为准。

当时 API 35 上上述 13 项测试通过，服务器编辑专项 7 项通过；预览构建与 lint 通过（0 错误，31 条既有警告）。实机渲染路径的离线预览核对服务器详情、设置、服务器切换面板和终端的深浅主题，截图在 `dist/theme-unification/`。按实际使用角色计算的 114 组前景／背景配对均达到相应阈值：正文／次要文字与代码 4.5:1，功能／状态图标 3:1；次要文字最低 4.554:1、功能图标最低 4.313:1、终端彩色 ANSI 文字在默认背景上最低 4.526:1。结果在 `dist/theme-unification/contrast.json`，不包含远端程序自行指定的颜色组合。该次验证未连接真实 SSH 或执行真机 TalkBack 检查。
