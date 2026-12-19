package com.example.alllenscam

import android.graphics.Bitmap
import android.graphics.Matrix
import android.media.Image
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Open multi-frame merge, in the spirit of (but NOT identical to) Google's HDR+.
 *
 *  1. The first frame of the burst is the reference.
 *  2. Every other frame is aligned to it (coarse 1/8-scale search, then full-res refinement).
 *  3. Frames are averaged per pixel with a robust weight: pixels that differ from the reference
 *     by more than the sensor-noise level (moving subjects, bad alignment) are rejected, so
 *     there is no ghosting, only less noise.
 *  4. Shadow-lifting tone curve, mild saturation boost and unsharp mask.
 *
 * Frames are merged as they arrive (streaming), so only the reference + accumulators stay in RAM.
 */
class BurstMerger(private val w: Int, private val h: Int, iso: Int) {

    private class Frame(val y: ByteArray, val u: ByteArray, val v: ByteArray)

    private val cw = (w + 1) / 2
    private val ch = (h + 1) / 2
    private val sw = w / 8
    private val sh = h / 8

    private var ref: Frame? = null
    private var refSmall: ByteArray? = null
    private var accY: IntArray? = null
    private var wY: ShortArray? = null
    private var accU: IntArray? = null
    private var accV: IntArray? = null
    private var wC: ShortArray? = null

    var framesMerged = 0
        private set

    // ISO only gives a prior for the noise level; the real threshold is measured per frame
    // from the data (see estimateDiffSigma) so it adapts to the actual scene and lens.
    private val priorSigma = (2f + iso / 150f).coerceIn(3f, 16f)

    // ------------------------------------------------------------------ input

    fun add(img: Image) {
        if (img.width != w || img.height != h) return
        val f = extract(img)
        if (ref == null) {
            ref = f
            refSmall = small(f.y)
            accY = IntArray(w * h) { (f.y[it].toInt() and 0xFF) * 256 }
            wY = ShortArray(w * h) { 256 }
            accU = IntArray(cw * ch) { (f.u[it].toInt() and 0xFF) * 256 }
            accV = IntArray(cw * ch) { (f.v[it].toInt() and 0xFF) * 256 }
            wC = ShortArray(cw * ch) { 256 }
            framesMerged = 1
            return
        }
        val (dx, dy) = align(f)
        blend(f, dx, dy)
        framesMerged++
    }

    private fun extract(img: Image): Frame {
        val yp = img.planes[0]
        val up = img.planes[1]
        val vp = img.planes[2]
        val y = ByteArray(w * h)
        val yb = yp.buffer
        for (row in 0 until h) {
            yb.position(row * yp.rowStride)
            yb.get(y, row * w, w)
        }
        val u = ByteArray(cw * ch)
        val v = ByteArray(cw * ch)
        val ub = up.buffer
        val vb = vp.buffer
        for (row in 0 until ch) {
            val uo = row * up.rowStride
            val vo = row * vp.rowStride
            for (col in 0 until cw) {
                u[row * cw + col] = ub.get(uo + col * up.pixelStride)
                v[row * cw + col] = vb.get(vo + col * vp.pixelStride)
            }
        }
        return Frame(y, u, v)
    }

    // -------------------------------------------------------------- alignment

    private fun small(y: ByteArray): ByteArray {
        val o = ByteArray(sw * sh)
        for (j in 0 until sh) {
            for (i in 0 until sw) {
                var s = 0
                val base = j * 8 * w + i * 8
                for (yy in 0 until 8) {
                    val r = base + yy * w
                    for (xx in 0 until 8) s += y[r + xx].toInt() and 0xFF
                }
                o[j * sw + i] = (s shr 6).toByte()
            }
        }
        return o
    }

    /** Returns (dx, dy) such that alt(x+dx, y+dy) ~ ref(x, y). */
    private fun align(f: Frame): IntArray {
        val r = refSmall!!
        val a = small(f.y)
        val range = 5
        var best = Long.MAX_VALUE
        var bx = 0
        var by = 0
        for (sy in -range..range) {
            for (sx in -range..range) {
                var sad = 0L
                var y = range
                while (y < sh - range) {
                    val ro = y * sw
                    val ao = (y + sy) * sw + sx
                    var x = range
                    while (x < sw - range) {
                        sad += abs((r[ro + x].toInt() and 0xFF) - (a[ao + x].toInt() and 0xFF))
                        x += 2
                    }
                    y += 2
                }
                if (sad < best) {
                    best = sad; bx = sx; by = sy
                }
            }
        }

        // full-resolution refinement around the coarse estimate (sparse sampling)
        val ry = ref!!.y
        val fy = f.y
        val cx = bx * 8
        val cy = by * 8
        val m = 64
        val step = 7
        var best2 = Long.MAX_VALUE
        var rx = cx
        var rY = cy
        for (dy in cy - 6..cy + 6) {
            for (dx in cx - 6..cx + 6) {
                var sad = 0L
                var y = m
                while (y < h - m) {
                    val ro = y * w
                    val ao = (y + dy) * w + dx
                    var x = m
                    while (x < w - m) {
                        sad += abs((ry[ro + x].toInt() and 0xFF) - (fy[ao + x].toInt() and 0xFF))
                        x += step
                    }
                    y += step
                }
                if (sad < best2) {
                    best2 = sad; rx = dx; rY = dy
                }
            }
        }
        return intArrayOf(rx, rY)
    }

    // ---------------------------------------------------------------- merging

    /**
     * Robust estimate of the std-dev of (ref - alt) from the median absolute difference.
     * Moving objects are outliers, so they barely move the median.
     */
    private fun estimateDiffSigma(f: Frame, dx: Int, dy: Int): Float {
        val ry = ref!!.y
        val hist = IntArray(256)
        var n = 0
        var y = max(0, -dy)
        while (y < min(h, h - dy)) {
            var x = max(0, -dx)
            while (x < min(w, w - dx)) {
                val d = abs((ry[y * w + x].toInt() and 0xFF) - (f.y[(y + dy) * w + x + dx].toInt() and 0xFF))
                hist[d]++
                n++
                x += 5
            }
            y += 5
        }
        if (n == 0) return priorSigma * 1.41f
        var acc = 0
        var med = 0
        while (med < 255 && acc + hist[med] < n / 2) { acc += hist[med]; med++ }
        return max(med / 0.6745f, priorSigma * 0.7f).coerceIn(2f, 40f)
    }

    private fun blend(f: Frame, dx: Int, dy: Int) {
        val sd = estimateDiffSigma(f, dx, dy)
        val t1 = (sd * 1.8f).toInt().coerceAtLeast(3)
        val t2 = (sd * 4.5f).toInt().coerceAtLeast(t1 + 4)
        val ry = ref!!.y
        val aY = accY!!
        val wy = wY!!
        val aU = accU!!
        val aV = accV!!
        val wc = wC!!
        val y0 = max(0, -dy)
        val y1 = min(h, h - dy)
        val x0 = max(0, -dx)
        val x1 = min(w, w - dx)
        val span = t2 - t1
        for (y in y0 until y1) {
            val ro = y * w
            val ao = (y + dy) * w + dx
            val chromaRow = (y and 1) == 0
            for (x in x0 until x1) {
                val a = f.y[ao + x].toInt() and 0xFF
                val d = abs((ry[ro + x].toInt() and 0xFF) - a)
                val wt = if (d <= t1) 256 else if (d >= t2) 0 else 256 * (t2 - d) / span
                if (wt == 0) continue
                val i = ro + x
                aY[i] += a * wt
                wy[i] = (wy[i] + wt).toShort()
                if (chromaRow && (x and 1) == 0) {
                    val ay = (y + dy) shr 1
                    val ax = (x + dx) shr 1
                    if (ay < ch && ax < cw) {
                        val ci = (y shr 1) * cw + (x shr 1)
                        val aci = ay * cw + ax
                        aU[ci] += (f.u[aci].toInt() and 0xFF) * wt
                        aV[ci] += (f.v[aci].toInt() and 0xFF) * wt
                        wc[ci] = (wc[ci] + wt).toShort()
                    }
                }
            }
        }
    }

    // ----------------------------------------------------------------- output

    private class Planes(val y: ByteArray, val u: ByteArray, val v: ByteArray)

    /** Divide accumulators by weights, apply the tone curve, then free the big arrays. */
    private fun collapse(): Planes {
        val aY = accY!!
        val wy = wY!!
        val aU = accU!!
        val aV = accV!!
        val wc = wC!!
        val shadow = if (framesMerged > 1) 0.45f else 0.2f
        val lut = IntArray(256) { v ->
            val t = v / 255f
            (255f * (1f + shadow) * t / (1f + shadow * t)).roundToInt().coerceIn(0, 255)
        }
        val y = ByteArray(w * h)
        for (i in y.indices) {
            val wt = wy[i].toInt()
            val v = ((aY[i] + wt / 2) / wt).coerceIn(0, 255)
            y[i] = lut[v].toByte()
        }
        val u = ByteArray(cw * ch)
        val vv = ByteArray(cw * ch)
        for (i in u.indices) {
            val wt = wc[i].toInt()
            u[i] = ((aU[i] + wt / 2) / wt).coerceIn(0, 255).toByte()
            vv[i] = ((aV[i] + wt / 2) / wt).coerceIn(0, 255).toByte()
        }
        accY = null; wY = null; accU = null; accV = null; wC = null
        ref = null
        return Planes(y, u, vv)
    }

    /** Produces the final, upright bitmap. [orientation] is SENSOR_ORIENTATION (clockwise degrees). */
    fun finish(orientation: Int): Bitmap {
        check(framesMerged > 0) { "No frames received" }
        val p = collapse()
        val y = p.y
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val row = IntArray(w)
        val sat = if (framesMerged > 1) 1.12f else 1.05f
        val k = 0.6f // unsharp amount
        for (yy in 0 until h) {
            val ro = yy * w
            val up = if (yy > 0) ro - w else ro
            val dn = if (yy < h - 1) ro + w else ro
            val co = (yy shr 1) * cw
            for (x in 0 until w) {
                val c = y[ro + x].toInt() and 0xFF
                val l = y[ro + (if (x > 0) x - 1 else x)].toInt() and 0xFF
                val r = y[ro + (if (x < w - 1) x + 1 else x)].toInt() and 0xFF
                val u = y[up + x].toInt() and 0xFF
                val d = y[dn + x].toInt() and 0xFF
                val blur = (4 * c + l + r + u + d) * 0.125f
                val lum = c + k * (c - blur)
                val ci = co + (x shr 1)
                val cu = ((p.u[ci].toInt() and 0xFF) - 128) * sat
                val cv = ((p.v[ci].toInt() and 0xFF) - 128) * sat
                val rr = (lum + 1.402f * cv).toInt().coerceIn(0, 255)
                val gg = (lum - 0.344136f * cu - 0.714136f * cv).toInt().coerceIn(0, 255)
                val bb = (lum + 1.772f * cu).toInt().coerceIn(0, 255)
                row[x] = (0xFF shl 24) or (rr shl 16) or (gg shl 8) or bb
            }
            bmp.setPixels(row, 0, w, 0, yy, w, 1)
        }
        if (orientation % 360 == 0) return bmp
        val m = Matrix()
        m.postRotate(orientation.toFloat())
        val rot = Bitmap.createBitmap(bmp, 0, 0, w, h, m, true)
        bmp.recycle()
        return rot
    }
}
