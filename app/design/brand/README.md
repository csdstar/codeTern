# CodeTern 图标

燕鸥掠过海面时展开的长翼与分叉尾羽围出终端提示符的形状。右下方的短横是光标。深海蓝背景配白色鸟身、薄荷绿下翼和浅绿色光标。标记不随界面方向镜像。

| 文件 | 用途 |
| --- | --- |
| [codetern-icon.svg](codetern-icon.svg) | 108 × 108 的可编辑矢量源。背景、鸟身、翅膀与光标由四条路径组成 |
| [codetern-mark.svg](codetern-mark.svg) | 浅色背景使用的透明标志 |
| [codetern-icon-512.png](codetern-icon-512.png) | 文档使用的圆角图标 |
| [preview.html](preview.html) 和 [preview.png](preview.png) | 圆形、方圆形、主题图标、单色与小尺寸示意 |
| [upstream](upstream/README.md) | GHub 原始品牌素材，供历史参考，未打入应用 |

在仓库根目录执行 `python3 scripts/generate_brand.py`，从源 SVG 同步生成 Android XML、透明标志和预览页面内嵌的图标。PNG 为页面的静态导出。前景使用 Android 自适应图标的 108 dp 图层，核心图形位于中心直径 66 dp 的安全区。桌面和圆形图标由启动器裁切，Android 13 起可使用单色图层。通知图标只保留鸟身轮廓和光标。

图形根据使用内置图像生成工具探索的燕鸥概念绘制，矢量资源由 CodeTern 项目维护。应用未使用 OpenAI 或 Codex 标志。
