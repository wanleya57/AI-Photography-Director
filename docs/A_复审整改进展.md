# A 相机整改台账（r12 / 2026-11-30）

基线：`082e905fdac576e1e5bd02406cd833b54a2ebcee`（A03）

对应任务书：`docs/A_camera_remediation_r12_2026-11-29_复审任务书.txt`

范围：W1 A01–A03 复审 F01–F15

代码分支：`dev-a` 本地工作副本（`AI-Photography-Director-dev-a/`）

> 口径：没有真机证据不写 PASS。第 7 节是 2026-11-30 GT7 真机结果（含已修问题），
> 未列入第 7 节的项仍按 PARTIAL / NOT_RUN 处理。
>
> 2026-12-04 已把 `origin/develop@4f490ea` 合入 `dev-a`。本文件第 1/7 节的
> 29 tests 与旧 APK 是 r12 验收时点，不是当前 `dev-a` tip；最新集成状态见
> `docs/development/develop-sync-2026-12-04.md`。
>
> 2026-12-04 GT7 单机 MVP 烟测见
> `experiments/a08_2026-12-04_mvp_smoke/README.md`；分析流、姿态推理、
> TTS 和引导中拍照已有设备证据，T05 仍按 PARTIAL 保留。
>
> 2026-12-04 A04 `FrameBundle` / `ImageLease` 见 §7.5 与
> `experiments/a09_2026-12-04_a04_frame_lease/README.md`；真机双会话帧与 lease
> 对账已留证，但真机慢消费者/异常消费者仍未单独注入。
>
> 2026-12-05 A05 时间/几何映射的电脑侧实现见 §7.6、`calibration_runs/` 和
> `docs/A05_device_steps.md`；GT7 真机步骤已保留，尚未执行，A05 不能写 PASS。



***

## 1. 本机构建与单测基线（已可复现）

构建环境（本机）：Windows 11 / JDK 21.0.8（VS 自带）/ Gradle 8.11.1 / AGP 8.7.3 /

Kotlin 2.0.21 / Android SDK platforms 35 + build-tools 35.0.0（AGP 自动补齐）。

命令（本机实际执行）：



```
$env:JAVA_HOME="D:\Program Files (x86)\Microsoft Visual Studio\Shared\Android\openjdk\jdk-21.0.8"
C:\Users\Lenovo\gradle-8.11.1-dist\gradle-8.11.1\bin\gradle.bat `
  -p C:\pdbuild-real\android :app:testDebugUnitTest :app:assembleDebug `
  --init-script C:\Users\Lenovo\.gradle\init.d\aliyun-mirror.gradle --console=plain
```

结果：



* `:app:testDebugUnitTest`：**28 tests, 0 failures**（2026-11-30 最终重跑）


  * `GeometryMathTest` 11

  * `StillCaptureMatcherTest` 9

  * `AssociationPolicyTest` 8

* `:app:assembleDebug`：**BUILD SUCCESSFUL**

* APK：`experiments/a04_build_evidence/app-debug-r12.apk`（最新 1,805,804 B，
  SHA-256 `094b5c7af37152a99d6684560203836498b36a5b129322c501875aa228c8d560`；
  该文件已在第 7 节真机复测后刷新）

* 原始日志：`experiments/a04_build_evidence/build_final_test_and_assemble.log`

  （原中文路径另有一次 `assemble_inplace_final.log`，BUILD SUCCESSFUL）

* 测试 XML：`experiments/a04_build_evidence/test-results/`

本机说明（不是仓库缺陷）：Gradle 8.11 的 test worker 在含中文的工程路径下会把

`@argfile` 类路径写成不可加载的路径，导致 `ClassNotFoundException: ...Test`；

同一份源码复制到 ASCII 路径（`C:\pdbuild-real\android`）后 27 个单测全部通过。

编译与 `assembleDebug` 在原中文路径下可正常完成。复现时建议用 ASCII 路径或在 CI 上跑。

Gradle 下载：官方 `services.gradle.org` 在本机过慢，实际使用

`https://mirrors.huaweicloud.com/gradle/gradle-8.11.1-bin.zip`（136,920,070 B，

与官方 HEAD 的 Content-Length 一致）。仓库不提交 `.toolchain`、`local.properties`。



***

## 2. F 项状态总表



| 项                               | 优先级        | 状态       | 证据等级                   | 本批改动                                                                                                                                                                                                                                                              | 剩余 / 真机动作                                                                             |
| ------------------------------- | ---------- | -------- | ---------------------- | ----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- | ------------------------------------------------------------------------------------- |
| F01 SharedCamera 首 resume       | P0         | PARTIAL  | RISK                   | `onConfigured` 只 setRepeating；`onActive` 才 resume，成功后 `setCaptureCallback`；事件日志 OPEN/CONFIGURED/ACTIVE/RESUME/CALLBACK\_REGISTERED                                                                                                                                | GT7/GT5 各 1 次冷启动 + 前后台，确认 callback 注册在 resume 之后                                      |
| F02 CameraConfig/JPEG 组合        | P0         | PARTIAL  | RISK                   | 不再强制覆盖 ARCore CameraConfig，改用默认并记录 `textureSize/imageSize`；JPEG 按 ≤12MP 选最大、全超限选最小；无组合支持则 `CAPABILITY_UNAVAILABLE`                                                                                                                                                | 每机型导出实际 config + surfaces，50 张复测                                                      |
| F03 display rotation 角度 / 常量    | P0         | PARTIAL  | CONFIRMED（JVM）         | `setDisplayGeometry` 只传 `Surface.ROTATION_*` 常量；JPEG orientation 用角度并区分前 / 后摄；单测覆盖正反摄                                                                                                                                                                             | T05 物理竖屏、反向竖屏、横屏各拍棋盘                                                                  |
| F04 Camera2Only 竖屏拉伸            | P0         | PARTIAL  | CONFIRMED（GT7 预览等比）         | 新增 `AspectRatioSurfaceView` 等比 Fit；从 `getOutputSizes(SurfaceHolder)` 选预览尺寸；竖屏按旋转交换显示宽高；记录 request/actual。2026-12-01 发现按视口选 2624x1200 会让 4:3 画面纵向压扁（方格 dx/dy=1.6428），改为固定 4:3 预览后 1920x1440、dx/dy=1.0055；见 `experiments/a07_2026-12-01_t05_calibration/` | GT5/GT7 竖屏棋盘，量像素比例与裁剪                                                                 |
| F05 AR\_EXCLUSIVE\_HANDOFF 非真独占 | P0         | PARTIAL  | RISK（代码）/ NOT\_RUN（真机） | 新增 `ArExclusiveController` + `ExclusiveArActivity`：普通 ARCore Session（非 SharedCamera）→ tracking → CPU image still；handoff 走 “GL 线程 pause/close ack → Camera2 → onClosed → 新 Session（epoch+1）”；模式页按钮改为进入该探针                                                         | GT5 先跑 E0–E6：独占 TRACKING、CPU image、handoff 前后 epoch trace；SharedCamera NO\_GO 时也必须能独占 |
| F06 owner / 完成屏障                | P0         | PARTIAL  | RISK                   | 三个控制器都改为 `onClosed`/GL ack 完成屏障；generation 守卫；handoff 删除 600ms 固定延时；`closeAsync` 不再用固定 sleep 当证据                                                                                                                                                                  | 快速进出、Home、旋转、锁屏、权限撤销、拍摄中退出；无 crash/ANR/ 泄漏；仍需统一 `CameraSessionCoordinator`            |
| F07 图像 - 元数据关联                  | P0         | PARTIAL  | CONFIRMED（JVM）         | 新增 `StillCaptureMatcher`：单在途、时间戳严格相等、图 / 结果任意顺序、重复 / 跨 captureId 忽略、超时 `valid=false`；三条路径共用                                                                                                                                                                       | 每模式 50 次唯一 capture\_id；图 / 结果 / 索引 / 哈希 / 尺寸一一对应                                      |
| F08 帧率与 CPU image 统计            | P0         | PARTIAL  | RISK                   | 分离 loopFrames 与严格递增 `uniqueCameraTimestamps`；记录 `trackingFailureReason`；新增按需 `acquireCameraImage` 探针与计数；诊断 2s 限频                                                                                                                                                  | 静止 / 运动 / 遮挡 / 低纹理 10 分钟，记录真实 fps、acquire/close 对账                                    |
| F09 时间关联                        | P0（本周最小隔离） | PARTIAL  | CONFIRMED（JVM）         | 新增 `AssociationPolicy`：同 epoch、TRACKING、同时钟域、pose 新鲜 ≤200ms、delta ≤40ms；reason 码齐全；`StillRecord` 时间戳改 null 语义                                                                                                                                                     | 混合时钟 / 旧 epoch/PAUSED/ 超时负例；A05 真实 fixture                                            |
| F10 复制与 Writer 背压               | P1         | PARTIAL  | RISK                   | 无正式请求不复制 JPEG；Writer 有界（4 任务 / 64MB）、可关闭、超限 BACKPRESSURE；诊断异步限频                                                                                                                                                                                                   | GT5/GT7 10 分钟 PSS/GC/ 温度 /backlog；20 次前后台线程数                                          |
| F11 StillWriter 成功语义            | P1         | PARTIAL  | RISK                   | tmp + `fd.sync` + 长度校验 + 同目录 rename；失败不 copyTo；写后 SHA-256 + 解码 bounds 得真实尺寸；索引失败写 `index_failed.jsonl` 并标 `FILE_ONLY_INDEX_FAILED`；重复 capture\_id 拒绝                                                                                                              | 磁盘满 /rename 失败 / 索引失败 / 崩溃恢复注入；3 张 + 50 次对账                                           |
| F12 能力探测 / 白名单                  | P1         | PARTIAL  | RISK                   | 权限实时检查；新增 arcore availability/service\_version、app\_version、supported/verified modes、preferred\_camera\_id；移除 RMX6688 白名单，改读 `verification.json` + run\_id；`ArAvailability` 区分 Checking/InstallRequested/Installed/Unsupported；无后摄返回 null，模式页 / 独占页显式失败，不再假设 ID=0 | GT5/GT7 各导出 capability；拒绝 / 检查中 / AR 缺失均能回 Camera2Only                                |
| F13 Headless 3A 收敛              | P1         | PARTIAL  | RISK                   | Headless 增加小尺寸 YUV analysis reader 做 AE/AF 预捕获，JPEG 只在正式快门出图；1.2s 有界超时；记录 AE/AF 状态                                                                                                                                                                                | 暗光 / 明亮 / 近远 / 运动，记录等待耗时与失败原因                                                         |
| F14 脚本与硬编码路径                    | P1         | PARTIAL  | CONFIRMED（脚本审阅）        | `gradle.properties` 去掉 `D:/pdtmp/jvm`；`tools/env.sh` 改为仓库相对路径、可选 `PDTMP`、`ADB_SERIAL` 与多机拒跑；脚本 OUT 改 `experiments/`；移除 “3 秒未新增再点一次”；长跑 11 次采样并校验 ≥600s、失败退出码                                                                                                      | 第二台干净电脑按 README 构建；双机 adb；慢保存不重复曝光                                                    |
| F15 相册导出 / 按钮布局（P2）             | P2         | DEFERRED | PLANNED                | 本批未做                                                                                                                                                                                                                                                              | A09/A12/A15；明确非 W1 门禁                                                                 |



***

## 3. F05 的真实链路（本批新增；真机结果见第 7 节）

新增文件：



* `ar/ArExclusiveController.kt`：普通 `Session`（不是 `SharedCamera`），

  `Config.DepthMode.DISABLED` + `LATEST_CAMERA_IMAGE` + `AUTO` 对焦；

  GL 线程 `update()`；CPU image 从同一 `Frame` 取得，逐帧记录

  `tracking/trackingFailureReason/poseValid/androidCameraTimestamp`；

  `closeAsync(onClosed(Boolean))` 只有 GL 线程 `pause()+close()` 的 latch ack

  才回 `true`，2s 超时回 `false`，不虚构释放。

* `capture/YuvToJpeg.kt`：`YUV_420_888` → NV21 → JPEG；先复制 plane 再关 Image。

* `ar/ExclusiveArActivity.kt`：真实状态机

  `IDLE → AR_RUNNING → CLOSING_AR → CAMERA2 → RESTORING`；

  handoff 只有在 `closeAsync(true)` 后才打开 `HeadlessStillCapture`，

  Camera2 `onFinished()`（`onClosed` 之后）才重建 AR，`epoch+1`；

  失败分支明确停在失败状态，不产生 capture。

* `AndroidManifest.xml` 注册 `.ar.ExclusiveArActivity`；

  `ModeRouterActivity` 的 Handoff 按钮改为进入该探针（不再直接 headless 拍一张）。

证据文件：`files/exclusive_ar/trace.jsonl`（设备内），事件包括

`AR_RESUME / AR_FRAME / AR_GL_CLOSED / AR_CLOSE_ACK`。

未完成：GT5 的 E0–E6 真机实验；`AR_HANDOFF` wire 命名与 D/11 号枚举确认

（当前仍用 `AR_EXCLUSIVE_HANDOFF` 兼容，未擅自改 wire）。



***

## 4. 关键源码改动清单

新增：



* `capture/GeometryMath.kt`

* `capture/StillCaptureMatcher.kt`

* `capture/AssociationPolicy.kt`

* `capture/YuvToJpeg.kt`

* `ar/ArExclusiveController.kt`

* `ar/ExclusiveArActivity.kt`

* `ui/AspectRatioSurfaceView.kt`

* `app/src/test/java/.../GeometryMathTest.kt`

* `app/src/test/java/.../StillCaptureMatcherTest.kt`

* `app/src/test/java/.../AssociationPolicyTest.kt`

重写 / 修改：



* `capture/CaptureModels.kt`：时间戳可空、epoch、match/AR 关联字段、actual 尺寸、持久化状态

* `capture/StillWriter.kt`：有界、sync、rename、SHA-256、解码校验、索引失败对账

* `capture/CaptureController.kt`：预览 / JPEG 尺寸选择、3A 预捕获、单在途 matcher、onClosed 释放

* `capture/CapabilityProbe.kt`：实时权限、ARCore 状态、verification.json、preferred camera

* `mode/HeadlessStillCapture.kt`：analysis reader + 3A、matcher、onFinished

* `mode/ModeRouter.kt` / `ModeRouterActivity.kt`：证据驱动路由、独占探针入口

* `ar/ArSharedCameraController.kt`：官方生命周期、display geometry 常量、unique ts、CPU probe、AssociationPolicy

* `ar/ArAvailability.kt`：Checking/InstallRequested/Installed/Unsupported

* `ar/ArProbeActivity.kt`：handoff 等 onClosed/onFinished，无固定 600ms

* `MainActivity.kt`、`res/layout/activity_main.xml`：AspectRatioSurfaceView、request/actual/match 展示

* `android/gradle.properties`：移除 `-Djava.io.tmpdir=D:/pdtmp/jvm`

* `android/tools/*.sh`：路径、serial、去重复点击、长跑时长与退出码

* `AndroidManifest.xml`：注册 ExclusiveArActivity

未提交 git：本机没有 git，仓库是浏览器登录后下载的 zip 副本；因此没有逐项 commit。

建议按任务书拆成以下提交（文件级 diff 已在工作区）：



1. `fix(camera): F07/F09 matcher + association policy + models`

2. `fix(camera): F04/F11/F13 controller/writer/headless`

3. `fix(ar): F01/F02/F03/F08 shared camera lifecycle`

4. `fix(mode): F05 exclusive adapter + F12 routing/capability`

5. `fix(tools): F14 reproducible scripts`

6. `docs: r12 remediation ledger`



***

## 5. 真机待跑清单（未跑，不得写 PASS）

设备：GT7 realme RMX6688 / Android 16 / ARCore 1.57.262640093（当前 `adb devices` 无设备）。



1. T01 冷启动 SharedCamera：确认 `onActive` 后才有 `CALLBACK_REGISTERED`。

2. T02 三条路径各 50 张：唯一 capture\_id、终态、文件 / 哈希 / 实际尺寸 / EXIF 一一对应。

3. T03 竖屏 / 反向竖屏 / 横屏 Camera2 预览：棋盘比例误差、裁剪范围、JPEG orientation。

4. T04 SharedAR 10 分钟：unique ts、CPU image 成功 / 关闭、PSS/GC/ 温度、writer backlog。

5. T05 标定板：四方向已补（见 §7.4 与 `experiments/a07_2026-12-01_t05_calibration/`）；仍缺边缘/多姿态畸变、CPU image 映射，不能写全 PASS。

6. T06 生命周期：快速进出、Home、旋转、锁屏、权限撤销、拍摄中退出。

7. T07 F05 独占：GT5 上 E0–E6；SharedCamera NO\_GO 时独占 TRACKING；handoff 前后 trace/epoch。

8. T08 故障注入：磁盘满、rename 失败、索引失败、慢保存、双机 adb。

GT5（RMX3823）由 B 侧记录：SharedCamera 下 `tracking=PAUSED`、`camTs` 不变、

`images=0`、竖屏预览拉伸；本批代码不能替代该机复测。



***

## 6. 已知遗留（诚实列出）



* 没有统一 `CameraSessionCoordinator`：F06 仍是三个控制器各自的屏障，跨控制器 owner 还没有单一状态机。

* F08 只做了 unique timestamp + 按需 CPU image 探针，没有把 CPU image 全量纳入 fps / 池统计。

* F11 没有磁盘满 /rename 失败 / 索引失败的注入测试；`StillWriter` 只有代码级保证。

* F14 脚本只做了静态修改，未在第二台机器和双机 adb 下实跑；`docs/A02_README.md` 仍保留旧 `04_端侧实现` 历史路径说明（历史证据未改）。

* F15 未做。

* 所有真机项均 NOT\_RUN；当前结论仍是 “W1 A01–A03 不能整体批准 GO”，直到第 5 节跑完。



***

## 7. GT7 真机验证（2026-11-30，r12 修复后）

设备：GT7 realme RMX6688 / Android 16 / SDK 36 / `3B1F5LE9ZUZ6VHKY`。
APK：`experiments/a04_build_evidence/app-debug-r12.apk`，1,805,804 B，
SHA-256 `094b5c7af37152a99d6684560203836498b36a5b129322c501875aa228c8d560`。
证据目录：`experiments/a05_device_t01_t08/`。

### 7.1 本批真机暴露并修复的问题

1. **新 session 没有重发 display geometry**：Home 恢复后 epoch=2 出现黑屏、
   `GEOMETRY_UNAVAILABLE`，事件里 epoch=2 没有 `DISPLAY_GEOMETRY`。
   修复：`createArSession()` 先清空 `lastRotation/lastGeometryW/H` 去重状态再发送。
   复测 epoch=2 有 `DISPLAY_GEOMETRY rotConst=0 surface=1280x2800`，相机可见、TRACKING。
2. **旧相机 onClosed / 关闭超时跨 epoch 污染**：handoff 后 epoch=3 仍出现
   `CAMERA_CLOSE_TIMEOUT`。修复：`closingGeneration` + generation 守卫，
   延迟超时仅在当前 close 事务内生效。复测无该事件。
3. **独占 AR 初次 resume 使用 0x0 surface**：`AR_RESUME epoch=1 0x0`。
   修复：start 时 surface 未就绪则记 `AR_WAIT_SURFACE`，等 `onSurfaceChanged`
   再 `setDisplayGeometry + resume`；复测先 `AR_WAIT_SURFACE 0x0`，随后
   `AR_RESUME_AFTER_SURFACE 2800x1280`。
4. **独占 AR handoff 恢复后 PAUSED**：epoch=2 创建后 `camTs=0`、uniqueTs 不增长。
   修复：新 session 重新 `setCameraTextureName(textureId)` 后再 resume；
   复测 epoch=2 `tracking=TRACKING`、camTs 持续递增。
5. **CPU image 编码失败**：`AR_CPU_ENCODE_FAILED`。根因是 YUV_420_888 最后一行
   色度 plane 可能被裁剪，旧代码要求整行 stride 导致直接返回 null。
   修复：按行 copy，越界色度用 128 补齐；复测 640x480 JPEG 54,955 B 成功。
6. **debug 构建无法 adb 拉起独占探针**：Manifest `exported=false` 被 shell 拒绝。
   修复：仅 `src/debug/AndroidManifest.xml` 把 ArProbe/Exclusive 覆盖为
   `exported=true`，release 仍保持 false。

### 7.2 T 项结果

| 项 | 结果 | 证据 |
| --- | --- | --- |
| T01 生命周期/几何 | PARTIAL–CONFIRMED | 竖屏冷启动 1280x2800 TRACKING 30–31 fps；Home 后恢复 epoch=2 且画面正常；锁屏/解锁 epoch=2；横屏 2800x1280、`rotConst=1`、预览无拉伸；截图 `t01_epoch2_after_resume_fixed.png`、`t01_after_lock_unlock.png`、`t01_landscape_sharedar.png` |
| T02 新鲜帧 | PARTIAL | `t02_ar_diag_after_landscape.json`：loop 2512 / uniqueCamTs 2173 / images 2339 / max_inflight=1 / 30.13 fps；尚无逐 JPEG 的 2D/3D 有效率拆分 |
| T03 连续 600s | CONFIRMED（时长）/ PARTIAL（场景） | 612.5s、11 次采样全程 TRACKING；loop 19,839、uniqueCamTs 18,903、30.13 fps；PSS 225→210 MB；温度 67.1→69.4°C（峰值 73.1）；`uv_ok=true`；低光/低纹理/遮挡未受控，不能据此写全 PASS |
| T04 50 次 still | CONFIRMED（SharedAR 路径） | 基线 171 行→221 行；新增 50 条，50 个唯一 capture_id/file；50/50 `EXACT_TIMESTAMP`、delta=0、`PERSISTED`、`APPENDED`；50/50 设备 SHA-256 与索引一致；`3840x2880` request、`2880x3840` actual、orientation=90；`t04_*` |
| T05 标定板/映射 | PARTIAL–CONFIRMED（四方向 + 重投影） | 标准 A4 10×7/18 mm 板，9×6 内角点；横屏 `4d05231a` 3840x2880/o=0、单应 2.315/PnP 2.039 px；竖屏 `227b4a6a` 2880x3840/o=90、1.141/1.411；反向竖屏 `f4a61ff0` 2880x3840/o=270、1.045/1.418；反向横屏 `9a301313` 3840x2880/o=180、0.917/1.550；固定硬件 K fx=fy=2620.3125，k1/k2 联合 RMS 1.50 px。预览修复前 2624x1200 方格 dx/dy=1.6426，修复后 1920x1440=1.0057。`dc13ef42` 首拍为 3840x2880/o=180 但板面 6×9，已作 invalid；`c4d3b311` 反光废片 5.87 px。仍缺边缘/多姿态畸变标定、CPU image，不能写全 PASS；见 `experiments/a07_2026-12-01_t05_calibration/` |
| T06 Shared handoff | CONFIRMED（SharedAR→Camera2→AR） | 221→222 行；`STOP epoch=1`→`DEVICE_CLOSED`→ Camera2 记录 `AR_EXCLUSIVE_HANDOFF` → `OPEN epoch=2`，约 1.4s；`t06_handoff_record.jsonl` |
| T06 独占 handoff | CONFIRMED（本机） | CPU 640x480 JPEG 成功（`AR_EXCLUSIVE_CPU`）；handoff 后 trace：`AR_GL_CLOSED`/`AR_CLOSE_ACK ok=true`/`AR_RESUME epoch=2 2800x1280`，epoch=2 TRACKING 持续增长；`t06_exclusive_*` |
| T07 故障注入 | PARTIAL–CONFIRMED（索引 ENOSPC、写盘失败） | 单测覆盖乱序、重复、错 captureId、超时、错 epoch、PAUSED、时钟域未知、delta 超窗；旧 `chmod 444` 索引 EACCES 已做；2026-12-01 新增：`index.jsonl -> /dev/full` 触发真实 ENOSPC，原图保留、设备 SHA-256 与 `index_failed.jsonl` 一致、`FILE_ONLY_INDEX_FAILED`，恢复后下张 `APPENDED`；目录 `chmod 500` 注入触发 `PERSIST_FAILED` 且索引不增。整盘满导致原图 ENOSPC、rename 失败单独隔离仍未做；见 `experiments/a06_2026-12-01_t07_faults/` |
| T08 干净构建 | PARTIAL（同机 clean copy） | 从仓库复制到 `C:\pdbuild-clean`（排除 build/.gradle），按 README 的 Gradle 8.11.1 + JDK21 构建，`clean :app:assembleDebug` BUILD SUCCESSFUL，APK 1,813,026 B / SHA-256 `19cacdd0f08e97da936d74615d4fde5e6447fb720fd45a4647d580627081cc86`；见 `a04_build_evidence/clean_build_r12.log`。**未在第二台电脑**，也未用 git clone |

### 7.3 2026-12-01 T07 补充

- 安装包：`app-debug.apk`，1,813,026 B，SHA-256
  `19cacdd0f08e97da936d74615d4fde5e6447fb720fd45a4647d580627081cc86`，
  `versionCode=7` / `versionName=0.3.1-a03`。
- **索引 ENOSPC**：把 `files/captures/index.jsonl` 替换为 `/dev/full` 符号链接后拍照，
  原图 `085eabb4...jpg` 3,852,750 B 保存成功，设备 SHA-256 与
  `index_failed.jsonl` 的 `bffa269e...` 一致；主索引仍 234 行，复核队列从 1 变 2 行，
  记录 `FILE_ONLY_INDEX_FAILED` / `FAILED`。恢复索引后下张 `80eba72a...` 为
  `APPENDED`，索引 235 行。
- **写盘失败**：`inotifyd` 在落盘事件期间把 `captures` 改成 `500`，UI 返回
  `失败[PERSIST_FAILED] 27a85800: 写盘/校验失败`，拍照前后索引均 234 行，未产生
  该 captureId 的正式原图。
- 证据：`experiments/a06_2026-12-01_t07_faults/`（UI dump、失败记录、原图、
  SHA-256、恢复记录、README）。
- 仍需补：整盘满导致原图写入 ENOSPC；rename 失败单独隔离。

### 7.4 2026-12-01 T05 补充

- 标准板：A4 横向 10×7 方格、9×6 内角点、单格 18 mm；第一次打印底部 100 mm 尺
  只有 97 mm，重打后实测 100 mm，本组使用标准板。
- 四个方向均以 `CAMERA2_ONLY`、`EXACT_TIMESTAMP`、`delta=0`、`PERSISTED` 落盘：
  - 横屏 `4d05231a`：3840×2880 / o=0，SB 9×6，单应 2.315 px，固定 K PnP 2.039 px；
  - 竖屏 `227b4a6a`：2880×3840 / o=90，SB 9×6，1.141 / 1.411 px；
  - 反向竖屏 `f4a61ff0`：2880×3840 / o=270，SB 9×6，1.045 / 1.418 px；
  - 反向横屏 `9a301313`：3840×2880 / o=180，classic 9×6，0.917 / 1.550 px；
  - 预览修复后补拍 `8f1cc0e8`：3840×2880 / o=180，1.008 / 1.540 px，still 未回归。
- K 由 CameraCharacteristics 推导：physical 8.192×6.144 mm、active 4096×3072、
  focal 5.59 mm → 3840×2880 帧 `fx=fy=2620.3125`、`cx=1920`、`cy=1440`。
  固定 K + k1/k2 联合估计整体 RMS 1.50 px（k1=0.0591，k2=-0.1617），但四张近正面图
  对畸变约束弱，不能当全画幅标定。
- **预览 F04 回归**：修复前选 2624×1200 预览，Camera2 scaler 把 4:3 画面纵向压扁，
  方格 dx/dy=1.6428；改为固定 4:3 预览后 1920×1440，dx/dy=1.0055。
  代码改动 `CaptureController` + 新单测；29 个 JVM 测试 0 failures；
  新 APK 1,813,026 B / SHA-256
  `a10382f2ef3fcca8500a936d9e593826b5524c001d10e3e225555174dbdfd55a`。
- **反向横屏首拍更正**：`dc13ef42` 的文件与索引都是 **3840×2880 / o=180**，不是竖幅；
  但棋盘检出为 **6×9**（板面轴向转 90°），与重拍 9×6 不一致。原因尚未隔离，
  已列为 invalid；不能拿它证明反向横屏通过，也不能写成“竖幅 buffer”。
- 反光废片 `c4d3b311`：9×6 单应 5.874 px、PnP 4.660 px，已废弃。
- 证据：`experiments/a07_2026-12-01_t05_calibration/`（原图、角点叠加、结果 JSON、
  设备索引、capability、修复前后预览截图、README、复现脚本）。
- 仍不能写 T05 全 PASS：缺画面边缘/多姿态畸变标定、每个方向只有一张采用图、
  `dc13ef42` 首拍原因未隔离、`CAMERA2_ONLY` 没有 CPU image 映射；
  JPEG EXIF Orientation 标签为 0（像素已转正，索引 `jpeg_orientation` 才是权威）。

### 7.5 2026-12-04 A04 FrameBundle / ImageLease

- 新增 `capture/FrameBundle.kt`：`FrameBundle` 对齐 `contracts/local_frame_bundle.sample.json` 和 11 号合同，包含 `frame_id`、`device_session_id`、`camera_session_epoch_id`、`calibration_epoch_id`、`ar_session_epoch_id`、`capture_mode`、`observation_purpose/request_id`、`FrameTiming`、`FrameGeometry`、`associations`、`quality`、`tracking_state`。`FrameBundle` 不含 `ImageLease` 字段；lease 仅本机传递，不进入 JSON/网络。
- 新增 `capture/ImageLease.kt`：引用计数 lease，`retain`/`close` 最后一个引用才归还 analysis slot；`ImageLeaseTracker` 记录 acquire/release/active/high water；`ImageLeaseGate` 保持普通分析 latest-only，退出/切后台 `stopAccepting()` 同时释放当前在途 lease。
- `CaptureController` 分析帧改为 `FrameBundle + ImageLease`，前 3 帧输出 `FRAME_BUNDLE` 日志，close 输出 `ANALYSIS_LEASE_STATS`；`MainActivity` / `OnDevicePoseObserver` 在推理 `finally` 关闭 lease。
- JVM：**14 个测试类、98 个测试、0 失败**（新增 `FrameBundleTest` 5 项、`ImageLeaseTest` 6 项；覆盖慢消费者、异常消费者、retain、200 次连续 acquire/release、gate 关闭释放当前 lease、bundle 不含 lease 字段）。
- GT7：`RMX6688 / Android 16 / SDK 36 / 3B1F5LE9ZUZ6VHKY`；APK 47,341,942 B / SHA-256 `9bc9f3bd3a81d4f40b65b2e8b5aac8b45b8a0e3da5a1543b411e0b3093186b2a`。两个前后台会话各采 3 条真实 `FRAME_BUNDLE`：`cam-0-epoch-1` / `ds-ffe827aa...` 与 `cam-0-epoch-2` / `ds-f02f070a...`；`geometry=640x480`、`orientation=0`、`clock=android_elapsed_realtime`、`capture_mode=CAMERA2_ONLY`、`purpose=ANALYSIS`。close 对账分别为 `38/38 active=0` 与 `50/50 active=0`，`high_water=1`、`dropped=0`。
- 证据：`experiments/a09_2026-12-04_a04_frame_lease/`（README、原始 logcat、`frame_bundles.jsonl`、UI 截图/XML、设备信息、JUnit XML）。
- **A04 整体仍记 PARTIAL–CONFIRMED**：真机慢消费者/异常消费者未单独注入，目前只有 JVM 覆盖；`calibration_epoch=cal-session-N` 是占位，A05 必须替换为真实 calibration epoch，当前 `mapping=HOMOGRAPHY:true` 仍沿用既有 identity 合同，不是新标定结果。

### 7.6 2026-12-05 A05 时间/几何映射（仅电脑侧）

- 新增 `capture/FrameTimingMapper.kt`：把 `Image.timestamp`、CaptureResult 的
  `SENSOR_TIMESTAMP` / exposure / rolling-shutter skew / ISO / AE-AF-AWB 状态映射为
  `FrameTiming`。只有 `SENSOR_TIMESTAMP` 与 image timestamp **精确相等**才填
  `sensorExposureStartNs` 和曝光字段；不提供 nearest/插值匹配。`compare()` 只允许
  同一 `clock_id` 内做有符号差值，跨域返回 `CLOCK_DOMAIN_MISMATCH` 且不输出 delta。
- 新增 `CaptureTimingBuffer`：有界保存最近 CaptureResult 快照，按 timestamp 精确查找；
  找不到时 `FRAME_TIMING exact=false`。`CaptureController` 已在预览 repeating request
  上挂 `CaptureCallback`，并在 close 输出 `FRAME_TIMING_STATS exact/miss/buffered`。
- 新增 `capture/CalibrationEpoch.kt`：`ImageIntrinsics`、`DistortionCoefficients`、
  `CalibrationProfile`。`CalibrationProfiles.T05_GT7` 的 epoch 为
  `t05-gt7-2026-12-01-partial`，`stillVerified=true`、`analysisVerified=false`；
  `analysisIntrinsics()` 在 analysis 未验证时显式返回 null。
- 新增 `capture/ImageGeometryMapper.kt`：按 orientation 计算 raw crop，再做归一化
  H；`pixelFormat=YUV_420_888`。只有 `analysisVerified=true` 才填 `intrinsics` 和
  `CALIBRATED`；当前 GT7 analysis 为 `GEOMETRY_ONLY`、`intrinsics=null`。
  `FrameGeometry` 增加 `pixelFormat`、`calibrationEpochId`、`intrinsics`、
  `distortionModel/Coeffs`、`mappingEvidence`。
- `CaptureController` 不再使用 `cal-session-N` 占位；GT7 的 analysis 记录会带
  `calibration_epoch=t05-gt7-2026-12-01-partial`，但 `mapping_evidence=GEOMETRY_ONLY`
  且 `intrinsics=false`，不能据此宣称已标定。
- `calibration_runs/t05_gt7_2026-12-01/` 保存 T05 的机器可读 epoch 和一份
  `analysis_geometry.sample.json`。后者显式标记
  `SYNTHETIC_GEOMETRY_EXAMPLE_NOT_A_DEVICE_CAPTURE`，不是 GT7 实拍帧。
- JVM：**16 个测试类、115 个测试、0 失败、0 skipped**（新增
  `FrameTimingMapperTest` 8 项、`ImageGeometryMapperTest` 9 项）。覆盖 exact/mismatch
  timing、跨 clock 不比较、buffer 淘汰、四方向 crop、90/270 逆变换、mirrored polygon、
  K 缩放/裁剪主点、aspect 不一致不盲缩放 K。
- APK：`app-debug.apk`，47,114,777 B，SHA-256
  `0bf2cc1a7fb411e448d3d350114e6999c3f332437c8d5e4f80b27e8d1dc8bd58`，
  `versionCode=8` / `versionName=0.3.1-a05`。
- **A05 仍记 PARTIAL（仅电脑侧）**：没有 GT7 的 CaptureResult 实帧、四方向/边缘/
  多姿态新拍、CPU image dump/mapping、转屏 display geometry 复测。手机侧步骤见
  `docs/A05_device_steps.md`；当前 Camera2 路径没有 analysis YUV dump，CPU image
  映射不能靠 still K 代替。

### 7.7 结论

本批把 F04/F06/F07/F11 在 GT7 SharedAR 路径上推进到有真机证据；
F05 独占 CPU + handoff 也在本机走通；T05 四个方向的标定板/重投影已补齐，
F04 预览非等比问题在 GT7 上复现并修复。A04 的 `FrameBundle` / `ImageLease`
已落地，JVM 98 tests 0 failures，GT7 双会话真实分析帧和 lease 对账已留证。
A05 电脑侧完成 `FrameTimingMapper` / `ImageGeometryMapper` / T05 calibration epoch，
当前 JVM **115 tests 0 failures**；APK 47,114,777 B / SHA-256
`0bf2cc1a7fb411e448d3d350114e6999c3f332437c8d5e4f80b27e8d1dc8bd58`，
`versionCode=8` / `0.3.1-a05`。A05 的 GT7 真机部分尚未执行，不能写 PASS。
仍不能整体 GO：T05 缺边缘/多姿态畸变标定与 CPU image 映射，反向横屏首拍 6×9
尚未隔离；T07 整盘满/rename 单独隔离、T08 第二台电脑/双机、GT5 E0–E6 仍未完成。
