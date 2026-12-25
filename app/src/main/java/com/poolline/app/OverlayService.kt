package com.poolline.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.IntentCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.math.max

class OverlayService : Service() {

    companion object {
        const val ACTION_START = "com.poolline.app.START"
        const val ACTION_STOP = "com.poolline.app.STOP"
        const val ACTION_TOGGLE_CALIBRATION = "com.poolline.app.CALIBRATE"
        const val EXTRA_CODE = "code"
        const val EXTRA_DATA = "data"
        private const val CHANNEL = "poolline"
        val running = MutableStateFlow(false)
        val paused = MutableStateFlow(false)
    }

    private lateinit var settings: Settings
    private lateinit var wm: WindowManager
    private val main = Handler(Looper.getMainLooper())
    private val worker = HandlerThread("poolline-detect").apply { start() }
    private val bg = Handler(worker.looper)

    private val captureLock = Any()
    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    @Volatile private var reader: ImageReader? = null
    private val prevWhitePaths = ArrayDeque<MaskedWhitePath>(2)

    private var screenW = 0
    private var screenH = 0
    private var dpi = 0

    private var lineView: LineView? = null
    private var bubble: LinearLayout? = null
    private var bubbleLp: WindowManager.LayoutParams? = null
    private var pauseBtn: TextView? = null
    private var calibView: CalibrationView? = null
    @Volatile private var calibrating = false
    @Volatile private var active = false

    private val detector = LineDetector()
    private val smoother = Smoother()
    @Volatile private var tableRect = RectF()

    private val prefListener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
        lineView?.postInvalidateOnAnimation()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        settings = Settings(this)
        wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> start(intent)
            ACTION_TOGGLE_CALIBRATION -> if (active) toggleCalibration()
            ACTION_STOP -> stopAll()
            else -> if (!active) stopSelf()
        }
        return START_NOT_STICKY
    }

    // ---------- lifecycle ----------

    private fun start(intent: Intent) {
        if (active) return
        startForegroundCompat()
        val code = intent.getIntExtra(EXTRA_CODE, 0)
        val data = IntentCompat.getParcelableExtra(intent, EXTRA_DATA, Intent::class.java)
        if (data == null) { stopAll(); return }
        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val proj = try { mpm.getMediaProjection(code, data) } catch (_: Throwable) { null }
        if (proj == null) { stopAll(); return }
        projection = proj
        proj.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() { main.post { stopAll() } }
        }, main)

        try {
            updateScreenSize()
            loadTable()
            setupCapture()
            addOverlays()
        } catch (_: Throwable) {
            Toast.makeText(this, "Could not start screen capture overlay", Toast.LENGTH_SHORT).show()
            stopAll()
            return
        }
        settings.sp.registerOnSharedPreferenceChangeListener(prefListener)
        active = true
        running.value = true
        paused.value = false
        bg.post(tick)
    }

    private fun stopAll() {
        active = false
        running.value = false
        paused.value = false
        bg.removeCallbacksAndMessages(null)
        try { settings.sp.unregisterOnSharedPreferenceChangeListener(prefListener) } catch (_: Exception) {}
        removeView(lineView); lineView = null
        removeView(bubble); bubble = null; bubbleLp = null; pauseBtn = null
        calibView?.let { cv ->
            cv.visibility = View.GONE
            removeView(cv)
        }
        calibView = null
        calibrating = false
        synchronized(captureLock) {
            prevWhitePaths.clear()
            try { virtualDisplay?.release() } catch (_: Exception) {}
            virtualDisplay = null
            try { reader?.close() } catch (_: Exception) {}
            reader = null
        }
        try { projection?.stop() } catch (_: Exception) {}
        projection = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        if (active) stopAll()
        worker.quitSafely()
        super.onDestroy()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (!active) return
        main.post {
            try {
                updateScreenSize()
                loadTable()
                setupCapture()
                lineView?.let {
                    try { wm.updateViewLayout(it, lineParams()) } catch (_: Exception) {}
                }
                calibView?.let { cv ->
                    cv.visibility = View.GONE
                    removeView(cv)
                    calibView = null
                    calibrating = false
                }
                val b = bubble
                val blp = bubbleLp
                if (b != null && blp != null) clampAndUpdateBubble(b, blp)
                synchronized(captureLock) { prevWhitePaths.clear() }
                smoother.reset()
                lineView?.detection = null
            } catch (_: Throwable) {
                smoother.reset()
                lineView?.detection = null
            }
        }
    }

    private fun startForegroundCompat() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "PoolLine", NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        val stop = PendingIntent.getService(
            this, 1, Intent(this, OverlayService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE
        )
        val n = Notification.Builder(this, CHANNEL)
            .setContentTitle("PoolLine is running")
            .setContentText("Multi-cushion aim prediction active")
            .setSmallIcon(android.R.drawable.ic_menu_compass)
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(null, "Stop", stop).build())
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else startForeground(1, n)
    }

    // ---------- geometry / capture ----------

    @Suppress("DEPRECATION")
    private fun updateScreenSize() {
        val dm = DisplayMetrics()
        val display = (getSystemService(Context.DISPLAY_SERVICE) as DisplayManager)
            .getDisplay(android.view.Display.DEFAULT_DISPLAY)
        display.getRealMetrics(dm)
        screenW = dm.widthPixels
        screenH = dm.heightPixels
        dpi = dm.densityDpi
    }

    private fun loadTable() {
        val loaded = settings.loadRect(screenW, screenH)
            ?: RectF(screenW * 0.08f, screenH * 0.15f, screenW * 0.92f, screenH * 0.85f)
        tableRect = RectF(loaded)
        lineView?.table = RectF(loaded)
    }

    private fun setupCapture() {
        synchronized(captureLock) {
            val old = reader
            val r = ImageReader.newInstance(screenW, screenH, PixelFormat.RGBA_8888, 2)
            val vd = virtualDisplay
            if (vd == null) {
                virtualDisplay = projection?.createVirtualDisplay(
                    "PoolLine", screenW, screenH, dpi,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, r.surface, null, null
                )
            } else {
                vd.resize(screenW, screenH, dpi)
                vd.surface = r.surface
            }
            reader = r
            try { old?.close() } catch (_: Exception) {}
        }
    }

    // ---------- detection loop (background thread only) ----------

    private val tick = object : Runnable {
        override fun run() {
            if (!active) return
            val t0 = System.currentTimeMillis()
            try {
                if (calibrating || paused.value) {
                    synchronized(captureLock) { prevWhitePaths.clear() }
                    smoother.reset()
                    main.post { lineView?.detection = null }
                } else {
                    detectOnce()
                }
            } catch (_: Throwable) {
                // Keep detection loop alive and prevent app crashes on capture errors
                synchronized(captureLock) { prevWhitePaths.clear() }
                smoother.reset()
                main.post { lineView?.detection = null }
            }
            val period = 1000L / settings.fps.coerceIn(1, 15)
            if (active) bg.postDelayed(this, max(20L, period - (System.currentTimeMillis() - t0)))
        }
    }

    /** Runs strictly on the background HandlerThread. */
    private fun detectOnce() {
        val rect = RectF(tableRect)
        val maskCueWhite = settings.showCuePath && settings.isCueWhite
        val masked: List<MaskedWhitePath>
        val det: Detection?

        synchronized(captureLock) {
            if (!maskCueWhite) prevWhitePaths.clear()
            masked = if (maskCueWhite) prevWhitePaths.toList() else emptyList()
            val image = reader?.acquireLatestImage() ?: return // unchanged screen: keep current result
            det = try {
                val plane = image.planes[0]
                detector.detect(
                    plane.buffer, plane.rowStride, plane.pixelStride,
                    image.width, image.height, rect, settings.whiteThreshold, masked
                )
            } finally {
                image.close()
            }
        }

        val smooth = smoother.update(det)
        if (maskCueWhite && smooth?.cue != null) {
            val dp = resources.displayMetrics.density
            val trace = BounceTracer.trace(
                smooth.cx, smooth.cy, smooth.cue.dx, smooth.cue.dy,
                rect.left, rect.top, rect.right, rect.bottom, settings.maxBounces
            )
            val mp = MaskedWhitePath(
                trace,
                smooth.cue.startPx + 2.5f * dp,
                settings.thickness * dp * 0.6f + 4f * dp
            )
            synchronized(captureLock) {
                if (prevWhitePaths.size >= 2) prevWhitePaths.removeFirst()
                prevWhitePaths.addLast(mp)
            }
        } else if (!maskCueWhite || smooth == null) {
            synchronized(captureLock) { prevWhitePaths.clear() }
        }
        main.post { lineView?.detection = smooth }
    }

    // ---------- overlay windows ----------

    private fun overlayType() = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY

    /** Line overlay window: ALWAYS NOT_TOUCHABLE | NOT_FOCUSABLE | LAYOUT_IN_SCREEN. */
    private fun lineParams() = fullScreenParams(
        WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
    )

    /** Calibration window (touchable) - only ever attached while calibration is open. */
    private fun calibrationParams() = fullScreenParams(
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
    )

    private fun fullScreenParams(flags: Int): WindowManager.LayoutParams =
        WindowManager.LayoutParams(screenW, screenH, overlayType(), flags, PixelFormat.TRANSLUCENT).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 0; y = 0
            if (Build.VERSION.SDK_INT >= 28) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }

    private fun addOverlays() {
        val lv = LineView(this, settings).also { it.table = RectF(tableRect) }
        lineView = lv
        wm.addView(lv, lineParams())
        addBubble()
    }

    private fun clampAndUpdateBubble(root: View, lp: WindowManager.LayoutParams) {
        val spec = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        root.measure(spec, spec)
        val maxX = (screenW - root.measuredWidth).coerceAtLeast(0)
        val maxY = (screenH - root.measuredHeight).coerceAtLeast(0)
        lp.x = lp.x.coerceIn(0, maxX)
        lp.y = lp.y.coerceIn(0, maxY)
        try { wm.updateViewLayout(root, lp) } catch (_: Exception) {}
    }

    private fun addBubble() {
        val dp = resources.displayMetrics.density
        fun pill(text: String, onClick: (TextView) -> Unit) = TextView(this).apply {
            this.text = text
            setTextColor(Color.WHITE)
            textSize = 13f
            maxLines = 1
            isSingleLine = true
            ellipsize = null
            setHorizontallyScrolling(false)
            includeFontPadding = false
            minWidth = 0
            minimumWidth = 0
            gravity = Gravity.CENTER
            setPadding((14 * dp).toInt(), (8 * dp).toInt(), (14 * dp).toInt(), (8 * dp).toInt())
            background = GradientDrawable().apply {
                setColor(0xEE141210.toInt())
                cornerRadius = 20 * dp
                setStroke((1 * dp).toInt(), 0xFFF57C00.toInt())
            }
            setOnClickListener { onClick(this) }
        }

        // Horizontal pill row sized strictly to WRAP_CONTENT so nothing clips or wraps.
        val menu = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = (12 * dp).toInt()
            y = (120 * dp).toInt()
        }

        val pause = pill(if (paused.value) "Resume" else "Pause") { btn ->
            paused.value = !paused.value
            if (paused.value) {
                synchronized(captureLock) { prevWhitePaths.clear() }
                smoother.reset()
            }
            btn.text = if (paused.value) "Resume" else "Pause"
            clampAndUpdateBubble(root, lp)
            root.post { clampAndUpdateBubble(root, lp) }
        }
        pauseBtn = pause
        for (v in listOf(pause, pill("Calibrate") { toggleCalibration() }, pill("Stop") { stopAll() })) {
            menu.addView(
                v,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginStart = (6 * dp).toInt() }
            )
        }

        val size = (48 * dp).toInt()
        val ball = TextView(this).apply {
            text = "P"
            setTextColor(0xFF141210.toInt())
            textSize = 18f
            gravity = Gravity.CENTER
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0xFFF57C00.toInt())
                setStroke((2 * dp).toInt(), Color.WHITE)
            }
        }
        root.addView(ball, LinearLayout.LayoutParams(size, size))
        root.addView(
            menu,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        )
        bubble = root
        bubbleLp = lp

        var sx = 0f; var sy = 0f; var ox = 0; var oy = 0; var moved = false
        ball.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    sx = e.rawX; sy = e.rawY; ox = lp.x; oy = lp.y; moved = false
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = e.rawX - sx; val dy = e.rawY - sy
                    if (Math.abs(dx) > 8 * dp || Math.abs(dy) > 8 * dp) moved = true
                    if (moved) {
                        lp.x = ox + dx.toInt()
                        lp.y = oy + dy.toInt()
                        clampAndUpdateBubble(root, lp)
                    }
                }
                MotionEvent.ACTION_UP -> if (!moved) {
                    val open = menu.visibility == View.GONE
                    menu.visibility = if (open) View.VISIBLE else View.GONE
                    pause.text = if (paused.value) "Resume" else "Pause"
                    clampAndUpdateBubble(root, lp)
                    root.post { clampAndUpdateBubble(root, lp) }
                }
            }
            true
        }
        wm.addView(root, lp)
    }

    private fun toggleCalibration() {
        val cv = calibView
        if (cv != null) {
            settings.saveRect(screenW, screenH, cv.rect)
            tableRect = RectF(cv.rect)
            lineView?.table = RectF(tableRect)
            cv.visibility = View.GONE
            removeView(cv)
            calibView = null
            calibrating = false
            Toast.makeText(this, "Table border saved", Toast.LENGTH_SHORT).show()
        } else {
            calibrating = true
            val v = CalibrationView(this, RectF(tableRect)) { settings.saveRect(screenW, screenH, it) }
            calibView = v
            try {
                wm.addView(v, calibrationParams())
            } catch (_: Exception) {
                calibView = null
                calibrating = false
                return
            }
            // Keep the bubble on top so the user can save & close calibration
            val b = bubble
            val blp = bubbleLp
            if (b != null && blp != null) {
                try { wm.removeView(b) } catch (_: Exception) {}
                try { wm.addView(b, blp) } catch (_: Exception) {}
            }
        }
    }

    private fun removeView(v: View?) {
        if (v != null) try { wm.removeView(v) } catch (_: Exception) {}
    }
}
