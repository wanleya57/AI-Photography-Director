# AI Photography Director

## AI 空间摄影导演

以手机摄像头和端侧视觉辅助实拍的摄影应用。当前交付聚焦固定机位下的单人自拍引导。

## 项目目标

- 用本人全身照、现场画面和所选姿势生成云端预览，再在目标 Android 真机上贯通语音站位提示、倒计时、原片拍摄与选片。
- 用同机定时自拍做真人对照，报告成片偏好、完成率、拍摄耗时和引导失败。

## 团队分工

| 成员 | 负责方向 | 开发分支 |
|---|---|---|
| A | 相机、预览素材入口、真实分析帧及原片 | `dev-a` |
| B | 端侧站位引导、稳定性与空间试验 | `dev-b` |
| C | 端侧视觉、姿势及生成质量、真人盲评 | `dev-c` |
| D | 云端预览接入、单机任务流程、APK 集成与演示 | `dev-d` |

## 项目目录

- android/：Android 客户端
- backend/：后端服务
- algorithms/spatial/：空间几何与定位算法
- algorithms/planning/：主动摄影决策算法
- algorithms/vision/：多模态视觉理解
- algorithms/enhancement/：个性化影像处理
- contracts/：统一接口与数据协议
- experiments/：实验代码及评估
- tests/：自动化测试
- deploy/：部署配置
- docs/：技术规范及开发指南

## Git 协作规范

- main：稳定发布分支。
- develop：公共开发与集成分支。
- dev-a、dev-b、dev-c、dev-d：个人开发分支。
- 禁止未经团队确认直接修改 main。
- 个人功能完成并通过测试后，通过 Pull Request 合并至 develop。
- 公共接口修改必须提前通知相关成员。
- 禁止提交密码、API Key、模型权重、大型数据集及未经授权的人像照片。

## 技术路线

首版采用 Android、Kotlin、Camera2 与端侧视觉执行实拍。云端 GPU 生成姿势预览。ARCore 支持空间原型，Python 支持离线参考和实验分析。

## 技术文档

[2027-01-15 实拍 MVP 执行方案](docs/development/mvp-2027-01-15/README.md)是本期的功能范围、总体框架、团队分工和验收入口，含四份可直接交给 AI 的任务。

旧项目书的产品范围、排期和分工，以及旧操作手册与 W1 作战清单，已停止作为本期执行依据。[旧操作手册状态](docs/handbooks/README.md) · [r12 技术与验收档案](docs/specifications/README.md) · [A 组相机实现与真机记录](docs/A02_README.md)

## 项目状态

目标交付日期为 2027 年 1 月 15 日。目前已有相机原型和视觉、空间组件，单机实时引导与真人对照待集成验证。
