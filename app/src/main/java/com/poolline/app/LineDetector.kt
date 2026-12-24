package com.poolline.app

import android.graphics.RectF
import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/** A detected line segment in screen pixels: center, unit direction and half length. */
data class Detection(val cx: Float, val cy: Float, val dx: Float, val dy: Float, val half: Float)

/**
 * Pure-Kotlin detector for the game's short, thin, white aiming segment.
 * Pipeline: white mask (inside table rect) -> connected components -> PCA line fit with
 * outlier trimming (rejects round blobs such as the cue ball) -> best elongated component.
 */
class LineDetector {
    private val step = 2 // sampling stride in px
    private var mask = BooleanArray(0)
    private var visited = BooleanArray(0)
    private var stack = IntArray(0)
    private var comp = IntArray(0)

    fun detect(
        buf: ByteBuffer, rowStride: Int, pixelStride: Int,
        imgW: Int, imgH: Int, rect: RectF, threshold: Int
    ): Detection? {
        val x0 = rect.left.toInt().coerceIn(0, imgW - 1)
        val y0 = rect.top.toInt().coerceIn(0, imgH - 1)
        val x1 = rect.right.toInt().coerceIn(x0 + 1, imgW)
        val y1 = rect.bottom.toInt().coerceIn(y0 + 1, imgH)
        val gw = (x1 - x0) / step
        val gh = (y1 - y0) / step
        if (gw < 10 || gh < 10) return null
        val n = gw * gh
        if (mask.size < n) {
            mask = BooleanArray(n); visited = BooleanArray(n)
            stack = IntArray(n); comp = IntArray(n)
        }
        java.util.Arrays.fill(visited, 0, n, false)

        // 1) white mask: weakest channel is bright and channels are close together (low saturation)
        for (gy in 0 until gh) {
            val rowBase = (y0 + gy * step) * rowStride
            for (gx in 0 until gw) {
                val i = rowBase + (x0 + gx * step) * pixelStride
                val r = buf.get(i).toInt() and 0xFF
                val g = buf.get(i + 1).toInt() and 0xFF
                val b = buf.get(i + 2).toInt() and 0xFF
                val mn = minOf(r, g, b)
                val mx = maxOf(r, g, b)
                mask[gy * gw + gx] = mn >= threshold && (mx - mn) <= 60
            }
        }

        // 2) connected components (8-neighbour), keep the most line-like one
        var best: Detection? = null
        var bestScore = 0f
        for (start in 0 until n) {
            if (!mask[start] || visited[start]) continue
            var sp = 0
            var cnt = 0
            stack[sp++] = start
            visited[start] = true
            while (sp > 0) {
                val p = stack[--sp]
                comp[cnt++] = p
                val px = p % gw
                val py = p / gw
                for (ny in py - 1..py + 1) {
                    if (ny < 0 || ny >= gh) continue
                    for (nx in px - 1..px + 1) {
                        if (nx < 0 || nx >= gw) continue
                        val q = ny * gw + nx
                        if (mask[q] && !visited[q]) {
                            visited[q] = true
                            stack[sp++] = q
                        }
                    }
                }
            }
            if (cnt < 12) continue
            val d = fit(cnt, gw, x0, y0) ?: continue
            val score = d.half
            if (score > bestScore) {
                bestScore = score; best = d
            }
        }
        return best
    }

    /** PCA fit on comp[0 until cnt] with two trimming passes. Returns screen-space detection. */
    private fun fit(cnt: Int, gw: Int, x0: Int, y0: Int): Detection? {
        var inl = cnt
        var theta = 0.0
        var mx = 0.0
        var my = 0.0
        // pass 0 uses all points; passes 1,2 use inliers only (inliers compacted in place)
        for (pass in 0..2) {
            var sx = 0.0; var sy = 0.0
            for (k in 0 until inl) {
                sx += comp[k] % gw; sy += comp[k] / gw
            }
            mx = sx / inl; my = sy / inl
            var cxx = 0.0; var cyy = 0.0; var cxy = 0.0
            for (k in 0 until inl) {
                val dx = comp[k] % gw - mx
                val dy = comp[k] / gw - my
                cxx += dx * dx; cyy += dy * dy; cxy += dx * dy
            }
            theta = 0.5 * atan2(2 * cxy, cxx - cyy)
            if (pass == 2) break
            val ux = cos(theta); val uy = sin(theta)
            var m = 0
            for (k in 0 until inl) {
                val dx = comp[k] % gw - mx
                val dy = comp[k] / gw - my
                if (abs(-dx * uy + dy * ux) <= 2.5) comp[m++] = comp[k]
            }
            if (m < 8) return null
            inl = m
        }
        val ux = cos(theta); val uy = sin(theta)
        var tmin = Double.MAX_VALUE; var tmax = -Double.MAX_VALUE
        for (k in 0 until inl) {
            val t = (comp[k] % gw - mx) * ux + (comp[k] / gw - my) * uy
            if (t < tmin) tmin = t
            if (t > tmax) tmax = t
        }
        val lenGrid = tmax - tmin
        val lenPx = lenGrid * step
        if (lenPx < 60) return null
        val density = inl / lenGrid
        if (density < 0.6 || density > 6) return null // too sparse (noise) or too fat (blob)
        val tc = (tmin + tmax) / 2
        val cxG = mx + ux * tc
        val cyG = my + uy * tc
        return Detection(
            (x0 + cxG * step + step / 2.0).toFloat(), (y0 + cyG * step + step / 2.0).toFloat(),
            ux.toFloat(), uy.toFloat(), (lenPx / 2).toFloat()
        )
    }
}

/** Exponential smoothing of detections. Direction is averaged in doubled-angle space (sign-safe). */
class Smoother(private val alpha: Float = 0.35f) {
    private var cx = 0f; private var cy = 0f; private var half = 0f
    private var c2 = 0.0; private var s2 = 0.0
    private var has = false
    private var misses = 0

    fun reset() { has = false; misses = 0 }

    /** Returns the smoothed detection, or null once the line has been absent for a few frames. */
    fun update(d: Detection?): Detection? {
        if (d == null) {
            if (++misses >= 3) has = false
            return if (has) current() else null
        }
        misses = 0
        val a2 = 2 * atan2(d.dy.toDouble(), d.dx.toDouble())
        val nc = cos(a2); val ns = sin(a2)
        if (!has) {
            cx = d.cx; cy = d.cy; half = d.half; c2 = nc; s2 = ns; has = true
        } else {
            // large jump (new shot) -> snap instead of smoothing
            val jump = hypot(d.cx - cx, d.cy - cy) > 150 || (c2 * nc + s2 * ns) < 0.8
            val k = if (jump) 1f else alpha
            cx += k * (d.cx - cx); cy += k * (d.cy - cy); half += k * (d.half - half)
            c2 += k * (nc - c2); s2 += k * (ns - s2)
        }
        return current()
    }

    private fun current(): Detection {
        val a = 0.5 * atan2(s2, c2)
        return Detection(cx, cy, cos(a).toFloat(), sin(a).toFloat(), half)
    }
}
