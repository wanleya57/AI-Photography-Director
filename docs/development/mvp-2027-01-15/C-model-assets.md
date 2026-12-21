# C 侧模型资产登记与冻结（截至 2026-12-04）

> 依据：[C-vision.md](../../development/mvp-2027-01-15/C-vision.md)「验收与交付」第 2 条
> 登记表：`models/manifest.csv`（12 项，缺一不得进发布包）
> 本文只说明**每一项卡在哪**，不代替登记表。

## 现状

| 资产 | 用途 | 状态 | 卡点 |
|---|---|---|---|
| `pose_landmarker_full` | 端侧姿态 | `INTERNAL_ONLY`（hash 已核） | 权重级许可未确认，只能内部试点，不得进对外包 |
| `face_landmarker` | 眼部/脸状态证据 | `PENDING` | 未下载、未核 hash；本机 Smart App Control 拦截 MediaPipe 原生库，暂时无法本地跑 |
| `sdxl_base` | 云端生成底模 | `PENDING` | D/C 共同核 CreativeML OpenRAIL-M 使用条款 |
| `controlnet_openpose` | 姿势条件 | `PENDING` | 需要与 OpenPose-18 兼容的权重版本 |
| `ip_adapter_faceid` | 外观参考 | `PENDING` | 许可常含非商业限制，必须先确认用途 |

## 冻结口径

1. **端侧冻结的是"模型 + 依赖版本 + 阈值"三者**，只锁模型文件不算冻结：
   `mediapipe==0.10.20`、`pose_landmarker_full`（hash `4eaa5eb7…c4ad`）、
   `min_visibility=0.5` / `min_presence=0.5`（**未校准占位**）。
2. **`INTERNAL_ONLY` 的边界**：许可允许的内部试点可以用，**面向外部的包必须换获准资产**。
   演示视频与初赛交付包属于对外，若届时仍未获准，只能演示"换成本地规则/无模型"的降级路径，并在文案里说明。
3. **换模型即新版本**：任何权重、依赖或阈值变化都要新增 manifest 行与 `model_revision`，
   不得原地覆盖历史结果。

## 我不能自己解决的三件事

1. 权重级许可的**逐文件**确认（模型卡不等于权重许可）；
2. GPU 环境（云端生成三件套的真实可用性与耗时）；
3. 真实手机上的端侧频率/延迟实测（12/08 门禁要求）。

前两项需要 A/D 提供资源或授权结论，第三项需要设备。在此之前，登记表如实停在 `PENDING`，
**不填"已确认"来凑一个好看的交付**。
