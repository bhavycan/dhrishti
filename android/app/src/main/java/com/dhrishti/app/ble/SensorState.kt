package com.dhrishti.app.ble

enum class LinkState {
    /** Not running (navigation stopped). */
    IDLE,
    /** Bluetooth permission missing. */
    NO_PERMISSION,
    /** Bluetooth adapter off. */
    BLUETOOTH_OFF,
    /** Android 10–11: location services off, BLE scans would return nothing. */
    LOCATION_OFF,
    SCANNING,
    CONNECTING,
    CONNECTED,
}

/**
 * Latest view of the chest sensor unit.
 *
 * @param receivedAtMs `SystemClock.elapsedRealtime()` when [packet] arrived.
 * @param versionMismatch true if the last notification had an unknown packet version.
 * @param commandsReady the unit has a command characteristic and its replies are subscribed
 *   (false with older firmware: no ground calibration).
 * @param groundBaselineMm the unit's current ground baseline, once it has reported it.
 * @param profileSupported the unit sends the forward profile (stairs detection; newer firmware).
 * @param profile the latest forward profile, received at [profileAtMs].
 */
data class SensorState(
    val link: LinkState = LinkState.IDLE,
    val packet: SensorPacket? = null,
    val receivedAtMs: Long = 0,
    val versionMismatch: Boolean = false,
    val packetsPerSecond: Int = 0,
    val commandsReady: Boolean = false,
    val groundBaselineMm: Int? = null,
    val profileSupported: Boolean = false,
    val profile: ForwardProfile? = null,
    val profileAtMs: Long = 0,
) {
    /** Stale: not connected, no packet yet, or no packet for more than [STALE_MS]. */
    fun isStale(nowMs: Long): Boolean =
        link != LinkState.CONNECTED || packet == null || nowMs - receivedAtMs > STALE_MS

    /** The packet, only if it is fresh. Everything that drives alerts should use this. */
    fun freshPacket(nowMs: Long): SensorPacket? = if (isStale(nowMs)) null else packet

    /** The forward profile, only if the link is up and it is no older than [STALE_MS]. */
    fun freshProfile(nowMs: Long): ForwardProfile? =
        if (link == LinkState.CONNECTED && profile != null && nowMs - profileAtMs <= STALE_MS) profile else null

    companion object {
        const val STALE_MS = 500L
    }
}
