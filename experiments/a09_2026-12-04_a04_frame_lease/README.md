# A04 · FrameBundle 与 ImageLease（2026-12-04）

## 结论

A04 的运行时合同已落地，并在 GT7 上采到真实分析帧与 lease 对账：

- **代码/JVM：CONFIRMED**。14 个测试类、98 个测试、0 失败；新增 `FrameBundleTest`、`ImageLeaseTest`。
- **GT7 真机分析帧：CONFIRMED**。两个前后台会话各采到 3 条 `FRAME_BUNDLE`，会话/epoch 明确更新。
- **退出/切后台 lease 对账：CONFIRMED**。两次 close 均为 `active=0`，无泄漏。
- **A04 整体仍按 PARTIAL–CONFIRMED 记录**：真机慢消费者/异常消费者未单独注入；这两项目前只有 JVM 覆盖。A05 的真实标定也未开始。

> 本目录不证明 T05 全画幅标定、CPU image 映射或姿态成功路径。`calibration_epoch=cal-session-N` 是 A04 的会话级占位，A05 必须替换为真实 calibration epoch；当前 `mapping=HOMOGRAPHY:true` 仍沿用既有 identity 合同，不是新标定结果。

## 实现

- `capture/FrameBundle.kt`
  - `FrameBundle`：`frame_id`、`device_session_id`、`camera_session_epoch_id`、`calibration_epoch_id`、`ar_session_epoch_id`、`capture_mode`、`observation_purpose/request_id`、`FrameTiming`、`FrameGeometry`、`associations`、`quality`、`tracking_state`。
  - `FrameTiming` 明确 analysis `Image.timestamp` 是 image time，不伪造成 `SENSOR_EXPOSURE_TIME`。
  - `FrameBundle` 不含 `ImageLease` 字段；lease 只在本机单独传递，不进入 JSON/网络。
- `capture/ImageLease.kt`
  - 引用计数 lease：`acquire` / `retain` / `close`，最后一个引用释放时才归还 analysis slot。
  - `ImageLeaseTracker`：acquire/release、active、high water 对账。
  - `ImageLeaseGate`：普通分析 latest-only；退出/切后台 `stopAccepting()` 会释放当前在途初始 lease，消费端重复 close 幂等。
- `CaptureController`：分析帧改为 `FrameBundle + ImageLease`，不再传裸 `releaseSlot`；前 3 帧输出 `FRAME_BUNDLE` 日志，close 输出 `ANALYSIS_LEASE_STATS`。
- `MainActivity` / `OnDevicePoseObserver`：C 消费路径改为 bundle + lease，推理 `finally` 关闭 lease。

## JVM 测试

命令：

```powershell
$env:JAVA_HOME="D:\Program Files (x86)\Microsoft Visual Studio\Shared\Android\openjdk\jdk-21.0.8"
$env:ANDROID_HOME="D:\Program Files (x86)\Microsoft Visual Studio\Shared\Android\android-sdk"
$env:ANDROID_SDK_ROOT=$env:ANDROID_HOME
C:\Users\Lenovo\tools\gradle-8.11.1\bin\gradle.bat `
  -p X:\android :app:testDebugUnitTest :app:assembleDebug --console=plain
```

结果：`classes=14 tests=98 failures=0`。新增用例覆盖：

- bundle 身份/时序/几何/association 字段；
- bundle 不含 lease 字段、日志不含 lease/byte；
- 单 lease 幂等 close；
- retain 后最后一个引用才归还 slot；
- 慢消费者时第二帧被 latest-only 拒绝；
- 消费异常时 finally 释放；
- 200 次连续 acquire/release 不泄漏、high water 保持 1；
- gate 关闭时释放当前在途 lease，之后拒绝新 lease。

## GT7 真机结果

设备：realme RMX6688 / Android 16 / SDK 36 / serial `3B1F5LE9ZUZ6VHKY`。

APK：47,341,942 B，SHA-256 `9bc9f3bd3a81d4f40b65b2e8b5aac8b45b8a0e3da5a1543b411e0b3093186b2a`，`versionCode=7` / `0.3.1-a03`。

两个前后台会话：

| 会话 | camera epoch | device_session | 采样帧 | close 对账 |
|---|---|---|---|---|
| 1 | `cam-0-epoch-1` | `ds-ffe827aa...` | `f-cam-0-epoch-1-1..3` | `acquired=38 released=38 active=0 high_water=1 dropped=0` |
| 2 | `cam-0-epoch-2` | `ds-f02f070a...` | `f-cam-0-epoch-2-1..3` | `acquired=50 released=50 active=0 high_water=1 dropped=0` |

真实帧字段（原始日志见 `logcat_final_front_back.txt`，结构化副本见 `frame_bundles.jsonl`）：

- `capture_mode=CAMERA2_ONLY`，`purpose=ANALYSIS`，`request=null`；
- `geometry=640x480`，`orientation=0`，`mirrored=false`；
- `clock=android_elapsed_realtime`，`mapping=HOMOGRAPHY:true`；
- 每次前后台重开都产生新的 `device_session` 和递增 `camera_epoch`，旧帧不会跨会话复用。

## 文件

- `logcat_final_front_back.txt`：最终 APK 的两次前后台运行原始 logcat（仅 `CaptureController` tag）。
- `frame_bundles.jsonl`：从上述日志解析出的 6 条真实帧记录。
- `logcat_capture_controller.txt`：单次启动的早期采样（3 帧 + close）。
- `logcat_front_back_cycles.txt`：修复前的前后台记录，保留作对比（close 时 `active=1`，已被 `stopAccepting()` 修复）。
- `a04_launch.png` / `a04_launch.xml`：GT7 启动界面，显示 `预览+分析就绪 1920x1440 / YUV 640x480`。
- `device_info.txt`：设备、系统、版本信息。
- `TEST-FrameBundleTest.xml` / `TEST-ImageLeaseTest.xml`：JUnit 结果。

## 复现

```powershell
# 安装
adb -s 3B1F5LE9ZUZ6VHKY install -r X:\android\app\build\outputs\apk\debug\app-debug.apk

# 过滤 A04 日志
adb -s 3B1F5LE9ZUZ6VHKY logcat -c
adb -s 3B1F5LE9ZUZ6VHKY logcat -v time -s CaptureController:I
```

启动 `com.dafeiyu.photodirector/.MainActivity`，等 2 秒，按 Home；再次启动，等 2 秒，再按 Home。日志应出现每个会话前 3 条 `FRAME_BUNDLE` 和一条 `ANALYSIS_LEASE_STATS close ... active=0`。

## 仍未覆盖

- 真机慢消费者/异常消费者的单独注入；目前只有 JVM lease 测试。
- A05 的真实 calibration epoch、preview/JPEG/CPU image 坐标映射；当前 `cal-session-N` 只是占位。
- T05 边缘/多姿态、CPU image 映射，T07 整盘满/rename，T08 第二台电脑，GT5 E0–E6。
