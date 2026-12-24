package com.poolline.app

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.view.MotionEvent
import android.view.View
import kotlin.math.max
import kotlin.math.min

/**
 * Pass-through overlay (window uses FLAG_NOT_TOUCHABLE). Draws the detected segment's extension
 * from both ends out to the table rectangle. The original segment itself is left uncovered so the
 * detector keeps seeing it.
 */
class LineView(context: Context, private val settings: Settings) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.BUTT
    }
    var detection: Detection? = null
        set(v) { field = v; postInvalidateOnAnimation() }
    var table: RectF? = null
    var suppressed = false
        set(v) { field = v; postInvalidateOnAnimation() }

    override fun onDraw(canvas: Canvas) {
        val d = detection ?: return
        val r = table ?: return
        if (suppressed) return
        // Slab clipping of the infinite line against the rectangle -> parameter range [t0, t1].
        var t0 = -1e6f
        var t1 = 1e6f
        fun clip(p: Float, dir: Float, lo: Float, hi: Float): Boolean {
            if (Math.abs(dir) < 1e-6f) return p in lo..hi
            var a = (lo - p) / dir
            var b = (hi - p) / dir
            if (a > b) { val t = a; a = b; b = t }
            t0 = max(t0, a); t1 = min(t1, b)
            return t0 <= t1
        }
        if (!clip(d.cx, d.dx, r.left, r.right) || !clip(d.cy, d.dy, r.top, r.bottom)) return

        val c = settings.color
        paint.color = Color.argb((settings.opacity * 255).toInt().coerceIn(0, 255), Color.red(c), Color.green(c), Color.blue(c))
        paint.strokeWidth = settings.thickness * resources.displayMetrics.density
        if (t1 > d.half) {
            canvas.drawLine(d.cx + d.dx * d.half, d.cy + d.dy * d.half, d.cx + d.dx * t1, d.cy + d.dy * t1, paint)
        }
        if (t0 < -d.half) {
            canvas.drawLine(d.cx - d.dx * d.half, d.cy - d.dy * d.half, d.cx + d.dx * t0, d.cy + d.dy * t0, paint)
        }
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
        for (x in listOf(rect.left, rect.right)) for (y in listOf(rect.top, rect.bottom))
            canvas.drawCircle(x, y, 9 * dp, handle)
        canvas.drawText(
            "Fit the rectangle to the table rails. Drag inside to move, drag edges/corners to resize.",
            rect.centerX(), rect.centerY() - 8 * dp, text
        )
        canvas.drawText("Tap the PoolLine bubble > Calibrate again to save & close.", rect.centerX(), rect.centerY() + 14 * dp, text)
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
