package com.dafeiyu.photodirector.mode

/** A03：三种采集模式，与 `01` 的 Beta 工作模式一致。 */
enum class CaptureMode(val wire: String) {
    /** 白名单设备：ARCore SharedCamera + 1 个 JPEG surface，Depth 关闭。 */
    SHARED_AR_NO_DEPTH("SHARED_AR_NO_DEPTH"),

    /** ARCore 可用但 SharedCamera+JPEG 未验证：先 AR 引导，拍照时释放 AR → Camera2 still → 恢复 AR。 */
    AR_EXCLUSIVE_HANDOFF("AR_EXCLUSIVE_HANDOFF"),

    /** 无可靠 ARCore：Camera2 + 2D 引导。 */
    CAMERA2_ONLY("CAMERA2_ONLY")
}

data class ModeDecision(
    val mode: CaptureMode,
    val reasons: List<String>,
    val matrixRow: Map<String, String>
)
