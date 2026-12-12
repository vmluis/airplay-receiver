package com.airplay.tv.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JVM tests that [MirrorAudioPlayer] wiring clamps the new settings and exposes the effective
 * values through its getters and [MirrorAudioStats]. No Android device/AudioTrack is created:
 * the setters only update the stored configuration and the stats snapshot.
 */
class MirrorAudioPlayerTuningTest {

    @Test
    fun `player clamps buffer frames and reports the effective value`() {
        val player = MirrorAudioPlayer()
        assertEquals(AudioGain.DEFAULT_BUFFER_FRAMES, player.bufferFrames())

        player.setBufferFrames(1)
        assertEquals(AudioGain.MIN_BUFFER_FRAMES, player.bufferFrames())
        assertEquals(2, player.stats().bufferFrames)

        player.setBufferFrames(100)
        assertEquals(AudioGain.MAX_BUFFER_FRAMES, player.bufferFrames())
        assertEquals(16, player.stats().bufferFrames)

        player.setBufferFrames(4)
        assertEquals(4, player.bufferFrames())
        assertEquals(4, player.stats().bufferFrames)
    }

    @Test
    fun `player clamps volume boost and reports the effective value`() {
        val player = MirrorAudioPlayer()
        assertEquals(0f, player.volumeBoostDb(), 0f)
        assertEquals(0f, player.stats().volumeBoostDb, 0f)

        player.setVolumeBoostDb(-6f)
        assertEquals(0f, player.volumeBoostDb(), 0f)

        player.setVolumeBoostDb(6.5f)
        assertEquals(6.5f, player.volumeBoostDb(), 1e-6f)
        assertEquals(6.5f, player.stats().volumeBoostDb, 1e-6f)

        player.setVolumeBoostDb(99f)
        assertEquals(AudioGain.MAX_BOOST_DB, player.volumeBoostDb(), 0f)

        player.setVolumeBoostDb(Float.NaN)
        assertEquals(0f, player.volumeBoostDb(), 0f)
    }

    @Test
    fun `stats describe includes the effective buffer and boost for the periodic log`() {
        val player = MirrorAudioPlayer()
        player.setBufferFrames(4)
        player.setVolumeBoostDb(6f)
        val line = player.stats().describe()

        assertTrue(line, line.contains("buffer=4f"))
        // Decimal separator follows the JVM locale: accept "6.0"/"6,0" by only checking the value.
        assertTrue(line, line.contains("boost=6"))
        assertTrue(line, line.contains("dB"))
        // The pre-existing counters are still there.
        assertTrue(line, line.contains("underruns="))
        assertTrue(line, line.contains("dropped="))
    }

    @Test
    fun `public defaults and the pre-existing API stay unchanged`() {
        // New constants are additive; the old DEFAULT_VOLUME is untouched.
        assertEquals(AudioGain.DEFAULT_BUFFER_FRAMES, MirrorAudioPlayer.DEFAULT_BUFFER_FRAMES)
        assertEquals(0f, MirrorAudioPlayer.DEFAULT_VOLUME_BOOST_DB, 0f)
        assertEquals(0.8f, MirrorAudioPlayer.DEFAULT_VOLUME, 0f)
        // A fresh player still defaults to the 8 frame buffer, zero boost and no output running.
        val player = MirrorAudioPlayer()
        assertEquals(8, player.bufferFrames())
        assertEquals(0f, player.volumeBoostDb(), 0f)
        assertFalse(player.isRunning)
        assertFalse(player.stats().playing)
        assertEquals(null, player.stats().lastError)
    }

    @Test
    fun `volume and boost setters compose without a live AudioTrack`() {
        val player = MirrorAudioPlayer()
        // Both orders must be safe before start(); no AudioTrack exists yet.
        player.setVolumeBoostDb(12f)
        player.setVolume(0.5f)
        player.setVolume(Float.NaN)
        player.setVolume(2f)
        player.setVolumeBoostDb(3f)

        val stats = player.stats()
        assertFalse(player.isRunning)
        assertFalse(stats.playing)
        assertEquals(3f, stats.volumeBoostDb, 1e-6f)
        assertEquals(8, stats.bufferFrames)
        // The clamped combination is always a legal AudioTrack volume.
        val gain = AudioGain.combine(2f, 3f)
        assertEquals(true, gain in 0f..1f)
    }
}
