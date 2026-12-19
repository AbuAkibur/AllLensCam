package com.example.alllenscam

import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureFailure
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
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

/**
 * Camera2 controller. Opens any lens from [LensCatalog], shows a preview, and captures a YUV
 * burst that is merged by [BurstMerger].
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
    private var zoom = 1f
    private var sensorOrientation = 90
    private var nrMinimal = false
    private var capSize = Size(0, 0)

    @Volatile private var lastIso = 100
    @Volatile private var capturing = false

    private fun status(msg: String) = mainHandler.post { cb.onStatus(msg) }

    // ------------------------------------------------------------------ open / close

    fun open(lens: Lens) {
        camHandler.post {
            closeInternal()
            val g = ++gen
            val attempts = ArrayList<Attempt>()
            if (lens.physicalId != null) {
                attempts += Attempt(lens.logicalId, lens.physicalId, 1f)
                if (lens.physicalId in mgr.cameraIdList) attempts += Attempt(lens.physicalId, null, 1f)
                attempts += Attempt(lens.logicalId, null, lens.relativeZoom)
            } else {
                attempts += Attempt(lens.logicalId, null, lens.zoomRatio)
            }
            // small delay so the previous device is fully released
            camHandler.postDelayed({ tryAttempt(lens, attempts, 0, g) }, 200)
        }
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
            zoom = at.zoom
            nrMinimal = devChars.get(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES)
                ?.contains(CaptureRequest.NOISE_REDUCTION_MODE_MINIMAL) == true
            capSize = cap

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
                            startPreview(d, s)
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

    private fun applyCommon(b: CaptureRequest.Builder) {
        b.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
        b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
        b.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
        if (zoom != 1f && Build.VERSION.SDK_INT >= 30) {
            b.set(CaptureRequest.CONTROL_ZOOM_RATIO, zoom)
        }
    }

    private fun startPreview(d: CameraDevice, s: CameraCaptureSession) {
        val b = d.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
        b.addTarget(previewSurface!!)
        applyCommon(b)
        s.setRepeatingRequest(b.build(), object : CameraCaptureSession.CaptureCallback() {
            override fun onCaptureCompleted(
                session: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult
            ) {
                result.get(CaptureResult.SENSOR_SENSITIVITY)?.let { lastIso = it }
            }
        }, camHandler)
    }

    // --------------------------------------------------------------------- capture

    fun capture(frames: Int) {
        camHandler.post {
            val s = session
            val d = device
            val rd = reader
            if (s == null || d == null || rd == null || capturing) return@post
            capturing = true
            mainHandler.post { cb.onBusy(true) }

            val merger = BurstMerger(capSize.width, capSize.height, lastIso)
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
                    status("Finishing: tone-mapping and sharpening…")
                    save(merger, orient)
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

            try {
                val b = d.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
                b.addTarget(rd.surface)
                applyCommon(b)
                if (nrMinimal && frames > 1) {
                    b.set(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_MINIMAL)
                }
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
    }

    private fun save(merger: BurstMerger, orientation: Int) {
        try {
            val bmp = merger.finish(orientation)
            val name = "ALLLENS_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()) + ".jpg"
            val cv = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, name)
                put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                put(MediaStore.Images.Media.RELATIVE_PATH, "DCIM/AllLensCam")
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
            val uri = ctx.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, cv)!!
            ctx.contentResolver.openOutputStream(uri)!!.use { bmp.compress(android.graphics.Bitmap.CompressFormat.JPEG, 95, it) }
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

    // ----------------------------------------------------------------------- sizes

    private fun area(s: Size) = s.width * s.height

    private fun pickPreview(sizes: Array<Size>): Size {
        val c = sizes.filter { it.width * 3 == it.height * 4 && it.width <= 1920 }
        return c.maxByOrNull { area(it) }
            ?: sizes.filter { it.width <= 1920 }.maxByOrNull { area(it) }
            ?: sizes.first()
    }

    private fun pickCapture(sizes: Array<Size>): Size {
        val limit = 12_600_000
        val c43 = sizes.filter { it.width * 3 == it.height * 4 && area(it) <= limit }
        return c43.maxByOrNull { area(it) }
            ?: sizes.filter { area(it) <= limit }.maxByOrNull { area(it) }
            ?: sizes.minByOrNull { area(it) }!!
    }
}
