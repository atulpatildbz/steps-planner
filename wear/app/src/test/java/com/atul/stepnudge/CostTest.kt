package com.atul.stepnudge

import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** What the app costs the battery in everyday situations. */
@RunWith(RobolectricTestRunner::class)
class CostTest {
    private val watch = SimulatedWatch

    @Before fun setUp() {
        watch.reset()
        Health.register(watch.app)
    }

    private fun report(name: String) = println("COST $name: ${watch.cost}")

    @Test
    fun `a 10-minute catch-up`() {
        watch.planBehindBy(1_000)
        val need = watch.startCatchUp()
        watch.resetCost()
        watch.walk(need)
        watch.pass(10_000)
        report("catch-up of $need")
    }

    @Test
    fun `an ordinary walk with a plan`() {
        watch.planBehindBy(0)
        Nudger.evaluate(watch.app)
        watch.resetCost()
        watch.walk(3_000)
        watch.pass(10 * 60_000)
        report("3000 steps, plan")
    }

    @Test
    fun `an ordinary walk without a plan`() {
        watch.hasWalkedToday(100)
        watch.resetCost()
        watch.walk(3_000)
        watch.pass(10 * 60_000)
        report("3000 steps, no plan")
    }

    @Test
    fun `sitting still for the rest of the plan`() {
        watch.planBehindBy(0)
        Nudger.evaluate(watch.app)
        watch.resetCost()
        watch.pass(7 * 3_600_000L)
        report("sitting still 7 h")
    }
}
