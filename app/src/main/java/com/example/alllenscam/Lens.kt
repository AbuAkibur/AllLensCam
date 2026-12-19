package com.example.alllenscam

import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * One selectable "lens" in the UI.
 *
 * - physicalId != null : a real physical sensor that lives behind a logical multi-camera
 *   (this is how Camera2 exposes ultrawide / main / telephoto on most phones).
 * - physicalId == null : either a standalone camera id, or a zoom-ratio shortcut on a logical
 *   camera (fallback when the vendor hides the physical ids from third-party apps).
 */
data class Lens(
    val title: String,
    val logicalId: String,
    val physicalId: String?,
    val isFront: Boolean,
    val equivMm: Float,
    /** Zoom ratio to request when this lens is a zoom-based shortcut. */
    val zoomRatio: Float,
    /** Field of view relative to the main lens (0.6 = ultrawide, 2 = tele). */
    val relativeZoom: Float
)

object LensCatalog {

    private class Raw(val logical: String, val physical: String?, val equiv: Float)

    private fun equivOf(c: CameraCharacteristics): Float {
        val f = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull() ?: return 0f
        val s = c.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE) ?: return 0f
        val diag = hypot(s.width, s.height)
        return if (diag > 0f) f * 43.27f / diag else 0f
    }

    private fun fmt(r: Float): String =
        if (abs(r - r.roundToInt()) < 0.06f) r.roundToInt().toString() else "%.1f".format(r)

    fun discover(ctx: Context): List<Lens> {
        val mgr = ctx.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val ids = mgr.cameraIdList.toList()
        val chars = ids.associateWith { mgr.getCameraCharacteristics(it) }

        val claimed = HashSet<String>()
        chars.values.forEach { claimed.addAll(it.physicalCameraIds) }

        val rear = mutableListOf<Raw>()
        val front = mutableListOf<Raw>()

        for ((id, c) in chars) {
            val facing = c.get(CameraCharacteristics.LENS_FACING)
            if (facing == CameraCharacteristics.LENS_FACING_EXTERNAL) continue
            val target = if (facing == CameraCharacteristics.LENS_FACING_FRONT) front else rear
            val phys = c.physicalCameraIds
            if (phys.isNotEmpty()) {
                for (pid in phys.sorted()) {
                    val pc = try {
                        chars[pid] ?: mgr.getCameraCharacteristics(pid)
                    } catch (e: Exception) {
                        null
                    } ?: continue
                    target += Raw(id, pid, equivOf(pc))
                }
            } else if (id !in claimed) {
                target += Raw(id, null, equivOf(c))
            }
        }

        val out = mutableListOf<Lens>()

        // ---- rear lenses ----
        val rearD = rear.distinctBy { it.physical ?: it.logical }.sortedBy { it.equiv }
        if (rearD.size >= 2) {
            val main = rearD.minByOrNull { abs(it.equiv - 24f) }!!
            for (r in rearD) {
                val ratio = if (main.equiv > 0f) r.equiv / main.equiv else 1f
                val name = when {
                    ratio < 0.8f -> "Ultra-wide"
                    ratio > 1.3f -> "Telephoto"
                    else -> "Main"
                }
                out += Lens("$name ${fmt(ratio)}x", r.logical, r.physical, false, r.equiv, 1f, ratio)
            }
        } else {
            // Vendor exposes only one rear camera id: fall back to zoom-ratio shortcuts.
            // The camera HAL then switches lenses by itself.
            val rearLogical = chars.entries.firstOrNull {
                it.value.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
            }
            if (rearLogical != null) {
                val range = rearLogical.value.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)
                val stops = listOf(0.6f, 1f, 2f, 5f).filter {
                    range != null && it >= range.lower - 0.001f && it <= range.upper + 0.001f
                }.ifEmpty { listOf(1f) }
                for (z in stops) {
                    out += Lens("Rear ${fmt(z)}x (auto lens)", rearLogical.key, null, false, 0f, z, z)
                }
            }
        }

        // ---- front lenses ----
        val frontD = front.distinctBy { it.physical ?: it.logical }
        frontD.forEachIndexed { i, r ->
            val t = if (frontD.size > 1) "Front ${i + 1}" else "Front"
            out += Lens(t, r.logical, r.physical, true, r.equiv, 1f, 1f)
        }
        return out
    }
}
