package com.dafeiyu.photodirector.capture

import kotlin.math.abs

/**
 * 正式 still 的“图像 ↔ 元数据”一对一匹配器（对应复审 F07）。
 *
 * 原则：
 * - 正式快门同一时刻只允许一个在途请求；
 * - 只接受 (session epoch, 时间戳) 严格相等的匹配；
 * - 图像先到或结果先到都支持；迟到/重复/跨 epoch 一律丢弃；
 * - 超时或缺元数据返回 UNKNOWN，绝不把“最近一张图”当正式原图；
 * - 不自动重拍（由调用方决定，本类只给终态）。
 *
 * 纯 Kotlin，无 Android 依赖，JVM 单测覆盖乱序、重复、超时和候选上限。
 */
class StillCaptureMatcher(
    val sessionEpoch: Long,
    private val maxCandidates: Int = 3,
    private val maxCandidateBytes: Int = 64 * 1024 * 1024
) {

    data class Request(val captureId: String, val requestedAtNs: Long)

    data class Outcome(
        val captureId: String,
        val bytes: ByteArray?,
        val resultTimestampNs: Long?,
        val imageTimestampNs: Long?,
        /** EXACT_TIMESTAMP / NONE */
        val method: String,
        val deltaNs: Long?,
        val valid: Boolean,
        val reason: String?
    )

    private var request: Request? = null
    private var resultTimestampNs: Long? = null
    private var imageTimestampNs: Long? = null
    private var bytes: ByteArray? = null
    private var bufferedBytes = 0
    private val candidates = ArrayDeque<Pair<Long, ByteArray>>()

    fun inFlight(): Boolean = request != null

    fun currentRequest(): Request? = request

    /** 开始一个正式请求；已有在途请求时返回 false（显式背压，不排队猜图）。 */
    fun begin(captureId: String, nowNs: Long): Boolean {
        if (request != null) return false
        request = Request(captureId, nowNs)
        resultTimestampNs = null
        imageTimestampNs = null
        bytes = null
        bufferedBytes = 0
        candidates.clear()
        return true
    }

    /**
     * CaptureResult 到达。返回 true 表示本次调用产生了一个可 poll 的完整匹配。
     * 不属于当前请求（旧 tag / 旧 epoch）的回调返回 false 并被忽略。
     */
    fun onResult(captureId: String, sensorTimestampNs: Long?): Boolean {
        val req = request ?: return false
        if (req.captureId != captureId) return false
        resultTimestampNs = sensorTimestampNs
        if (sensorTimestampNs != null) {
            // 结果先到：在有限候选里找严格相等的时间戳
            val idx = candidates.indexOfFirst { it.first == sensorTimestampNs }
            if (idx >= 0) {
                val (ts, data) = candidates.removeAt(idx)
                bufferedBytes -= data.size
                imageTimestampNs = ts
                bytes = data
            }
        }
        return isReady()
    }

    /**
     * ImageReader 图像到达。返回 true 表示产生完整匹配。
     * 只有时间戳与已到达的 CaptureResult.SENSOR_TIMESTAMP 严格相等才绑定。
     */
    fun onImage(timestampNs: Long, data: ByteArray): Boolean {
        if (request == null) return false
        if (timestampNs <= 0L) return false
        val resultTs = resultTimestampNs
        if (resultTs != null) {
            if (resultTs == timestampNs && bytes == null) {
                imageTimestampNs = timestampNs
                bytes = data
                return true
            }
            // 结果已到但时间戳不等：这不是本请求的图，丢弃
            return false
        }
        // 结果未到：有限缓存，等结果到达按时间戳精确取
        candidates.addLast(timestampNs to data)
        bufferedBytes += data.size
        while (candidates.size > maxCandidates || bufferedBytes > maxCandidateBytes) {
            val removed = candidates.removeFirstOrNull() ?: break
            bufferedBytes -= removed.second.size
        }
        return false
    }

    fun isReady(): Boolean =
        request != null && bytes != null && resultTimestampNs != null &&
            imageTimestampNs != null && resultTimestampNs == imageTimestampNs

    /** 完整匹配时返回 Outcome；否则 null（调用方继续等待或超时）。 */
    fun pollComplete(): Outcome? {
        val req = request ?: return null
        if (!isReady()) return null
        val data = bytes ?: return null
        val resultTs = resultTimestampNs ?: return null
        val imageTs = imageTimestampNs ?: return null
        request = null
        bytes = null
        candidates.clear()
        bufferedBytes = 0
        return Outcome(
            captureId = req.captureId,
            bytes = data,
            resultTimestampNs = resultTs,
            imageTimestampNs = imageTs,
            method = "EXACT_TIMESTAMP",
            deltaNs = resultTs - imageTs,
            valid = true,
            reason = null
        )
    }

    /**
     * 超时/中断：给出 UNKNOWN 终态。若只有结果没有图，bytes 为 null；
     * 不把候选里的“最近图”补进来。
     */
    fun forceUnknown(captureId: String, reason: String): Outcome? {
        val req = request ?: return null
        if (req.captureId != captureId) return null
        request = null
        val resultTs = resultTimestampNs
        val imageTs = imageTimestampNs
        val data = if (resultTs != null && imageTs != null && resultTs == imageTs) bytes else null
        candidates.clear()
        bufferedBytes = 0
        bytes = null
        return Outcome(
            captureId = req.captureId,
            bytes = data,
            resultTimestampNs = resultTs,
            imageTimestampNs = imageTs,
            method = "NONE",
            deltaNs = if (resultTs != null && imageTs != null) abs(resultTs - imageTs) else null,
            valid = false,
            reason = reason
        )
    }

    fun bufferedCandidates(): Int = candidates.size

    fun bufferedBytes(): Int = bufferedBytes
}
