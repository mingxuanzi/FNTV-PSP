# 上游项目与移植说明

飞牛影视空间版基于 [QiaoKes/fntv-electron](https://github.com/QiaoKes/fntv-electron) 移植。感谢原项目作者及贡献者。以下保留[上游 README](https://github.com/QiaoKes/fntv-electron/tree/release#readme) 的版权声明。

> Copyright (c) 2025 Tag mig hånden

本地参考版本为 [`release` 分支的 `d7f246f`](https://github.com/QiaoKes/fntv-electron/commit/d7f246f122946c16084d1cdf5c97f444a60129d9)，提交日期为 2026 年 11 月 27 日。此处的提交号标识核对时的本地参考版本。

## 移植和修改

明玄子于 2026 年 12 月 12 日整理本次移植并发布源码。移植过程使用了 AI 辅助。项目将 Electron 桌面端的账号、片库浏览与播放流程适配到 Android 和 Kotlin，使用 PICO Spatial SDK 实现空间窗口、立体播放、VR180 和 VR360 观影，增加适配头显的播放器和字幕控制、离线样片及原创图标。与飞牛、PICO 和上游项目均无官方隶属关系。

## 许可和源码

本项目的程序代码沿用上游的 [GNU 通用公共许可证第 3 版](LICENSE)。在该许可证的条件下可以使用、修改和再分发程序。本程序不提供任何担保，详情请阅读许可证第 15、16 条。上游许可证可在 [fntv-electron/LICENSE](https://github.com/QiaoKes/fntv-electron/blob/release/LICENSE) 查阅。

[项目源码与构建文件](https://github.com/mingxuanzi/FNTV-PSP) 随各次提交保留。若分发 APK，请同时向接收者提供与该 APK **确切对应**的完整源码、构建脚本和适用的许可文本，或采用 GPLv3 第 6 条允许的其他方式。请保留版权和许可声明，标注自己的修改与日期。仅给出会持续变化的默认分支地址无法标识某个安装包所对应的源码。

## 独立组件

- 离线样片、美术和字幕为本项目制作。第三方商标仍归其权利人所有。
- EdgePad 与 ZipDepth 随附各自的 MIT 许可和版权声明，详见 `app/src/main/assets/models/` 下的 LICENSE。
- [NextLib Media3 Extensions](https://github.com/anilbeesetti/nextlib) 提供音频和兼容视频解码，版本为 `1.8.0-0.9.0`，采用 GPLv3。
- 高分辨率 VP9 解码库 `libfntv_vp9.so` 使用 [FFmpeg 8.1.4 原始源码](https://ffmpeg.org/releases/ffmpeg-8.1.4.tar.xz) 的 libavcodec 和 libavutil，保留 [LGPL 2.1 许可文本](app/src/main/assets/credits/FFmpeg-LGPL-2.1.txt)。本项目的 JNI 接口与重建脚本见 [tools/vp9](tools/vp9)。分发安装包时请一并提供对应版本的依赖源码和构建资料。
- PICO Spatial SDK、Qualcomm QNN、ONNX Runtime 及其他构建依赖受其各自条款约束。请核实适用的 SDK 协议、第三方通知义务和与 GPLv3 的兼容性。此处的项目许可不授予 SDK、服务签名凭据或品牌标识的额外使用权。
