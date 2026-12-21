# C 交付索引与状态（2026-12-04）

一页看清「C 交了哪些东西、在哪、验没验过」。所有条目都已推到 `dev-c`。

## 一、代码（`algorithms/vision/`）

| 模块 | 作用 | 测试 |
|---|---|---|
| `pose_mapper.py` | Pose2D / SourcePose2D 契约（`P_CANONICAL_NORM` vs `SOURCE_IMAGE_NORM`） | `test_pose2d.py` |
| `geometry.py` | 源图 → canonical 映射：裁剪 → 旋转（EXIF/度数两套编码）→ 单应 → 镜像翻转 → `valid_polygon` | `test_geometry*.py` |
| `infer.py` | MediaPipe 推理；无 frame bundle 时输出 `SOURCE_IMAGE_NORM` | `test_infer_mapping.py` |
| `features.py` | 可解释构图/技术属性（带 source/unit，阈值标记未校准） | `test_features.py` |
| `viz.py` | 关键点画回源图（区分"已观测"与"仅诊断坐标"） | `test_viz.py` |
| `frame_sanity.py` | 用人体先验反查 orientation 约定是否反了 | `test_frame_sanity.py` |
| `pose_templates.py` | 两套半身模板 + OpenPose-18 控制图 + 用户姿势卡 | `test_pose_templates.py` |
| `cloud_preview.py` | 云端预览请求/结果契约 + 10/12、P50/P95 门禁 | `test_cloud_preview.py` |
| `preview_review.py` | 生成质量评分卡（阻挡项一票否决）+ 与门禁对接 | `test_preview_review.py` |
| `selection.py` | 技术选片（构图 > 眼部证据 > 清晰度 > 曝光）+ 眼闭误判门禁 | `test_selection.py` |

## 二、实验与工具

| 产物 | 作用 |
|---|---|
| `experiments/pilot.py` | 12 对试点设计（顺序平衡）+ 盲评随机化 + 3 评过半聚合 |
| `scripts/check_observation_export.py` | 端侧观察导出检查（9 项 PASS/FAIL/INCONCLUSIVE） |
| `scripts/hash_models.py` | 模型 12 项许可登记生成 |
| `models/manifest.csv` | 5 项资产（含 hash 与卡点），测试禁止占位符冒充 hash |
| `tests/test_cross_language_parity.py` | 直接解析 Kotlin 源码比对字段与阈值 |

## 三、文档（`docs/development/mvp-2027-01-15/`）

| 文档 | 给谁看 |
|---|---|
| `C-cloud-preview-contract.md` | D 接云端任务 |
| `C-preview-review-rubric.md` | 评审与 B/D |
| `C-ondevice-acceptance.md` | A/D 自测 12/08 门禁 |
| `C-model-assets.md` | 全员（许可边界） |
| `C-1208-gate.md` | 进度与缺口 |

历史记录：`docs/reviews/2026-11-30-c-a-geometry-contract-alignment.md`（与 A 的六问 + Q7 镜像结论）。

## 四、验证状态

```
315 项测试通过；dev-c 与 develop 无冲突（develop 停在 4f490ea）。
```

| 类别 | 状态 |
|---|---|
| 纯代码与契约 | ✅ 已自测 |
| 真实照片（9 张授权样张，C01） | ✅ 已跑，结论 `GO`（仅任务级） |
| 端侧真机（转正/肩线/髋缺失/频率/延迟） | ⛔ **未跑**，等 A/D 出设备与 APK |
| 云端生成（10/12、P50/P95） | ⛔ **未跑**，等 GPU 与素材 |
| 真人盲评 | ⛔ **未跑**，等试点 |

## 五、三条不能含糊的话

1. **Pose 权重是 `INTERNAL_ONLY`**：内部试点可以，对外包必须换获准资产；
2. **阈值多为未校准占位**（眼闭、模糊、脸太小、延迟上限），引用时必须带上"未校准"；
3. **没有真机与 GPU 数据前，不对外说"端侧已跑通"或"生成质量已验证"**。
