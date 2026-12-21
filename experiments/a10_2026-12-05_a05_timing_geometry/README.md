# A05 时间/几何映射（电脑侧，2026-12-05）

## 结论

**A05 = PARTIAL（仅电脑侧完成）。** 已实现 `FrameTimingMapper`、`ImageGeometryMapper`、
`CalibrationProfile`（GT7 T05 epoch）和 JVM 测试；尚未连接 GT7，CaptureResult 实帧、
四方向/边缘/多姿态新拍、CPU image dump/mapping、转屏复测都没有执行。

## 本批新增/修改

- `capture/FrameTimingMapper.kt`
  - `CaptureResultSnapshot`：sensor timestamp、exposure、rolling-shutter skew、ISO、
    AE/AF/AWB 状态；
  - `TimingInput` / `map()`：只有 `SENSOR_TIMESTAMP == image timestamp` 才填曝光字段；
  - `ClockPoint` / `compare()`：同 `clock_id` 才做有符号差值，跨域不输出 delta；
  - `CaptureTimingBuffer`：有界快照，按 timestamp 精确查找，不做 nearest。
- `capture/ImageGeometryMapper.kt`
  - 四方向 raw crop；90/270 的 oriented crop 逆变换回 raw；
  - 归一化 H identity（在 crop + orientation 之后）；
  - `mappingEvidence=GEOMETRY_ONLY` 或 `CALIBRATED`；
  - `intrinsics` 只在 `analysisVerified=true` 时填。
- `capture/CalibrationEpoch.kt`
  - `ImageIntrinsics.scaledTo()` 只在同宽高比时缩放；
  - `CalibrationProfiles.T05_GT7` 的 `stillVerified=true`、`analysisVerified=false`；
  - `forDevice()` 只匹配 RMX6688 / camera 0 / sensor 90。
- `capture/AnalysisFrame.kt`
  - `FrameGeometry` 增加 `pixelFormat`、`calibrationEpochId`、`intrinsics`、
    `distortionModel/Coeffs`、`mappingEvidence`。
- `capture/CaptureController.kt`
  - 预览 repeating request 挂 `CaptureCallback`，解析 TotalCaptureResult；
  - analysis 帧按 timestamp 精确取快照，找不到显式 miss；
  - `FRAME_TIMING` / `FRAME_TIMING_STATS` 日志；
  - GT7 analysis 使用 `t05-gt7-2026-12-01-partial`，但 `intrinsics=null`、
    `mapping_evidence=GEOMETRY_ONLY`，不冒充已标定。

## JVM 结果

- 16 个测试类、115 个测试、0 failures、0 errors、0 skipped。
- 新增：
  - `FrameTimingMapperTest`：7 项
  - `ImageGeometryMapperTest`：9 项
- 覆盖：exact/mismatch timing、跨 clock 不比较、buffer 淘汰、四方向 crop、
  90/270 逆变换、mirrored polygon、K 缩放/裁剪主点、宽高比不一致不缩放 K。

命令：

```powershell
$env:JAVA_HOME="D:\Program Files (x86)\Microsoft Visual Studio\Shared\Android\openjdk\jdk-21.0.8"
$env:ANDROID_HOME="D:\Program Files (x86)\Microsoft Visual Studio\Shared\Android\android-sdk"
$env:ANDROID_SDK_ROOT=$env:ANDROID_HOME
C:\Users\Lenovo\tools\gradle-8.11.1\bin\gradle.bat `
  -p X:\AI-Photography-Director-sync\android `
  :app:testDebugUnitTest :app:assembleDebug --console=plain
```

说明：必须用 ASCII `X:` 路径跑 test worker；直接使用中文仓库路径会出现
`ClassNotFoundException`，这是本机 Gradle test worker 的路径问题，不是测试失败。

## APK

- 路径：`android/app/build/outputs/apk/debug/app-debug.apk`
- size：47,114,777 B
- SHA-256：`0bf2cc1a7fb411e448d3d350114e6999c3f332437c8d5e4f80b27e8d1dc8bd58`
- versionCode：8
- versionName：`0.3.1-a05`
- 未安装到 GT7；未做任何真机验证。

## 标定数据

- `calibration_runs/t05_gt7_2026-12-01/calibration_epoch.json`
  - still 参考 K：`fx=fy=2620.3125`、`cx=1920`、`cy=1440`（3840×2880）
  - k1/k2：`0.05909544` / `-0.16172349`，联合 RMS 1.50 px
  - `analysisVerified=false`、`edgeCoverage=false`、`multiPose=false`
- `calibration_runs/t05_gt7_2026-12-01/analysis_geometry.sample.json`
  - **合成合同样例**，不是设备实拍；`intrinsics=null`、`GEOMETRY_ONLY`
- `calibration_runs/t05_gt7_2026-12-01/frame_timing.sample.json`
  - exact/mismatch 两种 timing 合同样例，不是设备日志
- 来源：`experiments/a07_2026-12-01_t05_calibration/`

## 仍需手机执行

见 `docs/A05_device_steps.md`：

1. GT7 上抓 `FRAME_TIMING exact=true/false`，确认 `sensor_start == image_time`、
   `exposure > 0`；
2. 四方向各至少 3 张，加边缘/左倾/右倾/上倾/下倾；
3. analysis YUV dump + still 同位置对比，算 CPU image 映射误差；
4. 四方向转屏，确认 display geometry/geometryRevision 更新；
5. 把证据放本目录后才允许更新 A05/T05 状态。

## 不该写成 PASS 的点

- 没有 GT7 CaptureResult 实帧，`FrameTimingMapper` 的真机关联率未知；
- 没有 analysis YUV dump，CPU image mapping 未验证；
- T05 仍是四方向中心区域各 1 张，边缘/多姿态/畸变覆盖不足；
- `dc13ef42` 反向横屏首拍 6×9 原因仍未隔离；
- 没有转屏后的真机 display geometry 复测。
