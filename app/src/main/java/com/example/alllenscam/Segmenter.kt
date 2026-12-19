package com.example.alllenscam

import android.graphics.Bitmap
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.segmentation.Segmentation
import com.google.mlkit.vision.segmentation.selfie.SelfieSegmenterOptions
import java.util.concurrent.TimeUnit

/** Runs ML Kit person segmentation (on-device, model bundled in the APK) and applies [Portrait]. */
object Segmenter {

    /** Returns the portrait-processed bitmap, or null if no person was found / segmentation failed. */
    fun portrait(src: Bitmap): Bitmap? {
        val (sw, sh) = Portrait.workSize(src.width, src.height)
        val small = Bitmap.createScaledBitmap(src, sw, sh, true)
        val options = SelfieSegmenterOptions.Builder()
            .setDetectorMode(SelfieSegmenterOptions.SINGLE_IMAGE_MODE)
            .build()
        val segmenter = Segmentation.getClient(options)
        try {
            val mask = Tasks.await(segmenter.process(InputImage.fromBitmap(small, 0)), 30, TimeUnit.SECONDS)
            val mw = mask.width
            val mh = mask.height
            val buf = mask.buffer
            buf.rewind()
            val raw = FloatArray(mw * mh)
            for (i in raw.indices) raw[i] = buf.float
            val m = if (mw == sw && mh == sh) raw else FloatArray(sw * sh) { i ->
                val x = (i % sw) * mw / sw
                val y = (i / sw) * mh / sh
                raw[y * mw + x]
            }
            return Portrait.render(src, m, sw, sh)
        } finally {
            segmenter.close()
            if (small !== src) small.recycle()
        }
    }
}
