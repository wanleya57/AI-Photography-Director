# A02：ARCore SharedCamera 探针

> 状态：**A02 完成（真机 PASS）**。ARCore 1.57 下 SharedCamera + 3840×2880 JPEG：50 张烟测、物理旋转、遮挡 tracking 恢复、10 分钟长跑、UV/时间关联全部通过。
> 依据：`01` 第 2/3 节、`13` PoC-01、`11` CapabilityProfile/FrameTiming
> APK：`out/app-debug-a02-complete.apk`，sha256 `35d0d9ca…824096cb`，versionName `0.2.3-a02`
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

### 2.1 预览 UV NaN 的根因与修复（已解决）

现象：`transformCoordinates2d` / `transformDisplayUvCoords` 在本机返回全 NaN，纹理采样被 clamp 到边缘，预览黑/暗。

定位：

| 观察 | 含义 |
|---|---|
| `imageIntrinsics = 640×480, fx≈441`，`textureIntrinsics = 1920×1080, fx≈1323` | 内参有效，不是缺数据 |
| `setDisplayGeometry(90, 2800, 1280)` → NaN | 不是宽高问题 |
| `setDisplayGeometry(0, 2800, 1280)` → **UV 有限**，且 `hasDisplayGeometryChanged=true` | **本机 ARCore 需要的 rotation 是 0** |
| `WindowManager.defaultDisplay.rotation = 90` | 该 ROM 的 display rotation 与 ARCore 期望不一致 |

结论：这台 realme 的窗口是横屏（2800×1280），但 ARCore 的 shared-camera 组合要求 display rotation 传 **0**；传 90/270 时变换矩阵退化，输出 NaN。

修复（`ArSharedCameraController`）：启动/尺寸变化后按 `[0, 90, 270, 180]` 依次尝试 `setDisplayGeometry`，用 `BackgroundRenderer.lastUvValid` 判断是否得到有限 UV；第一个有效的锁定，全部无效才回退固定 UV。这样不依赖具体 ROM 的 `defaultDisplay.rotation`。

验证：`ar_diag.txt` 显示 `rot=0 … uv=tf`，截图与同场景 still 方向一致；随后 5 张连拍 5/5 成功。

### 2.2 旋转恢复与 AR frame ↔ still 时间关联（2026-11-28 补）

**旋转**：用 debug 参数强制 Activity 朝向（`--es orient portrait|landscape`），验证 `onSurfaceChanged` 后的重建：

| 场景 | view | 锁定 rotation | UV |
|---|---|---|---|
| landscape | 2800×1280 | 0 | tf |
| portrait | 1280×2800 | 0 | tf |
| 往返切换 | 每次重建 | 重新探测 | tf |

- JPEG EXIF orientation 单独用**真实** `defaultDisplay.rotation` 计算（横屏 0、竖屏 90），不能用 ARCore 探测出的 rotation；
- 物理旋转在 §2.3 补做（横↔竖两次，PASS）。

**时间关联**：GL 线程保留最近 90 帧 `(androidCameraTimestamp, frame.timestamp)`；still 完成后按 `SENSOR_TIMESTAMP` 找最近的 AR frame，写入：

`ar_android_camera_ts_ns`、`ar_frame_ts_ns`、`still_minus_ar_camera_ts_ns`、`ar_frame_age_ns`、`ar_association=APPROXIMATE`、`ar_association_valid`（|Δ|≤40ms）。

结果：8/8 有效，`still − AR frame = ±33.34 ms`（正好 30fps 帧间隔），横竖屏都覆盖。详见 `out/a02_rotation_assoc/rotation_assoc_report.md`。

### 2.3 物理旋转、遮挡恢复与 10 分钟长跑（2026-11-29 补）

**物理旋转**：用户手动横↔竖两次，`ar_events.log` 记录 `SURFACE 1280x2800 ↔ 2800x1280`，每次 `TRACKING PAUSED → TRACKING`（约 3–5s），恢复后 `rot=0/uv=tf`，拍照正常。见 `out/a02_physical/`。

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
- [x] 窗口方向变化后的旋转恢复（landscape↔portrait 自动重探测）
- [x] 物理旋转手机（横↔竖两次，PAUSED→TRACKING，见 §2.3）
- [x] 遮挡导致 tracking 丢失并恢复（约 11.4s，见 §2.3）
- [x] 修复预览 UV NaN（自动探测 display rotation，本机锁定 0）
- [x] 10 分钟长跑：温升 27.5→32.3°C、PSS 稳定、`maxInflight=1`、无错误（见 §2.3）

## 5. 已知的框架风险（部分已被真机推翻）

1. ~~`session.capture()` 与 ARCore 的兼容性~~：**已确认可用**。
2. ~~高分辨率 JPEG + SharedCamera~~：**已确认可用**（3840×2880，50 张）。
3. ~~预览 UV NaN~~：**已修复**（display rotation 自动探测；根因是该 ROM 的 `defaultDisplay.rotation` 与 ARCore 期望不一致）。
4. **app surface 持续出图新发现**：`setAppSurfaces(JPEG)` 会让 ARCore 以约 30fps 持续送帧（10 分钟约 1.9 万张），即使不拍照。
   已用 `acquireLatestImage` + `image.timestamp` 匹配缓解；Beta 需评估编码/发热成本，或改为拍照时重建会话 / handoff。
5. **线程模型**：`resume()`/`update()` 在 GL 线程，`pause()`/`close()` 在 UI/相机线程；10 分钟未见异常。

## 6. 复现

```bash
bash 04_端侧实现/tools/build_debug.sh
bash 04_端侧实现/tools/install_debug.sh
# 桌面点「AR 探测」
```
