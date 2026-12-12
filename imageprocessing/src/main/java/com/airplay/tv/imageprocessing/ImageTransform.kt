package com.airplay.tv.imageprocessing

import kotlin.math.roundToInt

/**
 * Affine mapping from the full-screen quad vertex attribute to canonical external-texture
 * coordinates, evaluated per vertex on the GPU as:
 *
 * ```
 * u = uOffset + attribute.x * uPerX + attribute.y * uPerY
 * v = vOffset + attribute.x * vPerX + attribute.y * vPerY
 * ```
 *
 * `attribute` is the quad texture coordinate: `(0,0)` at the bottom-left of the viewport, `(1,1)`
 * at the top-right, `y` growing upwards. The canonical coordinates are the ones the
 * SurfaceTexture transform matrix (`getTransformMatrix()`) expects, i.e. `(0,0)` bottom-left with
 * `v` growing upwards.
 *
 * The plain (non rotated) case is exactly the visible window mapping used by the original renderer:
 * `u = u0 + attribute.x * (u1 - u0)` and `v = (1 - v1) + attribute.y * (v1 - v0)`. Rotation,
 * mirroring, crop, zoom and pan are all baked into these six coefficients on the CPU, so the
 * per-frame shader only performs two dot products and has no branches.
 */
data class UvAffine(
    val uOffset: Float = 0f,
    val uPerX: Float = 1f,
    val uPerY: Float = 0f,
    val vOffset: Float = 0f,
    val vPerX: Float = 0f,
    val vPerY: Float = 1f,
) {
    fun u(x: Float, y: Float): Float = uOffset + x * uPerX + y * uPerY

    fun v(x: Float, y: Float): Float = vOffset + x * vPerX + y * vPerY

    /** True for the unit mapping (full texture, no rotation, no mirroring, no crop). */
    val isIdentity: Boolean
        get() = uOffset == 0f && uPerX == 1f && uPerY == 0f &&
            vOffset == 0f && vPerX == 0f && vPerY == 1f

    companion object {
        val IDENTITY = UvAffine()
    }
}

/**
 * Normalized source texture window (`u`/`v` in `[0,1]`, `v` down, before rotation/mirroring) plus
 * the viewport in view pixels and the quad→texture affine mapping that applies the selected
 * rotation/mirroring.
 *
 * The window fields are kept for diagnostics and for the unsharp mask texel maths; the renderer
 * consumes [uv], which already includes everything.
 */
data class RenderGeometry(
    val viewportX: Int,
    val viewportY: Int,
    val viewportWidth: Int,
    val viewportHeight: Int,
    val u0: Float,
    val v0: Float,
    val u1: Float,
    val v1: Float,
    /** Clockwise rotation applied to the displayed image: 0, 90, 180 or 270. */
    val rotationDegrees: Int = 0,
    val flipHorizontal: Boolean = false,
    val flipVertical: Boolean = false,
    /** Quad attribute → canonical bottom-up texture coordinates (window + rotation + mirror). */
    val uv: UvAffine = UvAffine.IDENTITY,
) {
    companion object {
        val IDENTITY = RenderGeometry(0, 0, 1, 1, 0f, 0f, 1f, 1f)
    }
}

/**
 * Pure geometry maths behind the image engine: converts the selected scale mode, aspect ratio,
 * zoom, pan, rotation and mirroring into a viewport plus the quad→texture affine transform.
 * Keeping this pure makes it unit-testable and independent from OpenGL / MediaCodec.
 *
 * All the aspect/scale/zoom/pan maths is done in the *oriented* frame (the source after applying
 * [ImageConfig.rotationDegrees]), so a 90/270 degree rotation keeps the aspect ratio of the rotated
 * image instead of squashing it; the final affine bakes in the inverse rotation and the mirroring,
 * which is why the renderer needs no per-frame matrix work and no extra branches.
 *
 * Every mode keeps the texture window as the zoom/pan vehicle except [ScaleMode.PAN_SCAN], which
 * is the photo-viewer mode: the window stays at the (aspect-cropped) full frame and `zoom` grows
 * the viewport around the view centre, with `positionX`/`positionY` translating it, so the
 * letterbox/pillarbox bands vanish as the image grows past the screen edges.
 */
object ImageTransform {

    private const val SMART_FIT_MAX_BARS = 0.12f

    fun compute(
        config: ImageConfig,
        sourceWidth: Int,
        sourceHeight: Int,
        viewWidth: Int,
        viewHeight: Int,
    ): RenderGeometry {
        if (sourceWidth <= 0 || sourceHeight <= 0 || viewWidth <= 0 || viewHeight <= 0) {
            return RenderGeometry(
                0, 0, viewWidth.coerceAtLeast(1), viewHeight.coerceAtLeast(1),
                0f, 0f, 1f, 1f,
            )
        }
        val cfg = config.clamped()
        val rotation = cfg.rotationDegrees

        // Source size as displayed: a quarter turn swaps width and height.
        val quarterTurn = rotation == 90 || rotation == 270
        val orientedWidth = if (quarterTurn) sourceHeight else sourceWidth
        val orientedHeight = if (quarterTurn) sourceWidth else sourceHeight
        val sourceAspect = orientedWidth.toFloat() / orientedHeight.toFloat()
        val viewAspect = viewWidth.toFloat() / viewHeight.toFloat()
        val requestedAspect = cfg.aspectRatio()

        var viewport = Rect(0, 0, viewWidth, viewHeight)
        // True when zoom/position already changed the viewport (photo-viewer behaviour); the
        // texture-window zoom/pan below must then be skipped. FIT uses this as soon as the user
        // zooms or pans, so the black bands actually disappear instead of the image being cropped
        // inside a fixed letterbox rectangle (reported in the field).
        var dynamicViewport = false
        // Visible window in the oriented (post rotation) image, top-down normalized coordinates.
        var u0 = 0f
        var v0 = 0f
        var u1 = 1f
        var v1 = 1f

        when (cfg.mode) {
            ScaleMode.STRETCH -> {
                viewport = Rect(0, 0, viewWidth, viewHeight)
            }
            ScaleMode.ORIGINAL -> {
                if (orientedWidth <= viewWidth && orientedHeight <= viewHeight && requestedAspect == null) {
                    viewport = centeredRect(orientedWidth, orientedHeight, viewWidth, viewHeight)
                } else {
                    viewport = fitRect(sourceAspect, viewWidth, viewHeight)
                }
            }
            ScaleMode.FIT -> {
                // Photo-viewer behaviour for the default mode: at zoom 1 the framing is exactly
                // the classic letterbox fit (contract kept), but any extra zoom grows the
                // viewport around the view centre (and position pans it) instead of narrowing the
                // texture window inside the fixed letterbox rectangle. This is what makes the
                // top/bottom (or side) bands disappear when zooming a wide iPhone frame.
                val aspect = requestedAspect ?: sourceAspect
                val content = requestedAspect
                    ?.let { centerCropWindow(sourceAspect, it) }
                    ?: Window(0f, 0f, 1f, 1f)
                u0 = content.u0; v0 = content.v0; u1 = content.u1; v1 = content.v1
                if (cfg.zoom <= 1.0f && cfg.positionX == 0f && cfg.positionY == 0f) {
                    viewport = fitRect(aspect, viewWidth, viewHeight)
                } else {
                    viewport = panScanViewport(
                        contentWidth = content.u1 - content.u0,
                        contentHeight = content.v1 - content.v0,
                        orientedWidth = orientedWidth,
                        orientedHeight = orientedHeight,
                        viewWidth = viewWidth,
                        viewHeight = viewHeight,
                        zoom = cfg.zoom,
                        positionX = cfg.positionX,
                        positionY = cfg.positionY,
                    )
                    dynamicViewport = true
                }
            }
            ScaleMode.FILL, ScaleMode.CENTER_CROP, ScaleMode.CROP -> {
                viewport = Rect(0, 0, viewWidth, viewHeight)
                val crop = centerCropWindow(sourceAspect, requestedAspect ?: viewAspect)
                u0 = crop.u0; v0 = crop.v0; u1 = crop.u1; v1 = crop.v1
            }
            ScaleMode.SMART_FIT -> {
                val fitted = fitRect(requestedAspect ?: sourceAspect, viewWidth, viewHeight)
                val horizontalBars = (viewWidth - fitted.width).toFloat() / viewWidth.toFloat()
                val verticalBars = (viewHeight - fitted.height).toFloat() / viewHeight.toFloat()
                if (horizontalBars > SMART_FIT_MAX_BARS || verticalBars > SMART_FIT_MAX_BARS) {
                    viewport = Rect(0, 0, viewWidth, viewHeight)
                    val crop = centerCropWindow(sourceAspect, viewAspect)
                    u0 = crop.u0; v0 = crop.v0; u1 = crop.u1; v1 = crop.v1
                } else {
                    viewport = fitted
                }
            }
            ScaleMode.CUSTOM -> {
                val aspect = requestedAspect ?: sourceAspect
                viewport = fitRect(aspect, viewWidth, viewHeight)
                val crop = centerCropWindow(sourceAspect, aspect)
                u0 = crop.u0; v0 = crop.v0; u1 = crop.u1; v1 = crop.v1
            }
            ScaleMode.PAN_SCAN -> {
                // Photo-viewer behaviour: the sampled window always stays the content window
                // (requested-aspect centre crop, or the whole frame), and zoom grows the viewport
                // instead of narrowing the window, so the black bars disappear instead of the
                // image being cropped inside the letterboxed rectangle.
                val content = requestedAspect
                    ?.let { centerCropWindow(sourceAspect, it) }
                    ?: Window(0f, 0f, 1f, 1f)
                u0 = content.u0; v0 = content.v0; u1 = content.u1; v1 = content.v1
                viewport = if (cfg.zoom <= 1.0f) {
                    // Contract: zoom 1 is exactly the classic fit of the content window (same
                    // viewport as FIT/CUSTOM, full window sampled), so enabling this mode never
                    // changes the default framing.
                    fitRect(requestedAspect ?: sourceAspect, viewWidth, viewHeight)
                } else {
                    panScanViewport(
                        contentWidth = u1 - u0,
                        contentHeight = v1 - v0,
                        orientedWidth = orientedWidth,
                        orientedHeight = orientedHeight,
                        viewWidth = viewWidth,
                        viewHeight = viewHeight,
                        zoom = cfg.zoom,
                        positionX = cfg.positionX,
                        positionY = cfg.positionY,
                    )
                }
                dynamicViewport = true
            }
        }

        // Zoom shrinks the texture window around its centre; pan moves it within the source.
        // PAN_SCAN (and FIT once zoomed/panned) already consumed zoom/position above: they scale
        // and translate the viewport instead, so the window maths is skipped for them.
        val zoom = cfg.zoom
        if (!dynamicViewport) {
            if (zoom > 1.0f) {
                val cx = (u0 + u1) * 0.5f
                val cy = (v0 + v1) * 0.5f
                val halfU = (u1 - u0) * 0.5f / zoom
                val halfV = (v1 - v0) * 0.5f / zoom
                u0 = cx - halfU; u1 = cx + halfU
                v0 = cy - halfV; v1 = cy + halfV
            }
            if (cfg.positionX != 0f || cfg.positionY != 0f) {
                val width = u1 - u0
                val height = v1 - v0
                val maxShiftU = (width - width / zoom) * 0.5f
                val maxShiftV = (height - height / zoom) * 0.5f
                val shiftU = cfg.positionX * maxShiftU
                val shiftV = cfg.positionY * maxShiftV
                u0 += shiftU; u1 += shiftU
                v0 += shiftV; v1 += shiftV
            }
        }

        // Keep sampling inside the (oriented) source image.
        if (u0 < 0f) { u1 -= u0; u0 = 0f }
        if (v0 < 0f) { v1 -= v0; v0 = 0f }
        if (u1 > 1f) { u0 -= (u1 - 1f); u1 = 1f }
        if (v1 > 1f) { v0 -= (v1 - 1f); v1 = 1f }
        u0 = u0.coerceIn(0f, 1f)
        v0 = v0.coerceIn(0f, 1f)
        u1 = u1.coerceIn(0f, 1f)
        v1 = v1.coerceIn(0f, 1f)
        if (u1 <= u0) { u0 = 0f; u1 = 1f }
        if (v1 <= v0) { v0 = 0f; v1 = 1f }

        val uv = buildUvAffine(
            u0 = u0, v0 = v0, u1 = u1, v1 = v1,
            rotationDegrees = rotation,
            flipHorizontal = cfg.flipHorizontal,
            flipVertical = cfg.flipVertical,
        )
        val sourceWindow = windowFromAffine(uv)

        return RenderGeometry(
            viewportX = viewport.x,
            viewportY = viewport.y,
            viewportWidth = viewport.width.coerceAtLeast(1),
            viewportHeight = viewport.height.coerceAtLeast(1),
            u0 = sourceWindow.u0,
            v0 = sourceWindow.v0,
            u1 = sourceWindow.u1,
            v1 = sourceWindow.v1,
            rotationDegrees = rotation,
            flipHorizontal = cfg.flipHorizontal,
            flipVertical = cfg.flipVertical,
            uv = uv,
        )
    }

    private data class Rect(val x: Int, val y: Int, val width: Int, val height: Int)

    private data class Window(val u0: Float, val v0: Float, val u1: Float, val v1: Float)

    /**
     * Bakes the oriented window, the rotation and the mirror flags into the quad→texture affine.
     * The mapping is evaluated at three quad corners and reduced to an affine matrix (it is affine
     * because the whole chain – window mapping, mirror, quarter turn – is linear/axis aligned).
     */
    private fun buildUvAffine(
        u0: Float, v0: Float, u1: Float, v1: Float,
        rotationDegrees: Int,
        flipHorizontal: Boolean,
        flipVertical: Boolean,
    ): UvAffine {
        val windowWidth = u1 - u0
        val windowHeight = v1 - v0
        val origin = mapQuadToTexture(
            0f, 0f, u0, v0, windowWidth, windowHeight,
            rotationDegrees, flipHorizontal, flipVertical,
        )
        val xAxis = mapQuadToTexture(
            1f, 0f, u0, v0, windowWidth, windowHeight,
            rotationDegrees, flipHorizontal, flipVertical,
        )
        val yAxis = mapQuadToTexture(
            0f, 1f, u0, v0, windowWidth, windowHeight,
            rotationDegrees, flipHorizontal, flipVertical,
        )
        return UvAffine(
            uOffset = origin[0],
            uPerX = xAxis[0] - origin[0],
            uPerY = yAxis[0] - origin[0],
            vOffset = origin[1],
            vPerX = xAxis[1] - origin[1],
            vPerY = yAxis[1] - origin[1],
        )
    }

    /**
     * Maps one quad corner (`qx` right, `qy` up, both in `[0,1]`) to canonical bottom-up texture
     * coordinates.
     *
     * 1. quad → display-local top-down coordinates inside the visible window;
     * 2. mirror inside the window (horizontal and/or vertical);
     * 3. inverse rotation of the oriented frame back to source top-down coordinates;
     * 4. source top-down → canonical bottom-up (`v = 1 - y`) as expected by SurfaceTexture.
     */
    private fun mapQuadToTexture(
        qx: Float, qy: Float,
        u0: Float, v0: Float, windowWidth: Float, windowHeight: Float,
        rotationDegrees: Int,
        flipHorizontal: Boolean,
        flipVertical: Boolean,
    ): FloatArray {
        val localX = if (flipHorizontal) 1f - qx else qx
        // Top-down local coordinate: y grows downwards in the image, upwards in the quad.
        val localY = if (flipVertical) qy else 1f - qy
        val p = u0 + localX * windowWidth
        val q = v0 + localY * windowHeight
        val sourceX: Float
        val sourceY: Float
        when (rotationDegrees) {
            90 -> { sourceX = q; sourceY = 1f - p }
            180 -> { sourceX = 1f - p; sourceY = 1f - q }
            270 -> { sourceX = 1f - q; sourceY = p }
            else -> { sourceX = p; sourceY = q }
        }
        return floatArrayOf(sourceX, 1f - sourceY)
    }

    /** Axis-aligned top-down source window covered by the affine-mapped quad. */
    private fun windowFromAffine(uv: UvAffine): Window {
        var uMin = Float.MAX_VALUE
        var uMax = -Float.MAX_VALUE
        var vMin = Float.MAX_VALUE
        var vMax = -Float.MAX_VALUE
        for (qx in CORNERS) {
            for (qy in CORNERS) {
                val u = uv.u(qx, qy)
                val v = uv.v(qx, qy)
                if (u < uMin) uMin = u
                if (u > uMax) uMax = u
                // Window fields are top-down; the affine output is canonical bottom-up.
                val topDownV = 1f - v
                if (topDownV < vMin) vMin = topDownV
                if (topDownV > vMax) vMax = topDownV
            }
        }
        return Window(uMin, vMin, uMax, vMax)
    }

    private val CORNERS = floatArrayOf(0f, 1f)

    private fun fitRect(aspect: Float, viewWidth: Int, viewHeight: Int): Rect {
        val viewAspect = viewWidth.toFloat() / viewHeight.toFloat()
        return if (aspect >= viewAspect) {
            val height = (viewWidth / aspect).toInt().coerceAtLeast(1)
            Rect(0, (viewHeight - height) / 2, viewWidth, height)
        } else {
            val width = (viewHeight * aspect).toInt().coerceAtLeast(1)
            Rect((viewWidth - width) / 2, 0, width, viewHeight)
        }
    }

    private fun centeredRect(width: Int, height: Int, viewWidth: Int, viewHeight: Int): Rect =
        Rect((viewWidth - width) / 2, (viewHeight - height) / 2, width, height)

    /**
     * Viewport for [ScaleMode.PAN_SCAN]: the content window is fitted into the view at zoom 1 and
     * every extra zoom step grows the displayed rectangle around its centre (instead of sampling a
     * narrower texture window). [positionX]/[positionY] translate that rectangle by up to half of
     * the excess size, so the image can be panned until its edge reaches the view edge and no
     * black band is ever shown while it covers the view.
     *
     * The rectangle may be bigger than the view and start before its origin (negative `x`/`y`);
     * `glViewport` accepts that and OpenGL clips the fragments outside the surface, so the
     * renderer needs no change for this mode.
     */
    private fun panScanViewport(
        contentWidth: Float,
        contentHeight: Float,
        orientedWidth: Int,
        orientedHeight: Int,
        viewWidth: Int,
        viewHeight: Int,
        zoom: Float,
        positionX: Float,
        positionY: Float,
    ): Rect {
        // Content window size in oriented source pixels; the guards keep degenerate aspect
        // requests (extremely thin windows) from producing a zero scale.
        val contentPixelWidth = (contentWidth * orientedWidth).coerceAtLeast(1e-3f)
        val contentPixelHeight = (contentHeight * orientedHeight).coerceAtLeast(1e-3f)
        // Base "fit" scale of the content window: the whole window is visible at zoom 1.
        val fitScale = minOf(
            viewWidth.toFloat() / contentPixelWidth,
            viewHeight.toFloat() / contentPixelHeight,
        )
        val scale = fitScale * zoom
        val shownWidth = (contentPixelWidth * scale).roundToInt().coerceAtLeast(1)
        val shownHeight = (contentPixelHeight * scale).roundToInt().coerceAtLeast(1)
        // Maximum translation from the centred position (0 when the image is not larger than the
        // view on that axis, so a fitting image is always centred).
        val maxPanX = ((shownWidth - viewWidth) * 0.5f).coerceAtLeast(0f)
        val maxPanY = ((shownHeight - viewHeight) * 0.5f).coerceAtLeast(0f)
        val panX = positionX.coerceIn(-1f, 1f) * maxPanX
        val panY = positionY.coerceIn(-1f, 1f) * maxPanY
        return Rect(
            x = ((viewWidth - shownWidth) * 0.5f + panX).roundToInt(),
            y = ((viewHeight - shownHeight) * 0.5f + panY).roundToInt(),
            width = shownWidth,
            height = shownHeight,
        )
    }

    /** Texture window that center-crops a source with [sourceAspect] to [targetAspect]. */
    private fun centerCropWindow(sourceAspect: Float, targetAspect: Float): Window {
        if (targetAspect <= 0f || sourceAspect <= 0f) return Window(0f, 0f, 1f, 1f)
        return if (sourceAspect > targetAspect) {
            // source is wider than target: crop left/right
            val visible = targetAspect / sourceAspect
            val u0 = (1f - visible) * 0.5f
            Window(u0, 0f, u0 + visible, 1f)
        } else {
            val visible = sourceAspect / targetAspect
            val v0 = (1f - visible) * 0.5f
            Window(0f, v0, 1f, v0 + visible)
        }
    }
}
