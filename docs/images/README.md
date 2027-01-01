# CodeTern 界面示例

README 使用 CodeTern 0.3.0 的 Compose 组件及离线示例，选区图保留自 0.2.0。图片由 Robolectric 模拟 Android 15、中文、392 × 830 dp、默认字体倍率。使用实色标题栏预览，不含系统状态栏或真实服务器数据。型号、档位和文件名只用于演示。实际选项由服务器返回。

| 文件 | 内容 |
|---|---|
| [codetern-chat.png](codetern-chat.png) | 浅色会话、执行摘要、补丁统计与剩余量 |
| [codetern-status.png](codetern-status.png) | 深色会话状态面板。额度、窗口、套餐和日期均为测试值 |
| [codetern-models.png](codetern-models.png) | 在深色模型面板中将强度调至 `xhigh` |
| [codetern-questions.png](codetern-questions.png) | 选择单题答案后，可继续填写补充说明 |
| [codetern-questions-multi.png](codetern-questions-multi.png) | 第 2 道题，支持返回、跳过与继续 |
| [codetern-selection.png](codetern-selection.png) | 在渲染结果中拖选中文、行内公式和两条独立公式 |

前五张可用[本地界面测试](../verification.md#在电脑上检查界面)生成。选区图在 `RenderedSelectionDeviceTest` 的中文公式用例中，松开手柄后、点击复制前从测试窗口采集。Android 设备上可用该测试的 `captureSelection` 参数生成包含系统栏的截图。请核对复制结果中 LaTeX 定界符和原有换行。

## 上游历史截图

以下文件保留自 GHub v0.1.63 的 Debug 离线预览，采集时使用 Android 15、中文、1080 × 2400、420 dpi、默认字体倍率，按比例缩到 560 px 宽。

| 文件 | 预览参数 |
|---|---|
| `chat.png` | `--es screen chat --es theme light` |
| `code.png` | `--es screen code --es theme light` |
| `terminal.png` | `--es screen terminal --es theme dark` |

预览使用与应用相同的组件，入口见[开发指南](../development.md)。更新截图时保持完整屏幕比例，使用示例数据，并同步检查文档中的图片说明。
