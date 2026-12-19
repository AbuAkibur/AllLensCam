package com.example.alllenscam

import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureFailure
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.MeteringRectangle
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.ImageReader
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.provider.MediaStore
import android.util.Size
import android.view.Surface
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

enum class Mode { PHOTO, PORTRAIT, NIGHT }

/** Everything the controller needs to know about one shot. */
class ShotSpec(
    val mode: Mode,
    val frames: Int,
    /** 0 = off, 1 = auto, 2 = on */
    val flash: Int,
    /** 0 = HDR+ off (single frame), 1 = HDR+, 2 = HDR+ enhanced */
    val hdrLevel: Int,
    /** Final width/height ratio of the saved photo (portrait orientation). 0 = keep native. */
    val aspect: Float
)

/** What the currently open lens can do; the UI adapts its controls to this. */
class CamInfo(
    val evMin: Int,
    val evMax: Int,
    val evStep: Float,
    val maxZoom: Float,
    val hasFlash: Boolean
)

/**
 * Camera2 controller. Opens any lens from [LensCatalog], shows a preview and captures bursts
 * that are merged by [BurstMerger] (HDR+ style), optionally followed by [Segmenter] (portrait).
 *
 * Opening strategy for a physical lens (each step is tried only if the previous one fails):
 *   1. logical camera + physical-stream routing  (the "proper" multi-camera way)
 *   2. open the physical id directly             (works if the vendor lists it in cameraIdList)
 *   3. logical camera + zoom ratio               (HAL picks the lens itself)
 */
class CameraController(
    private val ctx: Context,
    private val tv: AutoFitTextureView,
    private val cb: Callbacks
) {
    interface Callbacks {
        fun onStatus(msg: String)
        fun onSaved(uri: Uri)
        fun onBusy(busy: Boolean)
        fun onInfo(info: CamInfo)
    }

    private class Attempt(val openId: String, val physical: String?, val zoom: Float)

    private val mgr = ctx.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val camThread = HandlerThread("cam").also { it.start() }
    private val camHandler = Handler(camThread.looper)
    private val mergeThread = HandlerThread("merge").also { it.start() }
    private val mergeHandler = Handler(mergeThread.looper)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val camExecutor = Executor { camHandler.post(it) }

    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var reader: ImageReader? = null
    private var previewSurface: Surface? = null
    private var gen = 0
    private var currentLens: Lens? = null

    // per-lens state (camera thread)
    private var baseZoom = 1f
    private var sensorOrientation = 90
    private var nrMinimal = false
    private var capSize = Size(0, 0)
    private var activeArray = Rect(0, 0, 1, 1)
    private var evMin = 0
    private var evMax = 0
    private var evStep = 1f
    private var zoomMin = 1f
    private var zoomMax = 1f
    private var hasZoomRatio = false
    private var maxDigital = 1f
    private var hasFlash = false
    private var afRegionsOk = false
    private var expRange: android.util.Range<Long>? = null
    private var isoRange: android.util.Range<Int>? = null

    // user state (camera thread)
    private var evIndex = 0
    private var userZoom = 1f
    private var meter: MeteringRectangle? = null

    /** Cap for the capture resolution; 8.5 MP keeps bursts fast, 12.6 MP is "full". */
    @Volatile var maxPixels = 8_500_000

    @Volatile private var lastIso = 100
    @Volatile private var lastExpNs = 10_000_000L
    @Volatile private var capturing = false

    private fun status(msg: String) = mainHandler.post { cb.onStatus(msg) }

    // ------------------------------------------------------------------ open / close

    fun open(lens: Lens) {
        camHandler.post {
            closeInternal()
            currentLens = lens
            evIndex = 0
            userZoom = 1f
            meter = null
            val g = ++gen
            val attempts = ArrayList<Attempt>()
            if (lens.physicalId != null) {
                attempts += Attempt(lens.logicalId, lens.physicalId, 1f)
                if (lens.physicalId in mgr.cameraIdList) attempts += Attempt(lens.physicalId, null, 1f)
                attempts += Attempt(lens.logicalId, null, lens.relativeZoom)
            } else {
                attempts += Attempt(lens.logicalId, null, lens.zoomRatio)
            }
            camHandler.postDelayed({ tryAttempt(lens, attempts, 0, g) }, 200)
        }
    }

    /** Re-open the current lens (used after changing capture resolution). */
    fun reopen() {
        currentLens?.let { open(it) }
    }

    fun close() {
        camHandler.post {
            gen++
            closeInternal()
        }
    }

    fun release() {
        camHandler.post {
            gen++
            closeInternal()
            camThread.quitSafely()
            mergeThread.quitSafely()
        }
    }

    private fun closeInternal() {
        try { session?.close() } catch (_: Exception) {}
        session = null
        try { device?.close() } catch (_: Exception) {}
        device = null
        try { reader?.close() } catch (_: Exception) {}
        reader = null
        try { previewSurface?.release() } catch (_: Exception) {}
        previewSurface = null
    }

    @SuppressLint("MissingPermission")
    private fun tryAttempt(lens: Lens, list: List<Attempt>, i: Int, g: Int) {
        if (g != gen) return
        if (i >= list.size) {
            status("Could not open ${lens.title}. This phone may block that lens for third-party apps.")
            return
        }
        val at = list[i]
        status("Opening ${lens.title} (camera ${at.openId}${at.physical?.let { ", physical $it" } ?: ""})…")
        var advanced = false
        fun next() {
            if (!advanced) {
                advanced = true
                tryAttempt(lens, list, i + 1, g)
            }
        }
        try {
            mgr.openCamera(at.openId, object : CameraDevice.StateCallback() {
                override fun onOpened(d: CameraDevice) {
                    if (g != gen) { d.close(); return }
                    device = d
                    configure(lens, at, d, g) { ok ->
                        if (!ok) {
                            closeInternal()
                            next()
                        }
                    }
                }

                override fun onDisconnected(d: CameraDevice) {
                    d.close()
                    if (device === d) device = null
                }

                override fun onError(d: CameraDevice, error: Int) {
                    d.close()
                    if (device === d) device = null
                    if (g == gen) next()
                }
            }, camHandler)
        } catch (e: Exception) {
            next()
        }
    }

    // --------------------------------------------------------------------- session

    private fun configure(lens: Lens, at: Attempt, d: CameraDevice, g: Int, done: (Boolean) -> Unit) {
        try {
            val devChars = mgr.getCameraCharacteristics(at.openId)
            val sizeChars = mgr.getCameraCharacteristics(at.physical ?: at.openId)
            val map = sizeChars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)!!
            val prev = pickPreview(map.getOutputSizes(SurfaceTexture::class.java))
            val cap = pickCapture(map.getOutputSizes(ImageFormat.YUV_420_888))

            sensorOrientation = devChars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
            baseZoom = at.zoom
            nrMinimal = devChars.get(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES)
                ?.contains(CaptureRequest.NOISE_REDUCTION_MODE_MINIMAL) == true
            capSize = cap
            activeArray = devChars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: Rect(0, 0, 4000, 3000)

            val evr = devChars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE)
            evMin = evr?.lower ?: 0
            evMax = evr?.upper ?: 0
            evStep = devChars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)?.toFloat() ?: 1f
            val zr = if (Build.VERSION.SDK_INT >= 30) devChars.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE) else null
            hasZoomRatio = zr != null
            zoomMin = zr?.lower ?: 1f
            zoomMax = zr?.upper ?: 1f
            maxDigital = devChars.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 1f
            hasFlash = devChars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            afRegionsOk = (devChars.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF) ?: 0) > 0
            expRange = devChars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
            isoRange = devChars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)

            val st = tv.surfaceTexture
            if (st == null) { done(false); return }
            st.setDefaultBufferSize(prev.width, prev.height)
            val ps = Surface(st)
            previewSurface = ps
            val rd = ImageReader.newInstance(cap.width, cap.height, ImageFormat.YUV_420_888, 4)
            reader = rd

            mainHandler.post {
                tv.setAspectRatio(prev.height, prev.width)
                tv.scaleX = if (lens.isFront) -1f else 1f
            }

            val o1 = OutputConfiguration(ps)
            val o2 = OutputConfiguration(rd.surface)
            if (at.physical != null) {
                o1.setPhysicalCameraId(at.physical)
                o2.setPhysicalCameraId(at.physical)
            }
            val sc = SessionConfiguration(
                SessionConfiguration.SESSION_REGULAR,
                listOf(o1, o2),
                camExecutor,
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(s: CameraCaptureSession) {
                        if (g != gen) { s.close(); return }
                        session = s
                        try {
                            updatePreview(false)
                            val maxUser = if (hasZoomRatio) min(8f, zoomMax / max(baseZoom, 0.1f)) else min(8f, maxDigital)
                            val info = CamInfo(evMin, evMax, evStep, max(1f, maxUser), hasFlash)
                            mainHandler.post { cb.onInfo(info) }
                            status("${lens.title} · preview ${prev.width}x${prev.height} · capture ${cap.width}x${cap.height}")
                            done(true)
                        } catch (e: Exception) {
                            done(false)
                        }
                    }

                    override fun onConfigureFailed(s: CameraCaptureSession) {
                        done(false)
                    }
                }
            )
            d.createCaptureSession(sc)
        } catch (e: Exception) {
            done(false)
        }
    }

    // ------------------------------------------------------------- live controls

    private val previewCb = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(
            session: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult
        ) {
            result.get(CaptureResult.SENSOR_SENSITIVITY)?.let { lastIso = it }
            result.get(CaptureResult.SENSOR_EXPOSURE_TIME)?.let { lastExpNs = it }
        }
    }

    private fun applyCommon(b: CaptureRequest.Builder) {
        b.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
        b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
        b.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
        b.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, evIndex)
        val eff = baseZoom * userZoom
        if (hasZoomRatio) {
            if (eff != 1f) b.set(CaptureRequest.CONTROL_ZOOM_RATIO, eff.coerceIn(zoomMin, zoomMax))
        } else if (userZoom > 1f) {
            val cx = activeArray.centerX()
            val cy = activeArray.centerY()
            val hw = (activeArray.width() / userZoom / 2).toInt()
            val hh = (activeArray.height() / userZoom / 2).toInt()
            b.set(CaptureRequest.SCALER_CROP_REGION, Rect(cx - hw, cy - hh, cx + hw, cy + hh))
        }
        val m = meter
        if (m != null && afRegionsOk) {
            b.set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(m))
            b.set(CaptureRequest.CONTROL_AE_REGIONS, arrayOf(m))
        }
    }

    private fun updatePreview(trigger: Boolean) {
        val s = session ?: return
        val d = device ?: return
        val ps = previewSurface ?: return
        try {
            val b = d.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
            b.addTarget(ps)
            applyCommon(b)
            if (trigger) {
                b.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_START)
                s.capture(b.build(), null, camHandler)
                b.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_IDLE)
            }
            s.setRepeatingRequest(b.build(), previewCb, camHandler)
        } catch (_: Exception) {
        }
    }

    fun setExposure(index: Int) {
        camHandler.post {
            evIndex = index.coerceIn(evMin, evMax)
            updatePreview(false)
        }
    }

    fun setZoom(z: Float) {
        camHandler.post {
            userZoom = z.coerceAtLeast(1f)
            updatePreview(false)
        }
    }

    /** Tap to focus + meter. [nx], [ny] are 0..1 in the (upright) preview. */
    fun focusAt(nx: Float, ny: Float) {
        camHandler.post {
            val a = activeArray
            val (sx, sy) = when (sensorOrientation) {
                90 -> Pair(ny, 1f - nx)
                270 -> Pair(1f - ny, nx)
                180 -> Pair(1f - nx, 1f - ny)
                else -> Pair(nx, ny)
            }
            val cx = a.left + (sx * a.width()).toInt()
            val cy = a.top + (sy * a.height()).toInt()
            val r = (min(a.width(), a.height()) * 0.08f).toInt()
            val x0 = (cx - r).coerceIn(a.left, a.right - 2 * r - 1)
            val y0 = (cy - r).coerceIn(a.top, a.bottom - 2 * r - 1)
            meter = MeteringRectangle(x0, y0, 2 * r, 2 * r, MeteringRectangle.METERING_WEIGHT_MAX - 1)
            updatePreview(true)
        }
    }

    // --------------------------------------------------------------------- capture

    fun capture(spec: ShotSpec) {
        camHandler.post {
            val s = session
            val d = device
            val rd = reader
            if (s == null || d == null || rd == null || capturing) return@post
            capturing = true
            mainHandler.post { cb.onBusy(true) }

            val useFlash = hasFlash && spec.flash != 0 && spec.mode != Mode.NIGHT
            val frames = if (useFlash) 1 else spec.frames

            // exposure plan -------------------------------------------------
            var underEv = 0f
            if (!useFlash && spec.mode != Mode.NIGHT && frames > 1) {
                underEv = when {
                    spec.mode == Mode.PORTRAIT -> 0.5f
                    spec.hdrLevel >= 2 -> 1.0f
                    else -> 0.7f
                }
            }
            val compIdx = if (underEv > 0f) {
                (evIndex - (underEv / evStep).roundToInt()).coerceIn(evMin, evMax)
            } else evIndex
            val realUnder = max(0f, (evIndex - compIdx) * evStep)
            val pre = 2.0.pow((realUnder / 2.2f).toDouble()).toFloat()
            val params = when {
                spec.mode == Mode.NIGHT -> HdrParams(1f, 0.9f, 1.1f, 0.45f)
                frames == 1 -> HdrParams(1f, 0.2f, 1.05f, 0.6f)
                spec.hdrLevel >= 2 -> HdrParams(pre, 0.7f, 1.12f, 0.6f)
                else -> HdrParams(pre, 0.5f, 1.1f, 0.6f)
            }

            val merger = BurstMerger(capSize.width, capSize.height, lastIso, params)
            val orient = sensorOrientation
            val got = AtomicInteger(0)
            val expected = AtomicInteger(frames)
            val finished = AtomicBoolean(false)

            fun tryFinish() {
                if (expected.get() <= 0) {
                    if (finished.compareAndSet(false, true)) {
                        capturing = false
                        status("Capture failed: no frames received")
                        mainHandler.post { cb.onBusy(false) }
                    }
                } else if (got.get() >= expected.get() && finished.compareAndSet(false, true)) {
                    status(if (spec.mode == Mode.PORTRAIT) "Finishing: finding subject, blurring background…"
                    else "Finishing: tone-mapping and sharpening…")
                    save(merger, orient, spec)
                }
            }

            rd.setOnImageAvailableListener(ImageReader.OnImageAvailableListener { r ->
                val img = r.acquireNextImage() ?: return@OnImageAvailableListener
                try {
                    merger.add(img)
                } catch (e: Throwable) {
                    expected.decrementAndGet()
                } finally {
                    img.close()
                }
                val n = got.incrementAndGet()
                if (n < expected.get()) status("Merging frame $n/${expected.get()}…")
                tryFinish()
            }, mergeHandler)

            val startBurst = Runnable {
                try {
                    val b = d.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
                    b.addTarget(rd.surface)
                    applyCommon(b)
                    b.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, compIdx)
                    if (nrMinimal && frames > 1) {
                        b.set(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_MINIMAL)
                    }
                    if (useFlash) {
                        b.set(
                            CaptureRequest.CONTROL_AE_MODE,
                            if (spec.flash == 2) CaptureRequest.CONTROL_AE_MODE_ON_ALWAYS_FLASH
                            else CaptureRequest.CONTROL_AE_MODE_ON_AUTO_FLASH
                        )
                        b.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_SINGLE)
                    }
                    if (spec.mode == Mode.NIGHT) applyNight(b)
                    val reqs = List(frames) { b.build() }
                    s.captureBurst(reqs, object : CameraCaptureSession.CaptureCallback() {
                        override fun onCaptureFailed(
                            session: CameraCaptureSession, request: CaptureRequest, failure: CaptureFailure
                        ) {
                            expected.decrementAndGet()
                            mergeHandler.post { tryFinish() }
                        }
                    }, camHandler)
                } catch (e: Exception) {
                    capturing = false
                    status("Capture failed: ${e.message}")
                    mainHandler.post { cb.onBusy(false) }
                }
            }

            if (useFlash) {
                // let the flash metering sequence run before firing
                try {
                    val pb = d.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
                    pb.addTarget(previewSurface!!)
                    applyCommon(pb)
                    pb.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON_AUTO_FLASH)
                    pb.set(CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER, CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER_START)
                    s.capture(pb.build(), null, camHandler)
                } catch (_: Exception) {}
                camHandler.postDelayed(startBurst, 800)
            } else {
                if (spec.mode == Mode.NIGHT) status("Night Sight: hold still…")
                startBurst.run()
            }
        }
    }

    /**
     * Night Sight: same total light as the live preview, but with a longer exposure and lower ISO
     * per frame (up to ~1/5 s), so each frame is cleaner and many frames can be stacked.
     */
    private fun applyNight(b: CaptureRequest.Builder) {
        val er = expRange ?: return
        val ir = isoRange ?: return
        val tPrev = lastExpNs.coerceAtLeast(1_000_000L)
        val light = tPrev.toDouble() * lastIso * 2.0.pow((evIndex * evStep).toDouble())
        val tMax = max(tPrev, min(200_000_000L, er.upper))
        val t = (tPrev * 3).coerceIn(tPrev, tMax).coerceIn(er.lower, er.upper)
        val iso = (light / t).toInt().coerceIn(ir.lower, ir.upper)
        b.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
        b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, t)
        b.set(CaptureRequest.SENSOR_SENSITIVITY, iso)
        b.set(CaptureRequest.SENSOR_FRAME_DURATION, max(t, 33_333_333L))
    }

    private fun save(merger: BurstMerger, orientation: Int, spec: ShotSpec) {
        try {
            var bmp = merger.finish(orientation)

            if (spec.aspect > 0f) {
                val c = cropToAspect(bmp, spec.aspect)
                if (c !== bmp) { bmp.recycle(); bmp = c }
            }
            if (spec.mode == Mode.PORTRAIT) {
                val p = try { Segmenter.portrait(bmp) } catch (e: Throwable) { null }
                if (p != null) {
                    bmp.recycle(); bmp = p
                } else {
                    status("No person found, saved without blur")
                }
            }

            val name = "ALLLENS_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()) + ".jpg"
            val cv = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, name)
                put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                put(MediaStore.Images.Media.RELATIVE_PATH, "DCIM/AllLensCam")
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
            val uri = ctx.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, cv)!!
            ctx.contentResolver.openOutputStream(uri)!!.use { bmp.compress(Bitmap.CompressFormat.JPEG, 95, it) }
            cv.clear()
            cv.put(MediaStore.Images.Media.IS_PENDING, 0)
            ctx.contentResolver.update(uri, cv, null, null)
            bmp.recycle()
            mainHandler.post { cb.onSaved(uri) }
        } catch (e: Throwable) {
            status("Save failed: ${e.message}")
        } finally {
            capturing = false
            mainHandler.post { cb.onBusy(false) }
        }
    }

    private fun cropToAspect(b: Bitmap, ratio: Float): Bitmap {
        val cur = b.width.toFloat() / b.height
        if (kotlin.math.abs(cur - ratio) < 0.01f) return b
        return if (cur > ratio) {
            val nw = (b.height * ratio).toInt() and 1.inv()
            Bitmap.createBitmap(b, (b.width - nw) / 2, 0, nw, b.height)
        } else {
            val nh = (b.width / ratio).toInt() and 1.inv()
            Bitmap.createBitmap(b, 0, (b.height - nh) / 2, b.width, nh)
        }
    }

    // ----------------------------------------------------------------------- sizes

    private fun area(s: Size) = s.width * s.height

    private fun pickPreview(sizes: Array<Size>): Size {
        val c = sizes.filter { it.width * 3 == it.height * 4 && it.width <= 1920 }
        return c.maxByOrNull { area(it) }
            ?: sizes.filter { it.width <= 1920 }.maxByOrNull { area(it) }
            ?: sizes.first()
    }

    private fun pickCapture(sizes: Array<Size>): Size {
        val limit = maxPixels
        val c43 = sizes.filter { it.width * 3 == it.height * 4 && area(it) <= limit }
        return c43.maxByOrNull { area(it) }
            ?: sizes.filter { area(it) <= limit }.maxByOrNull { area(it) }
            ?: sizes.minByOrNull { area(it) }!!
    }
}
