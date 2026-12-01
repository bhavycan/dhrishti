package com.dhrishti.app.detect

/**
 * Letterbox mapping between the upright source image and the square model input:
 * the image is scaled to fit and centered, with padding on the short side.
 */
class Letterbox(val srcWidth: Int, val srcHeight: Int, val dstSize: Int) {
    val scale: Float = minOf(dstSize.toFloat() / srcWidth, dstSize.toFloat() / srcHeight)
    val padX: Float = (dstSize - srcWidth * scale) / 2f
    val padY: Float = (dstSize - srcHeight * scale) / 2f

    fun toSrcX(x: Float): Float = (x - padX) / scale
    fun toSrcY(y: Float): Float = (y - padY) / scale

    /** Box given as center/size in model-input pixels -> source-image box, clipped. */
    fun toSrcBox(cx: Float, cy: Float, w: Float, h: Float): Box = Box(
        left = toSrcX(cx - w / 2f).coerceIn(0f, srcWidth.toFloat()),
        top = toSrcY(cy - h / 2f).coerceIn(0f, srcHeight.toFloat()),
        right = toSrcX(cx + w / 2f).coerceIn(0f, srcWidth.toFloat()),
        bottom = toSrcY(cy + h / 2f).coerceIn(0f, srcHeight.toFloat()),
    )
}

/**
 * Decodes a YOLOv8/YOLO11 detection head output (plan §7.3):
 * tensor [1, 4+nc, N] (Ultralytics default) or [1, N, 4+nc], rows = cx, cy, w, h,
 * then one score per class. Coordinates may be normalized (0..1, Ultralytics TFLite)
 * or in input pixels; both are handled. Then confidence threshold, class-wise NMS,
 * and mapping back through the letterbox.
 */
class YoloPostprocessor(
    private val labels: List<String>,
    private val confThreshold: Float = CONF_THRESHOLD,
    private val iouThreshold: Float = IOU_THRESHOLD,
    private val maxDetections: Int = MAX_DETECTIONS,
) {

    fun process(output: FloatArray, shape: IntArray, inputSize: Int, letterbox: Letterbox): List<Detection> {
        require(shape.size == 3 && shape[0] == 1) { "unexpected output shape ${shape.contentToString()}" }
        val a = shape[1]
        val b = shape[2]
        // Prefer the axis matching 4 + labels; otherwise the channel axis is the small one
        // (4 + nc, e.g. 84) and the anchor axis the large one (e.g. 2100 at 320 px).
        val channelsFirst = when {
            a == 4 + labels.size -> true
            b == 4 + labels.size -> false
            else -> a <= b
        }
        val channels = if (channelsFirst) a else b
        val anchors = if (channelsFirst) b else a
        val numClasses = channels - 4
        require(numClasses > 0) { "no class channels in ${shape.contentToString()}" }

        fun at(anchor: Int, channel: Int): Float =
            if (channelsFirst) output[channel * anchors + anchor] else output[anchor * channels + channel]

        // Pass 1: best class per anchor above the threshold.
        val candidates = ArrayList<IntArray>() // [anchor, classId]
        val scores = ArrayList<Float>()
        var maxCoord = 0f
        for (n in 0 until anchors) {
            var best = -1
            var bestScore = confThreshold
            for (c in 0 until numClasses) {
                val s = at(n, 4 + c)
                if (s >= bestScore) {
                    bestScore = s
                    best = c
                }
            }
            if (best < 0) continue
            candidates += intArrayOf(n, best)
            scores += bestScore
            for (k in 0 until 4) maxCoord = maxOf(maxCoord, at(n, k))
        }
        if (candidates.isEmpty()) return emptyList()

        // Normalized output never exceeds ~1; pixel output of a real box always does.
        val coordScale = if (maxCoord <= 2f) inputSize.toFloat() else 1f

        val detections = candidates.mapIndexed { i, (n, c) ->
            Detection(
                classId = c,
                label = labels.getOrNull(c) ?: "class $c",
                confidence = scores[i],
                box = letterbox.toSrcBox(
                    cx = at(n, 0) * coordScale,
                    cy = at(n, 1) * coordScale,
                    w = at(n, 2) * coordScale,
                    h = at(n, 3) * coordScale,
                ),
            )
        }
        return nms(detections, iouThreshold, maxDetections)
    }

    companion object {
        const val CONF_THRESHOLD = 0.40f
        const val IOU_THRESHOLD = 0.45f
        const val MAX_DETECTIONS = 50

        /** Greedy class-wise NMS; result sorted by confidence, highest first. */
        fun nms(detections: List<Detection>, iouThreshold: Float, maxDetections: Int): List<Detection> {
            val sorted = detections.sortedByDescending { it.confidence }
            val kept = ArrayList<Detection>()
            for (d in sorted) {
                if (kept.size >= maxDetections) break
                if (kept.none { it.classId == d.classId && it.box.iou(d.box) > iouThreshold }) kept += d
            }
            return kept
        }
    }
}
