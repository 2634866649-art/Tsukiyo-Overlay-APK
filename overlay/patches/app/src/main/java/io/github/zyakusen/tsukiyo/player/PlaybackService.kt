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
    private var subtitleView: TextView? = null
    private var overlayParams: WindowManager.LayoutParams? = null
    private var overlayEnabled = false
    private var overlayLocked = true
    private var overlaySizeSp = 24f
    private var dragRawX = 0f
    private var dragRawY = 0f
    private var dragStartX = 0
    private var dragStartY = 0

    override fun onCreate() {
        super.onCreate()
        val session = PlayerManager.ensureSession(this)
        addSession(session)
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
                    if (subtitleView == null && Settings.canDrawOverlays(this@PlaybackService)) {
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
        if (subtitleView != null || !Settings.canDrawOverlays(this)) return
        val wm = windowManager ?: return
        val view = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = overlaySizeSp
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(5), dp(12), dp(5))
            setShadowLayer(dp(3).toFloat(), 0f, dp(1).toFloat(), Color.BLACK)
            maxWidth = (resources.displayMetrics.widthPixels - dp(32)).coerceAtLeast(dp(120))
            includeFontPadding = true
            setBackgroundColor(Color.TRANSPARENT)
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
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            x = prefs.getInt(PREF_X, 0)
            y = prefs.getInt(PREF_Y, dp(180)).coerceAtLeast(0)
        }
        subtitleView = view
        overlayParams = params
        applyOverlayInteractionMode()
        runCatching { wm.addView(view, params) }.onFailure {
            subtitleView = null
            overlayParams = null
            android.util.Log.e(TAG, "Unable to add subtitle overlay", it)
        }
    }

    private fun updateSubtitle(text: String?) {
        val view = subtitleView ?: return
        val next = text.orEmpty()
        if (view.text.toString() != next) view.text = next
        view.visibility = if (next.isBlank()) View.INVISIBLE else View.VISIBLE
    }

    private fun applyOverlayInteractionMode() {
        val view = subtitleView ?: return
        val params = overlayParams ?: return
        params.flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
        if (overlayLocked) {
            // Android 12+ blocks pass-through from fully opaque untrusted overlays.
            // A single overlay below the platform's 0.8 obscuring-opacity threshold
            // allows touch-through while keeping the text legible.
            params.flags = params.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
            params.alpha = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) 0.79f else 1f
            view.setOnTouchListener(null)
            view.isClickable = false
        } else {
            params.flags = params.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
            params.alpha = 1f
            view.isClickable = true
            view.setOnTouchListener { _, event ->
                when (event.action) {
                    MotionEvent.ACTION_DOWN -> {
                        dragRawX = event.rawX
                        dragRawY = event.rawY
                        dragStartX = params.x
                        dragStartY = params.y
                        true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val maxX = (resources.displayMetrics.widthPixels - view.width).coerceAtLeast(0)
                        val maxY = (resources.displayMetrics.heightPixels - view.height).coerceAtLeast(0)
                        params.x = (dragStartX + (event.rawX - dragRawX).toInt()).coerceIn(-maxX / 2, maxX / 2)
                        params.y = (dragStartY + (event.rawY - dragRawY).toInt()).coerceIn(0, maxY)
                        runCatching { windowManager?.updateViewLayout(view, params) }
                        true
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit()
                            .putInt(PREF_X, params.x)
                            .putInt(PREF_Y, params.y)
                            .apply()
                        true
                    }
                    else -> true
                }
            }
        }
        runCatching { windowManager?.updateViewLayout(view, params) }
    }

    private fun removeOverlay() {
        val view = subtitleView ?: return
        runCatching { windowManager?.removeView(view) }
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
