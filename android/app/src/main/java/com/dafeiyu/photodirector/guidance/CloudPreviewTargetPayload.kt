package com.dafeiyu.photodirector.guidance

/**
 * B-guidance #5 & D-integration #4:
 * Shared cloud-preview target payload (P_CANONICAL_NORM target box + pose ID/version +
 * targetRevision + requestId + subjectPhotoVersion + sceneFrameVersion).
 * Ensures stale or mismatched cloud preview responses are rejected by D's UI.
 */
data class CloudPreviewTargetPayload(
    val sessionId: String,
    val targetRevision: Long,
    val coordinateSpace: CoordinateSpace,
    val targetBox: NormalizedBox,
    val poseTemplateId: String,
    val poseTemplateVersion: String,
    val requestId: String,
    val subjectPhotoVersion: String,
    val sceneFrameVersion: String,
) {
    init {
        require(sessionId.isNotBlank() && targetRevision >= 0 && coordinateSpace == CoordinateSpace.P_CANONICAL_NORM)
        require(poseTemplateId.isNotBlank() && poseTemplateVersion.isNotBlank())
        require(requestId.isNotBlank() && subjectPhotoVersion.isNotBlank() && sceneFrameVersion.isNotBlank()) {
            "Cloud preview request/asset version identifiers must be non-blank"
        }
    }

    /** Returns true only if a returned preview matches the active request, target, pose, and asset versions. */
    fun matchesResponse(
        responseSessionId: String,
        responseTargetRevision: Long,
        responsePoseTemplateId: String,
        responsePoseTemplateVersion: String,
        responseRequestId: String? = null,
        responseSubjectPhotoVersion: String? = null,
        responseSceneFrameVersion: String? = null,
    ): Boolean =
        responseSessionId == sessionId &&
            responseTargetRevision == targetRevision &&
            responsePoseTemplateId == poseTemplateId &&
            responsePoseTemplateVersion == poseTemplateVersion &&
            responseRequestId == requestId &&
            responseSubjectPhotoVersion == subjectPhotoVersion &&
            responseSceneFrameVersion == sceneFrameVersion

    /** Deterministic RFC 8259 JSON serialization with full control-char escaping and zero external deps. */
    fun toJson(): String {
        fun esc(s: String): String = buildString(s.length) {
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
                        append("\\u%04x".format(ch.code))
                    } else {
                        append(ch)
                    }
                }
            }
        }
        return buildString {
            append("{")
            append("\"request_id\":\"${esc(requestId)}\",")
            append("\"session_id\":\"${esc(sessionId)}\",")
            append("\"target_revision\":$targetRevision,")
            append("\"coordinate_space\":\"${coordinateSpace.name}\",")
            append("\"target_box\":{")
            append("\"left\":${targetBox.left},")
            append("\"top\":${targetBox.top},")
            append("\"right\":${targetBox.right},")
            append("\"bottom\":${targetBox.bottom}")
            append("},")
            append("\"pose_template_id\":\"${esc(poseTemplateId)}\",")
            append("\"pose_template_version\":\"${esc(poseTemplateVersion)}\",")
            append("\"subject_photo_version\":\"${esc(subjectPhotoVersion)}\",")
            append("\"scene_frame_version\":\"${esc(sceneFrameVersion)}\"")
            append("}")
        }
    }

    companion object {
        fun fromTargetSpec(
            spec: FramingTargetSpec,
            requestId: String,
            subjectPhotoVersion: String,
            sceneFrameVersion: String,
        ): CloudPreviewTargetPayload {
            require(spec.isValid()) { "Cannot build cloud preview payload from invalid FramingTargetSpec" }
            return CloudPreviewTargetPayload(
                sessionId = spec.sessionId,
                targetRevision = spec.targetRevision,
                coordinateSpace = CoordinateSpace.P_CANONICAL_NORM,
                targetBox = spec.targetBox,
                poseTemplateId = spec.poseTemplateId,
                poseTemplateVersion = spec.poseTemplateVersion,
                requestId = requestId,
                subjectPhotoVersion = subjectPhotoVersion,
                sceneFrameVersion = sceneFrameVersion,
            )
        }
    }
}
