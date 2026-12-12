# 飞牛影视空间版

**明玄子**独立开发的飞牛影视第三方 PICO Space Pro 客户端，基于 Kotlin 和 PICO Spatial SDK 构建。本项目与飞牛官方及 PICO 官方均无隶属关系。

**公开版可直接离线播放四部原创样片。** 连接个人 NAS 需要开发者自行配置服务授权，仅输入 FN ID 或账号密码无法启用。

## 在头显中体验

打开应用，选择「浏览原创样片」，再点一张海报。每部短片长 24 秒，配有原创音乐和中英双语字幕，无需登录或联网。

| [![暮色航线](app/src/main/assets/demo/dusk_2D.jpg)](app/src/main/assets/demo/dusk_2D.mp4) | [![星环漫游](app/src/main/assets/demo/orbit_SBS.jpg)](app/src/main/assets/demo/orbit_SBS.mp4) | [![冰蓝星海](app/src/main/assets/demo/azure_VR180_LR.jpg)](app/src/main/assets/demo/azure_VR180_LR.mp4) | [![群星环绕](app/src/main/assets/demo/cosmos_VR360.jpg)](app/src/main/assets/demo/cosmos_VR360.mp4) |
| :---: | :---: | :---: | :---: |
| **暮色航线** | **星环漫游** | **冰蓝星海** | **群星环绕** |
| 2D 平面 | 左右 3D | VR180 立体 | VR360 全景 |

在《暮色航线》中打开「AI 画质」，可以比较原画与实时 2D 转 3D 的效果。《星环漫游》为左右眼分别提供独立画面。两部 VR 样片会进入沉浸影院，可转头环顾场景，从播放控制条返回片单。

## 连接 NAS

源码保留了服务器登录、FN Connect、媒体库、搜索和播放进度同步逻辑。默认的 [ServiceAuthorization.provider](app/src/main/java/com/qiaokes/fntv/spatial/data/remote/ServiceAuthorization.kt) 为空，应用只显示离线入口。

如已取得相应接入授权，请实现 `RequestAuthorization`，将其接入自己的授权服务后重新构建。服务密钥应留在受控服务端。公开仓库和安装包均不提供服务密钥。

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
- 公开版不含飞牛官方图标、DA3 Small 权重及 ArtCNN、FSRCNNX 超分资源，4K 神经网络超分已关闭。发行内容与功能差异见[分发说明](DISTRIBUTION.md)。
- 第三方 SDK、运行库与解码器各有适用条款。分发安装包前，请核对[构建依赖](app/build.gradle.kts)及其许可要求。
