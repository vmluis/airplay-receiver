package com.airplay.tv.renderer

import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.EGLExt
import android.view.Surface
import com.airplay.tv.core.Logs

/**
 * Minimal EGL14 wrapper used by [GlRenderThread]: one RGBA8888 OpenGL ES 2.0 context and one
 * window surface, created, used and destroyed on the same (render) thread.
 *
 * The preferred configuration is RGBA8888 + EGL_OPENGL_ES2_BIT + window surface; a relaxed
 * configuration and an ES3 context are tried as fallbacks so a device with an unusual EGL
 * implementation can still play video instead of showing a black screen.
 *
 * [release] destroys surface, context and the display reference (Android EGL displays are
 * reference counted, so eglTerminate only drops our reference) and is idempotent.
 */
internal class EglCore {

    private var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var config: EGLConfig? = null
    private var context: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private val queryValue = IntArray(1)
    private var clientVersion = 2
    private var swapInterval = -1

    /** Human readable description of the chosen EGLConfig (for diagnostics/logs). */
    var configDescription: String = "EGLConfig unknown"
        private set

    var surfaceWidth: Int = 0
        private set
    var surfaceHeight: Int = 0
        private set

    val glVersion: Int get() = clientVersion

    val isReady: Boolean
        get() = display != EGL14.EGL_NO_DISPLAY &&
            context != EGL14.EGL_NO_CONTEXT &&
            eglSurface != EGL14.EGL_NO_SURFACE

    val isCurrent: Boolean
        get() = display != EGL14.EGL_NO_DISPLAY && context != EGL14.EGL_NO_CONTEXT &&
            context == EGL14.eglGetCurrentContext()

    /**
     * Creates the EGL display/context/window surface pair. Returns false (after logging the EGL
     * error) when the device cannot provide a usable configuration.
     */
    fun create(windowSurface: Surface): Boolean {
        if (display != EGL14.EGL_NO_DISPLAY) {
            Logs.w(TAG, "EGL already initialised")
            return isReady
        }
        val eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        if (eglDisplay == EGL14.EGL_NO_DISPLAY) {
            Logs.e(TAG, "eglGetDisplay failed")
            return false
        }
        val version = IntArray(2)
        if (!EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) {
            Logs.e(TAG, "eglInitialize failed (${errorString()})")
            return false
        }
        display = eglDisplay

        // Preferred: RGBA8888 (as required). Fallbacks: RGB888 then whatever ES2 window
        // config the driver offers, so unusual TV EGL implementations still get a surface.
        var chosen = chooseConfig(EGL14.EGL_OPENGL_ES2_BIT, alphaSize = 8)
        if (chosen == null) {
            Logs.w(TAG, "no RGBA8888 ES2 EGLConfig, retrying with RGB888")
            chosen = chooseConfig(EGL14.EGL_OPENGL_ES2_BIT, alphaSize = 0)
        }
        if (chosen == null) {
            Logs.w(TAG, "no RGB888 ES2 EGLConfig, retrying relaxed attributes")
            chosen = chooseConfig(EGL14.EGL_OPENGL_ES2_BIT, alphaSize = -1)
        }
        if (chosen == null) {
            Logs.e(TAG, "no suitable EGLConfig found")
            release()
            return false
        }

        var eglContext = createContext(chosen, 2)
        if (eglContext == EGL14.EGL_NO_CONTEXT) {
            val es3Config = chooseConfig(EGLExt.EGL_OPENGL_ES3_BIT_KHR, alphaSize = 8) ?: chosen
            val es3Context = createContext(es3Config, 3)
            if (es3Context != EGL14.EGL_NO_CONTEXT) {
                Logs.w(TAG, "ES2 context unavailable (${errorString()}), using ES3 context")
                chosen = es3Config
                eglContext = es3Context
                clientVersion = 3
            }
        }
        if (eglContext == EGL14.EGL_NO_CONTEXT) {
            Logs.e(TAG, "eglCreateContext failed (${errorString()})")
            release()
            return false
        }
        config = chosen
        context = eglContext

        val surfaceAttribs = intArrayOf(EGL14.EGL_NONE)
        eglSurface = try {
            EGL14.eglCreateWindowSurface(display, chosen, windowSurface, surfaceAttribs, 0)
        } catch (t: Throwable) {
            Logs.e(TAG, "eglCreateWindowSurface threw ${t.javaClass.simpleName}: ${t.message}")
            EGL14.EGL_NO_SURFACE
        }
        if (eglSurface == EGL14.EGL_NO_SURFACE) {
            Logs.e(TAG, "eglCreateWindowSurface failed (${errorString()})")
            release()
            return false
        }

        configDescription = describeConfig(chosen)
        refreshSize()
        Logs.i(TAG, "EGL ready: ES$clientVersion, ${surfaceWidth}x$surfaceHeight, $configDescription")
        return true
    }

    /**
     * @param alphaSize requested alpha bits (8 for RGBA8888, 0 for RGB888) or -1 to ask only
     *   for an ES2/ES3 window config.
     */
    private fun chooseConfig(renderableType: Int, alphaSize: Int): EGLConfig? {
        val attribs = if (alphaSize < 0) {
            intArrayOf(
                EGL14.EGL_RENDERABLE_TYPE, renderableType,
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT,
                EGL14.EGL_NONE,
            )
        } else {
            intArrayOf(
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_ALPHA_SIZE, alphaSize,
                EGL14.EGL_RENDERABLE_TYPE, renderableType,
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT,
                EGL14.EGL_NONE,
            )
        }
        val configs = arrayOfNulls<EGLConfig>(MAX_CONFIGS)
        val configCount = IntArray(1)
        if (!EGL14.eglChooseConfig(display, attribs, 0, configs, 0, configs.size, configCount, 0) ||
            configCount[0] <= 0
        ) {
            return null
        }
        return configs[0]
    }

    private fun createContext(eglConfig: EGLConfig, version: Int): EGLContext {
        val attribs = intArrayOf(
            EGL14.EGL_CONTEXT_CLIENT_VERSION, version,
            EGL14.EGL_NONE,
        )
        return try {
            EGL14.eglCreateContext(display, eglConfig, EGL14.EGL_NO_CONTEXT, attribs, 0)
        } catch (t: Throwable) {
            Logs.e(TAG, "eglCreateContext threw ${t.javaClass.simpleName}: ${t.message}")
            EGL14.EGL_NO_CONTEXT
        }
    }

    /** Makes the EGL context current on the calling thread. */
    fun makeCurrent(): Boolean {
        if (display == EGL14.EGL_NO_DISPLAY || eglSurface == EGL14.EGL_NO_SURFACE) return false
        if (!EGL14.eglMakeCurrent(display, eglSurface, eglSurface, context)) {
            Logs.e(TAG, "eglMakeCurrent failed (${errorString()})")
            return false
        }
        // The swap interval is chosen by the render thread with [setSwapInterval]: 0 when frame
        // pacing is driven by Choreographer (swap must not block on vsync), 1 for the legacy
        // blocking-swap fallback.
        swapInterval = -1
        return true
    }

    /**
     * Sets the EGL swap interval. Requires the EGL context to be current on the calling thread
     * (i.e. call it from the render thread after [makeCurrent]).
     *
     * `0` makes `eglSwapBuffers` queue the frame without waiting for vsync (the render loop is
     * paced by [android.view.Choreographer]); `1` restores the legacy blocking-swap pacing.
     */
    fun setSwapInterval(interval: Int): Boolean {
        if (display == EGL14.EGL_NO_DISPLAY || eglSurface == EGL14.EGL_NO_SURFACE) return false
        if (interval == swapInterval) return true
        val applied = try {
            EGL14.eglSwapInterval(display, interval)
        } catch (t: Throwable) {
            Logs.w(TAG, "eglSwapInterval($interval) threw ${t.javaClass.simpleName}: ${t.message}")
            false
        }
        if (applied) {
            swapInterval = interval
            Logs.i(TAG, "swap interval set to ${interval} (Choreographer pacing=${interval == 0})")
        } else {
            Logs.w(TAG, "eglSwapInterval($interval) failed (${errorString()})")
        }
        return applied
    }

    /** Currently applied swap interval (`-1` before the first [setSwapInterval] call). */
    val currentSwapInterval: Int get() = swapInterval

    /** Publishes the rendered frame. Returns false on EGL failure (surface lost...). */
    fun swapBuffers(): Boolean =
        display != EGL14.EGL_NO_DISPLAY &&
            eglSurface != EGL14.EGL_NO_SURFACE &&
            EGL14.eglSwapBuffers(display, eglSurface)

    /** Re-queries the EGL surface size; useful after the window has been resized. */
    fun refreshSize() {
        if (display == EGL14.EGL_NO_DISPLAY || eglSurface == EGL14.EGL_NO_SURFACE) return
        if (EGL14.eglQuerySurface(display, eglSurface, EGL14.EGL_WIDTH, queryValue, 0)) {
            surfaceWidth = queryValue[0]
        }
        if (EGL14.eglQuerySurface(display, eglSurface, EGL14.EGL_HEIGHT, queryValue, 0)) {
            surfaceHeight = queryValue[0]
        }
    }

    /** Human readable form of the last EGL error (for logs only). */
    fun lastError(): String = errorString()

    /** Destroys the EGL surface, context and display reference. Safe to call more than once. */
    fun release() {
        val eglDisplay = display
        if (eglDisplay == EGL14.EGL_NO_DISPLAY) return
        EGL14.eglMakeCurrent(
            eglDisplay,
            EGL14.EGL_NO_SURFACE,
            EGL14.EGL_NO_SURFACE,
            EGL14.EGL_NO_CONTEXT,
        )
        if (eglSurface != EGL14.EGL_NO_SURFACE) {
            EGL14.eglDestroySurface(eglDisplay, eglSurface)
            eglSurface = EGL14.EGL_NO_SURFACE
        }
        if (context != EGL14.EGL_NO_CONTEXT) {
            EGL14.eglDestroyContext(eglDisplay, context)
            context = EGL14.EGL_NO_CONTEXT
        }
        EGL14.eglReleaseThread()
        EGL14.eglTerminate(eglDisplay)
        display = EGL14.EGL_NO_DISPLAY
        config = null
        swapInterval = -1
        configDescription = "EGLConfig unknown"
        surfaceWidth = 0
        surfaceHeight = 0
        Logs.d(TAG, "EGL released")
    }

    private fun describeConfig(eglConfig: EGLConfig): String {
        val value = IntArray(1)
        fun attr(attribute: Int): Int =
            if (EGL14.eglGetConfigAttrib(display, eglConfig, attribute, value, 0)) value[0] else -1

        return "RGBA=${attr(EGL14.EGL_RED_SIZE)}/${attr(EGL14.EGL_GREEN_SIZE)}/" +
            "${attr(EGL14.EGL_BLUE_SIZE)}/${attr(EGL14.EGL_ALPHA_SIZE)} " +
            "depth=${attr(EGL14.EGL_DEPTH_SIZE)} samples=${attr(EGL14.EGL_SAMPLES)} " +
            "configId=${attr(EGL14.EGL_CONFIG_ID)} " +
            "nativeVisual=0x${Integer.toHexString(attr(EGL14.EGL_NATIVE_VISUAL_ID))}"
    }

    private fun errorString(): String = "EGL error 0x" + Integer.toHexString(EGL14.eglGetError())

    private companion object {
        const val TAG = "EglCore"
        const val MAX_CONFIGS = 4
    }
}
