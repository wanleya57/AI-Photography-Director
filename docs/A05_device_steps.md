# A05 真机步骤（待手机）

本文件只记录需要 GT7 的操作；电脑侧已完成 `FrameTimingMapper`、`ImageGeometryMapper`、
JVM 测试和 `calibration_runs`。手机接上后按以下顺序执行，未完成项不得写成 PASS。

## 0. 设备与安装

- 设备：realme RMX6688 / Android 16 / SDK 36 / serial `3B1F5LE9ZUZ6VHKY`
- 构建：`X:\AI-Photography-Director-sync\android`，Gradle 8.11.1 + JDK 21
- 安装后先确认 `adb devices` 只有目标机，记录 APK size/SHA-256/versionCode。

## 1. CaptureResult 时间关联

1. 启动 App，保持后摄 `CAMERA2_ONLY`，让预览/分析跑 10 秒。
2. 抓 `adb logcat -s CaptureController`。
3. 记录：
   - `FRAME_TIMING exact=true/false`，`sensor_start`、`exposure`、`skew`、`iso`；
   - close 时 `FRAME_TIMING_STATS exact=... miss=... buffered=...`；
   - `FRAME_BUNDLE` 中 `calibration_epoch`、`mapping_evidence`、`intrinsics`。
4. 通过条件：至少一批帧 `exact=true` 且 `sensor_start == image_time`、`exposure > 0`；
   `miss` 必须如实保留，不能用 nearest 猜。若全部 miss，A05 时间关联仍为 `PARTIAL`。

## 2. 四方向 + 边缘 + 多姿态 still

1. 使用标准 A4 10×7 格、9×6 内角点、单格 18 mm 板；确认 100 mm 校验尺为 100 mm。
2. 每个方向至少 3 张采用图：横屏、竖屏、反向竖屏、反向横屏。
3. 每个方向补：
   - 板靠近画面左/右/上/下边缘；
   - 左/右/上/下轻微倾斜（不要只拍近正面）。
4. 每张记录 `capture_id`、像素尺寸、orientation、索引、SHA-256、检测到的内角点数。
5. 用 `experiments/a07_2026-12-01_t05_calibration/analyze_t05.py` 重算单应/PnP；
   边缘图必须单独报告误差，不能只报中心图。

## 3. CPU image 映射

1. 当前 Camera2 路径没有 analysis YUV dump；先确认是否需要加 debug-only dump，
   不能拿 still K 代替 CPU image 证据。
2. 若补 dump：同一位置同姿态拍 640×480 analysis YUV + 3840×2880 still，板覆盖中心与边缘。
3. 检查：
   - analysis 实际 FOV/crop 是否与 still 一致；
   - 角点在 analysis 与 still 的归一化坐标误差；
   - 是否需要 crop/orientation 之外的映射。
4. 只有当误差和未匹配情况有数据，才把 `CalibrationProfile.analysisVerified` 改为 `true`，
   并在 `calibration_runs` 新建 epoch；否则保持 `intrinsics=null`、`mapping_evidence=GEOMETRY_ONLY`。

## 4. 转屏 display geometry

1. 竖屏、横屏、反向竖屏、反向横屏各切换一次，再切回。
2. 抓 `geometryRevision` / 预览显示尺寸 / `FRAME_BUNDLE` 的 `orientation`、`geometry`。
3. 确认转屏后 `onDisplayChanged` 触发、预览比例不拉伸、没有沿用旧帧的 orientation；
   旧 epoch/旧 geometry 不得命中新会话。

## 5. 证据归档

- 目录：`experiments/a10_2026-12-05_a05_timing_geometry/`
- 至少包含：原始 logcat、`FRAME_TIMING` 采样、四方向/边缘/倾斜图、索引记录、
  SHA-256、分析结果、设备信息、APK hash。
- 台账写“PARTIAL–CONFIRMED”或“CONFIRMED”，必须对应实际完成项；`T05` 全 PASS
  仍要求边缘/多姿态/CPU image 都完成。
