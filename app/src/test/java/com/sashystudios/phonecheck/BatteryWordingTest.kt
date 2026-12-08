package com.sashystudios.phonecheck

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BatteryWordingTest {

    @Test
    fun tooFewSteps_startedAbove80_keepsTaperWording() {
        val line = BatteryTests.tooFewStepsLine(90)
        assertTrue(line.contains("Charging slows down above about 80%"))
    }

    @Test
    fun tooFewSteps_startedAt19_usesStrongerChargerWording() {
        val line = BatteryTests.tooFewStepsLine(19)
        assertEquals(
            "Counter Check: too little charge came in during the test to compare. Run the test again on a stronger charger or for a few more minutes.",
            line
        )
        assertFalse(line.contains("slows down"))
    }

    @Test
    fun counterCheckLine_noTestEverRun_saysNotTestedYet() {
        assertEquals(
            "Not tested yet. Run a Charging Test while plugged in.",
            BatteryDiagnostics.counterCheckMissingLine(false)
        )
    }

    @Test
    fun counterCheckLine_testRanButInconclusive_saysInconclusive() {
        assertEquals(
            "Inconclusive. The last test did not move the counter enough to compare. Run another Charging Test.",
            BatteryDiagnostics.counterCheckMissingLine(true)
        )
    }

    @Test
    fun losingCharge_withSessionTest_citesTestAverage() {
        val s = BatteryTests.SessionCharge(BatteryTests.ChargeFinding.DRAINING, -323.0, -1.3)
        val text = BatteryDiagnostics.losingChargeReason(s, 323.0)
        assertTrue(text.contains("during the test"))
        assertTrue(text.contains("-1.3 W"))
        assertFalse(text.contains("right now"))
    }

    @Test
    fun losingCharge_withoutSessionTest_citesLiveReading() {
        val text = BatteryDiagnostics.losingChargeReason(null, 323.0)
        assertTrue(text.contains("323 mA"))
        assertTrue(text.contains("right now"))
    }

    @Test
    fun verdictLabel_healthyWithThinCounterRise_isHealthySoFar() {
        assertEquals("Healthy so far", BatteryDiagnostics.verdictLabel(BatteryDiagnostics.Verdict.HEALTHY, 80.0))
    }

    @Test
    fun verdictLabel_healthyWithEnoughRiseOrNoPool_staysHealthy() {
        assertEquals("Healthy", BatteryDiagnostics.verdictLabel(BatteryDiagnostics.Verdict.HEALTHY, 150.0))
        assertEquals("Healthy", BatteryDiagnostics.verdictLabel(BatteryDiagnostics.Verdict.HEALTHY, null))
    }

    @Test
    fun verdictLabel_otherVerdictsUnchanged() {
        assertEquals("Worn", BatteryDiagnostics.verdictLabel(BatteryDiagnostics.Verdict.WORN, 10.0))
    }

    @Test
    fun tooFewSteps_exactly80_isNotAbove80() {
        assertTrue(BatteryTests.tooFewStepsLine(80).startsWith("Counter Check: too little charge"))
    }
}
