package com.dafeiyu.photodirector.director

import com.dafeiyu.photodirector.guidance.NormalizedBox
import java.util.Locale
import java.util.UUID

data class SubjectPhotoAsset(
    val assetId: String,
    val filePath: String,
    val sha256: String,
    val width: Int,
    val height: Int,
    val importedAtMs: Long,
)

data class SceneSnapshotAsset(
    val assetId: String,
    val filePath: String,
    val sha256: String,
    val width: Int,
    val height: Int,
    val cameraEpochId: String,
    val geometryRevision: Long,
    val capturedAtMs: Long,
)

enum class CloudPreviewStatus {
    IDLE,
    QUEUED,
    RUNNING,
    SUCCEEDED,
    FAILED,
    TIMEOUT,
    CANCELLED,
    UNCONFIGURED,
}

/**
 * 1:1 Android client contract matching C's `algorithms/vision/cloud_preview.py` (`PreviewRequest`)
 * and `docs/development/mvp-2027-01-15/C-cloud-preview-contract.md`.
 */
data class CloudPreviewRequest(
    val requestId: String,
    val sessionId: String,
    val requestRevision: Int,
    val appearanceAssetId: String,
    val sceneAssetId: String,
    val cameraRevision: String,
    val targetBox: NormalizedBox,
    val poseTemplateId: String,
    val poseTemplateVersion: String,
    val controlImageAssetId: String = "${poseTemplateId}.${poseTemplateVersion}.openpose",
    val consentScope: String = "INTERNAL_AND_DEMO_AND_SUBMISSION",
) {
    val inputVersionsFingerprint: String = buildFingerprint(
        appearanceAssetId = appearanceAssetId,
        sceneAssetId = sceneAssetId,
        cameraRevision = cameraRevision,
        targetBox = targetBox,
        poseTemplateId = poseTemplateId,
        poseTemplateVersion = poseTemplateVersion,
        controlImageAssetId = controlImageAssetId,
    )

    /** Deterministic RFC 8259 JSON matching C's snake_case cloud-preview contract. */
    fun toContractJson(): String {
        val boxJson = String.format(
            Locale.US,
            "[%.6f,%.6f,%.6f,%.6f]",
            targetBox.left,
            targetBox.top,
            targetBox.right,
            targetBox.bottom,
        )
        return buildString(512) {
            append('{')
            append("\"request_id\":").append(esc(requestId))
            append(",\"session_id\":").append(esc(sessionId))
            append(",\"request_revision\":").append(requestRevision)
            append(",\"appearance_asset_id\":").append(esc(appearanceAssetId))
            append(",\"scene_asset_id\":").append(esc(sceneAssetId))
            append(",\"camera_revision\":").append(esc(cameraRevision))
            append(",\"target_box\":").append(boxJson)
            append(",\"pose_template_id\":").append(esc(poseTemplateId))
            append(",\"pose_template_version\":").append(esc(poseTemplateVersion))
            append(",\"control_image_asset_id\":").append(esc(controlImageAssetId))
            append(",\"consent_scope\":").append(esc(consentScope))
            append(",\"input_versions\":{")
            append("\"appearance_asset_id\":").append(esc(appearanceAssetId))
            append(",\"scene_asset_id\":").append(esc(sceneAssetId))
            append(",\"camera_revision\":").append(esc(cameraRevision))
            append(",\"target_box\":").append(boxJson)
            append(",\"pose_template_id\":").append(esc(poseTemplateId))
            append(",\"pose_template_version\":").append(esc(poseTemplateVersion))
            append(",\"control_image_asset_id\":").append(esc(controlImageAssetId))
            append('}')
            append(",\"input_versions_fingerprint\":").append(esc(inputVersionsFingerprint))
            append('}')
        }
    }

    companion object {
        fun buildFingerprint(
            appearanceAssetId: String,
            sceneAssetId: String,
            cameraRevision: String,
            targetBox: NormalizedBox,
            poseTemplateId: String,
            poseTemplateVersion: String,
            controlImageAssetId: String,
        ): String = String.format(
            Locale.US,
            "%s|%s|%s|%.4f,%.4f,%.4f,%.4f|%s|%s|%s",
            appearanceAssetId,
            sceneAssetId,
            cameraRevision,
            targetBox.left,
            targetBox.top,
            targetBox.right,
            targetBox.bottom,
            poseTemplateId,
            poseTemplateVersion,
            controlImageAssetId,
        )

        private fun esc(s: String): String = buildString(s.length + 2) {
            append('"')
            for (ch in s) {
                when (ch) {
                    '\\' -> append("\\\\")
                    '"' -> append("\\\"")
                    '\b' -> append("\\b")
                    '\u000C' -> append("\\f")
                    '\n' -> append("\\n")
                    '\r' -> append("\\r")
                    '\t' -> append("\\t")
                    else -> if (ch.code < 0x20) {
                        append(String.format(Locale.US, "\\u%04x", ch.code))
                    } else {
                        append(ch)
                    }
                }
            }
            append('"')
        }
    }
}

data class CloudPreviewResponse(
    val requestId: String,
    val requestRevision: Int,
    val status: CloudPreviewStatus,
    val inputVersionsFingerprint: String,
    val modelId: String = "",
    val weightsVersion: String = "",
    val outputAssetId: String? = null,
    val outputLocalPath: String? = null,
    val outputExpiresInS: Int? = null,
    val stageMs: Map<String, Long> = emptyMap(),
    val failureClass: String? = null,
    val failureReason: String? = null,
)

data class DisplayDecision(
    val displayable: Boolean,
    val reason: String,
)

data class CloudPreviewUiState(
    val subjectPhoto: SubjectPhotoAsset? = null,
    val sceneSnapshot: SceneSnapshotAsset? = null,
    val sceneSnapshotStale: Boolean = false,
    val activeRequest: CloudPreviewRequest? = null,
    val status: CloudPreviewStatus = CloudPreviewStatus.IDLE,
    val displayedPreviewPath: String? = null,
    val aiPreviewWatermarkRequired: Boolean = true,
    val latestModelSummary: String? = null,
    val latestStageMs: Map<String, Long> = emptyMap(),
    val statusDetail: String = "请先点击「选全身照」和「拍空景」准备云预览素材",
)

/**
 * Pure-Kotlin state machine enforcing all three rules of `C-cloud-preview-contract.md`:
 *  1. Rapid pose/target switches never allow late superseded results to overwrite current UI.
 *  2. Every response must echo the exact `inputVersionsFingerprint`; mismatch is rejected as stale.
 *  3. Any unconfigured, failed, or camera/geometry-changed state stays honest with zero fake image,
 *     and any displayed cloud preview carries `aiPreviewWatermarkRequired = true`.
 */
class CloudPreviewWorkspace(
    private val sessionId: String,
) {
    init {
        require(sessionId.isNotBlank()) { "sessionId must be non-blank" }
    }

    private var revisionSeq = 0

    var state: CloudPreviewUiState = CloudPreviewUiState()
        private set

    fun setSubjectPhoto(asset: SubjectPhotoAsset) {
        state = state.copy(
            subjectPhoto = asset,
            activeRequest = null,
            displayedPreviewPath = null,
            status = CloudPreviewStatus.IDLE,
            statusDetail = "已导入全身照 ${asset.assetId}（${asset.width}x${asset.height}）",
        )
    }

    fun setSceneSnapshot(asset: SceneSnapshotAsset) {
        state = state.copy(
            sceneSnapshot = asset,
            sceneSnapshotStale = false,
            activeRequest = null,
            displayedPreviewPath = null,
            status = CloudPreviewStatus.IDLE,
            statusDetail = "已拍空景快照 ${asset.assetId}（${asset.width}x${asset.height}）",
        )
    }

    fun onCameraOrGeometryChanged(cameraEpochId: String, geometryRevision: Long) {
        val scene = state.sceneSnapshot
        val becameStale = scene != null &&
            (scene.cameraEpochId != cameraEpochId || scene.geometryRevision != geometryRevision)
        if (becameStale) {
            state = state.copy(
                sceneSnapshotStale = true,
                activeRequest = null,
                displayedPreviewPath = null,
                status = CloudPreviewStatus.IDLE,
                statusDetail = "机位或几何已变更，旧空景快照已失效，请重新「拍空景」",
            )
        }
    }

    fun onTargetChanged() {
        if (state.displayedPreviewPath != null || state.activeRequest != null) {
            state = state.copy(
                activeRequest = null,
                displayedPreviewPath = null,
                status = CloudPreviewStatus.IDLE,
                statusDetail = "目标框/姿势已更新，可重新发起云预览",
            )
        }
    }

    fun clearDisplayedPreview() {
        state = state.copy(displayedPreviewPath = null)
    }

    fun beginRequest(
        targetBox: NormalizedBox,
        poseTemplateId: String,
        poseTemplateVersion: String,
        cameraEpochId: String,
        geometryRevision: Long,
    ): CloudPreviewRequest? {
        val subject = state.subjectPhoto ?: run {
            state = state.copy(statusDetail = "缺少本人全身照：请先点击「选全身照」")
            return null
        }
        val scene = state.sceneSnapshot ?: run {
            state = state.copy(statusDetail = "缺少空景快照：请先固定机位后点击「拍空景」")
            return null
        }
        if (state.sceneSnapshotStale ||
            scene.cameraEpochId != cameraEpochId ||
            scene.geometryRevision != geometryRevision
        ) {
            state = state.copy(
                sceneSnapshotStale = true,
                displayedPreviewPath = null,
                statusDetail = "空景快照与当前机位/几何不一致，请重新「拍空景」",
            )
            return null
        }
        if (targetBox.width * targetBox.height < 0.01) {
            state = state.copy(statusDetail = "目标框过小，无法发起云端预览")
            return null
        }
        val rev = ++revisionSeq
        val req = CloudPreviewRequest(
            requestId = "$sessionId-r$rev-${UUID.randomUUID().toString().take(8)}",
            sessionId = sessionId,
            requestRevision = rev,
            appearanceAssetId = subject.assetId,
            sceneAssetId = scene.assetId,
            cameraRevision = "$cameraEpochId#g$geometryRevision",
            targetBox = targetBox,
            poseTemplateId = poseTemplateId,
            poseTemplateVersion = poseTemplateVersion,
            controlImageAssetId = "$poseTemplateId.$poseTemplateVersion.openpose",
        )
        state = state.copy(
            activeRequest = req,
            status = CloudPreviewStatus.QUEUED,
            displayedPreviewPath = null,
            statusDetail = "已构建云预览请求 rev=$rev（$poseTemplateId）…",
        )
        return req
    }

    fun onResponse(response: CloudPreviewResponse): DisplayDecision {
        val current = state.activeRequest ?: return DisplayDecision(false, "NO_CURRENT_REQUEST")
        if (response.requestId != current.requestId || response.requestRevision != current.requestRevision) {
            return DisplayDecision(false, "SUPERSEDED")
        }
        if (response.inputVersionsFingerprint != current.inputVersionsFingerprint) {
            return DisplayDecision(false, "STALE_INPUT_VERSIONS")
        }
        if (response.status != CloudPreviewStatus.SUCCEEDED) {
            val detail = when (response.status) {
                CloudPreviewStatus.UNCONFIGURED ->
                    "云端 GPU 接口未配置（${response.failureReason ?: "unconfigured"}），已导出标准请求契约 JSON，接通云端后即插即用"
                CloudPreviewStatus.TIMEOUT ->
                    "云端预览超时（${response.failureReason ?: "timeout"}），不阻塞本地 2D 引导拍照"
                CloudPreviewStatus.CANCELLED ->
                    "云端预览已取消"
                else ->
                    "云端预览失败[${response.failureClass ?: response.status.name}]：${response.failureReason ?: "未知原因"}"
            }
            state = state.copy(
                status = response.status,
                displayedPreviewPath = null,
                latestStageMs = response.stageMs,
                statusDetail = detail,
            )
            return DisplayDecision(false, "NOT_SUCCESSFUL:${response.status.name}")
        }

        // Strict C contract check for SUCCEEDED payloads
        if (response.outputAssetId.isNullOrBlank() ||
            response.outputLocalPath.isNullOrBlank() ||
            (response.outputExpiresInS ?: 0) <= 0 ||
            response.modelId.isBlank() ||
            response.weightsVersion.isBlank()
        ) {
            state = state.copy(
                status = CloudPreviewStatus.FAILED,
                displayedPreviewPath = null,
                statusDetail = "云端返回缺少必需契约字段（model_id/weights_version/output_asset_id/ttl），已拒绝展示",
            )
            return DisplayDecision(false, "INVALID_SUCCEEDED_CONTRACT")
        }

        val modelSummary = "${response.modelId}@${response.weightsVersion}"
        state = state.copy(
            status = CloudPreviewStatus.SUCCEEDED,
            displayedPreviewPath = response.outputLocalPath,
            aiPreviewWatermarkRequired = true,
            latestModelSummary = modelSummary,
            latestStageMs = response.stageMs,
            statusDetail = "AI 生成预览已就绪（$modelSummary, rev=${response.requestRevision}，仅供参考）",
        )
        return DisplayDecision(true, "OK")
    }
}
