# models/ —— 模型与权重登记

放置本机已下载的模型文件（`.task` / `.onnx` / `.pth` 等），并可放 `NOTICE/` 保存许可全文快照。

规则（见 12 号 §r5 许可准入表、13 号启用门禁）：

1. **先登记再用**：`manifest.csv` 12 项齐了才允许成为正式依赖。
2. **权重许可 ≠ 代码许可**：仓库 LICENSE 不自动覆盖 checkpoint。
3. `decision` 只能是 `APPROVED / INTERNAL_ONLY / BLOCKED / PENDING`；`INTERNAL_ONLY` 的对象**不得进入发布包**。
4. 模型文件本身不进 Git（体积大且许可受限），只登记 hash；分发时单独按许可打包。

生成/更新登记：

```powershell
.\.venv\Scripts\python.exe scripts\hash_models.py --dir models --out models\manifest.generated.csv
```

当前 r12 已知口径：

| 资产 | 状态 |
|---|---|
| MediaPipe Pose/Face（仓库 Apache-2.0） | 候选，具体 checkpoint 未核 hash → `INTERNAL_ONLY` |
| NAFNet | 权重未准入（P1） |
| MUSIQ / OneAlign / Q-Align / ViewRecNet | 禁用发布 |
| HDRNet / 3D LUT / 4D LUT | 许可待核验 |
| Restormer | P1，未准入 |
