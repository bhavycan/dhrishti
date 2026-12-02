package com.dhrishti.app.detect

/** Axis-aligned box in pixels of the upright (rotated) camera image. */
data class Box(val left: Float, val top: Float, val right: Float, val bottom: Float) {
    val width: Float get() = (right - left).coerceAtLeast(0f)
    val height: Float get() = (bottom - top).coerceAtLeast(0f)
    val area: Float get() = width * height
    val centerX: Float get() = (left + right) / 2f

    fun iou(other: Box): Float {
        val ix = (minOf(right, other.right) - maxOf(left, other.left)).coerceAtLeast(0f)
        val iy = (minOf(bottom, other.bottom) - maxOf(top, other.top)).coerceAtLeast(0f)
        val inter = ix * iy
        val union = area + other.area - inter
        return if (union <= 0f) 0f else inter / union
    }
}

data class Detection(
    val classId: Int,
    val label: String,
    val confidence: Float,
    val box: Box,
)

/** One analysed camera frame. Coordinates are in the upright image ([width] x [height]). */
data class DetectionFrame(
    val detections: List<Detection>,
    val width: Int,
    val height: Int,
    /** `SystemClock.elapsedRealtime()` when the frame was captured. */
    val capturedAtMs: Long,
    val inferenceMs: Long,
    /** Capture -> end of analysis, ms; -1 if the camera clock can't be compared. */
    val frameAgeMs: Long = -1,
)

/** Classes that are spoken (plan §7.4). Everything else is detected and drawn, not spoken. */
object ObjectFilter {
    val ANNOUNCED: Set<String> = setOf(
        "person", "bicycle", "car", "motorcycle", "bus", "truck", "train",
        "traffic light", "stop sign", "fire hydrant", "bench",
        "dog", "cow", "horse", "cat",
        "chair", "couch", "bed", "dining table", "potted plant", "toilet",
        "suitcase", "umbrella", "backpack",
    )

    fun isAnnounced(label: String) = label in ANNOUNCED
}
