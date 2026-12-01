# A 侧几何合同对齐记录（回答 B/C 的 7 个问题）

> 版本：2026-12-01 / 对应 r12 + A03 代码（`0.3.0-a03` 之后的一次修正）
> 适用：01 产出的 `ImageGeometry` / `LocalFrameBundle` / `CaptureArtifact`
> 结论：以下 7 条作为 **A→B/C 的临时权威口径**；同时建议回写 `11` 的 `ImageGeometry` 字段说明，避免各端各自解释。

---

## Q1 `orientation` 是“转正所需顺时针角度”还是 `defaultDisplay.rotation` 原值？

**答：`orientation` = 把“已解码的像素缓冲区”转到正立（upright）所需的顺时针角度，取值 0/90/180/270。**

- 语义等价于 EXIF Orientation 的 1/6/3/8（0/90/180/270），也等价于 Camera2 `JPEG_ORIENTATION` 的含义。
- **不是** `Display.getRotation()` 的原值。后者另设字段 `display_rotation`，取 `Surface.ROTATION_0/90/180/270` 常量 **0/1/2/3**，只用于溯源，不参与“转正”计算。
- 后摄公式（`displayRotationDegrees` = 常量×90）：
  `orientation = (sensorOrientation - displayRotationDegrees + 360) % 360`
- 前摄公式：
  `orientation = (sensorOrientation + displayRotationDegrees) % 360`
  （镜像另由 `mirrored` 表达，见 Q5。）
- 例子：sensor=90、横屏 `ROTATION_90`（常量 1，deg=90）→ 后摄 orientation=0；竖屏 `ROTATION_0` → orientation=90。
- **禁止**把 `defaultDisplay.rotation` 的角度原值直接写进 `orientation`；差一个符号/方向会整幅转错 90°。

> 实现注意：ARCore `Session.setDisplayGeometry(rotation, w, h)` 的 `rotation` 参数要的是
> `Surface.ROTATION_*` **常量 0..3**，不是 0/90/180/270 角度。这两个概念必须分开命名：
> `displayRotationConstant()` 与 `jpegOrientationDegrees()`。

## Q2 `crop_rect` 的 right/bottom 是开区间还是闭区间？

**答：半开区间 `[left, right) × [top, bottom)`，right/bottom 不含。**

- 与 `android.graphics.Rect`、Camera2 `SCALER_CROP_REGION` / `SENSOR_INFO_ACTIVE_ARRAY_SIZE` 一致。
- 约束：整数像素；`0 <= left < right <= width`，`0 <= top < bottom <= height`；
  宽 = `right - left`，高 = `bottom - top`。
- 例：`{"left":0,"top":0,"right":1920,"bottom":1080}` 表示整幅 1920×1080，不含 (1920,1080)。
- 若 B/C 侧用闭区间（如 OpenCV `Rect` 习惯），必须自行 `-1`，不要假设契约是闭区间。

## Q3 `width/height` 指分析流还是成片？16:9 与 4:3 不同时 canonical 画幅谁定？

**答：`width/height` = 该 `image_id` 所指向的**实际像素缓冲区**尺寸；canonical 画幅由 01 按“成片 FOV”统一确定。**

- `image_id` 就是“这一帧”的身份证：分析 YUV 帧就写 YUV 实际尺寸；成片 JPEG 就写**解码后的 JPEG 像素尺寸**（不是 request 的尺寸，HAL 可能旋转/裁剪）。
- `canonical_width/height` 由 01 在会话/标定层定义，语义是 **最终成片（still JPEG）的视场与画幅**；`canonical_source` 记录来源（如 `STILL_JPEG_4_3`）。
- 16:9 分析流 vs 4:3 成片：分析流比成片更宽，映射到 canonical 时应**居中裁剪左右**，用 `valid_polygon` 标出落在 canonical 内的区域；不允许拉伸成 4:3。
- B/C **不得自行选 canonical**（例如按 preview 16:9 或按屏幕宽高）；只能消费 01 给的 `canonical_*` 和 `mapping_to_canonical`。
- 若本帧没有可用的成片 FOV（例如尚未标定），`canonical_* = null`、`mapping.valid=false`，B/C 必须按“无 canonical”处理，不能拿 preview 顶替。

## Q4 `mapping.kind=ARCORE_RUNTIME` 时 C 拿不到 H，A 能否输出 H 或投影参数？

**答：A 输出投影参数（内参 + 显示旋转 + 镜像 + 有效区域），不承诺给 H。**

`ARCORE_RUNTIME` 的语义是“映射由 ARCore 运行时决定”，在镜头切换、crop、EIS 等情况下**不存在单一可靠 H**；强行给 H 反而会伪造几何。A 在 `mapping` 内提供：

```json
{
  "kind": "ARCORE_RUNTIME",
  "mapping_revision": 1,
  "valid": true,
  "projection": {
    "fx": 1322.84, "fy": 1322.92, "cx": 965.15, "cy": 536.88,
    "ref_width": 1920, "ref_height": 1080,
    "display_rotation": 0,
    "mirrored": false,
    "camera_to_canonical_rotation_deg": 0
  },
  "valid_polygon": [[0.125,0],[0.875,0],[0.875,1],[0.125,1]]
}
```

- C 用针孔投影（K + 旋转/裁剪）把像素点投到 canonical；`valid_polygon` 之外的点标无效，不要外推。
- 只有 `kind=HOMOGRAPHY`（纯裁剪/缩放/平面）才保证 9 元 H；`CALIBRATED_NONLINEAR` 给畸变参数，不给 H。
- 如果 C 的实现只支持 H：对 `ARCORE_RUNTIME` 应**拒绝整帧映射**（`GEOMETRY_UNAVAILABLE`），不能退化成“近似 H”继续当有效。

## Q5 前置摄像头 `mirrored` 会不会置 true？

**答：默认 false；只有像素缓冲区真的被水平翻转时才置 true。**

- Camera2 的 JPEG/YUV **原始缓冲区不因前摄而自动镜像**；自拍预览的镜像通常只发生在 SurfaceTexture/UI 层，不应带进成片。
- `mirrored=true` 的判据：A 在写入前对像素做了水平翻转（或 HAL 明确输出镜像）。此时：
  - 像素坐标满足 `x' = width - 1 - x`；
  - 左右语义（如 `left_eye` / `right_eye` 关键点）会整体互换，C 必须按 `mirrored` 交换，否则左右地标反。
- 同时记录 `mirror_source`：`NONE` / `PREVIEW_ONLY` / `APP_APPLIED` / `HAL`。
- A 当前实现：后摄 `mirrored=false`；前摄在未做像素翻转时同样 `false`，预览镜像不会写入 JPEG。若后续加自拍镜像成片，必须显式置 true 并写 source。

## Q6 `intrinsics.ref_width/ref_height` 与实际 `width/height` 不一致时以谁为准？

**答：`ref_*` 是内参的基准尺寸（K 的定义域），`width/height` 是当前像素缓冲区的实际尺寸；二者都要，按比例换算。**

- 若 `width/height` 与 `ref_*` 只是同比例缩放（含整数取整误差）：
  `fx' = fx * width/ref_width`，`fy' = fy * height/ref_height`，
  `cx' = cx * width/ref_width`，`cy' = cy * height/ref_height`。
- 若宽高比明显不同（例如 16:9 vs 4:3，超出取整容差，建议 >0.5%），**不能再当纯缩放**：
  必须走 `crop_rect` + `mapping_to_canonical`（或标定后的非线性映射）；只有 crop 已知时才可换算。
- 若 `ref_*` 缺失或为 0：内参无效，`valid=false`，C 不得使用。
- 若 `width/height` 缺失：以 `ref_*` 仅为“标定基准”，不能当作当前图像尺寸；应拒绝。
- 不允许“谁大用谁”或“默认相等”；不一致必须显式换算并记录 `scale_x/scale_y`。

## Q7 `canonical` / `valid_polygon` 所在的坐标空间是否已经包含 `mirrored` 的翻转？

**答：不包含。`canonical` 是最终成片 FOV 的“未镜像”归一化坐标空间；`valid_polygon` 也按该空间定义；`mirrored` 是独立开关。**

- `mirrored=false`：消费端直接用 `u,v`。
- `mirrored=true`：消费端做一次 `u' = 1 - u`，`v` 不变。
  - `mapping.valid_polygon` 与顶层 `valid_polygon` 都要翻转；
  - 所有投影点 / 关键点也要翻转；
  - `canonical_width/height` 不变；
  - 水平翻转后多边形顶点顺序会反转；若下游按顺时针使用，需要 reverse。
- **不要 A 侧和 C 侧各翻一次**：`geometry.mirrored` 与 `projection.mirrored` 必须一致；
  不一致时按 `mapping.valid=false` 拒绝，而不是猜一个。
- 样例 `mirrored=false` 且 polygon 左右对称（`0.125..0.875`），所以从样例本身看不出
  是否翻转；建议补一个非对称 polygon 的样例，避免消费端误以为“已经翻过”。
- 像素级镜像的判据仍按 Q5：只有像素缓冲区真的被水平翻转（或 HAL 明确输出镜像）才置
  `mirrored=true`；预览层镜像不算。

---

## 字段口径速查（A 侧承诺）

| 字段 | 定义 | 单位/取值 | 备注 |
|---|---|---|---|
| `width`,`height` | 当前 `image_id` 实际缓冲区尺寸 | px，整数 | JPEG 用解码尺寸；YUV 用逻辑尺寸（不含 stride padding） |
| `orientation` | 转正所需顺时针角度 | 0/90/180/270 | 等价 EXIF 1/6/3/8；不是 display rotation |
| `display_rotation` | 采集时显示旋转常量 | 0/1/2/3 | `Surface.ROTATION_*` 原值，仅溯源 |
| `sensor_orientation` | 相机 sensor 方向 | 0/90/180/270 | 来自 `SENSOR_ORIENTATION` |
| `mirrored` | 像素是否水平翻转 | bool | true 时 C 需交换左右语义 |
| `mirror_source` | 镜像来源 | enum | `NONE/PREVIEW_ONLY/APP_APPLIED/HAL` |
| `crop_rect` | 有效像素区域 | `[left,right)×[top,bottom)` | 半开区间，整数 |
| `intrinsics.ref_width/ref_height` | K 的基准尺寸 | px | 与 width/height 不同时必须缩放 |
| `canonical_width/height` | 成片 FOV 画幅 | px | 由 01 定；B/C 不自行选 |
| `mapping.kind` | 映射类型 | enum | `HOMOGRAPHY` 给 H；`ARCORE_RUNTIME` 给投影参数；`UNAVAILABLE` 拒绝 |
| `mapping.valid` | 映射是否可用 | bool | false 时 B/C 必须拒绝该帧几何 |

## 给 B/C 的调用规则（建议直接写进你们的消费代码）

1. 先读 `mapping.valid`；false → 整帧几何不可用，不要用 preview 或猜测补。
2. `orientation` 只用于“转正显示”，不要拿去和 `display_rotation` 混算。
3. `crop_rect` 按半开区间处理；越界像素丢弃。
4. `kind=ARCORE_RUNTIME` 时用 `projection` 做针孔投影；不要向 A 要 H，也不要自己拟合 H。
5. `mirrored=true` 时坐标与左右语义都要翻转。
6. 内参先按 `ref_* → width/height` 缩放；宽高比不一致且无 crop 时拒绝。

## 当前实现状态

- A03 代码已修正 `setDisplayGeometry` 误用角度的问题（改为 `Surface.ROTATION_*` 常量 0..3），并移除了“NaN 就猜 rotation / 固定 UV 伪装”的逻辑；UV 无效时只报 `GEOMETRY_UNAVAILABLE`。
- 2026-12-01 GT7 已补 T05 四方向标定板：横屏/竖屏/反向竖屏/反向横屏均有 9×6 角点与重投影数据；但只覆盖画面中心，畸变/边缘仍未标定，T05 仍为 **PARTIAL–CONFIRMED**，不能写全 PASS。
- 预览 F04 在 GT7 上复现了 2624×1200 非等比压扁；已改为固定 4:3 预览，方格 dx/dy 从 1.6426 回到 1.0057。证据见 `experiments/a07_2026-12-01_t05_calibration/`。
- `contracts/local_frame_bundle.sample.json` 已按上述口径补充字段示例；Q7 的 mirrored 口径尚未回写 `11` 的字段说明。
