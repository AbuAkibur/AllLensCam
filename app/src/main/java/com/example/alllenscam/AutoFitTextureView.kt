package com.example.alllenscam

import android.content.Context
import android.view.TextureView

/** TextureView that letterboxes itself to a given aspect ratio. */
class AutoFitTextureView(context: Context) : TextureView(context) {
    private var rw = 0
    private var rh = 0

    fun setAspectRatio(w: Int, h: Int) {
        rw = w
        rh = h
        requestLayout()
    }

    override fun onMeasure(widthSpec: Int, heightSpec: Int) {
        val w = MeasureSpec.getSize(widthSpec)
        val h = MeasureSpec.getSize(heightSpec)
        if (rw == 0 || rh == 0) {
            setMeasuredDimension(w, h)
        } else if (w * rh < h * rw) {
            setMeasuredDimension(w, w * rh / rw)
        } else {
            setMeasuredDimension(h * rw / rh, h)
        }
    }
}
