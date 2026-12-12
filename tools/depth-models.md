# 深度模型与来源

默认使用 EdgePad，也可以在「AI 画质」中选择 ZipDepth。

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

