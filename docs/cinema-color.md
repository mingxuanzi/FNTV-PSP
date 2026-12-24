# 影院 10 位输出验证

在连接的 PICO 真机上使用 Debug 包。下面的流程只生成静音灰阶测试图案，不需要 NAS 账号。
测试需在支持 HDR10、HLG、Display P3 和 RGB10_A2 的头显上运行。
对应的文件缺失时，测试会按 JUnit 假设条件跳过。

## 制作测试片段

在项目根目录用 PowerShell 执行。需要可编码 Main10 的 FFmpeg、ADB 和 JDK 21。
将设备号换成 `adb devices` 中的目标设备。

```powershell
$device = "<设备号>"
$package = "com.qiaokes.fntv.spatial.debug"
.\gradlew.bat assembleDebug assembleDebugAndroidTest testDebugUnitTest
adb -s $device install -r -t app/build/outputs/apk/debug/app-debug.apk
adb -s $device install -r -t app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
$dir = New-Item -ItemType Directory -Force .scratch/ramps
$cache = "/sdcard/Android/data/$package/cache"
adb -s $device shell mkdir -p $cache
$transfers = @{ pq = 16; hlg = 18; p3 = 1 }
foreach ($signal in $transfers.Keys) {
    $path = Join-Path $dir.FullName "fntv_${signal}_ramp.mp4"
    $trc = $transfers[$signal]
    ffmpeg -nostdin -v error -y -f lavfi -i 'nullsrc=s=1280x720:r=24,format=yuv420p10le,geq=lum=64+876*X/W:cb=512:cr=512' `
        -t 5 -an -c:v libx265 -preset ultrafast -pix_fmt yuv420p10le -tag:v hvc1 `
        -x265-params "log-level=error:lossless=1:repeat-headers=1:keyint=24:pools=4:colorprim=9:transfer=${trc}:colormatrix=9:range=limited" `
        -color_range tv -colorspace bt2020nc -color_trc $trc -color_primaries bt2020 $path
    if ($LASTEXITCODE) { throw "生成失败 $signal" }
    ffprobe -v error -show_entries stream=pix_fmt,color_transfer,color_space,color_primaries $path
    adb -s $device push $path "$cache/"
}
$testClass = 'com.qiaokes.fntv.spatial.HdrColorPipelineSmokeTest'
$methods = 'pqRampRetainsMoreThanEightBits','pqRampSuperResolutionRetainsMoreThanEightBits','pqRampStereoWithSuperResolution','hlgRampRetainsTransfer','wideSdrRampTargetsP3WithoutPq'
$cases = ($methods | ForEach-Object { "$testClass#$_" }) -join ','
adb -s $device shell am instrument -w -r -e class $cases "$package.test/androidx.test.runner.AndroidJUnitRunner"
```

## 判断结果

- 检查 `CinemaWindow` 日志。10 位输出需要 `rgba=10/10/10/2`、`format=43` 和 `accepted=true`，随后还应有 `Cinema window presented`。仅有解码器的 10 位标记无法证明提交成功。
- 检查 `HdrColorTest` 的 `levels`。测试关闭抖动和画面调整，从同色彩空间的 10 位硬件缓冲区读取一行红色分量。至少需要 513 个不同的值，并检查黑白两端。超分插值可能产生额外色阶。普通 PQ 测试还在同一个解码会话内验证关闭和重新开启 HDR、切换到 8 位 SDR 目标、再回到 10 位 PQ。
- 测试片 `p3` 为 BT.2020 色域的 SDR 视频，预期输出为 Display P3。PQ 和 HLG 片分别检查对应的传递函数。影院的 8K YUV 直采另需满足有限范围、正确的帧色彩空间、10 位输入和 GL 扩展条件。
- 在实际窗口和沉浸影院之间往返，确认两侧「视频详情」报告的 GPU 输出与日志一致，时间线连续。端到端验证还需独立检查 Spatial 合成与面板输出。Android 镜像、8 位 PNG 或普通截图都不足以确认最终面板位深。
