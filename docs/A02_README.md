# 04 端侧实现（成员 A）

对应技术规范：`01 影像采集`、`05 多设备协同（客户端）`、`09 全局摄影任务管理（设备端事务）`。

## 当前状态（2026-11-28）

| 项 | 状态 | 证据 |
|---|---|---|
| 便携工具链 | **已完成** | JDK 17.0.21.1、Gradle 8.11.1、Android SDK 35 / build-tools 35.0.0 / platform-tools 37.0.3，全部在 `.toolchain/` |
| A01 工程与代码 | **编译通过** | `./gradlew :app:assembleDebug` BUILD SUCCESSFUL |
| APK | **已产出** | A01：`out/app-debug-w1-20261128.apk`；A02（完成）：`out/app-debug-a02-complete.apk`（`0.2.3-a02`，sha256 `35d0d9ca…824096cb`） |
| A01 真机验收 | **核心项 PASS**（realme GT7 / Android 16） | 权限拒绝不崩溃、允许后预览、连拍 3 张、3840×2880、SHA256 全部对上；证据见 `out/a01_device_20261128_r2/` |
| 50 张连续采集烟测 | **PASS（CAMERA2_ONLY）** | 50/50 落盘、824s、无重复 ID/崩溃/ImageReader 耗尽；前后台恢复通过；旋转 NOT_RUN。见 `out/a01_smoke50/烟测报告.md` |
| A02 ARCore SharedCamera | **真机 PASS（核心项）**，ARCore 1.57 | tracking 30fps、SharedCamera + 3840×2880 JPEG；见 `out/a02_runtime/验收记录.md` |
| AR 50 张烟测 | **PASS**：50/50、489s、无失败 | 3840×2880、3.7–3.8MB、ISO 602–698、前后台恢复；见 `out/a02_ar_smoke50/烟测报告.md` |
| A02 预览 UV | **已修复** | 自动探测 display rotation（本机锁定 0），`transformCoordinates2d` 返回有效 UV；固定 UV 仅作兜底 |
| A02 旋转 / 时间关联 | **PASS** | landscape↔portrait 重建后仍 `uv=tf`；nearest AR frame 关联 ±33.3ms，8/8 有效；见 `out/a02_rotation_assoc/rotation_assoc_report.md` |
| A02 物理测试 | **PASS** | 横↔竖两次、遮挡 tracking 丢失 11.4s 后恢复；见 `out/a02_physical/physical_report.md` |
| A02 10 分钟长跑 | **PASS** | 27.5→32.3°C、PSS 稳定、无错误；发现 app surface 持续出图（≈30fps JPEG）；见 `out/a02_longrun/longrun_report.md` |
| A03 模式路由 | 未开始 | 依赖 A02 设备结论（已具备） |
| A08 账本 | DDL 草案完成 | `contracts/capture_ledger.sql` |

## 快速开始

首次使用先建 ASCII 临时目录（原因见下方「环境坑」）：

```powershell
powershell -ExecutionPolicy Bypass -File 04_端侧实现/tools/make_tmp_junction.ps1
```

编译：

```bash
bash 04_端侧实现/tools/build_debug.sh
```

装到手机（需先开 USB 调试并授权）：

```bash
bash 04_端侧实现/tools/install_debug.sh
```

或直接用 Gradle：

```bash
source 04_端侧实现/tools/env.sh
cd "$PROJECT"
./gradlew :app:assembleDebug
./gradlew :app:testDebugUnitTest
```

## 目录

```text
04_端侧实现/
├── android/                          Kotlin 工程
│   ├── keystore/debug.keystore       项目内 debug 签名，避免依赖用户目录
│   └── app/src/main/java/com/dafeiyu/photodirector/
│       ├── MainActivity.kt           权限 / 预览 / 拍照 / AR 入口
│       ├── capture/
│       │   ├── CaptureController.kt  A01 相机 actor（Camera2 主线）
│       │   ├── CapabilityProbe.kt    CapabilityProfile 探测
│       │   ├── StillWriter.kt        落盘 + SHA-256 + index.jsonl
│       │   └── CaptureModels.kt      PendingCapture / StillRecord
│       └── ar/
│           ├── ArAvailability.kt     ARCore 可用性 / 安装请求
│           ├── ArSharedCameraController.kt  SharedCamera 会话 + JPEG still
│           ├── BackgroundRenderer.kt OES 背景渲染
│           └── ArProbeActivity.kt    A02 探针界面
├── contracts/                        11 号字段样例与账本 DDL
├── docs/
│   ├── development/mvp-2027-01-15/A-camera.md  本期 A 组任务和验收
│   └── A02_SharedCamera探针.md       A02 设计、设备限制、待验证清单
├── out/                              APK、真机证据、烟测报告
└── tools/                            env.sh / build / install / smoke50 / 临时目录 junction
```

## 已实现的 A01 行为

1. 启动申请 `CAMERA`；拒绝时不打开相机、不崩溃，界面明确提示。
2. 能力探测写 `files/capability/latest.json`（cameraId、硬件级别、JPEG/YUV 尺寸、timestamp source、焦距、active array）。
3. `SurfaceView` 预览 + 一个 JPEG `ImageReader`，同一 session。
4. 每次拍照生成唯一 `capture_id`（UUID），用 `TEMPLATE_STILL_CAPTURE` 提交，`CaptureResult` 按 request tag 关联。
5. 成片写 `files/captures/<capture_id>.jpg`，校验 SHA-256，追加 `index.jsonl`。
6. 2.5s 内收不到 JPEG 或结果 → `UNKNOWN_OUTCOME`，**不自动重拍**；在途上限 2 张，超出显式 `BACKPRESSURE`。

## 环境坑（已解决，换机需注意）

| 现象 | 原因 | 处理 |
|---|---|---|
| `project path contains non-ASCII characters` | 工作区路径含中文 | `gradle.properties` 里 `android.overridePathCheck=true` |
| `AccessDeniedException ... kotlin-compiler-*.alive` | `C:\Users\<name>\AppData\Local\Temp` 不可写；且 gradle.properties 按 ISO-8859-1 读，不能写中文 tmpdir | 建 junction `D:\pdtmp`，`-Djava.io.tmpdir=D:/pdtmp/jvm` |
| `AccessDeniedException ... debug.keystore.lock` | 同上，AGP 默认写用户目录 | 项目内 `keystore/debug.keystore` + `signingConfigs` |
| `adb ... cannot open ...\Temp\adb.log` | 同上 | 脚本里 `TMP/TEMP=D:/pdtmp` |
| `services.gradle.org` 307/慢 | 网络 | wrapper 的 `distributionUrl` 改为腾讯镜像 |

## 设计边界

- 只有 `CaptureController` 持有 `CameraDevice`；其它模块通过 lease / 数据对象消费。
- 不做空间地图（B/02）、不做评分（C/03）、不做计划签发（G/09 云端）、不做网络重传（F/08）。
- 无授权、过期 epoch、重复 `capture_id` 一律拒绝；结果不明标 `UNKNOWN_OUTCOME`，不自动重拍。
- Depth P0 关闭；视频 P2；CameraX 不作主线。
