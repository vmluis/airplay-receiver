package com.airplay.tv.audio

import kotlin.math.pow

/**
 * Pure, Android-free audio tuning math shared by [MirrorAudioPlayer] and the JVM unit tests.
 *
 * Keeping the clamp/gain rules here (instead of inside the Android playback object) makes them
 * deterministic and testable on a plain JVM, which is where the interesting edge cases live
 * (out-of-range preferences, `NaN` from a malformed settings file, clipping of the combined gain).
 *
 * ### Buffer size (latency vs. underruns)
 *
 * The AudioTrack buffer requested by [MirrorAudioPlayer] is expressed in AAC frames of `spf`
 * samples (480 for AAC-ELD). At the AirPlay mirroring rate of 44100 Hz one frame lasts
 * `480 / 44100 = 10.88 ms` (see [frameDurationMs]), so the buffer adds approximately:
 *
 * | frames | buffered audio |
 * |-------:|---------------:|
 * |      2 |        21.77 ms |
 * |      4 |        43.54 ms |
 * |      8 |        87.07 ms |
 * |     16 |       174.15 ms |
 *
 * A smaller buffer lowers the audio latency but leaves less head room for Wi-Fi jitter and
 * decoder hiccups, so the AudioTrack underruns more often (audible clicks/holes); a larger
 * buffer is safer but adds delay. 8 frames is the default: it covers the ~64 ms output latency
 * measured on the Chromecast HD while keeping the added audio delay below ~100 ms.
 *
 * Note that the platform may allocate at least `AudioTrack.getMinBufferSize(...)` bytes, so the
 * real device buffer can be larger than the requested frame count on some outputs.
 *
 * ### Combined volume
 *
 * The final gain sent to `AudioTrack.setVolume` is
 * `clamp(volumeLinear * 10^(boostDb / 20), 0, 1)`, computed by [combine]. The linear volume
 * [MirrorAudioPlayer.setVolume] is applied first, the dB boost second, and the result is clipped
 * to full scale (`1.0`) so a boosted stream can never clip the mixer. With `volume = 1.0` the
 * boost has no head room left and therefore no audible effect.
 */
object AudioGain {

    /** Smallest allowed AudioTrack buffer: 2 AAC frames ≈ 21.8 ms at 44.1 kHz. */
    const val MIN_BUFFER_FRAMES = 2

    /** Largest allowed AudioTrack buffer: 16 AAC frames ≈ 174.1 ms at 44.1 kHz. */
    const val MAX_BUFFER_FRAMES = 16

    /** Default AudioTrack buffer: 8 AAC frames ≈ 87.1 ms at 44.1 kHz. */
    const val DEFAULT_BUFFER_FRAMES = 8

    /** No boost (0 dB): the final gain equals the linear volume. */
    const val MIN_BOOST_DB = 0f

    /** Maximum boost: +12 dB (a linear factor of ≈3.98), clipped to full scale by [combine]. */
    const val MAX_BOOST_DB = 12f

    /** Boost used until the app configures one: 0 dB, i.e. the previous behaviour. */
    const val DEFAULT_BOOST_DB = 0f

    /** Clamps a requested AudioTrack buffer size to [MIN_BUFFER_FRAMES]..[MAX_BUFFER_FRAMES]. */
    fun clampBufferFrames(frames: Int): Int = frames.coerceIn(MIN_BUFFER_FRAMES, MAX_BUFFER_FRAMES)

    /** Clamps a requested boost to [MIN_BOOST_DB]..[MAX_BOOST_DB]; `NaN` means "no boost". */
    fun clampBoostDb(db: Float): Float {
        if (db.isNaN()) return DEFAULT_BOOST_DB
        return db.coerceIn(MIN_BOOST_DB, MAX_BOOST_DB)
    }

    /** Clamps a user volume to 0..1; `NaN` is treated as silence instead of poisoning the gain. */
    fun sanitizeVolume(volume: Float): Float {
        if (volume.isNaN()) return 0f
        return volume.coerceIn(0f, 1f)
    }

    /** Converts a (clamped) dB boost to its linear multiplier: `10^(db / 20)`. */
    fun dbToLinear(db: Float): Float = 10.0.pow(clampBoostDb(db) / 20.0).toFloat()

    /**
     * Combines the linear player volume and the dB boost into the final `AudioTrack` gain.
     *
     * Order: clamp volume to 0..1, multiply by `10^(clamp(boostDb, 0, 12) / 20)`, then clamp the
     * result to 0..1 (full scale) to prevent clipping. `NaN` inputs fall back to safe values:
     * `NaN` volume means silent, `NaN` boost means 0 dB.
     */
    fun combine(volume: Float, boostDb: Float): Float {
        val boosted = sanitizeVolume(volume) * dbToLinear(boostDb)
        if (boosted.isNaN()) return 0f
        return boosted.coerceIn(0f, 1f)
    }

    /** Duration of one AAC frame with [samplesPerFrame] samples at [sampleRate] Hz, in ms. */
    fun frameDurationMs(sampleRate: Int, samplesPerFrame: Int): Double {
        val rate = sampleRate.coerceAtLeast(1)
        val spf = samplesPerFrame.coerceAtLeast(1)
        return spf * 1000.0 / rate
    }

    /**
     * Buffered audio duration for a requested buffer of [frames] AAC frames, in ms
     * (frame count clamped to the allowed range first).
     */
    fun bufferLatencyMs(
        frames: Int,
        sampleRate: Int = AacEldConfig.SAMPLE_RATE,
        samplesPerFrame: Int = AacEldConfig.SPF_ELD,
    ): Double = clampBufferFrames(frames) * frameDurationMs(sampleRate, samplesPerFrame)
}
