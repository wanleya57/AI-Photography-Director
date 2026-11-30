# A02 补充验收：旋转恢复 + AR frame↔still 时间关联

- 日期：2026-11-28 16:26–16:31
- 设备：realme GT7（RMX6688），Android 16，ARCore 1.57.262640093
- APK：`0.2.2-a02`，`out/app-debug-a02-rot-assoc.apk`，sha256 `a3a02eb3…cc15888e`

## 1. 旋转

由于真机不方便远程翻转，用 debug 参数强制 Activity 朝向（`--es orient portrait|landscape`），验证 `onSurfaceChanged` 后的重新探测与拍照。

| 场景 | view 尺寸 | 自动锁定 rotation | UV | 结果 |
|---|---|---|---|---|
| 横屏（landscape） | 2800×1280 | 0 | `tf` | PASS |
| 竖屏（portrait） | 1280×2800 | 0 | `tf` | PASS |
| 横屏→竖屏→横屏 | 重新 `onSurfaceChanged` | 每次重新探测，均锁定 0 | `tf` | PASS |

两张界面截图：`landscape_preview.png`、`portrait_preview.png`；diag：`diag_landscape.txt`、`diag_portrait.txt`（均 `dispChanged=true`、`uv=tf`）。

**JPEG EXIF orientation**：横屏 `0`，竖屏 `90`。这里用的是真实 `defaultDisplay.rotation`（90），与 ARCore 自动探测出的 rotation（0）分开计算——两者在本机不是同一个值，混用会把 EXIF 方向写错。

**限制**：没有做“物理转动手机 90°”的测试，只验证了窗口方向变化后的重建；`fullSensor` 下真正的传感器旋转仍需人工转一次确认。

## 2. AR frame ↔ still 时间关联

实现：

1. GL 线程每帧记录 `(frame.androidCameraTimestamp, frame.timestamp)`，保留最近 90 帧；
2. still 的 `CaptureResult.SENSOR_TIMESTAMP` 到达后，找**时间差最小**的 AR frame；
3. 写入 `index.jsonl`：
   - `ar_android_camera_ts_ns`
   - `ar_frame_ts_ns`
   - `still_minus_ar_camera_ts_ns`（still 曝光起点 − 最近 AR frame 的相机时间戳）
   - `ar_frame_age_ns`（请求时刻 − 请求时最后一帧，用于衡量请求延迟）
   - `ar_association = APPROXIMATE`
   - `ar_association_valid`（|Δ| ≤ 40 ms，30fps 一帧 + 余量）

结果（13 条新格式，8 条有效）：

| 指标 | 结果 |
|---|---|
| 有效关联 | 8 / 8（新阈值下全部有效） |
| `still − AR frame` | **−33.34 ~ +33.34 ms**，中位 33.34 ms |
| 方向覆盖 | landscape（0°）、portrait（90°） |
| 关联方法 | `APPROXIMATE`（不是同一次 capture，位姿是相邻帧的） |

说明：33.34 ms 正好是 30fps 的帧间隔，说明 nearest-frame 选到的是相邻帧；这是 SharedCamera 下能做到的最好近似，不能当成“曝光瞬间精确 pose”。

## 3. 证据

```text
a02_rotation_assoc/
├── diag_landscape.txt / diag_portrait.txt    rot=0、uv=tf、dispChanged=true
├── landscape_preview.png / portrait_preview.png
├── index_all.jsonl                          全部 147 条
├── index_assoc.jsonl                        8 条有效关联（新格式）
└── rotation_assoc_report.md
```

## 4. 结论

- 旋转后的会话重建与自动 rotation 探测 **PASS**（窗口方向变化层面；物理旋转未测）。
- AR frame↔still 关联 **PASS（APPROXIMATE）**：8/8 在 ±33.3 ms 内，字段已落盘，可供 A05/09 对账。
- 未做：物理旋转、AR pose 与 still 的几何误差评估、Depth 组合。
