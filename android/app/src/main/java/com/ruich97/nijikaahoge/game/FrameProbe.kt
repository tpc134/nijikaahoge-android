package com.ruich97.nijikaahoge.game

/**
 * Debug-only per-frame section timer. The renderer resets it at the start of
 * every frame; game code calls [mark] after interesting steps, and the spike
 * log prints the split so one long frame can be attributed to a single action
 * (texture, sound, vibration, particles, fixture rebuild, ...).
 *
 * Disabled (one volatile-free boolean check) in release builds.
 */
object FrameProbe {
    // GPU attribution probe (debug only): 0=normal 1=skip-sprites (floor
    // baseline) 2=quarter-scissor (fill-rate test) 3=no-blend (bandwidth test)
    @Volatile var gpuProbeMode = 0

    @JvmField var enabled = false
    private const val MAX = 32
    private val labels = arrayOfNulls<String>(MAX)
    private val nanos = LongArray(MAX)
    private var count = 0
    private var last = 0L
    /** Name of a gameplay event that happened in this frame, e.g. "feedRyoNormal". */
    @JvmField var event: String? = null

    fun begin() {
        if (!enabled) return
        count = 0
        event = null
        last = System.nanoTime()
    }

    /** Read and clear the event recorded during this frame. */
    fun takeEvent(): String? = event.also { event = null }

    fun mark(label: String) {
        if (!enabled) return
        val now = System.nanoTime()
        if (count < MAX) {
            labels[count] = label
            nanos[count] = now - last
            count++
        }
        last = now
    }

    fun hasMarks() = count > 0

    fun format(minMs: Float = 0.2f): String {
        val sb = StringBuilder()
        for (i in 0 until count) {
            val ms = nanos[i] / 1e6f
            if (ms < minMs) continue
            if (sb.isNotEmpty()) sb.append(',')
            sb.append(labels[i]).append('=').append("%.2f".format(ms))
        }
        return sb.toString()
    }
}
