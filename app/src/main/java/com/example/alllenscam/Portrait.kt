package com.example.alllenscam

import android.graphics.Bitmap
import kotlin.math.max
import kotlin.math.min

/**
 * Portrait-mode renderer: given a person mask, blurs the background with a depth-like falloff
 * and bokeh-style highlights.
 *
 * Without a depth sensor, "depth" is approximated by distance from the subject: pixels right
 * next to the person get a mild blur, pixels far away get a strong one.
 */
object Portrait {

    /** Longest side of the working copy used for masks and blurring. */
    const val WORK = 1000

    fun workSize(w: Int, h: Int): Pair<Int, Int> {
        val s = if (max(w, h) > WORK) WORK.toFloat() / max(w, h) else 1f
        return Pair(max(8, (w * s).toInt()), max(8, (h * s).toInt()))
    }

    /**
     * @param mask foreground confidence 0..1 at work size (sw x sh), or null/empty if no subject.
     * @return the composited bitmap, or null when no usable subject was found.
     */
    fun render(src: Bitmap, mask: FloatArray, sw: Int, sh: Int, strength: Float = 1f): Bitmap? {
        val n = sw * sh
        if (mask.size != n) return null

        // 1. clean mask
        val m = FloatArray(n) { smooth(mask[it], 0.35f, 0.75f) }
        var area = 0f
        for (v in m) area += v
        area /= n
        if (area < 0.03f || area > 0.9f) return null
        val tmp = FloatArray(n)
        repeat(2) { boxBlur(m, tmp, sw, sh, 2) }               // feather edges

        // 2. depth proxy: far from subject = 1
        val near = m.copyOf()
        val big = max(sw, sh) / 10
        repeat(3) { boxBlur(near, tmp, sw, sh, big) }
        val far = FloatArray(n) { (1.35f * (1f - near[it]) - 0.15f).coerceIn(0f, 1f) }

        // 3. working-size colour planes, weighted for bokeh highlights, background only
        val small = Bitmap.createScaledBitmap(src, sw, sh, true)
        val px = IntArray(n)
        small.getPixels(px, 0, sw, 0, 0, sw, sh)
        if (small !== src) small.recycle()
        val r = FloatArray(n)
        val g = FloatArray(n)
        val b = FloatArray(n)
        val wt = FloatArray(n)
        for (i in 0 until n) {
            val c = px[i]
            val rr = ((c shr 16) and 0xFF) / 255f
            val gg = ((c shr 8) and 0xFF) / 255f
            val bb = (c and 0xFF) / 255f
            val luma = 0.299f * rr + 0.587f * gg + 0.114f * bb
            val hi = max(0f, (luma - 0.82f) / 0.18f)
            val w = (1f + 5f * hi * hi) * (1f - smooth(m[i], 0.2f, 0.7f)) // bright spots bloom; subject excluded
            wt[i] = w
            r[i] = rr * w; g[i] = gg * w; b[i] = bb * w
        }

        val r2 = max(3f, 0.016f * max(sw, sh) * strength).toInt()
        val r1 = max(2, (r2 * 0.35f).toInt())
        val bgR = FloatArray(n); val bgG = FloatArray(n); val bgB = FloatArray(n)
        val chans = arrayOf(r, g, b, wt)
        val lo = Array(4) { FloatArray(n) }
        val hi = Array(4) { FloatArray(n) }
        for (c in 0 until 4) {
            System.arraycopy(chans[c], 0, lo[c], 0, n)
            System.arraycopy(chans[c], 0, hi[c], 0, n)
            repeat(3) { boxBlur(lo[c], tmp, sw, sh, r1) }
            repeat(3) { boxBlur(hi[c], tmp, sw, sh, r2) }
        }
        for (i in 0 until n) {
            val f = far[i]
            val w1 = lo[3][i]
            val w2 = hi[3][i]
            // normalise each blur level by its own weight, then mix by distance
            val o = px[i]
            val or = ((o shr 16) and 0xFF) / 255f
            val og = ((o shr 8) and 0xFF) / 255f
            val ob = (o and 0xFF) / 255f
            val r1v = if (w1 > 1e-3f) lo[0][i] / w1 else or
            val g1v = if (w1 > 1e-3f) lo[1][i] / w1 else og
            val b1v = if (w1 > 1e-3f) lo[2][i] / w1 else ob
            val r2v = if (w2 > 1e-3f) hi[0][i] / w2 else or
            val g2v = if (w2 > 1e-3f) hi[1][i] / w2 else og
            val b2v = if (w2 > 1e-3f) hi[2][i] / w2 else ob
            bgR[i] = r1v + (r2v - r1v) * f
            bgG[i] = g1v + (g2v - g1v) * f
            bgB[i] = b1v + (b2v - b1v) * f
        }

        // 4. composite at full resolution with bilinear sampling of the small planes
        val W = src.width
        val H = src.height
        val out = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888)
        val row = IntArray(W)
        val x0 = IntArray(W)
        val x1 = IntArray(W)
        val xw = FloatArray(W)
        for (x in 0 until W) {
            val fx = ((x + 0.5f) * sw / W - 0.5f).coerceIn(0f, (sw - 1).toFloat())
            x0[x] = fx.toInt(); x1[x] = min(sw - 1, x0[x] + 1); xw[x] = fx - x0[x]
        }
        for (y in 0 until H) {
            src.getPixels(row, 0, W, 0, y, W, 1)
            val fy = ((y + 0.5f) * sh / H - 0.5f).coerceIn(0f, (sh - 1).toFloat())
            val y0 = fy.toInt()
            val y1 = min(sh - 1, y0 + 1)
            val yw = fy - y0
            val a0 = y0 * sw
            val a1 = y1 * sw
            for (x in 0 until W) {
                val i00 = a0 + x0[x]; val i01 = a0 + x1[x]
                val i10 = a1 + x0[x]; val i11 = a1 + x1[x]
                val wx = xw[x]
                val mv = bil(m, i00, i01, i10, i11, wx, yw)
                if (mv >= 0.995f) continue            // pure subject: keep original pixel
                val br = bil(bgR, i00, i01, i10, i11, wx, yw)
                val bg = bil(bgG, i00, i01, i10, i11, wx, yw)
                val bb = bil(bgB, i00, i01, i10, i11, wx, yw)
                val c = row[x]
                val or = ((c shr 16) and 0xFF)
                val og = ((c shr 8) and 0xFF)
                val ob = (c and 0xFF)
                val rr = (or * mv + br * 255f * (1f - mv)).toInt().coerceIn(0, 255)
                val gg = (og * mv + bg * 255f * (1f - mv)).toInt().coerceIn(0, 255)
                val bl = (ob * mv + bb * 255f * (1f - mv)).toInt().coerceIn(0, 255)
                row[x] = (0xFF shl 24) or (rr shl 16) or (gg shl 8) or bl
            }
            out.setPixels(row, 0, W, 0, y, W, 1)
        }
        return out
    }

    private fun bil(a: FloatArray, i00: Int, i01: Int, i10: Int, i11: Int, wx: Float, wy: Float): Float {
        val t = a[i00] * (1f - wx) + a[i01] * wx
        val u = a[i10] * (1f - wx) + a[i11] * wx
        return t * (1f - wy) + u * wy
    }

    private fun smooth(v: Float, e0: Float, e1: Float): Float {
        val t = ((v - e0) / (e1 - e0)).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }

    /** In-place separable box blur using running sums (edge pixels are clamped). */
    fun boxBlur(a: FloatArray, tmp: FloatArray, w: Int, h: Int, r: Int) {
        if (r <= 0) return
        val inv = 1f / (2 * r + 1)
        for (y in 0 until h) {
            val o = y * w
            var s = 0f
            for (k in -r..r) s += a[o + k.coerceIn(0, w - 1)]
            for (x in 0 until w) {
                tmp[o + x] = s * inv
                s += a[o + min(w - 1, x + r + 1)] - a[o + max(0, x - r)]
            }
        }
        for (x in 0 until w) {
            var s = 0f
            for (k in -r..r) s += tmp[k.coerceIn(0, h - 1) * w + x]
            for (y in 0 until h) {
                a[y * w + x] = s * inv
                s += tmp[min(h - 1, y + r + 1) * w + x] - tmp[max(0, y - r) * w + x]
            }
        }
    }
}
