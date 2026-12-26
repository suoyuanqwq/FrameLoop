# FrameLoop 屏幕录制

[![License: MPL-2.0](https://img.shields.io/badge/License-MPL--2.0-blue)](LICENSE)

开源、免费的 Android 录屏工具，支持 Android 10+，使用 GPT 辅助开发。

## 为什么用 FrameLoop？

- **打游戏听歌，素材只留游戏声**：录屏时可指定声音来源应用，其他音乐 App 的声音不混入 MP4；前提是游戏允许系统捕获声音。
- **原生硬件编码链路**：画面通过 Surface 送入设备编码器，避免应用逐帧读回，不依赖第三方录屏 SDK。
- **暂停不重录**：暂停、继续沿用同一次共享授权，成片跳过暂停时间。
- **参数可控**：分辨率、帧率、码率、H.264/H.265、VBR/CBR；开录前预检设备能力，也可一键匹配。

## 主要功能

两页式「录制 / 参数」界面 · 可搜索应用列表 · 常驻悬浮球与贴边收起 · 麦克风与应用声音混录  · 自定义保存目录 · 简体中文 / English。

## 悬浮菜单

悬浮球采用摄像机图形，大小为 42dp；支持贴边收起、开始、暂停/继续及停止保存。菜单主要操作按钮稍微缩小，关闭悬浮球保留在底部小入口，不与停止录制混在一起。

截图在「参数 → 实验性功能」中，默认关闭。开启前明确提示风险：单应用与整屏授权逻辑尚未完善，可能失败或影响录制，作者不受理实验截图相关反馈。稳定录制请关闭。独立录音入口已从首页移除；游戏画面加指定应用声音、双音源混录不受影响。

## 使用说明

在「参数」中设置画质与声音，再回「录制」页开始。若要游戏画面和游戏声，在「声音」中选「仅指定应用」，并在 Android 共享弹窗里选择同一个游戏。

- 单应用画面共享需要 Android 14+；授权弹窗由系统控制。
- 录整屏时悬浮球可能入镜；单应用画面共享可排除它。
- 系统游戏助手的自动高光可能抢占录制，请先关闭冲突功能。
- 实际清晰度、帧率和长录表现取决于设备；不保证所有参数组合都能运行。

## 源码与构建

原生 Java / Android Views，最低 API 29，编译 SDK 34。Android Studio 构建使用 JDK 17–21、Gradle 8.9；先执行 `sh tools/build-apk.sh --init-signing` 初始化自己的测试签名。无 Gradle 的构建方式见 `sh tools/build-apk.sh --help`。

```sh
sh tools/test-logic.sh
sh tools/test-mix.sh
sh tools/test-playback.sh
sh tools/test-lifecycle.sh
sh tools/test-output.sh
sh tools/test-picker.sh
sh tools/test-screenshot.sh
sh tools/test-encoder.sh
python3 tools/test-locales.py
sh tools/build-apk.sh
```

主机测试不等于真机验证。[架构说明](docs/ARCHITECTURE.md) · [发布检查](docs/PUBLISHING.md)。

## 致谢与许可

感谢 **北川丨徐凤凉** 的问题反馈，以及所有帮助测试和提出建议的朋友。界面参考 [COUI](https://github.com/suqi8/coui) 文档，用原生 Views 实现，并非集成其 Compose 库。

采用 [Mozilla Public License 2.0](LICENSE)。发布源码及 APK 时请遵循许可证要求；不要上传签名私钥或设备录制素材。

## 1.10.1 打磨

- 停止显示截图入口，并在入口及执行层关闭该实验功能。
- PCM 拼接使用预分配 ByteBuffer 的批量拷贝，补静音采用长字写入，避免逐字节处理。
- 悬浮计时每秒只更新文字，不再每秒重新测量菜单布局。
- 能力预检只在编辑参数时运行，录制期间或页面退出时不再安排新预检任务。

这些改动减少可确认的重复工作，不代表已测得固定比例的 CPU、功耗或 FPS 改善。UID 校验、温度和剩余空间保护保持不变。

## 1.10.2

移除应用内的整屏/单应用选择，由每次 Android 共享授权弹窗决定。公开接口不会可靠回传该选择，程序不猜测，不读取私有 token 字段，内容方向根据实际尺寸回调适配。指定应用音源仍须独立选择；系统授权画面目标不会自动公开给录音 UID 筛选。

保留原有画质、码率及帧率设置，不以暗中降画质换性能。已优化的批量音频复制、绝对时间静音补齐和编辑期能力预检保持不变；兼容模式主动选择更低可用规格的既有行为仍会在界面说明。
