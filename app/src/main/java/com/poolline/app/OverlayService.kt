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

    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    @Volatile private var reader: ImageReader? = null
    private var screenW = 0
    private var screenH = 0
    private var dpi = 0

    private var lineView: LineView? = null
    private var bubble: LinearLayout? = null
    private var pauseBtn: TextView? = null
    private var calibView: CalibrationView? = null
    @Volatile private var calibrating = false
    @Volatile private var active = false

    private val detector = LineDetector()
    private val smoother = Smoother()
    private var tableRect = RectF()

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
        val proj = try { mpm.getMediaProjection(code, data) } catch (e: Exception) { null }
        if (proj == null) { stopAll(); return }
        projection = proj
        proj.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() { main.post { stopAll() } }
        }, main)

        updateScreenSize()
        loadTable()
        setupCapture()
        addOverlays()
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
        settings.sp.unregisterOnSharedPreferenceChangeListener(prefListener)
        removeView(lineView); lineView = null
        removeView(bubble); bubble = null
        removeView(calibView); calibView = null
        calibrating = false
        virtualDisplay?.release(); virtualDisplay = null
        reader?.close(); reader = null
        projection?.stop(); projection = null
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
            updateScreenSize()
            loadTable()
            setupCapture()
            lineView?.let { wm.updateViewLayout(it, lineParams()) }
            calibView?.let { removeView(it); calibView = null; calibrating = false }
            smoother.reset()
            lineView?.detection = null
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
            .setContentText("Auto-detecting the aiming line")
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
        screenW = dm.widthPixels; screenH = dm.heightPixels; dpi = dm.densityDpi
    }

    private fun loadTable() {
        tableRect = settings.loadRect(screenW, screenH)
            ?: RectF(screenW * 0.08f, screenH * 0.15f, screenW * 0.92f, screenH * 0.85f)
        lineView?.table = tableRect
    }

    private fun setupCapture() {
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
        old?.close()
    }

    // ---------- detection loop (background thread) ----------

    private val tick = object : Runnable {
        override fun run() {
            if (!active) return
            val t0 = System.currentTimeMillis()
            try {
                if (calibrating || paused.value) {
                    smoother.reset()
                    main.post { lineView?.detection = null }
                } else detectOnce()
            } catch (t: Throwable) {
                // never let a capture/detection error kill the loop or the app
                smoother.reset()
                main.post { lineView?.detection = null }
            }
            val period = 1000L / settings.fps.coerceIn(1, 15)
            if (active) bg.postDelayed(this, max(20L, period - (System.currentTimeMillis() - t0)))
        }
    }

    /** Runs on the background HandlerThread only. */
    private fun detectOnce() {
        val image = reader?.acquireLatestImage() ?: return // unchanged screen: keep current result
        val det = try {
            val plane = image.planes[0]
            detector.detect(
                plane.buffer, plane.rowStride, plane.pixelStride,
                image.width, image.height, tableRect, settings.whiteThreshold
            )
        } finally {
            image.close()
        }
        val smooth = smoother.update(det)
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
        val lv = LineView(this, settings).also { it.table = tableRect }
        lineView = lv
        wm.addView(lv, lineParams())
        addBubble()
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
            gravity = Gravity.CENTER
            setPadding((16 * dp).toInt(), (8 * dp).toInt(), (16 * dp).toInt(), (8 * dp).toInt())
            background = GradientDrawable().apply { setColor(0xEE141210.toInt()); cornerRadius = 20 * dp; setStroke((1 * dp).toInt(), 0xFFF57C00.toInt()) }
            setOnClickListener { onClick(this) }
        }

        // Horizontal pill row to the right of the ball; everything is WRAP_CONTENT.
        val menu = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
        }
        val pause = pill(if (paused.value) "Resume" else "Pause") {
            paused.value = !paused.value
            if (paused.value) smoother.reset()
            it.text = if (paused.value) "Resume" else "Pause"
        }
        pauseBtn = pause
        for (v in listOf(pause, pill("Calibrate") { toggleCalibration() }, pill("Stop") { stopAll() })) {
            menu.addView(v, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = (6 * dp).toInt() })
        }

        val size = (48 * dp).toInt()
        val ball = TextView(this).apply {
            text = "P"; setTextColor(0xFF141210.toInt()); textSize = 18f; gravity = Gravity.CENTER
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL; setColor(0xFFF57C00.toInt()); setStroke((2 * dp).toInt(), Color.WHITE)
            }
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(ball, LinearLayout.LayoutParams(size, size))
            addView(menu, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        }
        bubble = root

        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
            overlayType(), WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE, PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.TOP or Gravity.START; x = (12 * dp).toInt(); y = (120 * dp).toInt() }

        var sx = 0f; var sy = 0f; var ox = 0; var oy = 0; var moved = false
        ball.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { sx = e.rawX; sy = e.rawY; ox = lp.x; oy = lp.y; moved = false }
                MotionEvent.ACTION_MOVE -> {
                    val dx = e.rawX - sx; val dy = e.rawY - sy
                    if (Math.abs(dx) > 8 * dp || Math.abs(dy) > 8 * dp) moved = true
                    if (moved) { lp.x = ox + dx.toInt(); lp.y = oy + dy.toInt(); wm.updateViewLayout(root, lp) }
                }
                MotionEvent.ACTION_UP -> if (!moved) {
                    val open = menu.visibility == View.GONE
                    menu.visibility = if (open) View.VISIBLE else View.GONE
                    pause.text = if (paused.value) "Resume" else "Pause"
                    // keep the expanded row fully on screen
                    root.post {
                        val maxX = (screenW - root.width).coerceAtLeast(0)
                        if (lp.x > maxX) { lp.x = maxX; try { wm.updateViewLayout(root, lp) } catch (_: Exception) {} }
                    }
                }
            }
            true
        }
        wm.addView(root, lp)
    }

    private fun LinearLayout.children() = (0 until childCount).map { getChildAt(it) }

    private fun toggleCalibration() {
        val cv = calibView
        if (cv != null) {
            settings.saveRect(screenW, screenH, cv.rect)
            tableRect = RectF(cv.rect)
            lineView?.table = tableRect
            removeView(cv); calibView = null
            calibrating = false
            Toast.makeText(this, "Table border saved", Toast.LENGTH_SHORT).show()
        } else {
            calibrating = true
            val v = CalibrationView(this, RectF(tableRect)) { settings.saveRect(screenW, screenH, it) }
            calibView = v
            wm.addView(v, calibrationParams())
            // keep the bubble on top so the user can close calibration
            bubble?.let { b ->
                val lp = b.layoutParams
                wm.removeView(b); wm.addView(b, lp)
            }
        }
    }

    private fun removeView(v: View?) {
        if (v != null) try { wm.removeView(v) } catch (_: Exception) {}
    }
}
