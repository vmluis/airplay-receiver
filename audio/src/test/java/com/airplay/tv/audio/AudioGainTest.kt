package com.airplay.tv.audio

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * JVM tests for the pure tuning helpers of [AudioGain]: AudioTrack buffer clamp and the
 * combined linear-volume + dB-boost gain sent to the AudioTrack. No Android runtime needed.
 */
class AudioGainTest {

    // ------------------------------------------------------------ buffer frames clamp

    @Test
    fun `buffer frames are clamped to the 2-16 frame window`() {
        assertEquals(2, AudioGain.clampBufferFrames(Int.MIN_VALUE))
        assertEquals(2, AudioGain.clampBufferFrames(-5))
        assertEquals(2, AudioGain.clampBufferFrames(0))
        assertEquals(2, AudioGain.clampBufferFrames(1))
        assertEquals(2, AudioGain.clampBufferFrames(2))
        assertEquals(8, AudioGain.clampBufferFrames(8))
        assertEquals(16, AudioGain.clampBufferFrames(16))
        assertEquals(16, AudioGain.clampBufferFrames(17))
        assertEquals(16, AudioGain.clampBufferFrames(64))
        assertEquals(16, AudioGain.clampBufferFrames(Int.MAX_VALUE))
    }

    @Test
    fun `the default buffer is 8 frames and the documented tiers are inside the window`() {
        assertEquals(8, AudioGain.DEFAULT_BUFFER_FRAMES)
        for (frames in listOf(2, 4, 8, 16)) {
            assertEquals(frames, AudioGain.clampBufferFrames(frames))
        }
        assertEquals(2, AudioGain.MIN_BUFFER_FRAMES)
        assertEquals(16, AudioGain.MAX_BUFFER_FRAMES)
    }

    @Test
    fun `buffer latency follows the AAC frame duration at 44_1 kHz`() {
        // One 480 sample AAC-ELD frame at 44100 Hz lasts 10.884 ms.
        assertEquals(10.884353, AudioGain.frameDurationMs(44100, 480), 1e-6)
        assertEquals(21.768707, AudioGain.bufferLatencyMs(2), 1e-6)
        assertEquals(43.537415, AudioGain.bufferLatencyMs(4), 1e-6)
        assertEquals(87.074830, AudioGain.bufferLatencyMs(8), 1e-6)
        assertEquals(174.149660, AudioGain.bufferLatencyMs(16), 1e-6)
        // An out-of-range request is clamped before the latency is computed.
        assertEquals(AudioGain.bufferLatencyMs(16), AudioGain.bufferLatencyMs(1000), 1e-9)
        assertEquals(AudioGain.bufferLatencyMs(2), AudioGain.bufferLatencyMs(0), 1e-9)
        // AAC-LC frames are 1024 samples, so a frame lasts longer.
        assertEquals(23.219955, AudioGain.frameDurationMs(44100, 1024), 1e-6)
    }

    // -------------------------------------------------------------- boost clamp

    @Test
    fun `boost is clamped to 0-12 dB and NaN means no boost`() {
        assertEquals(0f, AudioGain.clampBoostDb(-12f), 0f)
        assertEquals(0f, AudioGain.clampBoostDb(-0.1f), 0f)
        assertEquals(0f, AudioGain.clampBoostDb(0f), 0f)
        assertEquals(6f, AudioGain.clampBoostDb(6f), 1e-6f)
        assertEquals(12f, AudioGain.clampBoostDb(12f), 1e-6f)
        assertEquals(12f, AudioGain.clampBoostDb(12.1f), 1e-6f)
        assertEquals(12f, AudioGain.clampBoostDb(Float.POSITIVE_INFINITY), 0f)
        assertEquals(0f, AudioGain.clampBoostDb(Float.NaN), 0f)
    }

    @Test
    fun `dB to linear conversion matches the standard formula`() {
        assertEquals(1f, AudioGain.dbToLinear(0f), 1e-6f)
        assertEquals(1.412538f, AudioGain.dbToLinear(3f), 1e-6f)
        assertEquals(2f, AudioGain.dbToLinear(6.0206f), 1e-3f)
        assertEquals(3.981072f, AudioGain.dbToLinear(12f), 1e-5f)
        // Out-of-range boosts are clamped before conversion.
        assertEquals(AudioGain.dbToLinear(12f), AudioGain.dbToLinear(100f), 0f)
        assertEquals(1f, AudioGain.dbToLinear(-6f), 0f)
    }

    // ------------------------------------------------------------ combined gain

    @Test
    fun `zero boost reproduces the plain volume`() {
        for (volume in listOf(0f, 0.1f, 0.5f, 0.8f, 0.99f, 1f)) {
            assertEquals(volume, AudioGain.combine(volume, 0f), 1e-6f)
        }
    }

    @Test
    fun `volume and boost combine as volume times the linear boost`() {
        // 0.5 * 10^(6.0206/20) = 0.5 * 2 = 1.0
        assertEquals(1f, AudioGain.combine(0.5f, 6.0206f), 1e-3f)
        // 0.1 * 10^(12/20) = 0.3981
        assertEquals(0.398107f, AudioGain.combine(0.1f, 12f), 1e-5f)
        // 0.25 * 10^(6/20) = 0.25 * 1.995262 = 0.498815
        assertEquals(0.498816f, AudioGain.combine(0.25f, 6f), 1e-5f)
        // Full volume with no boost stays full scale.
        assertEquals(1f, AudioGain.combine(1f, 0f), 1e-6f)
        // Silence stays silent whatever the boost.
        assertEquals(0f, AudioGain.combine(0f, 12f), 0f)
    }

    @Test
    fun `combined gain is clipped to full scale to avoid clipping`() {
        // 0.8 * 3.981 = 3.18 -> clipped to 1.0.
        assertEquals(1f, AudioGain.combine(0.8f, 12f), 0f)
        assertEquals(1f, AudioGain.combine(1f, 12f), 0f)
        assertEquals(1f, AudioGain.combine(1f, 6f), 0f)
        // No combination can ever exceed full scale.
        for (volume in 0..10) {
            for (db in 0..12) {
                val gain = AudioGain.combine(volume / 10f, db.toFloat())
                assertEquals(true, gain in 0f..1f)
            }
        }
    }

    @Test
    fun `out of range and NaN inputs fall back to safe gains`() {
        // Volume is clamped to 0..1 before the boost.
        assertEquals(0f, AudioGain.combine(-0.5f, 0f), 0f)
        assertEquals(1f, AudioGain.combine(2f, 0f), 0f)
        assertEquals(0f, AudioGain.combine(-2f, 12f), 0f)
        // NaN boost is 0 dB; NaN volume is silence (never NaN/undefined output).
        assertEquals(0.5f, AudioGain.combine(0.5f, Float.NaN), 1e-6f)
        assertEquals(0f, AudioGain.combine(Float.NaN, 6f), 0f)
        // Out-of-range boost is clamped to 0..12 dB.
        assertEquals(AudioGain.combine(0.2f, 12f), AudioGain.combine(0.2f, 60f), 0f)
        assertEquals(0.2f, AudioGain.combine(0.2f, -20f), 1e-6f)
    }

    @Test
    fun `sanitized volume is always finite and in range`() {
        assertEquals(0f, AudioGain.sanitizeVolume(Float.NaN), 0f)
        assertEquals(0f, AudioGain.sanitizeVolume(-1f), 0f)
        assertEquals(1f, AudioGain.sanitizeVolume(2f), 0f)
        assertEquals(0.8f, AudioGain.sanitizeVolume(0.8f), 1e-6f)
    }
}
