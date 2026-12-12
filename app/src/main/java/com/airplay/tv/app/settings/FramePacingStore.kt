package com.airplay.tv.app.settings

import android.content.Context
import com.airplay.tv.settings.ReceiverPreferences
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Observable store for the display-smoothing options:
 *
 *  - `framePacing`: pace the renderer with the display vsync (Choreographer) instead of blocking
 *    on `eglSwapBuffers`.
 *  - `matchDisplayFrameRate`: ask the TV to switch its display mode to the source frame rate
 *    (e.g. 60,000 Hz for a 60 fps stream) to avoid judder.
 *
 * Same observer pattern as [ImageSettingsStore]: the settings screen writes here, the playback
 * screen listens and applies the values to [com.airplay.tv.renderer.AirPlayVideoView] in real
 * time. Persistence lives in [ReceiverPreferences] (SharedPreferences) so the choice survives
 * reboots and is applied again on the next launch.
 */
object FramePacingStore {

    data class State(
        val framePacing: Boolean = true,
        val matchDisplayFrameRate: Boolean = true,
    )

    @Volatile
    private var prefs: ReceiverPreferences? = null

    @Volatile
    var current: State = State()
        private set

    private val listeners = CopyOnWriteArrayList<(State) -> Unit>()

    /** Idempotent; safe to call from every activity before reading [current]. */
    @Synchronized
    fun initialize(context: Context) {
        if (prefs != null) return
        val preferences = ReceiverPreferences(context.applicationContext)
        prefs = preferences
        current = State(
            framePacing = preferences.framePacing,
            matchDisplayFrameRate = preferences.matchDisplayFrameRate,
        )
    }

    fun update(transform: (State) -> State) {
        val updated = transform(current)
        if (updated == current) return
        val preferences = prefs
        if (preferences != null) {
            preferences.framePacing = updated.framePacing
            preferences.matchDisplayFrameRate = updated.matchDisplayFrameRate
        }
        current = updated
        for (listener in listeners) runCatching { listener(updated) }
    }

    fun setFramePacing(enabled: Boolean) = update { it.copy(framePacing = enabled) }

    fun setMatchDisplayFrameRate(enabled: Boolean) = update { it.copy(matchDisplayFrameRate = enabled) }

    fun addListener(listener: (State) -> Unit) {
        listeners.addIfAbsent(listener)
        listener(current)
    }

    fun removeListener(listener: (State) -> Unit) {
        listeners.remove(listener)
    }
}
