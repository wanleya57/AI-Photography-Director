# \# AI Photography Director

# 

# \## AI 空间摄影导演

# 

# 基于 ARCore 空间感知、多模态视觉理解、主动摄影决策和多设备协同的智能摄影系统。

# 

# \## 项目目标

# 

# \- 实时感知相机与被摄人物的空间关系。

# \- 自动分析人物姿态、画面构图及摄影质量。

# \- 主动搜索更优摄影机位。

# \- 实时指导摄影者移动和调整拍摄角度。

# \- 支持多设备协同摄影。

# \- 提供个性化影像处理。

# 

# \## 团队分工

# 

# | 成员 | 负责方向 | 开发分支 |

# |---|---|---|

# | A | 影像采集、Android 客户端、设备端事务 | dev-a |

# | B | 空间感知、主动摄影决策、实时摄影引导 | dev-b |

# | C | 多模态视觉理解、个性化修图、实验评估 | dev-c |

# | D | 基础设施、通信、多设备调度、任务管理 | dev-d |

# 

# \## 项目目录

# 

# \- android/：Android 客户端

# \- backend/：后端服务

# \- algorithms/spatial/：空间几何与定位算法

# \- algorithms/planning/：主动摄影决策算法

# \- algorithms/vision/：多模态视觉理解

# \- algorithms/enhancement/：个性化影像处理

# \- contracts/：统一接口与数据协议

# \- experiments/：实验代码及评估

# \- tests/：自动化测试

# \- deploy/：部署配置

# \- docs/：技术规范及开发指南

# 

# \## Git 协作规范

# 

# \- main：稳定发布分支。

# \- develop：公共开发与集成分支。

# \- dev-a、dev-b、dev-c、dev-d：个人开发分支。

# \- 禁止未经团队确认直接修改 main。

# \- 个人功能完成并通过测试后，通过 Pull Request 合并至 develop。

# \- 公共接口修改必须提前通知相关成员。

# \- 禁止提交密码、API Key、模型权重、大型数据集及未经授权的人像照片。

# 

# \## 技术路线

# 

# Android / Kotlin / Camera2 / ARCore / Python / NumPy / SciPy / PyTorch / MediaPipe / OpenCV / FastAPI / SQLite / WebSocket

# 

# \## 技术文档

# 

# 以 V2.0-draft-r12 技术规范为研发参考基线，以四人详细实操指南为日常开发依据。

# 

# \## 项目状态

# 

# 当前阶段：基础环境搭建与关键技术原型验证。

# 

# 目标交付日期：2027年1月15日。

# 

# 本项目尚处于研发阶段，核心算法的真实摄影有效性、设备兼容性及完整系统性能仍需实验验证。

