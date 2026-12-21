# A08 2026-12-04 单机 MVP 手机烟测

设备：realme RMX6688（GT7），Android 16 / SDK 36，serial `3B1F5LE9ZUZ6VHKY`。
构建：`dev-a` 合并 `origin/develop@4f490ea` 后的 `b5ab2c7`（合并提交 `81a9593`）。
App：versionCode 7 / versionName `0.3.1-a03`。

APK 为 `android/app/build/outputs/apk/debug/app-debug.apk`：

- 47,341,942 B
- SHA-256 `d118f75b33ba3f94c45726554587d7d3c38e773b5c8a1d4e023f4c63bb485c06`

> debug APK 每次重打包不保证逐字节一致；上面是本次实际安装到 GT7 的包。此前临时工作树构建的 46,927,788 B / `72684b9e…` 只作为构建记录，不是本次设备包。

## 测试前置：姿态权重

APK 没有内置 `pose_landmarker_full.task`。首次启动时 UI 明确报：

```text
BLOCKED: 缺少端侧姿态权重 pose_landmarker_full.task（未内置 INTERNAL_ONLY 模型）
```

按 `models/manifest.csv` 登记地址下载并校验：

- 文件：`pose_landmarker_full.task`
- 大小：9,398,198 B
- SHA-256：`4eaa5eb7a98365221087693fcc286334cf0858e2eb6e15b506aa4a7ecdcec4ad`
- 放置位置：`/data/user/0/com.dafeiyu.photodirector/files/models/pose_landmarker_full.task`

这是**内部测试注入**，不是发布打包；App 重装或清数据后需要重新放入。权重许可按 manifest 仍是 `INTERNAL_ONLY`，未做发布包许可确认。

放入后重启，UI 变为：

```text
READY: 端侧姿态推理就绪
预览+分析就绪 1920x1440 / YUV 640x480
```

## 结果

### 1. 预览与分析流

横屏 2800×1280 下，截图实测预览区域为 1704×1280，约 1.331:1，和 4:3 的 1920×1440 一致；左右留黑，不是拉伸。

`dumpsys media.camera` 同时存在三条输出流：

| 流 | 尺寸 | 作用 |
|---|---|---|
| SurfaceView | 1920×1440 | 预览 |
| ImageReader JPEG | 3840×2880 | still |
| ImageReader YUV | 640×480 | 分析 |

本次运行中预览/分析流各累计 5278 帧；MediaPipe 日志示例：

```text
MediaPipePose: frame=f-cam-0-epoch-1-... src=640x480 up=640x480 rot=0
poses=1 inferMs=83.9 ... span=0.16
```

一次会话内观测到的推理耗时约 68–162 ms。

### 2. 四方向启动

四个方向都能冷启动并进入 `READY`，无崩溃：

| orientation | 截图尺寸 | 结果 |
|---|---|---|
| portrait | 1280×2800 | READY，预览/分析就绪 |
| landscape | 2800×1280 | READY，预览/分析就绪 |
| reversePortrait | 1280×2800 | READY，预览/分析就绪 |
| reverseLandscape | 2800×1280 | READY，预览/分析就绪 |

本项只验证启动和预览，不替代 T05 的棋盘格重投影。

### 3. 真人姿态与 TTS

横屏画面中有一名真人，MediaPipe 输出 `poses=1`；引导状态为：

```text
引导：ADJUST_POSE / UNKNOWN（shoulder_span_too_narrow_turned_or_far）
目标=CENTER_HALF_BODY / 正面自然半身 (rev=1) | 中文 TTS 就绪
```

当时人是侧坐/转肩状态，这个判定与画面一致，不是伪造成功。系统 TTS 日志显示 `TtsService` 创建并结束音频 track（`AudioTrack` session 71505），说明确实走了语音播放路径；未做录音回放或人耳主观评分。

### 4. 手动拍照

未放入姿态模型时，手动拍照也能工作：

```text
capture_id=8051f82e-87f6-4322-b40b-d3c522e5e4e8
size=4,315,762 B
actual=2880x3840, jpeg_orientation=90
match=EXACT_TIMESTAMP, index=APPENDED
index 243 -> 244
```

### 5. 定时单拍回退

不依赖姿态模型的“定时单拍”成功：

```text
capture_id=timed-timed_2-1
size=4,292,672 B
actual=2880x3840, jpeg_orientation=90
match=EXACT_TIMESTAMP, index=APPENDED
index 244 -> 245
```

发现一处合同待确认：`capture_id` 是 `timed-timed_2-1`，不是 UUID。若索引/下游合同要求 UUID，这需要修。

### 6. 引导中直接拍照（分析流与 still 共存）

在 `ADJUST_POSE` 引导运行中点击“拍照”，still 仍成功落盘：

```text
capture_id=c4ed6414-06b6-4edd-b9e7-fda410139d85
size=3,899,571 B
actual=3840x2880, jpeg_orientation=0
match=EXACT_TIMESTAMP, index=APPENDED
index 245 -> 246
```

拉回设备原图后，文件大小和 SHA-256 与索引一致：

```text
966c1bbf899ed2ed9e4669a2865c5599f57936ce3ee469bb339759df9d544b2e
```

这条证明 Camera2 分析流、MediaPipe 推理和 still 拍摄可以同时工作。

### 7. 模式路由

“模式”页能打开，当前设备决策为：

```text
AR_EXCLUSIVE_HANDOFF
原因：ARCore availability = SUPPORTED_INSTALLED；没有 verification.json；SharedCamera 未被证据验证
```

本次没有执行 HANDOFF 拍一张，也没有做 SharedCamera/AR 真机回归。

## 证据文件

- `blocked_missing_model.jpg`：未放姿态权重时的阻塞状态
- `model_ready_portrait.jpg`：放入权重后的 READY 状态
- `guidance_live_landscape.jpg`：真人 `ADJUST_POSE` 画面
- `capture_live_landscape.jpg`：引导中拍照后的 UI
- `capture_live_c4ed6414.jpg`：从设备拉回的实际 still，hash 已核对
- `orientation_portrait.jpg` / `orientation_landscape.jpg`：方向烟测截图
- `camera_streams.txt`：Camera2 三路输出与帧数
- `pose_inference_live.log`：MediaPipe 推理日志
- `tts_playback.log`：TTS AudioTrack 日志
- `index_tail.jsonl`：本次三条新增索引记录
- `ui_*.xml`：对应界面的 uiautomator 层级
- `capability_latest.json`：设备能力探测报告

## 未覆盖

- 真人正面、居中半身走到“可拍”状态的完整成功路径；本次只验证到 `ADJUST_POSE`。
- 全身照导入、空景快照入口在当前主界面没有看到，未测。
- 云端预览/生成链路未接入测试。
- SharedCamera、AR 独占 HANDOFF 拍摄未执行。
- T05 边缘/多姿态畸变、T07 整盘满/rename、T08 第二台电脑 clean clone/build、GT5 E0–E6 仍未完成。
