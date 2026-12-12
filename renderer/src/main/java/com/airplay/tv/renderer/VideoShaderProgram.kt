package com.airplay.tv.renderer

import android.opengl.GLES20

/**
 * Compiled GL programs for the video quad plus their cached uniform locations.
 *
 * Three variants are compiled once, so the per-frame path never contains a useless sampling
 * branch (dynamic branches around texture fetches are expensive on small tile based GPUs such as
 * the Mali-G31 used by the target device):
 *
 *  - [Kind.COPY]: plain external-texture copy. Used for the common case (no colour adjustments,
 *    no sharpening), so the fragment shader is a single texture fetch and the 1080p blit does the
 *    minimum possible work.
 *  - [Kind.COLOR]: brightness (additive), contrast (scale around 0.5) and saturation (luma mix).
 *    Used when any colour adjustment is enabled but sharpness is 0.
 *  - [Kind.SHARP]: [Kind.COLOR] plus an unsharp mask built from four neighbour samples (one source
 *    pixel apart, decoder crop/scale taken into account through the SurfaceTexture matrix).
 *
 * The shared vertex shader applies the quad→canonical-texture affine mapping computed on the CPU
 * by `ImageTransform` (rotation, mirroring, crop, zoom and pan are already baked into its six
 * coefficients) followed by the `SurfaceTexture` transform matrix. The fragment shaders only need
 * `highp` texture coordinates and `mediump` colour maths.
 *
 * The quad attribute is `(x, y)` position in clip space followed by `(u, v)` quad attribute; the
 * values are static for the whole thread lifetime and are uploaded to a VBO once.
 */
internal class VideoShaderProgram private constructor(
    val kind: Kind,
    val programId: Int,
    val uSTMatrix: Int,
    val uUvU: Int,
    val uUvV: Int,
    val uTexture: Int,
    val uBrightness: Int,
    val uContrast: Int,
    val uSaturation: Int,
    val uSharpness: Int,
    val uTexelStepU: Int,
    val uTexelStepV: Int,
) {

    enum class Kind {
        /** Single fetch, no colour maths: pixel exact passthrough (default settings). */
        COPY,

        /** Colour adjustments, no sharpening: three fetches saved versus the sharp program. */
        COLOR,

        /** Colour adjustments plus unsharp mask (only used when sharpness > 0). */
        SHARP,
    }

    /** Deletes the GL program. The EGL context must be current on the calling thread. */
    fun release() {
        if (programId != 0) {
            GLES20.glDeleteProgram(programId)
        }
    }

    companion object {

        fun create(kind: Kind): VideoShaderProgram {
            val fragmentSource = when (kind) {
                Kind.COPY -> COPY_FRAGMENT_SHADER
                Kind.COLOR -> COLOR_FRAGMENT_SHADER
                Kind.SHARP -> SHARP_FRAGMENT_SHADER
            }
            val programId = GlUtil.createProgram(VERTEX_SHADER, fragmentSource)
            return VideoShaderProgram(
                kind = kind,
                programId = programId,
                uSTMatrix = uniformLocation(programId, "uSTMatrix"),
                uUvU = uniformLocation(programId, "uUvU"),
                uUvV = uniformLocation(programId, "uUvV"),
                uTexture = uniformLocation(programId, "uTexture"),
                uBrightness = if (kind == Kind.COPY) NO_LOCATION else uniformLocation(programId, "uBrightness"),
                uContrast = if (kind == Kind.COPY) NO_LOCATION else uniformLocation(programId, "uContrast"),
                uSaturation = if (kind == Kind.COPY) NO_LOCATION else uniformLocation(programId, "uSaturation"),
                uSharpness = if (kind == Kind.SHARP) uniformLocation(programId, "uSharpness") else NO_LOCATION,
                uTexelStepU = if (kind == Kind.SHARP) uniformLocation(programId, "uTexelStepU") else NO_LOCATION,
                uTexelStepV = if (kind == Kind.SHARP) uniformLocation(programId, "uTexelStepV") else NO_LOCATION,
            )
        }

        private fun uniformLocation(programId: Int, name: String): Int {
            val location = GLES20.glGetUniformLocation(programId, name)
            if (location < 0) {
                throw IllegalStateException("GL program is missing uniform '$name'")
            }
            return location
        }

        private const val NO_LOCATION = -1

        /**
         * Shared vertex shader. `uUvU`/`uUvV` are the rows of the quad→canonical-texture affine
         * transform as `(offset, perX, perY)`; the transform matrix provided by the SurfaceTexture
         * then maps the canonical coordinates to the real sampling coordinates (decoder crop and
         * buffer orientation included).
         */
        private val VERTEX_SHADER = """
            uniform mat4 uSTMatrix;
            uniform vec3 uUvU;
            uniform vec3 uUvV;
            attribute vec4 aPosition;
            attribute vec2 aTexCoord;
            varying highp vec2 vTexCoord;
            void main() {
                highp vec2 base = vec2(
                    uUvU.x + aTexCoord.x * uUvU.y + aTexCoord.y * uUvU.z,
                    uUvV.x + aTexCoord.x * uUvV.y + aTexCoord.y * uUvV.z
                );
                vTexCoord = (uSTMatrix * vec4(base, 0.0, 1.0)).xy;
                gl_Position = aPosition;
            }
        """.trimIndent()

        /** Pixel exact passthrough: one fetch, no colour maths, no sharpening. */
        private val COPY_FRAGMENT_SHADER = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            uniform samplerExternalOES uTexture;
            varying highp vec2 vTexCoord;
            void main() {
                gl_FragColor = vec4(texture2D(uTexture, vTexCoord).rgb, 1.0);
            }
        """.trimIndent()

        /** Brightness, contrast and saturation only (no neighbour samples). */
        private val COLOR_FRAGMENT_SHADER = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            uniform samplerExternalOES uTexture;
            uniform float uBrightness;
            uniform float uContrast;
            uniform float uSaturation;
            varying highp vec2 vTexCoord;
            void main() {
                vec3 color = texture2D(uTexture, vTexCoord).rgb;
                color += uBrightness;
                color = (color - 0.5) * uContrast + 0.5;
                float luma = dot(color, vec3(0.2126, 0.7152, 0.0722));
                color = mix(vec3(luma), color, uSaturation);
                gl_FragColor = vec4(clamp(color, 0.0, 1.0), 1.0);
            }
        """.trimIndent()

        /**
         * Colour adjustments plus unsharp mask. The two neighbour deltas are one source pixel in
         * canonical texture coordinates, already transformed by the SurfaceTexture matrix on the
         * CPU (the texture transform is affine), so the fragment shader performs four cheap
         * additions plus four fetches instead of four mat4*vec4 multiplies (which is what made the
         * old single-program shader expensive on the Mali-G31).
         */
        private val SHARP_FRAGMENT_SHADER = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            uniform samplerExternalOES uTexture;
            uniform float uBrightness;
            uniform float uContrast;
            uniform float uSaturation;
            uniform float uSharpness;
            uniform highp vec2 uTexelStepU;
            uniform highp vec2 uTexelStepV;
            varying highp vec2 vTexCoord;

            void main() {
                vec3 color = texture2D(uTexture, vTexCoord).rgb;
                vec3 north = texture2D(uTexture, vTexCoord + uTexelStepV).rgb;
                vec3 south = texture2D(uTexture, vTexCoord - uTexelStepV).rgb;
                vec3 east = texture2D(uTexture, vTexCoord + uTexelStepU).rgb;
                vec3 west = texture2D(uTexture, vTexCoord - uTexelStepU).rgb;
                vec3 blurred = (north + south + east + west) * 0.25;
                color += (color - blurred) * uSharpness;

                color += uBrightness;
                color = (color - 0.5) * uContrast + 0.5;
                float luma = dot(color, vec3(0.2126, 0.7152, 0.0722));
                color = mix(vec3(luma), color, uSaturation);

                gl_FragColor = vec4(clamp(color, 0.0, 1.0), 1.0);
            }
        """.trimIndent()
    }
}
