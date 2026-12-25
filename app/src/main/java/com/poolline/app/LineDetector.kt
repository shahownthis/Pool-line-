package com.poolline.app

import android.graphics.RectF
import java.nio.ByteBuffer
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/** One outgoing ray: unit direction and distance (px) from the circle center to where the visible game segment ends. */
data class Branch(val dx: Float, val dy: Float, val startPx: Float)

/** Ghost-ball circle (screen px) plus the object-ball path (Branch A) and cue-ball deflection path (Branch B). */
data class Detection(val cx: Float, val cy: Float, val radius: Float, val obj: Branch?, val cue: Branch?)

/** Previously drawn white cue-ball polyline to erase from the white mask so it never self-triggers. */
data class MaskedWhitePath(val path: BouncePath, val startOffsetPx: Float, val marginPx: Float)

/**
 * Pure-Kotlin detector for the game's hollow ghost-ball circle and the two short white branches leaving it.
 *  1. Adaptive-step white mask strictly inside the calibrated table rectangle (R-first short-circuit)
 *  2. Edge-only per-radius half-res Hough circle search (ignores solid white balls)
 *  3. Hollow-ring verification tolerating the incoming stick line crossing inside the ring
 *  4. 360-bin angular histogram around the circle to isolate & mask the incoming stick line
 *  5. Dual-branch clustering (attached + outer target-ball gap rays) + sub-degree PCA refinement
 */
class LineDetector {
    private var step = 2
    private var mask = BooleanArray(0)
    private var edgeX = IntArray(0)
    private var edgeY = IntArray(0)
    private var acc = IntArray(0)
    private var gw = 0
    private var gh = 0

    private val nAng = 32
    private val houghCos = DoubleArray(nAng) { cos(2.0 * PI * it / nAng) }
    private val houghSin = DoubleArray(nAng) { sin(2.0 * PI * it / nAng) }

    private val nb = 360
    private val binCos = DoubleArray(nb) { cos(2.0 * PI * it / nb) }
    private val binSin = DoubleArray(nb) { sin(2.0 * PI * it / nb) }

    private class Peak(
        val angle: Double,
        val len: Float,
        val startT: Float,
        val endT: Float,
        val isOuter: Boolean
    ) {
        val dx get() = cos(angle)
        val dy get() = sin(angle)
    }

    private class HoughCand(val cx: Int, val cy: Int, val r: Int, val votes: Int)

    private class VerifiedMatch(
        val cx: Int,
        val cy: Int,
        val r: Float,
        val main: Peak,
        val branches: List<Peak>,
        val score: Double
    )

    fun detect(
        buf: ByteBuffer,
        rowStride: Int,
        pixelStride: Int,
        imgW: Int,
        imgH: Int,
        rect: RectF,
        threshold: Int,
        maskedWhite: List<MaskedWhitePath> = emptyList()
    ): Detection? {
        if (imgW <= 0 || imgH <= 0 || pixelStride < 3) return null
        val x0 = rect.left.toInt().coerceIn(0, imgW - 1)
        val y0 = rect.top.toInt().coerceIn(0, imgH - 1)
        val x1 = rect.right.toInt().coerceIn(x0 + 1, imgW)
        val y1 = rect.bottom.toInt().coerceIn(y0 + 1, imgH)

        step = if (maxOf(x1 - x0, y1 - y0) > 900) 2 else 1
        gw = (x1 - x0) / step
        gh = (y1 - y0) / step
        if (gw < 24 || gh < 24) return null

        val n = gw * gh
        if (mask.size < n) {
            mask = BooleanArray(n)
            edgeX = IntArray(n)
            edgeY = IntArray(n)
        }

        // 1) White mask strictly inside table rect
        for (gy in 0 until gh) {
            val py = y0 + gy * step
            val rowOff = gy * gw
            if (step == 1) {
                val rowBase = py * rowStride
                for (gx in 0 until gw) {
                    val idx = rowBase + (x0 + gx) * pixelStride
                    mask[rowOff + gx] = isWhitePixel(buf, idx, threshold)
                }
            } else {
                val rowBase0 = py * rowStride
                val rowBase1 = (py + 1) * rowStride
                for (gx in 0 until gw) {
                    val pxOff = (x0 + gx * 2) * pixelStride
                    val on = isWhitePixel(buf, rowBase0 + pxOff, threshold) ||
                        isWhitePixel(buf, rowBase1 + pxOff + pixelStride, threshold) ||
                        isWhitePixel(buf, rowBase0 + pxOff + pixelStride, threshold) ||
                        isWhitePixel(buf, rowBase1 + pxOff, threshold)
                    mask[rowOff + gx] = on
                }
            }
        }

        // Sample 5x5 median felt RGB for object-ball vs felt disambiguation
        val felt = sampleMedianFelt(buf, rowStride, pixelStride, x0, y0, x1, y1)

        // Erase previous white overlay polylines so white cue-path never self-detects
        if (maskedWhite.isNotEmpty()) {
            for (mp in maskedWhite) {
                eraseWhitePath(mp, x0, y0)
            }
        }

        // 2) Extract 4-neighbor boundary white pixels (excludes solid ball interiors)
        var edgeCount = 0
        for (gy in 0 until gh) {
            val rowOff = gy * gw
            for (gx in 0 until gw) {
                val idx = rowOff + gx
                if (!mask[idx]) continue
                val isBoundary = gx == 0 || gx == gw - 1 || gy == 0 || gy == gh - 1 ||
                    !mask[idx - 1] || !mask[idx + 1] || !mask[idx - gw] || !mask[idx + gw]
                if (isBoundary) {
                    edgeX[edgeCount] = gx
                    edgeY[edgeCount] = gy
                    edgeCount++
                }
            }
        }
        if (edgeCount < 20) return null

        // 3) Half-res per-radius edge-only Hough circle search
        val rMin = maxOf(5, (0.020f * gh).roundToInt())
        val rMax = maxOf(rMin + 2, (0.050f * gh).roundToInt())
        val cands = findCircleCandidates(edgeCount, rMin, rMax)
        if (cands.isEmpty()) return null

        // 4) Verify hollow ring, mask incoming stick line, extract dual branches
        var best: VerifiedMatch? = null
        for (cand in cands) {
            val match = evaluateCandidate(cand, rMin, rMax) ?: continue
            if (best == null || match.score > best.score) best = match
        }
        val winner = best ?: return null

        // 5) Classify Branch A (object ball) vs Branch B (cue ball) & refine via PCA
        val (objPeak, cuePeak) = classify(
            winner.cx.toFloat(), winner.cy.toFloat(), winner.r,
            winner.main, winner.branches,
            buf, rowStride, pixelStride, imgW, imgH, x0, y0, felt
        ) ?: return null

        val scx = x0 + winner.cx * step + step * 0.5f
        val scy = y0 + winner.cy * step + step * 0.5f
        val sRad = winner.r * step

        val objBranch = objPeak?.let { buildBranch(winner.cx.toFloat(), winner.cy.toFloat(), it) }
        val cueBranch = cuePeak?.let { buildBranch(winner.cx.toFloat(), winner.cy.toFloat(), it) }
        if (objBranch == null && cueBranch == null) return null
        return Detection(scx, scy, sRad, objBranch, cueBranch)
    }

    private fun isWhitePixel(buf: ByteBuffer, idx: Int, threshold: Int): Boolean {
        val r = buf.get(idx).toInt() and 0xFF
        if (r < threshold) return false
        val g = buf.get(idx + 1).toInt() and 0xFF
        if (g < threshold) return false
        val b = buf.get(idx + 2).toInt() and 0xFF
        if (b < threshold) return false
        val mn = minOf(r, g, b)
        val mx = maxOf(r, g, b)
        return (mx - mn) <= 65
    }

    private fun sampleMedianFelt(
        buf: ByteBuffer, rowStride: Int, pixelStride: Int,
        x0: Int, y0: Int, x1: Int, y1: Int
    ): IntArray {
        val rs = IntArray(25)
        val gs = IntArray(25)
        val bs = IntArray(25)
        val w = x1 - x0
        val h = y1 - y0
        var k = 0
        for (iy in 0 until 5) {
            val py = (y0 + (iy + 0.5f) * h / 5f).toInt().coerceIn(y0, y1 - 1)
            val rowBase = py * rowStride
            for (ix in 0 until 5) {
                val px = (x0 + (ix + 0.5f) * w / 5f).toInt().coerceIn(x0, x1 - 1)
                val idx = rowBase + px * pixelStride
                rs[k] = buf.get(idx).toInt() and 0xFF
                gs[k] = buf.get(idx + 1).toInt() and 0xFF
                bs[k] = buf.get(idx + 2).toInt() and 0xFF
                k++
            }
        }
        rs.sort(); gs.sort(); bs.sort()
        return intArrayOf(rs[12], gs[12], bs[12])
    }

    private fun eraseWhitePath(mp: MaskedWhitePath, x0: Int, y0: Int) {
        val path = mp.path
        if (path.count < 2) return
        val rad = ceil(mp.marginPx / step).toInt().coerceAtLeast(1)

        // Erase segments (skipping initial startOffsetPx on segment 0 to preserve game's short branch)
        for (seg in 0 until path.count - 1) {
            var sx = path.xs[seg]
            var sy = path.ys[seg]
            val ex = path.xs[seg + 1]
            val ey = path.ys[seg + 1]
            val segLen = hypot(ex - sx, ey - sy)
            if (segLen < 1e-3f) continue
            if (seg == 0) {
                if (segLen <= mp.startOffsetPx) continue
                val frac = mp.startOffsetPx / segLen
                sx += (ex - sx) * frac
                sy += (ey - sy) * frac
            }
            val gx0 = (sx - x0) / step
            val gy0 = (sy - y0) / step
            val gx1 = (ex - x0) / step
            val gy1 = (ey - y0) / step
            val steps = ceil(hypot(gx1 - gx0, gy1 - gy0)).toInt().coerceAtLeast(1)
            for (s in 0..steps) {
                val u = s.toFloat() / steps
                clearDisk((gx0 + (gx1 - gx0) * u).roundToInt(), (gy0 + (gy1 - gy0) * u).roundToInt(), rad)
            }
        }

        // Erase end-marker dot (and pocket highlight ring if pocketed)
        val lastX = ((path.xs[path.count - 1] - x0) / step).roundToInt()
        val lastY = ((path.ys[path.count - 1] - y0) / step).roundToInt()
        clearDisk(lastX, lastY, rad + 3)
        if (path.pocketed) {
            val pkX = ((path.pocketX - x0) / step).roundToInt()
            val pkY = ((path.pocketY - y0) / step).roundToInt()
            clearDisk(pkX, pkY, rad + 8)
        }
    }

    private fun clearDisk(cx: Int, cy: Int, r: Int) {
        val r2 = r * r
        val yMin = maxOf(0, cy - r)
        val yMax = minOf(gh - 1, cy + r)
        val xMin = maxOf(0, cx - r)
        val xMax = minOf(gw - 1, cx + r)
        for (yy in yMin..yMax) {
            val dy = yy - cy
            val dy2 = dy * dy
            val rowOff = yy * gw
            for (xx in xMin..xMax) {
                val dx = xx - cx
                if (dx * dx + dy2 <= r2) mask[rowOff + xx] = false
            }
        }
    }

    private fun hit(x: Int, y: Int): Boolean =
        x in 0 until gw && y in 0 until gh && mask[y * gw + x]

    private fun hitTol(x: Int, y: Int): Boolean {
        val yMin = maxOf(0, y - 1)
        val yMax = minOf(gh - 1, y + 1)
        val xMin = maxOf(0, x - 1)
        val xMax = minOf(gw - 1, x + 1)
        for (yy in yMin..yMax) {
            val rowOff = yy * gw
            for (xx in xMin..xMax) {
                if (mask[rowOff + xx]) return true
            }
        }
        return false
    }

    private fun findCircleCandidates(edgeCount: Int, rMin: Int, rMax: Int): List<HoughCand> {
        val aw = (gw + 1) / 2
        val ah = (gh + 1) / 2
        val aSize = aw * ah
        if (acc.size < aSize) acc = IntArray(aSize)

        val eStride = maxOf(1, edgeCount / 3000)
        val raw = ArrayList<HoughCand>(36)

        for (r in rMin..rMax) {
            java.util.Arrays.fill(acc, 0, aSize, 0)
            var i = 0
            while (i < edgeCount) {
                val px = edgeX[i]
                val py = edgeY[i]
                for (a in 0 until nAng) {
                    val vx = (px + r * houghCos[a]).roundToInt()
                    val vy = (py + r * houghSin[a]).roundToInt()
                    if (vx in 0 until gw && vy in 0 until gh) {
                        val ax = vx shr 1
                        val ay = vy shr 1
                        acc[ay * aw + ax]++
                    }
                }
                i += eStride
            }

            val suppressR = maxOf(2, r / 2)
            repeat(3) {
                var mi = -1
                var mv = 9
                for (idx in 0 until aSize) {
                    if (acc[idx] > mv) {
                        mv = acc[idx]
                        mi = idx
                    }
                }
                if (mi < 0) return@repeat
                val ax = mi % aw
                val ay = mi / aw
                for (yy in maxOf(0, ay - suppressR)..minOf(ah - 1, ay + suppressR)) {
                    val rowOff = yy * aw
                    for (xx in maxOf(0, ax - suppressR)..minOf(aw - 1, ax + suppressR)) {
                        acc[rowOff + xx] = 0
                    }
                }
                raw.add(HoughCand(ax * 2, ay * 2, r, mv))
            }
        }

        // Keep top 12 candidates overall by raw vote count (deduplicated within rMin)
        val out = ArrayList<HoughCand>(12)
        for (c in raw.sortedByDescending { it.votes }) {
            if (out.none { hypot((it.cx - c.cx).toFloat(), (it.cy - c.cy).toFloat()) < rMin }) {
                out.add(c)
                if (out.size >= 12) break
            }
        }
        return out
    }

    private fun evaluateCandidate(cand: HoughCand, rMin: Int, rMax: Int): VerifiedMatch? {
        var bestCx = cand.cx
        var bestCy = cand.cy
        var bestR = 0f
        var bestCov = 0.0

        // Refine center in [-2..2] x [-2..2]
        for (dy in -2..2) {
            val cy = cand.cy + dy
            if (cy < rMin || cy >= gh - rMin) continue
            for (dx in -2..2) {
                val cx = cand.cx + dx
                if (cx < rMin || cx >= gw - rMin) continue
                val v = verifyRing(cx, cy, rMin, rMax) ?: continue
                if (v.second > bestCov) {
                    bestCov = v.second
                    bestR = v.first
                    bestCx = cx
                    bestCy = cy
                }
            }
        }
        if (bestCov < 0.70) return null

        val fcx = bestCx.toFloat()
        val fcy = bestCy.toFloat()
        val minRun = maxOf(3.5f, 0.75f * bestR)
        val maxT = hypot(gw.toFloat(), gh.toFloat()) * 0.9f

        // Pass 1: attached rays from rim
        val attachedPeaks = findAttachedPeaks(fcx, fcy, bestR, minRun, maxT)
        if (attachedPeaks.isEmpty()) return null

        // Main incoming cue-stick line = longest attached peak
        val mainPeak = attachedPeaks.maxByOrNull { it.len } ?: return null
        if (mainPeak.len < maxOf(1.5f * bestR, 8f)) return null

        val mx = -mainPeak.dx
        val my = -mainPeak.dy

        // Mask out incoming stick line (+/- 15 deg) and backward rays (dot < -0.20)
        val remainingAttached = attachedPeaks.filter { p ->
            p !== mainPeak &&
                abs(angDiff(p.angle, mainPeak.angle)) >= 15.0 * PI / 180.0 &&
                (p.dx * mx + p.dy * my) >= -0.20
        }

        // Pass 2: outer rays in forward hemisphere (handles object-ball gap spanning [r, 3r])
        val outerPeaks = findOuterPeaks(fcx, fcy, bestR, minRun, maxT, mainPeak, remainingAttached, mx, my)

        // Combine attached + outer, merging within 15 deg (preferring attached)
        val combined = ArrayList<Peak>(remainingAttached.size + outerPeaks.size)
        for (p in remainingAttached.sortedByDescending { it.len }) {
            if (combined.none { abs(angDiff(it.angle, p.angle)) < 15.0 * PI / 180.0 }) {
                combined.add(p)
            }
        }
        for (p in outerPeaks.sortedByDescending { it.len }) {
            if (combined.none { abs(angDiff(it.angle, p.angle)) < 15.0 * PI / 180.0 }) {
                combined.add(p)
            }
        }
        if (combined.isEmpty()) return null

        val score = bestCov * 2.5 +
            minOf(mainPeak.len / (4f * bestR), 2.5f) +
            (if (combined.size >= 2) 1.5f else 0.5f)
        return VerifiedMatch(bestCx, bestCy, bestR, mainPeak, combined, score)
    }

    /** Returns (radius, coverage) if (cx, cy) is a hollow white ring. */
    private fun verifyRing(cx: Int, cy: Int, rMin: Int, rMax: Int): Pair<Float, Double>? {
        val samples = 48
        var maxCov = 0.0
        val cov = DoubleArray(rMax + 1)
        for (r in rMin..rMax) {
            var h = 0
            for (s in 0 until samples) {
                val a = 2.0 * PI * s / samples
                if (hitTol((cx + r * cos(a)).roundToInt(), (cy + r * sin(a)).roundToInt())) h++
            }
            val c = h.toDouble() / samples
            cov[r] = c
            if (c > maxCov) maxCov = c
        }
        if (maxCov < 0.70) return null

        var sumR = 0.0
        var countR = 0
        for (r in rMin..rMax) {
            if (cov[r] >= maxCov - 0.02) {
                sumR += r
                countR++
            }
        }
        if (countR == 0) return null
        val radius = (sumR / countR).toFloat()

        // Hollow interior check at 0.45*r and 0.65*r (24 points, skipping center where stick line hits)
        var inside = 0
        for (frac in floatArrayOf(0.45f, 0.65f)) {
            val ri = radius * frac
            for (s in 0 until 12) {
                val a = 2.0 * PI * s / 12.0
                if (hit((cx + ri * cos(a)).roundToInt(), (cy + ri * sin(a)).roundToInt())) inside++
            }
        }
        if (inside / 24.0 > 0.55) return null
        return Pair(radius, maxCov)
    }

    private fun findAttachedPeaks(
        cx: Float, cy: Float, r: Float, minRun: Float, maxT: Float
    ): List<Peak> {
        val t0 = r + 1.5f
        val flankDist = maxOf(3f, 0.45f * r)
        val lenArr = FloatArray(nb)
        val startArr = FloatArray(nb)
        val endArr = FloatArray(nb)

        for (b in 0 until nb) {
            val ca = binCos[b]
            val sa = binSin[b]
            var t = t0
            var firstHit = -1f
            var lastHit = -1f
            var gap = 0
            var started = false
            while (t < maxT) {
                val fx = cx + ca * t
                val fy = cy + sa * t
                if (fx < 0 || fy < 0 || fx >= gw || fy >= gh) break
                val h = hit(fx.roundToInt(), fy.roundToInt()) ||
                    hit((fx - sa).roundToInt(), (fy + ca).roundToInt()) ||
                    hit((fx + sa).roundToInt(), (fy - ca).roundToInt())
                if (h) {
                    if (!started) { firstHit = t; started = true }
                    lastHit = t
                    gap = 0
                } else {
                    gap++
                    if (!started && t > t0 + 3.0f) break
                    if (started && gap > 7) break
                }
                t += 0.5f
            }
            if (started && lastHit - firstHit >= minRun) {
                if (checkThinFlanks(cx, cy, ca, sa, firstHit, lastHit, flankDist, 0.50)) {
                    lenArr[b] = lastHit - firstHit
                    startArr[b] = firstHit
                    endArr[b] = lastHit
                }
            }
        }
        return clusterBins(lenArr, startArr, endArr, isOuter = false, mergeDeg = 12.0)
    }

    private fun findOuterPeaks(
        cx: Float, cy: Float, r: Float, minRun: Float, maxT: Float,
        mainPeak: Peak, attached: List<Peak>, mx: Double, my: Double
    ): List<Peak> {
        val searchStart = 1.7f * r
        val searchEnd = 3.5f * r
        val flankDist = maxOf(3f, 0.45f * r)
        val lenArr = FloatArray(nb)
        val startArr = FloatArray(nb)
        val endArr = FloatArray(nb)
        val minMainRad = 15.0 * PI / 180.0
        val minBranchRad = 18.0 * PI / 180.0

        for (b in 0 until nb) {
            val a = 2.0 * PI * b / nb
            val ca = binCos[b]
            val sa = binSin[b]
            if (ca * mx + sa * my <= 0.05) continue
            if (abs(angDiff(a, mainPeak.angle)) < minMainRad) continue
            if (attached.any { abs(angDiff(a, it.angle)) < minBranchRad }) continue

            var t = searchStart
            var firstHit = -1f
            var lastHit = -1f
            var gap = 0
            var started = false
            while (t < maxT) {
                val fx = cx + ca * t
                val fy = cy + sa * t
                if (fx < 0 || fy < 0 || fx >= gw || fy >= gh) break
                val h = hit(fx.roundToInt(), fy.roundToInt()) ||
                    hit((fx - sa).roundToInt(), (fy + ca).roundToInt()) ||
                    hit((fx + sa).roundToInt(), (fy - ca).roundToInt())
                if (h) {
                    if (!started) {
                        if (t > searchEnd) break
                        firstHit = t
                        started = true
                    }
                    lastHit = t
                    gap = 0
                } else {
                    if (!started) {
                        if (t > searchEnd) break
                    } else {
                        gap++
                        if (gap > 7) break
                    }
                }
                t += 0.5f
            }
            if (started && lastHit - firstHit >= minRun) {
                if (checkThinFlanks(cx, cy, ca, sa, firstHit, lastHit, flankDist, 0.65)) {
                    lenArr[b] = lastHit - firstHit
                    startArr[b] = firstHit
                    endArr[b] = lastHit
                }
            }
        }
        return clusterBins(lenArr, startArr, endArr, isOuter = true, mergeDeg = 12.0)
    }

    /** Ensures a candidate ray is a thin line rather than part of an adjacent solid white ball. */
    private fun checkThinFlanks(
        cx: Float, cy: Float, ca: Double, sa: Double,
        startT: Float, endT: Float, flankDist: Float, minNonWhiteFrac: Double
    ): Boolean {
        var nonWhite = 0
        var total = 0
        var t = startT + 1f
        val endLimit = minOf(endT, startT + 24f)
        while (t <= endLimit) {
            val fx = cx + ca * t
            val fy = cy + sa * t
            val lx = (fx - sa * flankDist).roundToInt()
            val ly = (fy + ca * flankDist).roundToInt()
            val rx = (fx + sa * flankDist).roundToInt()
            val ry = (fy - ca * flankDist).roundToInt()
            if (lx in 0 until gw && ly in 0 until gh) {
                total++
                if (!mask[ly * gw + lx]) nonWhite++
            }
            if (rx in 0 until gw && ry in 0 until gh) {
                total++
                if (!mask[ry * gw + rx]) nonWhite++
            }
            t += 2f
        }
        if (total == 0) return false
        return nonWhite.toDouble() / total >= minNonWhiteFrac
    }

    private fun clusterBins(
        lenArr: FloatArray, startArr: FloatArray, endArr: FloatArray,
        isOuter: Boolean, mergeDeg: Double
    ): List<Peak> {
        var s0 = -1
        for (b in 0 until nb) {
            if (lenArr[b] == 0f) { s0 = b; break }
        }
        if (s0 < 0) return emptyList()

        val peaks = ArrayList<Peak>()
        var sc = 0.0
        var ss = 0.0
        var mx = 0f
        var ms = 0f
        var me = 0f
        var zeros = 0
        var open = false

        fun close() {
            if (open) peaks.add(Peak(atan2(ss, sc), mx, ms, me, isOuter))
            sc = 0.0; ss = 0.0; mx = 0f; ms = 0f; me = 0f; open = false
        }

        for (i in 1..nb) {
            val b = (s0 + i) % nb
            if (lenArr[b] > 0f) {
                val w = lenArr[b].toDouble()
                sc += binCos[b] * w
                ss += binSin[b] * w
                if (lenArr[b] > mx) {
                    mx = lenArr[b]
                    ms = startArr[b]
                    me = endArr[b]
                }
                open = true
                zeros = 0
            } else if (open && ++zeros > 1) {
                close()
            }
        }
        close()

        val mergeRad = mergeDeg * PI / 180.0
        val merged = ArrayList<Peak>(peaks.size)
        for (p in peaks.sortedByDescending { it.len }) {
            if (merged.none { abs(angDiff(it.angle, p.angle)) < mergeRad }) {
                merged.add(p)
            }
        }
        return merged
    }

    private fun classify(
        cx: Float, cy: Float, r: Float,
        main: Peak, branches: List<Peak>,
        buf: ByteBuffer, rowStride: Int, pixelStride: Int,
        imgW: Int, imgH: Int, x0: Int, y0: Int, felt: IntArray
    ): Pair<Peak?, Peak?>? {
        if (branches.isEmpty()) return null
        val mx = -main.dx
        val my = -main.dy
        fun along(p: Peak) = p.dx * mx + p.dy * my

        val pair: List<Peak> = if (branches.size >= 3) {
            var bestPair: List<Peak> = branches.take(2)
            var bestScore = -Double.MAX_VALUE
            for (i in 0 until branches.size - 1) {
                for (j in i + 1 until branches.size) {
                    val a = branches[i]
                    val b = branches[j]
                    val ortho = 1.0 - abs(a.dx * b.dx + a.dy * b.dy)
                    val lenScore = minOf(a.len + b.len, 8f * r) / (8f * r)
                    val sc = ortho * 2.0 + lenScore
                    if (sc > bestScore) {
                        bestScore = sc
                        bestPair = listOf(a, b)
                    }
                }
            }
            bestPair
        } else {
            branches
        }

        return if (pair.size == 2) {
            val a = pair[0]
            val b = pair[1]
            when {
                a.isOuter && !b.isOuter -> Pair(a, b)
                b.isOuter && !a.isOuter -> Pair(b, a)
                else -> {
                    val distA = sampleBallContrast(cx, cy, r, a, buf, rowStride, pixelStride, imgW, imgH, x0, y0, felt)
                    val distB = sampleBallContrast(cx, cy, r, b, buf, rowStride, pixelStride, imgW, imgH, x0, y0, felt)
                    when {
                        distA > distB + 45.0 -> Pair(a, b)
                        distB > distA + 45.0 -> Pair(b, a)
                        along(a) >= along(b) -> Pair(a, b)
                        else -> Pair(b, a)
                    }
                }
            }
        } else {
            val p = pair[0]
            if (p.isOuter || along(p) > 0.55) Pair(p, null) else Pair(null, p)
        }
    }

    /** Measures mean RGB L1 distance to the median felt color at t = 2*r, offset +/- 0.5*r off the white line. */
    private fun sampleBallContrast(
        cx: Float, cy: Float, r: Float, p: Peak,
        buf: ByteBuffer, rowStride: Int, pixelStride: Int,
        imgW: Int, imgH: Int, x0: Int, y0: Int, felt: IntArray
    ): Double {
        val bx = cx + p.dx * (2.0 * r)
        val by = cy + p.dy * (2.0 * r)
        val perpX = -p.dy * (0.5 * r)
        val perpY = p.dx * (0.5 * r)
        var sum = 0.0
        var cnt = 0
        for (sign in floatArrayOf(-1f, 1f)) {
            val gxCenter = bx + perpX * sign
            val gyCenter = by + perpY * sign
            for (d in intArrayOf(-1, 0, 1)) {
                val px = (x0 + (gxCenter + p.dx * d) * step).roundToInt()
                val py = (y0 + (gyCenter + p.dy * d) * step).roundToInt()
                if (px in 0 until imgW && py in 0 until imgH) {
                    val idx = py * rowStride + px * pixelStride
                    val rr = buf.get(idx).toInt() and 0xFF
                    val gg = buf.get(idx + 1).toInt() and 0xFF
                    val bb = buf.get(idx + 2).toInt() and 0xFF
                    sum += abs(rr - felt[0]) + abs(gg - felt[1]) + abs(bb - felt[2])
                    cnt++
                }
            }
        }
        return if (cnt == 0) 0.0 else sum / cnt
    }

    private fun buildBranch(cx: Float, cy: Float, p: Peak): Branch {
        val (ux, uy) = refineBranch(cx, cy, p)
        return Branch(ux, uy, p.endT * step)
    }

    /** Sub-degree PCA direction refinement along the branch corridor. */
    private fun refineBranch(cx: Float, cy: Float, p: Peak): Pair<Float, Float> {
        val pdx = p.dx.toFloat()
        val pdy = p.dy.toFloat()
        if (p.len < 10f) return Pair(pdx, pdy)

        val xMin = maxOf(0, (minOf(cx + pdx * p.startT, cx + pdx * p.endT) - 4f).toInt())
        val xMax = minOf(gw - 1, (maxOf(cx + pdx * p.startT, cx + pdx * p.endT) + 4f).toInt())
        val yMin = maxOf(0, (minOf(cy + pdy * p.startT, cy + pdy * p.endT) - 4f).toInt())
        val yMax = minOf(gh - 1, (maxOf(cy + pdy * p.startT, cy + pdy * p.endT) + 4f).toInt())

        var cnt = 0
        var sx = 0.0
        var sy = 0.0
        for (yy in yMin..yMax) {
            val rowOff = yy * gw
            val ry = yy - cy
            for (xx in xMin..xMax) {
                if (!mask[rowOff + xx]) continue
                val rx = xx - cx
                val t = rx * pdx + ry * pdy
                if (t < p.startT || t > p.endT) continue
                val perp = abs(-rx * pdy + ry * pdx)
                if (perp <= 2.5f) {
                    sx += xx
                    sy += yy
                    cnt++
                }
            }
        }
        if (cnt < 10) return Pair(pdx, pdy)

        val mx = sx / cnt
        val my = sy / cnt
        var cxx = 0.0
        var cyy = 0.0
        var cxy = 0.0
        for (yy in yMin..yMax) {
            val rowOff = yy * gw
            val ry = yy - cy
            for (xx in xMin..xMax) {
                if (!mask[rowOff + xx]) continue
                val rx = xx - cx
                val t = rx * pdx + ry * pdy
                if (t < p.startT || t > p.endT) continue
                if (abs(-rx * pdy + ry * pdx) <= 2.5f) {
                    val dx = xx - mx
                    val dy = yy - my
                    cxx += dx * dx
                    cyy += dy * dy
                    cxy += dx * dy
                }
            }
        }
        val trace = cxx + cyy
        val det = cxx * cyy - cxy * cxy
        val disc = sqrt(maxOf(0.0, trace * trace * 0.25 - det))
        val l1 = trace * 0.5 + disc
        val l2 = trace * 0.5 - disc
        if (l1 / maxOf(l2, 0.25) < 6.0) return Pair(pdx, pdy)

        val theta = 0.5 * atan2(2.0 * cxy, cxx - cyy)
        var ux = cos(theta)
        var uy = sin(theta)
        if (ux * p.dx + uy * p.dy < 0.0) {
            ux = -ux
            uy = -uy
        }
        if (abs(angDiff(atan2(uy, ux), p.angle)) > 8.0 * PI / 180.0) {
            return Pair(pdx, pdy)
        }
        return Pair(ux.toFloat(), uy.toFloat())
    }

    private fun angDiff(a: Double, b: Double): Double {
        var d = a - b
        while (d > PI) d -= 2.0 * PI
        while (d < -PI) d += 2.0 * PI
        return d
    }
}

/** Exponential moving average smoother for the ghost-ball circle and both outgoing branch directions. */
class Smoother(private val alpha: Float = 0.35f) {
    private class Slot {
        var dx = 0f; var dy = 0f; var start = 0f; var has = false; var misses = 0
    }

    private val obj = Slot()
    private val cue = Slot()
    private var cx = 0f; private var cy = 0f; private var rad = 0f
    private var has = false
    private var misses = 0

    fun reset() {
        has = false
        misses = 0
        obj.has = false
        obj.misses = 0
        cue.has = false
        cue.misses = 0
    }

    fun update(d: Detection?): Detection? {
        if (d == null) {
            if (++misses >= 3) {
                reset()
                return null
            }
            return if (has) current() else null
        }
        misses = 0
        if (!has || hypot(d.cx - cx, d.cy - cy) > 100f) {
            cx = d.cx; cy = d.cy; rad = d.radius; has = true
            obj.has = false; obj.misses = 0
            cue.has = false; cue.misses = 0
        } else {
            cx += alpha * (d.cx - cx)
            cy += alpha * (d.cy - cy)
            rad += alpha * (d.radius - rad)
        }
        blend(obj, d.obj)
        blend(cue, d.cue)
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
            s.dx += alpha * (b.dx - s.dx)
            s.dy += alpha * (b.dy - s.dy)
            val l = sqrt(s.dx * s.dx + s.dy * s.dy)
            if (l > 1e-6f) {
                s.dx /= l
                s.dy /= l
            }
            s.start += alpha * (b.startPx - s.start)
        }
    }

    private fun current(): Detection? {
        fun out(s: Slot) = if (s.has) Branch(s.dx, s.dy, s.start) else null
        val o = out(obj)
        val c = out(cue)
        if (o == null && c == null) return null
        return Detection(cx, cy, rad, o, c)
    }
}
