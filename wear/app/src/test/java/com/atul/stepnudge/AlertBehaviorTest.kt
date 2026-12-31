package com.atul.stepnudge

import android.app.NotificationManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Looper
import android.os.SystemClock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import java.time.Duration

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
    fun `another app's old reading doesn't finish the walk early`() {
        watch.planBehindBy(300)
        watch.staleReading = 90
        val need = watch.startCatchUp()
        watch.pass(2_000)
        assertEquals(0, CatchUp.state.value!!.walked)
        watch.walk(need - 1)
        watch.pass(3_000)
        assertEquals(0, watch.buzzes.size)
        watch.walk(1)
        watch.pass(3_000)
        assertEquals(1, watch.buzzes.size)
    }

    @Test
    fun `steps reported in a burst after a rest still finish on time`() {
        for (left in 21..130 step 7) {
            watch.reset()
            watch.planBehindBy(400)
            val need = watch.startCatchUp()
            watch.walk(need - left)
            watch.pass(60_000)
            watch.burst(20)
            val at = watch.walk(left - 20, perMinute = 200)
            watch.pass(5_000)
            assertTrue("with $left left", watch.buzzes.single().reachedWearerAt!! - at <= SimulatedWatch.PROMPT_MS)
        }
    }

    @Test
    fun `a sprint from any point still finishes on time`() {
        for (slow in 0..900 step 60) {
            watch.reset()
            watch.planBehindBy(1_000)
            val need = watch.startCatchUp()
            watch.walk(slow, perMinute = 70)
            val at = watch.walk(need - slow, perMinute = 240)
            watch.pass(5_000)
            assertTrue("sprinting after $slow", watch.buzzes.single().reachedWearerAt!! - at <= SimulatedWatch.PROMPT_MS)
        }
    }

    @Test
    fun `stopping counts the steps the sensor was still holding`() {
        watch.planBehindBy(1_000)
        val before = Store.todaySteps(watch.app)
        watch.startCatchUp()
        watch.walk(200)
        watch.tapStop()
        watch.pass(1_000)
        assertFalse(watch.walking)
        assertEquals(before + 200, Store.todaySteps(watch.app))
    }

    @Test
    fun `stopping counts every step even if the sensor repeats an old count first`() {
        watch.planBehindBy(1_000)
        val before = Store.todaySteps(watch.app)
        watch.startCatchUp()
        watch.walk(200)
        watch.staleReading = 90
        watch.raiseWrist()
        watch.pass(100)
        watch.tapStop()
        watch.pass(2_000)
        assertEquals(before + 200, Store.todaySteps(watch.app))
    }

    @Test
    fun `no caught-up buzz after tapping Stop`() {
        watch.planBehindBy(100)
        val need = watch.startCatchUp()
        watch.walk(need - 1)
        watch.tapStop()
        watch.burst(5)
        watch.pass(5_000)
        assertFalse(watch.walking)
        assertEquals(0, watch.buzzes.size + watch.notifications.size)
    }

    @Test
    fun `twenty steps reported all at once buzz on time`() {
        watch.planBehindBy(20)
        val need = watch.startCatchUp()
        watch.pass(60_000)
        watch.burst(need)
        watch.pass(SimulatedWatch.PROMPT_MS)
        assertEquals(1, watch.buzzes.size)
    }

    @Test
    fun `no step is lost between two looks at the sensor`() {
        watch.countsOnlyWhileOn = true
        watch.planBehindBy(1_000)
        watch.walk(watch.startCatchUp())
        watch.pass(SimulatedWatch.PROMPT_MS)
        assertEquals(1, watch.buzzes.size)
    }

    @Test
    fun `a refused sensor request doesn't lose the buzz`() {
        for (refusals in listOf(1, 3)) {
            watch.reset()
            watch.planBehindBy(300)
            val need = watch.startCatchUp()
            watch.refuseSensor = refusals
            watch.walk(need)
            watch.pass(SimulatedWatch.PROMPT_MS)
            assertEquals("$refusals refused", 1, watch.buzzes.size)
            watch.pass(10_000)
            assertTrue(watch.asleep)
        }
    }

    @Test
    fun `a request refused during a glance doesn't delay the buzz`() {
        for (left in 60..240 step 4) for (pace in listOf(120, 180)) {
            watch.reset()
            watch.planBehindBy(300)
            val need = watch.startCatchUp()
            watch.walk(need - left)
            watch.refuseSensor = 1
            watch.raiseWrist()
            watch.pass(500)
            watch.lowerWrist()
            // Timers stand still while a real watch sleeps, so a retry left behind would block the next request.
            assertEquals("retry left behind", Duration.ZERO, shadowOf(Looper.getMainLooper()).nextScheduledTaskTime)
            val at = watch.walk(left, perMinute = pace)
            watch.pass(20_000)
            val delay = watch.buzzes.single().reachedWearerAt!! - at
            assertTrue("with $left left at $pace a minute: $delay ms", delay <= SimulatedWatch.PROMPT_MS)
        }
    }

    @Test
    fun `the last step still buzzes while requests are being refused`() {
        watch.planBehindBy(100)
        val need = watch.startCatchUp()
        watch.raiseWrist()
        watch.walk(need - 1)
        watch.pass(3_000)
        watch.refuseSensor = 10
        watch.lowerWrist()
        val at = watch.walk(1)
        watch.pass(10_000)
        assertTrue(watch.buzzes.single().reachedWearerAt!! - at <= SimulatedWatch.PROMPT_MS)
    }

    @Test
    fun `stopping while requests are being refused still counts the steps`() {
        watch.planBehindBy(1_000)
        val before = Store.todaySteps(watch.app)
        watch.startCatchUp()
        watch.walk(200)
        watch.refuseSensor = 10
        watch.tapStop()
        watch.pass(2_000)
        assertEquals(before + 200, Store.todaySteps(watch.app))
    }

    @Test
    fun `without a wake-up sensor it still buzzes, and still gives up when the alarm is late`() {
        watch.withoutWakeUpSensor()
        watch.planBehindBy(100)
        watch.walk(watch.startCatchUp())
        watch.pass(SimulatedWatch.PROMPT_MS)
        assertEquals(1, watch.buzzes.size)

        watch.planBehindBy(100)
        watch.startCatchUp()
        watch.alarmsLateBy = 5 * 60_000
        watch.pass(25 * 60_000)
        assertFalse(watch.walking)
        assertEquals(0, watch.sensorsInUse)
        assertTrue(watch.asleep)
    }

    @Test
    fun `stopping is instant once the walk is on screen`() {
        watch.planBehindBy(1_000)
        watch.startCatchUp()
        watch.walk(200)
        watch.raiseWrist()
        watch.pass(1_000)
        watch.tapStop()
        assertFalse(watch.walking)
    }

    @Test
    fun `a catch-up forgotten on the nightstand still ends`() {
        watch.planBehindBy(100)
        watch.startCatchUp()
        watch.walk(10)
        watch.dozing = true
        watch.pass(20 * 60_000)
        assertFalse(watch.walking)
        assertEquals(0, watch.sensorsInUse)
    }

    @Test
    fun `a whole day's steps in one go still finishes on time`() {
        watch.planBehindBy(12_000, target = 100_000)
        val need = watch.startCatchUp()
        assertTrue("asked for $need", need > 11_900)
        watch.walk(need - 1, 120) { if (it % 1_000 == 0) assertTrue("awake after $it", watch.asleep) }
        assertEquals("early buzzes", 0, watch.buzzes.size)
        val reachedAt = watch.walk(1, 120)
        watch.walk(200, 120)
        val delay = watch.buzzes.single().reachedWearerAt!! - reachedAt
        assertTrue("buzz came $delay ms after the goal", delay in 0..SimulatedWatch.PROMPT_MS)
    }

    @Test
    fun `a catch-up across midnight doesn't carry yesterday's steps over`() {
        watch.reset(hour = 23)
        watch.planBehindBy(3_000)
        watch.pass(50 * 60_000)
        val need = watch.startCatchUp()
        watch.walk(need / 2)
        watch.pass(12 * 60_000)
        watch.newDay()
        watch.tapStop()
        watch.pass(1_000)
        assertFalse(watch.walking)
        assertEquals(0, Store.todaySteps(watch.app))
    }

    @Test
    fun `a walk the system ends doesn't block the next one`() {
        watch.planBehindBy(500)
        watch.startCatchUp()
        watch.walk(50)
        watch.killCatchUpService()
        assertFalse(watch.walking)
        assertEquals(0, watch.sensorsInUse)
        assertTrue(watch.startCatchUp() > 0)
    }

    @Test
    fun `resting mid-walk costs next to nothing`() {
        watch.planBehindBy(1_000)
        watch.startCatchUp()
        watch.walk(500)
        watch.pass(60_000)
        watch.resetCost()
        watch.pass(15 * 60_000)
        assertTrue("${watch.cost}", watch.cost.wakeUps <= 2)
    }

    @Test
    fun `giving up still counts the steps that were walked`() {
        watch.planBehindBy(1_000)
        val before = Store.todaySteps(watch.app)
        watch.startCatchUp()
        watch.walk(200)
        watch.pass(31 * 60_000)
        watch.pass(2_000)
        assertFalse(watch.walking)
        assertEquals(before + 200, Store.todaySteps(watch.app))
        assertTrue(watch.asleep)
    }

    @Test
    fun `giving up counts even steps the sensor was still holding`() {
        watch.planBehindBy(100)
        val before = Store.todaySteps(watch.app)
        watch.startCatchUp()
        watch.pass(15 * 60_000 - 8_000L)
        watch.walk(10) // six seconds, two before the time runs out
        watch.pass(5_000)
        assertFalse(watch.walking)
        assertEquals(before + 10, Store.todaySteps(watch.app))
    }

    @Test
    fun `giving up counts a last-second dash too`() {
        watch.planBehindBy(100)
        val before = Store.todaySteps(watch.app)
        watch.startCatchUp()
        watch.pass(15 * 60_000 - 2_000L)
        watch.burst(50) // far enough to make it ask the sensor again, just as it's wrapping up
        watch.pass(3_500) // two seconds to the deadline, one to wrap up
        assertFalse(watch.walking)
        assertEquals(before + 50, Store.todaySteps(watch.app))
        assertEquals(0, watch.sensorsInUse)
    }

    @Test
    fun `the watch sleeps through the walk and again after the buzz`() {
        watch.planBehindBy(1_000)
        val need = watch.startCatchUp()
        watch.walk(need / 2)
        assertTrue("awake mid-walk", watch.asleep)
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
    fun `a forgotten catch-up gives up by itself and lets the watch sleep`() {
        watch.planBehindBy(100)
        watch.startCatchUp()
        watch.walk(10)
        watch.pass(16 * 60_000)
        assertTrue(watch.asleep)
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

    /** The step sensor may first repeat an old count, so an alarm has to hear from Health Services too. */
    private fun noNudgeWhileWalking(stale: Int, paired: Boolean) {
        Health.register(watch.app)
        watch.planBehindBy(0)
        watch.sendHealthBatch()
        if (paired) Store.syncCounter(watch.app, 5_000, watch.now)
        Nudger.evaluate(watch.app)
        watch.pass(watch.nextAlarmAt!! - watch.now - 4 * 60_000)
        watch.walk(390)
        // Read once along the way, before Health Services sent those steps.
        if (!paired) Store.syncCounter(watch.app, 5_390, watch.now - 5_000)
        watch.staleReading = stale
        watch.sitStillUntilAlarm()
        watch.pass(5_000)
        assertEquals(emptyList<String>(), watch.notifications.map { it.title })
    }

    @Test fun `no nudge while walking`() = noNudgeWhileWalking(stale = 0, paired = true)
    @Test fun `no nudge while walking, old reading first`() = noNudgeWhileWalking(stale = 390, paired = true)
    @Test fun `no nudge while walking, count unknown`() = noNudgeWhileWalking(stale = 0, paired = false)

    @Test
    fun `muting just as a nudge is due doesn't buzz`() {
        watch.planBehindBy(0)
        Nudger.evaluate(watch.app)
        SystemClock.setCurrentTimeMillis(watch.now + 60 * 60_000) // the alarm is just about to run
        watch.raiseWrist()
        Nudger.setMuted(watch.app, true)
        watch.pass(5_000)
        assertEquals(0, watch.buzzes.size + watch.notifications.size)
    }

    @Test
    fun `muted for today stays quiet`() {
        watch.planBehindBy(0)
        Nudger.evaluate(watch.app)
        Nudger.setMuted(watch.app, true)
        watch.resetCost()
        watch.pass(2 * 3_600_000L)
        assertEquals("woke up for nothing", 0, watch.cost.wakeUps)
        watch.glance()
        assertEquals(0, watch.buzzes.size + watch.notifications.size)
    }

    @Test
    fun `unmuting picks up from here instead of replaying what was missed`() {
        watch.planBehindBy(0)
        Nudger.evaluate(watch.app)
        Nudger.setMuted(watch.app, true)
        watch.pass(100 * 60_000) // past the 5 and 10 minute marks
        Nudger.setMuted(watch.app, false)
        watch.glance()
        assertEquals(0, watch.notifications.size)
        watch.sitStillUntilAlarm()
        watch.pass(2_000)
        assertEquals(listOf("Walk 15 min"), watch.notifications.map { it.title })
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
