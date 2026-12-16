package io.github.zenfortv.dieselheater

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StageLogicTest {
    private val on = StageCfg(startOn = true, startLevel = 9, startS = 120, stopOn = true, stopLevel = 2, stopS = 30)

    @Test fun startStageOffMeansNoStage() {
        val l = StageLogic()
        assertFalse(l.beginStart(StageCfg(), 0.0, HeatSetting(false, 5)))
        assertNull(l.kind)
    }

    @Test fun startStageRestoresAfterItsTime() {
        val l = StageLogic()
        assertTrue(l.beginStart(on, 100.0, HeatSetting(true, 21)))
        assertEquals(9, l.level)
        assertEquals(StageAct.NONE, l.tick(150.0, burning = true))
        assertEquals(StageAct.RESTORE, l.tick(220.0, burning = true))
        assertEquals(HeatSetting(true, 21), l.restore)
    }

    @Test fun shortStartStageRestoresEvenBeforeTheBurnerReports() {
        val l = StageLogic()
        l.beginStart(on.copy(startS = 10), 0.0, null)
        assertEquals(StageAct.RESTORE, l.tick(10.0, burning = false))
    }

    @Test fun startThatNeverLitIsDropped() {
        val l = StageLogic()
        l.beginStart(on.copy(startS = 600), 0.0, null)
        assertEquals(StageAct.NONE, l.tick(30.0, burning = false))
        assertEquals(StageAct.GONE, l.tick(61.0, burning = false))
    }

    @Test fun stopStageOnlyWhileBurning() {
        val l = StageLogic()
        assertFalse(l.beginStop(on, 0.0, burning = false, current = null))
        assertFalse(l.beginStop(on.copy(stopOn = false), 0.0, burning = true, current = null))
        assertTrue(l.beginStop(on, 0.0, burning = true, current = HeatSetting(false, 7)))
        assertEquals(2, l.level)
        assertEquals(HeatSetting(false, 7), l.restore)
    }

    @Test fun stopStagePowersOffAfterItsTime() {
        val l = StageLogic()
        l.beginStop(on, 0.0, true, null)
        assertEquals(StageAct.NONE, l.tick(29.0, true))
        assertEquals(StageAct.POWER_OFF, l.tick(30.0, true))
    }

    @Test fun stopStageEndsIfSwitchedOffElsewhere() {
        val l = StageLogic()
        l.beginStop(on, 0.0, true, null)
        assertEquals(StageAct.GONE, l.tick(5.0, false))
    }

    @Test fun timesSnapToTheMenu() {
        assertEquals(10, StageLogic.snap(1))
        assertEquals(60, StageLogic.snap(70))
        assertEquals(600, StageLogic.snap(5000))
        val l = StageLogic()
        l.beginStop(on.copy(stopS = 299), 0.0, true, null)
        assertEquals(300.0, l.until, 0.0)
    }

    @Test fun levelsAreClamped() {
        val l = StageLogic()
        l.beginStart(on.copy(startLevel = 14), 0.0, null)
        assertEquals(10, l.level)
    }
}
