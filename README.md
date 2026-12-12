# 飞牛影视空间版

飞牛影视空间版是飞牛影视的第三方 PICO Space Pro 客户端，基于 Kotlin 和 PICO Spatial SDK 构建。项目与飞牛官方及 PICO 官方均无隶属关系。

本项目基于 [QiaoKes/fntv-electron](https://github.com/QiaoKes/fntv-electron)，由**明玄子借助 AI 移植到 PICO Space Pro**。感谢原项目作者及贡献者。上游版权声明为 **Copyright (c) 2025 Tag mig hånden**。项目沿用 [GNU GPLv3](LICENSE)，免费开源。2026 年 12 月 12 日的移植内容、修改记录与分发要求见[上游项目与移植说明](NOTICE.md)。

**无需登录即可体验完整的样片浏览和播放流程。** 要连接个人 NAS，需先配置获授权的服务接口。应用会在登录页显示接入状态。

## 在头显中体验

从登录页选择「浏览原创样片」，进入「推荐」页。切到「媒体库」可按立体或全景格式浏览。在「搜索」里输入「星环」或「VR」，选中海报即可查看简介、收藏或播放。每部短片长 24 秒，配有原创音乐和中英双语字幕。

| [![暮色航线](app/src/main/assets/demo/dusk_2D.jpg)](app/src/main/assets/demo/dusk_2D.mp4) | [![星环漫游](app/src/main/assets/demo/orbit_SBS.jpg)](app/src/main/assets/demo/orbit_SBS.mp4) | [![冰蓝星海](app/src/main/assets/demo/azure_VR180_LR.jpg)](app/src/main/assets/demo/azure_VR180_LR.mp4) | [![群星环绕](app/src/main/assets/demo/cosmos_VR360.jpg)](app/src/main/assets/demo/cosmos_VR360.mp4) |
| :---: | :---: | :---: | :---: |
| **暮色航线** | **星环漫游** | **冰蓝星海** | **群星环绕** |
| 2D 平面 | 左右 3D | VR180 立体 | VR360 全景 |

在《暮色航线》中打开「AI 画质」，可以比较原画与实时 2D 转 3D 的效果。《星环漫游》为左右眼分别提供独立画面。两部 VR 样片会进入沉浸影院，可转头环顾场景。

样片的收藏、已看标记和播放进度只保存在本机。未看完的短片会出现在「继续观看」中。点右上角「返回登录」即可离开离线片库。

## 连接 NAS

服务器直连和 FN Connect 需要服务授权。项目默认的 [ServiceAuthorization.provider](app/src/main/java/com/qiaokes/fntv/spatial/data/remote/ServiceAuthorization.kt) 为空，登录表单会提示配置要求，禁用账号输入和提交，也不会读取登录历史。仅填写 FN ID 或账号密码无法启用服务。

如已取得接入授权，请实现 `RequestAuthorization`，将 `ServiceAuthorization.provider` 接入自己的授权服务后重新构建。服务密钥应留在受控服务端。仓库和安装包均不提供服务密钥。

配置完成后，在登录页填入服务器地址或 FN ID，按提示完成登录。应用将显示该账号可访问的 NAS 媒体库，支持海报浏览、搜索、详情和进度同步。

## 构建与测试

使用 JDK 21 和 Android SDK Platform 35，设置 `JAVA_HOME` 与 `ANDROID_HOME`。项目使用 Gradle Wrapper 8.13、PICO Spatial SDK 6.3.4，目标架构为 `arm64-v8a`。首次构建需要联网下载依赖。

在项目根目录打开 PowerShell，运行以下命令。

```powershell
.\gradlew.bat testDebugUnitTest
.\gradlew.bat assembleDebug
.\gradlew.bat assembleRelease
```

调试包位于 `app/build/outputs/apk/debug/app-debug.apk`。默认发布包位于 `app/build/outputs/apk/release/app-release-unsigned.apk`，安装前需自行签名。立体画面和全景投影需在兼容的 PICO 真机上验证。

## 许可与分发范围

- 项目源码采用 [GPL-3.0](LICENSE)。[原创样片、海报和字幕](app/src/main/assets/demo/) 随项目提供。
- 深度模型 [EdgePad](app/src/main/assets/models/edgepad/LICENSE) 和 [ZipDepth](app/src/main/assets/models/zipdepth/LICENSE) 各自保留 MIT 许可。模型来源与校验值见[模型说明](tools/depth-models.md)。
- 项目使用原创图标。仓库不含 DA3 Small 权重及 ArtCNN、FSRCNNX 超分资源，4K 神经网络超分已关闭。详见[分发说明](DISTRIBUTION.md)。
- 第三方 SDK、运行库与解码器各有适用条款。分发安装包前，请核对[构建依赖](app/build.gradle.kts)及其许可要求。
