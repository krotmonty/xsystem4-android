package io.github.kichikuou.xsystem4

/**
 * JNI bridge to xsystem4/src/android_bridge.c.
 * Methods are safe to call before libxsystem4.so is loaded or inside JVM unit tests.
 */
object XSystem4Native {
    @JvmStatic
    private external fun nativeSetSkipToggle(enabled: Boolean)

    @JvmStatic
    private external fun nativeSendMouseWheel(delta: Int)

    @JvmStatic
    private external fun nativeSendRightClick(pressed: Boolean)

    @JvmStatic
    private external fun nativeSendLogicalClick(lx: Int, ly: Int, pressed: Boolean)

    @JvmStatic
    private external fun nativeSetSurfaceOrigin(sx: Int, sy: Int)

    @JvmStatic
    private external fun nativeSetPortraitTopAlign(enabled: Boolean, topInsetPx: Int)

    @JvmStatic
    private external fun nativeResetInputState()

    @JvmStatic
    private external fun nativeSpatialClear()

    @JvmStatic
    private external fun nativeSpatialShutdown()

    @JvmStatic
    private external fun nativeGetViewport(out6: IntArray): Boolean

    fun setSkipToggle(enabled: Boolean) {
        safeCall { nativeSetSkipToggle(enabled) }
    }

    fun sendMouseWheel(delta: Int) {
        safeCall { nativeSendMouseWheel(delta) }
    }

    fun sendRightClick(pressed: Boolean) {
        safeCall { nativeSendRightClick(pressed) }
    }

    fun sendLogicalClick(lx: Int, ly: Int, pressed: Boolean) {
        safeCall { nativeSendLogicalClick(lx, ly, pressed) }
    }

    fun setSurfaceOrigin(sx: Int, sy: Int) {
        safeCall { nativeSetSurfaceOrigin(sx, sy) }
    }

    fun setPortraitTopAlign(enabled: Boolean, topInsetPx: Int) {
        safeCall { nativeSetPortraitTopAlign(enabled, topInsetPx) }
    }

    fun resetInputState() {
        safeCall { nativeResetInputState() }
    }

    fun spatialClear() {
        safeCall { nativeSpatialClear() }
    }

    fun spatialShutdown() {
        safeCall { nativeSpatialShutdown() }
    }

    fun getViewportMetrics(): ViewportMetrics? {
        val out = IntArray(6)
        val ok = try {
            nativeGetViewport(out)
        } catch (_: UnsatisfiedLinkError) {
            false
        }
        if (!ok || out[2] <= 0 || out[3] <= 0 || out[4] <= 0 || out[5] <= 0) {
            return null
        }
        return ViewportMetrics(
            viewport = RectPx(out[0], out[1], out[0] + out[2], out[1] + out[3]),
            logicalW = out[4],
            logicalH = out[5]
        )
    }

    private inline fun safeCall(block: () -> Unit) {
        try {
            block()
        } catch (_: UnsatisfiedLinkError) {
            // Native library not loaded yet (or JVM unit test).
        }
    }
}

data class ViewportMetrics(
    val viewport: RectPx,
    val logicalW: Int,
    val logicalH: Int
)
