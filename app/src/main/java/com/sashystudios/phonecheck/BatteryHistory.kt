package com.sashystudios.phonecheck

import android.content.Context
import android.content.Intent
import android.os.BatteryManager
import org.json.JSONArray
import org.json.JSONObject

/**
 * Remembers battery readings between launches so PhoneCheck can answer questions a single
 * reading cannot: how much the battery really holds, how fast it loses charge while idle,
 * and whether the level ever falls off a cliff.
 *
 * Everything is stored locally in SharedPreferences. Nothing leaves the phone.
 */
object BatteryHistory {

    private const val PREFS_NAME = "phonecheck_prefs"
    private const val KEY_SNAPSHOTS = "battery_snapshots_v1"
    private const val KEY_TESTS = "battery_tests_v1"
    private const val KEY_REPORTS = "battery_reports_v1"
    private const val KEY_COUNTER_LOG = "counter_check_log_v1"
    private const val KEY_UNIT = "current_unit_v1"   // 0 unknown, 1 microamps, 2 milliamps
    private const val KEY_SIGN = "current_sign_v1"   // 0 unknown, 1 positive means charging, -1 inverted
    private const val KEY_BASE_MAH = "baseline_full_mah_v1"
    private const val KEY_BASE_T = "baseline_full_t_v1"
    private const val KEY_BASE_FIT = "baseline_from_fit_v1"

    private const val MAX_SNAPSHOTS = 240
    private const val MAX_AGE_MS = 45L * 24L * 3600L * 1000L
    private const val STRESS_MAX_AGE_MS = 30L * 24L * 3600L * 1000L
    private const val HOUR_MS = 3600L * 1000L

    const val NA = Int.MIN_VALUE
    const val MIN_POINTS_FOR_FIT = 4
    const val MIN_SPREAD_FOR_FIT = 15

    // ─────────────────────────────────────────────────────────────────────
    // Types
    // ─────────────────────────────────────────────────────────────────────

    data class Snapshot(
        val t: Long,
        val level: Int,
        val status: Int,
        val plugged: Int,
        val counterUah: Int,
        val currentRaw: Int,
        val voltageMv: Int,
        val tempTenths: Int
    )

    data class CapEstimate(val fullMah: Double, val points: Int, val spreadPct: Int, val r2: Double)

    data class Stretch(val startT: Long, val endT: Long, val startLevel: Int, val endLevel: Int) {
        val hours: Double get() = (endT - startT) / 3_600_000.0
        val dropPct: Int get() = startLevel - endLevel
        val ratePerHour: Double get() = if (hours > 0.0) dropPct / hours else 0.0
    }

    data class FastDrop(val fromLevel: Int, val toLevel: Int, val minutes: Double, val extreme: Boolean) {
        val rate: Double get() = if (minutes > 0.0) (fromLevel - toLevel) / (minutes / 60.0) else 0.0
    }

    data class Baseline(val fullMah: Double, val t: Long, val fromFit: Boolean)

    data class TestRecord(val t: Long, val finding: String, val value: Double, val note: String)

    /** The full result of a test (title, what it saw, what to try), kept so it can be reopened later. */
    data class SavedReport(val t: Long, val title: String, val details: List<String>, val steps: List<String>)

    data class Summary(
        val snapshotCount: Int,
        val estimate: CapEstimate?,
        val usablePoints: Int,
        val usableSpread: Int,
        val stretchCount: Int,
        val quietest: Stretch?,
        val abnormalDrop: FastDrop?,
        val stress: TestRecord?
    )

    // ─────────────────────────────────────────────────────────────────────
    // Storage helpers
    // ─────────────────────────────────────────────────────────────────────

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private fun loadSnapshots(context: Context): MutableList<Snapshot> {
        val raw = prefs(context).getString(KEY_SNAPSHOTS, null) ?: return mutableListOf()
        val out = mutableListOf<Snapshot>()
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                out.add(
                    Snapshot(
                        t = o.optLong("t"),
                        level = o.optInt("l", -1),
                        status = o.optInt("s", -1),
                        plugged = o.optInt("p", 0),
                        counterUah = o.optInt("c", NA),
                        currentRaw = o.optInt("i", NA),
                        voltageMv = o.optInt("v", NA),
                        tempTenths = o.optInt("m", NA)
                    )
                )
            }
        } catch (e: Exception) {
            return mutableListOf()
        }
        return out
    }

    private fun saveSnapshots(context: Context, list: List<Snapshot>) {
        val arr = JSONArray()
        for (s in list) {
            arr.put(
                JSONObject()
                    .put("t", s.t).put("l", s.level).put("s", s.status).put("p", s.plugged)
                    .put("c", s.counterUah).put("i", s.currentRaw).put("v", s.voltageMv).put("m", s.tempTenths)
            )
        }
        prefs(context).edit().putString(KEY_SNAPSHOTS, arr.toString()).apply()
    }

    // ─────────────────────────────────────────────────────────────────────
    // Current calibration
    // Phones disagree on two things: whether the current reads in microamps or milliamps,
    // and whether positive means "charging". We learn both from readings where the answer
    // is obvious (screen on and unplugged means the battery is discharging, for example).
    // ─────────────────────────────────────────────────────────────────────

    fun calibrate(context: Context, status: Int, raw: Int) {
        if (raw == NA || raw == 0) return
        val p = prefs(context)
        val oldUnit = p.getInt(KEY_UNIT, 0)
        val oldSign = p.getInt(KEY_SIGN, 0)
        var unit = oldUnit
        var sign = oldSign
        val a = Math.abs(raw.toLong())
        if (a >= 20000L) {
            unit = 1
        } else if (unit == 0 && a in 100L..8000L && status == BatteryManager.BATTERY_STATUS_DISCHARGING) {
            unit = 2
        }
        val ma = if (unit == 2) a.toDouble() else a / 1000.0
        if (ma >= 100.0) {
            if (status == BatteryManager.BATTERY_STATUS_DISCHARGING) {
                sign = if (raw < 0) 1 else -1
            } else if (status == BatteryManager.BATTERY_STATUS_CHARGING && ma >= 500.0) {
                sign = if (raw > 0) 1 else -1
            }
        }
        if (unit != oldUnit || sign != oldSign) {
            p.edit().putInt(KEY_UNIT, unit).putInt(KEY_SIGN, sign).apply()
        }
    }

    /** Current in mA where positive means flowing INTO the battery. Null if unreadable. */
    fun chargeMa(context: Context, raw: Int?): Double? {
        if (raw == null || raw == NA) return null
        val p = prefs(context)
        val ma = if (p.getInt(KEY_UNIT, 0) == 2) raw.toDouble() else raw / 1000.0
        return if (p.getInt(KEY_SIGN, 0) == -1) -ma else ma
    }

    fun signKnown(context: Context): Boolean = prefs(context).getInt(KEY_SIGN, 0) != 0

    // Some phones compute the charge counter from the battery percentage (stored full capacity times
    // level), so it moves in exact step with the percentage and measures nothing. Returns the implied
    // full capacity in mAh when every saved reading lines up that way, otherwise null.
    fun counterTracksLevel(context: Context): Double? {
        val pts = loadSnapshots(context)
            .filter { it.level in 20..99 && it.counterUah > 0 }
            .map { it.counterUah / 1000.0 * 100.0 / it.level }
        if (pts.size < 5) return null
        val mean = pts.average()
        if (mean <= 0.0) return null
        val spread = (pts.maxOrNull()!! - pts.minOrNull()!!) / mean
        return if (spread < 0.004) mean else null
    }

    // ─────────────────────────────────────────────────────────────────────
    // Recording
    // ─────────────────────────────────────────────────────────────────────

    fun record(context: Context, intent: Intent?) {
        if (intent == null) return
        val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
        if (level < 0 || scale <= 0) return
        val pct = level * 100 / scale
        val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
        val plugged = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)
        val voltage = intent.getIntExtra(BatteryManager.EXTRA_VOLTAGE, -1).let { if (it > 0) it else NA }
        val temp = if (intent.hasExtra(BatteryManager.EXTRA_TEMPERATURE)) intent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) else NA

        val bm = context.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
        val counterRaw = BatteryDiagnostics.readProp(bm, BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER)
        val counter = if (counterRaw != null && counterRaw > 0) counterRaw else NA
        val cur = BatteryDiagnostics.readProp(bm, BatteryManager.BATTERY_PROPERTY_CURRENT_NOW) ?: NA
        if (cur != NA) calibrate(context, status, cur)

        val now = System.currentTimeMillis()
        val list = loadSnapshots(context)
        val last = list.lastOrNull()
        val worthKeeping = last == null ||
                now < last.t ||
                now - last.t >= 3L * 60L * 1000L ||
                Math.abs(pct - last.level) >= 2 ||
                status != last.status ||
                plugged != last.plugged
        if (!worthKeeping) return

        list.add(Snapshot(now, pct, status, plugged, counter, cur, voltage, temp))
        val cutoff = now - MAX_AGE_MS
        val pruned = list.filter { it.t >= cutoff }.takeLast(MAX_SNAPSHOTS)
        saveSnapshots(context, pruned)
    }

    // ─────────────────────────────────────────────────────────────────────
    // Baseline capacity: the first estimate PhoneCheck ever made on this phone.
    // Comparing later estimates to it shows wear even when the gauge's absolute scale is off.
    // A baseline from a single reading is replaced once, the first time a history fit exists.
    // ─────────────────────────────────────────────────────────────────────

    fun loadBaseline(context: Context): Baseline? {
        val p = prefs(context)
        val t = p.getLong(KEY_BASE_T, 0L)
        val v = p.getFloat(KEY_BASE_MAH, 0f)
        return if (t > 0L && v > 0f) Baseline(v.toDouble(), t, p.getBoolean(KEY_BASE_FIT, false)) else null
    }

    fun saveBaseline(context: Context, fullMah: Double, fromFit: Boolean) {
        val existing = loadBaseline(context)
        if (existing != null && !(fromFit && !existing.fromFit)) return
        prefs(context).edit()
            .putFloat(KEY_BASE_MAH, fullMah.toFloat())
            .putLong(KEY_BASE_T, if (existing != null) existing.t else System.currentTimeMillis())
            .putBoolean(KEY_BASE_FIT, fromFit)
            .apply()
    }

    // ─────────────────────────────────────────────────────────────────────
    // Saved test results (wired, wireless, stress)
    // ─────────────────────────────────────────────────────────────────────

    fun saveTest(context: Context, key: String, rec: TestRecord) {
        val p = prefs(context)
        val obj = try {
            JSONObject(p.getString(KEY_TESTS, "{}") ?: "{}")
        } catch (e: Exception) {
            JSONObject()
        }
        val safeValue = if (rec.value.isNaN() || rec.value.isInfinite()) 0.0 else rec.value
        obj.put(key, JSONObject().put("t", rec.t).put("f", rec.finding).put("v", safeValue).put("n", rec.note))
        p.edit().putString(KEY_TESTS, obj.toString()).apply()
    }

    fun saveReport(context: Context, key: String, rep: SavedReport) {
        val p = prefs(context)
        val obj = try {
            JSONObject(p.getString(KEY_REPORTS, "{}") ?: "{}")
        } catch (e: Exception) {
            JSONObject()
        }
        obj.put(
            key,
            JSONObject()
                .put("t", rep.t)
                .put("title", rep.title)
                .put("d", JSONArray(rep.details))
                .put("s", JSONArray(rep.steps))
        )
        p.edit().putString(KEY_REPORTS, obj.toString()).apply()
    }

    fun loadReport(context: Context, key: String): SavedReport? {
        val s = prefs(context).getString(KEY_REPORTS, null) ?: return null
        return try {
            val o = JSONObject(s).optJSONObject(key) ?: return null
            val d = o.optJSONArray("d") ?: JSONArray()
            val st = o.optJSONArray("s") ?: JSONArray()
            SavedReport(
                o.optLong("t"),
                o.optString("title"),
                (0 until d.length()).map { d.optString(it) },
                (0 until st.length()).map { st.optString(it) }
            )
        } catch (e: Exception) {
            null
        }
    }

    // ─────────────────────────────────────────────────────────────────────
    // Counter Check log: the last few valid Counter Check tests per charging path, pooled together
    // because each single test only sees a couple of counter steps and is noisy.
    // ─────────────────────────────────────────────────────────────────────

    const val COUNTER_LOG_KEEP = 5
    private const val COUNTER_LOG_MIN_IN_MAH = 60.0   // same minimum a single test needs (legacy records are re-checked)

    /** stepMah is the smallest counter step seen during the test (0 when unknown, for example tests saved by older versions). */
    data class CounterTest(val t: Long, val inMah: Double, val riseMah: Double, val levelFrom: Int, val levelTo: Int, val stepMah: Double = 0.0)

    /** All saved valid tests of one path, summed. ratio = counter rise / current in. */
    data class CounterPool(val path: String, val tests: Int, val inMah: Double, val riseMah: Double, val lastT: Long, val stepMah: Double = 0.0) {
        val ratio: Double get() = if (inMah > 0.0) riseMah / inMah else 0.0
    }

    private fun loadCounterLog(context: Context): JSONObject =
        try {
            JSONObject(prefs(context).getString(KEY_COUNTER_LOG, "{}") ?: "{}")
        } catch (e: Exception) {
            JSONObject()
        }

    fun addCounterTest(context: Context, path: String, test: CounterTest) {
        val log = loadCounterLog(context)
        val existing = log.optJSONArray(path) ?: JSONArray()
        val list = (0 until existing.length()).mapNotNull { existing.optJSONObject(it) }.toMutableList()
        list.add(
            JSONObject().put("t", test.t).put("in", test.inMah).put("rise", test.riseMah)
                .put("l0", test.levelFrom).put("l1", test.levelTo).put("step", test.stepMah)
        )
        val arr = JSONArray()
        list.takeLast(COUNTER_LOG_KEEP).forEach { arr.put(it) }
        log.put(path, arr)
        prefs(context).edit().putString(KEY_COUNTER_LOG, log.toString()).apply()
    }

    fun loadCounterTests(context: Context, path: String): List<CounterTest> {
        val arr = loadCounterLog(context).optJSONArray(path) ?: return emptyList()
        return (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }.map {
            CounterTest(it.optLong("t"), it.optDouble("in", 0.0), it.optDouble("rise", 0.0), it.optInt("l0", -1), it.optInt("l1", -1), it.optDouble("step", 0.0))
        }
    }

    /**
     * The pooled Counter Check for the path tested most recently, using up to the last 5 tests no older
     * than maxAgeMs. A single record saved by an older version is used as one test if it had a big enough sample.
     */
    fun counterPool(context: Context, maxAgeMs: Long): CounterPool? {
        val now = System.currentTimeMillis()
        var best: CounterPool? = null
        for (path in listOf("wired", "wireless")) {
            val fresh = loadCounterTests(context, path).filter { now - it.t <= maxAgeMs && it.inMah > 0.0 && it.riseMah > 0.0 }
            if (fresh.isEmpty()) continue
            // The pool only has a step size when every test in it recorded one (the largest, to stay on the cautious side)
            val step = if (fresh.all { it.stepMah > 0.0 }) fresh.maxOf { it.stepMah } else 0.0
            val pool = CounterPool(path, fresh.size, fresh.sumOf { it.inMah }, fresh.sumOf { it.riseMah }, fresh.maxOf { it.t }, step)
            if (best == null || pool.lastT > best.lastT) best = pool
        }
        if (best != null) return best
        // Legacy single record ("counter"): note reads "<in> mAh in, <rise> mAh counter"
        val legacy = loadTest(context, "counter") ?: return null
        if ((legacy.finding != "MATCH" && legacy.finding != "SCALE") || now - legacy.t > maxAgeMs) return null
        val m = Regex("([0-9.]+) mAh in, ([0-9.]+) mAh counter").find(legacy.note) ?: return null
        val inMah = m.groupValues[1].toDoubleOrNull() ?: return null
        val rise = m.groupValues[2].toDoubleOrNull() ?: return null
        if (inMah < COUNTER_LOG_MIN_IN_MAH || rise <= 0.0) return null
        return CounterPool("wired", 1, inMah, rise, legacy.t)
    }

    fun loadTest(context: Context, key: String): TestRecord? {
        val s = prefs(context).getString(KEY_TESTS, null) ?: return null
        return try {
            val o = JSONObject(s).optJSONObject(key) ?: return null
            TestRecord(o.optLong("t"), o.optString("f"), o.optDouble("v", 0.0), o.optString("n"))
        } catch (e: Exception) {
            null
        }
    }

    // ─────────────────────────────────────────────────────────────────────
    // Analysis
    // ─────────────────────────────────────────────────────────────────────

    fun summarize(context: Context): Summary {
        val now = System.currentTimeMillis()
        val snaps = loadSnapshots(context)
            .filter { now - it.t <= MAX_AGE_MS && it.t <= now + 60_000L }
            .sortedBy { it.t }

        // Capacity from the slope of charge counter versus level
        fun points(keep: (Snapshot) -> Boolean): List<Pair<Int, Double>> =
            snaps.filter { keep(it) && it.counterUah != NA && it.counterUah > 0 && it.level in 15..95 }
                .map { Pair(it.level, it.counterUah / 1000.0) }

        val discharging = points { it.plugged == 0 && it.status == BatteryManager.BATTERY_STATUS_DISCHARGING }
        val charging = points { it.status == BatteryManager.BATTERY_STATUS_CHARGING }
        val estimate = fit(discharging) ?: fit(charging)
        val best = if (discharging.size >= charging.size) discharging else charging
        val usablePoints = best.size
        val usableSpread = if (best.isEmpty()) 0 else best.maxOf { it.first } - best.minOf { it.first }

        // Idle drain stretches and abnormal drops
        val stretches = mutableListOf<Stretch>()
        var abnormal: FastDrop? = null
        for (k in 1 until snaps.size) {
            val a = snaps[k - 1]
            val b = snaps[k]
            val gapMs = b.t - a.t
            if (gapMs <= 0L) continue
            val unplugged = a.plugged == 0 && b.plugged == 0 &&
                    a.status != BatteryManager.BATTERY_STATUS_CHARGING &&
                    b.status != BatteryManager.BATTERY_STATUS_CHARGING
            if (!unplugged || b.level > a.level) continue

            if (gapMs >= 3L * HOUR_MS && gapMs <= 48L * HOUR_MS) {
                stretches.add(Stretch(a.t, b.t, a.level, b.level))
            }

            val minutes = gapMs / 60_000.0
            val drop = a.level - b.level
            if (minutes <= 60.0 && drop >= 5) {
                val rate = drop / (minutes / 60.0)
                if (rate >= 40.0) {
                    val candidate = FastDrop(a.level, b.level, minutes, drop >= 8 && minutes <= 5.0)
                    val current = abnormal
                    if (current == null ||
                        (candidate.extreme && !current.extreme) ||
                        (candidate.extreme == current.extreme && candidate.rate > current.rate)
                    ) {
                        abnormal = candidate
                    }
                }
            }
        }
        val quietest = stretches.minByOrNull { it.ratePerHour }

        val stress = loadTest(context, "stress")?.takeIf { now - it.t <= STRESS_MAX_AGE_MS }

        return Summary(
            snapshotCount = snaps.size,
            estimate = estimate,
            usablePoints = usablePoints,
            usableSpread = usableSpread,
            stretchCount = stretches.size,
            quietest = quietest,
            abnormalDrop = abnormal,
            stress = stress
        )
    }

    /** Least squares fit of mAh against level. The slope times 100 is the full capacity. */
    private fun fit(points: List<Pair<Int, Double>>): CapEstimate? {
        if (points.size < MIN_POINTS_FOR_FIT) return null
        val levels = points.map { it.first }
        val maxLevel = levels.maxOrNull() ?: return null
        val minLevel = levels.minOrNull() ?: return null
        val spread = maxLevel - minLevel
        if (spread < MIN_SPREAD_FOR_FIT || levels.toSet().size < 3) return null

        val n = points.size.toDouble()
        val mx = points.sumOf { it.first.toDouble() } / n
        val my = points.sumOf { it.second } / n
        var sxx = 0.0
        var sxy = 0.0
        var syy = 0.0
        for (p in points) {
            val dx = p.first - mx
            val dy = p.second - my
            sxx += dx * dx
            sxy += dx * dy
            syy += dy * dy
        }
        if (sxx == 0.0 || syy == 0.0) return null
        val slope = sxy / sxx
        val r2 = (sxy * sxy) / (sxx * syy)
        val full = slope * 100.0
        if (slope <= 0.0 || full < 800.0 || full > 20000.0 || r2 < 0.85) return null
        return CapEstimate(full, points.size, spread, r2)
    }
}
