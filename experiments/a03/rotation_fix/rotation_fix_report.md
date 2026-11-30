# F03 旋转/UV 修复与复测（2026-11-30）

- 设备：realme GT7（RMX6688），Android 16，ARCore 1.57
- 变更：`Session.setDisplayGeometry` 由“角度 90/270”改为 `Surface.ROTATION_*` 常量 0..3；删除“NaN 猜 rotation / 固定 UV”逻辑；UV 非有限只报 `GEOMETRY_UNAVAILABLE`
- 证据：`landscape.png`、`reverse_landscape.png`、`forced_portrait.png`、`ar_events.log`、`ar_diag.txt`、`still_after_fix.jpg`

## 复测结果

| 场景 | rotConst | view | uvOk | UV（前 4 个） |
|---|---|---|---|---|
| 正常横屏 | 1（90°） | 2800×1280 | **true** | 0.0,0.9063,1.0,0.9063 |
| 反向横屏 | 3（270°） | 2800×1280 | **true** | 1.0,0.0937,0.0,0.0937 |
| 竖屏（物理旋转日志） | 0（0°） | 1280×2800 | **true** | 1.0,0.9063,1.0,0.0937 |

- 横屏截图：画面正立、无镜像；SharedCamera still 3840×2880，`jpeg_orientation=0`，`capture_mode=SHARED_AR_NO_DEPTH`。
- 反向横屏截图：画面上下颠倒，符合“反向横屏窗口”的预期，说明 180° 旋转被正确应用。
- 竖屏（强制窗口）：`vw=1280 vh=2800`、`rotConst=0`、UV 有限；截图里场景横向，是因为手机**物理仍横放**，不是几何错误。真正“物理竖屏”的可视确认仍 **NOT_RUN**。
- 反向竖屏（const=2）：**NOT_RUN**（强制切换时 Activity 被切走，未取得干净截图）。

## 结论

- 之前的 NaN 不是 ROM 异常，而是把角度传给 `setDisplayGeometry` 的 API 误用；改用常量后，0/1/3 三种常量都能得到有限 UV 和正确方向的预览。
- 旧文档中“自动探测 rotation=0 / 固定 UV 兜底”的结论和证据作废。
- 仍需补：物理竖屏/反向竖屏的可视截图（T05 全四项），以及第二台机型的同项复测。

## 证据

```text
rotation_fix/
├── landscape.png            正常横屏（正立）
├── reverse_landscape.png    反向横屏（上下颠倒，符合预期）
├── forced_portrait.png      强制竖屏窗口（手机物理横放，场景横向）
├── ar_events.log            SURFACE / ROTATION / UV_OK 事件
├── ar_diag.txt              rotConst/rotDeg/uv
└── still_after_fix.jpg      修复后 SharedCamera 成片（3840×2880，orientation 0）
```
