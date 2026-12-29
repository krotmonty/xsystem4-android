package io.github.kichikuou.xsystem4

import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

enum class ControlPreset(val shortLabel: String) {
    DUNGEON("DGN"),
    VN("VN"),
    HIDDEN("HIDE");

    fun next(): ControlPreset = when (this) {
        DUNGEON -> VN
        VN -> HIDDEN
        HIDDEN -> DUNGEON
    }

    companion object {
        fun fromStorage(raw: String?): ControlPreset =
            values().firstOrNull { it.name.equals(raw, ignoreCase = true) } ?: DUNGEON
    }
}

enum class LayoutOrientation {
    LANDSCAPE_PILLARBOX,
    PORTRAIT_LETTERBOX,
    EXACT_FIT
}

data class RectPx(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int
) {
    val width: Int get() = max(0, right - left)
    val height: Int get() = max(0, bottom - top)
    val isEmpty: Boolean get() = width <= 0 || height <= 0

    fun intersects(other: RectPx): Boolean {
        if (isEmpty || other.isEmpty) return false
        return left < other.right && right > other.left && top < other.bottom && bottom > other.top
    }

    companion object {
        val EMPTY = RectPx(0, 0, 0, 0)
    }
}

data class SideBarLayout(
    val orientation: LayoutOrientation,
    val viewport: RectPx,
    val leftBar: RectPx,
    val rightBar: RectPx,
    val bottomBar: RectPx,
    val topInset: Int
)

object SideControlsLayoutMath {
    const val MIN_OPACITY_PERCENT = 20
    const val MAX_OPACITY_PERCENT = 80
    const val DEFAULT_OPACITY_PERCENT = 40

    fun clampOpacity(percent: Int): Int =
        percent.coerceIn(MIN_OPACITY_PERCENT, MAX_OPACITY_PERCENT)

    /**
     * Converts window-level safe insets into surface-relative insets so cutouts are never
     * double-counted when SDLSurface itself is positioned below a status bar or cutout.
     *
     * [surfaceOriginX] and [surfaceOriginY] MUST be window-relative (from `getLocationInWindow`),
     * matching the coordinate space of [WindowInsets]. Optional window/surface dimensions also
     * subtract right/bottom gaps when the surface does not reach the window edge (split-screen/freeform).
     */
    fun toSurfaceRelativeSafeInsets(
        windowSafeLeft: Int,
        windowSafeTop: Int,
        windowSafeRight: Int,
        windowSafeBottom: Int,
        surfaceOriginX: Int,
        surfaceOriginY: Int,
        windowWidth: Int = 0,
        windowHeight: Int = 0,
        surfaceWidth: Int = 0,
        surfaceHeight: Int = 0
    ): RectPx {
        val originX = max(0, surfaceOriginX)
        val originY = max(0, surfaceOriginY)
        val gapRight = if (windowWidth > 0 && surfaceWidth > 0) {
            max(0, windowWidth - (originX + surfaceWidth))
        } else {
            0
        }
        val gapBottom = if (windowHeight > 0 && surfaceHeight > 0) {
            max(0, windowHeight - (originY + surfaceHeight))
        } else {
            0
        }
        return RectPx(
            left = max(0, windowSafeLeft - originX),
            top = max(0, windowSafeTop - originY),
            right = max(0, windowSafeRight - gapRight),
            bottom = max(0, windowSafeBottom - gapBottom)
        )
    }

    fun computeViewport(
        surfaceW: Int,
        surfaceH: Int,
        logicalW: Int,
        logicalH: Int,
        portraitTopAlign: Boolean,
        topInsetPx: Int
    ): RectPx {
        if (surfaceW <= 0 || surfaceH <= 0 || logicalW <= 0 || logicalH <= 0) {
            return RectPx.EMPTY
        }
        val lhs = surfaceW.toLong() * logicalH.toLong()
        val rhs = surfaceH.toLong() * logicalW.toLong()
        if (lhs == rhs) {
            return RectPx(0, 0, surfaceW, surfaceH)
        }
        val logicalAspect = logicalW.toDouble() / logicalH.toDouble()
        val displayAspect = surfaceW.toDouble() / surfaceH.toDouble()
        return if (logicalAspect > displayAspect) {
            val vw = surfaceW
            val vh = (logicalH.toLong() * surfaceW.toLong() / logicalW.toLong()).toInt()
            val maxY = max(0, surfaceH - vh)
            val vy = if (portraitTopAlign) {
                topInsetPx.coerceIn(0, maxY)
            } else {
                maxY / 2
            }
            RectPx(0, vy, vw, vy + vh)
        } else {
            val vw = (logicalW.toLong() * surfaceH.toLong() / logicalH.toLong()).toInt()
            val vh = surfaceH
            val vx = max(0, surfaceW - vw) / 2
            RectPx(vx, 0, vx + vw, vh)
        }
    }

    fun computeLayout(
        surfaceW: Int,
        surfaceH: Int,
        logicalW: Int,
        logicalH: Int,
        portraitTopAlign: Boolean,
        safeLeft: Int,
        safeTop: Int,
        safeRight: Int,
        safeBottom: Int,
        portraitBottomDockHeightPx: Int
    ): SideBarLayout {
        val clampedSafeLeft = max(0, safeLeft)
        val clampedSafeTop = max(0, safeTop)
        val clampedSafeRight = max(0, safeRight)
        val clampedSafeBottom = max(0, safeBottom)
        val viewport = computeViewport(
            surfaceW = surfaceW,
            surfaceH = surfaceH,
            logicalW = logicalW,
            logicalH = logicalH,
            portraitTopAlign = portraitTopAlign,
            topInsetPx = clampedSafeTop
        )

        if (viewport.isEmpty) {
            return SideBarLayout(
                orientation = LayoutOrientation.EXACT_FIT,
                viewport = RectPx.EMPTY,
                leftBar = RectPx.EMPTY,
                rightBar = RectPx.EMPTY,
                bottomBar = RectPx.EMPTY,
                topInset = clampedSafeTop
            )
        }

        if (viewport.left > 0 || viewport.right < surfaceW) {
            val barTop = clampedSafeTop
            val barBottom = max(barTop, surfaceH - clampedSafeBottom)
            val leftRight = viewport.left
            val leftBar = if (leftRight > clampedSafeLeft && barBottom > barTop) {
                RectPx(clampedSafeLeft, barTop, leftRight, barBottom)
            } else {
                RectPx.EMPTY
            }
            val rightLeft = viewport.right
            val rightRight = surfaceW - clampedSafeRight
            val rightBar = if (rightRight > rightLeft && barBottom > barTop) {
                RectPx(rightLeft, barTop, rightRight, barBottom)
            } else {
                RectPx.EMPTY
            }
            return SideBarLayout(
                orientation = LayoutOrientation.LANDSCAPE_PILLARBOX,
                viewport = viewport,
                leftBar = leftBar,
                rightBar = rightBar,
                bottomBar = RectPx.EMPTY,
                topInset = clampedSafeTop
            )
        }

        if (viewport.bottom < surfaceH) {
            val dockBottom = max(viewport.bottom, surfaceH - clampedSafeBottom)
            val dockTop = max(viewport.bottom, dockBottom - max(0, portraitBottomDockHeightPx))
            val dockLeft = clampedSafeLeft
            val dockRight = max(dockLeft, surfaceW - clampedSafeRight)
            val bottomBar = if (dockRight > dockLeft && dockBottom > dockTop) {
                RectPx(dockLeft, dockTop, dockRight, dockBottom)
            } else {
                RectPx.EMPTY
            }
            return SideBarLayout(
                orientation = LayoutOrientation.PORTRAIT_LETTERBOX,
                viewport = viewport,
                leftBar = RectPx.EMPTY,
                rightBar = RectPx.EMPTY,
                bottomBar = bottomBar,
                topInset = min(clampedSafeTop, max(0, surfaceH - viewport.height))
            )
        }

        return SideBarLayout(
            orientation = LayoutOrientation.EXACT_FIT,
            viewport = viewport,
            leftBar = RectPx.EMPTY,
            rightBar = RectPx.EMPTY,
            bottomBar = RectPx.EMPTY,
            topInset = clampedSafeTop
        )
    }

    /**
     * Returns a non-empty safe host rect for the portrait HIDDEN-mode restore chip.
     * Reuses [SideBarLayout.bottomBar] when present; otherwise falls back to a safe strip
     * inside window safe bounds (preferring space below the viewport, then top-right corner)
     * so the chip never collapses to (0, 0) over dialogue.
     */
    fun computePortraitRestoreChipHostRect(
        surfaceW: Int,
        surfaceH: Int,
        layout: SideBarLayout,
        safeLeft: Int,
        safeTop: Int,
        safeRight: Int,
        safeBottom: Int
    ): RectPx {
        if (!layout.bottomBar.isEmpty) {
            return layout.bottomBar
        }
        val left = max(0, safeLeft)
        val right = max(left, surfaceW - max(0, safeRight))
        val top = max(0, safeTop)
        val bottom = max(top, surfaceH - max(0, safeBottom))
        if (right <= left || bottom <= top) {
            return RectPx.EMPTY
        }
        val belowViewportTop = max(top, layout.viewport.bottom)
        if (bottom > belowViewportTop) {
            return RectPx(left, belowViewportTop, right, bottom)
        }
        return RectPx(left, top, right, bottom)
    }

    /**
     * Logical coordinates of Rance VI's 3D dungeon mouse strafe hotspots (<< and >>).
     * On 640x480: left = (52, 180), right = (588, 180), well inside the 3D dungeon view (y=0..360).
     */
    fun computeStrafeLogicalCoords(logicalW: Int, logicalH: Int, strafeLeft: Boolean): Pair<Int, Int> {
        val w = if (logicalW > 0) logicalW else 640
        val h = if (logicalH > 0) logicalH else 480
        val xRatio = if (strafeLeft) 52.0 / 640.0 else 588.0 / 640.0
        val yRatio = 180.0 / 480.0
        return (w * xRatio).roundToInt() to (h * yRatio).roundToInt()
    }
}
