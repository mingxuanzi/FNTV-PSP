# 2D 转 3D 深度模型

在「AI 画质」里选择深度模型和档位。默认模型是宽屏 EdgePad。用户指定模型后沿用该选择，关闭 3D 不清除偏好。更换模型要为新尺寸重建渲染器，播放器会从当前进度重新准备。首次加载模型需要编译 HTP 图，再次使用优先读缓存。

| 选项 | 输入宽×高 | 输出 | 用途 |
| --- | --- | --- | --- |
| EdgePad | 512×288 | 相对逆深度 | 宽屏视频微调版，优先保持运动稳定 |
| ZipDepth | 896×512 | 相对逆深度 | 采样较密，适合比较细小轮廓 |
| DA3 Small | 518×518 | 正深度 | 保留项目原有的估计器权重 |

三个模型都吃从上到下的 RGB 浮点数，取值范围为 0 到 1。只有 DA3 在 D0 中求倒数。两种逆深度模型把零当作有效远景，直接从同帧样本估计第 3 和第 97 百分位。真人片沿用连续双目映射，动画仍按播放元数据选择描边流程。三档的最大视差和会聚位置共用同一套配置。

## 权重与重建

- [Nightfall 的宽屏 EdgePad 发布页](https://github.com/tB0nE/nightfall/releases/tag/edgepad-models-2026-10-08)提供由 ZipDepth Standard 解码器微调得到的模型。项目选取 `zipdepth_wide_512x288.onnx`。为适配 HTP，把不重叠的均值池化链改写为按轴求均值，并用广播替换重复扩展。保留边缘填充和凸组合重建头。授权文件随 [EdgePad 资源](../app/src/main/assets/models/edgepad/LICENSE) 分发。
- [ZipDepth 上游](https://github.com/fabiotosi92/ZipDepth/tree/91f3fd21e131641f51e8d35736d1958350180e3a)提供 `checkpoints/zipdepth_base_npu.pth`。导出时用 softmax 加权求和等价表示全局上下文模块，避开 HTP 上实测出现数值偏差的矩阵乘法。保留学习到的权重。授权文件随 [ZipDepth 资源](../app/src/main/assets/models/zipdepth/LICENSE) 分发。

常规构建直接打包已有 ONNX，无须 Python。需要复现时，按脚本顶部的依赖配置 Python，下载上述公开来源的文件，在项目根目录运行以下命令。将路径换成本地实际位置。

```powershell
python tools/prepare_edgepad.py <原版宽屏ONNX路径> build/edgepad.onnx
python tools/export_zipdepth.py <ZipDepth上游仓库目录> build/zipdepth.onnx
Get-FileHash -Algorithm SHA256 build/edgepad.onnx,build/zipdepth.onnx
```

两个脚本校验输入文件哈希，并在写出前对照原始模型的浮点输出。当前打包的 SHA-256 如下。

| 模型 | SHA-256 |
| --- | --- |
| EdgePad | `009031fca7c401fa276acb4366de02acd47f487adaa6d0a8d10315fb3c9037dd` |
| ZipDepth | `7fa31d25824cd69378d1506a28ba7bcad30646dc7107be97bec47b761359c45f` |

替换权重时同步更新 `DepthAnythingEstimator` 的提取目录、编译缓存文件名和对应的数值测试。模型的类别和尺寸由 `DepthModel` 定义。

## 回归验证

- `DepthPostProcessorTest` 检查偏好回读、远近方向、有效零值、无效帧、离群值和场景切换。
- `DepthModelSwitchTest` 在同一个 NPU 工作线程上依次运行四次推理，顺序为 EdgePad、ZipDepth、DA3、EdgePad。输入为程序生成的固定彩色图案，按 4×4 分区核对逆深度模型输出和原始 FP32 参考值。
- `Stereo2D3DRendererGpuTest` 在三种深度图尺寸下检查左右眼的坐标顺序、斜边和各档位视差。
- `StereoPlaybackSmokeTest` 的 Android instrumentation 参数包括 `depthModel`（`EDGEPAD`、`ZIPDEPTH`、`DA3_SMALL`）、`stereoFps`、`stereoLevel` 和 `stereoToggle`。输入文件位置及生成方法见测试源码。ImageReader 统计视频输出缓冲区，头显前台合成帧率需另行采样。
