# CodeTern 图标

保留深海蓝、白色燕鸥和薄荷绿下翼。终端提示符 `>_` 单独成形，桌面、主题色图标和单色通知都能认出它。标记不随界面方向镜像。

![三种终端图标在桌面、圆形、主题色和小尺寸下的对比](candidates.png)

- [A · 上下排列](candidates/A.svg) 沿用居中的燕鸥，在下方增加圆头提示符。
- [B · 终端窗口](candidates/B.svg) 把燕鸥与窗口边框组合，保留窗口按钮和输入提示符。
- [C · 并排提示符](candidates/C.svg) 放大左侧尖括号和光标，在小尺寸下加强辨识度。本版选用 C。

[上一版矢量稿](candidates/original.svg) 保留作参考。若切换方案，请把对应 SVG 复制到 `codetern-icon.svg` 后重新生成 Android 资源，并重新导出静态预览。

| 文件 | 用途 |
| --- | --- |
| [codetern-icon.svg](codetern-icon.svg) | 108 × 108 的可编辑矢量源。背景、鸟身、翅膀、提示符和光标可单独编辑 |
| [codetern-mark.svg](codetern-mark.svg) | 浅色背景使用的透明标志 |
| [codetern-icon-512.png](codetern-icon-512.png) | 文档使用的圆角图标 |
| [preview.html](preview.html) 和 [preview.png](preview.png) | 圆形、方圆形、主题图标、单色与小尺寸示意 |
| [upstream](upstream/README.md) | GHub 原始品牌素材，供历史参考，未打入应用 |

在仓库根目录执行 `python3 scripts/generate_brand.py`，从源 SVG 同步生成 Android XML、透明标志和预览页面内嵌的图标。PNG 为页面的静态导出。前景使用 Android 自适应图标的 108 dp 图层，核心图形位于中心直径 66 dp 的安全区。桌面和圆形图标由启动器裁切，Android 13 起可使用单色图层。通知图标保留鸟身和完整提示符。

图形根据使用内置图像生成工具探索的燕鸥概念绘制，矢量资源由 CodeTern 项目维护。应用未使用 OpenAI 或 Codex 标志。
