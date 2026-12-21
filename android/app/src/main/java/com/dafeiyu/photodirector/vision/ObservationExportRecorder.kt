package com.dafeiyu.photodirector.vision

import com.dafeiyu.photodirector.guidance.BodyObservation2D
import com.dafeiyu.photodirector.guidance.Keypoint2D
import com.dafeiyu.photodirector.guidance.SubjectCountStatus
import java.util.Locale

/**
 * Bounded on-device C-contract JSONL observation exporter validated by
 * `scripts/check_observation_export.py` (9-item acceptance checker: schema, clock domain,
 * shoulder localization, hip-absent missingReason, upright orientation, FPS, latency P50/P95,
 * and lighting-state denominator).
 *
 * Intentionally keeps metadata (`observationLatencyNs`, `lightingState`) outside
 * `MvpGuidanceContracts.BodyObservation2D` so Python/Kotlin cross-language parity remains 1:1.
 */
class ObservationExportRecorder(
    private val maxEntries: Int = 5000,
) {
    init {
        require(maxEntries >= 1) { "maxEntries must be >= 1" }
    }

    data class Entry(
        val observation: BodyObservation2D,
        val observationLatencyNs: Long,
        val lightingState: String,
    )

    private val lock = Any()
    private val ring = ArrayDeque<Entry>(minOf(maxEntries, 256))

    fun record(
        observation: BodyObservation2D,
        observationLatencyNs: Long = 0L,
        lightingState: String = "UNKNOWN",
    ) {
        val normalizedLight = lightingState.trim().uppercase(Locale.US).ifEmpty { "UNKNOWN" }
        synchronized(lock) {
            while (ring.size >= maxEntries) {
                ring.removeFirst()
            }
            ring.addLast(
                Entry(
                    observation = observation,
                    observationLatencyNs = observationLatencyNs.coerceAtLeast(0L),
                    lightingState = normalizedLight,
                )
            )
        }
    }

    fun size(): Int = synchronized(lock) { ring.size }

    fun clear() {
        synchronized(lock) { ring.clear() }
    }

    fun toJsonl(): String {
        val snapshot = synchronized(lock) { ring.toList() }
        if (snapshot.isEmpty()) return ""
        val sb = StringBuilder(snapshot.size * 384)
        for (entry in snapshot) {
            appendEntryJson(sb, entry)
            sb.append('\n')
        }
        return sb.toString()
    }

    private fun appendEntryJson(sb: StringBuilder, entry: Entry) {
        val obs = entry.observation
        val hipsAbsent = !pointOk(obs.leftHip) || !pointOk(obs.rightHip)
        val effectiveMissingReason = when {
            !obs.missingReason.isNullOrBlank() -> obs.missingReason.trim()
            obs.subjectStatus != SubjectCountStatus.SINGLE_CONFIRMED ->
                "subject_${obs.subjectStatus.name.lowercase(Locale.US)}"
            hipsAbsent -> "hips_not_observed"
            else -> null
        }

        sb.append('{')
        sb.append("\"frameId\":").append(jsonString(obs.frameId))
        sb.append(",\"sessionId\":").append(jsonString(obs.sessionId))
        sb.append(",\"roundId\":").append(jsonString(obs.roundId))
        sb.append(",\"cameraSessionId\":").append(jsonString(obs.cameraSessionEpochId))
        sb.append(",\"timestampNs\":").append(obs.timestampNs)
        sb.append(",\"clockId\":").append(jsonString(obs.clockId))
        sb.append(",\"coordinateSpace\":").append(jsonString(obs.coordinateSpace.name))
        sb.append(",\"orientationVerified\":").append(obs.orientationVerified)
        sb.append(",\"imageHorizontallyMirrored\":").append(obs.imageHorizontallyMirrored)
        sb.append(",\"subjectStatus\":").append(jsonString(obs.subjectStatus.name))
        sb.append(",\"poseStatus\":").append(jsonString(obs.poseStatus.name))
        sb.append(",\"geometryRevision\":").append(obs.geometryRevision)
        sb.append(",\"leftShoulder\":"); appendKeypoint(sb, obs.leftShoulder)
        sb.append(",\"rightShoulder\":"); appendKeypoint(sb, obs.rightShoulder)
        sb.append(",\"leftHip\":"); appendKeypoint(sb, obs.leftHip)
        sb.append(",\"rightHip\":"); appendKeypoint(sb, obs.rightHip)
        sb.append(",\"missingReason\":").append(
            if (effectiveMissingReason != null) jsonString(effectiveMissingReason) else "null"
        )
        sb.append(",\"observationLatencyNs\":").append(entry.observationLatencyNs)
        sb.append(",\"lightingState\":").append(jsonString(entry.lightingState))
        sb.append('}')
    }

    private fun pointOk(kp: Keypoint2D?): Boolean =
        kp != null &&
            kp.valid &&
            kp.x.isFinite() &&
            kp.y.isFinite() &&
            kp.visibility >= MIN_POINT_CONFIDENCE &&
            kp.presence >= MIN_POINT_CONFIDENCE

    private fun appendKeypoint(sb: StringBuilder, kp: Keypoint2D?) {
        if (kp == null) {
            sb.append("null")
            return
        }
        sb.append('{')
        sb.append("\"x\":").append(jsonDouble(kp.x))
        sb.append(",\"y\":").append(jsonDouble(kp.y))
        sb.append(",\"visibility\":").append(jsonDouble(kp.visibility))
        sb.append(",\"presence\":").append(jsonDouble(kp.presence))
        sb.append(",\"valid\":").append(kp.valid)
        sb.append('}')
    }

    private fun jsonDouble(v: Double): String =
        if (v.isFinite()) String.format(Locale.US, "%.6f", v) else "null"

    private fun jsonString(s: String): String = buildString(s.length + 2) {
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

    companion object {
        private const val MIN_POINT_CONFIDENCE = 0.50
    }
}
