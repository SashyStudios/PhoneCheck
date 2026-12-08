package com.sashystudios.phonecheck

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import java.util.Locale

/**
 * Two guided tests for people with battery trouble:
 *
 *  1. Charging test: watches the phone for 40 seconds while you plug in a charger (or set it on a
 *     wireless pad) and reports whether power arrives, whether the connection drops, and how fast
 *     the battery really charges. Wired and wireless results are remembered so they can be compared.
 *
 *  2. Stress test: loads the CPU for 15 seconds while unplugged and measures how far the battery
 *     voltage sags. A weak battery sags a lot, which is what causes sudden percentage drops and
 *     shutdowns.
 */
object BatteryTests {

    interface Cancelable {
        fun cancel()
    }

    private const val RECORD_MAX_AGE_MS = 30L * 24L * 3600L * 1000L
    private const val CHARGE_TEST_SECONDS = 40
    // A Counter Check only counts with at least this much charge flowing in and this much level rise
    private const val COUNTER_CHECK_MIN_MAH = 60.0
    private const val COUNTER_CHECK_MIN_LEVEL_RISE = 2
    private const val CHARGE_TEST_MAX_SECONDS = 120
    private const val COUNTER_CHECK_MIN_STEPS = 3

    private const val STRESS_TICK_MS = 500L
    private const val STRESS_BASE_TICKS = 8
    private const val STRESS_LOAD_TICKS = 30
    private const val STRESS_TOTAL_TICKS = STRESS_BASE_TICKS + STRESS_LOAD_TICKS
    private const val STRESS_MAX_TICKS = STRESS_BASE_TICKS + 90

    enum class ChargeFinding(val icon: String, val title: String) {
        NO_POWER("❌", "No power detected"),
        FLAKY("⚠️", "Connection keeps dropping"),
        NOT_CHARGING("❌", "Plugged in but not charging"),
        DRAINING("⚠️", "Losing charge while plugged in"),
        SLOW("⚠️", "Charging slowly"),
        OK("✅", "Charging normally"),
        FULL("✅", "Battery already full"),
        REMOVED("ℹ️", "Charger disconnected early")
    }

    enum class StressVerdict(val icon: String, val title: String) {
        STRONG("✅", "Holds up well under load"),
        ELEVATED("⚠️", "Voltage sags more than normal"),
        WEAK("❌", "Voltage collapses under load"),
        UNDETERMINED("ℹ️", "Could not measure the sag"),
        ABORTED("ℹ️", "Test stopped early")
    }

    // ─────────────────────────────────────────────────────────────────────
    // Shared helpers
    // ─────────────────────────────────────────────────────────────────────

    fun ageText(t: Long): String {
        val mins = (System.currentTimeMillis() - t) / 60_000L
        return when {
            mins < 2L -> "just now"
            mins < 90L -> "$mins min ago"
            mins < 48L * 60L -> "${mins / 60L} h ago"
            else -> "${mins / 1440L} days ago"
        }
    }

    /** The averages of the last Charging Test finished in this app session (not saved to disk). */
    class SessionCharge(val finding: ChargeFinding, val avgMa: Double?, val avgWatts: Double?)

    @Volatile
    var sessionCharge: SessionCharge? = null

    /**
     * The "time to charge" detail. Below 80% it estimates the time to reach 80% at the measured speed,
     * at or above 80% it gives no minutes. The "far slower" warning still keys off the full-charge time.
     */
    internal fun etaDetail(level: Int, capacityMah: Double, avgMa: Double): String {
        val hoursToFull = capacityMah * (100 - level) / 100.0 / avgMa
        val slowNote = if (hoursToFull > 24.0) " That is far slower than a healthy charger and cable, so suspect the cable, charger or port." else ""
        if (level >= 80) return "Charging is slower in the last 20%.$slowNote"
        val hoursTo80 = capacityMah * (80 - level) / 100.0 / avgMa
        val eta = when {
            hoursTo80 < 1.0 -> String.format(Locale.US, "about %d minutes", Math.round(hoursTo80 * 60.0))
            hoursTo80 < 48.0 -> String.format(Locale.US, "about %.1f hours", hoursTo80)
            else -> String.format(Locale.US, "about %.1f days", hoursTo80 / 24.0)
        }
        return "At this speed, charging from $level% to 80% would take $eta. The last 20% is slower.$slowNote"
    }

    /** Counter Check line for a test where the charge counter stepped too few times to compare. */
    internal fun tooFewStepsLine(startLevel: Int): String =
        if (startLevel > 80) {
            "Counter Check: the charge counter stepped too few times to compare. Charging slows down above about 80%, so run the test again with the battery below 70% for a result."
        } else {
            "Counter Check: too little charge came in during the test to compare. Run the test again on a stronger charger or for a few more minutes."
        }

    fun hasReport(context: Context, key: String): Boolean = BatteryHistory.loadReport(context, key) != null

    /** Reopens the full result of the last saved test. */
    fun showSavedReport(activity: AppCompatActivity, key: String) {
        val rep = BatteryHistory.loadReport(activity, key) ?: return
        val body = "Run ${ageText(rep.t)}\n\n" + buildBody(rep.details, rep.steps)
        showResultDialog(activity, rep.title, body) { }
    }

    /** Lines for the share text: what the last saved test saw. Null if none saved. */
    fun reportShareLines(context: Context, key: String): List<String>? {
        val rep = BatteryHistory.loadReport(context, key) ?: return null
        return rep.details
    }

    /** One line for the main screen: "✅ Charging normally at 7.2 W (2 days ago)". Null if never run. */
    fun describeRecord(context: Context, key: String): String? {
        val r = BatteryHistory.loadTest(context, key) ?: return null
        return if (key == "stress") {
            val title = try {
                val v = StressVerdict.valueOf(r.finding)
                "${v.icon} ${v.title}"
            } catch (e: Exception) {
                r.finding
            }
            val extra = if (r.value > 0.0) String.format(Locale.US, ", about %d mOhm", Math.round(r.value)) else ""
            "$title$extra (${ageText(r.t)})"
        } else {
            val title = try {
                val f = ChargeFinding.valueOf(r.finding)
                "${f.icon} ${f.title}"
            } catch (e: Exception) {
                r.finding
            }
            val extra = if (r.value > 0.0) String.format(Locale.US, " at %.1f W", r.value) else ""
            "$title$extra (${ageText(r.t)})"
        }
    }

    private fun chargeKind(r: BatteryHistory.TestRecord?): Int {
        if (r == null || System.currentTimeMillis() - r.t > RECORD_MAX_AGE_MS) return 0
        return try {
            when (ChargeFinding.valueOf(r.finding)) {
                ChargeFinding.OK, ChargeFinding.SLOW -> 1
                ChargeFinding.NO_POWER, ChargeFinding.FLAKY, ChargeFinding.NOT_CHARGING, ChargeFinding.DRAINING -> -1
                ChargeFinding.FULL, ChargeFinding.REMOVED -> 0
            }
        } catch (e: Exception) {
            0
        }
    }

    /** Compares the last wired and wireless tests. This is the core of the "only wireless works" case. */
    fun pathAdvice(context: Context): List<String> {
        val w = chargeKind(BatteryHistory.loadTest(context, "wired"))
        val wl = chargeKind(BatteryHistory.loadTest(context, "wireless"))
        return when {
            w == -1 && wl == 1 -> listOf(
                "Wireless charging works but wired does not. That points to the USB-C port, the cable or the charger, not the battery. " +
                        "Try a second cable and charger, clean the port, and if wired still fails the port needs repair."
            )
            w == 1 && wl == -1 -> listOf(
                "Wired charging works but wireless does not. Check pad alignment, remove thick or magnetic cases, and try the pad on a different power adapter."
            )
            w == -1 && wl == -1 -> listOf(
                "Neither wired nor wireless charging works. That makes the battery, the charging circuit or a software fault more likely than one bad port. " +
                        "Restart the phone and test again. If it persists, get it inspected."
            )
            w == 1 && wl == 1 -> listOf(
                "Both wired and wireless charging passed. If the problem comes and goes, run the test again right when it fails to catch it."
            )
            w == 0 && wl == 0 -> emptyList()
            w == 0 -> listOf("Run the wired test too so PhoneCheck can compare the two paths.")
            else -> listOf("Run the wireless test too so PhoneCheck can compare the two paths.")
        }
    }

    private fun dp(activity: AppCompatActivity, v: Int): Int = (v * activity.resources.displayMetrics.density).toInt()

    private fun plugName(p: Int): String = when {
        p == 0 -> "Nothing detected"
        (p and BatteryManager.BATTERY_PLUGGED_WIRELESS) != 0 -> "Wireless"
        (p and BatteryManager.BATTERY_PLUGGED_AC) != 0 -> "Wall adapter"
        (p and BatteryManager.BATTERY_PLUGGED_USB) != 0 -> "USB port"
        else -> "Dock"
    }

    private fun statusName(s: Int): String = when (s) {
        BatteryManager.BATTERY_STATUS_CHARGING -> "Charging"
        BatteryManager.BATTERY_STATUS_DISCHARGING -> "Discharging"
        BatteryManager.BATTERY_STATUS_FULL -> "Full"
        BatteryManager.BATTERY_STATUS_NOT_CHARGING -> "Not charging"
        else -> "Unknown"
    }

    private fun buildBody(details: List<String>, steps: List<String>): String {
        val sb = StringBuilder()
        sb.append("What the test saw\n")
        for (d in details) sb.append("• ").append(d).append("\n")
        if (steps.isNotEmpty()) {
            sb.append("\nWhat to try\n")
            steps.forEachIndexed { i, s -> sb.append("${i + 1}. ").append(s).append("\n") }
        }
        return sb.toString().trimEnd()
    }

    private fun showResultDialog(activity: AppCompatActivity, title: String, body: String, onDone: () -> Unit) {
        if (activity.isFinishing || activity.isDestroyed) return
        val tv = TextView(activity).apply {
            text = body
            textSize = 13f
            setPadding(dp(activity, 20), dp(activity, 8), dp(activity, 20), dp(activity, 8))
        }
        val sv = ScrollView(activity).apply { addView(tv) }
        AlertDialog.Builder(activity)
            .setTitle(title)
            .setView(sv)
            .setPositiveButton("Done", null)
            .setOnDismissListener { onDone() }
            .show()
    }

    private fun makeLiveDialog(
        activity: AppCompatActivity,
        title: String,
        intro: String,
        maxProgress: Int,
        onStop: () -> Unit
    ): Triple<AlertDialog, TextView, ProgressBar> {
        val pad = dp(activity, 20)
        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, dp(activity, 8), pad, 0)
        }
        box.addView(TextView(activity).apply {
            text = intro
            textSize = 13f
            setPadding(0, 0, 0, dp(activity, 12))
        })
        val bar = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = maxProgress
            progress = 0
        }
        box.addView(bar)
        val live = TextView(activity).apply {
            textSize = 13f
            typeface = android.graphics.Typeface.MONOSPACE
            text = "Starting..."
            setPadding(0, dp(activity, 12), 0, dp(activity, 8))
        }
        box.addView(live)
        val dialog = AlertDialog.Builder(activity)
            .setTitle(title)
            .setView(box)
            .setCancelable(false)
            .setNegativeButton("Stop") { _, _ -> onStop() }
            .create()
        dialog.show()
        return Triple(dialog, live, bar)
    }

    private fun median(values: List<Double>): Double? {
        if (values.isEmpty()) return null
        val s = values.sorted()
        return if (s.size % 2 == 1) s[s.size / 2] else (s[s.size / 2 - 1] + s[s.size / 2]) / 2.0
    }

    // ─────────────────────────────────────────────────────────────────────
    // CHARGING TEST
    // ─────────────────────────────────────────────────────────────────────

    class ChargingTestRunner(
        private val activity: AppCompatActivity,
        private val onFinished: () -> Unit
    ) : Cancelable {

        private data class Sample(
            val plugged: Int,
            val status: Int,
            val chargeMa: Double?,
            val voltageMv: Int,
            val level: Int,
            val tempC: Double?,
            val counterMah: Double?,
            val tMs: Long
        )

        private class CounterCheck(
            val finding: String,
            val ratio: Double,
            val integratedMah: Double,
            val counterMah: Double,
            val line: String
        )

        private val handler = Handler(Looper.getMainLooper())
        private val bm = activity.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
        private val samples = mutableListOf<Sample>()
        private var counterResult: CounterCheck? = null

        private var chosenPath = "wired"
        private var latest: Intent? = null
        private var lastPlugged = -1
        private var lastCharging: Boolean? = null
        private var everPlugged = false
        private var drops = 0
        private var flaps = 0
        private var elapsed = 0
        private var totalSeconds = CHARGE_TEST_SECONDS
        private var done = false
        private var receiverRegistered = false

        private var dialog: AlertDialog? = null
        private var live: TextView? = null
        private var bar: ProgressBar? = null

        private val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent != null) handleIntent(intent)
            }
        }

        private val tick = object : Runnable {
            override fun run() {
                if (done) return
                if (activity.isFinishing || activity.isDestroyed) {
                    cancel()
                    return
                }
                elapsed++
                sample()
                updateLive()
                // The Counter Check needs the charge counter to step a few times. Phones that update it
                // slowly get up to two minutes, and the test ends early once enough steps are seen.
                if (elapsed == CHARGE_TEST_SECONDS && totalSeconds == CHARGE_TEST_SECONDS && wantsLongerCheck()) {
                    totalSeconds = CHARGE_TEST_MAX_SECONDS
                    bar?.max = totalSeconds
                }
                val enough = totalSeconds > CHARGE_TEST_SECONDS && !wantsLongerCheck()
                if (elapsed >= totalSeconds || (enough && elapsed > CHARGE_TEST_SECONDS)) finish() else handler.postDelayed(this, 1000L)
            }
        }

        fun start() {
            val options = arrayOf("Wired (cable and charger)", "Wireless pad")
            val sticky = activity.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            val lvl = sticky?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
            val scl = sticky?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
            val startPct = if (lvl >= 0 && scl > 0) lvl * 100 / scl else -1
            if (startPct < BatteryDiagnostics.COUNTER_CHECK_MAX_START_PCT) {
                AlertDialog.Builder(activity)
                    .setTitle("Which charging path are you testing?")
                    .setItems(options) { _, which -> begin(if (which == 0) "wired" else "wireless") }
                    .setNegativeButton("Cancel", null)
                    .show()
                return
            }
            // A plain AlertDialog message hides the item list, so the message and the options share one custom view
            val box = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
            box.addView(TextView(activity).apply {
                text = "Your battery is at $startPct%. The charging speed will be measured, but capacity can only be measured when the test starts below ${BatteryDiagnostics.COUNTER_CHECK_MAX_START_PCT}%."
                textSize = 13f
                setPadding(dp(activity, 20), dp(activity, 8), dp(activity, 20), dp(activity, 12))
            })
            val list = android.widget.ListView(activity).apply {
                adapter = android.widget.ArrayAdapter(activity, android.R.layout.simple_list_item_1, options)
            }
            box.addView(list)
            val pathDialog = AlertDialog.Builder(activity)
                .setTitle("Which charging path are you testing?")
                .setView(box)
                .setNegativeButton("Cancel", null)
                .create()
            list.setOnItemClickListener { _, _, which, _ ->
                pathDialog.dismiss()
                begin(if (which == 0) "wired" else "wireless")
            }
            pathDialog.show()
        }

        private fun begin(path: String) {
            if (dialog != null || done) return
            chosenPath = path
            // Already on a charger of the wrong kind: do not start, explain why
            val plugNow = activity.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
                ?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0
            pathMismatchMessage(path, plugNow)?.let { showMismatch(it); return }
            val intro = if (path == "wired") {
                "Plug your charger in now. If you suspect a loose port, gently wiggle the cable once or twice during the test."
            } else {
                "Set the phone on the wireless pad now, centered on the coil. Leave it still for the whole test."
            }
            val made = makeLiveDialog(activity, "Charging test", intro, CHARGE_TEST_SECONDS) { cancel() }
            dialog = made.first
            live = made.second
            bar = made.third

            val filter = IntentFilter(Intent.ACTION_BATTERY_CHANGED)
            val sticky = ContextCompat.registerReceiver(activity, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
            receiverRegistered = true
            if (sticky != null) handleIntent(sticky)
            handler.postDelayed(tick, 1000L)
        }

        // Null when the detected source fits the path the user picked, otherwise what to tell them
        private fun pathMismatchMessage(path: String, plugged: Int): String? {
            val wireless = (plugged and BatteryManager.BATTERY_PLUGGED_WIRELESS) != 0
            val cable = (plugged and (BatteryManager.BATTERY_PLUGGED_AC or BatteryManager.BATTERY_PLUGGED_USB)) != 0
            return when {
                path == "wireless" && cable && !wireless ->
                    "Wireless test needs the phone on a wireless charging pad. This phone is plugged into a cable right now. Unplug the cable, put the phone on the pad, then start the Wireless test again."
                path == "wired" && wireless && !cable ->
                    "Wired test needs a cable. This phone is charging on a wireless pad right now. Take it off the pad, plug in a cable, then start the Wired test again."
                else -> null
            }
        }

        private fun showMismatch(message: String) {
            try {
                AlertDialog.Builder(activity)
                    .setMessage(message)
                    .setCancelable(false)
                    .setPositiveButton("OK") { _, _ -> onFinished() }
                    .show()
            } catch (e: Exception) {
                onFinished()
            }
        }

        private fun handleIntent(i: Intent) {
            latest = i
            val p = i.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)
            val st = i.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
            // Phone was not plugged in when the test started: check the source the first time a charger appears
            if (p != 0 && !everPlugged && !done) {
                val msg = pathMismatchMessage(chosenPath, p)
                if (msg != null) {
                    cancel()
                    showMismatch(msg)
                    return
                }
            }
            if (p != 0) everPlugged = true
            if (lastPlugged > 0 && p == 0) drops++
            lastPlugged = p
            if (p != 0) {
                val ch = st == BatteryManager.BATTERY_STATUS_CHARGING || st == BatteryManager.BATTERY_STATUS_FULL
                val prev = lastCharging
                if (prev != null && prev != ch) flaps++
                lastCharging = ch
            } else {
                lastCharging = null
            }
        }

        private fun sample() {
            val i = latest ?: return
            val status = i.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
            val raw = BatteryDiagnostics.readProp(bm, BatteryManager.BATTERY_PROPERTY_CURRENT_NOW)
            if (raw != null) BatteryHistory.calibrate(activity, status, raw)
            val level = i.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            val scale = i.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
            val pct = if (level >= 0 && scale > 0) level * 100 / scale else -1
            val temp = if (i.hasExtra(BatteryManager.EXTRA_TEMPERATURE)) i.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) / 10.0 else null
            val counterRaw = BatteryDiagnostics.readProp(bm, BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER)
            val counterMah: Double? = if (counterRaw != null && counterRaw > 0) counterRaw / 1000.0 else null
            samples.add(
                Sample(
                    plugged = i.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0),
                    status = status,
                    chargeMa = BatteryHistory.chargeMa(activity, raw),
                    voltageMv = i.getIntExtra(BatteryManager.EXTRA_VOLTAGE, -1),
                    level = pct,
                    tempC = temp,
                    counterMah = counterMah,
                    tMs = SystemClock.elapsedRealtime()
                )
            )
        }

        // Adds up the current flowing into the battery and compares it with how far the charge counter
        // moved over the same stretch. If the two agree, the counter is on the right scale, so a capacity
        // figure built from it can be trusted. If not, the gauge reports on a different scale.
        private class CounterStretch(val changes: Int, val integratedMah: Double, val counterDeltaMah: Double, val levelRise: Int)

        // Measures the stretch between the first and last counter step: current flowed in, counter moved,
        // and how far the battery level rose over the whole test so far.
        private fun counterStretch(): CounterStretch {
            val pts = samples.filter { it.counterMah != null }
            val changes = mutableListOf<Int>()
            for (i in 1 until pts.size) {
                if (Math.abs((pts[i].counterMah ?: 0.0) - (pts[i - 1].counterMah ?: 0.0)) > 0.0005) changes.add(i)
            }
            val levels = samples.map { it.level }.filter { it >= 0 }
            val levelRise = if (levels.size >= 2) levels.last() - levels.first() else 0
            if (changes.size < 2) return CounterStretch(changes.size, 0.0, 0.0, levelRise)
            val from = changes.first()
            val to = changes.last()
            var integrated = 0.0
            for (i in from until to) {
                val a = pts[i].chargeMa
                val b = pts[i + 1].chargeMa
                if (a == null || b == null) continue
                val dtHours = (pts[i + 1].tMs - pts[i].tMs) / 3_600_000.0
                if (dtHours <= 0.0 || dtHours > 4.0 / 3600.0) continue
                integrated += (a + b) / 2.0 * dtHours
            }
            val counterDelta = (pts[to].counterMah ?: 0.0) - (pts[from].counterMah ?: 0.0)
            return CounterStretch(changes.size, integrated, counterDelta, levelRise)
        }

        private fun counterMinimumMet(): Boolean {
            val c = counterStretch()
            return c.integratedMah >= COUNTER_CHECK_MIN_MAH && c.levelRise >= COUNTER_CHECK_MIN_LEVEL_RISE
        }

        private fun counterCheck(): CounterCheck {
            val stretch = counterStretch()
            if (stretch.changes < 2) {
                return CounterCheck("INCONCLUSIVE", 0.0, 0.0, 0.0, tooFewStepsLine(samples.firstOrNull()?.level ?: -1))
            }
            val integrated = stretch.integratedMah
            val counterDelta = stretch.counterDeltaMah
            // Too small a sample gives a wild ratio, so it does not count (not used, not saved)
            if (integrated < COUNTER_CHECK_MIN_MAH || stretch.levelRise < COUNTER_CHECK_MIN_LEVEL_RISE) {
                return CounterCheck(
                    "INCONCLUSIVE", 0.0, integrated, counterDelta,
                    String.format(Locale.US, "Counter Check: only %.0f mAh flowed in, too little to compare in a short test. A faster charger gives a result.", Math.max(integrated, 0.0))
                )
            }
            val ratio = counterDelta / integrated
            return if (ratio >= 0.80 && ratio <= 1.25) {
                CounterCheck(
                    "MATCH", ratio, integrated, counterDelta,
                    String.format(Locale.US, "Counter Check passed: %.0f mAh flowed in and the charge counter rose %.0f mAh. This phone's gauge scale looks right.", integrated, counterDelta)
                )
            } else {
                CounterCheck(
                    "SCALE", ratio, integrated, counterDelta,
                    String.format(Locale.US, "Counter reads on a different scale: %.0f mAh flowed in but the charge counter rose %.0f mAh (%.0f%% as much). This phone's charge counter reads on a different scale, so PhoneCheck corrects its capacity figure.", integrated, counterDelta, ratio * 100.0)
                )
            }
        }

        // Smallest counter change seen between two samples. Phones that update the counter slowly can only show
        // multiples of the real step, so this can read high but never low. 0 when the counter never moved.
        private fun counterStepMah(): Double {
            val vals = samples.mapNotNull { it.counterMah }
            var step = 0.0
            for (i in 1 until vals.size) {
                val d = Math.abs(vals[i] - vals[i - 1])
                if (d > 0.0005 && (step == 0.0 || d < step)) step = d
            }
            return step
        }

        private fun counterStepCount(): Int {
            val vals = samples.mapNotNull { it.counterMah }
            var n = 0
            for (i in 1 until vals.size) if (Math.abs(vals[i] - vals[i - 1]) > 0.0005) n++
            return n
        }

        private fun wantsLongerCheck(): Boolean {
            val s = samples.lastOrNull() ?: return false
            return everPlugged && drops == 0 && flaps < 3 && s.plugged != 0 && s.level in 0..94 &&
                    BatteryHistory.signKnown(activity) && (counterStepCount() < COUNTER_CHECK_MIN_STEPS || !counterMinimumMet())
        }

        private fun updateLive() {
            bar?.progress = elapsed
            val s = samples.lastOrNull()
            val sb = StringBuilder()
            sb.append("Time      $elapsed / $totalSeconds s\n")
            if (totalSeconds > CHARGE_TEST_SECONDS) sb.append("Measuring the charge flow, keep it plugged in\n")
            sb.append("Source    ${plugName(s?.plugged ?: 0)}\n")
            sb.append("Status    ${statusName(s?.status ?: -1)}\n")
            val ma = s?.chargeMa
            sb.append("Current   ${if (ma != null) String.format(Locale.US, "%+,d mA", Math.round(ma)) else "n/a"}\n")
            if (s != null && ma != null && s.voltageMv > 0) {
                sb.append(String.format(Locale.US, "Power     %.1f W\n", s.voltageMv / 1000.0 * ma / 1000.0))
            }
            if (s != null && s.voltageMv > 0) sb.append(String.format(Locale.US, "Voltage   %.3f V\n", s.voltageMv / 1000.0))
            sb.append("Battery   ${s?.level ?: -1}%\n")
            sb.append("Drops     $drops")
            live?.text = sb.toString()
        }

        private fun unregister() {
            if (receiverRegistered) {
                try {
                    activity.unregisterReceiver(receiver)
                } catch (e: Exception) {
                    // already gone
                }
                receiverRegistered = false
            }
        }

        override fun cancel() {
            done = true
            handler.removeCallbacksAndMessages(null)
            unregister()
            try {
                dialog?.dismiss()
            } catch (e: Exception) {
                // activity already gone
            }
        }

        private fun finish() {
            done = true
            handler.removeCallbacksAndMessages(null)
            unregister()
            try {
                dialog?.dismiss()
            } catch (e: Exception) {
                // activity already gone
            }
            BatteryHistory.record(activity, latest)

            val result = buildResult()
            sessionCharge = SessionCharge(result.finding, result.avgMa, result.avgWatts)
            counterResult?.let { c ->
                if (c.finding != "INCONCLUSIVE") {
                    // Kept per path; the last 5 valid tests are pooled when the result is used
                    val levels = samples.map { it.level }.filter { it >= 0 }
                    BatteryHistory.addCounterTest(
                        activity, result.path,
                        BatteryHistory.CounterTest(
                            System.currentTimeMillis(), c.integratedMah, c.counterMah,
                            levels.firstOrNull() ?: -1, levels.lastOrNull() ?: -1, counterStepMah()
                        )
                    )
                }
            }
            if ((result.finding != ChargeFinding.FULL && result.finding != ChargeFinding.REMOVED)) {
                BatteryHistory.saveTest(
                    activity, result.path,
                    BatteryHistory.TestRecord(System.currentTimeMillis(), result.finding.name, result.avgWatts ?: 0.0, "")
                )
            }
            val steps = result.steps.toMutableList()
            if ((result.finding != ChargeFinding.FULL && result.finding != ChargeFinding.REMOVED)) steps.addAll(pathAdvice(activity))
            val title = "${result.finding.icon} ${result.finding.title}"
            if ((result.finding != ChargeFinding.FULL && result.finding != ChargeFinding.REMOVED)) {
                BatteryHistory.saveReport(
                    activity, result.path,
                    BatteryHistory.SavedReport(System.currentTimeMillis(), title, result.details, steps)
                )
            }
            showResultDialog(activity, title, buildBody(result.details, steps)) { onFinished() }
        }

        private class Result(
            val finding: ChargeFinding,
            val path: String,
            val avgWatts: Double?,
            val details: List<String>,
            val steps: List<String>,
            val avgMa: Double? = null
        )

        private fun buildResult(): Result {
            val last = samples.lastOrNull()
            val pluggedSamples = samples.filter { it.plugged != 0 }
            val wirelessSeen = pluggedSamples.any { (it.plugged and BatteryManager.BATTERY_PLUGGED_WIRELESS) != 0 }
            val path = when {
                !everPlugged -> chosenPath
                wirelessSeen -> "wireless"
                else -> "wired"
            }
            val finalPlugged = last?.plugged ?: 0
            val lastSeenPlug = pluggedSamples.lastOrNull()?.plugged ?: 0
            val plugLabel = plugName(lastSeenPlug)

            val steady = if (pluggedSamples.size >= 6) pluggedSamples.drop(pluggedSamples.size / 3) else pluggedSamples
            val maValues = steady.mapNotNull { it.chargeMa }
            val avgMa: Double? = if (maValues.isEmpty()) null else maValues.average()
            val wattValues = steady.mapNotNull { s ->
                val ma = s.chargeMa
                if (ma != null && s.voltageMv > 0) s.voltageMv / 1000.0 * ma / 1000.0 else null
            }
            val avgW: Double? = if (wattValues.isEmpty()) null else wattValues.average()
            val peakW: Double? = wattValues.maxOrNull()

            val startLevel = samples.firstOrNull()?.level ?: -1
            val endLevel = last?.level ?: -1
            val endStatus = last?.status ?: -1
            val tempC = last?.tempC
            val hot = tempC != null && tempC >= 40.0
            val cold = tempC != null && tempC <= 5.0
            val signKnown = BatteryHistory.signKnown(activity)
            val slowLimit = when {
                path == "wireless" -> 3.0
                lastSeenPlug != 0 && (lastSeenPlug and BatteryManager.BATTERY_PLUGGED_AC) == 0 -> 2.0
                else -> 7.0
            }

            // The verdict follows the whole test window, not just the last sample: the status at the very
            // end can read "not charging" if the cable came out as the test finished.
            val isChargingStatus = { st: Int -> st == BatteryManager.BATTERY_STATUS_CHARGING || st == BatteryManager.BATTERY_STATUS_FULL }
            val chargingFraction = if (samples.isEmpty()) 0.0 else samples.count { it.plugged != 0 && isChargingStatus(it.status) }.toDouble() / samples.size
            val levelRose = startLevel >= 0 && endLevel > startLevel
            val powerPositive = !signKnown || (avgMa != null && avgMa >= 100.0)
            val chargedDuringTest = everPlugged && powerPositive && levelRose && chargingFraction >= 0.5
            // Cable pulled once and not put back, or the charging status ended while charge had been flowing
            val removedAtEnd = everPlugged && finalPlugged == 0 && drops <= 1 && flaps < 3
            val statusEndedEarly = chargedDuringTest && !isChargingStatus(endStatus) && drops <= 1 && flaps < 3
            val removalNote = removedAtEnd || statusEndedEarly

            val finding = when {
                !everPlugged -> ChargeFinding.NO_POWER
                chargedDuringTest && removalNote && endLevel < 99 -> ChargeFinding.OK
                removedAtEnd && endLevel < 99 && endStatus != BatteryManager.BATTERY_STATUS_FULL -> ChargeFinding.REMOVED
                drops >= 1 || flaps >= 3 -> ChargeFinding.FLAKY
                endStatus == BatteryManager.BATTERY_STATUS_FULL || endLevel >= 99 -> ChargeFinding.FULL
                signKnown && avgMa != null && avgMa <= -50.0 -> ChargeFinding.DRAINING
                (avgMa != null && avgMa < 100.0) || (!isChargingStatus(endStatus) && !(levelRose && chargingFraction >= 0.5)) -> ChargeFinding.NOT_CHARGING
                startLevel in 0 until 80 && avgW != null && avgW < slowLimit -> ChargeFinding.SLOW
                else -> ChargeFinding.OK
            }

            val details = mutableListOf<String>()
            details.add("Path tested: ${if (path == "wireless") "wireless" else "wired"}. Source seen: $plugLabel.")
            if (everPlugged && avgW != null) {
                details.add(String.format(Locale.US, "Average charging power %.1f W (peak %.1f W).", avgW, peakW ?: avgW))
            } else if (everPlugged && avgMa != null) {
                details.add(String.format(Locale.US, "Average current into the battery %d mA.", Math.round(avgMa)))
            }
            val etaMah = BatteryDiagnostics.getRatedMah(activity) ?: BatteryDiagnostics.configuredMah(activity)
            if (everPlugged && avgMa != null && avgMa > 20.0 && etaMah != null && endLevel in 0..99) {
                details.add(etaDetail(endLevel, etaMah.toDouble(), avgMa))
            }
            // Speed relative to battery size, power source, screen note and best-seen comparison.
            if (everPlugged && avgMa != null && avgMa > 20.0 && etaMah != null && etaMah > 0.0) {
                val pctPerHour = avgMa / etaMah * 100.0
                details.add(String.format(Locale.US, "Charging speed: about %d%% of the battery per hour.", Math.round(pctPerHour)))
                if (path == "wired" && startLevel in 0 until 80 && finding != ChargeFinding.FULL) {
                    val usbOnly = lastSeenPlug != 0 &&
                        (lastSeenPlug and BatteryManager.BATTERY_PLUGGED_AC) == 0 &&
                        (lastSeenPlug and BatteryManager.BATTERY_PLUGGED_USB) != 0
                    when {
                        pctPerHour < 20.0 -> details.add("That is very slow. Typical causes are a computer USB port, a weak adapter, a worn cable, or a dirty port.")
                        pctPerHour < 45.0 -> details.add("That is an ordinary speed, in line with a basic charger. A faster charger and cable may fill the battery quicker if your phone supports it.")
                        else -> details.add("That is a fast charging speed.")
                    }
                    if (usbOnly && pctPerHour < 45.0) {
                        details.add("Android reports a USB connection rather than a wall adapter, which usually means a computer port or a basic adapter.")
                    }
                }
                details.add("The screen is on during this test and uses some power, so charging with the screen off can be a bit faster.")
            }
            if (everPlugged && avgW != null && startLevel in 0 until 70 && finding != ChargeFinding.FULL && finding != ChargeFinding.NOT_CHARGING && finding != ChargeFinding.DRAINING) {
                val peakKey = "peakw_$path"
                val prevPeak = BatteryHistory.loadTest(activity, peakKey)
                val prevW = prevPeak?.value
                if (prevW != null && prevW > 0.0) {
                    if (avgW < prevW * 0.6) {
                        details.add(String.format(Locale.US, "This phone has charged at %.1f W before on this path. Right now it is getting %.1f W, so the charger, cable or port is holding it back.", prevW, avgW))
                    } else {
                        details.add(String.format(Locale.US, "This is close to the best speed seen so far on this phone (%.1f W).", maxOf(prevW, avgW)))
                    }
                }
                if (prevW == null || avgW > prevW) {
                    BatteryHistory.saveTest(
                        activity, peakKey,
                        BatteryHistory.TestRecord(System.currentTimeMillis(), "PEAK", avgW, "")
                    )
                }
            }
            if (removalNote && (finding == ChargeFinding.OK || finding == ChargeFinding.REMOVED)) {
                details.add((if (finalPlugged == 0) "The charger was disconnected before the test finished." else "Charging stopped before the test finished.") + " The result is based on the part where it was charging, and the speed is not graded as a failure.")
            }
            details.add("Connection drops: $drops. Charging on/off flips: $flaps.")
            val tempText = if (tempC != null) String.format(Locale.US, ", %.1f°C", tempC) else ""
            details.add("Battery went from $startLevel% to $endLevel%$tempText.")
            if (!signKnown) details.add("This phone's current direction is not confirmed yet, so charge versus drain was judged by status alone.")
            counterResult = null
            if (everPlugged && drops == 0 && flaps < 3 && signKnown && finding != ChargeFinding.FULL) {
                val check = counterCheck()
                counterResult = check
                details.add(check.line)
            }

            val steps = mutableListOf<String>()
            when (finding) {
                ChargeFinding.NO_POWER -> {
                    if (path == "wired") {
                        steps.add("Try a different cable and a different charger or outlet. Use ones you know work on another phone.")
                        steps.add("Shine a flashlight into the charging port. Packed lint at the back of the port is the most common cause. Power the phone off and scrape it out gently with a wooden or plastic toothpick, never metal.")
                        steps.add("If the phone showed a moisture or liquid warning, let the port dry for several hours before charging.")
                        steps.add("Restart the phone and run the test again.")
                    } else {
                        steps.add("Center the phone on the pad's coil, and take off thick, metal or magnetic cases and any card or ring on the back.")
                        steps.add("Try the pad on a different power adapter and cable. Many pads need a specific adapter to start.")
                        steps.add("Test the pad with another phone to rule the pad out.")
                    }
                }
                ChargeFinding.FLAKY -> {
                    if (path == "wired") {
                        steps.add("The connection dropped. If you did not unplug it yourself, the cable or the port has a loose or dirty contact.")
                        steps.add("Swap the cable first. Then clean the port: power off and scrape it out with a wooden or plastic toothpick.")
                        steps.add("If charging only works at one angle or while you hold the cable, the port contacts are worn and need repair.")
                    } else {
                        steps.add("Charging started and stopped. Keep the phone still and centered, and take off thick or magnetic cases.")
                        steps.add("A hot pad or phone pauses wireless charging. Let both cool and test again.")
                    }
                }
                ChargeFinding.NOT_CHARGING -> {
                    if (hot) steps.add("The battery is hot (${String.format(Locale.US, "%.1f", tempC)}°C). Phones pause charging when hot. Let it cool and test again.")
                    if (cold) steps.add("The battery is cold. Phones refuse to charge near freezing. Warm it up and test again.")
                    if (endLevel in 75..92) steps.add("At $endLevel% this may be a charge limit or battery protection setting. Check the battery settings for a charging limit or adaptive charging.")
                    steps.add("Try a different charger and cable. Some chargers fail to agree on power with the phone.")
                    steps.add("Restart the phone and test again.")
                    steps.add("If it still will not charge while cool, with no limit set and below 90%, the charging circuit or battery may be at fault. Get it inspected.")
                }
                ChargeFinding.DRAINING -> {
                    steps.add("The phone is using more power than the charger supplies. Use a stronger charger and the original cable.")
                    steps.add("Close heavy apps and turn the screen off while charging.")
                    steps.add("If it still loses charge on a strong charger while idle, the port, cable or charging circuit is failing.")
                }
                ChargeFinding.SLOW -> {
                    if (path == "wireless") {
                        steps.add("Wireless is slower than wired by nature, but this is lower than most pads manage. Check alignment, case thickness and the pad's power adapter.")
                    } else if (lastSeenPlug != 0 && (lastSeenPlug and BatteryManager.BATTERY_PLUGGED_AC) == 0) {
                        steps.add("A computer USB port or a basic cable charges slowly. Use a wall adapter and the cable that came with the phone.")
                    } else {
                        steps.add("Use the adapter and cable that came with the phone, or ones that support its fast charging standard. Cheap cables often limit the current.")
                    }
                    if (hot) steps.add("The battery is warm, which slows charging. Take off the case and let it cool.")
                    steps.add("Turn on airplane mode and the screen off to see if it speeds up. Heavy use while charging can cancel most of the gain.")
                }
                ChargeFinding.OK -> {
                    steps.add("Charging looks normal on this path.")
                }
                ChargeFinding.FULL -> {
                    steps.add("Run the test again when the battery is below 80% for a real result.")
                }
                ChargeFinding.REMOVED -> {
                    steps.add("The charger was disconnected before the test finished. Keep it connected until the test finishes, then run it again for a result.")
                }
            }
            if (finalPlugged == 0 && everPlugged && finding != ChargeFinding.FLAKY && !removalNote) {
                steps.add("The charger was no longer detected at the end of the test.")
            }

            return Result(finding, path, avgW, details, steps, avgMa)
        }
    }

    // ─────────────────────────────────────────────────────────────────────
    // STRESS TEST
    // ─────────────────────────────────────────────────────────────────────

    class StressTestRunner(
        private val activity: AppCompatActivity,
        private val onFinished: () -> Unit
    ) : Cancelable {

        private data class S(val tick: Int, val voltageMv: Int, val ma: Double?, val level: Int, val tempC: Double?)

        private val handler = Handler(Looper.getMainLooper())
        private val bm = activity.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
        private val samples = mutableListOf<S>()

        private var tick = 0
        private var totalTicks = STRESS_TOTAL_TICKS
        private var done = false
        private var abortReason: String? = null
        private var startLevel = -1
        private var startTemp: Double? = null
        private var prevBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        private var screenHeld = false
        private var hadKeepScreenOn = false
        private var pluggedDuringTest = false

        @Volatile
        private var burning = false

        @Volatile
        private var sink = 0.0

        private var dialog: AlertDialog? = null
        private var live: TextView? = null
        private var bar: ProgressBar? = null

        private val loop = object : Runnable {
            override fun run() {
                if (done) return
                if (activity.isFinishing || activity.isDestroyed) {
                    cancel()
                    return
                }
                tick++
                if (tick == STRESS_BASE_TICKS + 1) startBurn()
                sample()
                if (pluggedDuringTest) {
                    abortReason = "The charger was connected during the test. Unplug it and run the Stress Test again."
                    finish()
                    return
                }
                updateLive()
                val reason = safetyStop()
                if (reason != null) {
                    abortReason = reason
                    finish()
                    return
                }
                // Some phones refresh the battery voltage only every 10 to 60 seconds. If no new
                // voltage has shown up yet, keep loading (up to 45 seconds) while it is safe to.
                if (tick == STRESS_TOTAL_TICKS && totalTicks == STRESS_TOTAL_TICKS && voltageStale() && !tooWarmToExtend()) {
                    totalTicks = STRESS_MAX_TICKS
                    bar?.max = totalTicks
                }
                if (tick >= totalTicks) finish() else handler.postDelayed(this, STRESS_TICK_MS)
            }
        }

        fun start() {
            val i = activity.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            val plugged = i?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0
            val level = i?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
            val scale = i?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
            val pct = if (level >= 0 && scale > 0) level * 100 / scale else -1
            val temp = if (i != null && i.hasExtra(BatteryManager.EXTRA_TEMPERATURE)) i.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) / 10.0 else null

            val problem = when {
                plugged != 0 -> "Unplug the charger and take the phone off the wireless pad first. The test needs the battery to carry the load on its own."
                pct < 30 -> "Charge the phone above 30% first. A low battery sags under load, which would give a false alarm."
                temp != null && temp >= 40.0 -> "The phone is warm. Let it cool below 40°C so heat does not skew the result."
                else -> null
            }
            if (problem != null) {
                AlertDialog.Builder(activity).setTitle("Stress test").setMessage(problem).setPositiveButton("OK", null).show()
                return
            }
            AlertDialog.Builder(activity)
                .setTitle("Battery stress test")
                .setMessage(
                    "This pushes the CPU hard for about 20 to 50 seconds and watches how far the battery voltage drops. " +
                            "A very weak battery can make the phone shut off, so save your work first. Keep the phone unplugged."
                )
                .setPositiveButton("Start") { _, _ -> begin(pct, temp) }
                .setNegativeButton("Cancel", null)
                .show()
        }

        private fun begin(pct: Int, temp: Double?) {
            if (dialog != null || done) return
            startLevel = pct
            startTemp = temp
            holdScreen()
            val made = makeLiveDialog(
                activity, "Stress test",
                "Measuring the idle voltage, then loading the CPU. Keep the phone unplugged and the screen on.",
                STRESS_TOTAL_TICKS
            ) { cancel() }
            dialog = made.first
            live = made.second
            bar = made.third
            handler.postDelayed(loop, STRESS_TICK_MS)
        }

        private fun startBurn() {
            burning = true
            val cores = Runtime.getRuntime().availableProcessors().coerceAtLeast(2)
            for (n in 0 until cores) {
                val t = Thread {
                    var x = 1.0001
                    while (burning) {
                        for (k in 0 until 20000) {
                            x = x * 1.0000001 + Math.sin(x)
                        }
                        sink = x
                    }
                }
                t.isDaemon = true
                t.start()
            }
        }

        private fun stopBurn() {
            burning = false
        }

        // Full brightness adds real load, and the screen must stay on for the whole test
        private fun holdScreen() {
            try {
                val w = activity.window
                val lp = w.attributes
                prevBrightness = lp.screenBrightness
                hadKeepScreenOn = (lp.flags and WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) != 0
                lp.screenBrightness = 1f
                w.attributes = lp
                w.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                screenHeld = true
            } catch (e: Exception) {
                // keep going without it
            }
        }

        private fun releaseScreen() {
            if (!screenHeld) return
            screenHeld = false
            try {
                val w = activity.window
                val lp = w.attributes
                lp.screenBrightness = prevBrightness
                w.attributes = lp
                // Put the screen-on flag back the way it was (the main screen keeps it on) instead of clearing it
                if (!hadKeepScreenOn) w.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            } catch (e: Exception) {
                // activity already gone
            }
        }

        private fun voltageStale(): Boolean =
            samples.filter { it.voltageMv > 0 }.map { it.voltageMv }.toSet().size < 2

        private fun tooWarmToExtend(): Boolean {
            val temp = samples.lastOrNull()?.tempC
            return temp != null && temp >= 42.0
        }

        private fun sample() {
            val i = activity.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) ?: return
            if (i.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0) {
                pluggedDuringTest = true
                return
            }
            val status = i.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
            val raw = BatteryDiagnostics.readProp(bm, BatteryManager.BATTERY_PROPERTY_CURRENT_NOW)
            if (raw != null) BatteryHistory.calibrate(activity, status, raw)
            val ma = BatteryHistory.chargeMa(activity, raw)?.let { Math.abs(it) }
            val level = i.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            val scale = i.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
            val pct = if (level >= 0 && scale > 0) level * 100 / scale else -1
            val temp = if (i.hasExtra(BatteryManager.EXTRA_TEMPERATURE)) i.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) / 10.0 else null
            samples.add(S(tick, i.getIntExtra(BatteryManager.EXTRA_VOLTAGE, -1), ma, pct, temp))
        }

        private fun updateLive() {
            bar?.progress = tick
            val s = samples.lastOrNull()
            val phase = when {
                tick <= STRESS_BASE_TICKS -> "Reading idle voltage"
                totalTicks > STRESS_TOTAL_TICKS -> "Loading the CPU (waiting on voltage refresh)"
                else -> "Loading the CPU"
            }
            val sb = StringBuilder()
            sb.append("Phase     $phase\n")
            if (s != null && s.voltageMv > 0) sb.append(String.format(Locale.US, "Voltage   %.3f V\n", s.voltageMv / 1000.0))
            val ma = s?.ma
            sb.append("Current   ${if (ma != null) String.format(Locale.US, "%,d mA", Math.round(ma)) else "n/a"}\n")
            sb.append("Battery   ${s?.level ?: -1}%")
            live?.text = sb.toString()
        }

        private fun safetyStop(): String? {
            val s = samples.lastOrNull() ?: return null
            if (s.voltageMv in 1..3299) return "Battery voltage fell below 3.3 V, so the test stopped to avoid a shutdown."
            val t = s.tempC
            if (t != null && t >= 45.0) return "The phone got too hot, so the test stopped."
            if (s.level in 0..19) return "Battery charge dropped too low, so the test stopped."
            return null
        }

        override fun cancel() {
            done = true
            stopBurn()
            releaseScreen()
            handler.removeCallbacksAndMessages(null)
            try {
                dialog?.dismiss()
            } catch (e: Exception) {
                // activity already gone
            }
        }

        private fun finish() {
            done = true
            stopBurn()
            releaseScreen()
            handler.removeCallbacksAndMessages(null)
            try {
                dialog?.dismiss()
            } catch (e: Exception) {
                // activity already gone
            }

            val r = buildResult()
            if (r.verdict != StressVerdict.ABORTED) {
                BatteryHistory.saveTest(
                    activity, "stress",
                    BatteryHistory.TestRecord(System.currentTimeMillis(), r.verdict.name, r.resistanceMohm ?: 0.0, "")
                )
            }
            val title = "${r.verdict.icon} ${r.verdict.title}"
            if (r.verdict != StressVerdict.ABORTED) {
                BatteryHistory.saveReport(
                    activity, "stress",
                    BatteryHistory.SavedReport(System.currentTimeMillis(), title, r.details, r.steps)
                )
            }
            showResultDialog(activity, title, buildBody(r.details, r.steps)) { onFinished() }
        }

        private class Result(
            val verdict: StressVerdict,
            val resistanceMohm: Double?,
            val details: List<String>,
            val steps: List<String>
        )

        private fun buildResult(): Result {
            val details = mutableListOf<String>()
            val steps = mutableListOf<String>()

            val baseline = samples.filter { it.tick in 3..STRESS_BASE_TICKS }
            val loadSamples = samples.filter { it.tick > STRESS_BASE_TICKS }
            val steady = loadSamples.takeLast(10)

            val endLevel = samples.lastOrNull()?.level ?: startLevel
            val endTemp = samples.lastOrNull()?.tempC
            val levelDrop = if (startLevel >= 0 && endLevel >= 0) startLevel - endLevel else 0

            val baseV = median(baseline.filter { it.voltageMv > 0 }.map { it.voltageMv.toDouble() })
            val loadV = median(steady.filter { it.voltageMv > 0 }.map { it.voltageMv.toDouble() })
            val minV = loadSamples.filter { it.voltageMv > 0 }.minOfOrNull { it.voltageMv }
            val baseMa = median(baseline.mapNotNull { it.ma })
            val loadMa = median(steady.mapNotNull { it.ma })
            val distinctV = samples.filter { it.voltageMv > 0 }.map { it.voltageMv }.toSet().size

            val reason = abortReason
            if (reason != null || loadSamples.size < 6 || baseV == null || loadV == null || baseMa == null || loadMa == null) {
                details.add(reason ?: "Not enough readings were collected to judge the battery.")
                steps.add("Run the test again with the phone unplugged, above 30%, and the screen on.")
                return Result(StressVerdict.ABORTED, null, details, steps)
            }

            val deltaMa = loadMa - baseMa
            val sagMv = baseV - loadV
            val resistance = if (deltaMa >= 400.0 && sagMv > 0.0) sagMv / (deltaMa / 1000.0) else null
            val cold = startTemp != null && (startTemp ?: 99.0) < 15.0

            details.add(String.format(Locale.US, "Idle: %.3f V at %,d mA.", baseV / 1000.0, Math.round(baseMa)))
            details.add(String.format(Locale.US, "Under load: %.3f V at %,d mA.", loadV / 1000.0, Math.round(loadMa)))
            details.add(String.format(Locale.US, "Voltage sag: %d mV. Lowest voltage seen: %.3f V.", Math.round(sagMv), (minV ?: 0) / 1000.0))
            if (resistance != null) {
                details.add(String.format(Locale.US, "Estimated internal resistance: about %d mOhm. Rough guide: under 200 is typical, 200 to 350 is elevated, over 350 is weak.", Math.round(resistance)))
            }
            details.add("Battery went from $startLevel% to $endLevel% during the test.")
            val tempText = if (startTemp != null && endTemp != null) String.format(Locale.US, "Temperature %.1f°C to %.1f°C.", startTemp ?: 0.0, endTemp) else null
            if (tempText != null) details.add(tempText)
            if (cold) details.add("The battery was cold, which makes any battery sag more. Test again at room temperature before trusting a bad result.")
            val baseVs = baseline.filter { it.voltageMv > 0 }.map { it.voltageMv }
            if (baseVs.size >= 2 && baseVs.first() - baseVs.last() >= 10) {
                details.add("The idle voltage was still settling, which happens right after unplugging, so the sag may look bigger than it is. Wait a few minutes after charging and test again.")
            }
            if (resistance != null && deltaMa < 1500.0) {
                details.add(String.format(Locale.US, "The load only added about %,d mA, so this resistance figure is rough. Treat it as a ballpark.", Math.round(deltaMa)))
            }

            val verdict = when {
                levelDrop >= 3 -> StressVerdict.WEAK
                deltaMa < 400.0 -> StressVerdict.UNDETERMINED
                distinctV < 2 -> StressVerdict.UNDETERMINED
                (minV ?: Int.MAX_VALUE) < 3400 && startLevel >= 30 -> if (cold) StressVerdict.ELEVATED else StressVerdict.WEAK
                resistance != null && resistance > 350.0 -> if (cold) StressVerdict.ELEVATED else StressVerdict.WEAK
                resistance != null && resistance > 200.0 -> StressVerdict.ELEVATED
                else -> StressVerdict.STRONG
            }

            when (verdict) {
                StressVerdict.STRONG -> {
                    steps.add("Nothing to fix here. The battery delivers power without a large voltage drop.")
                    steps.add("If the phone still shuts off suddenly, run this test again at 30 to 40%, where weak batteries sag the most.")
                }
                StressVerdict.ELEVATED -> {
                    steps.add("The battery is aging. It may shut the phone off early in the cold or at low charge.")
                    steps.add("A replacement is the fix if you see sudden percentage drops or unexpected shutdowns.")
                }
                StressVerdict.WEAK -> {
                    if (levelDrop >= 3) steps.add("The battery level fell $levelDrop% in under 20 seconds, which a healthy battery does not do.")
                    steps.add("This pattern matches a battery that can no longer deliver power, which causes sudden percentage drops and shutdowns.")
                    steps.add("Battery replacement is the fix. Avoid heavy use and cold weather until then.")
                }
                StressVerdict.UNDETERMINED -> {
                    if (deltaMa < 400.0) steps.add("The load did not raise the current enough, or this phone reports current too coarsely, so the sag could not be measured.")
                    if (distinctV < 2) steps.add("This phone's voltage reading did not update during the test, so the sag could not be measured.")
                    steps.add("Try again with background apps closed. Some phones and tablets cannot show the change, because the screen's own draw can hide the test load. That is a limit of the test, not a sign of a fault.")
                }
                StressVerdict.ABORTED -> {
                    steps.add("Run the test again.")
                }
            }

            return Result(verdict, resistance, details, steps)
        }
    }
}
