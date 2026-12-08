package com.sashystudios.phonecheck

import android.content.Context
import android.content.Intent
import android.os.BatteryManager
import android.os.Build
import java.util.Locale

/**
 * Battery diagnosis for PhoneCheck.
 *
 * Everything here is read from public APIs only:
 *  - ACTION_BATTERY_CHANGED extras (level, status, health, plugged, temperature, voltage, cycle count)
 *  - BatteryManager properties (charge counter, current now, current average)
 *  - Readings PhoneCheck saved on earlier launches (see BatteryHistory)
 *
 * Capacity is ESTIMATED. A single reading assumes the charge counter scales with the displayed
 * level, which some fuel gauges do not honor. Once enough readings across different charge levels
 * are saved, the estimate switches to the slope of counter versus level, which is far more robust.
 */
object BatteryDiagnostics {

    // ─────────────────────────────────────────────────────────────────────
    // Saved rated capacity (the user types this in, in mAh)
    // ─────────────────────────────────────────────────────────────────────

    private const val PREFS_NAME = "phonecheck_prefs"
    private const val KEY_RATED_MAH = "rated_capacity_mah"
    const val MIN_RATED_MAH = 500
    const val MAX_RATED_MAH = 30000

    fun getRatedMah(context: Context): Int? {
        val v = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getInt(KEY_RATED_MAH, 0)
        return if (v in MIN_RATED_MAH..MAX_RATED_MAH) v else null
    }

    fun setRatedMah(context: Context, mah: Int?) {
        val edit = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
        if (mah == null) edit.remove(KEY_RATED_MAH) else edit.putInt(KEY_RATED_MAH, mah)
        edit.apply()
    }

    /**
     * The battery size the phone's own software is configured with (its power profile).
     * This is the design capacity, not a wear measurement. Android may block this lookup,
     * in which case it returns null and the user enters the rated capacity by hand.
     */
    fun configuredMah(context: Context): Int? {
        return try {
            val cls = Class.forName("com.android.internal.os.PowerProfile")
            val profile = cls.getConstructor(Context::class.java).newInstance(context)
            val v = cls.getMethod("getBatteryCapacity").invoke(profile) as? Double
            if (v != null && v >= MIN_RATED_MAH && v <= MAX_RATED_MAH) Math.round(v).toInt() else null
        } catch (e: Throwable) {
            null
        }
    }

    // ─────────────────────────────────────────────────────────────────────
    // Result types
    // ─────────────────────────────────────────────────────────────────────

    enum class Verdict(val icon: String, val label: String, val colorHex: String) {
        HEALTHY("✅", "Healthy", "#00FF88"),
        NORMAL_AGING("✅", "Normal aging", "#9BE564"),
        WORN("⚠️", "Worn", "#FFB300"),
        DRAINING("⚠️", "Draining", "#FFB300"),
        PROBLEM("❌", "Problem", "#FF4444"),
        UNCONFIRMED("❓", "Capacity unconfirmed", "#FFB300"),
        NEEDS_TEST("❓", "Needs a test to measure", "#FFB300"),
        NOT_ENOUGH_DATA("ℹ️", "Not enough data", "#888888")
    }

    data class Report(
        val levelPct: Int,
        val isCharging: Boolean,
        val plugLabel: String,
        val tempC: Double?,
        val cycleCount: Int?,
        val chargeCounterMah: Double?,
        val estimatedFullMah: Double?,
        val capacitySource: String,
        val ratedMah: Int?,
        val capacityPct: Int?,
        val currentMa: Double?,
        val currentSettling: Boolean,
        val watts: Double?,
        val hoursLeft: Double?,
        val heavyDrain: Boolean,
        val slowCharge: Boolean,
        val drainingWhilePlugged: Boolean,
        val energyWh: Double?,
        val impliedVolts: Double?,
        val counterConsistent: Boolean?,
        val counterCheckText: String?,
        val capacityUnconfirmed: Boolean,
        val capacityCorrected: Boolean,
        val capacityNeedsTest: Boolean,
        val capacityNeedsLowerStart: Boolean,
        val wearTrend: String?,
        val history: BatteryHistory.Summary,
        val verdict: Verdict,
        val verdictLabel: String,
        val reasons: List<String>,
        val steps: List<String>
    )

    // ─────────────────────────────────────────────────────────────────────
    // Tuning values
    // ─────────────────────────────────────────────────────────────────────

    private const val MIN_LEVEL_FOR_ESTIMATE = 20
    private const val ROUGH_LEVEL_BELOW = 40
    private const val MIN_SANE_FULL_MAH = 800.0
    private const val MAX_SANE_FULL_MAH = 20000.0

    private const val HEAVY_DRAIN_MA = 1000.0
    private const val HEAVY_DRAIN_C_RATE = 0.25
    private const val SLOW_CHARGE_MAX_LEVEL = 80
    private const val SLOW_WIRELESS_W = 3.0
    private const val SLOW_WIRED_W = 7.0

    private const val IDLE_DRAIN_PCT_PER_HOUR = 4.0

    private const val HEALTHY_MIN_PCT = 90
    private const val OVER_RATED_PCT = 110
    private const val NORMAL_MIN_PCT = 80
    // A Counter Check scale correction is only believed if it lands in this range of the rated capacity
    private const val SCALE_FIX_MIN_PCT = 50.0
    private const val SCALE_FIX_MAX_PCT = 125.0
    // Pooled counter rise needed before a corrected capacity may decide a wear verdict
    private const val COUNTER_POOL_MIN_RISE_MAH = 150.0

    /** "3 Charging Tests, 212 mAh of charge" for the pooled Counter Check */
    private fun poolBasis(tests: Int, riseMah: Double): String =
        String.format(Locale.US, "%d Charging Test%s, %.0f mAh of counter rise", tests, if (tests == 1) "" else "s", riseMah)
    private const val WORN_MIN_PCT = 60

    private const val CYCLES_NORMAL_AGING = 500
    private const val CYCLES_WORN = 800
    private const val CYCLES_SUSPECT = 20
    // A Charging Test must start below this level for the Counter Check to get enough charge-counter steps
    const val COUNTER_CHECK_MAX_START_PCT = 70
    const val COUNTER_CHECK_MAX_AGE_MS = 180L * 24L * 60L * 60L * 1000L

    // ─────────────────────────────────────────────────────────────────────
    // Analysis
    // ─────────────────────────────────────────────────────────────────────

    fun analyze(context: Context, intent: Intent?, ratedMah: Int?): Report {
        val bm = context.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
        val reasons = mutableListOf<String>()
        val steps = mutableListOf<String>()
        val hist = BatteryHistory.summarize(context)

        // Level, status, plug, temperature, voltage
        val rawLevel = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = intent?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
        val levelPct = if (rawLevel >= 0 && scale > 0) rawLevel * 100 / scale else -1

        val status = intent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val isCharging = status == BatteryManager.BATTERY_STATUS_CHARGING
        val isDischarging = status == BatteryManager.BATTERY_STATUS_DISCHARGING

        val plugged = intent?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0
        val onAc = (plugged and BatteryManager.BATTERY_PLUGGED_AC) != 0
        val onUsb = (plugged and BatteryManager.BATTERY_PLUGGED_USB) != 0
        val onWireless = (plugged and BatteryManager.BATTERY_PLUGGED_WIRELESS) != 0
        val plugLabel = when {
            onAc -> "Wall adapter"
            onUsb -> "USB port"
            onWireless -> "Wireless"
            plugged != 0 -> "Dock"
            else -> "Not plugged in"
        }

        val tempC: Double? = if (intent != null && intent.hasExtra(BatteryManager.EXTRA_TEMPERATURE)) {
            intent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) / 10.0
        } else null

        val voltageMv = intent?.getIntExtra(BatteryManager.EXTRA_VOLTAGE, -1) ?: -1
        val voltageV: Double? = if (voltageMv > 100) voltageMv / 1000.0 else null

        val sysHealth = intent?.getIntExtra(BatteryManager.EXTRA_HEALTH, -1) ?: -1
        val systemFault = sysHealth == BatteryManager.BATTERY_HEALTH_DEAD ||
                sysHealth == BatteryManager.BATTERY_HEALTH_OVERHEAT ||
                sysHealth == BatteryManager.BATTERY_HEALTH_OVER_VOLTAGE ||
                sysHealth == BatteryManager.BATTERY_HEALTH_UNSPECIFIED_FAILURE

        // Cycle count (Android 14+, and only if the phone's battery firmware reports it)
        var cycleCount: Int? = null
        if (Build.VERSION.SDK_INT >= 34) {
            val c = intent?.getIntExtra(BatteryManager.EXTRA_CYCLE_COUNT, -1) ?: -1
            if (c > 0) cycleCount = c
        }

        // Charge counter (microamp-hours) to mAh
        val counterUah = readProp(bm, BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER)
        val chargeCounterMah = if (counterUah != null && counterUah > 0) counterUah / 1000.0 else null

        // Estimated full capacity: history slope first, single reading as the fallback
        var singleFull: Double? = null
        var skippedReason: String? = null
        if (chargeCounterMah == null) {
            skippedReason = "This phone does not report a charge counter, so capacity cannot be measured."
        } else if (levelPct < MIN_LEVEL_FOR_ESTIMATE) {
            skippedReason = if (levelPct < 0) {
                "Battery level could not be read, so capacity cannot be measured."
            } else {
                "Battery is at $levelPct%, too low for a reliable capacity estimate. Charge above $MIN_LEVEL_FOR_ESTIMATE% and tap Refresh."
            }
        } else {
            val est = chargeCounterMah / (levelPct / 100.0)
            if (est in MIN_SANE_FULL_MAH..MAX_SANE_FULL_MAH) {
                singleFull = est
            } else {
                skippedReason = "The charge counter gave an unrealistic capacity (${fmtMah(est)}), so this phone's gauge is not usable for a quick wear check."
            }
        }
        val histFull: Double? = hist.estimate?.fullMah
        val estimatedFullMah: Double? = histFull ?: singleFull
        val fromHistory = histFull != null
        val capacitySource = when {
            fromHistory -> "History fit"
            singleFull != null -> "Single reading"
            else -> "None"
        }

        // Capacity versus rated
        val capacityPct: Int? = if (estimatedFullMah != null && ratedMah != null && ratedMah > 0) {
            Math.round(estimatedFullMah * 100.0 / ratedMah).toInt()
        } else null

        // Cross-check the charge counter against the energy counter. Stored energy divided by stored
        // charge is the battery's average voltage, which must land near 3.2 to 4.6 V. If it does not,
        // the two counters use different scales and the capacity estimate cannot be trusted.
        val energyNwh: Long? = try {
            bm?.getLongProperty(BatteryManager.BATTERY_PROPERTY_ENERGY_COUNTER)
        } catch (e: Exception) {
            null
        }
        val energyWh: Double? = if (energyNwh != null && energyNwh > 0L) energyNwh / 1.0e9 else null
        val impliedVolts: Double? = if (energyWh != null && chargeCounterMah != null && chargeCounterMah > 0.0) {
            energyWh / (chargeCounterMah / 1000.0)
        } else null
        val counterConsistent: Boolean? = impliedVolts?.let { it >= 3.2 && it <= 4.6 }
        val energyMismatch = counterConsistent == false

        // Counter Check from the Charging Test: current flowing in versus how far the counter moved
        // The last 5 valid tests on the path tested most recently are pooled: total counter rise divided by
        // total current in, so a few noisy single tests average out.
        val ccPool = BatteryHistory.counterPool(context, COUNTER_CHECK_MAX_AGE_MS)
        val ccRecSaved: BatteryHistory.TestRecord? = ccPool?.let {
            BatteryHistory.TestRecord(
                it.lastT, if (it.ratio >= 0.80 && it.ratio <= 1.25) "MATCH" else "SCALE", it.ratio,
                String.format(Locale.US, "%.1f mAh in, %.1f mAh counter", it.inMah, it.riseMah)
            )
        }
        // Plausibility guard, applied where the saved ratio is used (so a bad ratio already stored is ignored too):
        // a scale correction must give a capacity between 50% and 125% of rated, otherwise the check is
        // treated as inconclusive, exactly as if it had not been run.
        val ccRec = ccRecSaved?.takeUnless { rec ->
            rec.finding == "SCALE" && estimatedFullMah != null && ratedMah != null && ratedMah > 0 &&
                    rec.value >= 0.3 && rec.value <= 3.0 &&
                    (estimatedFullMah / rec.value * 100.0 / ratedMah).let { it < SCALE_FIX_MIN_PCT || it > SCALE_FIX_MAX_PCT }
        }
        val counterMatch = ccRec?.finding == "MATCH"
        val counterScaleOff = ccRec?.finding == "SCALE"

        // When the Counter Check says the counter is on the wrong scale, the current flowing in gives an
        // independent capacity: the counter's figure divided by the measured ratio. It is only used for
        // the verdict when it lands at 80% of rated or better, so one noisy check cannot cause a false
        // "worn" call. Lower values stay unconfirmed until they are repeated.
        val scaleRatio: Double? = if (counterScaleOff) ccRec?.value?.takeIf { it >= 0.3 && it <= 3.0 } else null
        val correctedFullMah: Double? = if (scaleRatio != null && estimatedFullMah != null) estimatedFullMah / scaleRatio else null
        val correctedPct: Int? = if (correctedFullMah != null && ratedMah != null && ratedMah > 0) {
            Math.round(correctedFullMah * 100.0 / ratedMah).toInt()
        } else null
        val useCorrected = correctedPct != null && correctedPct >= NORMAL_MIN_PCT
        // Thin evidence: until the pooled counter rise is big enough, a corrected figure may show but cannot
        // decide a Normal aging / Worn / Problem verdict. Those map to "unconfirmed" (run another Charging Test).
        // A corrected figure that would read Healthy is still allowed.
        val poolTests = ccPool?.tests ?: 0
        val poolRiseMah = ccPool?.riseMah ?: 0.0
        val thinEvidence = counterScaleOff && ccPool != null && poolRiseMah < COUNTER_POOL_MIN_RISE_MAH
        val correctedHeld = useCorrected && thinEvidence && correctedPct != null && correctedPct < HEALTHY_MIN_PCT
        val gaugeSuspect = energyMismatch || (counterScaleOff && !useCorrected)

        // A low reading from one counter value is not believed unless something backs it up: a passed
        // Counter Check, or a cycle count that shows this phone's gauge really tracks wear.
        val cycleCredible = cycleCount != null && cycleCount >= CYCLES_SUSPECT
        val lowUnconfirmed = !gaugeSuspect && !useCorrected && capacityPct != null && capacityPct < NORMAL_MIN_PCT &&
                !counterMatch && !cycleCredible
        // A battery cannot hold much more than its rated size. A little over is normal (rated figures are
        // conservative), but well over means the gauge scale or the rated number is off, so it is not trusted.
        val highUnconfirmed = !gaugeSuspect && !useCorrected && capacityPct != null && capacityPct > OVER_RATED_PCT && !counterMatch
        // Low reading with no Counter Check result at all: show a "run the test" message instead of the raw number
        val needsTest = lowUnconfirmed && ccRec == null
        // Same case, but the battery is too full for a Charging Test to produce a Counter Check result
        val needsLowerStart = needsTest && levelPct >= COUNTER_CHECK_MAX_START_PCT
        val capacityForVerdict: Int? = when {
            gaugeSuspect || lowUnconfirmed || highUnconfirmed || correctedHeld -> null
            useCorrected -> correctedPct?.coerceAtMost(100)
            else -> capacityPct?.coerceAtMost(100)
        }
        val trackedFullMah: Double? = if (counterMatch || counterScaleOff) null else BatteryHistory.counterTracksLevel(context)
        val counterCheckText: String? = when {
            energyMismatch -> "⚠️ Charge and energy counters disagree"
            counterScaleOff && ccRec != null -> String.format(Locale.US, "ℹ️ Counter moves %.0f%% as much as the current, so PhoneCheck corrects for it (%s)", ccRec.value * 100.0, poolBasis(poolTests, poolRiseMah))
            counterMatch && ccRec != null -> String.format(Locale.US, "✅ Matches the current flowing in (ratio %.2f, %s)", ccRec.value, poolBasis(poolTests, poolRiseMah))
            counterConsistent == true -> "✅ Charge and energy counters agree"
            else -> counterCheckMissingLine(chargingTestEverRan(context))
        }

        // Wear trend against the first estimate ever made on this phone (works even if the scale is off)
        var wearTrend: String? = null
        if (estimatedFullMah != null && !energyMismatch) {
            BatteryHistory.saveBaseline(context, estimatedFullMah, fromHistory)
            val base = BatteryHistory.loadBaseline(context)
            if (base != null) {
                val days = (System.currentTimeMillis() - base.t) / 86_400_000.0
                val change = (estimatedFullMah / base.fullMah - 1.0) * 100.0
                wearTrend = when {
                    days < 7.0 -> "Tracking started. Check back in a week or more."
                    Math.abs(change) >= 3.0 -> String.format(
                        Locale.US, "%.0f%% %s than your first reading %d days ago.",
                        Math.abs(change), if (change < 0.0) "lower" else "higher", Math.round(days)
                    )
                    else -> "Steady versus your first reading ${Math.round(days)} days ago."
                }
            }
        }

        // Current draw or charge speed
        val rawNow = readProp(bm, BatteryManager.BATTERY_PROPERTY_CURRENT_NOW)
        val rawAvg = readProp(bm, BatteryManager.BATTERY_PROPERTY_CURRENT_AVERAGE)
        if (rawNow != null) BatteryHistory.calibrate(context, status, rawNow)
        val rawChosen = if (rawAvg != null && rawAvg != 0) rawAvg else rawNow
        val signedMa: Double? = BatteryHistory.chargeMa(context, rawChosen)
        val signedNowMa: Double? = BatteryHistory.chargeMa(context, rawNow)
        // CURRENT_AVERAGE lags: just after unplugging it still holds the charging current while Status already says
        // Discharging. A learned sign that says "flowing into the battery" cannot be right then, so call it unsettled.
        val currentSettling = isCurrentSettling(isDischarging, BatteryHistory.signKnown(context), signedMa)
        val currentMa: Double? = if (currentSettling) null else signedMa?.let { Math.abs(it) }?.takeIf { it > 0.0 }
        val watts: Double? = if (voltageV != null && currentMa != null) voltageV * currentMa / 1000.0 else null

        val hoursLeft = if (isDischarging && currentMa != null && chargeCounterMah != null && currentMa > 0.0)
            chargeCounterMah / currentMa / (if (useCorrected && scaleRatio != null) scaleRatio else 1.0) else null

        // Heavy drain: discharging with the screen on (PhoneCheck is in the foreground)
        val heavyDrain = isDischarging && currentMa != null &&
                (currentMa >= HEAVY_DRAIN_MA ||
                        (estimatedFullMah != null && currentMa / estimatedFullMah >= HEAVY_DRAIN_C_RATE))

        // Slow charge: judged in watts, below 80%, and not while hot
        val hot = tempC != null && tempC >= 40.0
        val slowLimitW = when {
            onWireless -> SLOW_WIRELESS_W
            onAc -> SLOW_WIRED_W
            else -> 0.0
        }
        val slowCharge = isCharging && !hot && levelPct in 0 until SLOW_CHARGE_MAX_LEVEL &&
                watts != null && slowLimitW > 0.0 && watts < slowLimitW

        // Net discharge while plugged in (charger weaker than the phone's load)
        val drainingWhilePlugged = plugged != 0 && BatteryHistory.signKnown(context) &&
                signedNowMa != null && signedNowMa <= -50.0 && (signedMa == null || signedMa <= -50.0)

        // History-based signals
        val quietest = hist.quietest
        val idleDrainHigh = quietest != null && hist.stretchCount >= 2 && quietest.ratePerHour >= IDLE_DRAIN_PCT_PER_HOUR
        val abnormalDrop = hist.abnormalDrop
        val stressVerdictName = hist.stress?.finding
        val stressWeak = stressVerdictName == BatteryTests.StressVerdict.WEAK.name
        val stressElevated = stressVerdictName == BatteryTests.StressVerdict.ELEVATED.name

        // ── Reasons ─────────────────────────────────────────────────────

        if (useCorrected && correctedFullMah != null && correctedPct != null && ratedMah != null && scaleRatio != null) {
            if (correctedPct >= 100) {
                reasons.add("Measured from the charging current, this battery holds about ${fmtMah(correctedFullMah)}, which matches or slightly exceeds the ${fmtMah(ratedMah.toDouble())} rated size.")
            } else {
                reasons.add("Measured from the charging current, this battery holds about ${fmtMah(correctedFullMah)} of ${fmtMah(ratedMah.toDouble())} rated, roughly $correctedPct%.")
            }
            reasons.add(String.format(Locale.US, "This phone's charge counter moves only about %.0f%% as much as the current flowing in, so the %s it reports is scaled down. The figure above corrects for that and is based on %s. %s", scaleRatio * 100.0, if (estimatedFullMah != null) fmtMah(estimatedFullMah) else "number", poolBasis(poolTests, poolRiseMah), accuracyClaim(thinEvidence, ccPool?.stepMah ?: 0.0, poolRiseMah)))
            if (thinEvidence) {
                reasons.add(String.format(Locale.US, "That is still thin evidence (the counter has risen only %.0f mAh across these tests, and PhoneCheck wants at least %.0f mAh before judging wear from it).", poolRiseMah, COUNTER_POOL_MIN_RISE_MAH))
            }
        } else if (needsLowerStart) {
            reasons.add("To measure how much charge this battery holds, PhoneCheck needs a Charging Test that starts below $COUNTER_CHECK_MAX_START_PCT%. Your battery is at $levelPct% now, so it can't be measured yet. Use the phone until it drops below $COUNTER_CHECK_MAX_START_PCT%, then run the Charging Test.")
        } else if (needsTest) {
            reasons.add("To see how much charge this battery really holds, run the Charging Test. This phone's gauge can read low by itself, so the raw number isn't a reliable answer yet.")
        } else if (capacityPct != null && estimatedFullMah != null && ratedMah != null) {
            if (capacityPct >= 100) {
                reasons.add("Holds about ${fmtMah(estimatedFullMah)}, which matches or slightly exceeds the ${fmtMah(ratedMah.toDouble())} rated size.")
            } else {
                reasons.add("Holds about ${fmtMah(estimatedFullMah)} of ${fmtMah(ratedMah.toDouble())} rated, roughly $capacityPct%.")
            }
            val est = hist.estimate
            if (fromHistory && est != null) {
                reasons.add("Based on ${est.points} saved readings spread across ${est.spreadPct}% of charge, so it is more reliable than a single reading.")
            } else if (capacityPct in 90..110) {
                reasons.add("Based on one reading, and it matches the rated size closely, which suggests this phone's gauge is accurate.")
            } else {
                val rough = if (levelPct < ROUGH_LEVEL_BELOW) " It is rougher below $ROUGH_LEVEL_BELOW% charge." else ""
                reasons.add("Based on one reading of the charge counter, which some phones report poorly.$rough")
            }
            if (lowUnconfirmed) {
                reasons.add("This low reading is unconfirmed, so PhoneCheck is not calling the battery worn yet. This phone does not report a usable cycle count, and some phones' gauges report on a different scale. Plug in a charger and run the Charging Test to check the scale, or compare with another phone of the same model.")
            } else if (counterMatch && capacityPct < NORMAL_MIN_PCT) {
                reasons.add("The Counter Check matched the charge counter against the current flowing in, so this low reading can be trusted.")
            } else if (highUnconfirmed) {
                reasons.add("That is more than a battery can really hold. A little over the rated size is normal, but this much means this phone's gauge scale is off or the rated size is wrong, so PhoneCheck is not treating it as a measurement. Run the Charging Test on a wall charger below 70% to check the scale, or tap Rated Capacity and enter the real battery size for your model.")
            } else if (counterMatch && capacityPct > OVER_RATED_PCT) {
                reasons.add("The Counter Check says the gauge is accurate, so the rated size is probably too low. Tap Rated Capacity and enter the real battery size for your model if you know it.")
            } else if (capacityPct in 100..OVER_RATED_PCT) {
                reasons.add("A little over the rated size is normal. Rated figures are conservative, and healthy batteries often measure a few percent above them.")
            }
        } else if (estimatedFullMah != null) {
            reasons.add("Estimated full capacity is ${fmtMah(estimatedFullMah)}.")
        } else if (skippedReason != null) {
            reasons.add(skippedReason)
        }

        if (gaugeSuspect && impliedVolts != null) {
            reasons.add(
                String.format(
                    Locale.US,
                    "The charge counter and energy counter disagree (together they imply %.1f V, but a phone battery sits near 3.6 to 4.4 V). This phone's gauge uses mismatched scales, so capacity cannot be judged from it.",
                    impliedVolts
                )
            )
        }

        if (trackedFullMah != null && !needsTest) {
            reasons.add(String.format(Locale.US, "This phone's charge counter moves in exact step with the battery percentage (every reading works out to about %s), so it shows the gauge's own stored full capacity, not an independent measurement. Only the Counter Check can show whether that stored number is right.", fmtMah(trackedFullMah)))
        }

        if (counterScaleOff && ccRec != null && !useCorrected) {
            val ratio = ccRec.value
            if (estimatedFullMah != null && ratio >= 0.3 && ratio <= 3.0) {
                val corrected = estimatedFullMah / ratio
                val pctText = if (ratedMah != null && ratedMah > 0) " (about " + Math.round(corrected * 100.0 / ratedMah) + "% of rated)" else ""
                reasons.add(String.format(Locale.US, "The Counter Check found this phone's charge counter moves about %.0f%% as much as the current flowing in. If the current reading is accurate, the gauge scale is off and the real full capacity is closer to %s%s. Treat that as a rough guide, not a measurement.", ratio * 100.0, fmtMah(corrected), pctText))
            } else {
                reasons.add("The Counter Check found this phone's charge counter does not match the current flowing in, so its capacity number cannot be trusted.")
            }
        }

        if (cycleCount != null) {
            val tail = when {
                cycleCount >= CYCLES_WORN -> "That is past the 500 to 1,000 cycles most phone batteries are built for."
                cycleCount >= CYCLES_NORMAL_AGING -> "That is in the range where most phone batteries start losing noticeable capacity."
                cycleCount < CYCLES_SUSPECT -> "If the phone is more than a few weeks old, this phone does not track cycles reliably, so a low count is not used in the verdict."
                else -> "That is early in a typical battery's life of 500 to 1,000 cycles."
            }
            val word = if (cycleCount == 1) "charge cycle" else "charge cycles"
            reasons.add("$cycleCount $word. $tail")
        } else if (Build.VERSION.SDK_INT < 34) {
            reasons.add("Cycle count needs Android 14 or newer.")
        } else {
            reasons.add("This phone does not report a cycle count.")
        }

        if (systemFault) {
            reasons.add("Android reports a battery fault (${healthName(sysHealth)}).")
        }
        if (tempC != null && tempC >= 45.0) {
            reasons.add("Battery is at ${"%.1f".format(Locale.US, tempC)}°C. Heat speeds up wear and can skew readings.")
        }

        // Kept so it can be dropped again below when the verdict is only "needs a test" / "not enough data"
        var heavyDrainReason: String? = null
        if (heavyDrain && currentMa != null) {
            heavyDrainReason = "Drawing ${fmtMa(currentMa)} right now with the screen on. That is not a verdict on the battery, since a bright screen or a test that just finished can cause it. Wait a minute with the screen dim and tap Refresh to re-check."
            reasons.add(heavyDrainReason)
        }

        if (drainingWhilePlugged && signedNowMa != null) {
            reasons.add(losingChargeReason(BatteryTests.sessionCharge, Math.abs(signedNowMa)))
        } else if (slowCharge && watts != null) {
            val where = if (onWireless) "wirelessly" else "from a wall adapter"
            reasons.add("Charging $where at ${fmtW(watts)}, which is slow. Run the Charging Test below to see whether the cable, charger or port is the cause.")
        } else if (isCharging && onUsb && watts != null && watts < 5.0) {
            reasons.add("Charging at ${fmtW(watts)} over a USB port, which is normally slow.")
        }

        if (idleDrainHigh && quietest != null) {
            reasons.add(
                String.format(
                    Locale.US,
                    "Even the quietest unplugged stretch lost %d%% in %.1f hours (%.1f%% per hour). Phones normally lose about 0.5 to 2%% per hour when idle.",
                    quietest.dropPct, quietest.hours, quietest.ratePerHour
                )
            )
        }

        if (abnormalDrop != null) {
            reasons.add(
                String.format(
                    Locale.US,
                    "The level fell from %d%% to %d%% in about %d minutes. That is faster than heavy use explains and points to a failing cell or a bad gauge.",
                    abnormalDrop.fromLevel, abnormalDrop.toLevel, Math.round(abnormalDrop.minutes)
                )
            )
        }

        if (stressWeak) {
            reasons.add("The last stress test showed the voltage collapsing under load, which matches a weak battery.")
        } else if (stressElevated) {
            reasons.add("The last stress test showed more voltage sag than a young battery has.")
        }

        // ── Verdict ─────────────────────────────────────────────────────

        val cyclesWorn = capacityForVerdict == null && cycleCount != null && cycleCount >= CYCLES_WORN
        val cyclesAging = capacityForVerdict == null && cycleCount != null && cycleCount >= CYCLES_NORMAL_AGING

        val verdict = when {
            systemFault || (tempC != null && tempC >= 50.0) || stressWeak ||
                    (abnormalDrop != null && abnormalDrop.extreme) ||
                    (capacityForVerdict != null && capacityForVerdict < WORN_MIN_PCT) -> Verdict.PROBLEM
            (capacityForVerdict != null && capacityForVerdict < NORMAL_MIN_PCT) || cyclesWorn -> Verdict.WORN
            idleDrainHigh -> Verdict.DRAINING
            (capacityForVerdict != null && capacityForVerdict < HEALTHY_MIN_PCT) || cyclesAging || stressElevated -> Verdict.NORMAL_AGING
            capacityForVerdict != null -> Verdict.HEALTHY
            needsTest -> Verdict.NEEDS_TEST
            lowUnconfirmed || highUnconfirmed || correctedHeld || (counterScaleOff && !useCorrected) -> Verdict.UNCONFIRMED
            else -> Verdict.NOT_ENOUGH_DATA
        }

        // With no real verdict yet, a high-draw note only distracts. The charger/cable reason stays.
        if (heavyDrainReason != null && (verdict == Verdict.NEEDS_TEST || verdict == Verdict.NOT_ENOUGH_DATA)) {
            reasons.remove(heavyDrainReason)
        }

        if (capacityForVerdict == null && (cyclesWorn || cyclesAging)) {
            reasons.add("Capacity was not measured, so this verdict rests on cycle count alone.")
        }
        // ── Next steps ──────────────────────────────────────────────────

        when (verdict) {
            Verdict.PROBLEM -> {
                steps.add("Have the battery checked or replaced. If the phone is also swelling, hot, or shutting off, stop using it and get it serviced.")
                steps.add("Run the Stress Test below to confirm how the battery behaves under load.")
            }
            Verdict.WORN -> steps.add("Battery replacement is the real fix. Most phone batteries need replacing once capacity falls below about 80%.")
            Verdict.DRAINING -> steps.add("Check your phone's battery usage screen for the app using the most, restart the phone, and update apps. If the lowest drain since last launch stays high with nothing running, the battery may be failing.")
            Verdict.NORMAL_AGING -> steps.add("Nothing to fix. Avoiding charging to 100% every night and keeping the phone out of heat slows wear.")
            Verdict.HEALTHY -> { }
            Verdict.UNCONFIRMED -> {
                if (counterScaleOff) {
                    steps.add("This phone's gauge scale is off. Run the Charging Test again to confirm the corrected figure, run the Stress Test, and watch the wear trend over the coming weeks.")
                } else if (highUnconfirmed) {
                    steps.add("Plug in a wall charger with the battery below 70% and run the Charging Test. It compares the charge counter with the current flowing in, which shows whether this reading can be trusted.")
                    steps.add("If you know the real battery size for this model, tap Rated Capacity and enter it. The rated number some phones report is not always the true pack size.")
                } else {
                    steps.add("Plug in a charger and run the Charging Test. It compares the charge counter with the current flowing in, which shows whether this reading can be trusted.")
                    steps.add("Run the Stress Test too. A battery that is really worn sags hard under load.")
                    steps.add("If the phone lasts the day and does not shut off suddenly, the low number is more likely a gauge issue than a worn battery.")
                }
            }
            Verdict.NEEDS_TEST -> {
                if (needsLowerStart) {
                    steps.add("Use the phone until the battery is below $COUNTER_CHECK_MAX_START_PCT%, then plug in a charger and run the Charging Test.")
                } else {
                    steps.add(needsTestFirstStep(lastWiredTestWasWeakUsbPort(context)))
                }
                steps.add("Run the Stress Test too. A battery that is really worn sags hard under load.")
                steps.add("If the phone lasts the day and does not shut off suddenly, the battery is more likely fine than worn.")
            }
            Verdict.NOT_ENOUGH_DATA -> {
                if (gaugeSuspect) {
                    steps.add("Capacity cannot be judged on this phone, but the Charging Test and Stress Test below still work.")
                } else {
                    if (ratedMah == null) steps.add("Tap Rated Capacity and enter the mAh from your spec sheet so PhoneCheck can measure wear.")
                    if (hist.estimate == null) {
                        steps.add("Open PhoneCheck at a few different charge levels over several days to build the history that firms up the estimate (${hist.usablePoints} of ${BatteryHistory.MIN_POINTS_FOR_FIT} readings so far).")
                    }
                }
            }
        }

        return Report(
            levelPct = levelPct,
            isCharging = isCharging,
            plugLabel = plugLabel,
            tempC = tempC,
            cycleCount = cycleCount,
            chargeCounterMah = chargeCounterMah,
            estimatedFullMah = if (useCorrected) correctedFullMah else estimatedFullMah,
            capacitySource = if (useCorrected) "Corrected by Counter Check" else capacitySource,
            ratedMah = ratedMah,
            capacityPct = if (useCorrected) correctedPct else capacityPct,
            currentMa = currentMa,
            currentSettling = currentSettling,
            watts = watts,
            hoursLeft = hoursLeft,
            heavyDrain = heavyDrain,
            slowCharge = slowCharge,
            drainingWhilePlugged = drainingWhilePlugged,
            energyWh = energyWh,
            impliedVolts = impliedVolts,
            counterConsistent = counterConsistent,
            counterCheckText = counterCheckText,
            capacityUnconfirmed = lowUnconfirmed || highUnconfirmed || correctedHeld || (counterScaleOff && !useCorrected),
            capacityNeedsTest = needsTest,
            capacityNeedsLowerStart = needsLowerStart,
            capacityCorrected = useCorrected,
            wearTrend = wearTrend,
            history = hist,
            verdict = verdict,
            verdictLabel = verdictLabel(verdict, if (ccPool != null) poolRiseMah else null),
            reasons = reasons,
            steps = steps
        )
    }

    // ─────────────────────────────────────────────────────────────────────
    // Helpers
    // ─────────────────────────────────────────────────────────────────────

    /**
     * How far off a corrected capacity could be, from the counter's step size: step / pooled rise, rounded up to
     * the next 5%, never below 10%. Null when the step size is unknown.
     */
    internal fun accuracyPercent(stepMah: Double, riseMah: Double): Int? {
        if (stepMah <= 0.0 || riseMah <= 0.0) return null
        val raw = stepMah / riseMah * 100.0
        return Math.max(10, (Math.ceil(raw / 5.0 - 1e-9) * 5.0).toInt())
    }

    /** Closing sentence of the counter-scaling reason. */
    internal fun accuracyClaim(thin: Boolean, stepMah: Double, riseMah: Double): String {
        if (thin) {
            return "It assumes the current reading is accurate. This is a rough first estimate because the counter moved only a little. Run the Charging Test again to firm it up."
        }
        val n = accuracyPercent(stepMah, riseMah)
        return if (n != null) {
            "It assumes the current reading is accurate and is good to roughly $n%, so run the Charging Test again to confirm."
        } else {
            "It assumes the current reading is accurate, so run the Charging Test again to confirm."
        }
    }

    /**
     * The verdict as shown. Healthy resting on less counter rise than the pooled minimum reads "Healthy so far".
     * poolRiseMah is null when no Counter Check tests are saved.
     */
    internal fun verdictLabel(verdict: Verdict, poolRiseMah: Double?): String =
        if (verdict == Verdict.HEALTHY && poolRiseMah != null && poolRiseMah < COUNTER_POOL_MIN_RISE_MAH) {
            "Healthy so far"
        } else {
            verdict.label
        }

    /**
     * "Losing charge" reason. When a Charging Test from this session also saw the phone losing charge, it
     * quotes that test's average (the same figure the Wired Test line shows). Otherwise it quotes the live reading.
     */
    internal fun losingChargeReason(session: BatteryTests.SessionCharge?, liveMa: Double): String {
        val tail = "The charger or cable cannot keep up with the phone's load."
        if (session != null && session.finding == BatteryTests.ChargeFinding.DRAINING) {
            val avg = when {
                session.avgWatts != null -> fmtW(session.avgWatts)
                session.avgMa != null -> fmtMa(session.avgMa)
                else -> null
            }
            if (avg != null) return "The phone lost charge during the test ($avg on average) even though it was plugged in. $tail"
        }
        return "The phone is losing charge (${fmtMa(liveMa)}) right now even though it is plugged in. $tail"
    }

    /** True when the latest saved wired test was slow and the source it saw was a USB port. */
    private fun lastWiredTestWasWeakUsbPort(context: Context): Boolean {
        val rec = BatteryHistory.loadTest(context, "wired") ?: return false
        if (rec.finding != BatteryTests.ChargeFinding.SLOW.name) return false
        val details = BatteryHistory.loadReport(context, "wired")?.details ?: return false
        return details.any { it.contains("Source seen: USB port") }
    }

    /** Discharging, yet the (averaged) current says charge is flowing in: the reading is left over from before unplugging. */
    internal fun isCurrentSettling(isDischarging: Boolean, signKnown: Boolean, signedMa: Double?): Boolean =
        isDischarging && signKnown && signedMa != null && signedMa >= 50.0

    /** First next step when the verdict is Needs a test. A weak USB port cannot supply enough charge for the check. */
    internal fun needsTestFirstStep(weakUsbPort: Boolean): String =
        if (weakUsbPort) {
            "Plug into a wall charger, then run the Charging Test again."
        } else {
            "Plug in a charger and run the Charging Test. It takes a few minutes and gives an accurate battery capacity."
        }

    /** True once any Charging Test (wired or wireless) has been run and saved on this phone. */
    private fun chargingTestEverRan(context: Context): Boolean =
        BatteryHistory.loadTest(context, "wired") != null || BatteryHistory.loadTest(context, "wireless") != null

    /** Counter Check line when there is no usable Counter Check result to show. */
    internal fun counterCheckMissingLine(testEverRan: Boolean): String =
        if (testEverRan) {
            "Inconclusive. The last test did not move the counter enough to compare. Run another Charging Test."
        } else {
            "Not tested yet. Run a Charging Test while plugged in."
        }

    fun readProp(bm: BatteryManager?, id: Int): Int? {
        if (bm == null) return null
        return try {
            val v = bm.getIntProperty(id)
            if (v == Int.MIN_VALUE) null else v
        } catch (e: Exception) {
            null
        }
    }

    private fun healthName(health: Int): String = when (health) {
        BatteryManager.BATTERY_HEALTH_DEAD -> "dead"
        BatteryManager.BATTERY_HEALTH_OVERHEAT -> "overheat"
        BatteryManager.BATTERY_HEALTH_OVER_VOLTAGE -> "over voltage"
        BatteryManager.BATTERY_HEALTH_UNSPECIFIED_FAILURE -> "unspecified failure"
        else -> "unknown"
    }

    fun fmtMah(mah: Double): String = String.format(Locale.US, "%,d mAh", Math.round(mah))

    fun fmtMa(ma: Double): String = String.format(Locale.US, "%,d mA", Math.round(ma))

    fun fmtW(w: Double): String = String.format(Locale.US, "%.1f W", w)
}
