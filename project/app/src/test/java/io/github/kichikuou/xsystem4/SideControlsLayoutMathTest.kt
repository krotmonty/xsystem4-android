package io.github.kichikuou.xsystem4

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SideControlsLayoutMathTest {

    @Test
    fun landscape_pocoF8Ultra_640x480_hasExact504pxPillarboxesWithZeroOverlap() {
        val layout = SideControlsLayoutMath.computeLayout(
            surfaceW = 2608,
            surfaceH = 1200,
            logicalW = 640,
            logicalH = 480,
            portraitTopAlign = false,
            safeLeft = 0,
            safeTop = 0,
            safeRight = 0,
            safeBottom = 0,
            portraitBottomDockHeightPx = 180
        )

        assertEquals(LayoutOrientation.LANDSCAPE_PILLARBOX, layout.orientation)
        assertEquals(RectPx(504, 0, 2104, 1200), layout.viewport)
        assertEquals(RectPx(0, 0, 504, 1200), layout.leftBar)
        assertEquals(RectPx(2104, 0, 2608, 1200), layout.rightBar)
        assertTrue(layout.bottomBar.isEmpty)
        assertFalse(layout.leftBar.intersects(layout.viewport))
        assertFalse(layout.rightBar.intersects(layout.viewport))
    }

    @Test
    fun landscape_withLeftCameraCutout_shrinksLeftBarWithoutTouchingViewport() {
        val layout = SideControlsLayoutMath.computeLayout(
            surfaceW = 2608,
            surfaceH = 1200,
            logicalW = 640,
            logicalH = 480,
            portraitTopAlign = false,
            safeLeft = 108,
            safeTop = 0,
            safeRight = 40,
            safeBottom = 32,
            portraitBottomDockHeightPx = 180
        )

        assertEquals(RectPx(504, 0, 2104, 1200), layout.viewport)
        assertEquals(RectPx(108, 0, 504, 1168), layout.leftBar)
        assertEquals(RectPx(2104, 0, 2568, 1168), layout.rightBar)
        assertFalse(layout.leftBar.intersects(layout.viewport))
        assertFalse(layout.rightBar.intersects(layout.viewport))
    }

    @Test
    fun landscape_16by9Game_hasZeroOverlapEvenWithNarrowBars() {
        val layout = SideControlsLayoutMath.computeLayout(
            surfaceW = 2608,
            surfaceH = 1200,
            logicalW = 1280,
            logicalH = 720,
            portraitTopAlign = false,
            safeLeft = 108,
            safeTop = 0,
            safeRight = 24,
            safeBottom = 0,
            portraitBottomDockHeightPx = 180
        )

        assertEquals(LayoutOrientation.LANDSCAPE_PILLARBOX, layout.orientation)
        assertFalse(layout.leftBar.intersects(layout.viewport))
        assertFalse(layout.rightBar.intersects(layout.viewport))
        assertTrue(layout.leftBar.left >= 108)
        assertTrue(layout.leftBar.right <= layout.viewport.left)
        assertTrue(layout.rightBar.left >= layout.viewport.right)
    }

    @Test
    fun portrait_centered_aligns4by3VerticallyCentered() {
        val layout = SideControlsLayoutMath.computeLayout(
            surfaceW = 1200,
            surfaceH = 2608,
            logicalW = 640,
            logicalH = 480,
            portraitTopAlign = false,
            safeLeft = 0,
            safeTop = 108,
            safeRight = 0,
            safeBottom = 64,
            portraitBottomDockHeightPx = 180
        )

        assertEquals(LayoutOrientation.PORTRAIT_LETTERBOX, layout.orientation)
        assertEquals(RectPx(0, 854, 1200, 1754), layout.viewport)
        assertTrue(layout.leftBar.isEmpty)
        assertTrue(layout.rightBar.isEmpty)
        assertFalse(layout.bottomBar.intersects(layout.viewport))
        assertEquals(RectPx(0, 2364, 1200, 2544), layout.bottomBar)
    }

    @Test
    fun portrait_topAlign_docksBelowCameraCutoutLeavingLargeReadingCanvas() {
        val layout = SideControlsLayoutMath.computeLayout(
            surfaceW = 1200,
            surfaceH = 2608,
            logicalW = 640,
            logicalH = 480,
            portraitTopAlign = true,
            safeLeft = 0,
            safeTop = 108,
            safeRight = 0,
            safeBottom = 64,
            portraitBottomDockHeightPx = 180
        )

        assertEquals(LayoutOrientation.PORTRAIT_LETTERBOX, layout.orientation)
        assertEquals(RectPx(0, 108, 1200, 1008), layout.viewport)
        assertEquals(108, layout.topInset)
        assertFalse(layout.bottomBar.intersects(layout.viewport))
        val readingSpaceBelowViewport = layout.bottomBar.top - layout.viewport.bottom
        assertTrue("Expected >= 1200 px free below top-aligned viewport, got $readingSpaceBelowViewport",
            readingSpaceBelowViewport >= 1200)
    }

    @Test
    fun strafeCoords_rance6_mapToLeftAndRightDungeonEdges() {
        val left = SideControlsLayoutMath.computeStrafeLogicalCoords(640, 480, strafeLeft = true)
        val right = SideControlsLayoutMath.computeStrafeLogicalCoords(640, 480, strafeLeft = false)
        assertEquals(52 to 180, left)
        assertEquals(588 to 180, right)
    }

    @Test
    fun controlPreset_cyclesDungeonVnHiddenDungeon() {
        assertEquals(ControlPreset.VN, ControlPreset.DUNGEON.next())
        assertEquals(ControlPreset.HIDDEN, ControlPreset.VN.next())
        assertEquals(ControlPreset.DUNGEON, ControlPreset.HIDDEN.next())
        assertEquals(ControlPreset.DUNGEON, ControlPreset.fromStorage("unknown"))
        assertEquals(ControlPreset.VN, ControlPreset.fromStorage("VN"))
    }

    @Test
    fun opacity_clampsTo20Through80Range() {
        assertEquals(20, SideControlsLayoutMath.clampOpacity(5))
        assertEquals(40, SideControlsLayoutMath.clampOpacity(40))
        assertEquals(80, SideControlsLayoutMath.clampOpacity(120))
    }

    @Test
    fun surfaceRelativeSafeInsets_subtractsSurfaceOriginWithoutDoubleCounting() {
        val rel = SideControlsLayoutMath.toSurfaceRelativeSafeInsets(
            windowSafeLeft = 108,
            windowSafeTop = 108,
            windowSafeRight = 48,
            windowSafeBottom = 64,
            surfaceOriginX = 108,
            surfaceOriginY = 108
        )
        assertEquals(RectPx(0, 0, 48, 64), rel)

        val relFullscreen = SideControlsLayoutMath.toSurfaceRelativeSafeInsets(
            windowSafeLeft = 108,
            windowSafeTop = 108,
            windowSafeRight = 48,
            windowSafeBottom = 64,
            surfaceOriginX = 0,
            surfaceOriginY = 0
        )
        assertEquals(RectPx(108, 108, 48, 64), relFullscreen)
    }
}
