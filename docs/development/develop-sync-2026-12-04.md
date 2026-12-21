# 2026-12-04 develop 同步记录

## 结论

- `origin/develop` 当前 tip：`4f490eacedbe71f1e868a61154ba55bb30d4ff37`（2026-12-04）。
- 合并前 `dev-a` tip：`af900e852a06c738a3f9f6e936a09ab41e7d2bd5`。
- 已将 `origin/develop` 合入 `dev-a`。冲突集中在 Camera2 控制器、几何工具、模式路由、主界面和 AR 共享相机；冲突处采用 `develop` 的集成实现，A 侧台账、Q7、T05/T07 证据保留。
- 合并后 JVM 单测：**87 tests / 0 failures**（12 个测试类）。
- `:app:assembleDebug`：**BUILD SUCCESSFUL**。
- 合并后 Debug APK（临时工作树构建）：46,927,788 B，SHA-256 `72684b9e8187154139b519475cfe0817b621e2c546bbc57c56d771531e54f665`，versionCode 7 / versionName `0.3.1-a03`。
- 2026-12-04 GT7 烟测实际安装包：47,341,942 B，SHA-256 `d118f75b33ba3f94c45726554587d7d3c38e773b5c8a1d4e023f4c63bb485c06`；真机结果见 `experiments/a08_2026-12-04_mvp_smoke/README.md`。
- 设备包只完成了相机/分析/引导烟测，**不能据此写整条 MVP PASS**；T05 也仍是 PARTIAL。

## develop 的最新项目口径

`develop` 已采用 **2027-01-15 单机实拍 MVP**：

- 目标是一人一台 Android 手机完成半身自拍：全身照 + 现场参考 + 姿势/构图，由云端 GPU 生成完整预览，端侧语音引导站位、倒数、原片拍摄与推荐。
- 首条链路固定一台目标机、后摄、三脚架、竖屏、单人、大致正对镜头。
- 七项功能按 P0/P1/P2 收缩；首周门禁是“真实分析帧 → 2D 提示 → 播音 → 回传 JPEG”，并行验证云端两种姿势。
- Kotlin 是端上运行行为的唯一依据；Python 只做研究参考、离线对照和分析。

分工与 A 侧直接相关的部分：

- A：相机、预览素材入口、真实分析帧及原片。重点是低分辨率分析帧与 JPEG still 共存、全身照/空景入口、同一相机 owner 的有界拍摄。
- B：Kotlin 2D 站位/姿势提示、稳定窗、有效期和 TTS 队列。
- C：端侧姿态、canonical 映射、姿势模板、云端生成质量与真人盲评。
- D：云端预览接入、单机流程、APK 集成与演示。

## 已进入 develop 的关键提交

- `cc2ed9c`：接入 A 的相机 owner、时间戳配对和预捕获归属测试。
- `387b311`：接通 Camera2 分析流、C 的 canonical 姿势映射、D 的 TTS/倒计时编排和 1:1 引导修正。
- `990b963`：通用 Camera2/TTS 兼容，接入 MediaPipe Tasks Vision 0.10.21，并在 XT2175-2 上验证。
- `aa55f8d`：SharedCamera 预览流与 still JPEG 分离，恢复流程串行化。
- `4f490ea`：YUV 先转正再送 MediaPipe PoseLandmarker。

## 对 A 侧的影响

- 预览选择已从 `dev-a` 的固定 4:3，升级为按传感器原生宽高比选择；GT7 的 active array 是 4096×3072，仍会选 4:3，T05 的预览等比结论继续成立。
- `PrecaptureGate`、请求 ID 归属、相机关闭时释放待处理拍摄已进入 `develop`，与 A 的 `f3e22cf` / `ff93bae` 方向一致。
- `develop` 已新增 `AnalysisFrame`、`CaptureRequestArbiter`、`YuvToRgb`、`MediaPipePoseDetector`、`PoseCanonicalMapper` 等 A/C/D 联调所需代码；`dev-a` 现在已带上这些实现。
- A 的 `android/tools/*.sh` 本机工具改进、T05/T07 证据和 r12 台账仍在 `dev-a`，没有被 `develop` 覆盖。

## 仍未闭合

- T05 仍是 PARTIAL–CONFIRMED：缺边缘/多姿态畸变标定、每方向仅一张采用图、`dc13ef42` 首拍 6×9 原因未隔离、`CAMERA2_ONLY` 没有 CPU image 映射。
- T07 仍缺整盘满导致原图 ENOSPC、rename 失败单独隔离。
- T08 仍未在第二台电脑 clean clone/build；`LAPTOP-NF7NMFL9` 的 adb 仍不通。
- GT5（RMX3823）E0–E6 未复测。
- 合并后的 87-test APK 只在构建层验证，未做 GT7 安装、分析帧、全身照/空景和云端链路真机复测。

## 复现

```powershell
$env:JAVA_HOME="D:\Program Files (x86)\Microsoft Visual Studio\Shared\Android\openjdk\jdk-21.0.8"
$env:ANDROID_HOME="D:\Program Files (x86)\Microsoft Visual Studio\Shared\Android\android-sdk"
C:\Users\Lenovo\tools\gradle-8.11.1\bin\gradle.bat `
  -p <ASCII路径>\android :app:testDebugUnitTest :app:assembleDebug `
  --no-build-cache --console=plain
```

本次验证用的是一个临时 ASCII 工作树（已清理）。复现时请把仓库另拷到任意 ASCII 路径，避免中文工程路径触发 Gradle test worker 的 `ClassNotFoundException`；仓库本身仍可留在中文目录。
