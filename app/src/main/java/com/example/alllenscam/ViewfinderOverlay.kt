package com.example.alllenscam

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.SystemClock
import android.view.View

/** Grid, crop-to-aspect guides and the tap-to-focus ring, drawn on top of the preview. */
class ViewfinderOverlay(ctx: Context, private val tv: View) : View(ctx) {

    var grid = false
        set(v) { field = v; invalidate() }

    /** Final photo width/height (portrait). The preview is 3:4; other ratios dim the cropped-away part. */
    var aspect = 0.75f
        set(v) { field = v; invalidate() }

    private var fx = 0f
    private var fy = 0f
    private var ft = 0L
    private val d = resources.displayMetrics.density

    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(120, 255, 255, 255)
        strokeWidth = 1.5f * d
        style = Paint.Style.STROKE
    }
    private val dimPaint = Paint().apply { color = Color.argb(170, 0, 0, 0) }
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(255, 213, 79)
        style = Paint.Style.STROKE
        strokeWidth = 2.5f * d
    }

    fun showFocus(x: Float, y: Float) {
        fx = x
        fy = y
        ft = SystemClock.uptimeMillis()
        invalidate()
    }

    override fun onDraw(c: Canvas) {
        if (tv.width == 0 || tv.height == 0) return
        val l = tv.left.toFloat()
        val t = tv.top.toFloat()
        val r = tv.right.toFloat()
        val b = tv.bottom.toFloat()
        val vw = r - l
        val vh = b - t

        // crop guides
        var cl = l
        var ct = t
        var cr = r
        var cb = b
        if (aspect > vw / vh + 0.01f) {
            val th = vw / aspect
            val m = (vh - th) / 2f
            c.drawRect(l, t, r, t + m, dimPaint)
            c.drawRect(l, b - m, r, b, dimPaint)
            ct = t + m; cb = b - m
        } else if (aspect < vw / vh - 0.01f) {
            val tw = vh * aspect
            val m = (vw - tw) / 2f
            c.drawRect(l, t, l + m, b, dimPaint)
            c.drawRect(r - m, t, r, b, dimPaint)
            cl = l + m; cr = r - m
        }

        if (grid) {
            val w3 = (cr - cl) / 3f
            val h3 = (cb - ct) / 3f
            for (i in 1..2) {
                c.drawLine(cl + w3 * i, ct, cl + w3 * i, cb, linePaint)
                c.drawLine(cl, ct + h3 * i, cr, ct + h3 * i, linePaint)
            }
        }

        // focus ring: shrinks in, holds, then fades
        val age = SystemClock.uptimeMillis() - ft
        if (ft != 0L && age < 1600) {
            val k = (age / 250f).coerceIn(0f, 1f)
            val radius = (46f - 14f * k) * d
            val alpha = if (age < 1100) 255 else (255 * (1600 - age) / 500).toInt().coerceIn(0, 255)
            ringPaint.alpha = alpha
            c.drawCircle(fx, fy, radius, ringPaint)
            postInvalidateOnAnimation()
        }
    }
}
