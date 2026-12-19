package com.example.alllenscam

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.SurfaceTexture
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity(), CameraController.Callbacks {

    private lateinit var tv: AutoFitTextureView
    private lateinit var statusView: TextView
    private lateinit var lensRow: LinearLayout
    private lateinit var burstRow: LinearLayout
    private lateinit var shutter: View
    private var controller: CameraController? = null

    private var lenses: List<Lens> = emptyList()
    private var selected: Lens? = null
    private var burst = 6
    private var busy = false
    private var resumed = false
    private val lensButtons = LinkedHashMap<Lens, TextView>()
    private val burstButtons = LinkedHashMap<Int, TextView>()

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun hasPermission() =
        checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(buildUi())
        controller = CameraController(this, tv, this)
        tv.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(s: SurfaceTexture, w: Int, h: Int) = startIfReady()
            override fun onSurfaceTextureSizeChanged(s: SurfaceTexture, w: Int, h: Int) {}
            override fun onSurfaceTextureDestroyed(s: SurfaceTexture) = true
            override fun onSurfaceTextureUpdated(s: SurfaceTexture) {}
        }
        if (!hasPermission()) requestPermissions(arrayOf(Manifest.permission.CAMERA), 1)
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        startIfReady()
    }

    override fun onPause() {
        resumed = false
        controller?.close()
        super.onPause()
    }

    override fun onDestroy() {
        controller?.release()
        super.onDestroy()
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, res: IntArray) {
        super.onRequestPermissionsResult(code, perms, res)
        if (hasPermission()) startIfReady() else statusView.text = "Camera permission is required."
    }

    private fun startIfReady() {
        if (!resumed || !hasPermission() || !tv.isAvailable) return
        if (lenses.isEmpty()) {
            try {
                lenses = LensCatalog.discover(this)
            } catch (e: Exception) {
                statusView.text = "Lens discovery failed: ${e.message}"
                return
            }
            if (lenses.isEmpty()) {
                statusView.text = "No cameras found."
                return
            }
            selected = lenses.firstOrNull { !it.isFront && it.relativeZoom in 0.8f..1.3f } ?: lenses.first()
            populateLensRow()
        }
        selected?.let { controller?.open(it) }
        refreshChips()
    }

    // ------------------------------------------------------------------------ UI

    private fun buildUi(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.BLACK)
            fitsSystemWindows = true
        }
        val previewBox = FrameLayout(this)
        tv = AutoFitTextureView(this)
        previewBox.addView(
            tv,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER
            )
        )
        root.addView(previewBox, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        statusView = TextView(this).apply {
            setTextColor(Color.LTGRAY)
            textSize = 12f
            setPadding(dp(12), dp(6), dp(12), dp(6))
            text = "Starting…"
        }
        root.addView(statusView)

        lensRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val lensScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(lensRow)
            setPadding(dp(8), 0, dp(8), 0)
        }
        root.addView(lensScroll)

        burstRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, dp(6), 0, dp(6))
        }
        val label = TextView(this).apply {
            text = "Merge frames  "
            setTextColor(Color.LTGRAY)
            textSize = 13f
        }
        burstRow.addView(label)
        for (n in listOf(1, 4, 6, 8)) {
            val chip = chip(if (n == 1) "Off" else "$n") {
                if (!busy) {
                    burst = n
                    refreshChips()
                }
            }
            burstButtons[n] = chip
            burstRow.addView(chip)
        }
        root.addView(burstRow)

        shutter = View(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.WHITE)
                setStroke(dp(4), Color.DKGRAY)
            }
            setOnClickListener { if (!busy) controller?.capture(burst) }
        }
        val shutterBox = FrameLayout(this).apply { setPadding(0, dp(4), 0, dp(16)) }
        shutterBox.addView(shutter, FrameLayout.LayoutParams(dp(72), dp(72), Gravity.CENTER))
        root.addView(shutterBox, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        return root
    }

    private fun chip(text: String, onClick: () -> Unit): TextView = TextView(this).apply {
        this.text = text
        textSize = 13f
        gravity = Gravity.CENTER
        setPadding(dp(14), dp(8), dp(14), dp(8))
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { setMargins(dp(4), dp(4), dp(4), dp(4)) }
        setOnClickListener { onClick() }
    }

    private fun populateLensRow() {
        lensRow.removeAllViews()
        lensButtons.clear()
        for (l in lenses) {
            val b = chip(l.title) {
                if (!busy) {
                    selected = l
                    controller?.open(l)
                    refreshChips()
                }
            }
            lensButtons[l] = b
            lensRow.addView(b)
        }
    }

    private fun style(v: TextView, on: Boolean) {
        v.background = GradientDrawable().apply {
            cornerRadius = dp(20).toFloat()
            setColor(if (on) Color.WHITE else Color.parseColor("#333333"))
        }
        v.setTextColor(if (on) Color.BLACK else Color.WHITE)
    }

    private fun refreshChips() {
        lensButtons.forEach { (l, b) -> style(b, l == selected) }
        burstButtons.forEach { (n, b) -> style(b, n == burst) }
        shutter.alpha = if (busy) 0.4f else 1f
    }

    // ------------------------------------------------------------- controller callbacks

    override fun onStatus(msg: String) {
        statusView.text = msg
    }

    override fun onSaved(uri: Uri) {
        Toast.makeText(this, "Saved to DCIM/AllLensCam", Toast.LENGTH_SHORT).show()
    }

    override fun onBusy(busy: Boolean) {
        this.busy = busy
        refreshChips()
    }
}
