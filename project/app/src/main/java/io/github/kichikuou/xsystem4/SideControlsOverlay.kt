package io.github.kichikuou.xsystem4

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.RelativeLayout
import android.widget.TextView
import android.widget.Toast
import org.libsdl.app.SDLActivity
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Non-overlapping pillarbox side-bar & portrait bottom-dock controls for xsystem4+.
 *
 * Strictly positioned inside black bars via [SideControlsLayoutMath] (0 px overlap with the
 * active 4:3 game viewport) and intercepts every touch event so controls never fall through
 * to SDLSurface as synthetic right-clicks.
 */
class SideControlsOverlay(
    private val activity: Activity,
    private val gameId: String,
    private val prefs: GameControlPrefs,
    private val driveSyncSignedIn: Boolean = false,
    private var logicalW: Int,
    private var logicalH: Int,
    private val onPortraitTopAlignChanged: (Boolean) -> Unit,
    private val onSyncNowRequested: (() -> Unit)? = null
) : FrameLayout(activity) {

    private val density = resources.displayMetrics.density

    private var preset: ControlPreset = prefs.getPreset(gameId)
    private var portraitTopAlign: Boolean = prefs.isPortraitTopAlign(gameId)
    private var opacityPercent: Int = prefs.getOpacityPercent(gameId)
    private var hapticsEnabled: Boolean = prefs.isHapticsEnabled(gameId)
    private var sharpFontEnabled: Boolean = prefs.isSharpFontEnabled(gameId)

    private var skipLatched: Boolean = false
    private val heldKeys = mutableSetOf<Int>()
    private var rmbHeld: Boolean = false
    private val activeStrafeDirs = mutableSetOf<Boolean>()
    private val holdResetters = mutableListOf<() -> Unit>()

    private var lastLayout: SideBarLayout? = null
    private var lastPortraitRestoreHost: RectPx = RectPx.EMPTY

    private val leftPanel: LinearLayout
    private val rightPanel: LinearLayout
    private val hiddenRestoreChip: TextView
    private val portraitDock: LinearLayout

    private lateinit var presetChip: TextView
    private lateinit var dungeonShortcutBlock: View
    private lateinit var cancelButton: TextView
    private lateinit var skipButtonLandscape: TextView
    private lateinit var skipButtonPortrait: TextView
    private lateinit var portraitTopToggleButton: TextView
    private lateinit var portraitPresetButton: TextView

    init {
        isClickable = false
        isFocusable = false
        clipChildren = false
        clipToPadding = false

        leftPanel = buildLeftPanel()
        rightPanel = buildRightPanel()
        hiddenRestoreChip = buildHiddenRestoreChip()
        portraitDock = buildPortraitDock()

        addView(leftPanel)
        addView(rightPanel)
        addView(hiddenRestoreChip)
        addView(portraitDock)

        applyPresetVisibility()
        applyOpacity()
    }

    fun attachTo(parent: ViewGroup) {
        val lp = RelativeLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        )
        parent.addView(this, lp)
    }

    fun updateGeometry(
        surfaceW: Int,
        surfaceH: Int,
        safeLeft: Int,
        safeTop: Int,
        safeRight: Int,
        safeBottom: Int,
        nativeMetrics: ViewportMetrics? = null
    ) {
        if (nativeMetrics != null) {
            logicalW = nativeMetrics.logicalW
            logicalH = nativeMetrics.logicalH
        }
        val dockHeightPx = dp(52)
        val layout = SideControlsLayoutMath.computeLayout(
            surfaceW = surfaceW,
            surfaceH = surfaceH,
            logicalW = logicalW,
            logicalH = logicalH,
            portraitTopAlign = portraitTopAlign,
            safeLeft = safeLeft,
            safeTop = safeTop,
            safeRight = safeRight,
            safeBottom = safeBottom,
            portraitBottomDockHeightPx = dockHeightPx
        )
        lastLayout = layout

        when (layout.orientation) {
            LayoutOrientation.LANDSCAPE_PILLARBOX -> {
                positionView(leftPanel, layout.leftBar)
                positionView(rightPanel, layout.rightBar)
                positionRestoreChip(layout.rightBar)
                portraitDock.visibility = View.GONE
                applyPresetVisibility()
            }
            LayoutOrientation.PORTRAIT_LETTERBOX -> {
                leftPanel.visibility = View.GONE
                rightPanel.visibility = View.GONE
                lastPortraitRestoreHost = SideControlsLayoutMath.computePortraitRestoreChipHostRect(
                    surfaceW = surfaceW,
                    surfaceH = surfaceH,
                    layout = layout,
                    safeLeft = safeLeft,
                    safeTop = safeTop,
                    safeRight = safeRight,
                    safeBottom = safeBottom
                )
                if (!layout.bottomBar.isEmpty) {
                    positionView(portraitDock, layout.bottomBar)
                }
                if (!lastPortraitRestoreHost.isEmpty) {
                    positionRestoreChip(lastPortraitRestoreHost)
                }
                applyPresetVisibility()
            }
            LayoutOrientation.EXACT_FIT -> {
                leftPanel.visibility = View.GONE
                rightPanel.visibility = View.GONE
                hiddenRestoreChip.visibility = View.GONE
                portraitDock.visibility = View.GONE
            }
        }
    }

    private fun syncQueuedMessage(): String =
        if (driveSyncSignedIn) {
            "Google Drive save sync queued"
        } else {
            "Google Drive not connected — sign in from Launcher"
        }

    fun releaseAllInputs() {
        holdResetters.forEach { it() }
        val keysCopy = heldKeys.toList()
        heldKeys.clear()
        for (keyCode in keysCopy) {
            SDLActivity.onNativeKeyUp(keyCode)
        }
        if (rmbHeld) {
            rmbHeld = false
            XSystem4Native.sendRightClick(false)
        }
        if (activeStrafeDirs.isNotEmpty()) {
            activeStrafeDirs.clear()
            XSystem4Native.sendLogicalClick(0, 0, false)
        }
        if (skipLatched) {
            setSkipLatched(false)
        }
    }

    private fun positionView(view: View, rect: RectPx) {
        val lp = (view.layoutParams as? FrameLayout.LayoutParams)
            ?: FrameLayout.LayoutParams(rect.width, rect.height)
        lp.width = rect.width
        lp.height = rect.height
        lp.leftMargin = rect.left
        lp.topMargin = rect.top
        lp.gravity = Gravity.TOP or Gravity.START
        view.layoutParams = lp
    }

    private fun positionRestoreChip(hostRect: RectPx) {
        val chipW = min(dp(44), max(dp(32), hostRect.width - dp(8)))
        val chipH = dp(34)
        val lp = (hiddenRestoreChip.layoutParams as? FrameLayout.LayoutParams)
            ?: FrameLayout.LayoutParams(chipW, chipH)
        lp.width = chipW
        lp.height = chipH
        lp.leftMargin = max(hostRect.left, hostRect.right - chipW - dp(6))
        lp.topMargin = hostRect.top + dp(6)
        lp.gravity = Gravity.TOP or Gravity.START
        hiddenRestoreChip.layoutParams = lp
    }

    private fun buildLeftPanel(): LinearLayout {
        val panel = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            setPadding(dp(6), dp(8), dp(6), dp(14))
            // Consume misses/gaps inside the visible side bar so they never fire SDLSurface right-click.
            setOnTouchListener { _, _ -> true }
        }

        // Shoulder strafe row: << and >>
        val strafeRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        val strafeLeft = makeHoldButton("<<", textSizeSp = 13f, heightDp = 36) { pressed ->
            sendStrafe(strafeLeft = true, pressed = pressed)
        }
        val strafeRight = makeHoldButton(">>", textSizeSp = 13f, heightDp = 36) { pressed ->
            sendStrafe(strafeLeft = false, pressed = pressed)
        }
        strafeRow.addView(strafeLeft, weightedParams(weight = 1f, rightMarginDp = 6))
        strafeRow.addView(strafeRight, weightedParams(weight = 1f))
        panel.addView(strafeRow, rowParams(bottomMarginDp = 12))

        // D-pad top: Up
        val upRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        val upBtn = makeKeyButton("▲", KeyEvent.KEYCODE_DPAD_UP, textSizeSp = 16f, heightDp = 50)
        upRow.addView(upBtn, LinearLayout.LayoutParams(dp(56), dp(50)))
        panel.addView(upRow, rowParams(bottomMarginDp = 6))

        // D-pad middle: Left + Right
        val midRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        val leftBtn = makeKeyButton("◀", KeyEvent.KEYCODE_DPAD_LEFT, textSizeSp = 16f, heightDp = 50)
        val rightBtn = makeKeyButton("▶", KeyEvent.KEYCODE_DPAD_RIGHT, textSizeSp = 16f, heightDp = 50)
        midRow.addView(leftBtn, weightedParams(weight = 1f, rightMarginDp = 16))
        midRow.addView(rightBtn, weightedParams(weight = 1f))
        panel.addView(midRow, rowParams(bottomMarginDp = 6))

        // D-pad bottom: Down
        val downRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        val downBtn = makeKeyButton("▼", KeyEvent.KEYCODE_DPAD_DOWN, textSizeSp = 16f, heightDp = 50)
        downRow.addView(downBtn, LinearLayout.LayoutParams(dp(56), dp(50)))
        panel.addView(downRow, rowParams(bottomMarginDp = 4))

        return panel
    }

    private fun buildRightPanel(): LinearLayout {
        val panel = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            setPadding(dp(6), dp(8), dp(6), dp(12))
            setOnTouchListener { _, _ -> true }
        }

        // Top utility bar: Preset chip + optional Sync icon + Settings gear
        val topRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        presetChip = makeTapButton(preset.shortLabel, textSizeSp = 11f, heightDp = 32) {
            cyclePreset()
        }
        val gearBtn = makeTapButton("⚙", textSizeSp = 13f, heightDp = 32) {
            openSettingsDialog()
        }
        topRow.addView(presetChip, weightedParams(weight = 1.3f, rightMarginDp = 4))
        if (onSyncNowRequested != null) {
            val syncBtn = makeTapButton("☁", textSizeSp = 12f, heightDp = 32) {
                onSyncNowRequested.invoke()
                Toast.makeText(activity, syncQueuedMessage(), Toast.LENGTH_SHORT).show()
            }
            topRow.addView(syncBtn, weightedParams(weight = 0.9f, rightMarginDp = 4))
        }
        topRow.addView(gearBtn, weightedParams(weight = 0.9f))
        panel.addView(topRow, rowParams(bottomMarginDp = 10))

        // Rance VI dungeon shortcut block: C (Camp), N (Mission), M (Search), D (Escape)
        val shortcutContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }
        val scRow1 = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        scRow1.addView(
            makeKeyButton("C", KeyEvent.KEYCODE_C, textSizeSp = 12f, heightDp = 34),
            weightedParams(1f, rightMarginDp = 5)
        )
        scRow1.addView(
            makeKeyButton("N", KeyEvent.KEYCODE_N, textSizeSp = 12f, heightDp = 34),
            weightedParams(1f)
        )
        val scRow2 = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        scRow2.addView(
            makeKeyButton("M", KeyEvent.KEYCODE_M, textSizeSp = 12f, heightDp = 34),
            weightedParams(1f, rightMarginDp = 5)
        )
        scRow2.addView(
            makeKeyButton("D", KeyEvent.KEYCODE_D, textSizeSp = 12f, heightDp = 34),
            weightedParams(1f)
        )
        shortcutContainer.addView(scRow1, rowParams(bottomMarginDp = 5))
        shortcutContainer.addView(scRow2, rowParams(bottomMarginDp = 8))
        dungeonShortcutBlock = shortcutContainer
        panel.addView(shortcutContainer, rowParams())

        // Flexible spacer pushes Log/Skip + Thumb cluster toward natural thumb zone
        panel.addView(View(context), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        // Backlog wheel + Skip latch
        val logRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        logRow.addView(
            makeTapButton("Log▲", textSizeSp = 11f, heightDp = 34) { XSystem4Native.sendMouseWheel(1) },
            weightedParams(1f, rightMarginDp = 5)
        )
        logRow.addView(
            makeTapButton("Log▼", textSizeSp = 11f, heightDp = 34) { XSystem4Native.sendMouseWheel(-1) },
            weightedParams(1f)
        )
        panel.addView(logRow, rowParams(bottomMarginDp = 6))

        skipButtonLandscape = makeTapButton("SKIP", textSizeSp = 12f, heightDp = 36) {
            setSkipLatched(!skipLatched)
        }
        panel.addView(skipButtonLandscape, rowParams(bottomMarginDp = 10))

        // Secondary action row: Cancel (Space) + RMB
        val secondaryRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        cancelButton = makeKeyButton("ESC", KeyEvent.KEYCODE_SPACE, textSizeSp = 11f, heightDp = 38)
        val rmbBtn = makeHoldButton("RMB", textSizeSp = 11f, heightDp = 38) { pressed ->
            rmbHeld = pressed
            XSystem4Native.sendRightClick(pressed)
        }
        secondaryRow.addView(cancelButton, weightedParams(1f, rightMarginDp = 5))
        secondaryRow.addView(rmbBtn, weightedParams(1f))
        panel.addView(secondaryRow, rowParams(bottomMarginDp = 6))

        // Primary thumb button: OK (Enter)
        val okBtn = makeKeyButton("OK", KeyEvent.KEYCODE_ENTER, textSizeSp = 14f, heightDp = 46)
        panel.addView(okBtn, rowParams())

        return panel
    }

    private fun buildHiddenRestoreChip(): TextView =
        makeTapButton("🎮", textSizeSp = 13f, heightDp = 34) {
            setPreset(ControlPreset.DUNGEON)
        }

    private fun buildPortraitDock(): LinearLayout {
        val dock = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(4), dp(8), dp(4))
            setOnTouchListener { _, _ -> true }
        }
        portraitPresetButton = makeTapButton(preset.shortLabel, textSizeSp = 11f, heightDp = 38) {
            cyclePreset()
        }
        portraitTopToggleButton = makeTapButton(if (portraitTopAlign) "Top✓" else "Top", textSizeSp = 11f, heightDp = 38) {
            togglePortraitTopAlign()
        }
        val logUp = makeTapButton("▲Log", textSizeSp = 11f, heightDp = 38) { XSystem4Native.sendMouseWheel(1) }
        val logDown = makeTapButton("▼Log", textSizeSp = 11f, heightDp = 38) { XSystem4Native.sendMouseWheel(-1) }
        skipButtonPortrait = makeTapButton("SKIP", textSizeSp = 11f, heightDp = 38) {
            setSkipLatched(!skipLatched)
        }
        val rmb = makeHoldButton("RMB", textSizeSp = 11f, heightDp = 38) { pressed ->
            rmbHeld = pressed
            XSystem4Native.sendRightClick(pressed)
        }
        val ok = makeKeyButton("OK", KeyEvent.KEYCODE_ENTER, textSizeSp = 12f, heightDp = 38)

        dock.addView(portraitPresetButton, weightedParams(1f, rightMarginDp = 4))
        dock.addView(portraitTopToggleButton, weightedParams(1f, rightMarginDp = 4))
        dock.addView(logUp, weightedParams(1f, rightMarginDp = 4))
        dock.addView(logDown, weightedParams(1f, rightMarginDp = 4))
        dock.addView(skipButtonPortrait, weightedParams(1f, rightMarginDp = 4))
        dock.addView(rmb, weightedParams(1f, rightMarginDp = 4))
        dock.addView(ok, weightedParams(1.1f))
        return dock
    }

    private fun cyclePreset() {
        setPreset(preset.next())
    }

    private fun setPreset(newPreset: ControlPreset) {
        releaseAllInputs()
        preset = newPreset
        prefs.setPreset(gameId, newPreset)
        presetChip.text = newPreset.shortLabel
        portraitPresetButton.text = newPreset.shortLabel
        applyPresetVisibility()
    }

    private fun togglePortraitTopAlign() {
        portraitTopAlign = !portraitTopAlign
        prefs.setPortraitTopAlign(gameId, portraitTopAlign)
        portraitTopToggleButton.text = if (portraitTopAlign) "Top✓" else "Top"
        styleButton(portraitTopToggleButton, pressed = false, active = portraitTopAlign)
        onPortraitTopAlignChanged(portraitTopAlign)
    }

    private fun setSkipLatched(enabled: Boolean) {
        skipLatched = enabled
        XSystem4Native.setSkipToggle(enabled)
        styleButton(skipButtonLandscape, pressed = false, active = enabled)
        styleButton(skipButtonPortrait, pressed = false, active = enabled)
    }

    private fun sendStrafe(strafeLeft: Boolean, pressed: Boolean) {
        if (pressed) {
            activeStrafeDirs.add(strafeLeft)
            val (lx, ly) = SideControlsLayoutMath.computeStrafeLogicalCoords(logicalW, logicalH, strafeLeft)
            XSystem4Native.sendLogicalClick(lx, ly, true)
        } else {
            activeStrafeDirs.remove(strafeLeft)
            val remaining = activeStrafeDirs.firstOrNull()
            if (remaining != null) {
                val (lx, ly) = SideControlsLayoutMath.computeStrafeLogicalCoords(logicalW, logicalH, remaining)
                XSystem4Native.sendLogicalClick(lx, ly, true)
            } else {
                XSystem4Native.sendLogicalClick(0, 0, false)
            }
        }
    }

    private fun applyPresetVisibility() {
        val orientation = lastLayout?.orientation ?: LayoutOrientation.LANDSCAPE_PILLARBOX
        if (orientation == LayoutOrientation.PORTRAIT_LETTERBOX) {
            leftPanel.visibility = View.GONE
            rightPanel.visibility = View.GONE
            val hasBottomBar = !(lastLayout?.bottomBar?.isEmpty ?: true)
            val hasRestoreHost = !lastPortraitRestoreHost.isEmpty
            portraitDock.visibility = if (preset == ControlPreset.HIDDEN || !hasBottomBar) View.GONE else View.VISIBLE
            hiddenRestoreChip.visibility = if (preset == ControlPreset.HIDDEN && hasRestoreHost) View.VISIBLE else View.GONE
            applyOpacity()
            return
        }
        if (orientation == LayoutOrientation.EXACT_FIT) {
            leftPanel.visibility = View.GONE
            rightPanel.visibility = View.GONE
            hiddenRestoreChip.visibility = View.GONE
            portraitDock.visibility = View.GONE
            return
        }

        val leftHasSpace = !(lastLayout?.leftBar?.isEmpty ?: false)
        val rightHasSpace = !(lastLayout?.rightBar?.isEmpty ?: false)
        when (preset) {
            ControlPreset.DUNGEON -> {
                leftPanel.visibility = if (leftHasSpace) View.VISIBLE else View.GONE
                rightPanel.visibility = if (rightHasSpace) View.VISIBLE else View.GONE
                dungeonShortcutBlock.visibility = View.VISIBLE
                cancelButton.visibility = View.VISIBLE
                hiddenRestoreChip.visibility = View.GONE
            }
            ControlPreset.VN -> {
                // Keep left pillarbox completely open for GeneralOCR-Android's floating pill.
                leftPanel.visibility = View.GONE
                rightPanel.visibility = if (rightHasSpace) View.VISIBLE else View.GONE
                dungeonShortcutBlock.visibility = View.GONE
                cancelButton.visibility = View.GONE
                hiddenRestoreChip.visibility = View.GONE
            }
            ControlPreset.HIDDEN -> {
                leftPanel.visibility = View.GONE
                rightPanel.visibility = View.GONE
                hiddenRestoreChip.visibility = if (rightHasSpace) View.VISIBLE else View.GONE
            }
        }
        applyOpacity()
    }

    private fun applyOpacity() {
        val alpha = opacityPercent / 100f
        leftPanel.alpha = alpha
        rightPanel.alpha = if (preset == ControlPreset.VN) max(0.20f, alpha * 0.75f) else alpha
        portraitDock.alpha = alpha
        hiddenRestoreChip.alpha = max(0.25f, alpha * 0.7f)
    }

    private fun openSettingsDialog() {
        val actions = mutableListOf<Pair<String, () -> Unit>>(
            "Preset: ${preset.name} (tap to cycle)" to { cyclePreset() },
            "Portrait Top-Align: ${if (portraitTopAlign) "ON" else "OFF"}" to { togglePortraitTopAlign() },
            "Opacity: $opacityPercent% (tap to cycle)" to {
                val nextOpacity = when {
                    opacityPercent < 30 -> 40
                    opacityPercent < 50 -> 60
                    opacityPercent < 70 -> 75
                    else -> 25
                }
                opacityPercent = SideControlsLayoutMath.clampOpacity(nextOpacity)
                prefs.setOpacityPercent(gameId, opacityPercent)
                applyOpacity()
            },
            "Haptic Feedback: ${if (hapticsEnabled) "ON" else "OFF"}" to {
                hapticsEnabled = !hapticsEnabled
                prefs.setHapticsEnabled(gameId, hapticsEnabled)
            },
            "Sharp Japanese Font (next launch): ${if (sharpFontEnabled) "ON" else "OFF"}" to {
                sharpFontEnabled = !sharpFontEnabled
                prefs.setSharpFontEnabled(gameId, sharpFontEnabled)
                Toast.makeText(
                    activity,
                    "Sharp Japanese font ${if (sharpFontEnabled) "enabled" else "disabled"} (applies on next game launch)",
                    Toast.LENGTH_SHORT
                ).show()
            }
        )
        if (onSyncNowRequested != null) {
            actions.add("☁️ Sync Saves Now (Google Drive)" to {
                onSyncNowRequested.invoke()
                Toast.makeText(activity, syncQueuedMessage(), Toast.LENGTH_SHORT).show()
            })
        }
        AlertDialog.Builder(activity)
            .setTitle("xsystem4+ Controls")
            .setItems(actions.map { it.first }.toTypedArray()) { _, which ->
                actions.getOrNull(which)?.second?.invoke()
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun makeKeyButton(label: String, keyCode: Int, textSizeSp: Float, heightDp: Int): TextView =
        makeHoldButton(label, textSizeSp, heightDp) { pressed ->
            if (pressed) {
                if (heldKeys.add(keyCode)) {
                    SDLActivity.onNativeKeyDown(keyCode)
                }
            } else {
                if (heldKeys.remove(keyCode)) {
                    SDLActivity.onNativeKeyUp(keyCode)
                }
            }
        }

    private fun makeHoldButton(
        label: String,
        textSizeSp: Float,
        heightDp: Int,
        onStateChanged: (Boolean) -> Unit
    ): TextView {
        val tv = createBaseButton(label, textSizeSp, heightDp)
        var down = false
        holdResetters += {
            if (down) {
                down = false
                styleButton(tv, pressed = false, active = false)
            }
        }
        tv.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    if (!down) {
                        down = true
                        triggerHaptic(v)
                        styleButton(tv, pressed = true, active = false)
                        onStateChanged(true)
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (down) {
                        down = false
                        styleButton(tv, pressed = false, active = false)
                        onStateChanged(false)
                    }
                    true
                }
                else -> true
            }
        }
        return tv
    }

    private fun makeTapButton(
        label: String,
        textSizeSp: Float,
        heightDp: Int,
        onTap: () -> Unit
    ): TextView {
        val tv = createBaseButton(label, textSizeSp, heightDp)
        tv.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    triggerHaptic(v)
                    styleButton(tv, pressed = true, active = false)
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val inside = event.x in 0f..v.width.toFloat() && event.y in 0f..v.height.toFloat()
                    styleButton(tv, pressed = inside, active = false)
                    true
                }
                MotionEvent.ACTION_UP -> {
                    val inside = event.x in 0f..v.width.toFloat() && event.y in 0f..v.height.toFloat()
                    styleButton(tv, pressed = false, active = false)
                    if (inside) {
                        onTap()
                    }
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    styleButton(tv, pressed = false, active = false)
                    true
                }
                else -> true
            }
        }
        return tv
    }

    private fun createBaseButton(label: String, textSizeSp: Float, heightDp: Int): TextView =
        TextView(context).apply {
            text = label
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, textSizeSp)
            typeface = Typeface.DEFAULT_BOLD
            minHeight = dp(heightDp)
            isClickable = true
            isFocusable = false
            setPadding(dp(4), dp(2), dp(4), dp(2))
            styleButton(this, pressed = false, active = false)
        }

    private fun styleButton(tv: TextView, pressed: Boolean, active: Boolean) {
        val bg = GradientDrawable().apply {
            cornerRadius = dp(10).toFloat()
            when {
                active -> {
                    setColor(Color.argb(170, 217, 132, 32))
                    setStroke(dp(1), Color.argb(230, 255, 196, 92))
                }
                pressed -> {
                    setColor(Color.argb(92, 255, 255, 255))
                    setStroke(dp(1), Color.argb(210, 255, 255, 255))
                }
                else -> {
                    // OLED-friendly dark translucent outline (subtle dark fill + crisp hairline border)
                    setColor(Color.argb(26, 255, 255, 255))
                    setStroke(dp(1), Color.argb(90, 255, 255, 255))
                }
            }
        }
        tv.background = bg
    }

    private fun triggerHaptic(view: View) {
        if (hapticsEnabled) {
            view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
        }
    }

    private fun dp(value: Int): Int = (value * density).roundToInt()

    private fun rowParams(bottomMarginDp: Int = 0): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply {
            bottomMargin = dp(bottomMarginDp)
        }

    private fun weightedParams(weight: Float, rightMarginDp: Int = 0): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, weight).apply {
            rightMargin = dp(rightMarginDp)
        }
}
