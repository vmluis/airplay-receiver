package com.airplay.tv.imageprocessing

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/**
 * JVM unit tests for the pure geometry engine: rotation and mirroring must swap/reorient the
 * sampling window without breaking the aspect ratio, and the default configuration must keep the
 * exact legacy mapping (pixel exact 1:1 path) used by the renderer.
 *
 * The PAN_SCAN tests pin the photo-viewer mode contract: zoom 1 is exactly FIT, `zoom` grows the
 * viewport until the letterbox/pillarbox bands disappear, and `positionX`/`positionY` can pan the
 * enlarged image up to the view edges without ever exposing a gap.
 */
class ImageTransformTest {

    private val eps = 1e-4f

    private fun transform(
        config: ImageConfig,
        sourceWidth: Int = 1920,
        sourceHeight: Int = 1080,
        viewWidth: Int = 1920,
        viewHeight: Int = 1080,
    ): RenderGeometry = ImageTransform.compute(config, sourceWidth, sourceHeight, viewWidth, viewHeight)

    private fun assertUv(
        geometry: RenderGeometry,
        qx: Float,
        qy: Float,
        expectedU: Float,
        expectedV: Float,
        message: String = "",
    ) {
        assertEquals("$message u($qx,$qy)", expectedU, geometry.uv.u(qx, qy), eps)
        assertEquals("$message v($qx,$qy)", expectedV, geometry.uv.v(qx, qy), eps)
    }

    /** Every geometry field (viewport, window, orientation and affine) must match exactly. */
    private fun assertSameGeometry(
        expected: RenderGeometry,
        actual: RenderGeometry,
        message: String,
    ) {
        assertEquals("$message viewportX", expected.viewportX, actual.viewportX)
        assertEquals("$message viewportY", expected.viewportY, actual.viewportY)
        assertEquals("$message viewportWidth", expected.viewportWidth, actual.viewportWidth)
        assertEquals("$message viewportHeight", expected.viewportHeight, actual.viewportHeight)
        assertEquals("$message u0", expected.u0, actual.u0, eps)
        assertEquals("$message v0", expected.v0, actual.v0, eps)
        assertEquals("$message u1", expected.u1, actual.u1, eps)
        assertEquals("$message v1", expected.v1, actual.v1, eps)
        assertEquals("$message rotation", expected.rotationDegrees, actual.rotationDegrees)
        assertEquals("$message flipH", expected.flipHorizontal, actual.flipHorizontal)
        assertEquals("$message flipV", expected.flipVertical, actual.flipVertical)
        assertSameUv(expected.uv, actual.uv, message)
    }

    private fun assertSameUv(expected: UvAffine, actual: UvAffine, message: String) {
        assertEquals("$message uv.uOffset", expected.uOffset, actual.uOffset, eps)
        assertEquals("$message uv.uPerX", expected.uPerX, actual.uPerX, eps)
        assertEquals("$message uv.uPerY", expected.uPerY, actual.uPerY, eps)
        assertEquals("$message uv.vOffset", expected.vOffset, actual.vOffset, eps)
        assertEquals("$message uv.vPerX", expected.vPerX, actual.vPerX, eps)
        assertEquals("$message uv.vPerY", expected.vPerY, actual.vPerY, eps)
    }

    /**
     * Mirror of the renderer's `geometryIsPixelExact` diagnostics flag: the whole oriented source
     * maps 1:1 onto a full-surface viewport with the full texture window.
     */
    private fun isPixelExactGeometry(
        geometry: RenderGeometry,
        sourceWidth: Int,
        sourceHeight: Int,
        viewWidth: Int,
        viewHeight: Int,
    ): Boolean {
        val quarterTurn = geometry.rotationDegrees == 90 || geometry.rotationDegrees == 270
        val orientedWidth = if (quarterTurn) sourceHeight else sourceWidth
        val orientedHeight = if (quarterTurn) sourceWidth else sourceHeight
        return orientedWidth == viewWidth && orientedHeight == viewHeight &&
            geometry.viewportX == 0 && geometry.viewportY == 0 &&
            geometry.viewportWidth == viewWidth && geometry.viewportHeight == viewHeight &&
            geometry.u0 == 0f && geometry.v0 == 0f &&
            geometry.u1 == 1f && geometry.v1 == 1f
    }

    @Test
    fun defaultConfigIsPixelExactOneToOne() {
        val geometry = transform(ImageConfig.DEFAULT)
        assertEquals(0, geometry.viewportX)
        assertEquals(0, geometry.viewportY)
        assertEquals(1920, geometry.viewportWidth)
        assertEquals(1080, geometry.viewportHeight)
        assertEquals(0f, geometry.u0, eps)
        assertEquals(0f, geometry.v0, eps)
        assertEquals(1f, geometry.u1, eps)
        assertEquals(1f, geometry.v1, eps)
        assertEquals(0, geometry.rotationDegrees)
        assertFalse(geometry.flipHorizontal)
        assertFalse(geometry.flipVertical)
        // Canonical bottom-up quad attribute space maps 1:1 onto the texture.
        assertUv(geometry, 0f, 0f, 0f, 0f)
        assertUv(geometry, 1f, 0f, 1f, 0f)
        assertUv(geometry, 0f, 1f, 0f, 1f)
        assertUv(geometry, 1f, 1f, 1f, 1f)
    }

    @Test
    fun defaultOrientationKeepsLegacyWindowMapping() {
        // A cropped/zoomed/panned config with no rotation must reproduce the original renderer
        // mapping exactly: u = u0 + x * (u1 - u0), v = (1 - v1) + y * (v1 - v0).
        val config = ImageConfig(
            mode = ScaleMode.FILL,
            aspectPreset = AspectPreset.RATIO_4_3,
            zoom = 1.2f,
            positionX = 0.5f,
            positionY = -0.3f,
        )
        val geometry = transform(config, viewWidth = 1280, viewHeight = 720)
        val u0 = geometry.u0
        val v0 = geometry.v0
        val u1 = geometry.u1
        val v1 = geometry.v1
        for (qx in listOf(0f, 0.25f, 1f)) {
            for (qy in listOf(0f, 0.5f, 1f)) {
                assertUv(
                    geometry, qx, qy,
                    u0 + qx * (u1 - u0),
                    (1f - v1) + qy * (v1 - v0),
                    "legacy mapping",
                )
            }
        }
    }

    @Test
    fun rotationDegreesAreNormalizedToQuarterTurns() {
        assertEquals(0, ImageConfig(rotationDegrees = 0).clamped().rotationDegrees)
        assertEquals(90, ImageConfig(rotationDegrees = 90).clamped().rotationDegrees)
        assertEquals(180, ImageConfig(rotationDegrees = 180).clamped().rotationDegrees)
        assertEquals(270, ImageConfig(rotationDegrees = 270).clamped().rotationDegrees)
        assertEquals(270, ImageConfig(rotationDegrees = -90).clamped().rotationDegrees)
        assertEquals(90, ImageConfig(rotationDegrees = 450).clamped().rotationDegrees)
        assertEquals(0, ImageConfig(rotationDegrees = 360).clamped().rotationDegrees)
        assertEquals(0, ImageConfig(rotationDegrees = 44).clamped().rotationDegrees)
        assertEquals(90, ImageConfig(rotationDegrees = 46).clamped().rotationDegrees)
        assertEquals(90, ImageConfig(rotationDegrees = -270).clamped().rotationDegrees)
        assertTrue(ImageConfig(rotationDegrees = -180).clamped().isOrientationIdentity().not())
    }

    @Test
    fun rotation90SwapsAxesAndKeepsAspectRatio() {
        // Square view for the rotated 16:9 frame: the quarter turn makes the visible image 9:16.
        val rotated = transform(
            ImageConfig(rotationDegrees = 90),
            viewWidth = 1080,
            viewHeight = 1920,
        )
        assertEquals(0, rotated.viewportX)
        assertEquals(0, rotated.viewportY)
        assertEquals(1080, rotated.viewportWidth)
        assertEquals(1920, rotated.viewportHeight)
        assertEquals(0f, rotated.u0, eps)
        assertEquals(0f, rotated.v0, eps)
        assertEquals(1f, rotated.u1, eps)
        assertEquals(1f, rotated.v1, eps)

        // Landscape TV view: the rotated frame is letterboxed to its (swapped) 9:16 aspect ratio.
        val letterboxed = transform(
            ImageConfig(rotationDegrees = 90),
            viewWidth = 1920,
            viewHeight = 1080,
        )
        val viewportAspect = letterboxed.viewportWidth.toFloat() / letterboxed.viewportHeight.toFloat()
        assertEquals(1080f / 1920f, viewportAspect, 0.002f)
        assertTrue(letterboxed.viewportY == 0)
        assertEquals(1080, letterboxed.viewportHeight)
        assertTrue(letterboxed.viewportWidth < letterboxed.viewportHeight)

        // A portrait view is the true 1:1 rotated case: whole surface covered.
        val portrait = transform(
            ImageConfig(rotationDegrees = 270),
            viewWidth = 1080,
            viewHeight = 1920,
        )
        assertEquals(1080, portrait.viewportWidth)
        assertEquals(1920, portrait.viewportHeight)
    }

    @Test
    fun rotation90MapsCornersClockwise() {
        val geometry = transform(
            ImageConfig(rotationDegrees = 90),
            viewWidth = 1080,
            viewHeight = 1920,
        )
        // A 90 degree clockwise quarter turn: the bottom-left of the viewport shows the
        // bottom-right of the source (canonical bottom-up coordinates).
        assertUv(geometry, 0f, 0f, 1f, 0f, "bottom-left of viewport")
        assertUv(geometry, 1f, 0f, 1f, 1f, "bottom-right of viewport")
        assertUv(geometry, 0f, 1f, 0f, 0f, "top-left of viewport")
        assertUv(geometry, 1f, 1f, 0f, 1f, "top-right of viewport")
    }

    @Test
    fun rotation180MapsCorners() {
        val geometry = transform(ImageConfig(rotationDegrees = 180))
        assertUv(geometry, 0f, 0f, 1f, 1f, "bottom-left of viewport")
        assertUv(geometry, 1f, 0f, 0f, 1f, "bottom-right of viewport")
        assertUv(geometry, 0f, 1f, 1f, 0f, "top-left of viewport")
        assertUv(geometry, 1f, 1f, 0f, 0f, "top-right of viewport")
    }

    @Test
    fun rotation270MapsCornersCounterClockwise() {
        val geometry = transform(
            ImageConfig(rotationDegrees = 270),
            viewWidth = 1080,
            viewHeight = 1920,
        )
        assertUv(geometry, 0f, 0f, 0f, 1f, "bottom-left of viewport")
        assertUv(geometry, 1f, 0f, 0f, 0f, "bottom-right of viewport")
        assertUv(geometry, 0f, 1f, 1f, 1f, "top-left of viewport")
        assertUv(geometry, 1f, 1f, 1f, 0f, "top-right of viewport")
    }

    @Test
    fun flipHorizontalMirrorsSampling() {
        val geometry = transform(ImageConfig(flipHorizontal = true))
        assertUv(geometry, 0f, 0f, 1f, 0f)
        assertUv(geometry, 1f, 0f, 0f, 0f)
        assertUv(geometry, 0f, 1f, 1f, 1f)
        assertUv(geometry, 1f, 1f, 0f, 1f)
        // Window itself is unchanged: mirroring happens inside the visible quad.
        assertEquals(0f, geometry.u0, eps)
        assertEquals(1f, geometry.u1, eps)
    }

    @Test
    fun flipVerticalMirrorsSampling() {
        val geometry = transform(ImageConfig(flipVertical = true))
        assertUv(geometry, 0f, 0f, 0f, 1f)
        assertUv(geometry, 1f, 0f, 1f, 1f)
        assertUv(geometry, 0f, 1f, 0f, 0f)
        assertUv(geometry, 1f, 1f, 1f, 0f)
    }

    @Test
    fun doubleFlipEqualsHalfTurn() {
        val doubleFlip = transform(ImageConfig(flipHorizontal = true, flipVertical = true))
        val halfTurn = transform(ImageConfig(rotationDegrees = 180))
        for (qx in listOf(0f, 0.3f, 1f)) {
            for (qy in listOf(0f, 0.7f, 1f)) {
                assertEquals(
                    "u($qx,$qy)",
                    halfTurn.uv.u(qx, qy), doubleFlip.uv.u(qx, qy), eps,
                )
                assertEquals(
                    "v($qx,$qy)",
                    halfTurn.uv.v(qx, qy), doubleFlip.uv.v(qx, qy), eps,
                )
            }
        }
    }

    @Test
    fun rotation90WithZoomGrowsTheViewportInsteadOfCropping() {
        val geometry = transform(
            ImageConfig(rotationDegrees = 90, zoom = 2f),
            viewWidth = 1080,
            viewHeight = 1920,
        )
        // FIT with zoom is now photo-viewer behaviour: the rotated frame fits the portrait view
        // 1:1 at zoom 1 and 2x zoom grows the viewport (full texture window is kept) instead of
        // narrowing the window inside a fixed rectangle.
        assertEquals(2160, geometry.viewportWidth)
        assertEquals(3840, geometry.viewportHeight)
        assertEquals(-540, geometry.viewportX)
        assertEquals(-960, geometry.viewportY)
        assertEquals(0f, geometry.u0, eps)
        assertEquals(0f, geometry.v0, eps)
        assertEquals(1f, geometry.u1, eps)
        assertEquals(1f, geometry.v1, eps)
        // Still no aspect distortion: all four quad corners stay inside the source window.
        for (qx in listOf(0f, 1f)) {
            for (qy in listOf(0f, 1f)) {
                val u = geometry.uv.u(qx, qy)
                val v = geometry.uv.v(qx, qy)
                assertTrue("u=$u inside window", u >= -eps && u <= 1f + eps)
                assertTrue("v=$v inside window", v >= -eps && v <= 1f + eps)
            }
        }
    }

    @Test
    fun fillWithRotationPreservesDisplayAspectRatio() {
        val geometry = transform(
            ImageConfig(mode = ScaleMode.FILL, rotationDegrees = 90),
            viewWidth = 1920,
            viewHeight = 1080,
        )
        assertEquals(1920, geometry.viewportWidth)
        assertEquals(1080, geometry.viewportHeight)
        // The source window must be cropped along the axis that is too long after the quarter
        // turn: a 16:9 source rotated to 9:16 needs a vertical window crop in source space.
        // Center crop of 0.3164 visible (sourceAspect 0.5625 / viewAspect 1.7777).
        val visible = (1080f / 1920f) / (1920f / 1080f)
        assertEquals(0.5f - visible / 2f, geometry.u0, 0.002f)
        assertEquals(0.5f + visible / 2f, geometry.u1, 0.002f)
        assertEquals(0f, geometry.v0, eps)
        assertEquals(1f, geometry.v1, eps)
        // The mapping is still a pure quarter turn: no shear, every edge axis aligned.
        assertEquals(0f, geometry.uv.uPerX, eps)
        assertEquals(0f, geometry.uv.vPerY, eps)
    }

    @Test
    fun outOfRangeConfigIsClamped() {
        val clamped = ImageConfig(
            zoom = 99f,
            brightness = -9f,
            contrast = 9f,
            saturation = -1f,
            sharpness = 7f,
            positionX = 4f,
            positionY = -4f,
        ).clamped()
        assertEquals(ImageConfig.MAX_ZOOM, clamped.zoom, eps)
        assertEquals(-1f, clamped.brightness, eps)
        assertEquals(2f, clamped.contrast, eps)
        assertEquals(0f, clamped.saturation, eps)
        assertEquals(2f, clamped.sharpness, eps)
        assertEquals(1f, clamped.positionX, eps)
        assertEquals(-1f, clamped.positionY, eps)
    }

    @Test
    fun invalidSizesFallBackToFullViewport() {
        val geometry = ImageTransform.compute(ImageConfig.DEFAULT, 0, 0, 1280, 720)
        assertEquals(1280, geometry.viewportWidth)
        assertEquals(720, geometry.viewportHeight)
        assertEquals(1f, geometry.u1 - geometry.u0, eps)
        assertEquals(1f, geometry.v1 - geometry.v0, eps)
    }

    // ------------------------------------------------------------------- PAN_SCAN (Zoom/Pan)

    @Test
    fun panScanZoomOneIsExactlyFit() {
        val viewWidth = 1920
        val viewHeight = 1080
        // 19.5:9 phone frame in a 16:9 view: enabling Zoom/Pan must not change the framing.
        val fit = transform(
            ImageConfig(mode = ScaleMode.FIT),
            sourceWidth = 2340, sourceHeight = 1080,
            viewWidth = viewWidth, viewHeight = viewHeight,
        )
        val panScan = transform(
            ImageConfig(mode = ScaleMode.PAN_SCAN),
            sourceWidth = 2340, sourceHeight = 1080,
            viewWidth = viewWidth, viewHeight = viewHeight,
        )
        assertSameGeometry(fit, panScan, "zoom=1")
        assertEquals(97, panScan.viewportY)
        assertEquals(886, panScan.viewportHeight)

        // Same identity contract for other sources, including odd bar sizes (rounding must not
        // drift away from the FIT rectangle).
        for ((sourceWidth, sourceHeight) in listOf(2532 to 1170, 1280 to 720, 3840 to 2160)) {
            val expected = transform(
                ImageConfig(mode = ScaleMode.FIT),
                sourceWidth, sourceHeight, viewWidth, viewHeight,
            )
            val actual = transform(
                ImageConfig(mode = ScaleMode.PAN_SCAN),
                sourceWidth, sourceHeight, viewWidth, viewHeight,
            )
            assertSameGeometry(expected, actual, "zoom=1 ${sourceWidth}x$sourceHeight")
        }

        // Zoom below the clamp floor is the same as zoom 1.
        val clampedZoom = transform(
            ImageConfig(mode = ScaleMode.PAN_SCAN, zoom = 0.5f),
            sourceWidth = 2340, sourceHeight = 1080,
            viewWidth = viewWidth, viewHeight = viewHeight,
        )
        assertSameGeometry(fit, clampedZoom, "zoom<1 clamped")
    }

    @Test
    fun panScanFillRatioRemovesAllBands() {
        val sourceWidth = 2340
        val sourceHeight = 1080
        val viewWidth = 1920
        val viewHeight = 1080
        // fillRatio = max(view/src) / min(view/src) = (1920 / 2340)^-1 = 1.21875.
        val fillRatio = 2340f / 1920f
        assertEquals(1.21875f, fillRatio, 0f)

        val fitted = transform(
            ImageConfig(mode = ScaleMode.PAN_SCAN),
            sourceWidth, sourceHeight, viewWidth, viewHeight,
        )
        assertTrue("zoom 1 still shows the horizontal bands", fitted.viewportHeight < viewHeight)
        assertEquals(viewWidth, fitted.viewportWidth)

        val filled = transform(
            ImageConfig(mode = ScaleMode.PAN_SCAN, zoom = fillRatio),
            sourceWidth, sourceHeight, viewWidth, viewHeight,
        )
        // Exact expected rectangle: the 2340x1080 content covers the 1920x1080 view, centred.
        assertEquals(2340, filled.viewportWidth)
        assertEquals(1080, filled.viewportHeight)
        assertEquals(-210, filled.viewportX)
        assertEquals(0, filled.viewportY)
        // No band left anywhere: the viewport rectangle covers the whole view.
        assertTrue(filled.viewportX <= 0)
        assertTrue(filled.viewportY <= 0)
        assertTrue(filled.viewportX + filled.viewportWidth >= viewWidth)
        assertTrue(filled.viewportY + filled.viewportHeight >= viewHeight)
        // The texture window is still the whole frame: the zoom grew the viewport, not the uv.
        assertEquals(0f, filled.u0, eps)
        assertEquals(0f, filled.v0, eps)
        assertEquals(1f, filled.u1, eps)
        assertEquals(1f, filled.v1, eps)
    }

    @Test
    fun panScanPanReachesViewportEdgesWithoutGaps() {
        val sourceWidth = 2340
        val sourceHeight = 1080
        val viewWidth = 1920
        val viewHeight = 1080
        val centered = transform(
            ImageConfig(mode = ScaleMode.PAN_SCAN, zoom = 2f),
            sourceWidth, sourceHeight, viewWidth, viewHeight,
        )
        assertEquals(3840, centered.viewportWidth)
        assertEquals(1772, centered.viewportHeight)
        assertEquals(-960, centered.viewportX)
        assertEquals(-346, centered.viewportY)

        // position +1 moves the image right/down until its top-left edge matches the view edge.
        val topLeftLimit = transform(
            ImageConfig(mode = ScaleMode.PAN_SCAN, zoom = 2f, positionX = 1f, positionY = 1f),
            sourceWidth, sourceHeight, viewWidth, viewHeight,
        )
        assertEquals(0, topLeftLimit.viewportX)
        assertEquals(0, topLeftLimit.viewportY)
        assertEquals(centered.viewportWidth, topLeftLimit.viewportWidth)
        assertEquals(centered.viewportHeight, topLeftLimit.viewportHeight)

        // position -1 reaches the opposite limit: the bottom-right edge matches the view edge.
        val bottomRightLimit = transform(
            ImageConfig(mode = ScaleMode.PAN_SCAN, zoom = 2f, positionX = -1f, positionY = -1f),
            sourceWidth, sourceHeight, viewWidth, viewHeight,
        )
        assertEquals(viewWidth - centered.viewportWidth, bottomRightLimit.viewportX)
        assertEquals(viewHeight - centered.viewportHeight, bottomRightLimit.viewportY)

        // Half travel is half the pan range.
        val halfPan = transform(
            ImageConfig(mode = ScaleMode.PAN_SCAN, zoom = 2f, positionX = 0.5f, positionY = 0.5f),
            sourceWidth, sourceHeight, viewWidth, viewHeight,
        )
        assertEquals(-480, halfPan.viewportX)
        assertEquals(-173, halfPan.viewportY)

        // At any intermediate position the viewport edge never crosses the allowed range, so no
        // gap can appear while the image is bigger than the view.
        for (position in listOf(-1f, -0.5f, 0f, 0.5f, 1f)) {
            val geometry = transform(
                ImageConfig(
                    mode = ScaleMode.PAN_SCAN, zoom = 2f,
                    positionX = position, positionY = position,
                ),
                sourceWidth, sourceHeight, viewWidth, viewHeight,
            )
            assertTrue(
                "positionX=$position viewportX=${geometry.viewportX}",
                geometry.viewportX in (viewWidth - geometry.viewportWidth)..0,
            )
            assertTrue(
                "positionY=$position viewportY=${geometry.viewportY}",
                geometry.viewportY in (viewHeight - geometry.viewportHeight)..0,
            )
        }

        // When the image fits on an axis the pan is ignored and it stays centred (no gap).
        val fitting = transform(
            ImageConfig(mode = ScaleMode.PAN_SCAN, positionX = 1f, positionY = -1f),
            sourceWidth, sourceHeight, viewWidth, viewHeight,
        )
        val fittingCentered = transform(
            ImageConfig(mode = ScaleMode.PAN_SCAN),
            sourceWidth, sourceHeight, viewWidth, viewHeight,
        )
        assertSameGeometry(fittingCentered, fitting, "pan ignored when the image fits")
    }

    @Test
    fun panScanRotationSwapsDisplayedDimensionsAndStaysPixelExact() {
        val sourceWidth = 1920
        val sourceHeight = 1080
        val viewWidth = 1080
        val viewHeight = 1920
        // Without rotation the landscape frame is letterboxed inside the portrait view.
        val landscape = transform(
            ImageConfig(mode = ScaleMode.PAN_SCAN),
            sourceWidth, sourceHeight, viewWidth, viewHeight,
        )
        assertEquals(viewWidth, landscape.viewportWidth)
        assertTrue(landscape.viewportHeight < viewHeight)
        assertFalse(isPixelExactGeometry(landscape, sourceWidth, sourceHeight, viewWidth, viewHeight))

        for (rotation in listOf(90, 270)) {
            val rotated = transform(
                ImageConfig(mode = ScaleMode.PAN_SCAN, rotationDegrees = rotation),
                sourceWidth, sourceHeight, viewWidth, viewHeight,
            )
            // The oriented dimensions are swapped, so the frame fits the portrait view 1:1.
            assertEquals(1080, rotated.viewportWidth)
            assertEquals(1920, rotated.viewportHeight)
            assertEquals(0, rotated.viewportX)
            assertEquals(0, rotated.viewportY)
            assertTrue(
                "rotation $rotation pixel exact",
                isPixelExactGeometry(rotated, sourceWidth, sourceHeight, viewWidth, viewHeight),
            )

            // Zooming scales the viewport but keeps the rotation-only sampling of the whole frame.
            val zoomed = transform(
                ImageConfig(mode = ScaleMode.PAN_SCAN, rotationDegrees = rotation, zoom = 2f),
                sourceWidth, sourceHeight, viewWidth, viewHeight,
            )
            assertEquals(2160, zoomed.viewportWidth)
            assertEquals(3840, zoomed.viewportHeight)
            assertEquals(-540, zoomed.viewportX)
            assertEquals(-960, zoomed.viewportY)
            assertSameUv(rotated.uv, zoomed.uv, "rotation $rotation zoom keeps the uv")
            assertEquals(0f, zoomed.uv.uPerX, eps)
            assertEquals(0f, zoomed.uv.vPerY, eps)
            assertEquals(1f, abs(zoomed.uv.uPerY), eps)
            assertEquals(1f, abs(zoomed.uv.vPerX), eps)
            assertFalse(
                "rotation $rotation zoomed is no longer pixel exact",
                isPixelExactGeometry(zoomed, sourceWidth, sourceHeight, viewWidth, viewHeight),
            )
        }
    }

    @Test
    fun panScanRequestedAspectCropsTheContentWindowLikeFit() {
        val sourceWidth = 1920
        val sourceHeight = 1080
        val viewWidth = 1920
        val viewHeight = 1080
        val config = ImageConfig(mode = ScaleMode.PAN_SCAN, aspectPreset = AspectPreset.RATIO_4_3)
        val zoomOne = transform(config, sourceWidth, sourceHeight, viewWidth, viewHeight)
        val fit = transform(
            ImageConfig(mode = ScaleMode.FIT, aspectPreset = AspectPreset.RATIO_4_3),
            sourceWidth, sourceHeight, viewWidth, viewHeight,
        )
        assertSameGeometry(fit, zoomOne, "4:3 zoom=1")
        // 4:3 centre window of the 16:9 frame: 0.75 of the width, full height.
        assertEquals(0.125f, zoomOne.u0, eps)
        assertEquals(0.875f, zoomOne.u1, eps)

        // Zoom grows the viewport from that same window instead of cropping the texture further.
        val zoomed = transform(config.copy(zoom = 2f), sourceWidth, sourceHeight, viewWidth, viewHeight)
        assertEquals(0.125f, zoomed.u0, eps)
        assertEquals(0.875f, zoomed.u1, eps)
        assertEquals(0f, zoomed.v0, eps)
        assertEquals(1f, zoomed.v1, eps)
        assertEquals(1440, fit.viewportWidth)
        assertEquals(2880, zoomed.viewportWidth)
        assertEquals(2160, zoomed.viewportHeight)
        assertEquals(-480, zoomed.viewportX)
        assertEquals(-540, zoomed.viewportY)
        // The quad still samples the complete 4:3 window, corners on its edges.
        assertUv(zoomed, 0f, 0f, 0.125f, 0f, "4:3 bottom-left")
        assertUv(zoomed, 1f, 1f, 0.875f, 1f, "4:3 top-right")
    }

    @Test
    fun fitZoomGrowsViewportInsteadOfCroppingInsideBands() {
        // Field report: an iPhone mirror (19.5:9) on a 16:9 TV kept its top/bottom bands after
        // zooming because FIT only narrowed the texture window inside a fixed letterbox viewport.
        val fit = transform(ImageConfig(mode = ScaleMode.FIT), sourceWidth = 1920, sourceHeight = 884)
        assertTrue("zoom 1 keeps the classic letterbox fit", fit.viewportHeight < 1080)
        assertTrue("fit keeps the whole 884px frame visible (rounding)", fit.viewportHeight in 883..884)
        assertEquals(0f, fit.u0, 1e-4f)
        assertEquals(1f, fit.u1, 1e-4f)

        val fillRatio = 1080f / 884f
        val zoomed = transform(
            ImageConfig(mode = ScaleMode.FIT, zoom = fillRatio),
            sourceWidth = 1920, sourceHeight = 884,
        )
        assertTrue("width covers the view", zoomed.viewportWidth >= 1920)
        assertTrue("height covers the view", zoomed.viewportHeight >= 1080)
        // The sampled window is still the whole frame: zoom changed the viewport, not the uv.
        assertEquals(0f, zoomed.u0, 1e-4f)
        assertEquals(0f, zoomed.v0, 1e-4f)
        assertEquals(1f, zoomed.u1, 1e-4f)
        assertEquals(1f, zoomed.v1, 1e-4f)
    }

    @Test
    fun fitZoomOneIsStillIdenticalToTheClassicFit() {
        val classic = transform(ImageConfig(mode = ScaleMode.FIT), sourceWidth = 1920, sourceHeight = 884)
        val zoomOne = transform(ImageConfig(mode = ScaleMode.FIT, zoom = 1f), sourceWidth = 1920, sourceHeight = 884)
        assertSameGeometry(classic, zoomOne, "FIT zoom=1")
        val panScan = transform(ImageConfig(mode = ScaleMode.PAN_SCAN), sourceWidth = 1920, sourceHeight = 884)
        assertSameGeometry(classic, panScan, "FIT vs PAN_SCAN zoom=1")
    }

    @Test
    fun fitZoomPlusPanKeepsFullWindowAndClampsToTheViewEdges() {
        val geometry = transform(
            ImageConfig(mode = ScaleMode.FIT, zoom = 2f, positionX = 1f, positionY = -1f),
            sourceWidth = 1920, sourceHeight = 884,
        )
        // Full window sampled (no texture crop) and the viewport moved to the edges without gaps.
        assertEquals(0f, geometry.u0, 1e-4f)
        assertEquals(1f, geometry.u1, 1e-4f)
        assertEquals(3840, geometry.viewportWidth)
        assertEquals(0, geometry.viewportX)
        assertEquals(-688, geometry.viewportY)
    }
}
