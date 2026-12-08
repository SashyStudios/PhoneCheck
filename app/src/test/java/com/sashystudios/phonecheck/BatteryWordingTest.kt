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
    fun eta_below80_estimatesTimeTo80() {
        // 5000 mAh, 63% -> 80% is 850 mAh; at 1500 mA that is about 34 minutes
        assertEquals(
            "At this speed, charging from 63% to 80% would take about 34 minutes. The last 20% is slower.",
            BatteryTests.etaDetail(63, 5000.0, 1500.0)
        )
    }

    @Test
    fun eta_reportedCase_25point3W_4500mAh_63pct_isAbout8MinutesTo80() {
        // 25.3 W at 4.2 V is about 6,024 mA. 4,500 mAh * 17% = 765 mAh; 765 / 6,024 = 0.127 h = 7.6 min.
        val avgMa = 25.3 / 4.2 * 1000.0
        assertEquals(
            "At this speed, charging from 63% to 80% would take about 8 minutes. The last 20% is slower.",
            BatteryTests.etaDetail(63, 4500.0, avgMa)
        )
    }

    @Test
    fun eta_atOrAbove80_dropsMinutes() {
        assertEquals("Charging is slower in the last 20%.", BatteryTests.etaDetail(80, 5000.0, 1500.0))
        assertEquals("Charging is slower in the last 20%.", BatteryTests.etaDetail(92, 5000.0, 1500.0))
    }

    @Test
    fun accuracy_roundsUpToNextFive_minimumTen() {
        // 29.5 mAh steps: 59 mAh rise is 50% (exact), 300 mAh rise is 9.8% so 10
        assertEquals(50, BatteryDiagnostics.accuracyPercent(29.5, 59.0))
        assertEquals(10, BatteryDiagnostics.accuracyPercent(29.5, 300.0))
        // very fine steps never go below 10
        assertEquals(10, BatteryDiagnostics.accuracyPercent(0.001, 300.0))
        // 29.5 mAh steps on a 600 mAh rise is 4.9%, which the floor lifts to 10
        assertEquals(10, BatteryDiagnostics.accuracyPercent(29.5, 600.0))
        // above the floor, rounding up to the next 5 still applies: 60 mAh step on 300 mAh is 20%, 70 mAh is 23.3% so 25
        assertEquals(20, BatteryDiagnostics.accuracyPercent(60.0, 300.0))
        assertEquals(25, BatteryDiagnostics.accuracyPercent(70.0, 300.0))
        // 3 mAh step on a 59 mAh rise is 5.08%, which rounds up to 10
        assertEquals(10, BatteryDiagnostics.accuracyPercent(3.0, 59.0))
    }

    @Test
    fun accuracy_unknownStep_givesNoPercentage() {
        assertEquals(null, BatteryDiagnostics.accuracyPercent(0.0, 300.0))
        val text = BatteryDiagnostics.accuracyClaim(false, 0.0, 300.0)
        assertFalse(text.contains("roughly"))
    }

    @Test
    fun accuracy_thinEvidence_dropsPercentage() {
        val text = BatteryDiagnostics.accuracyClaim(true, 29.5, 59.0)
        assertFalse(text.contains("roughly"))
        assertEquals("It assumes the current reading is accurate. Run the Charging Test again to firm it up.", text)
        assertFalse(text.contains("rough first estimate"))
    }

    @Test
    fun accuracy_enoughEvidence_showsComputedPercentage() {
        assertTrue(BatteryDiagnostics.accuracyClaim(false, 29.5, 300.0).contains("good to roughly 10%"))
    }

    @Test
    fun tooFewSteps_exactly80_isNotAbove80() {
        assertTrue(BatteryTests.tooFewStepsLine(80).startsWith("Counter Check: too little charge"))
    }
}

class NeedsTestStepTest {
    @Test
    fun weakUsbPort_saysWallCharger() {
        assertEquals("Plug into a wall charger, then run the Charging Test again.", BatteryDiagnostics.needsTestFirstStep(true))
    }

    @Test
    fun otherwise_keepsTheUsualStep() {
        assertEquals(
            "Plug in a charger and run the Charging Test. It takes a few minutes and gives an accurate battery capacity.",
            BatteryDiagnostics.needsTestFirstStep(false)
        )
    }
}

class CurrentSettlingTest {
    @Test
    fun dischargingWithChargingSignedAverage_isSettling() {
        assertTrue(BatteryDiagnostics.isCurrentSettling(true, true, 5784.0))
    }

    @Test
    fun dischargingWithNormalDrain_isNotSettling() {
        assertFalse(BatteryDiagnostics.isCurrentSettling(true, true, -175.0))
    }

    @Test
    fun notDischargingOrSignUnknown_isNotSettling() {
        assertFalse(BatteryDiagnostics.isCurrentSettling(false, true, 5784.0))
        assertFalse(BatteryDiagnostics.isCurrentSettling(true, false, 5784.0))
        assertFalse(BatteryDiagnostics.isCurrentSettling(true, true, null))
    }
}
