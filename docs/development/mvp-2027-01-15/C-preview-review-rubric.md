# 生成预览评分卡（C 负责的图像与姿势质量）

> 依据：cloud-preview.md「首周验证与上线门槛」第 2 条
> 代码：`algorithms/vision/preview_review.py`　测试：`algorithms/vision/tests/test_preview_review.py`
> 空白卡：`experiments/C-preview/review_sheet.example.csv`

## 为什么不用打分

计划要求「逐张检查本人辨识度、衣着保真、姿势、构图、光影与背景一致性」，
并明确「人脸失真、多肢、背景大幅改写和错姿势**分别计失败**」。
所以判据是**勾选**（PASS / FAIL / UNSURE），不是打 1–5 分——
打分会让"看起来还行"混进结论，勾选不行。

## 七项判据

| key | 中文 | 失败归入 |
|---|---|---|
| `identity` | 本人辨识度（像不像本人） | `IDENTITY_DRIFT` |
| `pose` | 姿势与所选模板一致 | `POSE_WRONG` |
| `limbs` | 无多肢/断肢/手指畸变 | `LIMB_ARTIFACT` |
| `clothing` | 衣着保真 | `CLOTHING_DRIFT` |
| `lighting` | 光影与现场一致 | `LIGHTING_MISMATCH` |
| `scale` | 人物大小与接地合理 | `SCALE_GROUNDING` |
| `background` | 背景未被大幅改写 | `BACKGROUND_REWRITE` |

**阻挡项**（任一 FAIL 即该张不可用）：`identity`、`pose`、`limbs`。
其余四项 FAIL 只记录、不否决——但会进失败分类统计。

## 多人决议规则

| 情况 | 结论 |
|---|---|
| 阻挡项全票 PASS | `USABLE` |
| 任一评审对阻挡项给 FAIL | `UNUSABLE`（一票否决，多数票救不回来） |
| 阻挡项出现 UNSURE 且无 FAIL | `NEEDS_SECOND_LOOK`（**不算可用**，需第三人复核） |

一票否决是故意的：人脸失真或多肢这种缺陷，在 3 人里 1 人看出来就已经够糟。

## 与 10/12 门禁的对接

```python
from algorithms.vision.preview_review import to_gate_input
report, per_image = to_gate_input(reviews, results)
report.passed            # False 时 report.reasons 直接列出原因
report.metrics["usable"] # 可用张数
```

`to_gate_input` 把逐张结论折成 `evaluate_preview_gate` 的输入，
因此"10/12 可用 + 暖请求 P50≤5s/P95≤12s"是一条链算出来的，不是三处手写。

## 评审时要拿到的材料

1. 生成图（标注「AI 生成预览」）；
2. 对应的**全身参考照**与**现场空景**（否则无法判外观保持与背景一致性）；
3. 所选**姿势卡**（判断"是不是选了那个姿势"）；
4. `request_id` 与模板版本——**不给方法名、不给哪一组**。

## 还没做的

- 还没有真实生成图，所以本评分卡**一次都没被真实使用过**；
- 双人一致性阈值没有校准：现在只报告 `agreement_rate`，不设通过线，
  等真实评审跑一轮再定（大概率要按判据分别设，`identity` 分歧会比 `lighting` 少）。
