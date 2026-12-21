# C 侧 12/08 门禁状态（2026-12-04）

> 门禁原文（README.md 每周表）：「目标机一次『真实分析帧 → 2D 提示 → 播音 → 回传 JPEG』，
> 以及首轮真人试点。并行在云 GPU 用一张获授权的全身照和真实空景出两种姿势，记实际延迟。」
> C-vision.md 补充交付：「同机端侧样例，验证真实帧输出正确转正、肩线可定位、髋缺失时记录未观测；
> 交目标机处理频率、结果延迟 P50/P95 与低光/漏检场景。」

## 我能自己做、已经做完的

| 项 | 状态 | 证据 |
|---|---|---|
| 两套半身姿势模板 + OpenPose-18 控制图 + 用户姿势卡 | ✅ | `algorithms/vision/pose_templates.py`、`experiments/C-pose-templates/*.png` |
| 模板与端侧判据一致性（模板自检 SATISFIED） | ✅ | `experiments/records/C-pose-templates-v1/run.yaml` |
| 云端预览输入/输出契约 + 验收门禁（10/12、P50/P95） | ✅ | `algorithms/vision/cloud_preview.py`、`C-cloud-preview-contract.md` |
| 技术选片规则 + 眼闭误判门禁 | ✅ | `algorithms/vision/selection.py` |
| 试点设计（12 对、顺序平衡）与盲评聚合（3 评过半） | ✅ | `experiments/pilot.py`、`experiments/pilot/plan.example.csv` |
| 模型资产登记（5 项，含卡点） | ✅ | `models/manifest.csv`、`C-model-assets.md` |
| 坐标契约（含 Q7 镜像翻转、SOURCE_IMAGE_NORM 标注） | ✅ | `algorithms/vision/geometry.py`、`docs/reviews/2026-11-30-c-a-geometry-contract-alignment.md` |

## 我不做就不能算完成的三项

| 项 | 缺什么 | 谁能解 |
|---|---|---|
| 同机端侧样例（真实帧正确转正、肩线可定位、髋缺失记未观测） | 目标机 + A 的分析帧 + 可运行的 APK | A/D 出设备与构建，C 给判定口径与验收脚本 |
| 目标机处理频率、结果延迟 P50/P95、低光/漏检 | 真机实测 | 同上 |
| 两张真实云端生成预览（两种姿势）+ 各阶段耗时 | GPU + 授权全身照 + 空景 | D 起环境，A 给素材，C 判质量 |

## 12/08 之前我还能推进的两件事

1. **端侧观察的字段核对**：把 Kotlin `BodyObservation2D`（肩线、髋可见性、主体数量状态、
   缺失原因）与 Python 侧 `algorithms/guidance/mvp_2d_guidance.py` 的序列化逐字段对一遍，
   避免"端上算了、云上读不到"。
2. **端侧验收脚本**：给 A/D 一个可直接跑的检查清单（哪些帧算通过、髋缺失怎么判、转正怎么看），
   让他们不必等我到现场。

## 措辞纪律

只要上面三项还没做，对外只能说「C 侧的模板、契约与选片逻辑已完成，端侧与云端尚未实测」。
**不得**说「端侧已跑通」或「生成质量已验证」。
