# T05 标定板 / 几何与重投影（GT7，2026-12-01）

## 结论

**T05 = PARTIAL–CONFIRMED。** 四个方向（横屏、竖屏、反向竖屏、反向横屏）都已用同一张
A4 标定板拍到可检测的 still，JPEG 解码尺寸、方向、棋盘角点和平面重投影误差都有数据；
但还没有做“多姿态、覆盖画面边缘”的完整内参/畸变标定，不能据此写全 PASS。

关键数字：

| 方向 | 解码尺寸 | orientation | 检测 | 单应 RMS | 固定 K 的 PnP RMS |
|---|---|---|---|---|---|
| 横屏 | 3840×2880 | 0 | SB 9×6 | 2.315 px | 2.039 px |
| 竖屏 | 2880×3840 | 90 | SB 9×6 | 1.141 px | 1.411 px |
| 反向竖屏 | 2880×3840 | 270 | SB 9×6 | 1.045 px | 1.418 px |
| 反向横屏（重拍） | 3840×2880 | 180 | classic 9×6 | 0.917 px | 1.550 px |
| 反向横屏（预览修复后补拍） | 3840×2880 | 180 | classic 9×6 | 1.008 px | 1.540 px |

- 横屏这张的角点单应最大误差 5.99 px，明显高于另外三张；画面纸面/反光仍不完美，
  所以横屏的 2.315 px 只能作为“可用但偏弱”的证据。
- 固定 K 的 PnP 误差包含未建模的镜头畸变，因此比单应 RMS 大；这是预期现象。
- 四张近正面图**不能**稳定估计畸变：自由 `calibrateCamera` 会得到 fx≈2.5e4～8.4e4 的
  病态结果，不能采用。报告中的 K 来自 CameraCharacteristics，不是这四张图自由标定出来的。

## 标定板与设备

- 标定板：A4 横向，10×7 个方格，9×6 个内角点，单格 **18 mm**，棋盘区 180×126 mm。
- 打印：A4 / 实际大小 100%。第一次打印底部 100 mm 校验尺只有 97 mm（打印机
  fit-to-printable 缩放）；重新打印后实测 **100 mm**，本组照片使用标准板。
- 源文件：`A4标定板_10x7_18mm.pdf`（1 页，MediaBox 595.32×841.92）。
- 设备：realme RMX6688（GT7），Android 16，camera id 0，sensor orientation 90。
- CameraCharacteristics：physical size 8.192×6.144 mm，active array 4096×3072，
  focal length 5.59 mm。
- 由此推导 3840×2880 参考帧：
  `fx = fy = 2620.3125 px`，`cx = 1920`，`cy = 1440`。
  这是**硬件推导 + 主点取 active array 中心**的 K，不是优化后的标定结果；
  `capability_latest.json` 是原始依据。

## 拍摄与索引

所有 capture 都来自 `CAMERA2_ONLY`，`camera_session_epoch=1`，`match=EXACT_TIMESTAMP`，
`delta=0`，`PERSISTED`，`APPENDED`。`t05_index_records.jsonl` 保留了 7 条原始索引记录
（含一条无效首拍、一条反光废片、一条预览修复后补拍）。

| capture | 文件像素 | actual/orientation | ISO | 判定 |
|---|---|---|---|---|
| `4d05231a…` | 3840×2880 | 3840×2880 / 0 | 1063 | 横屏采用 |
| `227b4a6a…` | 2880×3840 | 2880×3840 / 90 | 815 | 竖屏采用 |
| `f4a61ff0…` | 2880×3840 | 2880×3840 / 270 | 815 | 反向竖屏采用 |
| `9a301313…` | 3840×2880 | 3840×2880 / 180 | 620 | 反向横屏重拍采用 |
| `8f1cc0e8…` | 3840×2880 | 3840×2880 / 180 | 973 | 预览修复后补拍，确认 still 未回归 |
| `dc13ef42…` | 3840×2880 | 3840×2880 / 180 | 1032 | **无效首拍**：板面检出 6×9，不是 9×6 |
| `c4d3b311…` | 3840×2880 | 3840×2880 / 0 | 361 | **废片**：反光/第二张棋盘，单应 5.87 px |

### 关于 `dc13ef42…` 的更正

这条记录的**文件像素和索引尺寸都是 3840×2880**，不是竖幅 2880×3840；JPEG SOF 的
ImageWidth/Height 也是 3840/2880。它在反向横屏下拍到了 **6×9** 的棋盘（板面轴向相对
画面转了 90°），而 `9a301313…` 重拍是正常的 9×6。原因尚未隔离：可能是首拍时板/手机
的相对角度、也可能是旋转后的首帧几何；目前只能把它标为 invalid，不能用它证明或否定
反向横屏。不要把这条写成“竖幅 buffer”。

### EXIF 注意

六张 JPEG 的 EXIF Orientation 标签都是 **0**（不是标准枚举 1/3/6/8），但像素缓冲区本身
已经是转正后的方向；索引里的 `jpeg_orientation`（0/90/180/270）才是 App 记录的方向。
下游若依赖 EXIF，需要知道这一点；T05 的几何判断以解码像素 + 索引为准。

## 预览：F04 的真实回归与修复

### 修复前

同一台 GT7、同一位置，App 选择 `2624×1200` 预览流（2.187:1），显示在 2800×1280 的
`SurfaceView` 上。棋盘格在截图里被**纵向压扁**：

- `t05_ready2.jpg`（修复前）：dx 中位数 143.79 px，dy 中位数 87.53 px，
  **dx/dy = 1.6428**；棋盘格应为正方形，实际横向拉长 1.64 倍。
- 原因：Camera2 的 scaler 不会在输出宽高比与 sensor crop 不一致时保持方形像素；
  App 按视口比例选了 2624×1200，但 `SCALER_CROP_REGION` 仍是完整 4:3 active array，
  于是 4:3 画面被压进 2.187:1 的 buffer。`AspectRatioSurfaceView` 只匹配了 View 与
  buffer 的比例，救不了已经发生形变的 buffer。

### 修复

`CaptureController` 改为固定选择 **4:3 预览**（`choosePreviewSize(previewSizes, 4, 3)`），
再由 `AspectRatioSurfaceView` 等比 Fit、留黑。没有改 JPEG 路径，也没有用
`SCALER_CROP_REGION` 去裁预览。

- 修复后预览：`1920×1440`，`t05_preview_fixed.jpg`；
  dx 67.556 px，dy 67.185 px，**dx/dy = 1.0055**，正方形恢复。
- 状态文本：`预览就绪（CAMERA2_ONLY）1920x1440`。
- 横屏 2800×1280 视口下，4:3 预览按高 Fit 成 1707×1280，左右留黑；竖屏
  1280×2800 下按宽 Fit 成 1280×1707，上下留黑。留黑是显示区域，不是裁剪。
- 修复后补拍 `8f1cc0e8…`：3840×2880 / o=180，9×6，单应 1.008 px，说明 still 路径未回归。
- 单元测试新增 `choosePreviewSize_sensor4x3_avoidsAnamorphicStretch`；
  29 个 JVM 测试 0 failures（AssociationPolicy 8、GeometryMath 12、StillCaptureMatcher 9）。
- 新 APK：`app-debug.apk`，1,813,026 B，
  SHA-256 `a10382f2ef3fcca8500a936d9e593826b5524c001d10e3e225555174dbdfd55a`，
  versionCode 7 / versionName `0.3.1-a03`。

> 构建环境注意：项目路径含中文时，Gradle `testDebugUnitTest` 的 test worker 会出现
> `ClassNotFoundException`（类实际已编译，手动 JUnit 可加载）。用 `subst X: <repo>` 把
> 仓库映射成 ASCII 路径后，测试正常通过。这不是 App 代码失败；T08 的干净构建也应
> 优先使用 ASCII 路径，避免把环境问题误判成测试失败。

## 重投影与“完整标定”的边界

### 单应拟合（每张图独立）

每张图用 9×6 内角点拟合一个 3×3 单应，再算角点重投影 RMS。这个指标只说明
“这一张平面图的角点拟合得好不好”，不含镜头畸变模型，也不等于相机内参标定。

### 固定 K 的 PnP

用上面的硬件 K，对每张图做 `solvePnP`（IPPE + LM refine），得到每张的平面位姿
和重投影 RMS。结果 1.411–2.039 px；横屏最弱（2.039 px，max 3.221 px），
与横屏那张纸面/反光的单应 2.315 px 一致。

### 固定 K + k1/k2 的联合估计

四张图联合，固定 fx/fy/cx/cy，只估 k1/k2：
整体 RMS **1.50 px**，k1=0.0591，k2=-0.1617；逐张 1.257–1.915 px。
但四张都是近正面、且只覆盖画面中心区域，k1/k2 的外推不可信，不能拿这组系数去
矫正画面边缘。**因此 T05 仍不是全画幅标定通过。**

## 复现

```powershell
python experiments/a07_2026-12-01_t05_calibration/analyze_t05.py
```

脚本会读取本目录的原始 JPEG，输出 `t05_results.json` 和 `overlay_*.jpg`。
依赖：Python 3 + OpenCV（`cv2`）+ NumPy。脚本使用 `np.fromfile` + `cv2.imdecode`，
兼容中文路径。

## 证据清单

- `4d05231a…jpg`、`227b4a6a…jpg`、`f4a61ff0…jpg`、`9a301313…jpg`：四个方向采用图。
- `8f1cc0e8…jpg`：预览修复后补拍。
- `dc13ef42…jpg`：反向横屏无效首拍（6×9）。
- `c4d3b311…jpg`：横屏反光废片。
- `overlay_*.jpg`：角点/检测标注。
- `t05_results.json`：机器可读结果（尺寸、角点、单应、PnP、K、畸变、预览比例）。
- `t05_index_records.jsonl`：设备端索引原始记录。
- `capability_latest.json`：CameraCharacteristics 原始导出。
- `t05_ready2.jpg` / `t05_preview_fixed.jpg`：修复前/后预览截图。- `t05_ui_landscape.xml`、`t05_after2.xml`、`t05_after_portrait.xml`、`t05_preview_fixed.xml`：
  UI 状态与保存记录。
- `A4标定板_10x7_18mm.pdf`：实际打印源文件。
- `sha256sums.txt`：本目录 JPEG 的 SHA-256。

## 仍未完成 / 不能写成 PASS 的点

1. 没有多姿态（左/右/上/下倾斜）和画面边缘覆盖，畸变系数约束弱。
2. 每个方向只有一张采用图；横屏仍是 2.0 px 级，纸面不够平。
3. `dc13ef42…` 的 6×9 首拍原因未隔离；不能排除旋转后的首帧几何问题。
4. 本组是 `CAMERA2_ONLY`，没有 CPU image 的尺寸/映射证据。
5. EXIF Orientation 标签为 0，不是标准值；下游若只读 EXIF 会缺方向信息。
