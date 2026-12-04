package com.dafeiyu.photodirector.guidance

/**
 * 12/08 gate helper: records bounded per-frame 2D guidance traces, separates
 * requested TTS speaks from confirmed utterance-started speaks, and computes
 * direction-reversal count, time-to-first-READY, and CSV export rows.
 */
data class TrialTraceEntry(
    val frameId: String,
    val timestampNs: Long,
    val nowNs: Long,
    val targetRevision: Long,
    val cue: GuidanceCue,
    val readiness: ReadinessState,
    val shouldSpeak: Boolean,
    val flushSpeechQueue: Boolean,
    val shoulderCenterX: Double?,
    val rawHorizontalErrorNorm: Double?,
    val reason: String,
    val roundId: String = "round_1",
    val utteranceId: String?,
)

data class UtteranceStartEvent(
    val roundId: String,
    val frameId: String,
    val utteranceId: String,
    val startedAtNs: Long,
)

data class TrialGuidanceMetrics(
    val totalFrames: Int,
    val spokenCueCount: Int,
    val actuallySpokenCount: Int,
    val directionReversalCount: Int,
    val timeToFirstReadyMs: Double?,
    val readyFrameCount: Int,
    val missingOrInvalidCount: Int,
    val droppedEntryCount: Int = 0,
)

class GuidanceTrialRecorder(
    private val maxEntries: Int = 10_000,
) {
    init {
        require(maxEntries >= 1) { "maxEntries must be >= 1" }
    }

    private val entries = ArrayDeque<TrialTraceEntry>()
    private val utteranceStarts = ArrayDeque<UtteranceStartEvent>()
    private var droppedCount: Int = 0

    @Synchronized
    fun record(obsTimestampNs: Long, nowNs: Long, decision: GuidanceDecision) {
        if (entries.size >= maxEntries) {
            entries.removeFirst()
            droppedCount += 1
        }
        entries.addLast(
            TrialTraceEntry(
                frameId = decision.frameId,
                timestampNs = obsTimestampNs,
                nowNs = nowNs,
                targetRevision = decision.targetRevision,
                cue = decision.cue,
                readiness = decision.readiness,
                shouldSpeak = decision.shouldSpeak,
                flushSpeechQueue = decision.flushSpeechQueue,
                shoulderCenterX = decision.shoulderCenterX,
                rawHorizontalErrorNorm = decision.rawHorizontalErrorNorm,
                reason = decision.reason,
                roundId = decision.roundId,
                utteranceId = decision.utteranceId,
            )
        )
    }

    /** Record actual TTS UtteranceProgressListener.onStart callback from D to separate requested vs played speech. */
    @Synchronized
    fun recordUtteranceStarted(roundId: String, frameId: String, utteranceId: String, startedAtNs: Long) {
        if (utteranceStarts.size >= maxEntries) {
            utteranceStarts.removeFirst()
        }
        utteranceStarts.addLast(UtteranceStartEvent(roundId, frameId, utteranceId, startedAtNs))
    }

    @Synchronized
    fun clear() {
        entries.clear()
        utteranceStarts.clear()
        droppedCount = 0
    }

    @Synchronized
    fun summarize(): TrialGuidanceMetrics {
        if (entries.isEmpty()) {
            return TrialGuidanceMetrics(0, 0, 0, 0, null, 0, 0, droppedCount)
        }
        val firstNs = entries.first().timestampNs
        var firstReadyMs: Double? = null
        var spoken = 0
        var reversals = 0
        var readyCount = 0
        var missingCount = 0
        var lastDirCue: GuidanceCue? = null

        for (e in entries) {
            if (e.shouldSpeak) spoken += 1
            if (e.readiness == ReadinessState.READY) {
                readyCount += 1
                if (firstReadyMs == null) {
                    firstReadyMs = (e.timestampNs - firstNs) / 1e6
                }
            }
            if (e.readiness == ReadinessState.UNKNOWN) missingCount += 1
            if (e.cue == GuidanceCue.MOVE_LEFT_A_BIT || e.cue == GuidanceCue.MOVE_RIGHT_A_BIT) {
                if (lastDirCue != null && lastDirCue != e.cue) {
                    reversals += 1
                }
                lastDirCue = e.cue
            }
        }
        val requested = entries.filter { it.shouldSpeak && !it.utteranceId.isNullOrBlank() }
            .associateBy { it.utteranceId }
        val started = utteranceStarts.filter { event ->
            val entry = requested[event.utteranceId]
            entry != null && event.roundId == entry.roundId && event.frameId == entry.frameId &&
                event.startedAtNs >= entry.nowNs
        }.map { it.utteranceId }.distinct()
        return TrialGuidanceMetrics(
            totalFrames = entries.size,
            spokenCueCount = spoken,
            actuallySpokenCount = started.size,
            directionReversalCount = reversals,
            timeToFirstReadyMs = firstReadyMs,
            readyFrameCount = readyCount,
            missingOrInvalidCount = missingCount,
            droppedEntryCount = droppedCount,
        )
    }

    @Synchronized
    fun toCsv(): String {
        val sb = StringBuilder()
        sb.appendLine(
            "frame_id,timestamp_ns,now_ns,target_revision,cue,readiness,should_speak," +
                "flush_speech_queue,shoulder_center_x,raw_horizontal_error_norm,reason,round_id,utterance_id"
        )
        for (e in entries) {
            sb.appendLine(
                listOf(
                    escapeCsv(e.frameId),
                    e.timestampNs.toString(),
                    e.nowNs.toString(),
                    e.targetRevision.toString(),
                    e.cue.name,
                    e.readiness.name,
                    e.shouldSpeak.toString(),
                    e.flushSpeechQueue.toString(),
                    e.shoulderCenterX?.toString() ?: "",
                    e.rawHorizontalErrorNorm?.toString() ?: "",
                    escapeCsv(e.reason),
                    escapeCsv(e.roundId),
                    escapeCsv(e.utteranceId.orEmpty()),
                ).joinToString(",")
            )
        }
        return sb.toString()
    }

    @Synchronized
    fun utteranceStartsCsv(): String = buildString {
        appendLine("round_id,frame_id,utterance_id,started_at_ns")
        for (event in utteranceStarts) {
            appendLine(listOf(escapeCsv(event.roundId), escapeCsv(event.frameId),
                escapeCsv(event.utteranceId), event.startedAtNs.toString()).joinToString(","))
        }
    }

    private fun escapeCsv(raw: String): String {
        val needs = raw.any { it == ',' || it == '"' || it == '\n' || it == '\r' }
        return if (!needs) raw else "\"" + raw.replace("\"", "\"\"") + "\""
    }
}
