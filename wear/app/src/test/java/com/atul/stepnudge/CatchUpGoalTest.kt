package com.atul.stepnudge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner

/** Whatever the walk looks like, the watch buzzes when it's done, without you having to look. */
@RunWith(ParameterizedRobolectricTestRunner::class)
class CatchUpGoalTest(private val goal: Int, private val pace: Int, private val glanceEvery: Int, private val answersAtOnce: Boolean) {
    private val watch = SimulatedWatch

    @Before fun setUp() { watch.reset(); watch.answersAtOnce = answersAtOnce }

    @Test
    fun `buzzes once, as the goal is reached, with the wrist down`() {
        watch.planBehindBy(goal)
        val need = watch.startCatchUp()
        assertTrue("asked for $need", need in goal - 2..goal + 2)

        watch.walk(need - 1, pace) { if (glanceEvery > 0 && it % glanceEvery == 0) watch.glance() }
        watch.pass(5_000)
        assertEquals("alerts before the goal", 0, watch.buzzes.size + watch.notifications.size)

        val reachedAt = watch.walk(1, pace)
        watch.walk(200, pace) // walks on without looking

        assertEquals("buzzes", 1, watch.buzzes.size)
        assertEquals(listOf("Caught up!"), watch.notifications.map { it.title })
        val delay = watch.buzzes.single().reachedWearerAt!! - reachedAt
        assertTrue("buzz came $delay ms after the goal", delay in 0..SimulatedWatch.PROMPT_MS)

        watch.glance()
        assertEquals("buzzes after looking", 1, watch.buzzes.size)
    }

    companion object {
        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0} steps at {1} a minute, glancing every {2} steps, sensor answers at once: {3}")
        fun walks() = listOf(20, 100, 350, 1_000).flatMap { goal ->
            listOf(60, 100, 130, 200, 240).flatMap { pace -> listOf(0, 75).flatMap { listOf(false, true).map { now -> arrayOf<Any>(goal, pace, it, now) } } }
        }
    }
}
