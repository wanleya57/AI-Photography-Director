# S06 无 Depth 人物地面接触点

参考实现：`algorithms/spatial/ground_contact.py`，遵循 r12 的 02、11、13 号规范。它输出 A_MAP 中的**接地点**、相机到接地点的斜距及一阶协方差，缺失证据时返回空值和原因；仅有效、关联的图像可以独立输出 C_CV 单位 bearing。

## 输入边界

- 01/03 的适配层需提供相同 image/frame/calibration/camera-session/pixel-space 的去畸变像素和 K。裁剪缩放要同步更新 K，旋转/镜像、非线性畸变和可信图像区域应在适配层处理；本参考只接受已验证的 rectified pinhole 像素。脚踝不等价于已确认的脚底接地点。
- 位姿为 `T_map_from_camera_ar`，当前设备会话、AR session、map epoch、anchor 必须一致。所有时间戳需提前映射到同一个 DEVICE_MONOTONIC clock，时间不确定性包含映射误差。平面年龄相对图像采集时刻判定，观测年龄相对当前时刻判定。
- 地面语义、接地、可见性、尺度、位姿关联和支持多边形由上游独立证据提供。支持区域采用 A_MAP 中已验证的严格凸多边形；凹多边形必须由上游提供可信凸子区域，禁止直接用凸包填充未知区域。
- `joint_covariance` 是 `[C_x,C_y,C_z,r_x,r_y,r_z,n_x,n_y,n_z,d]` 的 10×10 联合协方差。`C`、`d` 用米，`r`、`n` 为单位向量的局部一阶环境坐标扰动。上游需传播像素、内参、位姿（含旋转）、平面参数及相关项；未知协方差传 `None`。本模块不估计实际噪声，也不假设独立或零噪声。
- 误差传播及支持区域边缘检查是局部一阶近似，边界本身的误差需由上游收缩可信区域。`uncertainty_sigma_multiplier` 是配置的标准差裕量，不是已验证的置信覆盖率。实际阈值由 PoC-02 开发集校准后锁定，配置 `calibrated=False` 为默认值。

## 复现

从仓库根目录运行：

```powershell
python -m experiments.demos.spatial.s06_ground_contact.demo_angle_noise
python -m pytest tests/test_ground_contact.py tests/test_b_offline_integration.py
```

噪声实验固定相机高度 1.5m、角度噪声标准差 0.5°、每档 10000 次、随机种子 20261130。`true_m` 和误差为水平距离，`coverage` 是合成样本通过示例门禁的比例。示例阈值为 incidence sine 0.05、最大位置标准差 0.2m、3 倍标准差裕量，不参与产品验收。实验只传播角度噪声，缺少实际 AR 漂移、平面、关键点与标定误差；真实定位精度和区间覆盖仍为 NOT_RUN。

02 的 metric_valid 只代表人物接地点在配置和证据下可用，不证明路径安全，也不独立授权 04 移动或 06 快门。PoC-02、H1/H2 及 09 权限链仍需分别验证。

## PoC-02 Android 静态实测（Depth 关闭）

使用主仓库的 SharedCamera Debug 探针。它通过人工点击采集相机局部 C_AR 射线与水平平面几何，当前仅用于静态标定。用固定支架保持相机及标记静止，等跟踪和预览稳定后点击；记录 UUID 和终态。移动相机、移动目标、显示方向变化均需单独验证帧关联后才可开展。水平向上平面可能是桌面，地面语义需人工独立核实。

日志区分 GL 已提交的预览帧与实际处理帧（并未确认屏幕呈现时间），检查帧序、视图尺寸、旋转、UV、像素往返及两帧位姿变化。当前 500 ms 等待上限、2 cm 平移差和 2° 旋转差只作为静态采集的诊断筛选参数，尚未标定，也不证明目标静止或像素与曝光严格关联。

### 构建、安装和启动（PowerShell）

启用手机 USB 调试，解锁并授权计算机，确认安装了兼容的 Google Play Services for AR。以下从仓库根目录执行，示例 SDK 路径按本机配置调整：

```powershell
$adb = 'E:\android_studio_sdk\platform-tools\adb.exe'
& $adb devices -l
Push-Location android
.\gradlew.bat :app:assembleDebug --offline --console=plain
Pop-Location
& $adb install -r android/app/build/outputs/apk/debug/app-debug.apk
& $adb shell am start -n com.dafeiyu.photodirector/.ar.ArProbeActivity --ez poc02 true
```

仅在 `devices -l` 显示目标设备为 `device` 时继续。多设备时为每个 adb 命令加 `-s <serial>`。允许相机权限，等待跟踪稳定，逐次点击实际地面标记（或负例目标），等采样完成提示再开始下一次。先核对屏幕预览与实际地面标记对应关系，若出现裁剪、旋转或映射异常，记录失败场景并停止用其估计距离。

若 SharedCamera 探针无法获得持续更新的相机帧，可显式开启 Debug-only 独占 ARCore 对照实验（禁用 JPEG 拍摄及 handoff）：

```powershell
& $adb shell am start -n com.dafeiyu.photodirector/.ar.ArProbeActivity --ez poc02 true --ez poc02Exclusive true
```

通过 `adb shell run-as com.dafeiyu.photodirector cat files/ar_diag.txt` 查看 `trackingFailureReason`、`poc02CameraMode`、有效新帧数、重复帧数、无效时序帧数及最近有效新帧年龄。日志扩展字段 `x_camera_session_mode` 标记 `SHARED_CAMERA` 或 `ARCORE_EXCLUSIVE`（旧记录无此字段）。两种模式应按独立会话归档和分别评估，独占模式的几何结果不能作为 SharedCamera 兼容性验收证据。

### 独立真值及数据归档

`CANDIDATE` 日志可包含可选诊断扩展 `x_hit_distance_comparison`。它在同一 ARCore 帧内记录屏幕 HitTest 的相机局部命中点及其光心欧氏距离，并使用图像内参构造单位射线、以相机光心为起点执行显式射线 HitTest。显式结果仅匹配原屏幕命中的同一 Plane，另记录是否位于平面多边形内。结合原始 `hit_distance_m` 和离线 CPU 射线—平面求交可比较四种距离及三维命中位置。缺失扩展、未命中同一平面或诊断异常均保留为缺失证据，不改变原采样终态或产品门禁；四种距离均为内部几何对照，不属于独立真值，也不预设固定补偿量。

1. 使用固定支架、卷尺或独立测距设备测量相机光心到标记的斜距，记录手机外壳测量点的光心偏移、测量精度及方法。也可用独立测得的高度和水平偏移计算斜距。`hit_distance_m` 来自 ARCore，仅用于内部交叉检查，禁止作为真值。
2. 为不同高度、俯角、距离、光照和设备设置预先制定场景；包括桌面、遮挡、未接地、斜面、近平行和跟踪丢失负例。重复点击记录人工像素误差；区分重复点击与独立采集会话，避免把重复样本视为独立观测。
3. 按独立 AR session 预先划分 dev/test，不能将同一 session 拆到两个集合。记录设备型号、系统版本、ARCore 服务版本、相机配置、摆放方式、场景、测距方法与不确定性、APK 和 Git 版本。测试集阈值锁定后再评估，不用测试集回调。
4. 复制 `truth_template.csv`，每个日志 UUID 一行，包括拒绝、超时、错误样本。`expected_valid` 表示独立评估标签，`contact_confirmed` 和 `plane_ground_confirmed` 是人工证据输入，三个字段均为 0/1。正样本需填写独立正斜距（米），负样本可以留空。若现场有请求未能写入日志，也须在独立实验记录中标出，不应将日志内分母解释为全部尝试次数。

最后一次点击收到终态后停止探针并导出应用私有日志。使用 Python 二进制写入保留 UTF-8 原始数据，避免 PowerShell 重定向改变编码。下面的实验 ID 应替换为未使用的唯一值，原始样本文件不会被覆盖：

```powershell
$run = 'data/raw/spatial/poc02/experiment_001'
$python = 'D:\MINICONDA\envs\spatiallab\python.exe'
New-Item -ItemType Directory -Path $run -Force
& $adb shell am force-stop com.dafeiyu.photodirector
& $python -c 'import subprocess,sys; from pathlib import Path; data=subprocess.check_output([sys.argv[1], "exec-out", "run-as", "com.dafeiyu.photodirector", "cat", "files/poc02.jsonl"]); assert data.strip(); Path(sys.argv[2]).open("xb").write(data)' $adb "$run/samples.jsonl"
if (-not (Test-Path "$run/truth.csv")) {
    Copy-Item experiments/demos/spatial/s06_ground_contact/truth_template.csv "$run/truth.csv"
}
```

导出后核查 UUID、数量和 JSONL 完整性。日志为追加模式，开始新实验前须先完整归档旧日志；仅在确认归档成功且不再需要手机端旧日志时，才使用 `adb shell run-as com.dafeiyu.photodirector rm files/poc02.jsonl` 清理。原始数据与报告保存在被 Git 忽略的 `data/raw/`，不提交真实人物媒体或私人信息。真实数据缺失时保持 NOT_RUN。

### 离线评估

#### 跨帧空间诊断（Debug-only）

`x_spatial_diagnostic` 记录同帧 Plane 清单（Session 内稳定 ID、tracking、合并父 ID、世界/相机/Anchor 坐标中的几何）、选中 Plane、诊断 Anchor ID、map epoch、相机与 Anchor tracking 和事件。每个 HitTest 候选的 `x_plane_id` 可与清单关联。Plane ID 仅在同一 Session 内有效；合并后的几何仍需按父 ID 追踪。保留首个可用命中的 Plane-attached Anchor，直到 Session 关闭时 detach；其源平面可能是桌面，不能视为独立确认的地面。

相对位姿使用同一 ARCore 帧的 `T_anchor_from_camera = inverse(T_world_from_anchor) · T_world_from_camera`，四元数顺序为 `[x,y,z,w]`。`anchor_reference_delta` 的 `translation_anchor_xyz_m` 是相对首次可用位姿在 Anchor 坐标中的有符号位移。跟踪中断、帧间隔过长、时序错误或观察异常会取消参考连续性确认，停止输出跨中断参考位移；仍可记录当前同帧相对位姿供分析。`map_epoch_id` 为该诊断 Anchor 的身份范围，不能据此确认 ARCore 内部地图连续性。

事件包含相机/Anchor tracking 变化、Plane 切换、Anchor 创建/失败、帧时序和间隔异常、世界/相对位姿跳变及观察错误。2 cm、2° 和 250 ms 为未标定的诊断阈值，真实运动亦可能触发跳变。事件计数随下一次成功写入的采样保存，单个采样最多附 64 条详情；最后一次点击后的尾部事件可能未落盘。该扩展不改变候选选择、采样终态或米制门禁。

```powershell
& $python -m experiments.demos.spatial.s06_ground_contact.audit_spatial_diagnostics "$run/samples.jsonl" --out "$run/spatial_audit.json"
```

审计按 Session 统计 Plane 切换与距离范围、Anchor 身份、事件、结构有效样本及同帧 SE(3) 重算残差。旧日志缺少扩展仍可读取。残差反映坐标变换的一致性，实际定位精度须使用独立真值验证。已知位移实验须先在同一 Session 中确认目标平面和 Anchor 可用，再记录基准与移动后样本。

新增 `reference_plane_policy` 为并行诊断策略，以首个诊断 Anchor 的源平面为参考，沿 `subsumed_by` 解析当前根平面，并仅使用本帧 ELIGIBLE 命中。策略状态为 REFERENCE_MATCH、AMBIGUOUS_REFERENCE_HIT、REFERENCE_NOT_IN_HIT、REFERENCE_UNAVAILABLE、REFERENCE_CONTINUITY_LOST、UNRESOLVED_CANDIDATE 或 NO_REFERENCE。只有 REFERENCE_MATCH 表示单一参考平面命中；其他状态保留拒绝原因，不静默替换参考。reference_hit_index 是诊断证据，即使非 MATCH 状态也可能存在，不代表接受。原采样仍按旧协议选首个合格命中，便于对照。离线审计可重放旧版诊断日志，并核对新版设备策略结果；同时报告独立水平根平面的世界 Y 高度跨度（全清单和当前合格候选）。这只是多平面冲突证据，不证明哪个平面是真实地面。

新增 ANCHOR_WORLD_POSE_JUMP 与 JOINT_POSE_JUMP 事件，后者在世界相机、Anchor 世界位姿和 Anchor-relative 位姿均有相邻有效帧时记录三者的阈值判定。共同变化可能来自地图修正，单一跳变也可能是实际运动，故事件不直接判定定位失败，不启用米制门禁。

`equation_anchor` 记录 Anchor 坐标中的有向平面方程 `n·x + d = 0`（单位法向 `normal_xyz`、偏置 `offset_m = -n·p`）以及相机中心有符号距离 `camera_signed_distance_m`。离线审计独立由世界位姿重建方程并核对设备字段；历史日志也可重建。`anchor_root_plane_stability` 仅聚合同一 Session 中参考连续性确认时的独立水平根平面，按根 ID 分别报告偏置范围、相对首次法向的最大夹角及相机有符号距离范围。合并后的新根单独统计，重复帧不重复计数。偏置受法向变化影响，相机距离也受真实相机运动影响，均不可直接解释为物理漂移精度。设备方程比对的 1e-4 数值容差用于序列化与重算一致性检查。

JOINT_POSE_JUMP 进一步记录相机和 Anchor 世界位姿增量、固定上一帧 Anchor-relative 相机位姿时的预测相机增量及实际相机与预测相机的位姿残差。预测公式为 `T_world_from_anchor(t) · T_anchor_from_camera(t-1)`，适用于平移及旋转的共同坐标变化。离线 `sampled_pose_change` 对连续性确认且时间递增的相邻有效采样记录独立重算同样的量，报告配对数、最大采样时间间隔及各增量的最大值；它使用点击采样间隔，无法替代相邻 ARCore 帧事件。残差小只表示共同变换假设与观测一致，无法单独证明地图修正或真实相机静止。

实现参考（两个项目的源码均为 Apache-2.0）：

- [Google ARCore HelloArRenderer.kt](https://github.com/google-ar/arcore-android-sdk/blob/204ddfd1715eb0cb775bf7528c9aee9d93cd4d4a/samples/hello_ar_kotlin/app/src/main/java/com/google/ar/core/examples/kotlin/helloar/HelloArRenderer.kt) 使用 tracking、平面多边形判断、HitResult 创建附着 Anchor、限制 Anchor 数量并 detach；`PlaneRenderer.java` 跳过未跟踪和已合并平面。探针保留一个参考 Anchor 并记录所有平面的合并关系供审计。
- [SceneView AnchorNode.kt](https://github.com/SceneView/sceneview-android/blob/53fdfc76804bd4c6fc953e4e5c329a7f5e3a29d2/arsceneview/src/main/java/io/github/sceneview/ar/node/AnchorNode.kt) 在 TRACKING 时更新 Anchor pose，处理 detach 和 Session 关闭，并沿 `subsumedBy` 追踪父平面。本探针显式记录 tracking 中断与合并关系，禁止静默替换参考 Anchor。未引入 SceneView 依赖或复制其代码。

#### 独立真值评估

填写真值 CSV 后运行：

```powershell
& $python -m experiments.demos.spatial.s06_ground_contact.evaluate_poc02 "$run/samples.jsonl" "$run/truth.csv" --split dev --min-incidence 0.05 --out "$run/dev_report.json"
```

`0.05` 为示例 incidence sine 阈值，未标定。开发集确定阈值及误差模型后，固定代码版本与阈值，用 `--split test` 输出独立测试报告。报告包含场景分组、原始斜距误差 P50/P90、人工证据与几何门禁条件下的覆盖率、拒绝率及接受后误差。人工确认参与拒绝，因此不能据此宣称自动遮挡、接地或地面识别性能。日志以 ARCore 帧时钟和设备单调时钟分别记录，未建立 ClockMap，接收时间不等价于曝光时间。

该探针只验证 C_AR 局部斜距诊断。A_MAP 三维误差、短轨迹和锚点稳定性、协方差及置信区间覆盖仍须独立实测；只有相应门禁通过后才能确定实际移动步长与引导容差。默认米制定位和 3D 引导门禁继续关闭，V2 验收状态为 NO_GO。
