# C↔A 几何契约对齐（2026-11-30，已按 A 的回答收敛）

12/03 更新：A 的 Q7 已确认像素镜像要翻一次横坐标并交换解剖左右。下文保留 11/30 当天记录。当前固定机位样例显式给出裁剪、旋转和 H，仅用于契约回归。离线推理默认输出 `SOURCE_IMAGE_NORM`；为 `infer` 传入 `--frame-bundle` 和匹配的 `--image-id` 才能生成供构图使用的 `P_CANONICAL_NORM`。旧版误标的源图关键点请从源图重跑。

**状态：A 已回答 6 个问题（`docs/A_geometry_contract_qa.md`），本节记录"我方实现是否与之一致"。**
**结论：5 条完全一致或已改好；1 条（`mirrored` 的坐标语义）仍需确认，代码里不猜。**

## 1. A 的六条口径与我方实现对照

| # | A 的口径 | 我方实现 | 状态 |
|---|---|---|---|
| Q1 | `orientation` = 转正所需顺时针角度 0/90/180/270，等价 EXIF 1/6/3/8；`display_rotation` 是 Surface 常量 0..3，仅溯源 | 两套编码并存，`DEGREES_CW` 与 `EXIF` 取值域不相交；`from_contract` 固定 `DEGREES_CW`；`display_rotation` 只保存不参与换算 | ✅ 一致 |
| Q2 | `crop_rect` 半开 `[left,right)×[top,bottom)` | 宽 = `right - left`，即半开；`bounds != HALF_OPEN` 直接报错 | ✅ 一致 |
| Q3 | `width/height` = 当前 image 实际缓冲区；canonical 由 01 定，C 不得自行选；16:9→4:3 走裁剪 + `valid_polygon` | 新增 `canonical_width/height`、`canonical_source`、`valid_polygon` 字段；映射结果落在 `valid_polygon` 外 → 该点判为未观测（不夹取、不外推） | ✅ 已实现 |
| Q4 | `ARCORE_RUNTIME` 不给 H，给 projection；**只支持 H 的消费方应拒绝整帧** | 保存 `projection` 供溯源，但仍抛 `GeometryUnavailable`，不拟合近似 H | ✅ 与 A 的建议一致 |
| Q5 | `mirrored` 默认 false，只有像素真翻转才 true，另有 `mirror_source` | 保存 `mirror_source`；`mirrored=true` 时交换左右地标索引 | ⚠️ 部分，见第 2 节 |
| Q6 | `ref_*` 是 K 基准，`width/height` 是实际像素，按比例缩放；宽高比不一致必须走 crop/mapping | 新增 `Intrinsics.scaled_for()`：同比例缩放；比例差 > 0.5% 抛错；`ref_*` 缺失或 0 视为 K 无效 | ✅ 已实现 |

## 2. 唯一未收敛项：`mirrored` 时坐标要不要翻转

A 的原话有两句：

1. "`mirrored=true` 的判据：A 在写入前对像素做了水平翻转…像素坐标满足 `x' = width - 1 - x`"
2. "左右语义（如 `left_eye` / `right_eye`）会整体互换，C 必须按 `mirrored` 交换"

第 2 条明确要求**语义互换**，已实现并有测试。第 1 条是描述 A 的写盘路径，
**没有明确说 C 在映射到 canonical 时还要不要再把 u 翻回去**。

- 若 canonical 定义在"翻转后的像素空间"（即成片本身就是镜像的）→ C 不需要翻 u；
- 若 canonical 定义在"传感器正像空间"→ C 必须翻。

**当前实现选择"只换语义、不翻坐标"**，并把这条列为待确认，理由：
- 这是 A 明确要求的那一条；
- 猜测翻转会引入一个静默的整幅左右镜像，比"暂时不翻 + 明确记录"危险得多。

**待 A 一句话确认**：`canonical`（及 `valid_polygon`）所在的坐标空间，是否已经包含 `mirrored` 的翻转？
若未包含，我方在 `remap_pose` 里加 `u -> 1-u` 只需一处改动，测试已预留位置。

## 3. 顺带发现：A 的文档与契约样例合到了 `main`，没进 `develop`

- `origin/main` 有 `docs/A_geometry_contract_qa.md` 和**更新后**的 `contracts/local_frame_bundle.sample.json`；
- `origin/develop` 只有**旧版** sample，没有 QA 文档。

这违反仓库 README 的约定（个人功能 → PR → `develop`；`main` 只做稳定发布）。
直接后果是：**`develop` 上的契约样例已经过期**，谁从 develop 拉代码谁看到的是旧字段（没有
`stream_kind` / `canonical_*` / `valid_polygon` / `projection`）。

本分支为继续工作，从 `main` 取了这两个文件（内容原样，未改动一个字），
并在 PR 里说明原因。**建议团队确认**：A 后续统一走 `develop`，或明确 `main` 何时反向同步到 `develop`。

## 4. 测试证据

`algorithms/vision/tests/test_geometry_contract.py`（25 项，直接读 A 的 sample 当 fixture）：

- Q1：`orientation=90` 判为 `DEGREES_CW`；`display_rotation` 不被当角度；`orientation_definition` 非预期值报错；四组度数↔EXIF 等价；
- Q2：`bounds=HALF_OPEN` 校验；`right-left` 为宽；裁区外的点映射为负值（不夹取）；
- Q3：`canonical_*` 与 `valid_polygon` 可读；多边形外的点被置为未观测；
- Q4：sample 为 `ARCORE_RUNTIME` 且 `valid=true` → 仍拒绝整帧；`projection` 字段被保留；
- Q5：`mirror_source` 可读；`mirrored=true` 交换索引、当前不翻坐标（断言写明原因）；
- Q6：同比缩放、4:3 与 16:9 拒绝、`ref_*=0` 拒绝。

全套 **133 项测试通过**。

## 5. 我仍然没有做的事

- 没有改 A 的 QA 文档与相机代码（只取文件，不改内容）；
- 没有实现针孔投影（`ARCORE_RUNTIME`）。要做的话是一个独立任务：K + `camera_to_canonical_rotation_deg`
  + `valid_polygon` 的完整投影链，需要 A 的 `F03` 真机帧才能验，现在做等于凭空实现；
- 没有为了"看起来通过"而放宽任何拒绝逻辑。
