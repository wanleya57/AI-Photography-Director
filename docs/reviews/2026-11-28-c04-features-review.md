# 评审记录：C04 可解释属性（2026-11-28）

**评审对象**：另一会话在 `D:\app create\vision\` 草稿区写的 `features.py` / `viz_pose.py` / `infer_pose.py`
**处理方式**：选 A —— 审阅后并入合格部分，不合格的重写
**评审人**：C（xiang339），复核建议 B/D

## 1. 结论

| 草稿文件 | 结论 | 去向 |
|---|---|---|
| `features.py` + `test_features.py` | 口径基本正确，缺少来源/单位/未校准标记，且依赖非合同的 `meta` 包装 | **并入并改写** → `algorithms/vision/features.py` |
| `viz_pose.py` | 有用（C02 要求"画回源图人工对齐"），但依赖 `payload["meta"]` | 暂缓，C02 拿到真实样张时按纯 Pose2D 输入重写 |
| `infer_pose.py` | 与 `algorithms/vision/infer.py` 功能重复，且输出 `{pose, meta}` 非合同结构 | **不并入**；仅吸收"多人取最大包围盒"这一条改进 |
| `requirements-vision.txt` | 与 `requirements.txt` 重复 | 不并入 |

## 2. 草稿做对的地方（予以保留）

1. **未知不补零**：无 pose 时 5 个构图字段全部 `None` + `validity=False` + `reasons=no_pose`；
2. **出画判定有原因**：区分 `missing_key_points` 与 `bbox_touches_edge`，不推断责任方；
3. **不引进作弊阈值**：拉普拉斯方差只给相对值，注明"只能同设备同尺寸比较，不给绝对阈值"；
4. **不依赖 cv2/scipy**：自己写 4 邻域拉普拉斯，减少依赖面；
5. **CSV 用 utf-8-sig**，Excel 直接打开不乱码。

## 3. 必须改的地方

| 问题 | 为什么是问题 | 改法 |
|---|---|---|
| 字段没有 source / unit | 03 号要求区分 `EvidenceKind`（测量 / 模型检测 / 几何推导），否则下游无法判断可信度 | 增加 `SOURCES` / `UNITS` 映射，并随 CSV 一起输出 |
| 阈值 `EDGE_MARGIN/CLIP_LOW/CLIP_HIGH` 硬编码 | 13 号要求阈值预注册、校准前不得当结论 | 统一给 `THRESHOLDS_VERSION="uncalibrated-…"`，`thresholds.calibrated=False` |
| 输入依赖 `{"pose": ..., "meta": ...}` | 该包装不是 11 号合同结构，`infer.py` 只输出纯 `Pose2D` | 改为接受纯 `Pose2D`（对象或 dict），`image_id` 从 pose 取 |
| `missing_key` 判空写法绕 | 可读性差、易误判 | 改成显式循环 |
| `blur` 在 1024 缩略图上算 | 不同缩放不可比 | 保留（降成本），但把 `max_side_for_blur` 写进 metadata |

## 4. 保留的两条硬边界

1. **这些是代理指标，不是美学分数**：不得写进 `aesthetic_score`，不得当人类偏好证据；
2. **未校准阈值不得进结论**：C06 校准前，任何"构图好/差"的判断都不成立。

## 5. 测试覆盖（新增 19 项）

- 亮度权重（纯红 = 0.2126）、均匀灰的曝光与零方差、过曝/欠曝比例；
- 清晰图 vs 高斯模糊图：方差必须前者更大（方向性，不给绝对值）；
- 居中主体 offset≈0、角落主体 offset>0.8、包围盒面积计算；
- 贴边 → `bbox_touches_edge`；缺关键点 → `missing_key_points:...`；
- 无 pose / 单点 → 全部 `None` 且 `validity=False`（**断言"不能是 0"**）；
- 元数据必须声明未校准；每个字段必须有 source 与 unit。
