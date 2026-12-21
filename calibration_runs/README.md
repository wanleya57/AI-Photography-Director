# A05 calibration_runs

本目录只保存“可被 B/C 直接引用的标定 epoch 与几何样例”，不把 still 证据冒充 analysis 证据。

## 当前条目

- `t05_gt7_2026-12-01/calibration_epoch.json`
  - GT7 `RMX6688`、camera `0`、sensor orientation `90`
  - still 参考帧 `3840×2880`，`fx=fy=2620.3125`、`cx=1920`、`cy=1440`
  - `k1=0.05909544`、`k2=-0.16172349`，联合 RMS `1.50 px`
  - 状态 `PARTIAL_STILL_ONLY`：四方向各 1 张、中心区域、无边缘/多姿态、无 CPU image 映射
- `t05_gt7_2026-12-01/analysis_geometry.sample.json`
  - `640×480` analysis 的几何合同样例，`orientation=90`、full crop、H identity
  - `intrinsics=null`、`mapping_evidence=GEOMETRY_ONLY`
  - 明确标注 `SYNTHETIC_GEOMETRY_EXAMPLE_NOT_A_DEVICE_CAPTURE`，不是真机帧
- `t05_gt7_2026-12-01/frame_timing.sample.json`
  - exact/mismatch 两种 `FrameTiming` 合同样例，明确标为合成合同示例
  - 真机 `exact/miss` 必须另采，不能拿该文件当设备证据

## 使用边界

1. `calibration_epoch_id` 可以出现在 still/geometry 记录中，表示“这批标定数据的版本”，不等于该帧已经完成标定映射。
2. `analysis` 帧只有 `CalibrationProfile.analysisVerified=true` 才能填 `intrinsics` 和 `CALIBRATED`；当前 GT7 为 `false`。
3. 没有 `analysis` 的 CPU image 映射证据时，B/C 只能使用 `GEOMETRY_ONLY` 的归一化几何；不得用于米制距离、AR overlay 或“已标定”声明。
4. 新增方向/边缘/多姿态照片后，更新 `calibration_epoch.json` 的 `coverage`、`verification` 和 `epoch_id`，不要覆盖旧 epoch。
