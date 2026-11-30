# Planning · r11 CPU reference

有限静态候选、预批准边、外部质量证据和五维预算下的策略提议模块。依照 r12 04 的 r11 实施合同、11 r10/r11 适配补充和 13 现行门禁实现。

## 模块 API

- `Model`：移动、观察和终拍的整数资源矩阵，布尔批准边与局部邻域，观测噪声标准差 `tau`、成功概率、代价权重、五属性归一化权重、可交付历史成片的已知常量效用。
- `State`：当前位置、剩余预算、联合后验、五属性估计（NaN 为未知）、成功观察候选及最近实测分数、连续无可靠改善次数、最高实测分数。
- `propose(model, state, strategy="direct", flags=StrategyFlags())`：受门禁保护的动作提议。默认仅允许原地终拍或选已有成片；无可行终端返回 `NO_ARTIFACT`。实验策略必须显式打开且 H1/H2 均通过，NEI/LOBO 和 DVAPS 还要求概率模型校准。门禁由外部权威提供，本模块不判定其真实状态。
- `direct_capture`、`cgls`、`cost_aware_nei`、`dvaps`：有限模型的原始研究策略入口，用于离线复现。CGLS 可选共同终拍、已确认历史成片质量门限及 patience。NEI 默认 1024 个扰动 Sobol 联合正态样本。DVAPS 使用 9/17 阶 GH 一致性检查，不一致则退回一步。
- `receipt(model, state, j, y, features, ...)`：只用于已确认到达且适用参考模型的观察回执。失败 y=None 时扣保守预算，不更新后验、实测记录或 stale。未知到达必须由外部停止旧计划并对账。
- `run(model, state, policy, oracle)`：离线模拟执行器，每轮最多 B[0] 次追加观察和一次终拍。输出 action、status、quality、net、used、trace；终拍失败状态为 CAPTURE_FAILED，quality/net 为 None，不重试。

资源次序固定为 [追加观测次数, 移动毫米, 任务毫秒, 人物动作次数, 云调用次数]。传入资源应由适配器向上取整并排除重复计费。无效/未知几何必须通过 allowed=False 排除。策略不会访问 oracle；模拟器仅在动作选择后返回对应的观测或终拍。

## 复现

从仓库根目录执行：

```powershell
& 'D:/MINICONDA/envs/spatiallab/python.exe' -B -m pytest -p no:cacheprovider tests/test_planning_r11.py
& 'D:/MINICONDA/envs/spatiallab/python.exe' -B -m algorithms.planning.demo
```

默认小型仿真包含 5 场景 × 2 成本设置 × 2 配对种子 × 6 策略，共 120 条合成轨迹，并逐条独立重算资源账本。打印合成质量、净效用、与直接终拍的配对差及观察次数，不写历史证据或其他结果文件。

## 适用边界

H1/H2 未实测通过；H3/H4 合成证据仍为 INCONCLUSIVE，真实试验 NOT_RUN。此处只是 CPU 模型 API，无真实图像评分、设备控制、动态场景、跨 epoch 适配、媒体 artifact ID、生产事务、实际资源结算、执行超时及重定位处理。生产接线必须由 01/02/03/06/09 的外部所有者提供和验证。失败模型限定为独立且已知到达、按预留资源计费；终拍失败处理只覆盖模拟器显式失败输出。9/17 阶检查为经验阈值，无法保证两步积分误差上界或多步最优。模型不支持未知概率参数，不应构造虚假校准值。
