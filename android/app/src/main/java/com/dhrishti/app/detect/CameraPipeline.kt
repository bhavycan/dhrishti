package com.dhrishti.app.detect

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.hardware.camera2.CameraCharacteristics
import android.os.SystemClock
import android.util.Size
import androidx.annotation.OptIn
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.UseCase
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import com.dhrishti.app.Log
import com.dhrishti.app.fusion.CameraFov
import java.nio.ByteBuffer
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * CameraX -> rotate + letterbox -> [YoloDetector] on one analysis thread (plan §7.1/§7.3).
 *
 * KEEP_ONLY_LATEST: frames are dropped, never queued. The detector is created lazily
 * on the analysis thread (the GPU delegate must stay on one thread). Bitmaps and
 * buffers are reused across frames.
 */
class CameraPipeline(private val context: Context, private val listener: Listener) {

    interface Listener {
        /** Called on the analysis thread for every analysed frame. */
        fun onFrame(frame: DetectionFrame)
        fun onDetectorReady(accelerator: String, inputSize: Int)
        fun onDetectorFailed(reason: String)
        /** Horizontal and vertical FOV of the upright image, from Camera2 characteristics. */
        fun onCameraFov(hfovDeg: Double, vfovDeg: Double)
    }

    private val executor: ExecutorService = Executors.newSingleThreadExecutor { r -> Thread(r, "DhrishtiCamera") }
    private var provider: ProcessCameraProvider? = null
    private var camera: Camera? = null

    // Analysis-thread state.
    private var detector: YoloDetector? = null
    private var detectorFailed = false
    private var src: Bitmap? = null
    private var packed: ByteBuffer? = null
    private var rowBytes: ByteArray? = null
    private var letterboxed: Bitmap? = null
    private var canvas: Canvas? = null
    private var letterbox: Letterbox? = null
    private val matrix = Matrix()
    private val rect = RectF()
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
    private var reportedHfov = false

    /** Bind analysis (and the debug preview if [previewView] != null). Main thread. */
    fun bind(owner: LifecycleOwner, previewView: PreviewView?) {
        val future = ProcessCameraProvider.getInstance(context)
        future.addListener({
            try {
                val p = future.get()
                provider = p
                p.unbindAll()
                val selector = ResolutionSelector.Builder()
                    .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
                    .setResolutionStrategy(
                        ResolutionStrategy(Size(640, 480), ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER)
                    )
                    .build()
                val analysis = ImageAnalysis.Builder()
                    .setResolutionSelector(selector)
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                    .build()
                    .also { it.setAnalyzer(executor, ::analyze) }
                val useCases = mutableListOf<UseCase>(analysis)
                if (previewView != null) {
                    useCases += Preview.Builder().setResolutionSelector(selector).build()
                        .also { it.surfaceProvider = previewView.surfaceProvider }
                }
                reportedHfov = false
                camera = p.bindToLifecycle(owner, CameraSelector.DEFAULT_BACK_CAMERA, *useCases.toTypedArray())
                Log.i("Camera bound (preview=${previewView != null})")
            } catch (e: Exception) {
                Log.e("Camera bind failed", e)
            }
        }, ContextCompat.getMainExecutor(context))
    }

    fun unbind() {
        provider?.unbindAll()
        camera = null
    }

    /** Release everything; the pipeline can't be used afterwards. */
    fun shutdown() {
        unbind()
        executor.execute {
            detector?.close()
            detector = null
        }
        executor.shutdown()
    }

    // ------------------------------------------------------------------ analysis thread

    private fun analyze(image: ImageProxy) {
        image.use {
            val started = SystemClock.elapsedRealtime()
            val det = detectorOrNull()
            val rotation = image.imageInfo.rotationDegrees
            val w = image.width
            val h = image.height
            val uprightW = if (rotation % 180 == 0) w else h
            val uprightH = if (rotation % 180 == 0) h else w

            if (!reportedHfov) {
                reportedHfov = true
                cameraFov(rotation)?.let { (h, v) -> listener.onCameraFov(h, v) }
            }

            val frameAgeMs = (SystemClock.elapsedRealtimeNanos() - image.imageInfo.timestamp) / 1_000_000
            var detections = emptyList<Detection>()
            var inferenceMs = 0L

            if (det != null) {
                val bitmap = copyToBitmap(image)
                val lb = letterboxFor(uprightW, uprightH, det.inputSize)
                drawLetterboxed(bitmap, rotation, lb)
                val t0 = SystemClock.elapsedRealtime()
                detections = det.detect(letterboxed!!, lb)
                inferenceMs = SystemClock.elapsedRealtime() - t0
            }

            listener.onFrame(
                DetectionFrame(
                    detections = detections,
                    width = uprightW,
                    height = uprightH,
                    capturedAtMs = started,
                    inferenceMs = inferenceMs,
                    // Only meaningful if the sensor timestamp uses the realtime clock.
                    frameAgeMs = if (frameAgeMs in 0..5_000) frameAgeMs + (SystemClock.elapsedRealtime() - started) else -1,
                )
            )
        }
    }

    private fun detectorOrNull(): YoloDetector? {
        detector?.let { return it }
        if (detectorFailed) return null
        return try {
            YoloDetector.create(context).also {
                detector = it
                listener.onDetectorReady(it.accelerator, it.inputSize)
            }
        } catch (e: Exception) {
            Log.e("YOLO init failed", e)
            detectorFailed = true
            listener.onDetectorFailed(e.message ?: e.javaClass.simpleName)
            null
        }
    }

    private fun copyToBitmap(image: ImageProxy): Bitmap {
        val w = image.width
        val h = image.height
        val bmp = src?.takeIf { it.width == w && it.height == h }
            ?: Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { src = it }
        val plane = image.planes[0]
        val buffer = plane.buffer
        buffer.rewind()
        if (plane.rowStride == w * 4) {
            bmp.copyPixelsFromBuffer(buffer)
        } else {
            // Rows are padded: pack them first.
            val out = packed?.takeIf { it.capacity() == w * h * 4 }
                ?: ByteBuffer.allocateDirect(w * h * 4).also { packed = it }
            val row = rowBytes?.takeIf { it.size == w * 4 } ?: ByteArray(w * 4).also { rowBytes = it }
            out.rewind()
            for (y in 0 until h) {
                buffer.position(y * plane.rowStride)
                buffer.get(row, 0, w * 4)
                out.put(row)
            }
            out.rewind()
            bmp.copyPixelsFromBuffer(out)
        }
        return bmp
    }

    private fun letterboxFor(w: Int, h: Int, size: Int): Letterbox {
        letterbox?.let { if (it.srcWidth == w && it.srcHeight == h && it.dstSize == size) return it }
        if (letterboxed?.width != size) {
            letterboxed = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888).also { canvas = Canvas(it) }
        }
        return Letterbox(w, h, size).also { letterbox = it }
    }

    /** Rotate upright, scale to fit and center on gray (114, as Ultralytics pads). */
    private fun drawLetterboxed(bitmap: Bitmap, rotation: Int, lb: Letterbox) {
        matrix.reset()
        matrix.setRotate(rotation.toFloat())
        rect.set(0f, 0f, bitmap.width.toFloat(), bitmap.height.toFloat())
        matrix.mapRect(rect)
        matrix.postTranslate(-rect.left, -rect.top)
        matrix.postScale(lb.scale, lb.scale)
        matrix.postTranslate(lb.padX, lb.padY)
        val c = canvas!!
        c.drawColor(PAD_COLOR)
        c.drawBitmap(bitmap, matrix, paint)
    }

    @SuppressLint("RestrictedApi")
    @OptIn(ExperimentalCamera2Interop::class)
    /** (HFOV, VFOV) of the upright image, or null if Camera2 doesn't report it. */
    private fun cameraFov(rotation: Int): Pair<Double, Double>? = try {
        val info = Camera2CameraInfo.from(camera?.cameraInfo ?: return null)
        val size = info.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
        val focal = info.getCameraCharacteristic(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull()
        if (size == null || focal == null || focal <= 0f) null
        else Pair(
            CameraFov.horizontalFovDeg(size.width, size.height, focal, rotation),
            CameraFov.verticalFovDeg(size.width, size.height, focal, rotation),
        ).also { (h, v) ->
            Log.i("Camera sensor ${size.width}x${size.height} mm, f=$focal mm, rotation $rotation -> HFOV %.1f°, VFOV %.1f°".format(h, v))
        }
    } catch (e: Exception) {
        Log.w("Camera FOV unavailable: $e")
        null
    }

    companion object {
        private val PAD_COLOR = Color.rgb(114, 114, 114)
    }
}
