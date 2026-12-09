package io.github.zyakusen.tsukiyo.player

import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.os.Build
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch

/**
 * Media3 playback service plus the optional system subtitle overlay.
 *
 * The overlay consumes PlayerManager.uiState directly. It never polls a WebView
 * or reparses subtitle files, so background updates use the same LRC clock as
 * the in-app player.
 */
class PlaybackService : MediaSessionService() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var windowManager: WindowManager? = null
    private var overlayContainer: FrameLayout? = null
    private var subtitleView: TextView? = null
    private var overlayParams: WindowManager.LayoutParams? = null
    private var overlayEnabled = false
    private var overlayLocked = true
    private var overlaySizeSp = 24f
    private var dragRawX = 0f
    private var dragRawY = 0f
    private var dragStartX = 0
    private var dragStartY = 0
    private var dragMoved = false

    override fun onCreate() {
        super.onCreate()
        val session = PlayerManager.ensureSession(this)
        addSession(session)
        PlayerManager.restoreQueueAfterServiceCreated(this)
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager

        val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        overlayEnabled = prefs.getBoolean(PREF_ENABLED, false)
        overlayLocked = prefs.getBoolean(PREF_LOCKED, true)
        overlaySizeSp = prefs.getFloat(PREF_SIZE_SP, 24f).coerceIn(16f, 42f)

        if (overlayEnabled && Settings.canDrawOverlays(this)) {
            ensureOverlay()
        }

        serviceScope.launch {
            PlayerManager.uiState.collect { state ->
                if (overlayEnabled) {
                    if (overlayContainer == null && Settings.canDrawOverlays(this@PlaybackService)) {
                        ensureOverlay()
                    }
                    updateSubtitle(state.currentSubtitle)
                }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_OVERLAY_SHOW -> {
                overlayEnabled = true
                saveOverlayPrefs()
                if (Settings.canDrawOverlays(this)) {
                    ensureOverlay()
                    updateSubtitle(PlayerManager.uiState.value.currentSubtitle)
                }
            }
            ACTION_OVERLAY_HIDE -> {
                overlayEnabled = false
                saveOverlayPrefs()
                removeOverlay()
            }
            ACTION_OVERLAY_LOCK -> {
                overlayLocked = true
                saveOverlayPrefs()
                applyOverlayInteractionMode()
            }
            ACTION_OVERLAY_UNLOCK -> {
                overlayLocked = false
                saveOverlayPrefs()
                if (overlayContainer == null && overlayEnabled && Settings.canDrawOverlays(this)) {
                    ensureOverlay()
                    updateSubtitle(PlayerManager.uiState.value.currentSubtitle)
                }
                applyOverlayInteractionMode()
            }
            ACTION_OVERLAY_SIZE -> {
                overlaySizeSp = (intent.getFloatExtra(EXTRA_SIZE_SP, overlaySizeSp)).coerceIn(16f, 42f)
                saveOverlayPrefs()
                subtitleView?.textSize = overlaySizeSp
            }
        }
        return super.onStartCommand(intent, flags, startId)
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? {
        return PlayerManager.mediaSession
    }

    private fun ensureOverlay() {
        if (overlayContainer != null || !Settings.canDrawOverlays(this)) return
        val wm = windowManager ?: return

        // Keep the window itself anchored at the horizontal center of the screen.
        // Its width may follow the subtitle text, but its center axis stays fixed.
        val label = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = overlaySizeSp
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            gravity = Gravity.CENTER
            textAlignment = View.TEXT_ALIGNMENT_CENTER
            setShadowLayer(dp(3).toFloat(), 0f, dp(1).toFloat(), Color.BLACK)
            maxWidth = (resources.displayMetrics.widthPixels - dp(32)).coerceAtLeast(dp(120))
            includeFontPadding = true
            setBackgroundColor(Color.TRANSPARENT)
            isClickable = false
            isFocusable = false
        }
        val container = FrameLayout(this).apply {
            setBackgroundColor(Color.TRANSPARENT)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            clipChildren = false
            clipToPadding = false
            isClickable = true
            addView(
                label,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    Gravity.CENTER
                )
            )
        }

        @Suppress("DEPRECATION")
        val windowType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            WindowManager.LayoutParams.TYPE_PHONE
        }
        val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            windowType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            // x is now an offset from the screen's horizontal center; y remains
            // an offset from the top edge. This keeps short and long lines centered
            // on the same axis while preserving user-adjustable horizontal position.
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            x = prefs.getInt(PREF_X, 0)
            y = prefs.getInt(PREF_Y, dp(180)).coerceAtLeast(0)
        }

        overlayContainer = container
        subtitleView = label
        overlayParams = params
        installDragHandler(container, params)
        runCatching { wm.addView(container, params) }.onSuccess {
            applyOverlayInteractionMode()
        }.onFailure {
            overlayContainer = null
            subtitleView = null
            overlayParams = null
            android.util.Log.e(TAG, "Unable to add subtitle overlay", it)
        }
    }

    private fun installDragHandler(container: FrameLayout, params: WindowManager.LayoutParams) {
        container.setOnTouchListener { view, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    dragRawX = event.rawX
                    dragRawY = event.rawY
                    dragStartX = params.x
                    dragStartY = params.y
                    dragMoved = false
                    android.util.Log.d(TAG, "Drag touch received; unlocked=true")
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - dragRawX).toInt()
                    val dy = (event.rawY - dragRawY).toInt()
                    if (dx != 0 || dy != 0) dragMoved = true

                    val display = resources.displayMetrics
                    val halfWidth = display.widthPixels / 2
                    val maxOffset = (halfWidth - view.width / 2).coerceAtLeast(0)
                    params.x = (dragStartX + dx).coerceIn(-maxOffset, maxOffset)
                    val maxY = (display.heightPixels - view.height).coerceAtLeast(0)
                    params.y = (dragStartY + dy).coerceIn(0, maxY)

                    runCatching {
                        windowManager?.updateViewLayout(container, params)
                    }.onFailure {
                        android.util.Log.e(TAG, "Overlay drag update failed x=${params.x} y=${params.y}", it)
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit()
                        .putInt(PREF_X, params.x)
                        .putInt(PREF_Y, params.y)
                        .apply()
                    android.util.Log.d(
                        TAG,
                        "Drag finished moved=$dragMoved x=${params.x} y=${params.y}"
                    )
                    true
                }
                else -> true
            }
        }
    }

    private fun updateSubtitle(text: String?) {
        val label = subtitleView ?: return
        val next = text.orEmpty()
        if (label.text.toString() != next) label.text = next
        val visibility = if (next.isBlank()) View.INVISIBLE else View.VISIBLE
        label.visibility = visibility
        overlayContainer?.visibility = visibility
    }

    private fun applyOverlayInteractionMode() {
        val container = overlayContainer ?: return
        val params = overlayParams ?: return
        // FLAG_NOT_FOCUSABLE already implies NOT_TOUCH_MODAL. In unlocked mode
        // deliberately do NOT set NOT_TOUCHABLE: that flag prevents all touch input.
        params.flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
        if (overlayLocked) {
            params.flags = params.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
            // Android 12+ permits pass-through only when the obscuring overlay
            // is sufficiently transparent (and no additional overlay stacks above it).
            params.alpha = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) 0.79f else 1f
            container.setOnTouchListener(null)
            container.isClickable = false
        } else {
            params.alpha = 1f
            container.isClickable = true
            installDragHandler(container, params)
        }
        runCatching { windowManager?.updateViewLayout(container, params) }.onFailure {
            android.util.Log.e(TAG, "Unable to update overlay interaction mode locked=$overlayLocked", it)
        }
        android.util.Log.d(TAG, "Overlay interaction mode locked=$overlayLocked flags=${params.flags} alpha=${params.alpha}")
    }

    private fun removeOverlay() {
        val container = overlayContainer ?: return
        runCatching { windowManager?.removeView(container) }
        overlayContainer = null
        subtitleView = null
        overlayParams = null
    }

    private fun saveOverlayPrefs() {
        getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit()
            .putBoolean(PREF_ENABLED, overlayEnabled)
            .putBoolean(PREF_LOCKED, overlayLocked)
            .putFloat(PREF_SIZE_SP, overlaySizeSp)
            .apply()
    }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()

    override fun onDestroy() {
        removeOverlay()
        serviceScope.cancel()
        PlayerManager.release(this)
        super.onDestroy()
    }

    companion object {
        const val PREFS_NAME = "tsukiyo_subtitle_overlay"
        const val PREF_ENABLED = "enabled"
        const val PREF_LOCKED = "locked"
        const val PREF_SIZE_SP = "size_sp"
        const val PREF_X = "x"
        const val PREF_Y = "y"
        const val EXTRA_SIZE_SP = "extra_size_sp"

        const val ACTION_OVERLAY_SHOW = "io.github.zyakusen.tsukiyo.action.OVERLAY_SHOW"
        const val ACTION_OVERLAY_HIDE = "io.github.zyakusen.tsukiyo.action.OVERLAY_HIDE"
        const val ACTION_OVERLAY_LOCK = "io.github.zyakusen.tsukiyo.action.OVERLAY_LOCK"
        const val ACTION_OVERLAY_UNLOCK = "io.github.zyakusen.tsukiyo.action.OVERLAY_UNLOCK"
        const val ACTION_OVERLAY_SIZE = "io.github.zyakusen.tsukiyo.action.OVERLAY_SIZE"

        private const val TAG = "TsukiyoOverlay"
    }
}
