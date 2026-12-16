package io.github.zenfortv.dieselheater

/** Start-up and shut-down stages, chosen by the user (Heater tab):
 *  - start: right after the app sends power on, the heater runs at its own level for N seconds,
 *    then goes back to the setting it should have (the timer's, the thermostat's, or the last one used);
 *  - stop: when the app switches the heater off, it first runs at a level for N seconds, then switches off.
 *  Only the timing lives here (pure, unit-tested); PowerStages sends the commands. */
data class StageCfg(
    val startOn: Boolean = false, val startLevel: Int = 10, val startS: Int = 120,
    val stopOn: Boolean = false, val stopLevel: Int = 1, val stopS: Int = 120,
)

/** a heater setting: temperature mode with a target, or level mode with a level */
data class HeatSetting(val temp: Boolean, val value: Int) {
    fun txt() = if (temp) "thermostat $value°" else "level $value"
}

enum class StageAct { NONE, RESTORE, POWER_OFF, GONE }

class StageLogic {
    /** "start" | "stop" | null */
    var kind: String? = null
        private set
    var began = 0.0
        private set
    var until = 0.0
        private set
    var level = 0
        private set
    /** start: the setting to go back to · stop: the setting it had (used if switched back on) */
    var restore: HeatSetting? = null
        private set

    fun clear() { kind = null; began = 0.0; until = 0.0; level = 0; restore = null }

    /** after the power-on command; false = no start stage (switched off in the settings) */
    fun beginStart(c: StageCfg, now: Double, restore: HeatSetting?): Boolean {
        clear()
        if (!c.startOn) return false
        kind = "start"; began = now; until = now + snap(c.startS); level = c.startLevel.coerceIn(1, 10); this.restore = restore
        return true
    }

    /** instead of the power-off command; false = switch off now (no stop stage, or the burner isn't burning) */
    fun beginStop(c: StageCfg, now: Double, burning: Boolean, current: HeatSetting?): Boolean {
        clear()
        if (!c.stopOn || !burning) return false
        kind = "stop"; began = now; until = now + snap(c.stopS); level = c.stopLevel.coerceIn(1, 10); restore = current
        return true
    }

    fun left(now: Double) = maxOf(0.0, until - now)

    fun tick(now: Double, burning: Boolean): StageAct = when (kind) {
        "start" -> when {
            now >= until -> StageAct.RESTORE
            // the heater never started (refused, no answer): nothing to wait for
            !burning && now - began > START_GRACE_S -> StageAct.GONE
            else -> StageAct.NONE
        }
        "stop" -> when {
            !burning -> StageAct.GONE  // switched off elsewhere (panel, fault)
            now >= until -> StageAct.POWER_OFF
            else -> StageAct.NONE
        }
        else -> StageAct.NONE
    }

    companion object {
        /** the times offered in the menu, seconds */
        val DURATIONS = listOf(10, 30, 60, 120, 300, 600)
        const val START_GRACE_S = 60.0
        /** the final power-off is retried this long before alerting */
        const val OFF_GIVE_UP_S = 600.0
        fun snap(s: Int): Int = DURATIONS.minByOrNull { kotlin.math.abs(it - s) }!!
        fun durTxt(s: Int) = if (s < 60) "$s s" else "${s / 60} min"
    }
}
