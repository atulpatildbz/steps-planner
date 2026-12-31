package com.atul.stepnudge

import android.os.SystemClock
import android.provider.Settings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Today's count: Health Services' total, kept live with the raw step counter, never carried past midnight. */
@RunWith(RobolectricTestRunner::class)
class StoreTest {
    private val watch = SimulatedWatch
    private val c get() = watch.app
    private val today get() = Store.todaySteps(c)
    private val hour = 3_600_000L

    @Before fun setUp() = watch.reset()

    @Test
    fun `nothing until the first reading`() {
        assertFalse(Store.hasStepsToday(c))
        assertEquals(0, today)
        Store.syncCounter(c, 5_000, watch.now) // the raw counter alone says nothing about today
        assertFalse(Store.hasStepsToday(c))
    }

    @Test
    fun `the counter carries the count between batches`() {
        Store.saveBatch(c, 1_000, watch.now)
        Store.syncCounter(c, 5_000, watch.now)
        watch.pass(60_000)
        Store.syncCounter(c, 5_090, watch.now)
        assertEquals(1_090, today)
    }

    @Test
    fun `a batch that lands after the counter was read still pairs with it`() {
        Store.syncCounter(c, 5_000, watch.now)
        watch.pass(500)
        Store.saveBatch(c, 1_000, watch.now)
        watch.pass(60_000)
        Store.syncCounter(c, 5_050, watch.now)
        assertEquals(1_050, today)
    }

    @Test
    fun `a batch may correct the count downwards`() {
        Store.saveBatch(c, 1_000, watch.now)
        watch.pass(60_000)
        Store.saveBatch(c, 950, watch.now)
        assertEquals(950, today)
    }

    @Test
    fun `an older batch arriving late is ignored`() {
        Store.saveBatch(c, 1_000, watch.now)
        Store.saveBatch(c, 700, watch.now - 60_000)
        assertEquals(1_000, today)
    }

    @Test
    fun `an old counter reading never lowers the count below the batch`() {
        Store.saveBatch(c, 1_000, watch.now)
        Store.syncCounter(c, 5_000, watch.now)
        watch.pass(5 * 60_000)
        Store.saveBatch(c, 1_400, watch.now)
        Store.syncCounter(c, 5_100, watch.now - 60_000, watch.now - 50_000)
        assertEquals(1_400, today)
    }

    @Test
    fun `a counter that went backwards is not trusted`() {
        Store.saveBatch(c, 1_000, watch.now)
        Store.syncCounter(c, 5_000, watch.now)
        watch.pass(60_000)
        Store.syncCounter(c, 12, watch.now) // rebooted
        assertEquals(1_000, today)
    }

    @Test
    fun `after a reboot the old pairing is dropped even once the counter has overtaken it`() {
        Store.saveBatch(c, 1_000, watch.now)
        Store.syncCounter(c, 200, watch.now)
        Settings.Global.putInt(c.contentResolver, Settings.Global.BOOT_COUNT, 7) // rebooted
        watch.pass(60_000)
        Store.syncCounter(c, 300, watch.now) // 300 steps since the reboot, not 100 since the pairing
        assertEquals(1_000, today)
    }

    @Test
    @Config(shadows = [BootedAnHourLater::class])
    fun `updating the app keeps the day's pairing`() {
        Store.saveBatch(c, 1_000, watch.now)
        Store.syncCounter(c, 5_000, watch.now)
        // Earlier versions didn't note which boot a pairing belongs to.
        c.getSharedPreferences("nudge", 0).edit().remove("pairedBootCount").apply()
        watch.pass(3 * 60_000)
        Store.syncCounter(c, 5_050, watch.now)
        assertEquals(1_050, today)
    }

    @Test
    @Config(shadows = [BootedAnHourLater::class])
    fun `setting the clock doesn't drop the pairing`() {
        Store.saveBatch(c, 1_000, SystemClock.elapsedRealtime())
        Store.syncCounter(c, 5_000, SystemClock.elapsedRealtime())
        BootedAnHourLater.bootedAt += 10_000 // the clock jumps, time since boot doesn't
        watch.pass(10_000 + 60_000)
        Store.syncCounter(c, 5_050, SystemClock.elapsedRealtime())
        assertEquals(1_050, today)
    }

    @Test
    fun `a finished walk never overwrites a newer, higher count`() {
        Store.saveBatch(c, 1_250, watch.now)
        Store.countWalk(c, 1_200)
        assertEquals(1_250, today)
        Store.countWalk(c, 1_300)
        assertEquals(1_300, today)
    }

    /** Health Services and the step sensor report on different threads. */
    @Test
    fun `whoever saves steps waits for whoever is already at it`() {
        val saves = listOf(
            { Store.saveBatch(c, 1_000, watch.now) }, { Store.syncCounter(c, 5_000, watch.now) }, { Store.countWalk(c, 1_000) },
        )
        for ((i, save) in saves.withIndex()) {
            val other = Thread(save)
            synchronized(Store) {
                other.start()
                other.join(200)
                assertTrue("save $i didn't wait", other.isAlive)
            }
            other.join()
        }
    }

    @Test
    fun `the log stays small on a long walk`() {
        for (i in 1..1_000) { Store.saveSteps(c, i.toLong()); watch.pass(600) }
        assertEquals(100, Store.stepsAtMinute(c, 12 * 60))
        assertEquals(1_000, Store.stepsAtMinute(c, 12 * 60 + 10))
        val log = c.getSharedPreferences("nudge", 0).getString("log", "")!!
        assertTrue("${log.length} characters", log.length < 120)
    }

    @Test
    fun `midnight clears the count, the plan and the mute, but not the defaults`() {
        watch.planBehindBy(100)
        Store.setMuted(c, true)
        Store.saveBatch(c, 9_000, watch.now)
        Store.syncCounter(c, 5_000, watch.now)
        watch.pass(12 * hour + 60_000)
        assertFalse(Store.hasStepsToday(c))
        assertEquals(0, today)
        assertNull(Store.plan(c))
        assertFalse(Store.nudgeState(c).muted)
        assertEquals(Defaults(4_800, 18 * 60, 100), Store.defaults(c))
    }

    @Test
    fun `yesterday's batch and pairing don't leak past midnight`() {
        Store.saveBatch(c, 9_000, watch.now)
        Store.syncCounter(c, 5_000, watch.now)
        watch.pass(12 * hour + 60_000)
        Store.saveBatch(c, 9_100, watch.now - 120_000) // ended before midnight
        Store.syncCounter(c, 5_100, watch.now)
        assertEquals(0, today)
        Store.saveBatch(c, 30, watch.now)
        assertEquals(30, today)
    }

    @Test
    fun `the log answers what the count was earlier`() {
        Store.saveSteps(c, 100) // 12:00
        watch.pass(hour)
        Store.saveSteps(c, 700) // 13:00
        watch.pass(hour)
        Store.saveSteps(c, 700)
        assertEquals(0, Store.stepsAtMinute(c, 11 * 60))
        assertEquals(100, Store.stepsAtMinute(c, 12 * 60 + 59))
        assertEquals(700, Store.stepsAtMinute(c, 13 * 60))
        assertEquals(700, Store.stepsAtMinute(c, 23 * 60))
    }

    @Test
    fun `a check that finds no new steps still counts as just checked`() {
        Store.saveSteps(c, 100)
        watch.pass(hour)
        Store.saveSteps(c, 100)
        assertEquals(watch.now, Store.stepsAt(c)) // the simulated watch booted at time zero
    }

    @Test
    fun `listeners hear about new steps until they leave`() {
        var heard = 0
        val leave = Store.onChange(c) { heard++ }
        Store.saveSteps(c, 100)
        assertTrue(heard > 0)
        val before = heard
        leave()
        Store.saveSteps(c, 200)
        assertEquals(before, heard)
    }
}
