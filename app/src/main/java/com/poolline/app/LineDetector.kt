package com.poolline.app

import android.graphics.RectF
import java.nio.ByteBuffer
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/** One outgoing ray: unit direction and distance (px) from the circle center to where the visible game segment ends. */
data class Branch(val dx: Float, val dy: Float, val startPx: Float)

/** Ghost-ball circle (screen px) plus the object-ball path and the cue-ball deflection path. */
data class Detection(val cx: Float, val cy: Float, val radius: Float, val obj: Branch?, val cue: Branch?)

/**
 * Pure-Kotlin detector for the game's ghost-ball circle and the two short white branches leaving it.
 *  1. white mask inside the table rect
 *  2. Hough-style circle vote + hollow-ring verification (rejects the solid cue ball)
 *  3. angular ray-march around the circle -> clusters of white runs ("peaks")
 *  4. the longest peak is the incoming cue-stick line and is discarded; the rest are the branches
 */
class LineDetector {
    private val step = 2
    private var mask = BooleanArray(0)
    private var acc = IntArray(0)
    private var gw = 0
    private var gh = 0

    private class Peak(val angle: Double, val len: Float, val end: Float) {
        val dx get() = cos(angle)
        val dy get() = sin(angle)
    }

    fun detect(
        buf: ByteBuffer, rowStride: Int, pixelStride: Int,
        imgW: Int, imgH: Int, rect: RectF, threshold: Int
    ): Detection? {
        val x0 = rect.left.toInt().coerceIn(0, imgW - 1)
        val y0 = rect.top.toInt().coerceIn(0, imgH - 1)
        val x1 = rect.right.toInt().coerceIn(x0 + 1, imgW)
        val y1 = rect.bottom.toInt().coerceIn(y0 + 1, imgH)
        gw = (x1 - x0) / step
        gh = (y1 - y0) / step
        if (gw < 20 || gh < 20) return null
        val n = gw * gh
        if (mask.size < n) { mask = BooleanArray(n); acc = IntArray(n) }

        var count = 0
        for (gy in 0 until gh) {
            val rowBase = (y0 + gy * step) * rowStride
            for (gx in 0 until gw) {
                val i = rowBase + (x0 + gx * step) * pixelStride
                val r = buf.get(i).toInt() and 0xFF
                val g = buf.get(i + 1).toInt() and 0xFF
                val b = buf.get(i + 2).toInt() and 0xFF
                val mn = minOf(r, g, b)
                val on = mn >= threshold && (maxOf(r, g, b) - mn) <= 60
                mask[gy * gw + gx] = on
                if (on) count++
            }
        }
        if (count < 30) return null

        val hGrid = gh.toFloat()
        val rMin = maxOf(4, (0.013f * hGrid).roundToInt())
        val rMax = maxOf(rMin + 2, (0.040f * hGrid).roundToInt())

        val circle = findCircle(n, count, rMin, rMax) ?: return null
        val (ccx, ccy, cr) = circle
        val peaks = findPeaks(ccx, ccy, cr)
        val (obj, cue) = classify(peaks) ?: return null

        fun toBranch(p: Peak?) = p?.let { Branch(it.dx.toFloat(), it.dy.toFloat(), it.end * step) }
        return Detection(
            x0 + ccx * step + step / 2f, y0 + ccy * step + step / 2f, cr * step,
            toBranch(obj), toBranch(cue)
        )
    }

    // ---------- circle ----------

    private fun hitTol(x: Int, y: Int): Boolean {
        for (yy in y - 1..y + 1) {
            if (yy < 0 || yy >= gh) continue
            for (xx in x - 1..x + 1) if (xx in 0 until gw && mask[yy * gw + xx]) return true
        }
        return false
    }

    private fun hit(x: Int, y: Int) = x in 0 until gw && y in 0 until gh && mask[y * gw + x]

    private fun findCircle(n: Int, count: Int, rMin: Int, rMax: Int): Triple<Float, Float, Float>? {
        java.util.Arrays.fill(acc, 0, n, 0)
        val stride = maxOf(1, count / 4000)
        var seen = 0
        val nAng = 24
        val cs = DoubleArray(nAng) { cos(2 * PI * it / nAng) }
        val sn = DoubleArray(nAng) { sin(2 * PI * it / nAng) }
        for (idx in 0 until n) {
            if (!mask[idx]) continue
            if (seen++ % stride != 0) continue
            val px = idx % gw
            val py = idx / gw
            for (r in rMin..rMax) for (a in 0 until nAng) {
                val vx = (px + r * cs[a]).roundToInt()
                val vy = (py + r * sn[a]).roundToInt()
                if (vx in 0 until gw && vy in 0 until gh) acc[vy * gw + vx]++
            }
        }
        val minVotes = (6 * rMin / stride).coerceAtLeast(10)
        var best: Triple<Float, Float, Float>? = null
        var bestScore = 0.0
        repeat(5) {
            var mi = -1; var mv = minVotes - 1
            for (i in 0 until n) if (acc[i] > mv) { mv = acc[i]; mi = i }
            if (mi < 0) return best
            val cx = mi % gw
            val cy = mi / gw
            // non-max suppression
            for (yy in maxOf(0, cy - rMin)..minOf(gh - 1, cy + rMin))
                for (xx in maxOf(0, cx - rMin)..minOf(gw - 1, cx + rMin)) acc[yy * gw + xx] = 0
            val v = verifyRing(cx, cy, rMin, rMax)
            if (v != null && v.second > bestScore) { bestScore = v.second; best = Triple(cx.toFloat(), cy.toFloat(), v.first) }
        }
        return best
    }

    /** Returns (radius, coverage) when (cx,cy) is the center of a hollow white ring. */
    private fun verifyRing(cx: Int, cy: Int, rMin: Int, rMax: Int): Pair<Float, Double>? {
        val samples = 48
        var maxCov = 0.0
        val cov = DoubleArray(rMax + 1)
        for (r in rMin..rMax) {
            var h = 0
            for (s in 0 until samples) {
                val a = 2 * PI * s / samples
                if (hitTol((cx + r * cos(a)).roundToInt(), (cy + r * sin(a)).roundToInt())) h++
            }
            cov[r] = h.toDouble() / samples
            if (cov[r] > maxCov) maxCov = cov[r]
        }
        if (maxCov < 0.75) return null
        var sum = 0.0; var k = 0
        for (r in rMin..rMax) if (cov[r] >= maxCov - 0.02) { sum += r; k++ }
        val radius = (sum / k).toFloat()
        // interior must be mostly empty (a solid ball is not a ghost circle)
        var inside = 0; var tot = 0
        val ri = radius * 0.55
        for (s in 0 until 12) {
            val a = 2 * PI * s / 12
            tot++
            if (hit((cx + ri * cos(a)).roundToInt(), (cy + ri * sin(a)).roundToInt())) inside++
        }
        tot++; if (hit(cx, cy)) inside++
        if (inside.toDouble() / tot > 0.25) return null
        return Pair(radius, maxCov)
    }

    // ---------- branches ----------

    private fun findPeaks(cx: Float, cy: Float, r: Float): List<Peak> {
        val nb = 180
        val t0 = r + 2.5f
        val maxT = minOf(gw, gh) * 0.9f
        val minRun = maxOf(3f, 0.7f * r)
        val len = FloatArray(nb)
        val end = FloatArray(nb)
        for (b in 0 until nb) {
            val a = 2 * PI * b / nb
            val ca = cos(a); val sa = sin(a)
            var t = t0
            var lastHit = -1f
            var gap = 0
            var started = false
            while (t < maxT) {
                val fx = cx + ca * t
                val fy = cy + sa * t
                if (fx < 0 || fy < 0 || fx >= gw || fy >= gh) break
                val xi = fx.roundToInt(); val yi = fy.roundToInt()
                val h = hit(xi, yi) ||
                    hit((fx - sa).roundToInt(), (fy + ca).roundToInt()) ||
                    hit((fx + sa).roundToInt(), (fy - ca).roundToInt())
                if (h) { lastHit = t; gap = 0; started = true } else {
                    gap++
                    if (!started && t > t0 + 2.5f) break
                    if (started && gap > 4) break
                }
                t += 0.5f
            }
            if (started && lastHit - t0 >= minRun) { len[b] = lastHit - t0; end[b] = lastHit }
        }
        // cluster contiguous candidate bins (tolerating 1-bin holes), starting from an empty bin
        var s0 = -1
        for (b in 0 until nb) if (len[b] == 0f) { s0 = b; break }
        if (s0 < 0) return emptyList()
        val peaks = ArrayList<Peak>()
        var sw = 0.0; var sc = 0.0; var ss = 0.0; var mx = 0f; var me = 0f; var zeros = 0; var open = false
        fun close() {
            if (open) {
                peaks.add(Peak(atan2(ss, sc), mx, me))
            }
            sw = 0.0; sc = 0.0; ss = 0.0; mx = 0f; me = 0f; open = false
        }
        for (i in 1..nb) {
            val b = (s0 + i) % nb
            if (len[b] > 0f) {
                val a = 2 * PI * b / nb
                val w = len[b].toDouble()
                sc += cos(a) * w; ss += sin(a) * w; sw += w
                if (len[b] > mx) { mx = len[b]; me = end[b] }
                open = true; zeros = 0
            } else if (open && ++zeros > 1) close()
        }
        close()
        // merge near-duplicate peaks (<10 degrees)
        val merged = ArrayList<Peak>()
        for (p in peaks.sortedByDescending { it.len }) {
            if (merged.none { abs(angDiff(it.angle, p.angle)) < 10 * PI / 180 }) merged.add(p)
        }
        return merged
    }

    private fun angDiff(a: Double, b: Double): Double {
        var d = a - b
        while (d > PI) d -= 2 * PI
        while (d < -PI) d += 2 * PI
        return d
    }

    /** Drops the long incoming stick line and labels the remaining rays (objectBall, cueBall). */
    private fun classify(peaks: List<Peak>): Pair<Peak?, Peak?>? {
        if (peaks.isEmpty()) return null
        val sorted = peaks.sortedByDescending { it.len }
        var main: Peak? = null
        if (sorted.size >= 3 || (sorted.size == 2 && sorted[0].len > 1.5f * sorted[1].len)) main = sorted[0]
        val rest = sorted.filter { it !== main }.take(2)
        if (rest.isEmpty()) return null
        // m = travel direction of the cue ball (from cue ball toward the ghost ball)
        val mx = main?.let { -it.dx }
        val my = main?.let { -it.dy }
        fun along(p: Peak) = if (mx != null && my != null) p.dx * mx + p.dy * my else 1.0
        return if (rest.size == 2) {
            val (a, b) = rest
            if (mx == null) Pair(a, b) // longer = object ball path
            else if (along(a) >= along(b)) Pair(a, b) else Pair(b, a)
        } else {
            val p = rest[0]
            if (along(p) > 0.5) Pair(p, null) else Pair(null, p)
        }
    }
}

/** Exponential smoothing of the circle and both branch directions. */
class Smoother(private val alpha: Float = 0.35f) {
    private class Slot {
        var dx = 0f; var dy = 0f; var start = 0f; var has = false; var misses = 0
    }
    private val obj = Slot()
    private val cue = Slot()
    private var cx = 0f; private var cy = 0f; private var rad = 0f
    private var has = false
    private var misses = 0

    fun reset() { has = false; misses = 0; obj.has = false; cue.has = false }

    fun update(d: Detection?): Detection? {
        if (d == null) {
            if (++misses >= 3) { reset(); return null }
            return if (has) current() else null
        }
        misses = 0
        if (!has || hypot(d.cx - cx, d.cy - cy) > 120) {
            cx = d.cx; cy = d.cy; rad = d.radius; has = true
            obj.has = false; cue.has = false
        } else {
            cx += alpha * (d.cx - cx); cy += alpha * (d.cy - cy); rad += alpha * (d.radius - rad)
        }
        blend(obj, d.obj); blend(cue, d.cue)
        return current()
    }

    private fun blend(s: Slot, b: Branch?) {
        if (b == null) {
            if (++s.misses >= 3) s.has = false
            return
        }
        s.misses = 0
        if (!s.has || s.dx * b.dx + s.dy * b.dy < 0.85f) {
            s.dx = b.dx; s.dy = b.dy; s.start = b.startPx; s.has = true
        } else {
            s.dx += alpha * (b.dx - s.dx); s.dy += alpha * (b.dy - s.dy)
            val l = sqrt(s.dx * s.dx + s.dy * s.dy)
            s.dx /= l; s.dy /= l
            s.start += alpha * (b.startPx - s.start)
        }
    }

    private fun current(): Detection? {
        fun out(s: Slot) = if (s.has) Branch(s.dx, s.dy, s.start) else null
        val o = out(obj); val c = out(cue)
        if (o == null && c == null) return null
        return Detection(cx, cy, rad, o, c)
    }
}
