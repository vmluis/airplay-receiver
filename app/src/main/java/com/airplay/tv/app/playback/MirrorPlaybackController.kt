package com.airplay.tv.app.playback

import android.content.Context
import android.view.Surface
import com.airplay.tv.audio.MirrorAudioPlayer
import com.airplay.tv.core.Logs
import com.airplay.tv.core.Secrets
import com.airplay.tv.imageprocessing.ImageConfig
import com.airplay.tv.protocol.AudioSink
import com.airplay.tv.protocol.PlaybackSink
import com.airplay.tv.settings.ReceiverPreferences
import com.airplay.tv.video.MirrorVideoDecoder
import com.airplay.tv.video.VideoDecoderStats

/**
 * Owns the H.264 decoder for the mirroring session and the AAC-ELD audio player. The UI
 * supplies the decoder output [Surface] (owned by the OpenGL renderer); the protocol layer
 * only calls the [PlaybackSink] methods, so networking and playback stay decoupled.
 *
 * The audio pipeline is created on demand from [PlaybackSink.createAudioSink] when the SETUP
 * announces stream type 96, and released together with the video pipeline on
 * [PlaybackSink.stopVideo] / [release] / session teardown.
 */
class MirrorPlaybackController(private val appContext: Context? = null) {

    interface Listener {
        fun onVideoFormatChanged(width: Int, height: Int)
        fun onPlaybackActiveChanged(active: Boolean)
        fun onDecoderStats(stats: VideoDecoderStats)
    }

    @Volatile private var listener: Listener? = null
    private val decoder = MirrorVideoDecoder()
    private var surface: Surface? = null
    @Volatile private var prepared = false
    @Volatile private var configuredWidth = 0
    @Volatile private var configuredHeight = 0
    @Volatile private var pendingFormat: Triple<Int, Int, ByteArray>? = null

    /**
     * True between a successful `prepareVideo` (sender announced SPS/PPS) and `stopVideo`.
     * A Surface recreated *after* the session ended must not configure the decoder with the
     * stale pending format (black screen + fake session, bug V-05).
     */
    @Volatile private var mirrorSessionActive = false
    @Volatile private var warmed = false
    private val prewarmLock = Any()

    private val audioLock = Any()
    private var audioPlayer: MirrorAudioPlayer? = null
    @Volatile private var liveBoostDb: Float = 0f
    @Volatile private var liveEnabled: Boolean = true
    @Volatile private var audioSink: AudioSink? = null
    @Volatile private var audioVolume: Float = MirrorAudioPlayer.DEFAULT_VOLUME

    val sink: PlaybackSink = object : PlaybackSink {
        override fun prepareVideo(width: Int, height: Int, spsPpsAnnexB: ByteArray): Boolean {
            mirrorSessionActive = true
            pendingFormat = Triple(width, height, spsPpsAnnexB)
            val target = surface
            if (target == null) {
                Logs.w("Playback", "prepareVideo(${width}x$height) without decoder surface yet; will configure when available")
                return false
            }
            if (prepared && configuredWidth == width && configuredHeight == height) {
                return true
            }
            synchronized(prewarmLock) {
                val canReuseWarmCodec = warmed && width == PREWARM_WIDTH && height == PREWARM_HEIGHT
                if (canReuseWarmCodec) {
                    // The decoder was created when the surface appeared (prewarm) with the same
                    // geometry; SPS/PPS travel in-band with the first access unit so the codec
                    // starts decoding immediately instead of paying the ~500 ms creation cost.
                    Logs.i("Playback", "Reusing prewarmed decoder for ${width}x$height (fast start)")
                    prepared = true
                } else {
                    prepared = decoder.configure(target, width, height, spsPpsAnnexB)
                }
                warmed = false
            }
            configuredWidth = width
            configuredHeight = height
            if (prepared) {
                PlaybackState.update {
                    it.copy(active = true, width = width, height = height, lastError = null)
                }
                listener?.onVideoFormatChanged(width, height)
                listener?.onPlaybackActiveChanged(true)
                Logs.i("Playback", "Decoder configured for ${width}x$height")
            } else {
                PlaybackState.update { it.copy(active = false, lastError = "No se pudo configurar el decodificador") }
            }
            return prepared
        }

        override fun submitVideo(annexB: ByteArray, presentationTimeUs: Long, isKeyFrame: Boolean) {
            if (!prepared) return
            decoder.submitAnnexB(annexB, presentationTimeUs)
        }

        override fun stopVideo() {
            // A stopped session must forget the sender format: otherwise recreating the Surface
            // later reconfigures the decoder with stale geometry and shows a black screen (V-05).
            mirrorSessionActive = false
            pendingFormat = null
            warmed = false
            // Audio outlives video pauses, but a stopped session releases the whole pipeline.
            releaseAudio()
            if (!prepared && !PlaybackState.current.active) return
            Logs.i("Playback", "Stopping video pipeline")
            prepared = false
            decoder.release()
            PlaybackState.update { it.copy(active = false, decoderFps = 0.0) }
            listener?.onPlaybackActiveChanged(false)
        }

        override fun onSenderPaused() {
            Logs.i("Playback", "Sender paused the stream")
        }

        override fun onSenderResumed() {
            Logs.i("Playback", "Sender resumed the stream")
        }

        override fun createAudioSink(sampleRate: Int, channels: Int, eiv: ByteArray, spf: Int, ct: Int): AudioSink? {
            Logs.i(
                "Audio",
                "Creating audio pipeline: ${sampleRate} Hz, ${channels} ch, spf=$spf, ct=$ct, " +
                    "eiv=${Secrets.describe(eiv)}",
            )
            val player = MirrorAudioPlayer()
            val prefs = appContext?.let { ReceiverPreferences(it) }
            // Latency profile biases the AudioTrack buffer: lower latency on "ultra", more
            // robustness on "quality". The user preference is the baseline in both cases.
            val configuredFrames = prefs?.audioBufferFrames ?: 8
            val latencyProfileFrames = when (prefs?.latencyProfile) {
                "ultra" -> minOf(configuredFrames, 4)
                "quality" -> maxOf(configuredFrames, 8)
                else -> configuredFrames
            }
            player.setBufferFrames(latencyProfileFrames)
            val boostDb = prefs?.audioBoostDb ?: 0f
            player.setVolumeBoostDb(boostDb)
            Logs.i(
                "Audio",
                "Audio options: buffer=${latencyProfileFrames} frames " +
                    "(${"%.1f".format(latencyProfileFrames * 10.88)} ms), boost=%.1f dB".format(boostDb),
            )
            if (!player.start(sampleRate, channels, spf, ct, appContext)) {
                Logs.e("Audio", "Audio player could not be started; mirroring audio will be silent")
                runCatching { player.stop() }
                return null
            }
            val volume = if (liveEnabled) currentVolume() else 0f
            player.setVolume(volume)
            val previous = synchronized(audioLock) {
                val old = audioPlayer
                audioPlayer = player
                old
            }
            previous?.let { runCatching { it.stop() } }
            val delegate = object : AudioSink {
                override fun submitRtpPacket(data: ByteArray, length: Int) = player.submitRtpPacket(data, length)

                override fun setVolume(volume: Float) {
                    audioVolume = volume.coerceIn(0f, 1f)
                    player.setVolume(audioVolume)
                }

                override fun stop() = releaseAudio()
            }
            audioSink = delegate
            Logs.i("Audio", "Audio pipeline active (volume=%.2f)".format(volume))
            return delegate
        }

        override fun setVolume(volume: Float) {
            audioVolume = volume.coerceIn(0f, 1f)
            synchronized(audioLock) { audioPlayer?.setVolume(audioVolume) }
            Logs.i("Audio", "Volume set to %.2f".format(audioVolume))
        }
    }

    init {
        decoder.setStatsListener { stats ->
            PlaybackState.update {
                it.copy(
                    decoderFps = stats.fps,
                    decodedFrames = stats.decodedFrames,
                    droppedFrames = stats.droppedFrames,
                    width = if (stats.width > 0) stats.width else it.width,
                    height = if (stats.height > 0) stats.height else it.height,
                )
            }
            listener?.onDecoderStats(stats)
        }
    }

    /**
     * Applies volume, boost and mute state to the running audio pipeline immediately. Called by
     * the service when the user changes audio settings while mirroring.
     */
    fun applyLiveAudioSettings(volume: Float, boostDb: Float, enabled: Boolean) {
        audioVolume = if (enabled) volume.coerceIn(0f, 1f) else 0f
        liveBoostDb = boostDb.coerceIn(0f, 12f)
        liveEnabled = enabled
        synchronized(audioLock) {
            audioPlayer?.let { player ->
                player.setVolumeBoostDb(liveBoostDb)
                player.setVolume(audioVolume)
            }
        }
        Logs.i(
            "Audio",
            "Live audio settings: enabled=$enabled volume=%.2f boost=%.1f dB".format(audioVolume, liveBoostDb),
        )
    }

    /** Volume configured by the user (ReceiverPreferences), 0.8 when it is not available. */
    private fun currentVolume(): Float = appContext?.let { context ->
        runCatching { ReceiverPreferences(context).volume }.getOrElse { error ->
            Logs.w("Audio", "Could not read volume preference: ${error.message}")
            audioVolume
        }
    } ?: audioVolume

    /** Releases the audio pipeline if it is running. Idempotent. */
    private fun releaseAudio() {
        val player = synchronized(audioLock) {
            val current = audioPlayer
            audioPlayer = null
            current
        }
        audioSink = null
        player ?: return
        Logs.i("Audio", "Releasing audio pipeline: ${runCatching { player.stats().describe() }.getOrNull() ?: ""}")
        runCatching { player.stop() }
    }

    fun setListener(listener: Listener?) {
        this.listener = listener
    }

    /**
     * Called by the UI when the GL renderer surface becomes available or is destroyed.
     *
     * While a mirroring session is alive the decoder is **not** destroyed when the activity is
     * closed: its output surface is switched to a dummy one (frames are decoded and dropped, so
     * the H.264 reference frames stay valid) and swapped back with
     * [MirrorVideoDecoder.setOutputSurface] when the UI returns. This is what avoids the black
     * video after closing/reopening the app (the old code recreated the decoder and the sender's
     * next frames were P-frames referencing frames the new decoder never saw).
     */
    fun setSurface(newSurface: Surface?) {
        surface = newSurface
        if (newSurface == null) {
            warmed = false
            if (prepared) {
                decoder.setOutputSurface(null)
                Logs.i("Playback", "Decoder surface detached; pipeline kept alive (rendering paused)")
            } else {
                Logs.i("Playback", "Decoder surface detached")
            }
            return
        }
        if (prepared && mirrorSessionActive) {
            val pending = pendingFormat
            if (pending != null &&
                (configuredWidth != pending.first || configuredHeight != pending.second)
            ) {
                // The sender changed resolution while the UI was away: a full reconfigure is the
                // only safe option (MediaCodec cannot switch CSD/geometry in place).
                Logs.i(
                    "Playback",
                    "Format changed while detached (${configuredWidth}x$configuredHeight -> " +
                        "${pending.first}x${pending.second}); reconfiguring decoder",
                )
                prepared = false
                decoder.release()
                sink.prepareVideo(pending.first, pending.second, pending.third)
            } else {
                decoder.setOutputSurface(newSurface)
                PlaybackState.update { it.copy(active = true, lastError = null) }
                listener?.onPlaybackActiveChanged(true)
                Logs.i("Playback", "Decoder output surface attached (pipeline preserved)")
            }
            return
        }
        if (prepared) {
            // The session ended while the UI was away: drop the stale pipeline.
            Logs.i("Playback", "Decoder surface attached without a live session; resetting pipeline")
            prepared = false
            decoder.release()
        }
        // Only reconfigure from the sender format while the mirroring session is alive.
        val pending = if (mirrorSessionActive) pendingFormat else null
        if (pending != null) {
            Logs.i("Playback", "Configuring decoder with pending format ${pending.first}x${pending.second}")
            sink.prepareVideo(pending.first, pending.second, pending.third)
        } else {
            startPrewarm(newSurface)
        }
    }

    /**
     * Creates the MediaCodec ahead of the first mirroring session so the sender's first frame is
     * displayed ~500 ms sooner. Failure is harmless: the decoder is created on demand later.
     */
    private fun startPrewarm(surface: Surface) {
        val thread = Thread({
            synchronized(prewarmLock) {
                if (prepared || this.surface !== surface) return@Thread
                val startNanos = System.nanoTime()
                val ok = decoder.configure(surface, PREWARM_WIDTH, PREWARM_HEIGHT, null)
                warmed = ok
                if (ok) {
                    Logs.i(
                        "Playback",
                        "Decoder prewarmed for ${PREWARM_WIDTH}x$PREWARM_HEIGHT in " +
                            "${(System.nanoTime() - startNanos) / 1_000_000} ms (fast first frame)",
                    )
                } else {
                    Logs.w("Playback", "Decoder prewarm failed; will configure on demand")
                }
            }
        }, "decoder-prewarm")
        thread.isDaemon = true
        thread.start()
    }

    fun applyImageConfig(config: ImageConfig) {
        // Image config is consumed by the renderer; kept here so it can be persisted centrally.
        listener?.let { /* renderer view is updated by the UI layer */ }
    }

    private companion object {
        const val PREWARM_WIDTH = 1920
        const val PREWARM_HEIGHT = 1080
    }

    fun release() {
        releaseAudio()
        prepared = false
        mirrorSessionActive = false
        pendingFormat = null
        warmed = false
        decoder.release()
        // NOTE: the Surface reference is intentionally kept: it belongs to the renderer view and
        // is only invalidated through setSurface(null) when the UI surface is destroyed. Clearing
        // it here made the next session start without a decoder surface (prepareVideo -> false)
        // after any session teardown, leaving the video pipeline inactive until the view was
        // recreated.
        configuredWidth = 0
        configuredHeight = 0
        PlaybackState.update { PlaybackState.State() }
    }

    /** Test/diagnostics hook: pending sender format while a session is active (V-05). */
    internal fun pendingFormatForTest(): Triple<Int, Int, ByteArray>? =
        if (mirrorSessionActive) pendingFormat else null

    /** Test/diagnostics hook: whether a mirroring session is active. */
    internal fun isMirrorSessionActiveForTest(): Boolean = mirrorSessionActive
}
