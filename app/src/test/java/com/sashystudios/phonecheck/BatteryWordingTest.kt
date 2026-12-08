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
    fun tooFewSteps_exactly80_isNotAbove80() {
        assertTrue(BatteryTests.tooFewStepsLine(80).startsWith("Counter Check: too little charge"))
    }
}
