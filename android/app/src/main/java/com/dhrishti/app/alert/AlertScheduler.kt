package com.dhrishti.app.alert

import com.dhrishti.app.ble.GroundStatus
import com.dhrishti.app.ble.SensorPacket
import com.dhrishti.app.ble.Zone
import com.dhrishti.app.fusion.FusedObject
import com.dhrishti.app.fusion.FusionEngine

enum class Priority { P0, P1, P2 }

data class Utterance(
    val text: String,
    val priority: Priority,
    /** Interrupt whatever is being said (P0 only). */
    val flush: Boolean,
    /** Set for ground hazards, so the tone engine can add its hazard tone. */
    val hazard: GroundStatus? = null,
)

/**
 * Decides what to say and when (plan §7.6). Pure logic, no Android.
 *
 * Feed it every sensor packet ([onPacket]), each camera frame's stable, announceable
 * objects ([onObjects]), and [onSensorStale] when the link goes stale; call [poll]
 * often (every packet/frame or ~25 ms) with whether speech is playing.
 *
 * Queueing: nothing is stored for later. Each poll picks the best alert that is true
 * *now*; while speech plays, non-urgent alerts wait, and if the condition goes away
 * meanwhile it is never said. This is the "at most one pending, never stale" rule.
 * P0 (ground hazards) interrupts.
 */
class AlertScheduler(private val phrases: Phrases) {

    private var lastPacket: SensorPacket? = null

    private var groundStatus: GroundStatus? = null
    private var groundCount = 0
    private val zoneCount = IntArray(Zone.entries.size)

    private var objects: List<FusedObject> = emptyList()
    private var objectsAtMs = Long.MIN_VALUE

    /**
     * Speak camera object names. When false the camera is ignored here: only the
     * sensors speak, and a camera object no longer hides the sensor alert for its zone.
     */
    var objectNamesEnabled = true

    /**
     * Stairs going up ahead, from the forward profile (stairs detection button on, and
     * already confirmed over a few frames). Set before each [poll]; spoken like a ground
     * hazard: once, then every [GROUND_REPEAT_MS] while it lasts.
     */
    var stairsUpAhead = false

    private class Spoken(val atMs: Long, val band: Int)

    private val cooldowns = HashMap<String, Spoken>()
    /** Ground hazard keys that were spoken -> when that hazard was last present. */
    private val groundLastSeen = HashMap<String, Long>()

    private class Candidate(
        val key: String,
        val text: String,
        val priority: Priority,
        val distanceMm: Int?,
        /** Higher = closer; a closer band than last time bypasses the cooldown. */
        val band: Int,
        val cooldownMs: Long,
        val hazard: GroundStatus? = null,
        /** Other keys to put on cooldown when this is spoken ("never say both"). */
        val alsoCovers: List<Pair<String, Int>> = emptyList(),
    )

    // ------------------------------------------------------------------ inputs

    fun onPacket(p: SensorPacket) {
        lastPacket = p

        val g = p.groundStatus.takeIf { p.downValid && it in GROUND_ALERTS }
        if (g != null && g == groundStatus) {
            groundCount++
        } else {
            groundStatus = g
            groundCount = if (g != null) 1 else 0
        }

        for (z in Zone.entries) {
            val mm = p.zoneMm(z)
            zoneCount[z.ordinal] = if (mm != null && mm <= OBSTACLE_SPEAK_MM) zoneCount[z.ordinal] + 1 else 0
        }
    }

    /** Sensor link stale: forget readings and debounce state; sensor alerts stop. */
    fun onSensorStale() {
        lastPacket = null
        groundStatus = null
        groundCount = 0
        zoneCount.fill(0)
        stairsUpAhead = false
    }

    /** Stable, announceable (whitelisted) objects of the latest camera frame. */
    fun onObjects(stable: List<FusedObject>, nowMs: Long) {
        objects = stable
        objectsAtMs = nowMs
    }

    fun reset() {
        onSensorStale()
        objects = emptyList()
        objectsAtMs = Long.MIN_VALUE
        cooldowns.clear()
        groundLastSeen.clear()
    }

    // ------------------------------------------------------------------ decision

    fun poll(nowMs: Long, speaking: Boolean): Utterance? {
        rearmClearedGroundHazards(nowMs)
        val best = candidates(nowMs)
            .filter { eligible(it, nowMs) }
            .minWithOrNull(compareBy<Candidate> { it.priority }.thenBy(nullsLast()) { it.distanceMm })
            ?: return null

        val urgent = best.priority == Priority.P0
        if (speaking && !urgent) return null

        cooldowns[best.key] = Spoken(nowMs, best.band)
        for ((key, band) in best.alsoCovers) cooldowns[key] = Spoken(nowMs, band)
        return Utterance(best.text, best.priority, flush = urgent, hazard = best.hazard)
    }

    /**
     * Ground hazards are said once (then again only every [GROUND_REPEAT_MS] while they
     * persist). One that has been gone for [GROUND_REARM_MS] is re-armed, so the next
     * step is announced at once; a shorter gap is sway, not a new step.
     */
    private fun rearmClearedGroundHazards(nowMs: Long) {
        val present = setOfNotNull(groundStatus?.let { groundKey(it) }, STAIRS_UP_KEY.takeIf { stairsUpAhead })
        val spoken = cooldowns.keys.filter { it.startsWith(GROUND_KEY_PREFIX) }
        for (key in spoken) {
            // Measured from the last time the hazard was seen (or said).
            val lastSeen = if (key in present) nowMs else groundLastSeen[key] ?: cooldowns.getValue(key).atMs
            groundLastSeen[key] = lastSeen
            if (nowMs - lastSeen >= GROUND_REARM_MS) {
                cooldowns.remove(key)
                groundLastSeen.remove(key)
            }
        }
    }

    private fun eligible(c: Candidate, nowMs: Long): Boolean {
        val last = cooldowns[c.key] ?: return true
        return nowMs - last.atMs >= c.cooldownMs || c.band > last.band
    }

    private fun candidates(nowMs: Long): List<Candidate> {
        val out = ArrayList<Candidate>()
        val p = lastPacket

        // P0: ground hazards, held for GROUND_DEBOUNCE consecutive packets.
        val g = groundStatus
        if (g != null && groundCount >= GROUND_DEBOUNCE) {
            if (g == GroundStatus.OBSTACLE) {
                // Something low, right in front, that the forward sensor misses (it looks
                // over it). If the forward sensor does see something close in the center,
                // its own alert covers this.
                val forwardCenter = p?.zoneMm(Zone.CENTER)
                if (forwardCenter == null || forwardCenter > BLOCKED_MM) {
                    out += Candidate(
                        key = groundKey(g),
                        text = phrases.objectAlert(null, Zone.CENTER, 0), // "Obstacle, center, very close"
                        priority = Priority.P0,
                        distanceMm = 0,
                        band = 0,
                        cooldownMs = GROUND_REPEAT_MS,
                        alsoCovers = listOf(obstacleKey(Zone.CENTER) to obstacleBand(0)),
                    )
                }
            } else {
                val text = if (g == GroundStatus.DROP) phrases.stepDown else phrases.stepUp
                out += Candidate(groundKey(g), text, Priority.P0, null, 0, GROUND_REPEAT_MS, hazard = g)
            }
        }

        // P1: stairs going up (forward profile). Covers the center obstacle: same thing.
        if (stairsUpAhead) {
            out += Candidate(
                key = STAIRS_UP_KEY,
                text = phrases.stairsUp,
                priority = Priority.P1,
                distanceMm = null,
                band = 0,
                cooldownMs = GROUND_REPEAT_MS,
                alsoCovers = listOfNotNull(p?.zoneMm(Zone.CENTER)?.let { obstacleKey(Zone.CENTER) to obstacleBand(it) }),
            )
        }

        // Named objects (camera), only if the frame is recent.
        val objs = if (objectNamesEnabled && nowMs - objectsAtMs <= OBJECT_MAX_AGE_MS) {
            objects.filter(FusionEngine::isPathRelevant)
        } else {
            emptyList()
        }
        val namedZones = objs.flatMapTo(HashSet()) { it.sensorZones }
        for (o in objs) {
            out += Candidate(
                key = "obj:${o.label}:${o.direction}",
                text = phrases.objectAlert(o.label, o.direction, o.distanceMm),
                priority = if (o.direction == Zone.CENTER) Priority.P1 else Priority.P2,
                distanceMm = o.distanceMm,
                band = objectBand(o.distanceMm),
                cooldownMs = OBJECT_COOLDOWN_MS,
                alsoCovers = o.sensorZones.mapNotNull { z -> p?.zoneMm(z)?.let { obstacleKey(z) to obstacleBand(it) } },
            )
        }

        // Unnamed obstacles (forward sensor).
        if (p != null) {
            val debounced = Zone.entries.filter { zoneCount[it.ordinal] >= OBSTACLE_DEBOUNCE }
            val mm = debounced.associateWith { p.zoneMm(it)!! }
            if (debounced.size == Zone.entries.size && mm.values.all { it <= BLOCKED_MM }) {
                val nearest = mm.values.min()
                out += Candidate(
                    key = "blocked",
                    text = phrases.blockedAhead,
                    priority = Priority.P1,
                    distanceMm = nearest,
                    band = obstacleBand(nearest),
                    cooldownMs = OBSTACLE_COOLDOWN_MS,
                    alsoCovers = mm.map { (z, d) -> obstacleKey(z) to obstacleBand(d) },
                )
            } else {
                for (z in debounced) {
                    if (z in namedZones) continue // named beats unnamed
                    val d = mm.getValue(z)
                    out += Candidate(
                        key = obstacleKey(z),
                        text = phrases.objectAlert(null, z, d),
                        priority = if (z == Zone.CENTER) Priority.P1 else Priority.P2,
                        distanceMm = d,
                        band = obstacleBand(d),
                        cooldownMs = OBSTACLE_COOLDOWN_MS,
                    )
                }
            }
        }
        return out
    }

    companion object {
        /** Forward-sensor zones closer than this are spoken as obstacles. */
        const val OBSTACLE_SPEAK_MM = 1500
        /** All three zones within this -> "Blocked ahead". */
        const val BLOCKED_MM = 1000
        const val OBSTACLE_DEBOUNCE = 3 // packets (~150 ms)
        const val GROUND_DEBOUNCE = 2   // packets
        const val OBSTACLE_COOLDOWN_MS = 4_000L
        const val OBJECT_COOLDOWN_MS = 4_000L
        /** A ground hazard that persists is repeated this often (said once, not every 3 s). */
        const val GROUND_REPEAT_MS = 10_000L
        /** A ground hazard gone this long counts as cleared: the next one is said at once. */
        const val GROUND_REARM_MS = 1_000L
        /** Camera objects older than this are ignored (stalled camera = no stale names). */
        const val OBJECT_MAX_AGE_MS = 700L

        private val GROUND_ALERTS = setOf(GroundStatus.DROP, GroundStatus.RAISED, GroundStatus.OBSTACLE)

        private const val GROUND_KEY_PREFIX = "ground:"

        private fun groundKey(g: GroundStatus) = "$GROUND_KEY_PREFIX$g"

        private const val STAIRS_UP_KEY = "${GROUND_KEY_PREFIX}STAIRS_UP"

        private fun obstacleKey(z: Zone) = "obs:$z"

        /** >1.0 m = 0, 0.5..1.0 m = 1, < 0.5 m = 2. */
        fun obstacleBand(mm: Int): Int = when {
            mm < 500 -> 2
            mm <= 1000 -> 1
            else -> 0
        }

        /** unknown = 0, > 2 m = 1, 1..2 m = 2, 0.5..1 m = 3, < 0.5 m = 4. */
        fun objectBand(mm: Int?): Int = when {
            mm == null -> 0
            mm > 2000 -> 1
            mm > 1000 -> 2
            mm >= 500 -> 3
            else -> 4
        }
    }
}
