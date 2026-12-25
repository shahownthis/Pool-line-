package com.poolline.app

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.view.MotionEvent
import android.view.View
import kotlin.math.hypot

/**
 * Pass-through overlay (its window ALWAYS uses FLAG_NOT_TOUCHABLE | FLAG_NOT_FOCUSABLE | FLAG_LAYOUT_IN_SCREEN).
 * Draws multi-cushion rail-reflection paths for the object-ball path (Branch A) and optional cue-ball
 * deflection path (Branch B), ending with a solid circular dot and pocket-proximity highlight.
 */
class LineView(context: Context, private val settings: Settings) : View(context) {
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val path = Path()

    @Volatile
    var detection: Detection? = null
        set(v) {
            field = v
            postInvalidateOnAnimation()
        }

    @Volatile
    var table: RectF? = null

    init {
        isClickable = false
        isFocusable = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    override fun onDraw(canvas: Canvas) {
        val d = detection ?: return
        val r = table ?: return
        val dp = resources.displayMetrics.density
        val a = (settings.opacity * 255f).toInt().coerceIn(0, 255)
        val w = settings.thickness * dp

        if (settings.showCuePath) {
            d.cue?.let {
                drawBounceBranch(canvas, d, it, r, settings.cueColor, a, w, dp)
            }
        }
        d.obj?.let {
            drawBounceBranch(canvas, d, it, r, settings.objectColor, a, w * 1.25f, dp)
        }
    }

    private fun drawBounceBranch(
        canvas: Canvas,
        d: Detection,
        branch: Branch,
        r: RectF,
        color: Int,
        alpha: Int,
        width: Float,
        dp: Float
    ) {
        val trace = BounceTracer.trace(
            d.cx, d.cy, branch.dx, branch.dy,
            r.left, r.top, r.right, r.bottom,
            settings.maxBounces
        )
        if (trace.count < 2) return

        // Skip the game's original short white segment so it remains uncovered for the detector
        val startSkip = branch.startPx + 2.5f * dp
        val x0 = trace.xs[0]
        val y0 = trace.ys[0]
        val x1 = trace.xs[1]
        val y1 = trace.ys[1]
        val seg0Len = hypot(x1 - x0, y1 - y0)

        path.reset()
        var hasStroke = false
        if (seg0Len > startSkip && seg0Len > 1e-3f) {
            val frac = startSkip / seg0Len
            path.moveTo(x0 + (x1 - x0) * frac, y0 + (y1 - y0) * frac)
            path.lineTo(x1, y1)
            for (i in 2 until trace.count) {
                path.lineTo(trace.xs[i], trace.ys[i])
            }
            hasStroke = true
        } else if (trace.count > 2) {
            path.moveTo(x1, y1)
            for (i in 2 until trace.count) {
                path.lineTo(trace.xs[i], trace.ys[i])
            }
            hasStroke = true
        }

        val cr = Color.red(color)
        val cg = Color.green(color)
        val cb = Color.blue(color)
        val outlineAlpha = (alpha * 0.78f).toInt().coerceIn(0, 255)

        if (hasStroke) {
            // Subtle dark outline for high contrast on blue/green felt and dark balls
            strokePaint.color = Color.argb(outlineAlpha, 0, 0, 0)
            strokePaint.strokeWidth = width + 2.6f * dp
            canvas.drawPath(path, strokePaint)

            strokePaint.color = Color.argb(alpha, cr, cg, cb)
            strokePaint.strokeWidth = width
            canvas.drawPath(path, strokePaint)
        }

        val ex = trace.xs[trace.count - 1]
        val ey = trace.ys[trace.count - 1]

        // Pocket-proximity highlight when the traced ray lands near any of the 6 pockets
        if (trace.pocketed) {
            val pRad = 12f * dp
            fillPaint.color = Color.argb(alpha / 4, cr, cg, cb)
            canvas.drawCircle(trace.pocketX, trace.pocketY, pRad, fillPaint)

            strokePaint.color = Color.argb(outlineAlpha, 0, 0, 0)
            strokePaint.strokeWidth = 4.5f * dp
            canvas.drawCircle(trace.pocketX, trace.pocketY, pRad, strokePaint)

            strokePaint.color = Color.argb(alpha, cr, cg, cb)
            strokePaint.strokeWidth = 2.4f * dp
            canvas.drawCircle(trace.pocketX, trace.pocketY, pRad, strokePaint)
        }

        // Solid circular end-marker dot at the final point of the predicted path
        val dotR = maxOf(width * 1.45f, 4.5f * dp)
        fillPaint.color = Color.argb(outlineAlpha, 0, 0, 0)
        canvas.drawCircle(ex, ey, dotR + 1.5f * dp, fillPaint)
        fillPaint.color = Color.argb(alpha, cr, cg, cb)
        canvas.drawCircle(ex, ey, dotR, fillPaint)
    }
}

/** Touchable full-screen editor for the table rectangle: drag inside to move, drag edges/corners to resize. */
class CalibrationView(
    context: Context,
    var rect: RectF,
    private val onChanged: (RectF) -> Unit
) : View(context) {
    private val dp = resources.displayMetrics.density
    private val fill = Paint().apply { color = 0x22F57C00 }
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; color = 0xFFF57C00.toInt(); strokeWidth = 3 * dp
    }
    private val pocketRing = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; color = 0xCC00E5FF.toInt(); strokeWidth = 2 * dp
    }
    private val handle = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFF57C00.toInt() }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE; textSize = 14 * dp; textAlign = Paint.Align.CENTER
        setShadowLayer(4f, 0f, 0f, Color.BLACK)
    }
    private var mode = 0 // bit flags: 1=L 2=T 4=R 8=B, 16=move
    private var lastX = 0f
    private var lastY = 0f
    private val slop = 36 * dp
    private val minSize = 120 * dp

    override fun onDraw(canvas: Canvas) {
        canvas.drawRect(rect, fill)
        canvas.drawRect(rect, stroke)

        // Subtle pocket rings for accurate alignment to rails and all 6 pockets
        val pockets = BounceTracer.computePockets(rect.left, rect.top, rect.right, rect.bottom)
        var i = 0
        while (i < pockets.size) {
            canvas.drawCircle(pockets[i], pockets[i + 1], 14 * dp, pocketRing)
            i += 2
        }

        for (x in listOf(rect.left, rect.right)) {
            for (y in listOf(rect.top, rect.bottom)) {
                canvas.drawCircle(x, y, 9 * dp, handle)
            }
        }
        canvas.drawText(
            "Fit the rectangle to the inner cushion rails. Drag inside to move, edges/corners to resize.",
            rect.centerX(), rect.centerY() - 8 * dp, text
        )
        canvas.drawText(
            "Tap the PoolLine bubble > Calibrate again to save & close.",
            rect.centerX(), rect.centerY() + 14 * dp, text
        )
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                lastX = e.x; lastY = e.y
                var m = 0
                val inX = e.x > rect.left - slop && e.x < rect.right + slop
                val inY = e.y > rect.top - slop && e.y < rect.bottom + slop
                if (inY && Math.abs(e.x - rect.left) < slop) m = m or 1
                if (inX && Math.abs(e.y - rect.top) < slop) m = m or 2
                if (inY && Math.abs(e.x - rect.right) < slop) m = m or 4
                if (inX && Math.abs(e.y - rect.bottom) < slop) m = m or 8
                if (m == 0 && rect.contains(e.x, e.y)) m = 16
                mode = m
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = e.x - lastX
                val dy = e.y - lastY
                lastX = e.x; lastY = e.y
                if (mode == 16) {
                    val w = rect.width(); val h = rect.height()
                    val l = (rect.left + dx).coerceIn(0f, width - w)
                    val t = (rect.top + dy).coerceIn(0f, height - h)
                    rect.set(l, t, l + w, t + h)
                } else if (mode != 0) {
                    if (mode and 1 != 0) rect.left = (rect.left + dx).coerceIn(0f, rect.right - minSize)
                    if (mode and 2 != 0) rect.top = (rect.top + dy).coerceIn(0f, rect.bottom - minSize)
                    if (mode and 4 != 0) rect.right = (rect.right + dx).coerceIn(rect.left + minSize, width.toFloat())
                    if (mode and 8 != 0) rect.bottom = (rect.bottom + dy).coerceIn(rect.top + minSize, height.toFloat())
                }
                invalidate()
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (mode != 0) onChanged(RectF(rect))
                mode = 0
            }
        }
        return true
    }
}
