package com.airplay.tv.video

/**
 * Immutable snapshot of the mirroring video decoder counters.
 *
 * @property fps frames rendered per second over the trailing 1 s window (measured with
 *   [System.nanoTime]); 0.0 when the decoder is idle or not configured.
 * @property decodedFrames frames decoded and rendered to the output surface since the decoder
 *   was created (cumulative, survives [MirrorVideoDecoder.flush] and reconfiguration).
 * @property droppedFrames access units discarded before reaching the codec because the input
 *   queue was saturated, because they arrived while no decoder was active, because the stream
 *   was flushed/reconfigured, or because they did not fit in an input buffer.
 * @property width visible width of the decoded stream (decoder output format when available,
 *   otherwise the width passed to [MirrorVideoDecoder.configure]).
 * @property height visible height of the decoded stream.
 * @property mime MediaCodec mime type of the decoder ("video/avc").
 */
data class VideoDecoderStats(
    val fps: Double,
    val decodedFrames: Long,
    val droppedFrames: Long,
    val width: Int,
    val height: Int,
    val mime: String,
)
