package io.github.zenfortv.dieselheater

import android.content.Context
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit.SECONDS

/** Every start and stop the app makes goes through here (power button, timers, countdowns, Auto thermostat),
 *  so the user's start-up and shut-down stages (StageLogic) apply to all of them. */
class PowerStages(
    ctx: Context, private val heater: HeaterLink,
    private val log: (action: String, src: String, result: String) -> Unit,
    private val alert: (String) -> Unit,
    private val event: (String) -> Unit,
    private val changed: () -> Unit,
) {
    private val prefs = ctx.getSharedPreferences("heater", Context.MODE_PRIVATE)
    private val cfg = JSONObject(DEFAULTS.toString())
    private val logic = StageLogic()
    private val exec = Executors.newSingleThreadScheduledExecutor()
    @Volatile private var src = ""

    init {
        try { val s = JSONObject(prefs.getString("stages", "{}") ?: "{}"); for (k in s.keys()) cfg.put(k, s.get(k)) } catch (_: Exception) {}
        exec.scheduleWithFixedDelay({ try { tick() } catch (_: Exception) {} }, 1, 1, SECONDS)
    }

    fun stop() { exec.shutdownNow() }

    private fun c() = StageCfg(cfg.optBoolean("start_on"), cfg.optInt("start_level", 10), cfg.optInt("start_s", 120),
        cfg.optBoolean("stop_on"), cfg.optInt("stop_level", 1), cfg.optInt("stop_s", 120))

    val starting get() = logic.kind == "start"
    val stopping get() = logic.kind == "stop"
    val active get() = logic.kind != null

    // burning = on and not already in the heater's own cool-down / ventilation
    private fun burning(): Boolean { val f = heater.frame(); return heater.running && f.optInt("running_step", 0) !in listOf(4, 6) }

    private fun current(): HeatSetting? {
        val f = heater.frame()
        return when (f.optInt("running_mode", -1)) {
            2 -> f.optInt("set_temp", 0).takeIf { it > 0 }?.let { HeatSetting(true, it) }
            1 -> f.optInt("set_level", 0).takeIf { it > 0 }?.let { HeatSetting(false, it) }
            else -> null
        }
    }

    // the setting the heater ran with last (outside a stage): what a start goes back to when nothing else is asked
    private fun lastSetting(): HeatSetting? = prefs.getString("last_setting", null)?.let {
        try { JSONObject(it).let { j -> HeatSetting(j.getBoolean("temp"), j.getInt("value")) } } catch (_: Exception) { null }
    }
    private fun remember() {
        if (!heater.connected || !burning() || heater.frame().optInt("running_step", 0) != 3) return
        val s = current() ?: return
        if (s != lastSetting()) prefs.edit().putString("last_setting", JSONObject().put("temp", s.temp).put("value", s.value).toString()).apply()
    }

    private fun apply(s: HeatSetting?) = s == null || if (s.temp) heater.setTemperature(s.value.toDouble()) else heater.setLevel(s.value.toDouble())

    /** power on, then the start stage if it is on, else [want] at once (null = keep what the heater has) */
    @Synchronized fun on(want: HeatSetting?, who: String): Boolean {
        if (logic.kind == "stop") {
            // switched back on during the shut-down stage: it is still burning, back to how it was
            val back = want ?: logic.restore
            logic.clear(); changed()
            log("on", who, "shut-down stage cancelled" + (back?.let { " · ${it.txt()}" } ?: ""))
            return apply(back)
        }
        if (!heater.power(true)) return false
        val c = c()
        if (logic.beginStart(c, nowS(), want ?: lastSetting())) {
            src = who
            val ok = heater.setLevel(c.startLevel.toDouble())
            log("start stage", who, "level ${c.startLevel} for ${StageLogic.durTxt(StageLogic.snap(c.startS))}" +
                (logic.restore?.let { ", then ${it.txt()}" } ?: "") + if (ok) "" else " (level not confirmed)")
            changed()
            return true
        }
        return apply(want)
    }

    /** the shut-down stage if it is on and the burner is burning, else power off now.
     *  [immediate]: safety stops skip the stage. */
    @Synchronized fun off(who: String, immediate: Boolean = false): Boolean {
        if (logic.kind == "stop" && !immediate) return true  // already on its way off
        logic.clear()  // a start stage still running ends here
        val c = c()
        if (!immediate && logic.beginStop(c, nowS(), burning(), current() ?: lastSetting())) {
            if (heater.setLevel(c.stopLevel.toDouble())) {
                src = who
                log("stop stage", who, "level ${c.stopLevel} for ${StageLogic.durTxt(StageLogic.snap(c.stopS))}, then off")
                changed()
                return true
            }
            logic.clear()  // the level didn't get through: switch off straight away
        }
        changed()
        return heater.power(false)
    }

    /** level / temperature changed by hand during the start stage: the user's choice wins */
    @Synchronized fun userSet() {
        if (logic.kind == "start") { logic.clear(); log("start stage", "user", "ended: setting changed by hand"); changed() }
    }

    /** "Skip" on Home: start stage -> the final setting now · shut-down stage -> off now */
    @Synchronized fun skip(): Boolean = when (logic.kind) {
        "start" -> { val r = logic.restore; logic.clear(); changed(); log("start stage", "user", "skipped"); apply(r) }
        "stop" -> { logic.clear(); changed(); log("stop stage", "user", "skipped: off now"); heater.power(false) }
        else -> true
    }

    @Synchronized private fun tick() {
        val now = nowS()
        if (logic.kind == null) { remember(); return }
        when (logic.tick(now, burning())) {
            StageAct.RESTORE -> {
                val r = logic.restore; logic.clear()
                val ok = apply(r)
                log("start stage", src, "done · " + (r?.txt() ?: "level kept") + if (ok) "" else " (no answer)")
                changed()
            }
            StageAct.GONE -> { logic.clear(); changed() }
            StageAct.POWER_OFF -> {
                if (heater.power(false)) {
                    logic.clear()
                    log("off", src, "after the shut-down stage")
                    event("Heater switched off after the shut-down stage ($src)")
                    changed()
                } else if (now - logic.until > StageLogic.OFF_GIVE_UP_S) {
                    logic.clear(); changed()
                    alert("Couldn't switch the heater off after the shut-down stage. Check it.")
                }
            }
            StageAct.NONE -> {}
        }
    }

    @Synchronized fun configure(b: JSONObject) {
        for (k in KEYS) if (b.has(k)) cfg.put(k, b.get(k))
        cfg.put("start_level", cfg.optInt("start_level", 10).coerceIn(1, 10)).put("stop_level", cfg.optInt("stop_level", 1).coerceIn(1, 10))
            .put("start_s", StageLogic.snap(cfg.optInt("start_s", 120))).put("stop_s", StageLogic.snap(cfg.optInt("stop_s", 120)))
            .put("start_on", cfg.optBoolean("start_on")).put("stop_on", cfg.optBoolean("stop_on"))
        prefs.edit().putString("stages", cfg.toString()).apply()
        changed()
    }

    @Synchronized fun state(): JSONObject {
        val o = JSONObject(cfg.toString())
        logic.kind?.let { k ->
            o.put("active", JSONObject().put("kind", k).put("level", logic.level).put("until", logic.until)
                .put("left_s", logic.left(nowS()).toInt()).put("src", src)
                .put("then", logic.restore?.txt() ?: JSONObject.NULL))
        }
        return o
    }

    /** one line for the ongoing notification, null when no stage runs */
    fun summary(): String? = synchronized(this) {
        val left = logic.left(nowS()).toInt()
        val t = if (left >= 60) "${left / 60}:%02d".format(left % 60) else "$left s"
        when (logic.kind) {
            "start" -> "Start-up stage · level ${logic.level} · $t left"
            "stop" -> "Shut-down stage · level ${logic.level} · off in $t"
            else -> null
        }
    }

    companion object {
        private val KEYS = listOf("start_on", "start_level", "start_s", "stop_on", "stop_level", "stop_s")
        val DEFAULTS: JSONObject = JSONObject().put("start_on", false).put("start_level", 10).put("start_s", 120)
            .put("stop_on", false).put("stop_level", 1).put("stop_s", 120)
    }
}
