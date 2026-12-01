package com.dhrishti.app.detect

import com.dhrishti.app.ble.Zone
import com.dhrishti.app.fusion.FusedObject

/**
 * Reduces flicker (plan §7.6): an object is reported only once its (label, direction)
 * has been seen in at least [minHits] of the last [window] frames, including this one.
 *
 * Builder's call: class + direction matching instead of an IoU tracker. Simpler and
 * enough for "is there a stable chair on the left"; an object crossing a zone
 * boundary starts a new track (a short delay, not a false alert).
 */
class StabilityTracker(private val window: Int = 5, private val minHits: Int = 3) {

    private data class Key(val label: String, val direction: Zone)

    private val history = ArrayDeque<Set<Key>>()

    /** @return this frame's stable objects, one per (label, direction): the nearest one. */
    fun update(frame: List<FusedObject>): List<FusedObject> {
        val byKey = frame.groupBy { Key(it.label, it.direction) }
        history.addLast(byKey.keys)
        while (history.size > window) history.removeFirst()

        return byKey.mapNotNull { (key, objects) ->
            val hits = history.count { key in it }
            if (hits < minHits) null
            else objects.minWith(compareBy<FusedObject, Int?>(nullsLast()) { it.distanceMm }.thenByDescending { it.detection.confidence })
        }
    }

    fun reset() = history.clear()
}
