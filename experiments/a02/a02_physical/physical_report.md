# A02 物理测试：旋转 + tracking 丢失/恢复（2026-11-29）

- 设备：realme GT7（RMX6688），Android 16，ARCore 1.57.262640093
- 方式：AR 探针前台，用户手动操作；App 记录 `files/ar_events.log`（SURFACE 尺寸变化 + TRACKING 状态变化）
- 证据：`ar_events.log`、`ar_diag.txt`、`landscape_preview.png`

## 1. 物理旋转

| 时间 | 事件 |
|---|---|
| 10:40:26 | `SURFACE 1280x2800`（转竖屏）→ `TRACKING PAUSED` |
| 10:40:29 | `SURFACE 2800x1280`（转回横屏）→ `PAUSED` |
| 10:40:32 | `TRACKING` 恢复 |
| 10:41:22 | 再次转竖屏 → `PAUSED` |
| 10:41:23 | 转回横屏 → `PAUSED` |
| 10:41:27 | `TRACKING` 恢复 |

- 每次尺寸变化都会重建 GL surface，`onSurfaceChanged` 重新探测 rotation；恢复后 `ar_diag.txt` 仍是 `rot=0`、`uv=tf`。
- 恢复后拍照正常：`58616997…`、`4ad69c30…`，`ar_association_valid=true`。

## 2. 遮住镜头（tracking 丢失）

| 时间 | 事件 |
|---|---|
| 10:43:02 | `TRACKING PAUSED`（遮住后摄） |
| 10:43:13 | `TRACKING`（移开后恢复） |

- 丢失持续约 **11.4 秒**，期间没有 crash、没有 session 关闭；恢复后拍照 `e4854828…`、`53a82e9f…` 均成功，`ar_association_valid=true`。
- 遮挡期间画面变暗（ISO 到 8000），但 ARCore 没有立即 STOPPED，说明短时遮挡可以靠 IMU 维持；这是好事，也意味着“丢 tracking”要更长时间遮挡才会触发。

## 3. 结论

- **物理旋转恢复：PASS**（竖↔横两次，surface 重建 + PAUSED→TRACKING 正常）。
- **遮挡导致 tracking 丢失并恢复：PASS**（约 11.4s，自动恢复，拍照不受影响）。
- 未做：快速平移/白墙导致 STOPPED 的恢复（需要更大动作，建议现场补）。
