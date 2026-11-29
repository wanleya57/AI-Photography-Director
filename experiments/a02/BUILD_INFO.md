# 构建信息 — W1 / A01

- 日期：2026-11-28
- 工程：`04_端侧实现/android`
- 变体：debug
- 包名：`com.dafeiyu.photodirector`
- versionName：`0.1.0-w1`（versionCode 1）
- minSdk / targetSdk：26 / 35
- compileSdk：35，build-tools 35.0.0
- JDK：Temurin 17.0.21.1
- Gradle：8.11.1
- AGP / Kotlin：8.7.3 / 2.0.21

## 命令

```bash
source 04_端侧实现/tools/env.sh
cd "$PROJECT"
./gradlew :app:assembleDebug
```

结果：`BUILD SUCCESSFUL`，33 个 task。

## 产物

| 文件 | 大小 | sha256 |
|---|---|---|
| `out/app-debug-w1-20261128.apk` | 852,487 B | `9b53ee503240389722a499f9e26fa599a209484c80ddce934e242f3bdcb58446` |

## 已知限制

- 仅实现 `CAMERA2_ONLY`；SharedCamera / handoff 未开始（A02/A03）。
- 无真机验证，A01 的权限、预览、连拍、SHA256 项均 **NOT_RUN**。
- `createCaptureSession(List, ...)` 为 deprecated API（编译警告），A02 接入 ARCore 时统一换 `SessionConfiguration`。
- 未写单元测试（`testDebugUnitTest` 为 NO-SOURCE）；A08 账本测试在 W3 补。
