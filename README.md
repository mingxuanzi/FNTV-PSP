# 飞牛影视空间版

本项目基于 [QiaoKes/fntv-electron](https://github.com/QiaoKes/fntv-electron)，由**明玄子借助 AI 移植到 PICO Space Pro**。感谢原项目作者及贡献者。上游版权声明为 **Copyright (c) 2025 Tag mig hånden**。项目沿用 [GNU GPLv3](LICENSE)，免费开源。2026 年 12 月 12 日的移植内容、修改记录与分发要求见[上游项目与移植说明](NOTICE.md)。

这是飞牛影视的第三方 PICO Space Pro 客户端。项目使用
PICO Spatial SDK（Android + Kotlin + SpatialUI + Spatial ECS）重写，保留飞牛影视的
账号体系、媒体库浏览、播放进度、片头片尾与 3D / VR 观影能力。

> 本项目为第三方客户端，与飞牛影视官方无关。使用前请遵守飞牛影视服务条款。
> 原项目 `fntv-electron` 为 GPL-3.0，本项目沿用同一许可证。

## 沉浸式影院与真机演示

[![点击观看 PICO Space Pro 真机实拍的三大沉浸式影院无缝切换演示视频](docs/screenshots/cinema_imax.jpg)](docs/media/immersive_cinema_demo.mp4)

> 以上与下方截图均实拍自 **PICO Space Pro** 真机（使用仓库内置公开演示片《暮色航线》，不含私人媒体信息）。完整 1080p 演示视频：[docs/media/immersive_cinema_demo.mp4](docs/media/immersive_cinema_demo.mp4)（同步附于 [v1.2.0 Release](https://github.com/mingxuanzi/FNTV-PSP/releases/tag/v1.2.0)）。

<table>
  <tr>
    <td width="50%" align="center">
      <a href="docs/screenshots/cinema_imax.jpg"><img src="docs/screenshots/cinema_imax.jpg" alt="IMAX 巨幕影院：15.6 米弧形巨幕、红绒帷幕与 130 席阶梯座椅"></a><br>
      <strong>IMAX 巨幕影院（15.6m 弧形巨幕）</strong>
    </td>
    <td width="50%" align="center">
      <a href="docs/screenshots/cinema_penthouse.jpg"><img src="docs/screenshots/cinema_penthouse.jpg" alt="高空私人影院：12K 维港夜景、胡桃木格栅、208 英寸银幕与皮质沙发"></a><br>
      <strong>高空私人影院（12K 维港夜景）</strong>
    </td>
  </tr>
  <tr>
    <td width="50%" align="center">
      <a href="docs/screenshots/cinema_void.jpg"><img src="docs/screenshots/cinema_void.jpg" alt="纯黑影院：12.8 米悬浮巨幕与黑曜石地面实时倒影"></a><br>
      <strong>纯黑影院（黑曜石实时倒影）</strong>
    </td>
    <td width="50%" align="center">
      <a href="docs/screenshots/cinema_selector.jpg"><img src="docs/screenshots/cinema_selector.jpg" alt="沉浸式环境选择面板：三厅预览卡片、四档观影位、环境亮度与银幕光影调节"></a><br>
      <strong>沉浸式环境与选座调节面板</strong>
    </td>
  </tr>
</table>

<details>
<summary>更多真机界面截图（登录 / 推荐 / 搜索 / 详情 / 平面 / 3D / VR180）</summary>

<table>
  <tr>
    <td width="33%" align="center"><a href="docs/screenshots/login.jpg"><img src="docs/screenshots/login.jpg" alt="登录页"></a><br><strong>登录页</strong></td>
    <td width="33%" align="center"><a href="docs/screenshots/home.jpg"><img src="docs/screenshots/home.jpg" alt="推荐与继续观看"></a><br><strong>推荐与继续观看</strong></td>
    <td width="33%" align="center"><a href="docs/screenshots/details.jpg"><img src="docs/screenshots/details.jpg" alt="影片详情"></a><br><strong>影片详情</strong></td>
  </tr>
  <tr>
    <td align="center"><a href="docs/screenshots/player.jpg"><img src="docs/screenshots/player.jpg" alt="平面播放"></a><br><strong>平面播放</strong></td>
    <td align="center"><a href="docs/screenshots/stereo.jpg"><img src="docs/screenshots/stereo.jpg" alt="3D 播放"></a><br><strong>3D 播放</strong></td>
    <td align="center"><a href="docs/screenshots/vr180.jpg"><img src="docs/screenshots/vr180.jpg" alt="VR180 播放"></a><br><strong>VR180 播放</strong></td>
  </tr>
</table>

</details>

## 已实现

### 账号与服务器
- 服务器域名、局域网 IP、端口、HTTP / HTTPS
- 账号密码登录，兼容 `/v/api/v1/login` 与较新服务器的
  `/v/api/v2/user/loginByPassword`
- 访问码网关（`/access_code_verify`）与访问码 Cookie 透传
- 自签名证书信任开关
- FN Connect / FN ID 登录：支持直接通过 FN Connect 路由解析（优先局域网直连，远程自动回落中继）原生登录，同时保留 WebView 网页授权兜底
- 多账号 / 服务器历史记录，凭据使用 Android Keystore 加密保存
- 登录态恢复、退出登录

### 媒体库
- 继续观看
- 媒体库分类与海报墙
- 电影 / 剧集 / 季 / 单集 / 文件夹
- 搜索（`/v/api/v1/search/list`）
- 收藏、标记已看 / 未看
- 首页先显示已返回的继续观看和媒体库内容，刷新时保留已有海报，滑动时提前加载相邻图片
- 海报与剧照使用当前会话鉴权，推荐、媒体库、搜索和详情页共享图片缓存。原图缓存在应用私有目录，按会话隔离，最多 128 MiB，有效期 3 天

### 播放
- SDK `CypressMediaPlayer` + `VideoPlayerComponent`
- 本地回环鉴权代理：为播放器补充 `Authorization` / `Cookie` /
  `User-Agent`，支持 Range、206、重定向与云盘直链失败回退 NAS
- 2D 平面
- 左右 3D（SBS / HSBS）
- 上下 3D（OU / TB）
- MV-HEVC 多视图 3D
- 180° 全景（单目 / SBS 3D）
- 360° 全景（单目 / SBS 3D）
- 自动格式识别（文件名 + 分辨率比例），也可在播放器内手动切换
- 硬件可解码的 10-bit / HDR 视频优先原画播放。窗口和沉浸影院的 GPU 路径优先申请
  RGB10_A2，检查实际位深及色彩空间，提交首帧成功后在「视频详情 → 色彩管线」显示输出格式。
  这里显示的是播放器交给系统的缓冲区，最终显示精度还取决于系统合成。
- 「HDR / 广色域输出」默认开启。匹配的 10-bit BT.2020 视频可输出 PQ 或 HLG，
  设备不接受时尝试 Display P3、10 位 SDR、8 位 SDR。如果头显上出现偏暗或偏色，
  关闭该设置可切换到 SDR 映射并保留可用的 10 位精度。「高色深防色带」独立控制蓝噪声抖动。
  VR180/360 系统直通和 MV-HEVC 播放使用独立路径。
- 自定义等距柱状投影球 / 半球网格（正确 UV，而非依赖内置球体）
- 屏幕尺寸调节、音量、倍速
- 播放源切换
- 字幕：自动沿用 NAS 最近选择的字幕，通过 `/play/play` 的 `subtitle_guid`
  让服务端生成 HLS WebVTT 字幕轨；`CypressMediaPlayer` 不支持 HLS 字幕 URI，
  客户端自行读取 `subtitle.m3u8` 与 `.vtt` 分段。平面播放通过 GPU 或视频层显示字幕，VR 通过 `AttachmentPanel` 显示。
- 在「设置」或「字幕」中打开「字幕调节」。三项设置会自动保存到下一部影片，点「恢复默认」可一起重置。已烧录在画面中的字幕无法单独调节。
  - 字号默认 100%，可在 50% 到 200% 之间拖动，或用「缩小」「放大」每次调整 5%。PGS 图片字幕按原比例整体缩放，超出画面时自动缩小以保留完整内容。
  - 字幕高度默认 2%，0% 靠底、50% 居中、100% 靠顶，可用「下移」「上移」每次微调 1%。
  - 字幕延时默认 0 秒，支持 −10 到 +10 秒，负值提前、正值延后，可按 0.1 秒微调。
- 简英双语等内嵌 PGS 字幕会按原始位置合成同一时刻的两张字幕图。外挂及 WebVTT 文本字幕会同时显示时间重叠的台词，去除相邻分段中重复的内容。
- 片头 / 片尾跳过（读取 `/play/info` 的 `play_config`）
- 自动跳过片头设置
- 进度回传 `/v/api/v1/play/record`
- 剧集选集、上一集 / 下一集
- 2D / 3D SBS / OU 在现有 Spatial 窗口内播放，不额外创建播放器窗口；播放时窗口按影片 eye aspect 调整（例如 16:9 为 1920x1080），视频铺满窗口、不再有黑边；半宽 SBS / 半高 OU 使用整帧比例，只有真正的 full-SBS / full-OU 才做 2 倍拆分；窗口稳定后允许继续放大
- 从详情页点播放默认从 0 开始；继续观看卡片才恢复进度；已看到最后 5%（至少 30 秒）的影片自动从头播放，避免打开后只看到黑屏 / 片尾
- 平面播放时，整条播放栏悬浮在影片窗口上方，包含片名、锁定、进度条、时间和所有播放控件。播放中约 5.5 秒无操作后整条隐藏，轻点画面可重新显示。
- 锁定后，锁按钮单独显示在影片窗口正上方，居中并留出 12 dp 间隙。5 秒无操作后自动隐藏，暂停时也会隐藏。轻点画面或按手柄确认键可唤出锁按钮，点击锁按钮即可解锁并恢复播放栏。
- 进度条的触控区域高 82dp，支持点击定位和拖动预览，松手后跳转
- 平面播放时，窗口底部的飞牛 Logo 在空闲后自动隐藏，轻点窗口任意位置即可唤回，锁定时也有效。退出播放后恢复常显。
- 影片画面与主窗口等大并同步缩放。主窗口保留和主页一样的系统地面投影，窗口下沿另有一层贴边暗影。
- **全空间沉浸式影院（支持主控室窗口无缝切换）**：播放器工具栏提供「沉浸式环境」入口，内置三座实时 PBR 影院房间（可关闭回到系统主控室窗口并保留播放进度与暂停状态，VR 180°/360° 始终使用全空间 Stage）：
  - **IMAX 巨幕影院**：15.6 米弧形巨幕、红绒帷幕、壁灯、吸声板、4K 羊毛地毯与 130 席实例化阶梯座椅（近景 16 席高精度模板 + 远景 114 席轻量模板）；
  - **高空私人影院**：208 英寸银幕、胡桃木格栅、实景家具与独立加载的 12,288×4,752 ASTC 维港夜景（独立于室内调光）；维港夜景原图由 Dschwen 拍摄（[CC BY-SA 4.0](https://creativecommons.org/licenses/by-sa/4.0/)），随包保留署名信息；
  - **纯黑影院**：12.8 米悬浮巨幕与黑曜石地面实时彩色倒影，借助 32×18 采样实现随影片明暗变化的模糊倒影。
- 每个房间均提供 4 个观影位、15%–135% 环境亮度调节与实时银幕反光（电影曝光独立于环境调光）；切厅采用球面光圈转场并保持解码器与影片画面不断流，换座即时完成。
- **高分辨率与超分边界**：支持 8K 原生色彩查找表（`NativeCinemaColorLut`）及限定条件下的 10-bit limited-range BT.2020 PQ/HLG YUV 直采路径；按 fnOS 2K 上限（2560×1440，支持竖屏）判断，超过上限的原片或解码帧自动隐藏并关闭超分以原生尺寸输出（2D 转 3D 仍可独立开启）。
- 返回按钮位于播放栏最左侧。设置、字幕、选集、播放源等菜单使用 `SpatialPopup` 从播放栏向下展开
- 设置面板按「2D / 3D 平面」「VR 180° / 360°」分组，并增加「高级设置」：硬解码 / 软解码、显示视频详细信息、杜比视界；解码方式或杜比视界切换后按当前进度重新起播
- 登录页共用一个登录按钮。输入 IP、域名或 FN ID / `5ddd.com/FNID` 并填写账号密码后均可在空间窗口内直接登录；未填密码或需二次验证时可改用 FN Connect 网页授权。
- GUI 默认窗口 1920x1200，按 3200x2200 请求上限（PICO 系统实际限制为 2700x1800）；播放窗口按视频比例直接开到 2400x1350（16:9），稳定后仍可继续放大；窗口内容按 1440dp 设计宽度整体缩放，文字、Logo、角标与控件一起线性变大
- 播放状态拆成壳层、视频和工具栏三部分，进度更新只重组进度条区域，避免整页/视频面板每 500ms 重组
- 首页左上角只保留品牌与「飞牛影视」，右上角头像入口直接进入「账户」页面（不再使用下拉弹窗），显示头像、昵称、管理员标识、账号、连接方式与可显示/隐藏的服务器地址
- 账户页提供切换账号（读取已保存登录历史）、播放偏好、播放缓存、修改密码、外观、我的下载、服务器设置、用户管理、媒体库管理、任务计划；右上角齿轮进入「设置」页，包含 FN Connect 连接偏好、清除 App 缓存（显示占用并支持确认清理）、App 日志上报（设备 ID / 诊断信息复制）与退出登录确认
- 「外观」支持跟随系统 / 浅色 / 深色，主题通过 `AppThemeState` 与动态 `AppColors` 即时切换并持久化
- 「我的下载」接入离线下载：详情页「下载」可选择剧集与画质（原画 / 服务端可用转码画质），剧集卡片实时显示等待下载、下载中进度、已暂停、已下载、失败或本地文件不存在；本地文件被删除或损坏时状态自动更新，可暂停、继续、重试和删除。任务索引字段对齐原生 `MediaDownloads`（`savePath`、`resolution`、`taskGuid` 等），原画使用分片断点续传，转码画质下载 HLS 并合成为本地文件
- 服务器设置、用户管理、媒体库管理、任务计划接入原生管理接口：服务器名称 / 首选语言 / GPU 与 CPU 解码 / 直链播放 / 文件监控可保存；用户可新增、编辑、解禁、删除并配置媒体库访问权限；媒体库可点击进入详情并扫描、刷新元数据、编辑、删除或添加；任务计划可切换每日自动任务开关并查看任务状态与上次执行时间
- 全局加深次级 / 三级文字颜色，避免浅色磨砂背景上的小字看不清

### UI
- 官方 PICO Spatial UI Sample 风格：浅色窗口、圆角卡片、顶部悬浮
  TabBar（推荐 / 媒体库 / 搜索）
- Tab 切换在首页原位完成：推荐、媒体库、搜索内容在 TabBar 下方淡入 /
  横向滑动过渡，不再新开页面；媒体库内嵌库选择、排序与分页，搜索内嵌
  输入框与结果网格
- PICO SpatialUI `Vibrant` 磨砂玻璃材质：窗口材质背景、Tab 胶囊、
  继续观看卡片、登录面板、剧集卡片与悬浮播放工具栏
- 首页大图 Hero 横幅 + 继续观看 / 媒体库横向卡片
- 详情页深色剧照 Hero + 浅色内容区、类型 Chips、剧集网格
- 登录页、首页、内嵌媒体库 / 搜索、详情页
- 播放器 HUD：进度、播放/暂停、±10 秒、格式、字幕、选集、播放源、设置、关闭
- VR 播放时，捏住播放栏的十字锚点可上下、左右、前后自由拖动，松手自动保存。
  如果播放栏移出视野，可在普通影片的「设置 → 高级设置」里选择「复位 VR 播放栏位置」。
- 飞牛影视官方 Logo（应用图标 + 登录 / 首页品牌标识）
- 自定义分层启动图标与 3D 空间图标

## 项目结构

```
app/src/main/java/com/qiaokes/fntv/spatial/
├── Main.kt                       # DefaultWindowContainer + 播放 Stage
├── platform/                     # AppGraph、Application、FN ID WebView
├── data/
│   ├── local/ConfigStore.kt      # 加密配置与登录历史
│   ├── remote/FntvHttp.kt        # Authx 签名、Cookie、重定向
│   ├── remote/FntvApi.kt         # 飞牛 API 客户端
│   ├── remote/LocalPlaybackProxy.kt # 本地鉴权播放代理 + HLS 重写
│   └── repository/               # Auth / Media 仓库与格式解析
├── domain/model/                 # 账号、媒体、播放模型
├── domain/usecase/               # SRT / ASS 字幕解析
└── ui/
    ├── AppRoot.kt                # 登录态与窗口内导航
    ├── login/                    # 登录页 + ViewModel
    ├── home/                     # 首页 + ViewModel
    ├── library/                  # 媒体库 + ViewModel
    ├── detail/                   # 详情 / 剧集 + ViewModel
    ├── search/                   # 搜索 + ViewModel
    ├── player/                   # PlayerController、Stage、HUD、球体网格
    └── common/                   # 海报加载、通用组件、格式化
```

## 构建

需要 Windows、Android SDK 35、JDK 21（PICO Primer 已包含）、NDK 27.0.12077973 和 CMake 3.22.1。
后两项用于构建 EGL 上下文和输出格式检测模块。真机色深复测见 [10 位输出验证](docs/cinema-color.md)。

```powershell
$env:JAVA_HOME=(Get-ChildItem "$env:USERPROFILE\.pico\primer-cli\jdk" -Directory -Filter "jdk-21*" | Select-Object -First 1).FullName
$env:Path="$env:JAVA_HOME\bin;$env:Path"
.\gradlew.bat testDebugUnitTest
.\gradlew.bat assembleDebug
.\gradlew.bat assembleRelease
```

> 说明：Depth Anything V3 权重以三段无损分片（`app/src/main/model-parts/depth_anything_v3/`）存放在仓库中，Gradle 构建时会自动合并为 `assets/models/depth_anything_v3/depth_anything_v3.data` 打入 APK，无需 Git LFS 或额外脚本。

APK：
- 调试包：`app/build/outputs/apk/debug/app-debug.apk`
- 发布包：`app/build/outputs/apk/release/app-release-unsigned.apk`

### GitHub Releases 自动构建

仓库配置了 [.github/workflows/release-apk.yml](.github/workflows/release-apk.yml)：

- 仅在推送 `v*` 版本标签（例如 `git tag v1.0.0 && git push origin v1.0.0`）或手动触发 `workflow_dispatch` 时运行，普通推送到 `main` 不触发构建。
- 工作流会在云端自动执行单元测试、`assembleRelease`（自动合并 DA3 模型分片）、APK 资产校验、`zipalign` 与正式签名，并将签名后的 Release APK 与 `SHA256SUMS.txt` 发布到 GitHub Releases。
- 如需在 Fork 仓库中输出已签名的 Release APK，请在仓库 `Settings -> Secrets and variables -> Actions` 中配置 `ANDROID_KEYSTORE_BASE64`、`ANDROID_KEYSTORE_PASSWORD`、`ANDROID_KEY_ALIAS` 与 `ANDROID_KEY_PASSWORD`；未配置时会降级产出未签名 APK。

安装到已连接设备：

```powershell
pico-cli app install app\build\outputs\apk\debug\app-debug.apk --replace
pico-cli app launch com.qiaokes.fntv.spatial.debug
```

### 调试测试入口（仅 Debug）

Debug 构建的 `LaunchActivity` 支持以下 intent extras，用于头显 / 模拟器上的自动化验证：

- `debug_server`、`debug_username`、`debug_password`、`debug_access_code`
- `debug_https`、`debug_trust_all`
- `debug_play_guid`：登录后直接打开指定媒体

```powershell
adb shell am start -n com.qiaokes.fntv.spatial.debug/com.qiaokes.fntv.spatial.platform.LaunchActivity `
  --es debug_server "192.0.2.10" `
  --es debug_username "<username>" `
  --es debug_password "<password>" `
  --ez debug_trust_all true `
  --es debug_play_guid "<media-guid>"
```

这些入口由 `AppGraph.debugBuild`（`FLAG_DEBUGGABLE`）保护，正式 release 构建不会生效。

## 已知边界

- **2D 转 3D** 可在「AI 画质」中开启。默认使用 EdgePad 512×288，也可切换至
  ZipDepth 896×512 或 DA3 Small 518×518。模型和深度档位分开保存。切换模型会
  以当前进度重建播放后端，首次使用需要编译 NPU 缓存。详见[模型来源与验证](tools/depth-models.md)。
  V16 默认对真人片使用
  连续视差映射，在深度突变处限制相邻像素的位移差，减少人物外侧的重复轮廓和锯齿。
  被片源元数据识别为动画的内容沿用 V15 描边与背景补全。播放中超分辨率模式的变化
  不会切换立体算法。单眼视频缺少遮挡处的真实背景，快速运动、细发丝或密集直线附近
  仍可能出现局部拉伸或深度误差。原生 3D 和 VR 片源不经过此转换。
- **弹幕**：原桌面端通过 `uosc_danmaku` / 外部弹幕服务实现；本项目尚未接入弹幕源。
- Media3 直接播放支持**内嵌文本与 PGS 图片字幕**。Cypress 播放时由客户端解析 NAS 的 WebVTT 分段。ASS 的卡拉 OK 等高级样式尚未完整还原。
- **音频播放**：Media3 直接播放原文件时优先选用现有双声道音轨，手动选轨会覆盖默认选择。
  对于标记为普通 DTS、同时含有 DTS-HD 扩展数据的音轨，FFmpeg 解码前统一提取 DTS 核心，
  避免扩展数据间歇缺失时出现噼啪声。这条兼容路径保留核心声道，舍弃 HD 扩展层，
  无需手动设置或视频转码。明确标记为 DTS-HD 的音轨不受影响。
  解码得到的 3 至 8 声道 PCM 会在播放器内混为双声道，左右声道共同限峰，
  给动作场景保留约 1 dB 的余量。原有单声道和双声道不做这一步处理。
  NAS 转码切换音轨时会从原进度重新起播。MV-HEVC 的 Cypress 播放路径不经过这个混音器。
- **兼容转码依赖 NAS**。H.264 Hi10P 等无法直接解码的格式、手动指定的转码画质和播放失败后的兼容重试，可能使用 NAS 返回的 8 位 SDR 视频。播放器根据实际解码结果决定输出色彩空间。
- **FN ID 登录**：输入 FN ID 或 `5ddd.com/FNID` 并填写账号密码时，优先通过 FN Connect 路由接口探测局域网/DDNS/中继地址并直接在空间窗口内完成原生登录；若需网页授权或未填密码，也可使用独立 WebView 授权页作为兜底。
- **运行验证**：PICO SDK 自带的 Emulator 6.3 在 NVIDIA 驱动下会崩溃于
  `nvgpucomp64.dll`（qemu BEX64）。改用独立的 PICO Emulator 包
  （`swan_rls_spaceos_oversea_K_pico_emulator_win64_20261130`），并把
  `VK_ICD_FILENAMES` / `VK_DRIVER_FILES` 指向 AMD 核显的
  `amd-vulkan64.json` 后，模拟器、`com.pico.spatial.runtime` 与系统 UI 均可稳定
  运行。已通过 ADB 截图与模拟器 AEMU Test Server 验证：
  - mock 服务器：登录、首页继续观看 / 媒体库、详情页、播放代理 Range 均正常；
  - 真实飞牛 NAS（局域网）：登录成功，首页继续观看、媒体库与海报墙加载正常；
  - 播放：点击继续观看可正常起播，鉴权回环代理持续转发媒体 Range 数据；播放器
    seek/teardown 造成的 `Connection reset` 已捕获并忽略，不再导致进程崩溃；
  - FN ID WebView：能打开 FN Connect 并进入 NAS 桌面；局域网会直接跳转 NAS，
    远端网络的 OAuth token 回传仍需复测；
  - 2D 镜像无法捕获全空间 Stage 的 XR 图层（最小化窗口后截图全黑），因此
    视频画面与 HUD 的最终观感仍需在真实 PICO 头显上确认。
- **首页加载**：已修复首次进入首页时 `loading` 默认值与加载守卫冲突导致
  一直转圈的问题，并增加 25 秒超时与错误重试入口。
- **头显验证**：已在 PICO OS 6.3.1 真机安装并验证登录、海报墙、浅色磨砂玻璃 UI、
  2D / 半宽 SBS 3D / 4K 10-bit Dolby Vision 转码（自动回落 1080p H.264 SDR +
  HLS WebVTT 字幕）以及 8K VR180 3D（自动转码 4K H.264 SDR，进入全空间 Stage）播放。
  2D 影片窗口按视频比例调整并铺满，整条播放栏悬浮在窗口上方，息屏/唤醒后会自动恢复播放；
  半宽 SBS 3D 按整帧 16:9 计算，不再出现竖屏黑边。
  首页默认窗口 1920x1200，内容按 1440dp 设计宽度随窗口缩放；左上角只显示
  品牌，右上角头像进入账户页与设置页。播放设置包含硬解码 / 软解码、
  显示视频详细信息与杜比视界。VR 影片会打开
  全空间 Stage，窗口自动最小化，Stage 打开时不再组合平面播放栏。
  头显放在桌面时系统会因未佩戴自动休眠，Stage 的 HUD / 3D 观感需佩戴后确认。




