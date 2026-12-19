package com.example.alllenscam

import android.graphics.Bitmap
import android.graphics.Matrix
import android.media.Image
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** Tunables chosen per shot by the camera controller. */
data class HdrParams(
    /** Digital gain (gamma domain) that brightens deliberately under-exposed frames. */
    val preGain: Float = 1f,
    /** Strength of the local shadow lift. */
    val shadow: Float = 0.5f,
    val sat: Float = 1.1f,
    val sharpen: Float = 0.6f
)

/**
 * Open multi-frame merge in the spirit of Google's HDR+ (not a copy of it):
 *
 *  1. Burst frames are deliberately under-exposed (protects highlights, same idea as HDR+).
 *  2. The first frame is the reference. Every other frame is aligned with a global search
 *     (coarse 1/8 scale, then full-res), then refined per 32x32 tile, so parallax and
 *     small rotations are handled too.
 *  3. Frames are averaged per pixel with a robust weight whose threshold is measured from the
 *     data (median frame difference), so moving subjects are rejected instead of ghosting.
 *  4. Local tone mapping: a heavily blurred "base layer" drives a per-pixel gain that lifts
 *     shadows while leaving local detail intact; the extra gain from under-exposure is rolled
 *     off smoothly in the highlights so nothing clips.
 *  5. Mild saturation boost and unsharp mask.
 *
 * Frames are merged as they arrive, so only the reference and the accumulators stay in RAM.
 */
class BurstMerger(
    private val w: Int,
    private val h: Int,
    iso: Int,
    private val params: HdrParams = HdrParams()
) {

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
        val g = align(f)
        val sd = estimateDiffSigma(f, g[0], g[1])
        val t1 = (sd * 1.8f).toInt().coerceAtLeast(3)
        val t2 = (sd * 4.5f).toInt().coerceAtLeast(t1 + 4)
        mergeTiles(f, g[0], g[1], t1, t2)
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

    /** Global alignment. Returns (dx, dy) such that alt(x+dx, y+dy) ~ ref(x, y). */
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

    /** Best +-2 px offset of one tile relative to the global shift (writes into [out]). */
    private fun tileOffset(f: Frame, x0: Int, y0: Int, x1: Int, y1: Int, gx: Int, gy: Int, out: IntArray) {
        val ry = ref!!.y
        val fy = f.y
        var best = Long.MAX_VALUE
        var bx = 0
        var by = 0
        for (oy in -2..2) {
            for (ox in -2..2) {
                val dx = gx + ox
                val dy = gy + oy
                var sad = 0L
                var cnt = 0
                var y = y0
                while (y < y1) {
                    val ay = y + dy
                    if (ay in 0 until h) {
                        val ro = y * w
                        val ao = ay * w + dx
                        var x = x0
                        while (x < x1) {
                            val ax = x + dx
                            if (ax in 0 until w) {
                                sad += abs((ry[ro + x].toInt() and 0xFF) - (fy[ao + x].toInt() and 0xFF))
                                cnt++
                            }
                            x += 2
                        }
                    }
                    y += 2
                }
                if (cnt == 0) continue
                // small bias towards the global shift so flat tiles do not wander
                val score = sad * 16 / cnt + (abs(ox) + abs(oy)) * 8
                if (score < best) {
                    best = score; bx = ox; by = oy
                }
            }
        }
        out[0] = gx + bx
        out[1] = gy + by
    }

    /** Robust std-dev of (ref - alt) from the median absolute difference. */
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

    // ---------------------------------------------------------------- merging

    private fun mergeTiles(f: Frame, gx: Int, gy: Int, t1: Int, t2: Int) {
        val tile = 32
        val rows = (h + tile - 1) / tile
        // Tile rows touch disjoint pixels, so they can run on all CPU cores at once.
        java.util.stream.IntStream.range(0, rows).parallel().forEach { r ->
            val off = IntArray(2)
            val ty = r * tile
            val ty1 = min(h, ty + tile)
            var tx = 0
            while (tx < w) {
                val tx1 = min(w, tx + tile)
                tileOffset(f, tx, ty, tx1, ty1, gx, gy, off)
                blendRegion(f, tx, ty, tx1, ty1, off[0], off[1], t1, t2)
                tx += tile
            }
        }
    }

    private fun blendRegion(f: Frame, rx0: Int, ry0: Int, rx1: Int, ry1: Int, dx: Int, dy: Int, t1: Int, t2: Int) {
        val ry = ref!!.y
        val aY = accY!!
        val wy = wY!!
        val aU = accU!!
        val aV = accV!!
        val wc = wC!!
        val y0 = max(ry0, -dy)
        val y1 = min(ry1, h - dy)
        val x0 = max(rx0, -dx)
        val x1 = min(rx1, w - dx)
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

    private fun collapse(): Planes {
        val aY = accY!!
        val wy = wY!!
        val aU = accU!!
        val aV = accV!!
        val wc = wC!!
        val y = ByteArray(w * h)
        for (i in y.indices) {
            val wt = wy[i].toInt()
            y[i] = ((aY[i] + wt / 2) / wt).coerceIn(0, 255).toByte()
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

    /** Smooth low-resolution luminance used as the tone-mapping base layer. */
    private class Base(val data: FloatArray, val bw: Int, val bh: Int, val block: Int)

    private fun buildBase(y: ByteArray): Base {
        val bs = 16
        val bw = (w + bs - 1) / bs
        val bh = (h + bs - 1) / bs
        val base = FloatArray(bw * bh)
        for (j in 0 until bh) {
            for (i in 0 until bw) {
                var s = 0
                var n = 0
                val yEnd = min(h, (j + 1) * bs)
                val xEnd = min(w, (i + 1) * bs)
                var yy = j * bs
                while (yy < yEnd) {
                    var xx = i * bs
                    while (xx < xEnd) {
                        s += y[yy * w + xx].toInt() and 0xFF
                        n++
                        xx += 2
                    }
                    yy += 2
                }
                base[j * bw + i] = s.toFloat() / max(1, n)
            }
        }
        // two 3x3 box passes -> wide, smooth base layer (no halos around edges)
        var src = base
        repeat(2) {
            val dst = FloatArray(bw * bh)
            for (j in 0 until bh) {
                for (i in 0 until bw) {
                    var s = 0f
                    var c = 0
                    for (dj in -1..1) for (di in -1..1) {
                        val jj = j + dj
                        val ii = i + di
                        if (jj in 0 until bh && ii in 0 until bw) {
                            s += src[jj * bw + ii]; c++
                        }
                    }
                    dst[j * bw + i] = s / c
                }
            }
            src = dst
        }
        return Base(src, bw, bh, bs)
    }

    /** Produces the final, upright bitmap. [orientation] is SENSOR_ORIENTATION (clockwise degrees). */
    fun finish(orientation: Int): Bitmap {
        check(framesMerged > 0) { "No frames received" }
        val p = collapse()
        val y = p.y
        val base = buildBase(y)

        // bilinear sampling tables for the base layer
        val bx0 = IntArray(w)
        val bx1 = IntArray(w)
        val bwt = FloatArray(w)
        for (x in 0 until w) {
            val fx = ((x + 0.5f) / base.block - 0.5f).coerceIn(0f, (base.bw - 1).toFloat())
            val i0 = fx.toInt()
            bx0[x] = i0
            bx1[x] = min(base.bw - 1, i0 + 1)
            bwt[x] = fx - i0
        }

        val pre = params.preGain
        val lMax = 255f * pre
        val knee = 190f
        val rollA = if (lMax > 255f) (lMax - knee) / (255f - knee) - 1f else 0f
        val k = params.sharpen

        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val row = IntArray(w)
        for (yy in 0 until h) {
            val ro = yy * w
            val up = if (yy > 0) ro - w else ro
            val dn = if (yy < h - 1) ro + w else ro
            val co = (yy shr 1) * cw
            val fy = ((yy + 0.5f) / base.block - 0.5f).coerceIn(0f, (base.bh - 1).toFloat())
            val j0 = fy.toInt()
            val j1 = min(base.bh - 1, j0 + 1)
            val wyv = fy - j0
            for (x in 0 until w) {
                val c = y[ro + x].toInt() and 0xFF
                val l = y[ro + (if (x > 0) x - 1 else x)].toInt() and 0xFF
                val r = y[ro + (if (x < w - 1) x + 1 else x)].toInt() and 0xFF
                val u = y[up + x].toInt() and 0xFF
                val d = y[dn + x].toInt() and 0xFF
                val blur = (4 * c + l + r + u + d) * 0.125f
                val sharp = c + k * (c - blur)

                // local tone mapping gain from the smooth base layer
                val i0 = bx0[x]
                val i1 = bx1[x]
                val wx = bwt[x]
                val top = base.data[j0 * base.bw + i0] * (1f - wx) + base.data[j0 * base.bw + i1] * wx
                val bot = base.data[j1 * base.bw + i0] * (1f - wx) + base.data[j1 * base.bw + i1] * wx
                val b = (top * (1f - wyv) + bot * wyv) / 255f
                val g = 1f + params.shadow * (1f - b) * (1f - b)

                var lum = sharp * g * pre
                if (rollA > 0f && lum > knee) {
                    val uu = min(1f, (lum - knee) / (lMax - knee))
                    lum = knee + (255f - knee) * uu * (1f + rollA) / (1f + rollA * uu)
                }
                val ci = co + (x shr 1)
                val cg = params.sat * (1f + (g * pre - 1f) * 0.5f).coerceIn(0.8f, 1.5f)
                val cu = ((p.u[ci].toInt() and 0xFF) - 128) * cg
                val cv = ((p.v[ci].toInt() and 0xFF) - 128) * cg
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
