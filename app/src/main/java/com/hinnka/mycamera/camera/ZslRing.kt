package com.hinnka.mycamera.camera

import android.hardware.camera2.TotalCaptureResult
import com.hinnka.mycamera.model.SafeImage

data class ZslFrame(val image: SafeImage, val result: TotalCaptureResult, val timestampNs: Long)

/** Tags repeating requests whose capture-reader images belong to the ring rather than to a shot. */
object ZslStreamTag

/**
 * The newest capture-stream frames kept while the viewfinder runs. Every frame in it holds one of the
 * capture reader's buffers until it is evicted, taken or cleared. Safe to use from any thread.
 */
class ZslRing(val capacity: Int) {
    private val frames = ArrayDeque<ZslFrame>(capacity)

    val size: Int
        get() = synchronized(frames) { frames.size }

    /** Adds [frame] and closes the oldest frames beyond [capacity]. */
    fun offer(frame: ZslFrame) {
        val evicted = synchronized(frames) {
            frames.addLast(frame)
            buildList { while (frames.size > capacity) add(frames.removeFirst()) }
        }
        evicted.forEach { it.image.close() }
    }

    /** Removes up to [max] of the newest frames that [accept] and returns them oldest first; the caller then owns them. */
    fun takeNewest(max: Int, accept: (ZslFrame) -> Boolean): List<ZslFrame> = synchronized(frames) {
        val taken = frames.asReversed().filter(accept).take(max)
        frames.removeAll { frame -> taken.any { it === frame } }
        taken.asReversed()
    }

    /** Closes every frame. */
    fun clear() {
        val all = synchronized(frames) { frames.toList().also { frames.clear() } }
        all.forEach { it.image.close() }
    }

    companion object {
        const val DEFAULT_BUDGET_MB = 128
        const val MIN_CAPACITY = 2

        // A stack takes at most this many frames, so a deeper ring holds nothing a shot could use.
        const val MAX_CAPACITY = MultiFrameConfig.MAX_FRAME_COUNT

        fun capacityFor(width: Int, height: Int, budgetMb: Int): Int {
            val frameBytes = width.toLong() * height * 3 / 2
            return (budgetMb.toLong() * 1024 * 1024 / frameBytes).toInt().coerceIn(MIN_CAPACITY, MAX_CAPACITY)
        }
    }
}
