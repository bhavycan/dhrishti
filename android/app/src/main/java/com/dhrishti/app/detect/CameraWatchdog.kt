package com.dhrishti.app.detect

/**
 * "Camera stopped" if no analysed frame for more than [stallMs] (plan §7.8), once per
 * stall; "recovered" when frames come back. Before the first frame the camera gets
 * [startupGraceMs] to open: that includes loading the YOLO model (2.3 s on the GPU of
 * the S20 FE), so the first frame arrives ~3.4 s after start. Pure logic; the caller
 * feeds frames and a ticker.
 */
class CameraWatchdog(
    private val stallMs: Long = 1_000,
    private val startupGraceMs: Long = 6_000,
) {
    enum class Event { CAMERA_STOPPED, CAMERA_RECOVERED }

    @Volatile private var lastFrameMs = 0L
    private var started = false
    private var startedAtMs = 0L
    private var gotFrame = false
    private var stalled = false

    fun start(nowMs: Long) {
        started = true
        startedAtMs = nowMs
        gotFrame = false
        stalled = false
        lastFrameMs = 0L
    }

    fun stop() {
        started = false
    }

    /** May be called from the analysis thread. */
    fun onFrame(nowMs: Long) {
        lastFrameMs = nowMs
    }

    fun update(nowMs: Long): Event? {
        if (!started) return null
        val last = lastFrameMs
        if (last > 0) gotFrame = true

        val silentFor = if (gotFrame) nowMs - last else nowMs - startedAtMs
        val limit = if (gotFrame) stallMs else startupGraceMs

        if (!stalled && silentFor > limit) {
            stalled = true
            return Event.CAMERA_STOPPED
        }
        if (stalled && gotFrame && silentFor <= stallMs) {
            stalled = false
            return Event.CAMERA_RECOVERED
        }
        return null
    }
}
