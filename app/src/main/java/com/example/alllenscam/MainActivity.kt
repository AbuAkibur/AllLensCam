package com.example.alllenscam

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.SurfaceTexture
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Size
import android.view.GestureDetector
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import kotlin.concurrent.thread

class MainActivity : Activity(), CameraController.Callbacks {

    // views
    private lateinit var tv: AutoFitTextureView
    private lateinit var overlay: ViewfinderOverlay
    private lateinit var statusView: TextView
    private lateinit var zoomLabel: TextView
    private lateinit var countdownView: TextView
    private lateinit var evRow: LinearLayout
    private lateinit var evLabel: TextView
    private lateinit var evSeek: SeekBar
    private lateinit var lensRow: LinearLayout
    private lateinit var shutter: View
    private lateinit var thumb: ImageView
    private lateinit var flashPill: TextView
    private lateinit var timerPill: TextView
    private lateinit var hdrPill: TextView
    private lateinit var aspectPill: TextView
    private lateinit var gridPill: TextView
    private lateinit var resPill: TextView
    private val modeTabs = LinkedHashMap<Mode, TextView>()
    private val lensButtons = LinkedHashMap<Lens, TextView>()

    private var controller: CameraController? = null
    private val main = Handler(Looper.getMainLooper())

    // data
    private var lenses: List<Lens> = emptyList()
    private var selected: Lens? = null
    private var info: CamInfo? = null

    // settings
    private var mode = Mode.PHOTO
    private var flash = 0          // 0 off, 1 auto, 2 on
    private var hdr = 1            // 0 off, 1 on, 2 enhanced
    private var timer = 0          // seconds
    private var aspectIdx = 0
    private var grid = false
    private var fullRes = false
    private var evIdx = 0
    private var userZoom = 1f

    private var busy = false
    private var counting = false
    private var resumed = false
    private var lastUri: Uri? = null

    private val aspects = floatArrayOf(0.75f, 0.5625f, 1f)
    private val aspectNames = arrayOf("4:3", "16:9", "1:1")
    private val flashNames = arrayOf("Flash off", "Flash auto", "Flash on")
    private val hdrNames = arrayOf("HDR+ off", "HDR+ on", "HDR+ enhanced")

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun hasPermission() =
        checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    // ------------------------------------------------------------------ lifecycle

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
        setupTouch()
        if (!hasPermission()) requestPermissions(arrayOf(Manifest.permission.CAMERA), 1)
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        startIfReady()
    }

    override fun onPause() {
        resumed = false
        cancelCountdown()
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

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN || keyCode == KeyEvent.KEYCODE_VOLUME_UP) {
            if (event.repeatCount == 0) onShutter()
            return true
        }
        return super.onKeyDown(keyCode, event)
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
        refresh()
    }

    // ------------------------------------------------------------------------ UI

    private fun buildUi(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.BLACK)
            fitsSystemWindows = true
        }

        // ---- top bar ----
        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        flashPill = pill("") { flash = (flash + 1) % 3; refresh() }
        timerPill = pill("") { timer = when (timer) { 0 -> 3; 3 -> 10; else -> 0 }; refresh() }
        hdrPill = pill("") { hdr = (hdr + 1) % 3; refresh() }
        aspectPill = pill("") { aspectIdx = (aspectIdx + 1) % aspects.size; refresh() }
        gridPill = pill("") { grid = !grid; refresh() }
        resPill = pill("") {
            if (!busy) {
                fullRes = !fullRes
                controller?.maxPixels = if (fullRes) 12_600_000 else 8_500_000
                controller?.reopen()
                refresh()
            }
        }
        for (p in listOf(flashPill, hdrPill, timerPill, aspectPill, gridPill, resPill)) topRow.addView(p)
        root.addView(HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            isFillViewport = true
            addView(topRow)
        })

        // ---- preview ----
        val previewBox = FrameLayout(this)
        tv = AutoFitTextureView(this)
        previewBox.addView(
            tv,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER
            )
        )
        overlay = ViewfinderOverlay(this, tv)
        previewBox.addView(overlay, FrameLayout.LayoutParams(-1, -1))
        zoomLabel = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 14f
            setPadding(dp(12), dp(4), dp(12), dp(4))
            background = GradientDrawable().apply { cornerRadius = dp(14).toFloat(); setColor(Color.argb(140, 0, 0, 0)) }
            visibility = View.GONE
        }
        previewBox.addView(
            zoomLabel,
            FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { bottomMargin = dp(16) }
        )
        countdownView = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 96f
            gravity = Gravity.CENTER
            visibility = View.GONE
        }
        previewBox.addView(countdownView, FrameLayout.LayoutParams(-1, -1, Gravity.CENTER))
        root.addView(previewBox, LinearLayout.LayoutParams(-1, 0, 1f))

        // ---- status ----
        statusView = TextView(this).apply {
            setTextColor(Color.LTGRAY)
            textSize = 11f
            maxLines = 2
            setPadding(dp(12), dp(4), dp(12), dp(2))
            text = "Starting…"
        }
        root.addView(statusView)

        // ---- exposure slider ----
        evRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), 0, dp(12), 0)
        }
        evLabel = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 12f
            minWidth = dp(70)
            text = "EV 0.0"
        }
        evSeek = SeekBar(this).apply {
            max = 0
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar, p: Int, fromUser: Boolean) {
                    val i = info ?: return
                    evIdx = p + i.evMin
                    evLabel.text = "EV " + "%+.1f".format(evIdx * i.evStep)
                    if (fromUser) controller?.setExposure(evIdx)
                }
                override fun onStartTrackingTouch(sb: SeekBar) {}
                override fun onStopTrackingTouch(sb: SeekBar) {}
            })
        }
        evRow.addView(evLabel)
        evRow.addView(evSeek, LinearLayout.LayoutParams(0, -2, 1f))
        root.addView(evRow)

        // ---- lens chips ----
        lensRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        root.addView(HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            isFillViewport = true
            addView(lensRow)
        })

        // ---- mode tabs ----
        val modeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, dp(4), 0, dp(2))
        }
        for ((m, label) in listOf(Mode.PORTRAIT to "PORTRAIT", Mode.PHOTO to "PHOTO", Mode.NIGHT to "NIGHT SIGHT")) {
            val t = TextView(this).apply {
                text = label
                textSize = 13f
                setPadding(dp(14), dp(8), dp(14), dp(8))
                setOnClickListener { if (!busy && !counting) setMode(m) }
            }
            modeTabs[m] = t
            modeRow.addView(t)
        }
        root.addView(modeRow)

        // ---- shutter row: thumbnail | shutter | flip ----
        thumb = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.DKGRAY) }
            outlineProvider = ViewOutlineProvider.BACKGROUND
            clipToOutline = true
            setOnClickListener { openLast() }
        }
        shutter = View(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.WHITE)
                setStroke(dp(4), Color.DKGRAY)
            }
            setOnClickListener { onShutter() }
        }
        val flip = TextView(this).apply {
            text = "Flip"
            setTextColor(Color.WHITE)
            textSize = 13f
            gravity = Gravity.CENTER
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.rgb(51, 51, 51)) }
            setOnClickListener { if (!busy && !counting) flipCamera() }
        }
        val shutterRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(2), 0, dp(14))
        }
        fun cell(v: View, size: Int) = FrameLayout(this).also {
            it.addView(v, FrameLayout.LayoutParams(dp(size), dp(size), Gravity.CENTER))
        }
        shutterRow.addView(cell(thumb, 52), LinearLayout.LayoutParams(0, -2, 1f))
        shutterRow.addView(cell(shutter, 74), LinearLayout.LayoutParams(0, -2, 1f))
        shutterRow.addView(cell(flip, 52), LinearLayout.LayoutParams(0, -2, 1f))
        root.addView(shutterRow)
        return root
    }

    private fun pill(text: String, onClick: () -> Unit): TextView = TextView(this).apply {
        this.text = text
        textSize = 12f
        gravity = Gravity.CENTER
        setPadding(dp(12), dp(7), dp(12), dp(7))
        layoutParams = LinearLayout.LayoutParams(-2, -2).apply { setMargins(dp(3), dp(4), dp(3), dp(4)) }
        setOnClickListener { if (!busy && !counting) onClick() }
    }

    private fun style(v: TextView, on: Boolean) {
        v.background = GradientDrawable().apply {
            cornerRadius = dp(18).toFloat()
            setColor(if (on) Color.WHITE else Color.rgb(51, 51, 51))
        }
        v.setTextColor(if (on) Color.BLACK else Color.WHITE)
    }

    private fun populateLensRow() {
        lensRow.removeAllViews()
        lensButtons.clear()
        for (l in lenses) {
            val b = pill(l.title) { selectLens(l) }
            lensButtons[l] = b
            lensRow.addView(b)
        }
    }

    /** Re-syncs every control with the current settings. */
    private fun refresh() {
        val hasFlash = info?.hasFlash == true && mode != Mode.NIGHT
        flashPill.visibility = if (hasFlash) View.VISIBLE else View.GONE
        flashPill.text = flashNames[flash]; style(flashPill, flash != 0)
        hdrPill.visibility = if (mode == Mode.NIGHT) View.GONE else View.VISIBLE
        hdrPill.text = hdrNames[hdr]; style(hdrPill, hdr != 0)
        timerPill.text = if (timer == 0) "Timer off" else "Timer ${timer}s"; style(timerPill, timer != 0)
        aspectPill.text = aspectNames[aspectIdx]; style(aspectPill, aspectIdx != 0)
        gridPill.text = "Grid"; style(gridPill, grid)
        resPill.text = if (fullRes) "12 MP" else "8 MP"; style(resPill, fullRes)
        lensButtons.forEach { (l, b) -> style(b, l == selected) }
        for ((m, t) in modeTabs) {
            t.setTextColor(if (m == mode) Color.rgb(255, 213, 79) else Color.LTGRAY)
            t.setTypeface(null, if (m == mode) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL)
        }
        overlay.grid = grid
        overlay.aspect = aspects[aspectIdx]
        shutter.alpha = if (busy) 0.4f else 1f
    }

    private fun selectLens(l: Lens) {
        if (busy || counting) return
        selected = l
        userZoom = 1f
        zoomLabel.visibility = View.GONE
        controller?.open(l)
        refresh()
    }

    private fun setMode(m: Mode) {
        mode = m
        if (m == Mode.PORTRAIT && selected?.isFront == false) {
            // portraits look best on the telephoto lens
            lenses.firstOrNull { !it.isFront && it.relativeZoom >= 1.3f }?.let { if (it != selected) selectLens(it) }
        }
        refresh()
    }

    private fun flipCamera() {
        val cur = selected ?: return
        val target = if (cur.isFront) {
            lenses.firstOrNull { !it.isFront && it.relativeZoom in 0.8f..1.3f } ?: lenses.firstOrNull { !it.isFront }
        } else {
            lenses.firstOrNull { it.isFront }
        }
        target?.let { selectLens(it) }
    }

    // ---------------------------------------------------------------------- touch

    private fun setupTouch() {
        val scale = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(d: ScaleGestureDetector): Boolean {
                val max = info?.maxZoom ?: 1f
                userZoom = (userZoom * d.scaleFactor).coerceIn(1f, max)
                controller?.setZoom(userZoom)
                zoomLabel.text = "%.1fx".format(userZoom * (selected?.relativeZoom ?: 1f))
                zoomLabel.visibility = View.VISIBLE
                main.removeCallbacks(hideZoom)
                main.postDelayed(hideZoom, 1500)
                return true
            }
        })
        val tap = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent) = true
            override fun onSingleTapUp(e: MotionEvent): Boolean {
                if (tv.width == 0 || tv.height == 0) return true
                controller?.focusAt(e.x / tv.width, e.y / tv.height)
                val mirrored = tv.scaleX < 0
                overlay.showFocus(tv.left + (if (mirrored) tv.width - e.x else e.x), tv.top + e.y)
                return true
            }
        })
        tv.setOnTouchListener { _, ev ->
            scale.onTouchEvent(ev)
            if (!scale.isInProgress) tap.onTouchEvent(ev)
            true
        }
    }

    private val hideZoom = Runnable { zoomLabel.visibility = View.GONE }

    // -------------------------------------------------------------------- shutter

    private fun onShutter() {
        if (busy) return
        if (counting) { cancelCountdown(); return }
        if (timer > 0) startCountdown(timer) else shoot()
    }

    private fun startCountdown(n: Int) {
        counting = true
        countdownView.visibility = View.VISIBLE
        tick(n)
    }

    private fun tick(n: Int) {
        if (n <= 0) {
            counting = false
            countdownView.visibility = View.GONE
            shoot()
            return
        }
        countdownView.text = n.toString()
        main.postDelayed({ if (counting) tick(n - 1) }, 1000)
    }

    private fun cancelCountdown() {
        counting = false
        main.removeCallbacksAndMessages(null)
        countdownView.visibility = View.GONE
    }

    private fun shoot() {
        val frames = when (mode) {
            Mode.NIGHT -> 10
            Mode.PORTRAIT -> if (hdr == 0) 1 else 4
            Mode.PHOTO -> when (hdr) { 0 -> 1; 1 -> 6; else -> 9 }
        }
        val fl = if (info?.hasFlash == true) flash else 0
        if (mode == Mode.NIGHT) Toast.makeText(this, "Hold still…", Toast.LENGTH_SHORT).show()
        controller?.capture(ShotSpec(mode, frames, fl, hdr, aspects[aspectIdx]))
    }

    private fun openLast() {
        val u = lastUri ?: return
        try {
            startActivity(
                Intent(Intent.ACTION_VIEW).setDataAndType(u, "image/jpeg")
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            )
        } catch (_: Exception) {
        }
    }

    // ------------------------------------------------------------- controller callbacks

    override fun onStatus(msg: String) {
        statusView.text = msg
    }

    override fun onSaved(uri: Uri) {
        lastUri = uri
        Toast.makeText(this, "Saved to DCIM/AllLensCam", Toast.LENGTH_SHORT).show()
        thread {
            try {
                val bmp: Bitmap = contentResolver.loadThumbnail(uri, Size(200, 200), null)
                runOnUiThread { thumb.setImageBitmap(bmp) }
            } catch (_: Exception) {
            }
        }
    }

    override fun onBusy(busy: Boolean) {
        this.busy = busy
        refresh()
    }

    override fun onInfo(info: CamInfo) {
        this.info = info
        evIdx = 0
        evSeek.max = info.evMax - info.evMin
        evSeek.progress = -info.evMin
        evRow.visibility = if (info.evMax > info.evMin) View.VISIBLE else View.GONE
        evLabel.text = "EV 0.0"
        refresh()
    }
}
