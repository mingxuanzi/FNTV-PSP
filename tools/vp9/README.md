# 高分辨率 VP9 解码

常规 Android 构建直接打包 `app/src/main/jniLibs/arm64-v8a/libfntv_vp9.so`。只有硬解无法处理的 8 位 SDR VP9 才会选择该实现。超过 6144×3072 像素总量、HDR 和高位深素材保留原有兼容策略。

## 重建

在 Linux x86-64 或 WSL 下将 `ANDROID_NDK_HOME` 指向 Linux NDK r28c，从仓库根运行 `bash tools/vp9/build.sh`。脚本校验 FFmpeg 8.1.4 源码包并构建 ARM64、API 35 的 VP9 解码库。离线构建时将 `FFMPEG_ARCHIVE` 设为该压缩包的绝对路径。构建只导出 JNI 函数，避免与 NextLib 的 libavcodec 和 libavutil 相互干扰。

## 真机回归

安装 Debug 应用和 AndroidTest APK，登录测试设备上的飞牛账号。用继续观看中的 60 fps VP9 VR 原画做前台测试，选择完整覆盖测试时间段的条目。测试会从媒体库读取视频，静音输出到 ImageReader，不向服务器回写进度。每次跳转恢复后统计 4.5 秒内收到的原始尺寸画面。默认下限为 54 fps，可通过 `vrSeekMinFps` 适配其他帧率。

```sh
pico-cli adb shell --device "$DEVICE" --command-timeout 90 \
  "am instrument -w -e class com.qiaokes.fntv.spatial.VrSeekPlaybackTest -e vrForeground true -e vrSeekTitle '$TITLE' -e vrSeekSeconds 128,580,984,4,1024 com.qiaokes.fntv.spatial.debug.test/androidx.test.runner.AndroidJUnitRunner"
```

`Vp9SharpnessTest` 使用 4320 列单像素条纹检查双眼亮度细节和右侧行尾填充，无需连接媒体库。
