package com.poolline.app

import kotlin.math.abs
import kotlin.math.hypot

/** Result of tracing a ray with multi-cushion reflections inside the table rectangle. */
data class BouncePath(
    val xs: FloatArray,
    val ys: FloatArray,
    val count: Int,
    val pocketed: Boolean,
    val pocketX: Float,
    val pocketY: Float
)

/**
 * Pure-Kotlin multi-cushion rail reflection and pocket-proximity snapping tracer.
 * All coordinates are in screen pixels inside the calibrated table rectangle.
 */
object BounceTracer {

    /**
     * Returns 12 floats representing 6 (x, y) pocket centers:
     * 4 corners plus 2 side-rail midpoints along the longer rails.
     */
    fun computePockets(left: Float, top: Float, right: Float, bottom: Float): FloatArray {
        val w = right - left
        val h = bottom - top
        val midX = (left + right) * 0.5f
        val midY = (top + bottom) * 0.5f
        return if (w >= h) {
            floatArrayOf(
                left, top,
                right, top,
                left, bottom,
                right, bottom,
                midX, top,
                midX, bottom
            )
        } else {
            floatArrayOf(
                left, top,
                right, top,
                left, bottom,
                right, bottom,
                left, midY,
                right, midY
            )
        }
    }

    /** Snapping radius around each pocket center as a fraction of the table's shorter side. */
    fun pocketRadius(left: Float, top: Float, right: Float, bottom: Float): Float =
        0.075f * minOf(right - left, bottom - top)

    /**
     * Traces a ray starting at (ox, oy) in direction (dx, dy) inside [left, top, right, bottom],
     * reflecting off left/right rails (vx = -vx) and top/bottom rails (vy = -vy) up to [maxBounces].
     */
    fun trace(
        ox: Float,
        oy: Float,
        dx: Float,
        dy: Float,
        left: Float,
        top: Float,
        right: Float,
        bottom: Float,
        maxBounces: Int
    ): BouncePath {
        if (right - left < 4f || bottom - top < 4f) {
            return BouncePath(FloatArray(0), FloatArray(0), 0, false, 0f, 0f)
        }
        val len = hypot(dx, dy)
        if (!len.isFinite() || len < 1e-6f) {
            return BouncePath(FloatArray(0), FloatArray(0), 0, false, 0f, 0f)
        }
        var vx = dx / len
        var vy = dy / len
        var x = ox.coerceIn(left + 1e-3f, right - 1e-3f)
        var y = oy.coerceIn(top + 1e-3f, bottom - 1e-3f)

        val bounces = maxBounces.coerceIn(0, 6)
        val xs = FloatArray(bounces + 2)
        val ys = FloatArray(bounces + 2)
        xs[0] = x
        ys[0] = y
        var count = 1

        val pockets = computePockets(left, top, right, bottom)
        val pr = pocketRadius(left, top, right, bottom)
        val midX = (left + right) * 0.5f
        val midY = (top + bottom) * 0.5f

        for (step in 0..bounces) {
            val tx = when {
                vx > 1e-6f -> (right - x) / vx
                vx < -1e-6f -> (left - x) / vx
                else -> Float.MAX_VALUE
            }
            val ty = when {
                vy > 1e-6f -> (bottom - y) / vy
                vy < -1e-6f -> (top - y) / vy
                else -> Float.MAX_VALUE
            }
            val t = minOf(tx, ty)
            if (!t.isFinite() || t <= 1e-4f || t > 1e7f) break

            var nx = x + vx * t
            var ny = y + vy * t

            var hitPocketIdx = -1
            var bestDist = pr
            var i = 0
            while (i < pockets.size) {
                val d = hypot(nx - pockets[i], ny - pockets[i + 1])
                if (d <= bestDist) {
                    bestDist = d
                    hitPocketIdx = i
                }
                i += 2
            }
            if (hitPocketIdx >= 0) {
                val px = pockets[hitPocketIdx]
                val py = pockets[hitPocketIdx + 1]
                xs[count] = px
                ys[count] = py
                count++
                return BouncePath(xs, ys, count, true, px, py)
            }

            xs[count] = nx
            ys[count] = ny
            count++

            if (abs(tx - ty) < 1e-3f) {
                vx = -vx
                vy = -vy
                nx = if (nx > midX) right else left
                ny = if (ny > midY) bottom else top
            } else if (tx < ty) {
                vx = -vx
                nx = if (nx > midX) right else left
            } else {
                vy = -vy
                ny = if (ny > midY) bottom else top
            }
            x = nx
            y = ny
        }

        return BouncePath(xs, ys, count, false, 0f, 0f)
    }
}
