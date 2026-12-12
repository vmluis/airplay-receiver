package com.airplay.tv.protocol

/**
 * Playback sink for one AirPlay audio stream. Created by [PlaybackSink.createAudioSink] when the
 * SETUP request announces the mirroring audio stream (stream type 96) and torn down with the
 * session. Implementations live in the app/audio modules and never block the network thread.
 */
interface AudioSink {
    /**
     * Feeds one RTP audio datagram whose payload has already been AES-128-CBC decrypted by
     * `AudioStreamReceiver` (the 12 byte RTP header is still in place).
     * Called from the audio UDP receive thread.
     */
    fun submitRtpPacket(data: ByteArray, length: Int)

    /** Sets the playback volume (0.0 .. 1.0). Default implementation ignores it. */
    fun setVolume(volume: Float) {}

    /** Stops playback and releases every native resource. Must be idempotent. */
    fun stop()
}

/**
 * Bridge between the network protocol (which must never touch Android UI/GPU/media classes
 * directly) and the audio/video playback pipeline implemented by the app module.
 */
interface PlaybackSink {
    /**
     * Called when the sender announced the video geometry and SPS/PPS. Returns false when no
     * decoder surface is available yet; the receiver still completes the protocol handshake.
     */
    fun prepareVideo(width: Int, height: Int, spsPpsAnnexB: ByteArray): Boolean

    /** A ready-to-decode Annex-B access unit. May be called from the network thread. */
    fun submitVideo(annexB: ByteArray, presentationTimeUs: Long, isKeyFrame: Boolean)

    fun stopVideo()

    fun onSenderPaused() {}
    fun onSenderResumed() {}

    /**
     * Creates the playback pipeline for the mirroring audio stream (SETUP stream type 96).
     *
     * @param sampleRate PCM sample rate of the audio stream (44100 Hz for mirroring).
     * @param channels channel count (2 for mirroring audio).
     * @param eiv 16 byte AES-128-CBC IV from the SETUP root plist ("eiv"). The protocol layer
     *   already uses it to decrypt each packet; it is passed here for diagnostics/symmetry.
     * @param spf AAC samples per frame announced in the SETUP stream (480 for AAC-ELD).
     * @param ct compression type: 8 = AAC-ELD (mirroring), 2/4 = AAC-LC variants.
     * @return the audio sink to feed, or null when this receiver cannot play audio. The
     *   default implementation returns null so receivers without an audio pipeline still work.
     */
    fun createAudioSink(sampleRate: Int, channels: Int, eiv: ByteArray, spf: Int, ct: Int): AudioSink? = null

    /** Optional volume notification; no-op by default so existing receivers keep compiling. */
    fun setVolume(volume: Float) {}
}
