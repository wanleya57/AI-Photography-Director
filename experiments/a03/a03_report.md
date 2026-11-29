# A03 验收记录：模式路由 + handoff（2026-11-29）

- APK：`out/app-debug-a03.apk`（`0.3.0-a03`）
- 设备：realme GT7（RMX6688），Android 16，ARCore 1.57
- 证据：`mode_matrix.csv`、`index_all.jsonl`、`mode_router.png`、`ar_handoff.png`

## 路由结果

本机满足：ARCore `SUPPORTED_INSTALLED` + 机型在 SharedCamera 白名单 → **`SHARED_AR_NO_DEPTH`**，fallback 为 Camera2 handoff → `CAMERA2_ONLY`。

## 三种路径实测

| 路径 | 结果 | `capture_mode` |
|---|---|---|
| SharedAR（A02 探针） | 3840×2880、tracking、关联有效 | `SHARED_AR_NO_DEPTH` |
| Handoff（AR 内「Handoff 拍」/自动） | 暂停 AR → Camera2 拍一张 → 重建 AR；恢复 `TRACKING`、`uv=tf` | `AR_EXCLUSIVE_HANDOFF` |
| Camera2-only | 3840×2880 | `CAMERA2_ONLY` |

`index_all.jsonl` 中已验证三种 `capture_mode` 都存在（各 1–2 条）。

## 崩溃与修复

- 现象：handoff 触发后进程 native crash，`signal 11 (Segmentation fault)`，崩溃线程 `GLThread`。
- 原因：UI 线程直接 `session.pause()/close()`，GL 线程正在 `session.update()`。
- 修复：`stopping` 标志 + `glView.queueEvent` 在 GL 线程 pause/close + `CountDownLatch` 等待 + 再关 Camera2 资源。
- 修复后：handoff 全程 Activity 不退出，拍完 AR 自动恢复 `TRACKING`，`uv=tf`。

## 限制

- 白名单为 PoC 硬编码（`RMX6688`），需改为 `CapabilityProfile.verified_modes` 证据驱动；
- handoff 会丢失地图连续性，恢复后应视为新 epoch（尚未接 02/09 epoch 字段）；
- 未测多机型/多设备/handoff 时延。
