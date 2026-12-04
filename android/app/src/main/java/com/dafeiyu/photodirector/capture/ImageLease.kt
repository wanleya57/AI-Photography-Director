package com.dafeiyu.photodirector.capture

import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * A04：本地帧的引用计数 lease。
 *
 * 生命周期规则：
 * - `acquire` 返回 1 个引用；消费端必须在 finally 中 `close`。
 * - 需要异步/多消费者时先 `retain` 再关掉当前引用，最后一个引用释放时才归还
 *   Camera2 analysis slot。
 * - `ImageLease` 本身不包含 Image/ByteArray；不序列化、不写网络。
 */
class ImageLease internal constructor(
    val frameId: String,
    private val state: LeaseState,
    private val onLastRelease: () -> Unit,
) : AutoCloseable {

    private val released = AtomicBoolean(false)

    val isReleased: Boolean get() = released.get()

    /**
     * 增加一个共享引用。当前引用已释放时返回 null，避免在零引用之后“复活”。
     */
    fun retain(): ImageLease? {
        if (released.get()) return null
        if (!state.tryRetain()) return null
        return ImageLease(frameId, state, onLastRelease)
    }

    override fun close() = release()

    fun release() {
        if (!released.compareAndSet(false, true)) return
        if (state.release()) {
            // 最后一个引用才归还 analysis slot；回调本身必须保持幂等。
            onLastRelease()
        }
    }

    internal class LeaseState(
        initialRefCount: Int,
        private val tracker: ImageLeaseTracker,
    ) {
        private var refCount = initialRefCount

        init {
            require(initialRefCount >= 1) { "initialRefCount must be >= 1" }
        }

        @Synchronized
        fun tryRetain(): Boolean {
            if (refCount <= 0) return false
            refCount += 1
            tracker.onLeaseAcquired()
            return true
        }

        /** @return true 表示这是最后一个引用。 */
        @Synchronized
        fun release(): Boolean {
            if (refCount <= 0) return false
            refCount -= 1
            tracker.onLeaseReleased()
            return refCount == 0
        }
    }

    companion object {
        fun acquire(
            frameId: String,
            tracker: ImageLeaseTracker = ImageLeaseTracker(),
            onLastRelease: () -> Unit = {},
        ): ImageLease {
            require(frameId.isNotBlank()) { "frameId must not be blank" }
            tracker.onLeaseAcquired()
            return ImageLease(
                frameId = frameId,
                state = LeaseState(initialRefCount = 1, tracker = tracker),
                onLastRelease = onLastRelease,
            )
        }
    }
}

/** A04 计数：acquire/release 对账、当前活跃 lease、峰值。 */
class ImageLeaseTracker {
    private val acquired = AtomicLong(0L)
    private val released = AtomicLong(0L)
    private val active = AtomicInteger(0)
    private val highWater = AtomicInteger(0)

    internal fun onLeaseAcquired() {
        acquired.incrementAndGet()
        val now = active.incrementAndGet()
        highWater.accumulateAndGet(now) { current, candidate -> maxOf(current, candidate) }
    }

    internal fun onLeaseReleased() {
        released.incrementAndGet()
        active.decrementAndGet()
    }

    fun snapshot(): Snapshot = Snapshot(
        acquired = acquired.get(),
        released = released.get(),
        active = active.get(),
        highWater = highWater.get(),
    )

    data class Snapshot(
        val acquired: Long,
        val released: Long,
        val active: Int,
        val highWater: Int,
    ) {
        fun asLog(): String =
            "acquired=$acquired released=$released active=$active high_water=$highWater"
    }
}

/**
 * 普通分析帧的 latest-only 门闩：同一时刻只允许一个未释放的 lease。
 * 消费端慢或异常未释放时，新帧直接丢弃，不阻塞预览/JPEG。
 */
class ImageLeaseGate(
    val tracker: ImageLeaseTracker = ImageLeaseTracker(),
) {
    private val busy = AtomicBoolean(false)
    private val accepting = AtomicBoolean(true)

    @Volatile
    private var currentLease: ImageLease? = null

    fun tryAcquire(frameId: String, onLastRelease: () -> Unit = {}): ImageLease? {
        if (!accepting.get()) return null
        if (!busy.compareAndSet(false, true)) return null
        return try {
            ImageLease.acquire(frameId, tracker) {
                currentLease = null
                busy.set(false)
                onLastRelease()
            }.also { currentLease = it }
        } catch (t: Throwable) {
            busy.set(false)
            throw t
        }
    }

    fun isBusy(): Boolean = busy.get()

    /**
     * 停止接收新帧，并释放当前仍在途的初始 lease。
     *
     * 退出/切后台时主线程队列里可能还有一帧未消费；相机已关闭后不能再让它
     * 把 analysis slot 挂住。消费端之后再次 close 是幂等的。
     */
    fun stopAccepting() {
        accepting.set(false)
        currentLease?.close()
    }

    fun snapshot(): ImageLeaseTracker.Snapshot = tracker.snapshot()
}
