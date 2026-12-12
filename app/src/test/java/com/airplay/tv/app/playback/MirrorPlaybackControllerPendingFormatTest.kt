package com.airplay.tv.app.playback

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * V-05 regression: stopping the video pipeline must forget the pending sender format, so a
 * Surface recreated after the session (HOME + reopen) cannot configure the decoder with stale
 * geometry and show a black screen with a fake "active" session.
 */
class MirrorPlaybackControllerPendingFormatTest {

    @Test
    fun pendingFormatIsDroppedWhenTheSessionStops() {
        val controller = MirrorPlaybackController()
        val sink = controller.sink
        PlaybackState.update { PlaybackState.State() }

        // No decoder Surface in a JVM test: prepareVideo stores the format and reports false.
        assertFalse(sink.prepareVideo(1920, 1080, byteArrayOf(0, 0, 0, 1, 0x67)))
        assertNotNull("format must be remembered during the session", controller.pendingFormatForTest())
        assertTrue(controller.isMirrorSessionActiveForTest())

        sink.stopVideo()

        assertNull("stopVideo must clear the stale pending format", controller.pendingFormatForTest())
        assertFalse(controller.isMirrorSessionActiveForTest())
        assertFalse(PlaybackState.current.active)
    }

    @Test
    fun releaseAlsoDropsThePendingFormat() {
        val controller = MirrorPlaybackController()
        controller.sink.prepareVideo(1280, 720, byteArrayOf(0, 0, 0, 1, 0x67))
        assertNotNull(controller.pendingFormatForTest())

        controller.release()

        assertNull(controller.pendingFormatForTest())
        assertFalse(controller.isMirrorSessionActiveForTest())
    }
}
