# C↔A 几何契约对齐（2026-11-30）

**背景**：A 的相机模块（`A02`/`A03`，PR #6/#7）合入 `develop` 后，我用 A 的真实契约样例
`contracts/local_frame_bundle.sample.json` 对照我方 `algorithms/vision/geometry.py` 的假设，
发现 **3 处不一致**。若不处理，W3 端侧联调时视觉侧会拿不到可用坐标。

**结论**：已在 C 侧兼容两种写法，并把 A 的 sample 直接用作测试 fixture（`test_geometry_contract.py`）。

## 1. 三处不一致

| # | 项目 | A 侧实际 | C 侧原假设 | 后果 |
|---|---|---|---|---|
| 1 | `orientation` | `90`（顺时针度数 0/90/180/270） | EXIF 编码 1–8 | 90 会被判为非法，**所有竖屏帧直接拒绝** |
| 2 | `crop_rect` | `{left, top, right, bottom}`（像素边界） | `(x, y, w, h)` 元组 | 解析失败或静默算错 |
| 3 | `mapping_to_canonical` | `{kind: UNAVAILABLE, valid: false}` 常态化出现 | 视为"映射不可用，必须拒绝" | **所有满幅帧都不可用**，等于把正常帧判死 |

## 2. 处理

### 2.1 orientation：两套编码共存，显式区分来源

- 新增 `resolve_orientation(value, kind)`，`kind` 取 `"EXIF"`（1–8）/ `"DEGREES_CW"`（0/90/180/270）/ `"AUTO"`；
- 两个取值域**不相交**（1–8 vs 0/90/180/270），`AUTO` 可无歧义判定；
- `ImageGeometryLike.from_contract()` 按 A 的契约固定用 `DEGREES_CW`；
- 等价性已验证：`90 ≡ EXIF 6`、`270 ≡ EXIF 8`、`180 ≡ EXIF 3`、`0 ≡ EXIF 1`。

### 2.2 crop_rect：对象与元组都接受

`{"left","top","right","bottom"}` 与 `(x, y, w, h)` 都解析到同一内部表示；
`right - left <= 0` 或 `bottom - top <= 0` 一律拒绝，不做兜底。

### 2.3 mapping_to_canonical：区分"没有映射"与"映射不可数值化"

这是本次唯一改变**行为语义**的地方，需要 B/D 复核：

| kind | 处理 | 理由 |
|---|---|---|
| `UNAVAILABLE`（含缺省） | **恒等**，不报错 | 11 号把该字段标为可选；A 侧满幅帧都是它。当成错误会让正常帧不可用 |
| `HOMOGRAPHY` | 必须 9 个有限系数，否则拒绝 | 有数值形式就精确应用 |
| `ARCORE_RUNTIME` / `CALIBRATED_NONLINEAR` | **拒绝** | 映射存在但 C 侧拿不到数值形式，猜坐标比报错更危险 |

## 3. 仍需 A 确认的 6 个问题

1. **`orientation` 语义**：是"把图像转正所需的顺时针角度"，还是 Camera2 的 `SENSOR_ORIENTATION`/`defaultDisplay.rotation` 原值？两者差一个符号方向，弄反了整幅图会转错 90°。
   （A02 探针文档写"用真实 `defaultDisplay.rotation` 计算，横屏 0、竖屏 90"，当前按"转正角度"实现。）
2. **`crop_rect` 边界**：`right`/`bottom` 是开区间还是闭区间？当前按**右开、下开**处理。
3. **`width/height` 指哪一路**：分析流（`YUV_420_888`，1920×1080）还是成片？两者比例不同（16:9 vs 4:3）时，canonical 目标画幅由谁定？
4. **非线性映射**：`kind=ARCORE_RUNTIME` 时 C 侧拿不到 H —— 需要 A 输出 `H`，或提供 `intrinsics + 重投影参数`，否则视觉侧只能拒绝映射整帧。
5. **前置摄像头**：`mirrored` 是否会被置 `true`？当前 sample 恒 `false`；一旦为 true，Pose2D 的左右索引会整体互换（这条已实现并有测试）。
6. **`intrinsics.ref_width/ref_height`** 与实际 `width/height` 不一致时，以哪个为基准缩放内参？

这 6 条我列成待办，W3 之前必须闭环。

## 4. 测试证据

`algorithms/vision/tests/test_geometry_contract.py`（18 项，直接读 A 的 sample 文件）：

- sample 能被 `from_contract()` 解析，`orientation=90` 判为 `DEGREES_CW`；
- 满幅 `crop_rect` 对象解析后 `(0.25,0.75) → (0.25,0.25)`（90° 顺时针）；
- `UNAVAILABLE` 恒等；`ARCORE_RUNTIME` / `CALIBRATED_NONLINEAR` 拒绝；
- 度数 ↔ EXIF 四组等价；显式声明错误编码种类时报错（不猜）；
- 90° 旋转**不是**镜像，不得交换左右地标索引；
- `to_contract()` 往返保持形状与坐标一致。

全套 112 项测试通过。

## 5. 我没有改什么

- 没有改 A 的 `contracts/local_frame_bundle.sample.json`（那是 A 的契约文件，改它属于越界）；
- 没有新增平行协议：字段名、语义仍以 11 号为准，C 侧只做**适配层**；
- 没有放宽任何"未知不猜"的规则：所有不确定处仍然抛 `GeometryUnavailable`。
