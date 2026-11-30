# A02：ARCore SharedCamera 探针

> 状态：**A02 核心能力真机 PASS；F03 旋转修正已复测（部分）**。SharedCamera + 3840×2880 JPEG 的 50 张烟测、遮挡恢复、10 分钟长跑已通过；2026-11-30 修正 `setDisplayGeometry` 的常量为 0..3 后，横屏/反向横屏 UV 均有限、预览方向正确；物理竖屏/反向竖屏可视复测仍待补。见 `out/a03/rotation_fix/rotation_fix_report.md`。
> 依据：`01` 第 2/3 节、`13` PoC-01、`11` CapabilityProfile/FrameTiming
> APK：`out/app-debug-a03.apk`（`0.3.0-a03`，A03 之后另有一次旋转修正，未重新打包）
> 真机证据：`out/a02_runtime/`、`out/a02_ar_smoke50/`、`out/a02_rotation_assoc/`、`out/a02_physical/`、`out/a02_longrun/`

---

## 1. 已实现的内容

| 文件 | 作用 |
|---|---|
| `ar/ArAvailability.kt` | `ArCoreApk.checkAvailability` + `requestInstall`，结果分 Installed / InstallRequested / Unsupported，不阻塞 CAMERA2_ONLY |
| `ar/ArSharedCameraController.kt` | 唯一持有 `Session` + `SharedCamera` + `CameraDevice`；选择 CameraConfig（`DO_NOT_USE` depth、30fps）、`DepthMode.DISABLED`；创建 JPEG `ImageReader`，`setAppSurfaces`，用 ARCore 包装回调开相机；GL 线程 `update()`；still 走 `TEMPLATE_STILL_CAPTURE` + `session.capture` |
| `ar/BackgroundRenderer.kt` | 最小 OES 背景渲染（全屏 quad + `transformCoordinates2d`），只用于确认预览/跟踪活着 |
| `ar/ArProbeActivity.kt` | 探针 UI：GLSurfaceView + 状态 + 拍照/返回 |
| `MainActivity` | 新增「AR 探测」入口 |
| `AndroidManifest.xml` | `android.hardware.camera.ar` required=false、`com.google.ar.core = optional`、INTERNET |
| `app/build.gradle.kts` | `com.google.ar:core:1.51.0`（pin），`android.useAndroidX=true` |

### 关键流程（与官方 shared-camera 指南一致）

```text
Session(context, {SHARED_CAMERA})
  → configure(Config: depthMode=DISABLED, focus=AUTO)
  → cameraConfig = max(textureSize) with DepthSensorUsage.DO_NOT_USE, 30fps
  → jpegReader = ImageReader.newInstance(≤12MP, JPEG, 2)
  → sharedCamera.setAppSurfaces(cameraId, [jpegReader.surface])
  → CameraManager.openCamera(cameraId,
        sharedCamera.createARDeviceStateCallback(...))
  → onOpened: createCaptureSession(
        sharedCamera.arCoreSurfaces + [jpegReader.surface],
        sharedCamera.createARSessionStateCallback(...))
  → onConfigured: setRepeatingRequest(TEMPLATE_RECORD, AR surfaces)
  → GL onDrawFrame: session.update()  (ARCore 接管重复请求)
  → still: session.capture(TEMPLATE_STILL_CAPTURE + JPEG surface)
```

### 与规范对齐的约束

- P0 固定 `DepthMode.DISABLED`，不创建第二路 YUV/视频 surface；
- 每次 `capture_id` 唯一，`CaptureResult` 按 request tag 关联，3.5s 无结果标 `UNKNOWN_OUTCOME`，不自动重拍；
- JPEG 落盘复用 `StillWriter`（临时文件 → 原子改名 → SHA-256 → `index.jsonl`）；
- ARCore 不可用时只显示原因，不崩溃、不影响 CAMERA2_ONLY。

---

## 2. 真机现状（2026-11-28，ARCore 更新后）

| 项 | 结果 |
|---|---|
| 设备 | realme GT7（RMX6688），Android 16 |
| `com.google.ar.core` | **1.57.262640093**（更新后可用） |
| `checkAvailability` | **SUPPORTED_INSTALLED** |
| SharedCamera 会话 | **PASS**：AR surfaces + 1 个 JPEG surface（3840×2880） |
| AR tracking | **PASS**：TRACKING，约 30 fps |
| SharedCamera still | **PASS**：短时 16 张 + **连续 50 张烟测**，3840×2880，全部唯一 |
| 前后台恢复 | **PASS**：Home → 回 App → 再进 AR，继续拍照（50 张烟测第 20→21 张） |
| 预览 UV | **已修复**：自动探测 display rotation（本机锁定 0），`transformCoordinates2d` 返回有限 UV，预览与成片方向一致 |
| 证据 | `out/a02_runtime/`（验收记录）、`out/a02_ar_smoke50/烟测报告.md`（50 张烟测） |

**结论：A02 的核心问题「SharedCamera + 高分辨率 JPEG 能否共存」在这台机器上答案是能**：50 张连续、8.2 分钟、无 session 失败、无丢图。预览 UV 已修复；剩余是旋转与 AR frame 时间关联。

### 2.1 预览 UV NaN 的根因与修复（2026-11-30 更正）

现象：`transformCoordinates2d` / `transformDisplayUvCoords` 在本机返回全 NaN，纹理采样被 clamp 到边缘，预览黑/暗。

**根因（已更正）**：`Session.setDisplayGeometry(rotation, w, h)` 的 `rotation` 参数要求 `Surface.ROTATION_*` **常量 0/1/2/3**，不是 0/90/180/270 角度。此前把 90°/270° 直接传进去，属于 API 误用，导致变换矩阵退化；传 0 恰好是合法常量才碰巧得到有限 UV。**这不是 ROM 的 display rotation 异常**，此前 §2.1 的 ROM 结论作废。

修复（`ArSharedCameraController`）：

- `displayRotationConstant()` 返回 `wm.defaultDisplay.rotation`（0..3），直接传给 `setDisplayGeometry`；
- JPEG EXIF 的 `orientation` 另用 `physicalDisplayRotationDegrees() = constant*90` 计算，两者分开命名；
- 删除“按 [0,90,270,180] 猜 rotation / 固定 UV 兜底”的逻辑；`transformCoordinates2d` 结果必须全部 `isFinite()`，否则只报 `GEOMETRY_UNAVAILABLE`、不绘制 overlay。

状态（2026-11-30 复测）：正常横屏 `const=1`、反向横屏 `const=3`、竖屏事件 `const=0` 均得到有限 UV；横屏截图正立、反向横屏截图上下颠倒（符合窗口方向），修复后 SharedCamera 成片 3840×2880、`orientation=0`。物理竖屏与反向竖屏的可视截图仍 **NOT_RUN**，见 `out/a03/rotation_fix/rotation_fix_report.md`。此前 `rot=0 … uv=tf` 的证据按新口径作废。

### 2.2 旋转恢复与 AR frame ↔ still 时间关联（2026-11-28 补）

**旋转**：早期“强制朝向 + 自动锁定 rotation=0”的测试基于错误的角度传参，**结论作废**。2026-11-30 已改为传 `Surface.ROTATION_*` 常量，横/竖/反向横屏的几何复测当前 **NOT_RUN**（设备断开）。

- JPEG EXIF `orientation` 用真实 `defaultDisplay.rotation` 的度数单独计算，与 ARCore 的 rotation 常量分开命名，不能混用；
- 物理旋转（§2.3）只证明生命周期能恢复，不证明几何/标定通过。

**时间关联**：GL 线程保留最近 90 帧 `(androidCameraTimestamp, frame.timestamp)`；still 完成后按 `SENSOR_TIMESTAMP` 找最近的 AR frame，写入：

`ar_android_camera_ts_ns`、`ar_frame_ts_ns`、`still_minus_ar_camera_ts_ns`、`ar_frame_age_ns`、`ar_association=APPROXIMATE`、`ar_association_valid`（|Δ|≤40ms）。

结果：8/8 有效，`still − AR frame = ±33.34 ms`（正好 30fps 帧间隔），横竖屏都覆盖。详见 `out/a02_rotation_assoc/rotation_assoc_report.md`。

### 2.3 物理旋转、遮挡恢复与 10 分钟长跑（2026-11-29 补）

**物理旋转**：用户手动横↔竖两次，`ar_events.log` 记录 `SURFACE 1280x2800 ↔ 2800x1280`，每次 `TRACKING PAUSED → TRACKING`（约 3–5s），拍照正常。该测试只证明生命周期恢复；当时的 `rot=0/uv=tf` 基于错误的角度传参，不能作为几何通过证据。见 `out/a02_physical/`。

**遮挡 tracking**：手掌遮住后摄 10 秒，`PAUSED` 持续约 11.4s 后自动 `TRACKING`，无 crash、无 session 关闭，恢复后拍照成功。

**10 分钟长跑**（不拍照）：温度 27.5→32.3°C，thermal status 全程 0，PSS 稳定 322–326MB，`maxInflight=1`，无 `FATAL/CAMERA_ERROR/ImageReader 失败`。见 `out/a02_longrun/`。

**新发现（必须写进 Beta 风险）**：`sharedCamera.setAppSurfaces(..., JPEG)` 后，ARCore 会把 app surface 纳入自己的重复请求，**不按快门也在以约 30fps 编码/回调 JPEG**（10 分钟 `images≈1.9 万`）。当前缓解：

- `acquireLatestImage()` 丢旧帧，避免队列积压；
- still 用 `image.timestamp == CaptureResult.SENSOR_TIMESTAMP` 精确匹配，避免把预览帧当成成片。

后续可选：拍照时会话重建（加 JPEG surface）或 A03 的 handoff（暂停 AR → Camera2 still），以降低常态编码开销。

---

## 3. 设备建议

当前这台已能跑 AR；但 `01` 要求至少 2 台演示机，建议再借一台 ARCore 认证机，用于对比 stream 上限与 OEM 差异。这台 GT7 保留作为主演示机。

---

## 4. 待验证清单（PoC-01）

- [x] `checkAvailability = SUPPORTED_INSTALLED`，AR 探针进入 tracking
- [x] SharedCamera 会话建立成功：AR surfaces + 1 个 JPEG surface，短时稳定
- [x] `captureSession.capture()` 在 ARCore active 时被接受（16 张成功）
- [x] 高分辨率 JPEG（3840×2880）组合可用
- [x] 前后台恢复（Home → 重进 AR）
- [x] 50 张 AR 连续烟测：489s、50/50、无失败（`out/a02_ar_smoke50/烟测报告.md`）
- [x] `sensor_timestamp` 与 AR frame 时间关联落盘（nearest frame，±33.3ms，8/8 有效）
- [x] 窗口方向变化后的旋转恢复（生命周期层面）
- [x] 物理旋转手机（横↔竖两次，PAUSED→TRACKING，见 §2.3）
- [x] 遮挡导致 tracking 丢失并恢复（约 11.4s，见 §2.3）
- [x] 预览 UV 修正：横屏/反向横屏/竖屏事件均有限 UV；物理竖屏与反向竖屏可视截图待补（§2.1）
- [x] 10 分钟长跑：温升 27.5→32.3°C、PSS 稳定、`maxInflight=1`、无错误（见 §2.3）

## 5. 已知的框架风险（部分已被真机推翻）

1. ~~`session.capture()` 与 ARCore 的兼容性~~：**已确认可用**。
2. ~~高分辨率 JPEG + SharedCamera~~：**已确认可用**（3840×2880，50 张）。
3. **预览 UV**：此前把角度当 `Surface.ROTATION_*` 常量传给 `setDisplayGeometry`，是 API 误用；2026-11-30 已修正并移除固定 UV 兜底，真机复测待做（§2.1）。
4. **app surface 持续出图新发现**：`setAppSurfaces(JPEG)` 会让 ARCore 以约 30fps 持续送帧（10 分钟约 1.9 万张），即使不拍照。
   已用 `acquireLatestImage` + `image.timestamp` 匹配缓解；Beta 需评估编码/发热成本，或改为拍照时重建会话 / handoff。
5. **线程模型**：`resume()`/`update()` 在 GL 线程，`pause()`/`close()` 在 UI/相机线程；10 分钟未见异常。

## 6. 复现

```bash
bash 04_端侧实现/tools/build_debug.sh
bash 04_端侧实现/tools/install_debug.sh
# 桌面点「AR 探测」
```
