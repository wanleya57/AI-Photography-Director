# 云端预览输入/输出契约（C → D）

> 依据：[cloud-preview.md](../../development/mvp-2027-01-15/cloud-preview.md)、[C-vision.md](../../development/mvp-2027-01-15/C-vision.md)
> 代码：`algorithms/vision/cloud_preview.py`；测试：`algorithms/vision/tests/test_cloud_preview.py`
> 状态：**契约已定，链路未跑**。本文所有数字都是试点目标，不是实测。

## 职责边界

| 谁 | 负责 |
|---|---|
| C | 图像与姿势质量：模板、控制图、外观保持/姿势/光影/比例/背景的判定口径、验收统计 |
| D | 云端任务、队列、凭据、App 接线、超时与重试 |
| A | 本人全身照、现场空景快照 |
| B | 同一坐标语义下的目标框与模板引用 |

C 不实现任务队列、不存模型凭据、不写 App 逻辑。本模块只做**校验与判定**。

## 请求（C/D 共同约定）

必填字段与版本语义：

| 字段 | 含义 | 约束 |
|---|---|---|
| `request_id` | 唯一请求 | 非空 |
| `session_id` | 会话 | 非空 |
| `request_revision` | 改选序号 | ≥ 1，**每次改选递增** |
| `appearance_asset_id` | 授权的本人全身照 | 服务端校验归属与有效期 |
| `scene_asset_id` | 同机位现场快照 | 机位变化必须换新 |
| `camera_revision` | 机位/裁切/曝光版本 | 变化即新请求 |
| `target_box` | 目标框（P_CANONICAL_NORM，左上原点） | 0≤x0<x1≤1、面积≥0.01 |
| `pose_template_id` + `pose_template_version` | 姿势模板 | 必须是 `half_body_front_relaxed` / `half_body_slight_turn` @ v1 |
| `control_image_asset_id` | C 渲染的 OpenPose-18 控制图 | 与模板版本一一对应 |

`input_versions` 是上述资源与版本的指纹，**结果必须原样回带**。

## 结果

| 字段 | 说明 |
|---|---|
| `status` | `QUEUED / RUNNING / SUCCEEDED / FAILED / TIMEOUT / CANCELLED` |
| `model_id` + `weights_version` | 成功时必填；失败可空 |
| `output_asset_id` + `output_expires_in_s` | 成功时必填且有效期 >0；失败**不得**带输出 |
| `stage_ms` | `upload_ms / queue_ms / infer_ms / download_ms / display_ms`，键名固定 |
| `failure_class` | 失败时必填，取值受控（见下） |

失败分类（用于定位，不允许自由文本替代）：
`IDENTITY_DRIFT / POSE_WRONG / LIMB_ARTIFACT / BACKGROUND_REWRITE / CLOTHING_DRIFT / LIGHTING_MISMATCH / SCALE_GROUNDING / OTHER`

## 三条展示规则（已实现）

1. **版本不一致即过期**：`input_versions` 与当前请求不完全相同 → 不展示。
2. **只展示当前选择的结果**：已有新请求在途（`SUPERSEDED`）→ 旧图不展示，即使它后到。
3. **失败不伪装成图**：`FAILED/TIMEOUT` 必须显示真实状态，并允许用户直接进入实拍。

## 验收门禁（试点目标）

| 指标 | 目标 | 说明 |
|---|---|---|
| 可用张数 | ≥ **10/12** | 评审判断"能否用于取景参考"；失败、超时、取消**计入分母** |
| 暖请求 P50 | ≤ **5 s** | 五阶段齐全才算一个暖样本 |
| 暖请求 P95 | ≤ **12 s** | 同上 |

冷启动、弱网、取消/改选另列，不计入上面两个分位数。

`evaluate_preview_gate()` 会返回未通过的具体原因（`USABLE_BELOW_TARGET`、`WARM_P50_TOO_HIGH`…），
便于在报告里直接引用，而不是给一个含糊的"差不多"。

## 现在还没有的东西（明确缺口）

- **没有真实生成**：12/08 前要交的"一张全身照 + 一张室内空景 + 两种姿势的两张真实生成预览"仍需 GPU；
- **没有时延实测**：P50/P95 需要至少 20 次暖请求；
- **没有评审可用性判定**：10/12 需要真人评审，不是模型自评。

在拿到真实生成结果前，本契约只保证"结果不合规会被判出来"，不保证"结果好看"。
