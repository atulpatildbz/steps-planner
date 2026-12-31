package com.atul.stepnudge

import android.content.Context
import android.content.SharedPreferences
import android.os.SystemClock
import android.provider.Settings
import java.time.Instant
import java.time.ZoneId

/** Today's plan. The ideal line runs from (anchorTime, anchorSteps) to (endTime, target) and never moves. */
data class Plan(
    val anchorTime: Long,
    val anchorSteps: Long,
    val target: Long,
    val endTime: Long,
    val pace: Int, // steps per minute of walking
)

/** Defaults remembered for tomorrow's setup screen. */
data class Defaults(val target: Long, val endMinuteOfDay: Int, val pace: Int)

/** Per-day nudge bookkeeping, so each threshold only buzzes once. */
data class NudgeState(
    val lastLevel: Int,
    val muted: Boolean,
    val goalSent: Boolean,
    val unreachableSent: Boolean,
)

/**
 * Everything lives in SharedPreferences, keyed to today's date so it all resets at midnight.
 * Health Services and the step sensor call in on different threads, so saving steps takes turns.
 */
object Store {
    private fun prefs(c: Context) = c.getSharedPreferences("nudge", Context.MODE_PRIVATE)

    /** Calls [block] whenever anything is saved (e.g. a new step batch); returns the unsubscribe. */
    fun onChange(c: Context, block: () -> Unit): () -> Unit {
        val l = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> block() }
        prefs(c).registerOnSharedPreferenceChangeListener(l)
        return { prefs(c).unregisterOnSharedPreferenceChangeListener(l) }
    }

    private fun localNow() = Instant.ofEpochMilli(System.currentTimeMillis()).atZone(ZoneId.systemDefault())
    fun today() = localNow().toLocalDate().toString()

    /** Today's count is whatever the latest reading says; a reading can correct an earlier one downwards. */
    @Synchronized fun saveSteps(c: Context, steps: Long) = prefs(c).edit().putSteps(c, steps).apply()

    /** Counts a finished walk straight away, unless Health Services already reported more. */
    @Synchronized fun countWalk(c: Context, steps: Long) = saveSteps(c, maxOf(steps, todaySteps(c)))

    private fun SharedPreferences.Editor.putSteps(c: Context, steps: Long) = this
        .putLong("steps", steps)
        .putLong("stepsAt", System.currentTimeMillis())
        .putString("stepsDate", today())
        .putString("log", appendLog(log(c), localNow().toLocalTime().toSecondOfDay() / 60, steps))

    /** A Health Services total, as of [end] (ms since boot). */
    private class Batch(val steps: Long, val end: Long)

    /**
     * A batch from Health Services: the same count the watch face shows, as of [endMs] (ms since boot).
     * Batches arrive late, so one can land after midnight still carrying yesterday's total; we drop those,
     * and any batch older than one we already have.
     */
    @Synchronized fun saveBatch(c: Context, steps: Long, endMs: Long) {
        val p = prefs(c)
        val day = Instant.ofEpochMilli(bootedAt() + endMs).atZone(ZoneId.systemDefault()).toLocalDate().toString()
        if (day != today()) return
        if (endMs < (batchThisBoot(c)?.end ?: 0)) return
        val e = p.edit()
            .putLong("batchSteps", steps)
            .putLong("batchEnd", endMs)
            .putLong("batchBoot", bootedAt())
            .putString("batchDate", today())
        // The sensor may have been read just before this batch landed; see if they now line up.
        val synced = p.getLong("counterBoot", 0).sameBoot() && e.sync(
            c, p.getLong("counter", 0), p.getLong("counterAt", 0), p.getLong("counterReadAt", 0), Batch(steps, endMs), steps,
        )
        if (!synced) e.putSteps(c, steps)
        e.apply()
    }

    /** Today's latest Health Services count, or null if none has arrived since midnight. */
    private fun batchToday(c: Context): Long? =
        prefs(c).takeIf { it.getString("batchDate", null) == today() }?.getLong("batchSteps", 0)

    /** The same, but only if its timing can be compared with the counter's. */
    private fun batchThisBoot(c: Context): Batch? = prefs(c)
        .takeIf { it.getString("batchDate", null) == today() && it.getLong("batchBoot", 0).sameBoot() }
        ?.let { Batch(it.getLong("batchSteps", 0), it.getLong("batchEnd", 0)) }

    /**
     * Health Services hands steps over in batches, so its count can lag the watch face by minutes.
     * The raw step counter (steps since boot) is always live. Its last step was at [counterAt] and none
     * came before we read it at [readAt] (both ms since boot), so a batch ending in that window counts
     * exactly the same steps: we pair the two, and between batches add the counter's steps since then.
     */
    @Synchronized fun syncCounter(c: Context, counter: Long, counterAt: Long, readAt: Long = SystemClock.elapsedRealtime()) {
        val e = prefs(c).edit()
            .putLong("counter", counter)
            .putLong("counterAt", counterAt)
            .putLong("counterReadAt", readAt)
            .putLong("counterBoot", bootedAt())
        e.sync(c, counter, counterAt, readAt, batchThisBoot(c), batchToday(c))
        e.apply()
    }

    /** Returns whether it could tell today's count. */
    private fun SharedPreferences.Editor.sync(
        c: Context, counter: Long, counterAt: Long, readAt: Long, batch: Batch?, batchToday: Long?,
    ): Boolean {
        if (batch != null && batch.end in (counterAt - 1_000)..(readAt + 1_000)) {
            putLong("pairedSteps", batch.steps)
            putLong("pairedCounter", counter)
            putInt("pairedBootCount", bootCount(c))
            putString("pairedDate", today())
            putSteps(c, batch.steps) // marks the count as just checked
            return true
        }
        val p = prefs(c)
        val pairedCounter = p.getLong("pairedCounter", -1)
        // The counter restarts from zero on reboot, so a pairing only holds within one boot.
        // Earlier versions didn't save which, so trust a pairing from just before the update.
        if (p.getString("pairedDate", null) != today() || p.getInt("pairedBootCount", bootCount(c)) != bootCount(c) || pairedCounter !in 0..counter) return false
        // Never below Health Services' own count, in case the counter reading is older than its batch.
        putSteps(c, maxOf(p.getLong("pairedSteps", 0) + counter - pairedCounter, batchToday ?: 0))
        return true
    }

    private fun bootCount(c: Context) = Settings.Global.getInt(c.contentResolver, Settings.Global.BOOT_COUNT, 0)

    private fun bootedAt() = System.currentTimeMillis() - SystemClock.elapsedRealtime()

    // Boot time wobbles by a few ms between readings, hence the tolerance.
    private fun Long.sameBoot() = kotlin.math.abs(this - bootedAt()) < 5_000

    /**
     * Today's step count over time, as "minute:steps;…", so a plan can start in the past.
     * Steps only change while walking, so the last entry before a time is the count at that time,
     * and one entry a minute is all it takes.
     */
    private fun log(c: Context): String =
        if (hasStepsToday(c)) prefs(c).getString("log", "")!! else ""

    private fun appendLog(log: String, minute: Int, steps: Long): String {
        val last = log.substringAfterLast(';')
        if (last.substringAfter(':').toLongOrNull() == steps) return log
        val before = if (last.startsWith("$minute:")) log.dropLast(last.length).removeSuffix(";") else log
        return if (before.isEmpty()) "$minute:$steps" else "$before;$minute:$steps"
    }

    /** Steps as of [minuteOfDay] today, or 0 if nothing was logged by then. */
    fun stepsAtMinute(c: Context, minuteOfDay: Int): Long =
        log(c).split(';').filter { it.isNotEmpty() }
            .map { it.substringBefore(':').toInt() to it.substringAfter(':').toLong() }
            .lastOrNull { it.first <= minuteOfDay }?.second ?: 0

    /** Daily steps from Health Services; 0 if nothing has arrived since midnight. */
    fun todaySteps(c: Context): Long =
        if (hasStepsToday(c)) prefs(c).getLong("steps", 0) else 0

    fun stepsAt(c: Context): Long = prefs(c).getLong("stepsAt", 0)

    fun hasStepsToday(c: Context) = prefs(c).getString("stepsDate", null) == today()

    fun plan(c: Context): Plan? {
        val p = prefs(c)
        if (p.getString("planDate", null) != today()) return null
        return Plan(
            anchorTime = p.getLong("anchorTime", 0),
            anchorSteps = p.getLong("anchorSteps", 0),
            target = p.getLong("target", 0),
            endTime = p.getLong("endTime", 0),
            pace = p.getInt("pace", 100),
        )
    }

    fun startPlan(c: Context, plan: Plan, endMinuteOfDay: Int) = prefs(c).edit()
        .putString("planDate", today())
        .putLong("anchorTime", plan.anchorTime)
        .putLong("anchorSteps", plan.anchorSteps)
        .putLong("target", plan.target)
        .putLong("endTime", plan.endTime)
        .putInt("pace", plan.pace)
        .putInt("defaultEndMinute", endMinuteOfDay)
        .putInt("lastLevel", 0)
        .putBoolean("goalSent", false)
        .putBoolean("unreachableSent", false)
        .apply()

    fun clearPlan(c: Context) = prefs(c).edit().remove("planDate").apply()

    fun defaults(c: Context) = Defaults(
        target = prefs(c).getLong("target", 10_000),
        endMinuteOfDay = prefs(c).getInt("defaultEndMinute", 18 * 60),
        pace = prefs(c).getInt("pace", 100),
    )

    fun nudgeState(c: Context): NudgeState {
        val p = prefs(c)
        return NudgeState(
            lastLevel = p.getInt("lastLevel", 0),
            muted = p.getString("mutedDate", null) == today(),
            goalSent = p.getBoolean("goalSent", false),
            unreachableSent = p.getBoolean("unreachableSent", false),
        )
    }

    fun saveNudgeState(c: Context, s: NudgeState) {
        if (s == nudgeState(c)) return
        prefs(c).edit()
            .putInt("lastLevel", s.lastLevel)
            .putBoolean("goalSent", s.goalSent)
            .putBoolean("unreachableSent", s.unreachableSent)
            .apply()
    }

    /** Muting lasts for the rest of today only. */
    fun setMuted(c: Context, muted: Boolean) =
        prefs(c).edit().putString("mutedDate", if (muted) today() else null).apply()
}
