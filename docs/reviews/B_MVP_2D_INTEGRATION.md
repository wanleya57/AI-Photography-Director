# B 组 2D 引导接入与回放

基线为 dev-b 的 7d0657c。端上帧判定在 Framing2DGuidanceEngine，Android 对外入口为 LiveGuidance。Python 用于离线回放。相机分析流、姿态推理、TTS 播放、拍摄事务和云 GPU 仍需对应模块接线。

## A/C/D 调用约定

1. 用户明确开始后，在主线程调用 `start(target, cameraEpochId)`。保存返回的 GuidanceRound。把它随每一帧一起提交给视觉推理；异步回调向 `update(originalRound, observation)` 传回提交时的对象。改选目标时重新 start，取消、后台、重开相机时立即 reset。D 维护 session 内的目标版本和操作轮次。
2. A 提供与 elapsedRealtimeNanos 可比较的采集时间、时钟域和相机 epoch；C 明确给出最终图像的镜像语义、主体状态、双肩的 presence、visibility、valid，髋可缺失。目标默认需要姿势判定，未评估时暂停倒数。仅验构图的试点显式选 `requirePoseAssessment=false` 并记录试验模式。
3. 在主线程的 onDecision 回调及时处理 abortCountdown 与 flushSpeechQueue。准备播放时使用 `takeSpeech(round, decision)`，每条最多取得一次。将 SpeechCommand.utteranceId 原样传给系统 TTS，在设备 onStart 回调调用 `recordUtteranceStarted`。按轮导出 `toCsv()` 和 `utteranceStartsCsv()`，两表用 round_id/frame_id/utterance_id 关联。onStart 记录系统启播，蓝牙或扬声器的实际可听延迟要现场测。
4. 只有 `countdownPermit(round)` 返回的连续有效许可才能启动倒数。结束时在主线程调用 `canCapture(permit, currentCameraEpochId)`。D 随授权、当前 epoch 和有效期将请求交同一 Camera2 owner，A 在硬件提交处仲裁取消、时效和重复请求。B 的判断不代表 JPEG 已落盘。
5. 构造 CloudPreviewTargetPayload 时提供本次唯一 requestId 和实际人物照、现场图版本。更换裁切或机位应换现场图版本。用当前 payload 核对完整返回字段，缺失或迟到结果不得覆盖当前预览。

## 采样和倒数

默认要求至少 3 个有效样本、跨度至少 450ms、相邻采集间隔至多 400ms、肩中心横纵峰峰值各不超过 0.035。肩宽相对本次站稳起点变化超过 10% 即重建稳定窗，这个初值待 GT7 标定。C 须在裁切、旋转或标定变化时递增 geometryRevision。新鲜度按采集时间计算，默认上限 350ms。原始点越框立即取消拍摄资格；持续小偏差会产生微调提示。反向时撤销旧方向，连续观测且冷却结束后才播反向口令。进框后的“停住”可打断移动口令。达到 READY 后由 D 播倒数，B 停发“停住”，避免在数字中间插话。

3 FPS、每帧推理 120ms 的合成回放中，采集序列可在 666ms 达到稳定，但每个决策只剩 230ms 可用，下一次返回约在 333ms 后。LiveGuidance 返回 insufficient_fresh_coverage，D 应提示处理速度不足并提供用户确认的定时单拍。6 FPS、120ms 回放可以完成连续 3 秒倒数。真机门槛须用目标设备的帧间隔和延迟校准。

## 复核

从仓库根目录运行 `python -m pytest`。在 android 目录用 Gradle wrapper 运行 `:app:assembleDebug :app:testDebugUnitTest`。若本机无仓库配置的 Windows 临时目录，在命令行覆盖 org.gradle.jvmargs 和 kotlin.daemon.jvmargs 的 java.io.tmpdir。回归覆盖出框、运动、断帧、目标改选、取消、过期回调、相机重开、语音反转、低帧率与盲评缺票。12/08 的 GT7 验收另交实际语音、同帧时间记录、授权请求及可解码 JPEG。
