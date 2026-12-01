# GT7 T07 故障注入补充（2026-12-01）

设备：realme RMX6688（GT7），Android 16 / SDK 36，adb serial `3B1F5LE9ZUZ6VHKY`。
安装包：`android/app/build/outputs/apk/debug/app-debug.apk`（source commit `576450a`），
1,813,026 B，SHA-256 `19cacdd0f08e97da936d74615d4fde5e6447fb720fd45a4647d580627081cc86`；
`versionCode=7` / `versionName=0.3.1-a03`。

本目录只记录 T07 的数据/索引失败注入；T05 标定板、T08 第二台电脑仍未完成。

## T07-A 索引 ENOSPC：`/dev/full`

`StillWriter.appendIndex()` 用普通 `appendText` 写 `files/captures/index.jsonl`。把该文件
替换为指向 `/dev/full` 的符号链接，写入会返回 ENOSPC，但原图仍应保存，并落到
`FILE_ONLY_INDEX_FAILED` 复核队列。

操作：

```text
run-as com.dafeiyu.photodirector cp files/captures/index.jsonl files/captures/index.jsonl.bak
run-as com.dafeiyu.photodirector rm files/captures/index.jsonl
run-as com.dafeiyu.photodirector ln -s /dev/full files/captures/index.jsonl
# 点“拍照”
```

结果（`t07_index_enospc_ui.xml`）：

```text
已保存 #4 085eabb4-a1a5-4654-b98a-f63fdc7fc6f9.jpg
request=3840x2880 actual=2880x3840 3.7MB ISO=441
match=EXACT_TIMESTAMP valid=true index=FAILED
sha256=bffa269e1b8f5a16…
```

`index_failed.jsonl` 新增一条（`t07_index_failed.jsonl` 第 2 行）：

- `capture_id=085eabb4-a1a5-4654-b98a-f63fdc7fc6f9`
- `persistence_state=FILE_ONLY_INDEX_FAILED`
- `index_state=FAILED`
- `sha256=bffa269e1b8f5a164d759f582a63eb07278024d10d03837a0893be2e96defccc`
- `size_bytes=3852750`
- `capture_mode=CAMERA2_ONLY`

设备端 `sha256sum` 与记录一致（`t07_index_enospc_sha256.txt`）；原图已拉回
`t07_index_enospc_original.jpg`（3,852,750 B）。

索引计数：正常索引 234 行，失败后仍 234 行；`index_failed.jsonl` 从 1 行变 2 行。
恢复 `index.jsonl.bak` 后再拍一张，得到 `#5 80eba72a... index=APPENDED`，索引 235 行
（`t07_index_recovery_ui.xml`、`t07_index_recovery_record.jsonl`）。

结论：索引写入 ENOSPC 时**原图保留、索引显式失败、复核队列落盘、恢复后继续追加**，
符合 F11 的“不掩盖失败、跨资源不宣称原子”的约定。

## T07-B 写盘失败：目录不可写注入

用 `inotifyd` 监听 `files/captures`，在拍照落盘事件期间把目录改成 `500`，让
`FileOutputStream`/`renameTo` 路径失败。复现时 UI 为：

```text
失败[PERSIST_FAILED] 27a85800: 写盘/校验失败
```

`t07_writefail_ui.xml` 是当时的实时 `uiautomator` dump。该次拍照前后
`index.jsonl` 都是 234 行，没有新增原图，也没有把半成品写成正式记录。

限制：这是目录权限注入，能证明 `persist()` 失败时返回 `PERSIST_FAILED` 且不污染索引；
由于 `chmod` 与 `tmp` 创建/rename 的竞态，本次**没有单独隔离 rename 失败**，也**没有
填满整盘**制造原图 ENOSPC。因此 T07 仍不能写成“磁盘满/rename 全通过”。

## T07-C JVM 语义测试

`app/src/test/.../StillCaptureMatcherTest.kt` 等 28 个 JVM 单测通过（8 + 11 + 9，
0 failures），覆盖乱序、重复、错 captureId、超时、错 epoch、PAUSED、时钟域未知、
delta 超窗；见 `../a04_build_evidence/test-results/`。

## 尚未覆盖

- T05：没有标定板/非对称标记，未做重投影/映射误差；只有方向、尺寸、EXIF。
- T07：整盘满导致原图写入 ENOSPC、rename 失败单独隔离，仍未做。
- T08：未在第二台电脑 clean clone/build，未做双机 adb。
- GT5（RMX3823）E0–E6 未复测。
