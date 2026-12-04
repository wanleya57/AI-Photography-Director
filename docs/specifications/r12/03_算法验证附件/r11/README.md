# r11 CPU 参考验证附件

运行：`OPENBLAS_NUM_THREADS=1 python verify.py`，随后 `python additional.py`，再运行 `python core_math.py`。Python / NumPy / SciPy 版本见 environment.txt。

算法参考实现是有限候选、静态意图、已知资源、已知到达及失败独立的模型，不是 Android 工程或真实摄影实验。720 条合成轨迹的结果包含中成本下各探索策略净效用低于直接终拍的负面结果。单一 CGLS 阈值扩展在原轨迹完成后加入，默认 None 保持原轨迹行为；additional.py 已验证该分支。
