package com.airplay.tv.app.settings

import android.app.Activity
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.View
import android.widget.TextView
import com.airplay.tv.app.R
import com.airplay.tv.app.playback.PlaybackState
import com.airplay.tv.core.Logs
import com.airplay.tv.imageprocessing.ImageConfig
import com.airplay.tv.imageprocessing.ImageTransform
import com.airplay.tv.imageprocessing.ScaleMode
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Discreet quick-settings overlay shown on top of the mirrored video.
 *
 * Open with MENU (or OK) while a session is active, close with MENU, OK on "Cerrar" or BACK.
 * It only edits the [ImageSettingsStore], so the renderer keeps presenting frames and the video
 * is never stopped or re-attached: the panel is a translucent strip on top of the live surface.
 *
 * While the panel is visible it also shows a live metrics line (pipeline latency, real bitrate
 * and render FPS) refreshed once per second from [StreamStatsStore].
 *
 * Besides the panel, this controller owns the **MOVER / ZOOM interaction mode**: a modal D-pad
 * mode that edits the image in real time while the panel stays hidden (so the user sees the
 * result), announced in the playback HUD through [onModeHint]:
 *
 *  - MOVE: LEFT/RIGHT move the image horizontally, UP/DOWN vertically (step
 *    `ImagePresets.MOVE_STEP`, accumulated on key repeat, clamped to -1..1). OK switches to ZOOM.
 *  - ZOOM: UP/DOWN change the zoom by `ImagePresets.ZOOM_STEP` (clamped to the supported range).
 *    OK returns to MOVE.
 *  - MENU and BACK leave the interaction mode. Pressing an arrow during playback with the panel
 *    closed enters MOVE and applies the first step at once, so the image reacts to the very first
 *    press.
 *
 * If the image is at zoom 100 % in the classic "Ajustar (Fit)" mode, entering MOVE switches the
 * scaling mode to PAN_SCAN: at zoom 1 both produce a pixel-identical framing (contract of
 * `ScaleMode.PAN_SCAN`), but PAN_SCAN is the mode that actually removes the bars when the user
 * zooms in from the MOVE/ZOOM workflow.
 */
class QuickSettingsController(
    private val activity: Activity,
    private val overlay: View,
    private val onApply: (ImageConfig) -> Unit,
    private val onClosed: () -> Unit,
    /** Receives the HUD hint while the interaction mode is active; `null` clears it. */
    private val onModeHint: (String?) -> Unit = {},
) {

    enum class InteractionMode { NONE, MOVE, ZOOM }

    private val summary: TextView = overlay.findViewById(R.id.quick_summary)
    private val metrics: TextView = overlay.findViewById(R.id.quick_metrics)
    private val modeButton: TextView = overlay.findViewById(R.id.quick_mode)
    private val zoomOutButton: TextView = overlay.findViewById(R.id.quick_zoom_out)
    private val zoomInButton: TextView = overlay.findViewById(R.id.quick_zoom_in)
    private val aspectButton: TextView = overlay.findViewById(R.id.quick_aspect)
    private val centerButton: TextView = overlay.findViewById(R.id.quick_center)
    private val moveButton: TextView = overlay.findViewById(R.id.quick_move)
    private val presetsButton: TextView = overlay.findViewById(R.id.quick_presets)
    private val settingsButton: TextView = overlay.findViewById(R.id.quick_open_settings)
    private val closeButton: TextView = overlay.findViewById(R.id.quick_close)

    private var visible = false

    /** Current real time interaction mode; only meaningful while the panel is hidden. */
    var interactionMode: InteractionMode = InteractionMode.NONE
        private set

    private val handler = Handler(Looper.getMainLooper())

    private val metricsTick = object : Runnable {
        override fun run() {
            refreshMetrics()
            if (visible) handler.postDelayed(this, METRICS_PERIOD_MS)
        }
    }

    /** Hides the panel after [AUTO_HIDE_MS] without any user interaction. */
    private val autoHideTick = Runnable { hide() }

    private val storeListener: (ImageConfig) -> Unit = { config ->
        applyToRenderer(config)
        activity.runOnUiThread {
            refreshLabels()
            if (interactionMode != InteractionMode.NONE) updateModeHint()
        }
    }

    init {
        refreshLabels()
        refreshMetrics()
        val buttons = listOf(
            modeButton,
            zoomOutButton,
            zoomInButton,
            aspectButton,
            centerButton,
            moveButton,
            presetsButton,
            settingsButton,
            closeButton,
        )
        buttons.forEach { button -> styleButton(button, primary = button === closeButton) }

        modeButton.setOnClickListener { cycleMode() }
        zoomOutButton.setOnClickListener { stepZoom(-1) }
        zoomInButton.setOnClickListener { stepZoom(1) }
        aspectButton.setOnClickListener { cycleAspect() }
        centerButton.setOnClickListener {
            ImageSettingsStore.update { it.copy(positionX = 0f, positionY = 0f) }
            showToast("Imagen centrada")
        }
        moveButton.setOnClickListener {
            hide(restoreFocus = true)
            enterInteractionMode(InteractionMode.MOVE, announce = true)
        }
        presetsButton.setOnClickListener { openPresetDialog() }
        settingsButton.setOnClickListener {
            hide(restoreFocus = false)
            SettingsActivity.start(activity, SettingsActivity.Section.IMAGE)
        }
        closeButton.setOnClickListener { hide() }
    }

    fun attach() {
        ImageSettingsStore.addListener(storeListener)
    }

    fun detach() {
        handler.removeCallbacks(metricsTick)
        handler.removeCallbacks(autoHideTick)
        ImageSettingsStore.removeListener(storeListener)
        exitInteractionMode(announce = false)
        hide(restoreFocus = false)
    }

    /**
     * Called by the playback activity on every key/touch interaction to postpone the auto-hide
     * timer (~5 s) while the user is operating the panel.
     */
    fun noteInteraction() {
        if (!visible) return
        handler.removeCallbacks(autoHideTick)
        handler.postDelayed(autoHideTick, AUTO_HIDE_MS)
    }

    fun isVisible(): Boolean = visible

    /** True while the D-pad is moving/zooming the image instead of navigating the UI. */
    fun isInteractionMode(): Boolean = interactionMode != InteractionMode.NONE

    /**
     * Key handling hook called from the playback activity before the regular dispatch.
     * @return true when the event was consumed by the overlay or by the interaction mode.
     */
    fun handleKey(keyCode: Int, event: KeyEvent, playbackActive: Boolean): Boolean {
        if (event.action != KeyEvent.ACTION_DOWN) return false
        // Very long key repeats are dropped: the position is clamped anyway and it avoids
        // flooding the renderer with dozens of no-op updates per second.
        if (event.repeatCount > MAX_KEY_REPEAT) return true

        if (visible) {
            return if (keyCode == KeyEvent.KEYCODE_MENU) {
                hide()
                true
            } else {
                false
            }
        }
        if (!playbackActive) {
            // The session ended while the mode was active: never leave the D-pad captured.
            if (isInteractionMode()) exitInteractionMode(announce = false)
            return false
        }
        if (isInteractionMode()) return handleInteractionKey(keyCode, event)

        return when (keyCode) {
            KeyEvent.KEYCODE_MENU,
            KeyEvent.KEYCODE_DPAD_CENTER,
            KeyEvent.KEYCODE_ENTER,
            KeyEvent.KEYCODE_NUMPAD_ENTER,
            -> {
                show()
                true
            }
            KeyEvent.KEYCODE_DPAD_LEFT,
            KeyEvent.KEYCODE_DPAD_RIGHT,
            KeyEvent.KEYCODE_DPAD_UP,
            KeyEvent.KEYCODE_DPAD_DOWN,
            -> {
                // An arrow during playback with no panel means "move the image now": enter MOVE
                // and apply the first step immediately so the picture reacts to the first press.
                enterInteractionMode(InteractionMode.MOVE, announce = true)
                moveByKey(keyCode)
                true
            }
            else -> false
        }
    }

    /** Called from the activity's onBackPressed; exits the interaction mode or hides the panel. */
    fun handleBack(): Boolean {
        if (isInteractionMode()) {
            exitInteractionMode()
            return true
        }
        if (!visible) return false
        hide()
        return true
    }

    fun show() {
        if (visible) return
        exitInteractionMode(announce = false)
        visible = true
        refreshLabels()
        refreshMetrics()
        overlay.visibility = View.VISIBLE
        overlay.bringToFront()
        handler.removeCallbacks(metricsTick)
        handler.postDelayed(metricsTick, METRICS_PERIOD_MS)
        handler.removeCallbacks(autoHideTick)
        handler.postDelayed(autoHideTick, AUTO_HIDE_MS)
        modeButton.post { modeButton.requestFocus() }
    }

    fun hide(restoreFocus: Boolean = true) {
        if (!visible) return
        visible = false
        handler.removeCallbacks(metricsTick)
        handler.removeCallbacks(autoHideTick)
        overlay.visibility = View.GONE
        if (restoreFocus) onClosed()
    }

    // ---------------------------------------------------------------- interaction mode

    /** Leaves MOVE/ZOOM and clears the HUD hint. Safe to call when no mode is active. */
    fun exitInteractionMode(announce: Boolean = true) {
        if (!isInteractionMode()) return
        val previous = interactionMode
        interactionMode = InteractionMode.NONE
        onModeHint(null)
        if (announce) {
            showToast(if (previous == InteractionMode.ZOOM) "Modo ZOOM desactivado" else "Modo MOVER desactivado")
        }
        val config = ImageSettingsStore.current
        Logs.i(
            TAG,
            "Interaction mode off ($previous): mode=${config.mode} zoom=${config.zoom} " +
                "pos=(${config.positionX}, ${config.positionY})",
        )
    }

    private fun enterInteractionMode(mode: InteractionMode, announce: Boolean) {
        // The panel and the interaction mode are mutually exclusive: the user must see the video.
        if (visible) hide(restoreFocus = true)
        val config = ImageSettingsStore.current
        var scaledUp = false
        if (mode == InteractionMode.MOVE && shouldSwitchToPanScan(config)) {
            // Pixel-identical framing at zoom 100 %, but pan/zoom from here removes the bars.
            ImageSettingsStore.update { it.copy(mode = ScaleMode.PAN_SCAN) }
            scaledUp = true
        }
        interactionMode = mode
        val live = ImageSettingsStore.current
        Logs.i(
            TAG,
            "Interaction mode on ($mode): mode=${live.mode} zoom=${live.zoom} " +
                "pos=(${live.positionX}, ${live.positionY}) panScanAuto=${scaledUp}",
        )
        if (announce) {
            showToast(
                when {
                    mode == InteractionMode.ZOOM -> "Modo ZOOM · arriba/abajo ajusta · OK vuelve a MOVER"
                    scaledUp -> "Modo MOVER · Zoom/Pan activado · flechas mueven · OK zoom"
                    else -> "Modo MOVER · flechas mueven · OK zoom · MENU salir"
                },
            )
        }
        updateModeHint()
    }

    private fun handleInteractionKey(keyCode: Int, event: KeyEvent): Boolean {
        val repeat = event.repeatCount > 0
        return when (interactionMode) {
            InteractionMode.MOVE -> when (keyCode) {
                KeyEvent.KEYCODE_DPAD_LEFT,
                KeyEvent.KEYCODE_DPAD_RIGHT,
                KeyEvent.KEYCODE_DPAD_UP,
                KeyEvent.KEYCODE_DPAD_DOWN,
                -> {
                    moveByKey(keyCode)
                    true
                }
                KeyEvent.KEYCODE_DPAD_CENTER,
                KeyEvent.KEYCODE_ENTER,
                KeyEvent.KEYCODE_NUMPAD_ENTER,
                -> {
                    if (!repeat) switchInteractionMode(InteractionMode.ZOOM)
                    true
                }
                KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_MENU -> {
                    exitInteractionMode()
                    true
                }
                else -> false
            }
            InteractionMode.ZOOM -> when (keyCode) {
                KeyEvent.KEYCODE_DPAD_UP -> {
                    adjustZoom(ImagePresets.ZOOM_STEP)
                    true
                }
                KeyEvent.KEYCODE_DPAD_DOWN -> {
                    adjustZoom(-ImagePresets.ZOOM_STEP)
                    true
                }
                // In ZOOM the vertical arrows adjust the zoom; horizontal ones are consumed so
                // the focus cannot leave the video surface by accident.
                KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> true
                KeyEvent.KEYCODE_DPAD_CENTER,
                KeyEvent.KEYCODE_ENTER,
                KeyEvent.KEYCODE_NUMPAD_ENTER,
                -> {
                    if (!repeat) switchInteractionMode(InteractionMode.MOVE)
                    true
                }
                KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_MENU -> {
                    exitInteractionMode()
                    true
                }
                else -> false
            }
            InteractionMode.NONE -> false
        }
    }

    private fun switchInteractionMode(mode: InteractionMode) {
        if (interactionMode == mode) return
        interactionMode = mode
        Logs.i(TAG, "Interaction mode toggled to $mode")
        showToast(
            if (mode == InteractionMode.ZOOM) {
                "Modo ZOOM · arriba/abajo ajusta · OK vuelve a MOVER"
            } else {
                "Modo MOVER · flechas mueven · OK zoom"
            },
        )
        updateModeHint()
    }

    private fun moveByKey(keyCode: Int) {
        when (keyCode) {
            // positionX > 0 moves the image right and positionY > 0 moves it down, so the
            // arrows are mapped to "move the picture towards the pressed arrow".
            KeyEvent.KEYCODE_DPAD_LEFT -> moveImage(-ImagePresets.MOVE_STEP, 0f)
            KeyEvent.KEYCODE_DPAD_RIGHT -> moveImage(ImagePresets.MOVE_STEP, 0f)
            KeyEvent.KEYCODE_DPAD_UP -> moveImage(0f, -ImagePresets.MOVE_STEP)
            KeyEvent.KEYCODE_DPAD_DOWN -> moveImage(0f, ImagePresets.MOVE_STEP)
        }
    }

    private fun moveImage(deltaX: Float, deltaY: Float) {
        val config = ImageSettingsStore.current
        val (canPanX, canPanY) = panAvailability(config)
        // Only accumulate the axis that has a visible pan range: at zoom 100 % (or at the exact
        // fill zoom where one axis is already clamped) an invisible offset would only make the
        // picture jump later, when the user zooms in.
        val stepX = if (canPanX) deltaX else 0f
        val stepY = if (canPanY) deltaY else 0f
        if (stepX == 0f && stepY == 0f) {
            updateModeHint()
            return
        }
        val targetX = (config.positionX + stepX).coerceIn(-1f, 1f)
        val targetY = (config.positionY + stepY).coerceIn(-1f, 1f)
        if (targetX == config.positionX && targetY == config.positionY) {
            updateModeHint()
            return
        }
        ImageSettingsStore.update {
            it.copy(positionX = targetX, positionY = targetY)
        }
        updateModeHint()
    }

    private fun adjustZoom(delta: Float) {
        val config = ImageSettingsStore.current
        // Snap to 1 % steps so repeated presses never accumulate float noise (e.g. 1.2500001).
        val stepped = ((config.zoom + delta) * 100f).roundToInt() / 100f
        val next = stepped.coerceIn(ImageConfig.MIN_ZOOM, ImageConfig.MAX_ZOOM)
        if (abs(next - config.zoom) < 0.0005f) {
            updateModeHint()
            return
        }
        ImageSettingsStore.update { it.copy(zoom = next) }
        updateModeHint()
    }

    private fun updateModeHint() {
        val config = ImageSettingsStore.current
        val hint = when (interactionMode) {
            InteractionMode.NONE -> null
            InteractionMode.MOVE -> buildString {
                append("MOVER · X ").append(SettingsLabels.signedPercent(config.positionX))
                append(" Y ").append(SettingsLabels.signedPercent(config.positionY))
                append(" · ")
                if (canMoveImage(config)) {
                    append("flechas mueven")
                } else {
                    append("zoom 100 %: OK para ampliar")
                }
                append(" · OK zoom · MENU salir")
            }
            InteractionMode.ZOOM -> buildString {
                append("ZOOM · ").append(SettingsLabels.zoomPercent(config.zoom))
                append(" · arriba/abajo ajusta · OK mover · MENU salir")
            }
        }
        onModeHint(hint)
    }

    /**
     * True when a pan change is visible at the current configuration.
     *
     * At zoom 100 % the image is exactly centred and there is nothing to move. In the classic
     * modes any zoom > 100 % shifts the sampled texture, but PAN_SCAN grows a viewport and each
     * axis only pans when the displayed image is actually larger than the screen on that axis
     * (e.g. at the exact fill zoom of a 19.5:9 source only the horizontal axis can pan yet), so
     * the real geometry is computed with [ImageTransform] to avoid invisible offsets.
     */
    private fun canMoveImage(config: ImageConfig): Boolean {
        val (canPanX, canPanY) = panAvailability(config)
        return canPanX || canPanY
    }

    /** Per-axis pan availability (see [canMoveImage]). */
    private fun panAvailability(config: ImageConfig): Pair<Boolean, Boolean> {
        if (config.zoom <= ImageConfig.MIN_ZOOM + 0.0005f) return false to false
        if (config.mode != ScaleMode.PAN_SCAN) return true to true
        val playback = PlaybackState.current
        val sourceWidth = playback.width
        val sourceHeight = playback.height
        if (sourceWidth <= 0 || sourceHeight <= 0) return true to true
        val metrics = activity.resources.displayMetrics
        val viewWidth = metrics.widthPixels.coerceAtLeast(1)
        val viewHeight = metrics.heightPixels.coerceAtLeast(1)
        return runCatching {
            val geometry = ImageTransform.compute(
                config = config.clamped(),
                sourceWidth = sourceWidth,
                sourceHeight = sourceHeight,
                viewWidth = viewWidth,
                viewHeight = viewHeight,
            )
            (geometry.viewportWidth - viewWidth > 1) to (geometry.viewportHeight - viewHeight > 1)
        }.getOrDefault(true to true)
    }

    /**
     * Switching from "Ajustar (Fit)" to PAN_SCAN when entering MOVE is safe and useful: at zoom
     * 100 % both modes frame the image identically (documented contract of PAN_SCAN), while
     * PAN_SCAN is the one that removes the black bars as soon as the user zooms in.
     */
    private fun shouldSwitchToPanScan(config: ImageConfig): Boolean =
        config.mode == ScaleMode.FIT && config.zoom <= ImageConfig.MIN_ZOOM + 0.0005f

    // ------------------------------------------------------------------------- actions

    private fun cycleMode() {
        val next = SettingsLabels.nextScaleMode(ImageSettingsStore.current.mode)
        updateConfig { it.copy(mode = next) }
        showToast("Modo: ${SettingsLabels.scaleMode(next)}")
    }

    private fun stepZoom(direction: Int) {
        val config = ImageSettingsStore.current
        val next = SettingsLabels.stepZoom(config.zoom, direction)
        updateConfig { it.copy(zoom = next) }
        showToast("Zoom: ${SettingsLabels.zoomPercent(next)}")
    }

    private fun cycleAspect() {
        val next = SettingsLabels.nextAspect(ImageSettingsStore.current.aspectPreset)
        updateConfig { it.copy(aspectPreset = next) }
        showToast("Aspecto: ${SettingsLabels.aspect(next)}")
    }

    /** Opens the preset picker without leaving the playback screen (applies in real time). */
    private fun openPresetDialog() {
        hide(restoreFocus = true)
        // The dialog itself toasts the result; applying a preset changes the live renderer
        // through ImageSettingsStore, no extra callback is needed here.
        PresetDialogs.showApplyPresetDialog(activity)
    }

    private fun updateConfig(transform: (ImageConfig) -> ImageConfig) {
        ImageSettingsStore.update(transform)
        refreshLabels()
    }

    private fun applyToRenderer(config: ImageConfig) {
        onApply(config)
    }

    private fun refreshLabels() {
        val config = ImageSettingsStore.current
        summary.text = buildString {
            append(SettingsLabels.scaleMode(config.mode))
            append(" · ")
            append(SettingsLabels.zoom(config))
            append(" · ")
            append(SettingsLabels.aspect(config))
            append(" · ")
            append(SettingsLabels.cardinalRotation(config.rotationDegrees))
            if (config.flipHorizontal || config.flipVertical) {
                append(" · ")
                append(SettingsLabels.mirror(config.flipHorizontal, config.flipVertical))
            }
        }
    }

    /** Live latency · bitrate · FPS line, refreshed ~1/s while the panel is visible. */
    private fun refreshMetrics() {
        StreamStatsStore.refresh()
        metrics.text = StreamStatsStore.current.metricsLabel()
    }

    private fun styleButton(button: TextView, primary: Boolean) {
        button.setOnFocusChangeListener { view, hasFocus ->
            view.animate().cancel()
            view.animate()
                .scaleX(if (hasFocus) 1.05f else 1f)
                .scaleY(if (hasFocus) 1.05f else 1f)
                .setDuration(110)
                .start()
            view.elevation = if (hasFocus) activity.resources.displayMetrics.density * 8f else 0f
            button.setTextColor(
                activity.getColor(
                    when {
                        primary && hasFocus -> R.color.settings_primary_button_text
                        primary -> R.color.text_primary
                        hasFocus -> R.color.accent
                        else -> R.color.text_primary
                    },
                ),
            )
        }
    }

    private fun showToast(message: String) {
        runCatching {
            android.widget.Toast.makeText(activity, message, android.widget.Toast.LENGTH_SHORT).show()
        }
    }

    private companion object {
        const val TAG = "UI"
        const val METRICS_PERIOD_MS = 1_000L
        const val AUTO_HIDE_MS = 5_000L
        const val MAX_KEY_REPEAT = 200
    }
}
