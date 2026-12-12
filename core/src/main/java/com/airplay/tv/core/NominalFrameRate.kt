package com.airplay.tv.core

import kotlin.math.abs

/**
 * Stabilises the noisy frame rate measured from the video stream into the *nominal* source
 * cadence advertised by the sender (24/25/30/48/50/60/120).
 *
 * The receiver used to feed the measured FPS (18…81 fps on a 60 fps stream) straight into the
 * display frame-rate hint, which made `Surface.setFrameRate(..., CHANGE_FRAME_RATE_ALWAYS)` run
 * roughly once per second and switched the TV mode back and forth. The measured rate is only
 * accepted when it is within [tolerance] of a nominal cadence; otherwise the previous nominal
 * value is kept (hysteresis), so a single noisy sample never changes the hint.
 */
class NominalFrameRate(
    private val candidates: IntArray = DEFAULT_CANDIDATES,
    private val tolerance: Double = 0.08,
) {

    @Volatile
    var current: Int = 0
        private set

    /** Feeds one measured FPS sample; returns the current nominal value (0 = unknown). */
    @Synchronized
    fun update(measuredFps: Double): Int {
        if (!measuredFps.isFinite() || measuredFps <= 0.0) return current
        var best = 0
        var bestDelta = Double.MAX_VALUE
        for (candidate in candidates) {
            val delta = abs(measuredFps - candidate)
            if (delta < bestDelta) {
                bestDelta = delta
                best = candidate
            }
        }
        if (best == 0 || bestDelta > best * tolerance) return current
        if (best != current) current = best
        return current
    }

    @Synchronized
    fun reset() {
        current = 0
    }

    companion object {
        val DEFAULT_CANDIDATES = intArrayOf(24, 25, 30, 48, 50, 60, 120)
    }
}
