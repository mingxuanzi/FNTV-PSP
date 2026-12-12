# 飞牛影视空间版

飞牛影视空间版是飞牛影视的第三方 PICO Space Pro 客户端，基于 Kotlin 和 PICO Spatial SDK 构建。

本项目基于 [QiaoKes/fntv-electron](https://github.com/QiaoKes/fntv-electron)，由**明玄子借助 AI 移植到 PICO Space Pro**。感谢原项目作者及贡献者。上游版权声明为 **Copyright (c) 2025 Tag mig hånden**。项目沿用 [GNU GPLv3](LICENSE)，免费开源。2026 年 12 月 12 日的移植内容、修改记录与分发要求见[上游项目与移植说明](NOTICE.md)。

**安装后可用 IP 地址和自己的影视账号登录，也可以输入 FN ID 打开飞牛网页版。** 没有 NAS 时可直接浏览四部原创样片。

## 真机界面

[![在 PICO Space Pro 的悬浮银幕上播放《星环漫游》，画面上方是播放控制条，下方是中英双语字幕](docs/screenshots/player.jpg)](docs/screenshots/player.jpg)

画面截自 PICO Space Pro 真机演示，点击图片可放大查看。截图只记录了单眼视角，立体效果需要戴上头显体验。

<table>
  <tr>
    <td width="50%" align="center">
      <a href="docs/screenshots/login.jpg"><img src="docs/screenshots/login.jpg" alt="登录页可输入 IP 地址或 FN ID，也可直接浏览原创样片"></a><br>
      <strong>连接 NAS 或浏览样片</strong>
    </td>
    <td width="50%" align="center">
      <a href="docs/screenshots/home.jpg"><img src="docs/screenshots/home.jpg" alt="推荐页展示《暮色航线》和继续观看列表"></a><br>
      <strong>推荐与继续观看</strong>
    </td>
  </tr>
  <tr>
    <td align="center">
      <a href="docs/screenshots/search.jpg"><img src="docs/screenshots/search.jpg" alt="搜索“星环”，找到《星环漫游》和《群星环绕》"></a><br>
      <strong>片名搜索结果（局部）</strong>
    </td>
    <td align="center">
      <a href="docs/screenshots/details.jpg"><img src="docs/screenshots/details.jpg" alt="《星环漫游》的简介、收藏状态、分辨率和音轨信息"></a><br>
      <strong>影片详情与收藏</strong>
    </td>
  </tr>
  <tr>
    <td align="center">
      <a href="docs/screenshots/stereo.jpg"><img src="docs/screenshots/stereo.jpg" alt="在画面格式与投影菜单中选择左右 3D"></a><br>
      <strong>切换 3D 格式</strong>
    </td>
    <td align="center">
      <a href="docs/screenshots/vr180.jpg"><img src="docs/screenshots/vr180.jpg" alt="《冰蓝星海》的 VR180 立体画面与悬浮控制条"></a><br>
      <strong>VR180 沉浸影院</strong>
    </td>
  </tr>
</table>

## 在头显中体验

从登录页选择「浏览原创样片」，进入「推荐」页。切到「媒体库」可按立体或全景格式浏览。在「搜索」里输入「星环」或「VR」，选中海报即可查看简介、收藏或播放。每部短片长 24 秒，配有原创音乐和中英双语字幕。

| [![暮色航线](app/src/main/assets/demo/dusk_2D.jpg)](app/src/main/assets/demo/dusk_2D.mp4) | [![星环漫游](app/src/main/assets/demo/orbit_SBS.jpg)](app/src/main/assets/demo/orbit_SBS.mp4) | [![冰蓝星海](app/src/main/assets/demo/azure_VR180_LR.jpg)](app/src/main/assets/demo/azure_VR180_LR.mp4) | [![群星环绕](app/src/main/assets/demo/cosmos_VR360.jpg)](app/src/main/assets/demo/cosmos_VR360.mp4) |
| :---: | :---: | :---: | :---: |
| **暮色航线** | **星环漫游** | **冰蓝星海** | **群星环绕** |
| 2D 平面 | 左右 3D | VR180 立体 | VR360 全景 |

在《暮色航线》中打开「AI 画质」，可以比较原画与实时 2D 转 3D 的效果。《星环漫游》为左右眼分别提供独立画面。两部 VR 样片会进入沉浸影院，可转头环顾场景。

样片的收藏、已看标记和播放进度只保存在本机。未看完的短片会出现在「继续观看」中。点右上角「返回登录」即可离开离线片库。

## 连接个人 NAS

1. **同一局域网使用空间播放器**。确认飞牛影视已安装、已建库，账号有权访问媒体库。输入 NAS 的 IP 地址，使用影视账号和密码登录。未指定端口的局域网 IP 默认连接 HTTP 端口 8005。支持指定兼容端口，也支持完整的 HTTPS 服务地址。
2. **通过 FN ID 远程访问**。输入 FN ID 或 FN Connect 链接，打开飞牛网页，在网页中完成登录、浏览和播放。使用常见的 fnOS 网页端口或带有 `/v/` 的网址也会进入网页版。网页会话与原生片库分开，网页播放不能调用空间播放器的立体及全景控制。
3. **不登录体验**。选择「浏览原创样片」即可查看本机片库。

IP 直连使用 Jellyfin 兼容接口。飞牛在[兼容连接说明](https://help.fnnas.com/articles/v1/media/atv_infuse)中介绍了飞牛影视 V0.8.17 及以上版本对 Infuse 的部分兼容性。本项目使用自己的客户端标识，未获得飞牛的兼容性认证。原生播放采用原文件直放，片库、音轨、字幕、收藏和进度同步以服务端支持为准。如服务不可用，可以选择网页版。远程访问请参阅 [FN Connect 说明](https://help.fnnas.com/articles/v1/access/how-access)。

HTTP 仅适用于可信局域网。远程直连请使用证书有效的 HTTPS 地址。应用不会在登录历史中保存密码。原生会话仅在系统密钥存储可用时加密保存。使用共享头显时，请分别在原生客户端和网页中退出账号。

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
