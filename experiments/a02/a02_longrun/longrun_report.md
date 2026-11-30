# A02 长时间运行观测（10 分钟，2026-11-29）

- 设备：realme GT7（RMX6688），Android 16，ARCore 1.57.262640093
- 场景：AR 探针前台持续 tracking，不拍照；每分钟采样
- 证据：`samples.txt`、`final_diag.txt`、`final.png`、`errors.txt`

## 采样

| 时间 | 电量 | 温度(°C) | PSS(MB) | Thermal | frames | images | maxInflight |
|---|---|---|---|---|---|---|---|
| 10:43:47 | 67 | 27.5 | 323.2 | 0 | 2738 | 2637 | 1 |
| 10:44:48 | 67 | 28.2 | 324.4 | 0 | 4596 | 4461 | 1 |
| 10:45:49 | 67 | 28.7 | 324.4 | 0 | 6452 | 6286 | 1 |
| 10:46:50 | 68 | 29.4 | 322.5 | 0 | 8304 | 8112 | 1 |
| 10:47:50 | 68 | 29.9 | 323.2 | 0 | 10155 | 9935 | 1 |
| 10:48:51 | 68 | 30.4 | 325.0 | 0 | 12010 | 11762 | 1 |
| 10:49:52 | 68 | 30.9 | 323.6 | 0 | 13864 | 13589 | 1 |
| 10:50:53 | 68 | 31.4 | 325.6 | 0 | 15718 | 15415 | 1 |
| 10:51:54 | 68 | 31.9 | 323.7 | 0 | 17557 | 17227 | 1 |
| 10:52:55 | 68 | 32.3 | 323.1 | 0 | 19412 | 19055 | 1 |

- 温度：**27.5 → 32.3 °C**（10 分钟，+4.8°C），thermal status 全程 0；
- 内存：PSS **322–326 MB**，无增长趋势；
- `maxInflight = 1`：JPEG 队列没有积压，`acquireLatestImage` 策略有效；
- 全程无 `FATAL`、`CAMERA_ERROR`、`ImageReader` 失败。

## 重要发现：SharedCamera 的 app surface 是持续出图的

`images` 从 2637 涨到 19055（10 分钟约 **1.9 万张，≈31 张/秒**），说明
`sharedCamera.setAppSurfaces(..., JPEG)` 之后，ARCore 会把 app surface 纳入自己的重复请求，
**即使不按快门，设备也在以 30fps 编码并回调 JPEG**。

影响：

1. CPU/编码负载与发热被低估——本机 10 分钟只升 4.8°C，但低端机可能更明显；
2. 如果不做时间戳匹配，`onImageAvailable` 会把“预览帧”当成 still；
3. 正式 Beta 要么接受这个成本，要么在拍照时临时重建会话加入 JPEG surface（代价是切换延迟），
   或走 A03 的 handoff（暂停 AR → Camera2 still）。

本次已做的缓解：

- `ImageReader` 用 `acquireLatestImage()`（丢旧帧，`maxInflight=1`）；
- still 通过 `image.timestamp == CaptureResult.SENSOR_TIMESTAMP` 精确匹配，不再按 FIFO 盲取。

## 结论

- 10 分钟持续 AR：**PASS**（温升可控、内存稳定、无资源耗尽）；
- 新增一条必须写进 Beta 风险表的事项：**SharedCamera app surface 持续出图**；
- 后续可选：把 JPEG surface 从常驻改为“按需会话重建”，或直接用 handoff 拍照，来降低常态开销。
