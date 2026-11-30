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
