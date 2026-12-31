package com.atul.stepnudge

import android.content.Intent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** When the watch speaks up during the day, and when it doesn't. */
@RunWith(RobolectricTestRunner::class)
class NudgeTest {
    private val watch = SimulatedWatch
    private val c get() = watch.app
    private val titles get() = watch.notifications.map { it.title }

    @Before fun setUp() {
        watch.reset()
        Health.register(c)
    }

    private fun start(behind: Int = 0, target: Long = 4_800) {
        watch.planBehindBy(behind, target)
        Nudger.evaluate(c)
    }

    @Test
    fun `sitting still nudges at 5, 10 and 15 minutes, once each`() {
        start()
        repeat(3) { watch.sitStillUntilAlarm(); watch.pass(1_000) }
        assertEquals(listOf("Walk 5 min", "Walk 10 min", "Walk 15 min"), titles)
        val text = watch.notifications[0].text!! // a second or two of drift is worth a step or two
        assertTrue(text, Regex("50[0-3] steps to catch up · 1,200 / 4,800").matches(text))
        assertEquals(3, watch.buzzes.size)
    }

    @Test
    fun `the first nudge comes when the walk reaches 5 minutes`() {
        start()
        val from = watch.now
        watch.sitStillUntilAlarm()
        watch.pass(1_000)
        val after = watch.buzzes.single().reachedWearerAt!! - from
        assertTrue("came after ${after / 60_000.0} min", after in 45 * 60_000L..45 * 60_000L + 5_000) // 450 steps behind, at 10 a minute
    }

    @Test
    fun `walking pushes the nudge back`() {
        start()
        val from = watch.now
        watch.walk(300)
        watch.pass(10 * 60_000)
        while (watch.notifications.isEmpty()) { watch.sitStillUntilAlarm(); watch.pass(1_000) }
        assertEquals(45 + 30L, (watch.buzzes.single().reachedWearerAt!! - from) / 60_000) // 300 steps buy 30 minutes
    }

    @Test
    fun `falling behind again after catching up nudges again`() {
        start()
        watch.sitStillUntilAlarm()
        watch.walk(700)
        watch.pass(6 * 60_000)
        while (watch.notifications.size < 2) { watch.sitStillUntilAlarm(); watch.pass(1_000) }
        assertEquals(listOf("Walk 5 min", "Walk 5 min"), titles)
    }

    @Test
    fun `an unreachable goal is said once`() {
        start(target = 60_000)
        watch.pass(1_000)
        watch.glance()
        assertEquals(1, titles.count { it == "Goal out of reach" })
        repeat(3) { Nudger.evaluate(c) }
        watch.glance()
        assertEquals(1, titles.count { it == "Goal out of reach" })
    }

    @Test
    fun `quiet after the plan ends, after midnight, and without a plan`() {
        start()
        watch.pass(6 * 3_600_000L + 60_000)
        watch.glance()
        val said = titles.size
        Nudger.evaluate(c)
        assertNull(watch.nextAlarmAt)
        watch.pass(6 * 3_600_000L)
        Nudger.evaluate(c)
        assertNull(watch.nextAlarmAt)
        watch.glance()
        assertEquals(said, titles.size)
    }

    @Test
    fun `clearing the plan cancels the alarm`() {
        start()
        assertTrue(watch.nextAlarmAt != null)
        Store.clearPlan(c)
        Nudger.evaluate(c)
        assertNull(watch.nextAlarmAt)
    }

    @Test
    fun `a reboot or update re-arms the alarm and the step updates`() {
        start()
        val at = watch.nextAlarmAt
        c.getSystemService(android.app.AlarmManager::class.java).cancelAll()
        watch.healthListener = null
        BootReceiver().onReceive(c, Intent(Intent.ACTION_BOOT_COMPLETED))
        assertEquals(at, watch.nextAlarmAt)
        assertEquals(StepListenerService::class.java, watch.healthListener)
    }

    @Test
    fun `Mute today on a nudge silences the rest of the day only`() {
        start()
        AlarmReceiver().onReceive(c, Intent(AlarmReceiver.ACTION_MUTE))
        watch.pass(2 * 3_600_000L)
        watch.glance()
        assertEquals(0, watch.notifications.size)
        watch.pass(12 * 3_600_000L)
        assertEquals(false, Store.nudgeState(c).muted)
    }

    @Test
    fun `reaching the target on an ordinary walk is announced within minutes, wrist down`() {
        watch.planBehindBy(0)
        watch.hasWalkedToday(4_500)
        Nudger.evaluate(c)
        watch.walk(299)
        watch.pass(6 * 60_000)
        assertEquals(emptyList<String>(), titles)
        val at = watch.walk(1)
        watch.pass(6 * 60_000)
        assertEquals(listOf("Goal reached"), titles)
        assertTrue(watch.buzzes.single().reachedWearerAt!! - at <= 5 * 60_000 + 1_000)
    }
}
