package com.dafeiyu.photodirector.capture

/**
 * A05：把 Camera2 的 CaptureResult 与 analysis Image.timestamp 映射成
 * 可比较的 FrameTiming。
 *
 * 关键约束：
 * - `Image.timestamp` 是 image time，不等于 SENSOR_EXPOSURE_TIME；
 * - 只有 CaptureResult.SENSOR_TIMESTAMP 与 image timestamp 精确相等时，才把
 *   sensor exposure start / exposure duration / rolling shutter skew 归到该帧；
 * - 不跨 clock_id 做减法，不拿最近的 CaptureResult 猜关联；
 * - ARCore 的 frame timestamp 与 Android camera timestamp 是不同时间点，
 *   只有 arClockId 明确时才允许和同一时钟域的时间比较。
 */
object FrameTimingMapper {

    data class CaptureResultSnapshot(
        val sensorTimestampNs: Long,
        val exposureDurationNs: Long? = null,
        val rollingShutterSkewNs: Long? = null,
        val readoutTimeNs: Long? = null,
        val iso: Int? = null,
        val aeState: String? = null,
        val afState: String? = null,
        val awbState: String? = null,
    ) {
        init {
            require(sensorTimestampNs >= 0L)
            require(exposureDurationNs == null || exposureDurationNs >= 0L)
            require(rollingShutterSkewNs == null || rollingShutterSkewNs >= 0L)
            require(readoutTimeNs == null || readoutTimeNs >= 0L)
            require(iso == null || iso >= 0)
        }
    }

    data class TimingInput(
        val imageTimeNs: Long,
        val clockId: String,
        val captureResult: CaptureResultSnapshot? = null,
        val arFrameTimeNs: Long? = null,
        val arAndroidCameraTimeNs: Long? = null,
        val arClockId: String? = null,
        val poseReferenceTimeNs: Long? = null,
        val poseReferenceKind: String = "UNKNOWN",
        val outputTimestampBase: String = "SENSOR",
    ) {
        init {
            require(imageTimeNs >= 0L)
            require(clockId.isNotBlank())
            require(arFrameTimeNs == null || arFrameTimeNs >= 0L)
            require(arAndroidCameraTimeNs == null || arAndroidCameraTimeNs >= 0L)
            require(arClockId == null || arClockId.isNotBlank())
            require(poseReferenceTimeNs == null || poseReferenceTimeNs >= 0L)
            require(poseReferenceKind.isNotBlank())
            require(outputTimestampBase.isNotBlank())
        }
    }

    data class ClockPoint(val ns: Long, val clockId: String) {
        init {
            require(ns >= 0L)
            require(clockId.isNotBlank())
        }
    }

    data class ClockComparison(
        val comparable: Boolean,
        val deltaNs: Long?,
        val reason: String,
    )

    fun map(input: TimingInput): FrameTiming {
        // 只有精确相等才使用 CaptureResult 曝光字段；否则只保留 image time。
        val matched = input.captureResult?.takeIf { it.sensorTimestampNs == input.imageTimeNs }
        return FrameTiming(
            sensorExposureStartNs = matched?.sensorTimestampNs,
            imageTimeNs = input.imageTimeNs,
            clockId = input.clockId,
            arFrameTimeNs = input.arFrameTimeNs,
            arAndroidCameraTimeNs = input.arAndroidCameraTimeNs,
            arClockId = input.arClockId,
            exposureDurationNs = matched?.exposureDurationNs,
            rollingShutterSkewNs = matched?.rollingShutterSkewNs,
            readoutTimeNs = matched?.readoutTimeNs,
            poseReferenceTimeNs = input.poseReferenceTimeNs,
            poseReferenceKind = input.poseReferenceKind,
            outputTimestampBase = input.outputTimestampBase,
            iso = matched?.iso,
            aeState = matched?.aeState,
            afState = matched?.afState,
            awbState = matched?.awbState,
        )
    }

    /**
     * 只比较已知同一 clock_id 的两个时间点。跨域/未知返回可比较 false，
     * 不输出 delta，避免把不同时间基硬减成毫秒误差。
     */
    fun compare(a: ClockPoint?, b: ClockPoint?): ClockComparison = when {
        a == null || b == null -> ClockComparison(
            comparable = false,
            deltaNs = null,
            reason = "MISSING_TIME",
        )
        a.clockId != b.clockId -> ClockComparison(
            comparable = false,
            deltaNs = null,
            reason = "CLOCK_DOMAIN_MISMATCH",
        )
        else -> ClockComparison(
            comparable = true,
            deltaNs = b.ns - a.ns,
            reason = "OK",
        )
    }
}

/**
 * 有界保存最近的 CaptureResult 快照，只按 SENSOR_TIMESTAMP 精确匹配。
 * 不提供 nearest/插值入口；找不到就返回 null，由调用方显式记录未匹配。
 */
class CaptureTimingBuffer(private val capacity: Int = 16) {
    init {
        require(capacity > 0) { "capacity must be > 0" }
    }

    private val entries = ArrayDeque<FrameTimingMapper.CaptureResultSnapshot>()

    fun record(snapshot: FrameTimingMapper.CaptureResultSnapshot) {
        entries.removeAll { it.sensorTimestampNs == snapshot.sensorTimestampNs }
        entries.addLast(snapshot)
        while (entries.size > capacity) entries.removeFirst()
    }

    fun findExact(imageTimeNs: Long): FrameTimingMapper.CaptureResultSnapshot? =
        entries.lastOrNull { it.sensorTimestampNs == imageTimeNs }

    fun size(): Int = entries.size

    fun clear() = entries.clear()
}
