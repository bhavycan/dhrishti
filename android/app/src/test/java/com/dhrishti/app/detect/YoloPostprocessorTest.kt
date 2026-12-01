package com.dhrishti.app.detect

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class YoloPostprocessorTest {

    private val labels = listOf("person", "chair")

    // --- letterbox ---------------------------------------------------------------------

    @Test
    fun letterboxPortraitIntoSquare() {
        val lb = Letterbox(srcWidth = 480, srcHeight = 640, dstSize = 320)
        assertEquals(0.5f, lb.scale, 1e-6f)
        assertEquals(40f, lb.padX, 1e-6f)
        assertEquals(0f, lb.padY, 1e-6f)
        assertEquals(0f, lb.toSrcX(40f), 1e-4f)
        assertEquals(480f, lb.toSrcX(280f), 1e-4f)
        assertEquals(640f, lb.toSrcY(320f), 1e-4f)
    }

    @Test
    fun letterboxLandscapeIntoSquare() {
        val lb = Letterbox(srcWidth = 640, srcHeight = 480, dstSize = 320)
        assertEquals(0f, lb.padX, 1e-6f)
        assertEquals(40f, lb.padY, 1e-6f)
        assertEquals(240f, lb.toSrcY(160f), 1e-4f) // input center -> image center
    }

    @Test
    fun boxMappingClipsToImage() {
        val lb = Letterbox(srcWidth = 480, srcHeight = 640, dstSize = 320)
        val b = lb.toSrcBox(cx = 30f, cy = 160f, w = 40f, h = 400f) // spills past left pad and top/bottom
        assertEquals(0f, b.left, 1e-4f)
        assertEquals(0f, b.top, 1e-4f)
        assertEquals(640f, b.bottom, 1e-4f)
        assertEquals(20f, b.right, 1e-4f) // x 50 in input -> (50-40)/0.5
    }

    // --- decode --------------------------------------------------------------------------

    // Three anchors, two classes, normalized xywh (as Ultralytics TFLite exports).
    // anchor 0: person 0.90 at center, anchor 1: chair 0.30 (below threshold), anchor 2: chair 0.80 top-left.
    private val anchors = listOf(
        floatArrayOf(0.5f, 0.5f, 0.25f, 0.5f, 0.90f, 0.05f),
        floatArrayOf(0.2f, 0.2f, 0.10f, 0.10f, 0.10f, 0.30f),
        floatArrayOf(0.25f, 0.25f, 0.125f, 0.125f, 0.02f, 0.80f),
    ) + List(7) { floatArrayOf(0.5f, 0.5f, 0.1f, 0.1f, 0.01f, 0.01f) } // padding: real heads have N >> 4+nc

    private fun channelsFirst(a: List<FloatArray>, scale: Float = 1f): FloatArray {
        val ch = a[0].size
        return FloatArray(ch * a.size) { i ->
            val c = i / a.size
            val n = i % a.size
            a[n][c] * (if (c < 4) scale else 1f)
        }
    }

    private fun channelsLast(a: List<FloatArray>): FloatArray = a.flatMap { it.toList() }.toFloatArray()

    private val N = anchors.size

    private val square = Letterbox(srcWidth = 320, srcHeight = 320, dstSize = 320)

    @Test
    fun decodesChannelsFirstNormalized() {
        val p = YoloPostprocessor(labels)
        val dets = p.process(channelsFirst(anchors), intArrayOf(1, 6, N), 320, square)
        assertEquals(2, dets.size)
        val person = dets[0]
        assertEquals("person", person.label)
        assertEquals(0, person.classId)
        assertEquals(0.90f, person.confidence, 1e-6f)
        assertEquals(Box(120f, 80f, 200f, 240f), person.box)
        assertEquals("chair", dets[1].label)
        assertEquals(Box(60f, 60f, 100f, 100f), dets[1].box)
    }

    @Test
    fun decodesChannelsLastIdentically() {
        val p = YoloPostprocessor(labels)
        val first = p.process(channelsFirst(anchors), intArrayOf(1, 6, N), 320, square)
        val last = p.process(channelsLast(anchors), intArrayOf(1, N, 6), 320, square)
        assertEquals(first, last)
    }

    @Test
    fun decodesPixelCoordinates() {
        val p = YoloPostprocessor(labels)
        val normalized = p.process(channelsFirst(anchors), intArrayOf(1, 6, N), 320, square)
        val pixels = p.process(channelsFirst(anchors, scale = 320f), intArrayOf(1, 6, N), 320, square)
        assertEquals(normalized, pixels)
    }

    @Test
    fun mapsThroughLetterbox() {
        val p = YoloPostprocessor(labels)
        val lb = Letterbox(srcWidth = 480, srcHeight = 640, dstSize = 320)
        val person = p.process(channelsFirst(anchors), intArrayOf(1, 6, N), 320, lb)[0]
        // input box x 120..200, y 80..240 -> src ((x-40)/0.5, y/0.5)
        assertEquals(Box(160f, 160f, 320f, 480f), person.box)
    }

    @Test
    fun unknownClassIdGetsPlaceholderLabel() {
        val p = YoloPostprocessor(listOf("person")) // labels file shorter than the model
        val dets = p.process(channelsFirst(anchors), intArrayOf(1, 6, N), 320, square)
        assertEquals("class 1", dets[1].label)
    }

    // --- NMS -------------------------------------------------------------------------------

    @Test
    fun nmsSuppressesOverlappingSameClassOnly() {
        val a = Detection(0, "person", 0.9f, Box(0f, 0f, 100f, 100f))
        val b = Detection(0, "person", 0.8f, Box(10f, 10f, 110f, 110f))   // IoU ~0.68 with a
        val c = Detection(1, "chair", 0.7f, Box(5f, 5f, 105f, 105f))      // other class
        val d = Detection(0, "person", 0.6f, Box(200f, 200f, 300f, 300f)) // far away
        val kept = YoloPostprocessor.nms(listOf(d, b, c, a), iouThreshold = 0.45f, maxDetections = 10)
        assertEquals(listOf(a, c, d), kept)
    }

    @Test
    fun nmsKeepsLowOverlap() {
        val a = Detection(0, "person", 0.9f, Box(0f, 0f, 100f, 100f))
        val b = Detection(0, "person", 0.8f, Box(60f, 0f, 160f, 100f))   // IoU 0.25
        assertEquals(listOf(a, b), YoloPostprocessor.nms(listOf(a, b), 0.45f, 10))
    }

    @Test
    fun nmsCapsCount() {
        val many = (0 until 20).map { Detection(0, "person", 1f - it * 0.01f, Box(it * 200f, 0f, it * 200f + 100f, 100f)) }
        assertEquals(5, YoloPostprocessor.nms(many, 0.45f, maxDetections = 5).size)
    }

    @Test
    fun iou() {
        assertEquals(1f, Box(0f, 0f, 10f, 10f).iou(Box(0f, 0f, 10f, 10f)), 1e-6f)
        assertEquals(0f, Box(0f, 0f, 10f, 10f).iou(Box(20f, 20f, 30f, 30f)), 1e-6f)
        assertTrue(Box(0f, 0f, 10f, 10f).iou(Box(5f, 0f, 15f, 10f)) in 0.33f..0.34f)
    }
}
