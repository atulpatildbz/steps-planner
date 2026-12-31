package com.atul.stepnudge

import android.app.NotificationManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class AlertBehaviorTest {
    private val watch = SimulatedWatch

    @Before fun setUp() = watch.reset()

    // The simulator itself: if these fail, the other results mean nothing.

    @Test
    fun `simulator - an alert sent once the watch may sleep waits for a wrist raise`() {
        watch.systemCall {}
        assertTrue(watch.asleep)
        watch.onAlert(SimulatedWatch.Alert("late", null, null, null))
        watch.pass(600_000)
        assertEquals(0, watch.notifications.size)
        watch.glance()
        assertEquals(1, watch.notifications.size)
    }

    @Test
    fun `simulator - taking a wake lock doesn't wake a sleeping watch`() {
        val lock = watch.app.getSystemService(android.os.PowerManager::class.java)
            .newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "test:lock")
        lock.acquire(60_000)
        assertTrue(watch.asleep)
    }

    @Test
    fun `simulator - the app's clock follows simulated time`() {
        Store.saveSteps(watch.app, 1)
        val before = Store.stepsAt(watch.app)
        watch.pass(3_600_000)
        Store.saveSteps(watch.app, 2)
        assertEquals(3_600_000, Store.stepsAt(watch.app) - before)
    }

    @Test
    fun `simulator - a sleeping watch gets steps only from a wake-up sensor`() {
        val sm = watch.app.getSystemService(SensorManager::class.java)
        val got = mutableMapOf(false to 0, true to 0)
        for (wakeUp in listOf(false, true)) {
            val l = object : SensorEventListener {
                override fun onSensorChanged(e: SensorEvent) { got[wakeUp] = got[wakeUp]!! + 1 }
                override fun onAccuracyChanged(s: Sensor?, a: Int) = Unit
            }
            sm.registerListener(l, sm.getDefaultSensor(Sensor.TYPE_STEP_COUNTER, wakeUp), 3, 30_000_000)
        }
        watch.walk(10) // six seconds: still in the batch
        assertEquals(mapOf(false to 0, true to 0), got)
        watch.pass(30_000)
        assertEquals(0, watch.cost.awakeMs)
        assertEquals("the current count, then ten steps", 11, got[true])
    }

    // Catch-up walks.

    @Test
    fun `the caught-up buzz is three long pulses that play from the background`() {
        watch.planBehindBy(100)
        watch.walk(watch.startCatchUp())
        watch.pass(5_000)
        val buzz = watch.buzzes.single()
        assertEquals(listOf(0L, 600L, 200L, 600L, 200L, 600L), buzz.pattern)
        assertTrue("usage was ${buzz.usage}", "ALARM" in buzz.usage!!) // others are dropped for background apps
    }

    @Test
    fun `a long rest halfway doesn't lose the walk`() {
        watch.planBehindBy(100)
        val need = watch.startCatchUp()
        watch.walk(need / 2)
        watch.pass(8 * 60_000)
        assertEquals(0, watch.buzzes.size)
        watch.walk(need - need / 2)
        watch.pass(3_000)
        assertEquals(1, watch.buzzes.size)
    }

    @Test
    fun `the watch may sleep again soon after the buzz`() {
        watch.planBehindBy(100)
        val need = watch.startCatchUp()
        watch.walk(need / 2)
        assertFalse("must stay awake to count", watch.asleep)
        watch.walk(need - need / 2)
        watch.pass(10_000)
        assertTrue("still draining the battery", watch.asleep)
    }

    @Test
    fun `the walk counts towards today's steps`() {
        watch.planBehindBy(100)
        val before = Store.todaySteps(watch.app)
        val need = watch.startCatchUp()
        watch.walk(need)
        watch.pass(3_000)
        assertEquals(before + need, Store.todaySteps(watch.app))
        assertFalse(watch.walking)
    }

    @Test
    fun `stopping early never says caught up`() {
        watch.planBehindBy(100)
        watch.startCatchUp()
        watch.walk(40)
        watch.tapStop()
        watch.walk(200)
        watch.glance()
        assertFalse(watch.walking)
        assertEquals(0, watch.buzzes.size + watch.notifications.size)
        assertTrue(watch.asleep)
    }

    @Test
    fun `a forgotten catch-up gives up and lets the watch sleep`() {
        watch.planBehindBy(100)
        watch.startCatchUp()
        watch.walk(10)
        watch.pass(16 * 60_000)
        assertTrue(watch.asleep)
        watch.glance()
        assertFalse(watch.walking)
        assertEquals(0, watch.buzzes.size)
    }

    @Test
    fun `Do Not Disturb shows the alert without the buzz`() {
        watch.app.getSystemService(NotificationManager::class.java)
            .setInterruptionFilter(NotificationManager.INTERRUPTION_FILTER_PRIORITY)
        watch.planBehindBy(100)
        watch.walk(watch.startCatchUp())
        watch.pass(5_000)
        assertEquals(listOf("Caught up!"), watch.notifications.map { it.title })
        assertEquals(0, watch.buzzes.size)
    }

    // The other alerts, which start from a system call rather than a walk.

    @Test
    fun `sitting still buzzes a walk nudge with the wrist down`() {
        watch.planBehindBy(0)
        Nudger.evaluate(watch.app)
        watch.sitStillUntilAlarm()
        watch.pass(2_000)
        assertEquals(listOf("Walk 5 min"), watch.notifications.map { it.title })
        assertEquals(1, watch.buzzes.size)
        watch.pass(10_000)
        assertTrue(watch.asleep)
    }

    @Test
    fun `muted for today stays quiet`() {
        watch.planBehindBy(0)
        Store.setMuted(watch.app, true)
        Nudger.evaluate(watch.app)
        watch.sitStillUntilAlarm()
        watch.glance()
        assertEquals(0, watch.buzzes.size + watch.notifications.size)
    }

    @Test
    fun `reaching the day's target buzzes when the step batch arrives, once`() {
        watch.planBehindBy(0)
        Health.register(watch.app)
        fun batch(steps: Long) = watch.systemCall { watch.sendHealthBatch(steps) }
        batch(4_799)
        watch.pass(2_000)
        assertEquals(0, watch.buzzes.size)
        batch(4_800)
        watch.pass(2_000)
        assertEquals(listOf("Goal reached"), watch.notifications.map { it.title })
        assertEquals(1, watch.buzzes.size)
        watch.pass(60_000)
        batch(4_900)
        watch.glance()
        assertEquals(1, watch.buzzes.size)
    }
}
