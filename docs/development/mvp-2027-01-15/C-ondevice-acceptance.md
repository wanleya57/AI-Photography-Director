# 端侧观察验收清单（给 A/D，不需要 C 到场）

> 对应 C-vision.md 12/08 验收：「真实帧输出正确转正、肩线可定位、髋缺失时记录未观测」，
> 外加目标机处理频率、结果延迟 P50/P95、低光/漏检的分母。
> 工具：`scripts/check_observation_export.py`　测试：`tests/test_observation_export_check.py`

## 一、导出什么

一行一条人体观察，JSONL，字段名 camelCase（Kotlin 序列化）或 snake_case 都接受：

```json
{"frameId":"f-001","cameraSessionId":"cam-1","timestampNs":1000000000,
 "clockId":"dev/boot-1","coordinateSpace":"P_CANONICAL_NORM",
 "orientationVerified":true,"imageHorizontallyMirrored":false,
 "subjectStatus":"SINGLE",
 "leftShoulder":{"x":0.4,"y":0.3,"visibility":0.9,"presence":0.9,"valid":true},
 "rightShoulder":{...},"leftHip":null,"rightHip":null,
 "missingReason":"HIPS_BELOW_FRAME","observationLatencyNs":71500000,
 "lightingState":"NORMAL"}
```

必须字段：`frameId`、`cameraSessionId`、`timestampNs`、`clockId`、`coordinateSpace`、`subjectStatus`。
可选但影响判定：`observationLatencyNs`（或 `latencyNs` / `inferenceLatencyNs`）、`lightingState`、`missingReason`。

## 二、怎么跑

```bash
python scripts/check_observation_export.py --input observations.jsonl --json summary.json
```

- 退出码 `0` = 没有 FAIL；`1` = 有 FAIL；`2` = 输入有问题。
- `INCONCLUSIVE` **不算通过**，必须在报告里单列（例如"样本里没有髋缺失帧"）。

## 三、判定表

| 检查项 | 通过条件 | 不通过时的意思 |
|---|---|---|
| 有真实帧 | 至少 1 条 | 没采集到 |
| 必填字段齐备 | 六个必填字段都在 | 导出器漏字段，无法对账 |
| 时钟域唯一 | 只有 1 个 `clockId` | 跨时钟域不能直接比时间 |
| 肩线可定位 | 双肩 `valid` 且 visibility/presence ≥ 0.5 的帧 ≥ **80%** | 端侧看不清肩，引导会误报 |
| 髋缺失记未观测 | 髋缺失的帧 **100%** 写了 `missingReason` | 缺失被当成"没检测到髋=0 分"，降级路径不可信 |
| 真实帧正确转正 | `orientationVerified` 全为 true | 竖屏帧没转正，关键点整体错位 |
| 分析帧频率 | 中位帧间隔换算 ≥ **5 fps** | 太慢跟不上走位 |
| 观察延迟 P50/P95 | P95 ≤ **200 ms** | 引导滞后，说话时人已经动了 |
| 低光/漏检分母 | 至少 1 条 `lightingState=LOW` | 没测低光，不能声称覆盖 |

阈值为**未校准占位**（除 100% 那两条是硬约束）。校准后改本表并留版本号。

## 四、必须一起交的三样

1. **目标机型号 + 系统 + 依赖版本**（`mediapipe==0.10.20` 或实际使用版本）；
2. **低光场景至少一组导出**（同一场景正常光/低光各一份），否则"低光未验证"；
3. **`summary.json`** 与原始 JSONL 一起提交，便于复核。

## 五、两种必然出现的失败及处理

| 现象 | 原因 | 处理 |
|---|---|---|
| 髋缺失帧 `missingReason` 为空 | 端侧只置 `valid=false` 但没记录原因 | 端侧补 `missingReason`（取值见 `BodyObservation2D`），不要用空串冒充"没缺失" |
| 帧率高但延迟 P95 超标 | 推理与主循环串行 | 异步化或降频；**不得**为了压延迟而丢证据帧 |

## 六、示例输出（合成数据，仅演示格式）

`experiments/C-ondevice/observations.example.jsonl` 是**编造的** 24 帧样例，不是真机数据：

```
肩线可定位        PASS  24/24 = 100.0% ≥ 80%
髋缺失记未观测      PASS  4/4 条缺失帧都写了 missingReason
观察延迟 P50/P95  PASS  P50=71.5 ms，P95=81.8 ms
低光/漏检分母      INCONCLUSIVE  低光标 0 条
```
