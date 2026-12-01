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

在仓库根目录使用 Python 3.11 虚拟环境。

```powershell
python -m pip install -r requirements.txt
$env:OPENBLAS_NUM_THREADS = '1'
python -m pytest
python -m algorithms.planning.demo
python -m algorithms.planning.runtime_config
Push-Location android
.\gradlew.bat :app:testDebugUnitTest :app:assembleDebug :app:lintDebug
Pop-Location
```

默认小型仿真包含 5 场景 × 2 成本设置 × 2 配对种子 × 6 策略，共 120 条合成轨迹，并逐条独立重算资源账本。打印合成质量、净效用、与直接终拍的配对差及观察次数，不写历史证据或其他结果文件。

清单命令输出当前工作树的文件 SHA-256、依赖版本、Git HEAD 和开关配置。若 `repro_paths_dirty` 为真，复现须使用清单对应的工作树文件。哈希按原始字节计算，检出换行方式不同会改变文件哈希。Android 构建使用 JDK 17 与 SDK platform 35。

## Dev-B 离线联调

- `PlannerAdapter.build()` 接收候选、质量证据和外部已批准边。地面支撑仅用于判断候选几何，实际路径须由调用方独立批准。
- `SingleDeviceLoop.from_runtime_switch()` 建立单机试验闭环。默认关闭米制移动且允许原地退路。开启米制引导需要 H1 证据，概率策略还需要 H2、噪声和失败模型标定。延迟退路是计算结束后择策的软限制。
- `step_guidance()` 核对计划、动作与目标位姿。移动后的观察按真实成本结算，实际候选无法确认时等待重定位。意图变更后使用新证据重建规划问题。迟到回执进入对账，快门回执和成片状态需由 A/D 联调提供。
- `experiments.planning.experiment_runner` 和 `experiments.analysis` 支持合成回放、配对对照和聚类统计。`RANDOM_2D` 是原地随机观察的合成基线，真实摄影组仍按预注册执行。

## 适用边界

H1/H2 真机标定及 H3/H4 实拍验证仍由 r12 13 号门禁跟踪。Python 闭环和 Kotlin 模块可执行离线测试。接入真实帧、评分、路径批准与持久账本需要 01/02/03/06/09 的接口联调。参考模拟器采用按预留计费和已知到达的简化假设。DVAPS 的 9/17 阶检查是经验阈值。
