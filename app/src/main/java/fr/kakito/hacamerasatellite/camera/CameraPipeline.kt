package fr.kakito.hacamerasatellite.camera

import android.content.Context
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.StreamConfigurationMap
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.util.Range
import android.util.Size
import fr.kakito.hacamerasatellite.motion.GrayFrame

/**
 * Camera2 capture with NO preview surface: two [ImageReader]s in one
 * repeating session.
 *
 *  - a YUV_420_888 reader at a small analysis size, downsampled further to
 *    ~320px wide grayscale frames for motion detection (2–5 fps budget,
 *    throttled in software on top of the HAL fps range);
 *  - a JPEG reader at the largest advertised size capped to a sane
 *    full-res bound, whose frames feed the MJPEG stream and on-demand
 *    snapshots (the latest JPEG is always one HAL frame old at most).
 *
 * Works with the screen off (service holds a wake lock) on hardware whose
 * HAL permits background capture — which is exactly the repurposed-phone
 * use case. All callbacks arrive on the camera thread; listeners must be
 * quick (the service does its heavy work on its own executor).
 */
class CameraPipeline(
    context: Context,
    private val listener: Listener
) {

    interface Listener {
        fun onGrayFrame(frame: GrayFrame, atMs: Long)
        fun onJpegFrame(jpeg: ByteArray, atMs: Long)
        fun onError(message: String)
    }

    private val appContext = context.applicationContext

    @Volatile var latestJpeg: ByteArray? = null
        private set
    @Volatile var latestJpegAtMs: Long = 0
        private set
    @Volatile var isRunning: Boolean = false
        private set
    @Volatile var analysisSizeDescription: String = "—"
        private set
    @Volatile var jpegSizeDescription: String = "—"
        private set

    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var yuvReader: ImageReader? = null
    private var jpegReader: ImageReader? = null
    private var targetFps: Int = 3
    private var lastGrayMs: Long = 0

    @Synchronized
    fun start(fps: Int) {
        if (isRunning) return
        targetFps = fps.coerceIn(1, 10)
        lastGrayMs = 0
        val th = HandlerThread("ha-camera")
        th.start()
        thread = th
        val h = Handler(th.looper)
        handler = h
        isRunning = true
        // Open the camera ON the camera thread, never on the caller's
        // (possibly main) thread: CameraManager binder calls can block
        // for a long time on some HALs and would freeze the UI.
        h.post {
            try {
                openCamera(h)
            } catch (t: Throwable) {
                Log.w(TAG, "camera start failed (${t.javaClass.simpleName}: ${t.message})")
                listener.onError("camera start failed: ${t.message ?: t.javaClass.simpleName}")
                synchronized(this@CameraPipeline) { stopLocked() }
            }
        }
    }

    @Synchronized
    fun stop() {
        stopLocked()
    }

    @Synchronized
    fun restart(fps: Int) {
        stopLocked()
        start(fps)
    }

    private fun stopLocked() {
        try {
            session?.close()
        } catch (_: Throwable) {
        }
        session = null
        try {
            device?.close()
        } catch (_: Throwable) {
        }
        device = null
        try {
            yuvReader?.close()
            jpegReader?.close()
        } catch (_: Throwable) {
        }
        yuvReader = null
        jpegReader = null
        thread?.quitSafely()
        thread = null
        handler = null
        isRunning = false
    }

    private fun openCamera(handler: Handler) {
        if (appContext.checkSelfPermission(android.Manifest.permission.CAMERA) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            throw SecurityException("CAMERA permission not granted")
        }
        val cm = appContext.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val cameraId = pickBackCamera(cm)
            ?: throw IllegalStateException("no back-facing camera")
        val chars = cm.getCameraCharacteristics(cameraId)
        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            ?: throw IllegalStateException("no stream configuration map")
        val analysisSize = pickAnalysisSize(map)
        val jpegSize = pickJpegSize(map)
        analysisSizeDescription = "${analysisSize.width}x${analysisSize.height}"
        jpegSizeDescription = "${jpegSize.width}x${jpegSize.height}"
        val sensorOrientation =
            chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0

        val yuv = ImageReader.newInstance(
            analysisSize.width, analysisSize.height, ImageFormat.YUV_420_888, 3
        )
        val jpg = ImageReader.newInstance(jpegSize.width, jpegSize.height, ImageFormat.JPEG, 3)
        yuvReader = yuv
        jpegReader = jpg

        yuv.setOnImageAvailableListener({ reader ->
            val image = try {
                reader.acquireLatestImage()
            } catch (_: Throwable) {
                null
            } ?: return@setOnImageAvailableListener
            try {
                val now = SystemClock.elapsedRealtime()
                val minIntervalMs = 1000L / targetFps.coerceAtLeast(1)
                if (now - lastGrayMs >= minIntervalMs) {
                    lastGrayMs = now
                    val frame = yuvToGrayFrame(image)
                    if (frame != null) listener.onGrayFrame(frame, now)
                }
            } catch (t: Throwable) {
                Log.w(TAG, "analysis frame failed (${t.javaClass.simpleName})")
            } finally {
                image.close()
            }
        }, handler)

        jpg.setOnImageAvailableListener({ reader ->
            val image = try {
                reader.acquireLatestImage()
            } catch (_: Throwable) {
                null
            } ?: return@setOnImageAvailableListener
            try {
                val plane = image.planes[0]
                val buffer = plane.buffer
                val bytes = ByteArray(buffer.remaining())
                buffer.get(bytes)
                val now = SystemClock.elapsedRealtime()
                latestJpeg = bytes
                latestJpegAtMs = now
                listener.onJpegFrame(bytes, now)
            } catch (t: Throwable) {
                Log.w(TAG, "jpeg frame failed (${t.javaClass.simpleName})")
            } finally {
                image.close()
            }
        }, handler)

        cm.openCamera(cameraId, object : CameraDevice.StateCallback() {
            override fun onOpened(camera: CameraDevice) {
                synchronized(this@CameraPipeline) {
                    device = camera
                }
                createSession(camera, chars, sensorOrientation, handler)
            }

            override fun onDisconnected(camera: CameraDevice) {
                listener.onError("camera disconnected")
                camera.close()
            }

            override fun onError(camera: CameraDevice, error: Int) {
                listener.onError("camera error $error")
                camera.close()
            }
        }, handler)
    }

    private fun createSession(
        camera: CameraDevice,
        chars: CameraCharacteristics,
        sensorOrientation: Int,
        handler: Handler
    ) {
        val yuv = yuvReader ?: return
        val jpg = jpegReader ?: return
        val builder = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
        builder.addTarget(yuv.surface)
        builder.addTarget(jpg.surface)
        builder.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
        builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
        builder.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_OFF)
        // Continuous-video AF when the HAL advertises it (LEGACY devices often don't).
        val afModes = chars.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES)
        if (afModes != null && afModes.contains(CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)) {
            builder.set(
                CaptureRequest.CONTROL_AF_MODE,
                CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO
            )
        }
        pickFpsRange(chars)?.let { builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, it) }
        builder.set(CaptureRequest.JPEG_ORIENTATION, sensorOrientation)
        builder.set(CaptureRequest.JPEG_QUALITY, 82.toByte())

        @Suppress("DEPRECATION")
        camera.createCaptureSession(
            listOf(yuv.surface, jpg.surface),
            object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {
                    synchronized(this@CameraPipeline) {
                        session = s
                    }
                    try {
                        s.setRepeatingRequest(builder.build(), null, handler)
                    } catch (t: Throwable) {
                        Log.w(TAG, "setRepeatingRequest failed (${t.javaClass.simpleName})")
                        listener.onError("capture request failed: ${t.message}")
                    }
                }

                override fun onConfigureFailed(s: CameraCaptureSession) {
                    listener.onError("camera session configure failed")
                }
            },
            handler
        )
    }

    private fun pickBackCamera(cm: CameraManager): String? {
        var fallback: String? = null
        for (id in cm.cameraIdList) {
            val chars = cm.getCameraCharacteristics(id)
            if (fallback == null) fallback = id
            if (chars.get(CameraCharacteristics.LENS_FACING) ==
                CameraCharacteristics.LENS_FACING_BACK
            ) {
                // Prefer a camera that can do both formats we need.
                val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                if (map != null &&
                    map.getOutputSizes(ImageFormat.YUV_420_888)?.isNotEmpty() == true &&
                    map.getOutputSizes(ImageFormat.JPEG)?.isNotEmpty() == true
                ) {
                    return id
                }
            }
        }
        return fallback
    }

    private fun pickAnalysisSize(map: StreamConfigurationMap): Size {
        val sizes = map.getOutputSizes(ImageFormat.YUV_420_888)?.toList()
            ?: throw IllegalStateException("no YUV sizes")
        // Smallest size at least 640x480 (plenty for a 320px-wide luma grid),
        // else the smallest advertised.
        val bigEnough = sizes.filter { it.width >= 640 && it.height >= 480 }
        val pool = if (bigEnough.isNotEmpty()) bigEnough else sizes
        return pool.minByOrNull { it.width * it.height }!!
    }

    private fun pickJpegSize(map: StreamConfigurationMap): Size {
        val sizes = map.getOutputSizes(ImageFormat.JPEG)?.toList()
            ?: throw IllegalStateException("no JPEG sizes")
        // Largest advertised up to 2560px wide: full-res enough for AI
        // evaluation without multi-megabyte frames on old hardware.
        val capped = sizes.filter { it.width <= 2560 && it.height <= 1920 }
        val pool = if (capped.isNotEmpty()) capped else sizes
        return pool.maxByOrNull { it.width * it.height }!!
    }

    private fun pickFpsRange(chars: CameraCharacteristics): Range<Int>? {
        val ranges = chars.get(
            CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES
        ) ?: return null
        var bestExact: Range<Int>? = null
        var bestContaining: Range<Int>? = null
        var bestContainingSpan = Int.MAX_VALUE
        var bestAny: Range<Int>? = null
        for (r in ranges) {
            if (r.lower == targetFps && r.upper == targetFps) bestExact = r
            if (r.lower <= targetFps && targetFps <= r.upper) {
                val span = r.upper - r.lower
                if (span < bestContainingSpan) {
                    bestContainingSpan = span
                    bestContaining = r
                }
            }
            val cur = bestAny
            if (cur == null || kotlin.math.abs(r.lower - targetFps) <
                kotlin.math.abs(cur.lower - targetFps)
            ) {
                bestAny = r
            }
        }
        return bestExact ?: bestContaining ?: bestAny
    }

    /** Y plane -> downsampled luma grid (~320px wide). Null on bad frames. */
    private fun yuvToGrayFrame(image: android.media.Image): GrayFrame? {
        val plane = image.planes.getOrNull(0) ?: return null
        val w = image.width
        val h = image.height
        if (w <= 0 || h <= 0) return null
        val step = maxOf(1, (w + TARGET_GRAY_WIDTH - 1) / TARGET_GRAY_WIDTH)
        val outW = (w + step - 1) / step
        val outH = (h + step - 1) / step
        val buffer = plane.buffer
        val rowStride = plane.rowStride
        val pixelStride = plane.pixelStride
        val out = ByteArray(outW * outH)
        // Absolute gets: the planes' buffers are not guaranteed position 0.
        for (oy in 0 until outH) {
            val srcRow = oy * step * rowStride
            val dstRow = oy * outW
            for (ox in 0 until outW) {
                out[dstRow + ox] = buffer.get(srcRow + ox * step * pixelStride)
            }
        }
        return GrayFrame(outW, outH, out)
    }

    companion object {
        private const val TAG = "CameraPipeline"
        const val TARGET_GRAY_WIDTH = 320
    }
}
