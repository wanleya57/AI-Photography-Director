# GT7 真机证据（r12 / 2026-11-30）

设备：realme RMX6688（GT7），Android 16 / SDK 36，adb serial `3B1F5LE9ZUZ6VHKY`。
APK：`experiments/a04_build_evidence/app-debug-r12.apk`，1,805,804 B，
SHA-256 `094b5c7af37152a99d6684560203836498b36a5b129322c501875aa228c8d560`。

## 结论摘要

- **T01 生命周期**：竖屏 SharedCamera 冷启动 `1280x2800`、TRACKING 30–31 fps；
  Home 后恢复为 epoch=2 且画面/UV 正常；锁屏解锁为 epoch=2；横屏
  `2800x1280`、`DISPLAY_GEOMETRY rotConst=1`、预览等比。见
  `t01_epoch2_after_resume_fixed.png`、`t01_after_lock_unlock.png`、
  `t01_landscape_sharedar.png`。
- **T04 50 连拍（SharedAR）**：索引 171→221 行，新增 50 条全部唯一；
  50/50 `EXACT_TIMESTAMP`、`match_delta_ns=0`、`PERSISTED`、`APPENDED`；
  50/50 设备端 SHA-256 与索引一致；请求 `3840x2880`、实际 `2880x3840`、
  `jpeg_orientation=90`。见 `t04_index_after_50.jsonl`、`t04_device_sha256.txt`。
- **T06 SharedCamera handoff**：`STOP epoch=1 → DEVICE_CLOSED → Camera2 still →
  OPEN epoch=2`，新增一条 `AR_EXCLUSIVE_HANDOFF`，约 1.4 s。见
  `t06_handoff_record.jsonl`、`t06_handoff_after_closegen_fix.png`。
- **T06 独占 AR**：CPU image 640x480 JPEG（53,146–54,955 B，`AR_EXCLUSIVE_CPU`）；
  handoff 后 `AR_GL_CLOSED`/`AR_CLOSE_ACK ok=true`/`AR_RESUME epoch=2 2800x1280`，
  且 epoch=2 TRACKING 的 camTs 持续增长。最终 APK 记录见
  `t06_exclusive_final_records.jsonl`。
- **T05 方向 + 标定板**：reversePortrait 记录 `2880x3840 / o=270 / EXACT_TIMESTAMP`；
  2026-12-01 用 A4 10×7/18 mm 棋盘补齐四个方向，单应 RMS 0.917–2.315 px、
  固定 K 的 PnP RMS 1.411–2.039 px；预览曾出现 2624×1200 非等比压扁，
  已改为 4:3 预览并复测正方形。详见 `../a07_2026-12-01_t05_calibration/`；
  仍缺边缘/多姿态畸变标定，不能写全 PASS。
- **T07 索引失败注入**：`chmod 444 index.jsonl` 后拍照，文件保存成功但索引
  保持 230 行，`index_failed.jsonl` 记录 `FILE_ONLY_INDEX_FAILED`，文件
  SHA-256 与记录一致；恢复 600 后下一张 231 行 `APPENDED`。见
  `t07_index_readonly_capture.png`、`t07_failed_index_file_sha256.txt`、
  `t07_after_index_restore_record.jsonl`。2026-12-01 又补了 `/dev/full` 索引
  ENOSPC 与目录不可写写盘失败，见 `../a06_2026-12-01_t07_faults/`。
- **T03 600s**：`t03_longrun_samples.csv`，实际 **612.5 s**、11 个采样点；
  全程 `tracking=TRACKING`、`failure=NONE`，loop 19,839 / uniqueCamTs 18,903，
  30.13 fps；PSS 225,046→约 210,000 KB；CPU/GPU 温度 67.1→69.4 °C（峰值 73.1）；
  `uv_ok=true`、`cpu_images_acquired=0`。只代表常温桌面场景，不能替代
  低光/低纹理/遮挡矩阵。

## 本批真机修复

1. 新 session 强制重发 display geometry（Home 恢复黑屏）。
2. `closingGeneration` 隔离旧相机 onClosed/超时（handoff 后误报关闭超时）。
3. 独占 AR 等待 surface 就绪再 resume，避免 `setDisplayGeometry(0,0)`。
4. 独占 AR 新 session 重新 `setCameraTextureName`，修复恢复后 PAUSED/camTs=0。
5. YUV_420_888 最后一行色度裁剪容错，修复 `AR_CPU_ENCODE_FAILED`。
6. `src/debug/AndroidManifest.xml` 仅 debug 导出两个探针 Activity，release 不变。

## 判读注意

`uiautomator dump` 在 OEM 启动窗口/快照未移除时可能返回旧画面文本；本批两次
出现“UI 仍显示旧 AR 错误”，但同一时刻 `screencap` 与 `adb logcat` 均为
`AR TRACKING`，`ar_events.log` 也是成功事件链。**以 screencap + 事件日志为准**，
不能仅用 uiautomator 的 TextView 文本判失败。

## 尚未覆盖

- T05：四方向标定板与重投影已补（见 `../a07_2026-12-01_t05_calibration/`）；
  仍缺画面边缘/多姿态畸变标定、CPU image 映射，且反向横屏首拍 6×9 异常未隔离。
- T07：索引只读/恢复、`/dev/full` 索引 ENOSPC、目录 500 写盘失败已做；整盘满导致
  原图 ENOSPC、rename 失败单独隔离仍未做；JVM 语义单测见台账。
- T08：未在第二台电脑 clone/build；本机 clean copy 构建成功，见
  `../a04_build_evidence/clean_build_r12.log`；未做双机 adb。
- GT5（RMX3823）E0–E6 未复测。
