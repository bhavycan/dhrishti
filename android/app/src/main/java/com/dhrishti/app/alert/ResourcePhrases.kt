package com.dhrishti.app.alert

import android.content.Context
import com.dhrishti.app.R
import com.dhrishti.app.ble.Zone

/** [Phrases] from strings.xml, so speech can be translated later. */
class ResourcePhrases(context: Context) : Phrases {
    private val res = context.applicationContext.resources

    override val stepDown: String = res.getString(R.string.say_step_down)
    override val stepUp: String = res.getString(R.string.say_step_up)
    override val stairsUp: String = res.getString(R.string.say_stairs_up)
    override val blockedAhead: String = res.getString(R.string.say_blocked)
    override val obstacle: String = res.getString(R.string.say_obstacle)
    override val veryClose: String = res.getString(R.string.say_very_close)

    private val left = res.getString(R.string.say_left)
    private val center = res.getString(R.string.say_center)
    private val right = res.getString(R.string.say_right)

    override fun zone(zone: Zone) = when (zone) {
        Zone.LEFT -> left
        Zone.CENTER -> center
        Zone.RIGHT -> right
    }

    override fun meters(halfMeters: Int): String =
        if (halfMeters == 2) res.getString(R.string.say_one_meter)
        else res.getString(R.string.say_meters, if (halfMeters % 2 == 0) "${halfMeters / 2}" else "${halfMeters / 2}.5")
}
