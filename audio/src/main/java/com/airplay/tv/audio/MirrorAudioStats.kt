package com.airplay.tv.audio

/**
 * Snapshot of the AirPlay mirroring audio pipeline (stream type 96) counters.
 *
 * The pipeline is: UDP RTP datagram -> AES-128-CBC payload decryption (:protocol) -> RTP parse
 * -> MediaCodec AAC-ELD decode -> PCM -> AudioTrack. [packetsReceived] counts datagrams handed
 * to the player, [decodedFrames] the decoder output buffers written to the AudioTrack and
 * [underruns] the AudioTrack underrun counter (API 24+). Rates are measured over the last
 * stats window (5 s).
 */
data class MirrorAudioStats(
    /** RTP audio packets accepted by the player (after filtering control/empty packets). */
    val packetsReceived: Long = 0,
    /** AAC frames successfully decoded and written to the AudioTrack. */
    val decodedFrames: Long = 0,
    /** Bytes of PCM written to the AudioTrack. */
    val pcmBytes: Long = 0,
    /** AudioTrack underrun counter (holes in the playback buffer). */
    val underruns: Long = 0,
    val packetsPerSecond: Double = 0.0,
    val kbytesPerSecond: Double = 0.0,
    val codec: String = "unknown",
    val sampleRate: Int = 0,
    val channels: Int = 0,
    val spf: Int = 0,
    /**
     * AudioTrack buffer size currently configured, in AAC frames of [spf] samples
     * (2..16, ≈21.8..174.1 ms at 44.1 kHz). A change requested while the track is live is
     * reflected here and takes effect on the next start/rebuild.
     */
    val bufferFrames: Int = AudioGain.DEFAULT_BUFFER_FRAMES,
    /** Extra gain applied on top of the linear volume, in dB (0..12, clipped to full scale). */
    val volumeBoostDb: Float = AudioGain.DEFAULT_BOOST_DB,
    /** Packets discarded because their RTP sequence number was already seen. */
    val duplicatePackets: Long = 0,
    /** Packets discarded because the pending-frame queue was full. */
    val droppedPackets: Long = 0,
    val decoderErrors: Long = 0,
    val playing: Boolean = false,
    val lastError: String? = null,
) {
    /** One-line summary used by the periodic "audio stats" log. */
    fun describe(): String =
        "%.1f pkt/s, %.1f kB/s, frames=%d, pcm=%.1f kB, underruns=%d, dup=%d, dropped=%d, errors=%d, buffer=%df, boost=%.1fdB"
            .format(
                packetsPerSecond,
                kbytesPerSecond,
                decodedFrames,
                pcmBytes / 1024.0,
                underruns,
                duplicatePackets,
                droppedPackets,
                decoderErrors,
                bufferFrames,
                volumeBoostDb,
            )
}
