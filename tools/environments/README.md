# 飞牛影视 · 沉浸影院

三个房间共用播放器的全空间 Stage。安装包使用 `app/src/main/assets/environments` 里的 GLB、HDR 和 KTX，入口卡片使用 `app/src/main/res/drawable-nodpi/env_preview_*.jpg`。常规 Android 编译直接使用这批文件，无需 Blender 或 Tripo 服务。

| 房间 | 静态 GLB | 文件中的三角形 | 图元 | 运行时补充 |
| --- | ---: | ---: | ---: | --- |
| IMAX 巨幕影院 | 7.00 MiB | 27,227 | 13 | 两批椅子实例、弧形银幕、电影反射光 |
| 高空私人影院 | 21.95 MiB | 70,903 | 20 | 平面银幕、12K 维港夜景、电影反射光 |
| 纯黑影院 | 1.52 MiB | 2 | 1 | 平面银幕、有限范围的光源、柔化倒影 |

统计包含模板，不包含实例化后重复的三角形、视频网格和 HUD。影院的两个椅子模板各存一份。每个视点使用距离最近的 16 把完整椅子和 114 把远景椅子。落座时稍微压低当前椅背，给转头留出空间。切换座位会重新排列这两批实例。

IMAX 远景椅保留 746 个三角形。两侧扶手、杯托和椅脚按原椅尺寸单独建模，杯托用 14 段闭合圆环连接外壁、内壁和凹底。坐垫和靠背使用剩余的面数预算。整把椅子仍共用一张 1024 像素的漫反射烘焙图。更新远景椅时先用 `-- imax_seat_far` 重新生成模板，再运行 `build_imax_theater.py`。校验脚本从打包的 GLB 检查左右杯沿、杯底深度、软垫和侧板，避免减面后出现破洞。

材质按米平铺。倒角会重建相邻的大面，投影时需要包含新面及其邻接面。建模阶段在烘焙之前检查贴图坐标，导出后按三角形再检查一次，避免地毯、石面或金属只采样贴图上的一点。黑色大理石的方解石脉、光泽和细微起伏来自同一个周期纹理。拉丝金属使用独立的粗糙度和金属度通道。

## 重新生成

在仓库根目录的 PowerShell 中运行。使用 Blender 5.1.2 的 Cycles、内置 Python、NumPy 和 glTF 导出器，同时在 PATH 放入 FFmpeg。独立校验脚本需要带 NumPy 的 Python 3。首次生成会在 `.scratch` 里保存可复用的资产、烘焙图和预览。

```powershell
$blender = if ($env:BLENDER_EXE) { $env:BLENDER_EXE } else { 'blender' }
function Invoke-CinemaBuild([string]$script) {
    & $blender --background --factory-startup --python-exit-code 1 --python "tools/environments/$script.py" -- all
    if ($LASTEXITCODE -ne 0) { throw "$script failed" }
}
# 仅更新夜景源图时才需要安装 astc-encoder-py 和重新编码 KTX
# python -m pip install astc-encoder-py==0.1.12
# python tools/environments/pack_night_skyline.py
Invoke-CinemaBuild generate_pbr_tiles
Invoke-CinemaBuild prepare_tripo_p2_assets
Invoke-CinemaBuild build_imax_theater
Invoke-CinemaBuild build_penthouse_cinema
Invoke-CinemaBuild build_void_cinema
python tools/environments/verify_cinema_assets.py
```

- `generate_pbr_tiles.py` 生成 12 套 2048 像素的无缝材质。法线采用 OpenGL 切线空间，ORM 的 RGB 分别存放 AO、粗糙度和金属度。
- `prepare_tripo_p2_assets.py` 读取仓库里的 `assets/tripo_p2/*.glb`。保留 6 件 Tripo P2.0 主模型的原始几何，仅生成一份简化的远景座椅。若输入和清理脚本未变，可直接复用 `.scratch/tripo_p2_clean/*.blend`。只更新座椅时可将此步的 `-- all` 换成 `-- imax_seat`。
- 临时预览屏从项目演示片 `app/src/debug/assets/demo/dusk_2D.mp4` 取帧，渲染完即移除。HDR 探针、阴影和室内模型都不含该画面。封面是 Cycles 预览，和头显的实时渲染存在差别。
- 预览、探针和中间文件保存在 `.scratch/env_qa/{imax,penthouse,void}_v8`。调场景时可单独设置下面的进程环境变量，生产构建前将其清空。

| 环境变量 | 设为 1 的效果 |
| --- | --- |
| `CINEMA_DRAFT` | 快速预览，输出到独立的 `*_draft` 目录，保留已打包资源 |
| `CINEMA_PREVIEW_ONLY` | 拍摄预览后结束，跳过探针、房间烘焙和导出 |
| `CINEMA_COVER_ONLY` | 只渲染封面机位，后续烘焙和导出照常 |
| `CINEMA_REUSE_BAKES` | 仅在当前网格、UV、分辨率及增益与缓存一致时复用光照贴图。其他物件移动、材质或照明变化会影响间接光，仍需关闭复用并重新烘焙 |

导出时，`cinema_mesh.py` 会从相邻三角形的 UV 梯度重建无效切线，保留 UV 接缝和切线方向符号。脚本将相邻的不透明三角形排在一起以复用顶点，按首次引用顺序存储每种顶点属性，并回读输出缓冲区，逐字节核对位置、法线、切线和 UV。玻璃和共享缓冲区保留原始顺序。原始 Tripo 文件不会被改写。

## 维港夜景和落地窗

- 原图为 Dschwen 拍摄的 [Hong Kong from Victoria peak](https://commons.wikimedia.org/wiki/File:Hong_Kong_from_Victoria_peak.jpg)，原始尺寸 32,312 × 12,494。此照片以及项目中缩放、贴图映射和压缩生成的夜景副本依 [CC BY-SA 4.0](https://creativecommons.org/licenses/by-sa/4.0/) 许可分发。随包保留 [署名与修改说明](../../app/src/main/assets/credits/VictoriaPeak.txt)。
- `assets/victoria_peak_night_12k.jpg` 是 12,288 × 4,752 的制作输入。它映射到半径 64 m、水平 168° 的连续弧面。沿高度使用顶点色控制夜空和地平线的明暗。夜景本身与室内调光分离。导出的 GLB 另含 3072 × 1188 的降级贴图，普通模型查看器也能显示。
- `pack_night_skyline.py` 以线性光过滤各级 mip，编码为 KTX 1 的 sRGB ASTC 5×5。14 级共 49,887,200 字节（含文件头），运行时直接采样，避免展开整张 12K RGBA 位图。KTX 只在高空影院加载，旧厅退出或中途取消时释放。替换窗景时同步重新编码、烘焙、更新署名。执行 `python tools/environments/pack_night_skyline.py --check` 可以单独核对文件头、各级尺寸和长度。
- 要检查画面内容，运行 `python tools/environments/pack_night_skyline.py --check-pixels`。它会用 FFmpeg、NumPy 和 astc-encoder-py 在内存中解码全部 14 级，逐个 RGB 通道与同尺寸的压缩前图像比较，保留原文件。当前 12K 层平均绝对误差为 2.031 / 255，PSNR 为 37.62 dB。回归检查对宽度至少 384 像素的层采用 36 dB 下限，其余层采用 32 dB。这是这张照片的离线压缩检查，换用其他照片时需结合新图的细节重新评估。
- `glazing` 用同一份分格表建立七根带压盖的立柱、上下框、密封条和六片玻璃。每边玻璃进入金属框槽 18 mm。两端边框伸入墙体，上下框跨过地面和吊顶收口。窗后镜像灯位与玻璃合并在一次加法混合绘制中，避免实时渲染第二个房间。

## 保持房间、银幕和座位一致

- 房间使用米制右手坐标，Y 向上，银幕位于负 Z 方向。`cinema_scene.xyz` 在制作时转为 Blender 坐标。多块独立表面的正面由各自绕序确定，整体重算法线可能翻转室内墙壁。
- Kotlin 的 `ImmersiveEnvironment.kt` 持有银幕槽位、曲率、视点和灯光参数。`imax_layout.py` 与 `ImmersiveCinemaRig.kt` 共同约定排距、台阶和两档座椅。更新任何一方都需执行几何验证和单测。
- 对橡木地板、羊绒地毯、剧院帷幕等保留镜面响应的表面，UV0 平铺 PBR，UV1 读取 Cycles 独立光照贴图。哑光墙体、吸声板、剧院的 4K 羊毛地毯、木格栅和亚麻帘将间接光与颜色合并，运行时叠加亮度和影片反光。房间 HDR 探针只影响室内环境。调低环境亮度应保留窗外城市及正片亮度。
- 高空影院从吧台看过去，沙发靠背占据大面积视野。原有的 9,233 个三角形全部保留，导出时由 `sofa_repair.py` 沿扶手内侧的三处开口补入 24 个三角形。修补后共 9,257 个三角形，仍为单次绘制。吧台位使用 UV1 上包含人字纹羊毛搭毯阴影的整件烘焙，其他座位使用原有 UV0 皮革、法线和 ORM。两种材质共用同一份网格，随换座切换。
- 纯黑影院禁用天空光。`AmbientLightSampler` 复用现有的 32×18 采样，消除左右眼重复后得到 16×9 的色光分布。`ObsidianReflection` 将它投到地面下的镜像银幕上，随距离加宽模糊。每次只更新 29×17 个顶点的 RGBA 颜色，无需第二次解码或重绘电影。该倒影只表现颜色和明暗分布。
- 保持视频实体与房间根节点的父子关系。切换房间时先等待新资源完整就绪，再同步替换房间、银幕和姿态。快速选择会合并中途的加载请求。
- 在已入场的平面影院中换集、换源或切换清晰度时，解析新播放信息期间保留同一个 `SpatialView`、房间、座位和控制栏。释放旧片的显示组件，等新尺寸确定再分配视频表面。若解析超过 350 毫秒则唤起控制栏，保留退出入口。首次加载、VR 和错误页独立处理。

## 播放、超分与空间切换

- 按 fnOS 的 2K 标识，以 2560 × 1440 为包含上限，支持竖屏。选中原片或实际解码帧的长边超过 2560、短边超过 1440，任一满足即隐藏超分、关闭处理并把设置保存为 OFF。按拆分左右眼之前的完整尺寸判断，兼容转码降清晰度不会让 4K 原片重新开启超分。尺寸未知且无明确高分辨率标记时暂不启用，不改写偏好。切回较低分辨率后可手动开启。2D 转 3D 仍可独立选择。
- 全空间播放时，进度条使用独立的透明面板，位置跟随控制栏预留行的实测中心。每次进度更新只需重绘这一行。拖动期间不隐藏控制栏，松手后重新开始计时。无法取得独立面板时沿用行内进度条。
- 进入普通影院时一并准备环境面板。它和控制栏共用空间锚点，同一时间只有当前面板能显示和接收输入。关闭控制栏时暂停进度和深度遥测订阅，避免在下一次打开时重建整个界面。预览图用原始的 960 × 540 像素解码，避免按屏幕密度额外放大。
- `CinemaHandoff` 进入时用 260 ms 压暗浏览窗口，待场景和首帧就绪后用 620 ms 揭开双眼遮罩。退出时先静止电影，340 ms 收暗后关闭 Stage，主窗口恢复绘制后用 420 ms 亮起。遮罩随相机定位，播放时关闭实体。换厅时相机前的球面遮罩保留中央开口，随环境光用 260 ms 向内收拢，再用 560 ms 向外展开。下一厅在后台准备，银幕和字幕保持独立，换座不触发过渡。
- 首次进入影院时，Media3 在加载期间准备首帧，正常在画面渐亮结束后开始播放。VR180、VR360 直出也等待揭幕，无需额外复制影片。冷启动 4 秒内直接进入普通影院时，预留从进入场景算起的 2.1 秒唤醒时间，与资源加载重叠。有效播放面绑定后设有 3.5 秒兜底，解绑时取消计时。用户暂停始终有效。换座、调光和换厅不会重新等待。
- 直接播放像素数大于 4096×2160 的非 VR 影片时，`NativeCinemaColorLut` 只在颜色参数变化时重新计算 129³ 半精度颜色表。高曲率颜色用 FP32 直接求值，初始化失败时回退。8K 绘制分八个水平区域提交，给头显合成器留出执行机会。普通 2D 保持原定输出尺寸，2D 转 3D 使用播放器原有的双目输出规格。
- 当解码器同时报告 10 位亮度和色度、当前帧为视频范围 BT.2020 且 PQ 或 HLG 传递函数与播放器选择一致时，支持 `GL_EXT_YUV_target` 的设备在非超分的原生大画面上直接采样 YUV。查找表完整保留亮度轴，在中性色附近加密色度采样。超出色度范围、边界或高曲率的颜色用原始 FP32 变换。帧信息不明、格式不符或扩展不可用时按常规外部 RGB 纹理处理。用户的高位深抖动开关不参与判断解码格式。
- 64×64 蓝噪声遮罩使用纹理单元 7，避开单元 0 的外部视频纹理。8K 路径在单元 6 放置颜色表，在单元 5 缓存当前帧的三通道抖动值。抖动按实际输出像素坐标应用。

## 验证

```powershell
python tools/environments/verify_cinema_assets.py --head-motion
.\gradlew.bat testDebugUnitTest assembleDebug assembleDebugAndroidTest assembleRelease
```

几何校验包括文件体积、三角形与图元预算、贴图、法线、切线、家具落地关系和 12 个视点的银幕可见性。每个视点按自身朝向、68 mm 瞳距，向银幕的 9 × 7 个位置投射双眼射线。默认检查 1,512 条视线。`--head-motion` 另测左右各 12 cm、前 8 cm 到后 12 cm、低 9.5 cm 到高 10 cm 范围的八个角点，合计 13,608 条银幕视线。另测 3,396 个窗框与密封条截面位置、六片玻璃的四边咬合量和 29,400 条穿窗视线。另有 31,416 条视线专门检查密封条和立柱收口处。从四个座位向窗边转头 45°、90° 和 135°，模拟双眼位置变化、左右探身 23 cm、身高偏移 −18 cm 和 +24 cm。每条射向窗外的视线必须在玻璃后方命中夜景，每条射向密封条的视线必须在玻璃前方命中实体框条。

JVM 单测覆盖座位、银幕适配、倒影、转场亮度、旋转和超分边界。设备端共选 11 个测试。`CinemaStartTest` 覆盖高清片入场、首帧等待期间暂停、全空间打开延迟、VR 直出等待和超时放行。`Stereo2D3DTemporalHarnessTest` 中的 `coldStartStereoSuperResolutionRetainsPairedFrame` 检查超分与立体画面共用渲染器的冷启动，`cinemaLutTracksDirectTransformOnDevice` 对照全精度颜色变换，`cinemaLimitedHdrTracksDirectTransformOnDevice` 覆盖 PQ、HLG 及两组画质参数下的中性色和高饱和度区域，`cinemaNoiseTileMatchesDirectDitherOnDevice` 逐像素对照四个时相的抖动值，`cinemaEnhancementMatchesNativeDetailOnDevice` 对照平面、左右、上下和切换动画四种超分输出。

性能复测选用能看到大部分房间的 `imax_back`、`ph_rear_bar` 和 `void_center`。亮屏播放，记录解码输入、Stage 输出尺寸、音视频模式和实际影片出帧速率。待房间加载及首帧完成后分别采集应用的 Spatial FPS 与系统的 PxrMetric，避免在采样期截图。同一会话的两个容器会重复报告同一计数，只统计一个容器。核对 FPS、AppSW、Skip、Stuck 和 FrmLate，并检查立体配对的 exact、nearest、noDepth 和 dropped。头显刷新率、电影帧率与单眼画面尺寸各有含义，需分别报告。长片热稳定性、网络传输及其他编码规格需要各自的片源和测试。

## 主控室与影院

关闭沉浸式环境会保留播放器，切回主控室中的影片窗口。重新打开时沿用已选影院和座位，VR 始终使用全空间。切换期间保留暂停状态。播放栏可通过点按面板外的空间收起，再点按可唤回。

单项设备测试 `CinemaHostTest` 使用已登录的 Debug 版。以 `-e cinemaHost true` 启动这一个测试，等到 `Waiting for demo launch` 后，另从启动器启动主应用并指定 `debug_demo_library=true`、`debug_cinema_mode=true`、`debug_play_guid=demo:dusk_2D`。测试检查窗口和影院间的进度延续、同一播放器实例及换厅，结束时恢复选中的环境。

## v8 真机复测基线（此次扶手及展开动画修改前）

2026-12-20 在一台接电的 PICO Space Pro 上使用带本地样片的 Debug 构建。日志显示所有采样区间均未开启 AppSW。测试使用固定座位和观察方向，预热约 7 秒，控制栏自动隐藏后每次采样约 10–13 秒。下表的应用平均值按采样数加权。第二行包含第一行。

| 测试范围 | 系统达到 90/90 的记录 | 应用均值 | 迟帧 | 影片提交 / 丢弃 |
| --- | ---: | ---: | ---: | ---: |
| 42 组常规片源，1080p、4K 和 8K，含平面和 AI 立体 | 572 / 572 | 89.85 fps | 2 | 31,019 / 0 |
| 72 组全部片源，加入超分边界及 8K 30、60 帧压力测试 | 960 / 962 | 89.84 fps | 39 | 55,430 / 479 |

丢弃集中在换包后第一次播放 8K HDR 60 帧动画的 IMAX 后排。该次 GPU 为 726 MHz、占用 99%，应用仍报 89.83 fps，电影却只渲染到 36.32 fps。同片同座位三次复测均为 902 MHz，电影恢复至 59.89–59.93 fps，未再丢帧。另一次连续高负载测试中，系统自动切到 72 Hz。复测时应保留冷启动结果，并记录实际频率及影片出帧，避免只凭系统帧率判断画面流畅度。

8 轮连续换座和换厅单独统计。共 24 次可见的灯光过渡，中位数 467 ms，范围 463–509 ms。应用平均 89.18 fps，最低 85 fps。每轮只绑定一次视频表面，合计提交 8,427 帧，丢弃 0 帧。结果适用于这次短时测试。
