package io.github.kichikuou.xsystem4

import android.content.res.Configuration
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import io.github.kichikuou.xsystem4.sync.SaveFolderObserver
import org.libsdl.app.SDLActivity
import java.io.File

// Intent for this activity must have the following extras:
// - EXTRA_GAME_ROOT (string): A path to the game installation.
// - EXTRA_SAVE_DIR (string): A path to a directory where save files are stored.
// - EXTRA_ENCODING (string): The game's encoding name for the --encoding option.
class XSystem4Activity : SDLActivity() {
    companion object {
        const val EXTRA_GAME_ROOT = "GAME_ROOT"
        const val EXTRA_SAVE_DIR = "SAVE_DIR"
        const val EXTRA_ENCODING = "ENCODING"
        const val EXTRA_GAME_NAME = "GAME_NAME"
        const val EXTRA_DRIVE_SYNC_SIGNED_IN = "DRIVE_SYNC_SIGNED_IN"
        const val EXTRA_VIEW_WIDTH = "VIEW_WIDTH"
        const val EXTRA_VIEW_HEIGHT = "VIEW_HEIGHT"
        const val COMMAND_OPEN_PLAYING_MANUAL = 0x8000  // xsystem4/src/hll/SystemService.c
        private const val ACTIVE_MARKER_HEARTBEAT_MS = 3 * 60 * 1000L
    }

    private lateinit var controlPrefs: GameControlPrefs
    private var sideControlsOverlay: SideControlsOverlay? = null
    private var saveFolderObserver: SaveFolderObserver? = null
    private var activeMarkerFile: File? = null
    private val activeMarkerHandler = Handler(Looper.getMainLooper())
    private val activeMarkerHeartbeat = object : Runnable {
        override fun run() {
            writeGameActiveMarker()
            activeMarkerHandler.postDelayed(this, ACTIVE_MARKER_HEARTBEAT_MS)
        }
    }
    private var currentGameId: String = "default"
    private var safeLeft = 0
    private var safeTop = 0
    private var safeRight = 0
    private var safeBottom = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        controlPrefs = GameControlPrefs.create(this)
        currentGameId = intent.getStringExtra(EXTRA_GAME_NAME)
            ?: File(intent.getStringExtra(EXTRA_GAME_ROOT) ?: "default").name

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        super.onCreate(savedInstanceState)

        // Keep OLED display awake while reading Japanese dialogue.
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        // Workaround for https://github.com/libsdl-org/SDL/issues/8995
        SDLActivity.setWindowStyle(true)

        setupSaveFolderObserver()
        writeGameActiveMarker()
        activeMarkerHandler.postDelayed(activeMarkerHeartbeat, ACTIVE_MARKER_HEARTBEAT_MS)
        setupSideControlsOverlay()
    }

    private fun writeGameActiveMarker() {
        val saveDirPath = intent.getStringExtra(EXTRA_SAVE_DIR) ?: return
        val saveDir = File(saveDirPath)
        if (!saveDir.exists() && !saveDir.mkdirs() && !saveDir.isDirectory) return
        val marker = File(saveDir, ".game-active")
        try {
            marker.writeText(Process.myPid().toString(), Charsets.UTF_8)
            marker.setLastModified(System.currentTimeMillis())
            activeMarkerFile = marker
        } catch (_: Exception) {
        }
    }

    private fun setupSaveFolderObserver() {
        val saveDirPath = intent.getStringExtra(EXTRA_SAVE_DIR) ?: return
        saveFolderObserver = SaveFolderObserver(
            context = this,
            gameName = currentGameId,
            saveDir = File(saveDirPath),
            debounceMs = 3000L
        ).also { it.start() }
    }

    private fun setupSideControlsOverlay() {
        val layout = mLayout ?: return
        val logicalW = intent.getIntExtra(EXTRA_VIEW_WIDTH, 640).coerceAtLeast(1)
        val logicalH = intent.getIntExtra(EXTRA_VIEW_HEIGHT, 480).coerceAtLeast(1)

        val overlay = SideControlsOverlay(
            activity = this,
            gameId = currentGameId,
            prefs = controlPrefs,
            driveSyncSignedIn = intent.getBooleanExtra(EXTRA_DRIVE_SYNC_SIGNED_IN, false),
            logicalW = logicalW,
            logicalH = logicalH,
            onPortraitTopAlignChanged = { _ ->
                refreshOverlayGeometry()
            },
            onSyncNowRequested = {
                saveFolderObserver?.flushNow("manual_overlay")
            }
        )
        overlay.attachTo(layout)
        sideControlsOverlay = overlay

        layout.setOnApplyWindowInsetsListener { v, insets ->
            updateSafeInsets(insets)
            refreshOverlayGeometry()
            v.onApplyWindowInsets(insets)
        }
        layout.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            refreshOverlayGeometry()
        }
        mSurface?.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            reportSurfaceOrigin()
            refreshOverlayGeometry()
        }

        layout.requestApplyInsets()
        layout.post {
            refreshOverlayGeometry()
        }
    }

    private fun updateSafeInsets(insets: WindowInsets) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val combined = insets.getInsets(
                WindowInsets.Type.displayCutout() or WindowInsets.Type.systemGestures()
            )
            safeLeft = combined.left
            safeTop = combined.top
            safeRight = combined.right
            safeBottom = combined.bottom
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            @Suppress("DEPRECATION")
            val gesture = insets.systemGestureInsets
            val cutout = insets.displayCutout
            safeLeft = maxOf(cutout?.safeInsetLeft ?: 0, gesture.left)
            safeTop = maxOf(cutout?.safeInsetTop ?: 0, gesture.top)
            safeRight = maxOf(cutout?.safeInsetRight ?: 0, gesture.right)
            safeBottom = maxOf(cutout?.safeInsetBottom ?: 0, gesture.bottom)
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val cutout = insets.displayCutout
            safeLeft = cutout?.safeInsetLeft ?: 0
            safeTop = cutout?.safeInsetTop ?: 0
            safeRight = cutout?.safeInsetRight ?: 0
            safeBottom = cutout?.safeInsetBottom ?: 0
            return
        }
        safeLeft = 0
        safeTop = 0
        safeRight = 0
        safeBottom = 0
    }

    private fun reportSurfaceOrigin(): Pair<Int, Int> {
        val surface = mSurface ?: return 0 to 0
        val loc = IntArray(2)
        surface.getLocationOnScreen(loc)
        XSystem4Native.setSurfaceOrigin(loc[0], loc[1])
        return loc[0] to loc[1]
    }

    private fun refreshOverlayGeometry() {
        val surface = mSurface ?: return
        val w = surface.width
        val h = surface.height
        if (w <= 0 || h <= 0) return

        reportSurfaceOrigin()
        val winLoc = IntArray(2)
        surface.getLocationInWindow(winLoc)
        val decor = window?.decorView
        val relInsets = SideControlsLayoutMath.toSurfaceRelativeSafeInsets(
            windowSafeLeft = safeLeft,
            windowSafeTop = safeTop,
            windowSafeRight = safeRight,
            windowSafeBottom = safeBottom,
            surfaceOriginX = winLoc[0],
            surfaceOriginY = winLoc[1],
            windowWidth = decor?.width ?: 0,
            windowHeight = decor?.height ?: 0,
            surfaceWidth = w,
            surfaceHeight = h
        )

        val topAlign = controlPrefs.isPortraitTopAlign(currentGameId)
        XSystem4Native.setPortraitTopAlign(topAlign, relInsets.top)

        sideControlsOverlay?.updateGeometry(
            surfaceW = w,
            surfaceH = h,
            safeLeft = relInsets.left,
            safeTop = relInsets.top,
            safeRight = relInsets.right,
            safeBottom = relInsets.bottom,
            nativeMetrics = XSystem4Native.getViewportMetrics()
        )
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        mLayout?.post {
            mLayout?.requestApplyInsets()
            refreshOverlayGeometry()
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus) {
            sideControlsOverlay?.releaseAllInputs()
            XSystem4Native.resetInputState()
        }
    }

    override fun onResume() {
        super.onResume()
        writeGameActiveMarker()
    }

    override fun onPause() {
        writeGameActiveMarker()
        sideControlsOverlay?.releaseAllInputs()
        XSystem4Native.resetInputState()
        XSystem4Native.spatialClear()
        saveFolderObserver?.flushNow("on_pause")
        super.onPause()
    }

    override fun onStop() {
        saveFolderObserver?.flushNow("on_stop")
        super.onStop()
    }

    override fun getLibraries(): Array<String> {
        return arrayOf("SDL2", "xsystem4")
    }

    override fun getArguments(): Array<String> {
        val saveFolder = intent.getStringExtra(EXTRA_SAVE_DIR)!!
        val gameRoot = intent.getStringExtra(EXTRA_GAME_ROOT)!!
        val encoding = intent.getStringExtra(EXTRA_ENCODING)!!
        val rc = Xsys4rc.read(File(gameRoot))

        val args = mutableListOf("--save-folder", saveFolder, "--save-format=rsm", "--encoding", encoding)
        if (controlPrefs.isPortraitTopAlign(currentGameId)) {
            args += "--portrait-top"
        }
        if (encoding.equals("gbk", ignoreCase = true)) {
            args += chineseFontArgs(rc)
        } else if (controlPrefs.isSharpFontEnabled(currentGameId)) {
            args += sharpJapaneseFontArgs(rc)
        }
        args += gameRoot
        return args.toTypedArray()
    }

    // Crisp Android system Japanese Gothic/Mincho font option for dense kanji legibility.
    // ":0" selects the Japanese face in NotoSansCJK-Regular.ttc / NotoSerifCJK-Regular.ttc.
    private fun sharpJapaneseFontArgs(rc: Map<String, String>): List<String> =
        systemCjkFontArgs(
            rc = rc,
            gothicCandidates = arrayOf("NotoSansCJK-Regular.ttc:0", "NotoSansJP-Regular.otf"),
            minchoCandidates = arrayOf("NotoSerifCJK-Regular.ttc:0", "NotoSerifJP-Regular.otf")
        )

    // The bundled fonts lack many simplified Chinese characters, so use the system fonts unless
    // the game's .xsys4rc specifies fonts. ":2" selects the simplified Chinese face in the Noto
    // CJK font collections.
    private fun chineseFontArgs(rc: Map<String, String>): List<String> =
        systemCjkFontArgs(
            rc = rc,
            gothicCandidates = arrayOf(
                "NotoSansCJK-Regular.ttc:2",  // Android 7.0+
                "NotoSansSC-Regular.otf",     // Android 6.0
                "NotoSansHans-Regular.otf",   // Android 5.x
            ),
            minchoCandidates = arrayOf("NotoSerifCJK-Regular.ttc:2")
        )

    private fun systemCjkFontArgs(
        rc: Map<String, String>,
        gothicCandidates: Array<String>,
        minchoCandidates: Array<String>
    ): List<String> {
        val fontDir = File(Environment.getRootDirectory(), "fonts")
        fun findFont(candidates: Array<String>): String? =
            candidates.firstOrNull { File(fontDir, it.substringBefore(':')).isFile }
                ?.let { File(fontDir, it).path }

        val args = mutableListOf<String>()
        if ("font-gothic" !in rc) {
            findFont(gothicCandidates)?.let { args += listOf("--font-gothic", it) }
        }
        if ("font-mincho" !in rc) {
            findFont(minchoCandidates)?.let { args += listOf("--font-mincho", it) }
        }
        return args
    }

    override fun onDestroy() {
        activeMarkerHandler.removeCallbacks(activeMarkerHeartbeat)
        sideControlsOverlay?.releaseAllInputs()
        XSystem4Native.resetInputState()
        try {
            // Let SDL stop and join its native thread before flushing saves, removing the
            // .game-active marker, shutting down spatial IPC, and killing :game.
            super.onDestroy()
        } finally {
            try {
                try {
                    activeMarkerFile?.delete()
                } catch (_: Exception) {
                }
                activeMarkerFile = null
                saveFolderObserver?.flushNow("on_destroy")
                saveFolderObserver?.stop()
                saveFolderObserver = null
            } finally {
                try {
                    XSystem4Native.spatialShutdown()
                } catch (_: Throwable) {
                }
                Process.killProcess(Process.myPid())
            }
        }
    }

    override fun onUnhandledMessage(command: Int, param: Any): Boolean {
        when (command) {
            COMMAND_OPEN_PLAYING_MANUAL -> {
                val gameRoot = intent.getStringExtra(EXTRA_GAME_ROOT)!!
                val manualDir = File(gameRoot, "Manual")
                if (manualDir.isDirectory) {
                    val intent = android.content.Intent(this, ManualActivity::class.java).apply {
                        val url = "file://${manualDir.absolutePath}/index.html"
                        putExtra(ManualActivity.EXTRA_URL, url)
                    }
                    startActivity(intent)
                }
                return true
            }
        }
        return super.onUnhandledMessage(command, param)
    }
}
