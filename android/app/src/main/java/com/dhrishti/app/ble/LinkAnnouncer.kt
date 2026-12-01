package com.dhrishti.app.ble

/**
 * Decides when to tell the user about the sensor link (anti-goal: silence must
 * never look like "all clear" when the sensor is gone).
 *
 * - fresh after stale -> SENSOR_CONNECTED
 * - stale after fresh -> SENSOR_DISCONNECTED (once per drop)
 * - never connected within [notConnectedGraceMs] of start -> SENSOR_NOT_CONNECTED (once)
 *
 * Pure logic; the caller feeds it `SensorState.isStale(now)` on a ticker.
 */
class LinkAnnouncer(private val notConnectedGraceMs: Long = DEFAULT_GRACE_MS) {

    enum class Event { SENSOR_CONNECTED, SENSOR_DISCONNECTED, SENSOR_NOT_CONNECTED }

    private var started = false
    private var startedAtMs = 0L
    private var wasFresh = false
    private var everConnected = false
    private var notConnectedAnnounced = false

    fun start(nowMs: Long) {
        started = true
        startedAtMs = nowMs
        wasFresh = false
        everConnected = false
        notConnectedAnnounced = false
    }

    fun stop() {
        started = false
    }

    fun update(stale: Boolean, nowMs: Long): Event? {
        if (!started) return null

        if (!stale) {
            if (wasFresh) return null
            wasFresh = true
            everConnected = true
            return Event.SENSOR_CONNECTED
        }

        if (wasFresh) {
            wasFresh = false
            return Event.SENSOR_DISCONNECTED
        }

        if (!everConnected && !notConnectedAnnounced && nowMs - startedAtMs >= notConnectedGraceMs) {
            notConnectedAnnounced = true
            return Event.SENSOR_NOT_CONNECTED
        }
        return null
    }

    companion object {
        /** Time to find and connect to the ESP32 before saying "Sensor not connected". */
        const val DEFAULT_GRACE_MS = 5_000L
    }
}
