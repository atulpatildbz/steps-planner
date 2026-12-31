package com.atul.stepnudge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/** The plan maths, on plain numbers. */
class PlanTest {
    private val min = 60_000L
    private val plan = Plan(anchorTime = 0, anchorSteps = 0, target = 4_800, endTime = 480 * min, pace = 100) // 10 steps a minute

    @Test
    fun `the line runs straight from start to target and stops there`() {
        assertEquals(0, plan.idealAt(-5 * min))
        assertEquals(2_400, plan.idealAt(240 * min))
        assertEquals(4_800, plan.idealAt(999 * min))
    }

    @Test
    fun `each mood`() {
        fun mood(steps: Long, atMin: Long) = plan.status(steps, atMin * min).mood
        assertEquals(Mood.ON_TRACK, mood(1_200, 120))
        assertEquals(Mood.ON_TRACK, mood(1_050, 120)) // 150 either way is close enough
        assertEquals(Mood.BEHIND, mood(1_049, 120))
        assertEquals(Mood.AHEAD, mood(1_351, 120))
        assertEquals(Mood.DONE, mood(4_800, 120))
        assertEquals(Mood.UNREACHABLE, mood(1_000, 440)) // 38 min of walking, 40 min left
    }

    @Test
    fun `finishing a catch-up walk puts you back on the line`() {
        val r = Random(1)
        repeat(2_000) {
            val p = Plan(0, r.nextLong(3_000), r.nextLong(4_000, 15_000), r.nextLong(200, 900) * min, r.nextInt(80, 140))
            val now = r.nextLong(p.endTime / 2)
            val steps = r.nextLong(p.idealAt(now) + 1)
            val s = p.status(steps, now)
            if ((p.target - p.anchorSteps) * min / p.endTime.toDouble() / p.pace > 0.8) return@repeat // floored on purpose
            val finish = now + s.catchUpSteps * min / p.pace
            if (finish > p.endTime) return@repeat
            val gap = p.status(steps + s.catchUpSteps, finish).behind
            assertTrue("off by $gap for $p at $now with $steps", gap in -3..3)
        }
    }

    @Test
    fun `the predicted nudge time is when the level is really reached`() {
        val r = Random(2)
        repeat(2_000) {
            val steps = r.nextLong(3_000)
            val level = r.nextInt(1, 6)
            val at = plan.timeOfLevel(steps, level) ?: return@repeat
            assertTrue(plan.status(steps, at + 10_000).level >= level)
            assertTrue(plan.status(steps, at - 10_000).level < level)
        }
    }

    @Test
    fun `no nudge time past the end of the plan`() = assertNull(plan.timeOfLevel(4_700, 1))

    @Test
    fun `the hourly rate`() = assertEquals(600L to 6, plan.perHour())
}
