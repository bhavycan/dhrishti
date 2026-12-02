package com.dhrishti.app.detect

import android.content.Context
import android.graphics.Bitmap
import android.os.SystemClock
import com.dhrishti.app.Log
import org.tensorflow.lite.DataType
import org.tensorflow.lite.Interpreter
import org.tensorflow.lite.gpu.CompatibilityList
import org.tensorflow.lite.gpu.GpuDelegate
import java.io.Closeable
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel

/**
 * YOLO on LiteRT (plan §7.3). GPU delegate first, CPU (XNNPACK, 4 threads) if the GPU
 * delegate fails. Input size and class count come from the model tensors and
 * labels.txt, so a custom model is a drop-in swap (G6).
 *
 * Must be created, used and closed on one thread (the GPU delegate requires it).
 * All buffers are allocated once; [detect] allocates only the small result list.
 */
class YoloDetector private constructor(
    private val interpreter: Interpreter,
    private val gpu: GpuDelegate?,
    labels: List<String>,
) : Closeable {

    val accelerator: String = if (gpu != null) "GPU" else "CPU"

    private val inputTensor = interpreter.getInputTensor(0)
    private val outputTensor = interpreter.getOutputTensor(0)

    /** Square input size (pixels), e.g. 320. NHWC [1, S, S, 3]. */
    val inputSize: Int = inputTensor.shape()[1]
    private val inputIsFloat = inputTensor.dataType() == DataType.FLOAT32
    private val outputShape: IntArray = outputTensor.shape()

    private val pixels = IntArray(inputSize * inputSize)
    private val input: ByteBuffer = ByteBuffer
        .allocateDirect(inputSize * inputSize * 3 * if (inputIsFloat) 4 else 1)
        .order(ByteOrder.nativeOrder())
    private val outputBuffer: ByteBuffer = ByteBuffer
        .allocateDirect(outputShape.fold(1) { a, b -> a * b } * 4)
        .order(ByteOrder.nativeOrder())
    private val output = FloatArray(outputShape.fold(1) { a, b -> a * b })

    private val post = YoloPostprocessor(labels)

    init {
        require(inputTensor.shape().size == 4 && inputTensor.shape()[3] == 3) {
            "expected NHWC [1,S,S,3] input, got ${inputTensor.shape().contentToString()}"
        }
        require(inputIsFloat || inputTensor.dataType() == DataType.UINT8) {
            "unsupported input type ${inputTensor.dataType()}"
        }
        require(outputTensor.dataType() == DataType.FLOAT32) { "unsupported output type ${outputTensor.dataType()}" }
        Log.i(
            "YOLO ready: $accelerator, input ${inputTensor.shape().contentToString()} ${inputTensor.dataType()}, " +
                "output ${outputShape.contentToString()}, ${labels.size} labels"
        )
    }

    /**
     * @param letterboxed an [inputSize] x [inputSize] ARGB bitmap, already rotated upright
     *   and letterboxed as described by [letterbox].
     */
    fun detect(letterboxed: Bitmap, letterbox: Letterbox): List<Detection> {
        letterboxed.getPixels(pixels, 0, inputSize, 0, 0, inputSize, inputSize)
        input.rewind()
        if (inputIsFloat) {
            for (p in pixels) {
                input.putFloat(((p shr 16) and 0xFF) / 255f)
                input.putFloat(((p shr 8) and 0xFF) / 255f)
                input.putFloat((p and 0xFF) / 255f)
            }
        } else {
            for (p in pixels) {
                input.put(((p shr 16) and 0xFF).toByte())
                input.put(((p shr 8) and 0xFF).toByte())
                input.put((p and 0xFF).toByte())
            }
        }
        input.rewind()
        outputBuffer.rewind()
        interpreter.run(input, outputBuffer)
        outputBuffer.rewind()
        outputBuffer.asFloatBuffer().get(output)
        return post.process(output, outputShape, inputSize, letterbox)
    }

    override fun close() {
        interpreter.close()
        gpu?.close()
    }

    companion object {
        const val MODEL_ASSET = "model.tflite"
        const val LABELS_ASSET = "labels.txt"

        /** Loads the model; GPU if possible, else CPU. Throws if the model is missing or unusable. */
        fun create(context: Context): YoloDetector {
            val model = loadModel(context)
            val labels = context.assets.open(LABELS_ASSET).bufferedReader().readLines().map { it.trim() }.filter { it.isNotEmpty() }

            val started = SystemClock.elapsedRealtime()
            val gpuAttempt = runCatching {
                CompatibilityList().use { compat ->
                    if (!compat.isDelegateSupportedOnThisDevice) error("GPU delegate not supported on this device")
                    val options = compat.bestOptionsForThisDevice.apply { setPrecisionLossAllowed(true) }
                    val delegate = GpuDelegate(options)
                    try {
                        Interpreter(model, Interpreter.Options().addDelegate(delegate)) to delegate
                    } catch (e: Throwable) {
                        delegate.close()
                        throw e
                    }
                }
            }
            val detector = gpuAttempt.fold(
                onSuccess = { (interpreter, delegate) -> YoloDetector(interpreter, delegate, labels) },
                onFailure = { e ->
                    Log.w("GPU delegate unavailable, using CPU: $e")
                    val options = Interpreter.Options().setNumThreads(4).setUseXNNPACK(true)
                    YoloDetector(Interpreter(model, options), null, labels)
                },
            )
            Log.i("YOLO init took ${SystemClock.elapsedRealtime() - started} ms")
            return detector
        }

        private fun loadModel(context: Context): MappedByteBuffer =
            context.assets.openFd(MODEL_ASSET).use { fd ->
                FileInputStream(fd.fileDescriptor).channel.use { ch ->
                    ch.map(FileChannel.MapMode.READ_ONLY, fd.startOffset, fd.declaredLength)
                }
            }
    }
}
