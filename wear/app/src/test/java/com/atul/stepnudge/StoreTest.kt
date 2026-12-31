package com.atul.stepnudge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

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
