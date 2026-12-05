package com.dhrishti.app.alert

import com.dhrishti.app.ble.Zone

/**
 * Words the scheduler speaks. Short, no "detected", no confidence numbers (plan §7.6).
 * The app uses [ResourcePhrases] (strings.xml, translatable); tests use [EnglishPhrases].
 */
interface Phrases {
    val stepDown: String
    val stepUp: String
    val stairsUp: String
    val blockedAhead: String
    val obstacle: String
    val veryClose: String

    fun zone(zone: Zone): String

    /** [halfMeters] = distance in 0.5 m units, >= 1 (1 = "0.5 meters", 2 = "1 meter"). */
    fun meters(halfMeters: Int): String

    fun label(raw: String): String = raw.replaceFirstChar { it.uppercaseChar() }

    /** Rounded to 0.5 m; under 0.5 m is "very close". */
    fun distance(mm: Int): String = if (mm < 500) veryClose else meters((mm + 250) / 500)

    /** "Person, center, 1.5 meters" / "Car, right" / "Obstacle, left, 1 meter" (null label). */
    fun objectAlert(label: String?, zone: Zone, distanceMm: Int?): String =
        listOfNotNull(label?.let(::label) ?: obstacle, zone(zone), distanceMm?.let(::distance)).joinToString(", ")
}

object EnglishPhrases : Phrases {
    override val stepDown = "Step down ahead"
    override val stepUp = "Step up ahead"
    override val stairsUp = "Stairs up ahead"
    override val blockedAhead = "Blocked ahead"
    override val obstacle = "Obstacle"
    override val veryClose = "very close"

    override fun zone(zone: Zone) = when (zone) {
        Zone.LEFT -> "left"
        Zone.CENTER -> "center"
        Zone.RIGHT -> "right"
    }

    override fun meters(halfMeters: Int): String = when {
        halfMeters == 2 -> "1 meter"
        halfMeters % 2 == 0 -> "${halfMeters / 2} meters"
        else -> "${halfMeters / 2}.5 meters"
    }
}
