package com.atul.stepnudge

import android.content.ComponentName
import android.content.pm.PackageManager
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Keeps the app cheap: how long it keeps the watch awake in everyday situations, wake-ups included. */
@RunWith(RobolectricTestRunner::class)
class CostTest {
    private val watch = SimulatedWatch

    @Before fun setUp() {
        watch.reset()
        watch.answersAtOnce = true
        Health.register(watch.app)
    }

    private fun costsAtMost(seconds: Double, name: String) {
        println("COST $name: ${watch.cost}")
        assertTrue("$name: ${watch.cost}", watch.cost.totalAwakeMs <= seconds * 1_000)
    }

    @Test
    fun `a 10-minute catch-up costs seconds, not minutes`() {
        watch.planBehindBy(1_000)
        val need = watch.startCatchUp()
        watch.resetCost()
        watch.walk(need)
        watch.pass(10_000)
        costsAtMost(13.0, "catch-up of $need") // was 607 s when it held the watch awake
    }

    @Test
    fun `a 1-minute catch-up`() {
        watch.planBehindBy(100)
        val need = watch.startCatchUp()
        watch.resetCost()
        watch.walk(need)
        watch.pass(10_000)
        costsAtMost(7.5, "catch-up of $need")
    }

    @Test
    fun `an ordinary walk with a plan`() {
        watch.planBehindBy(0)
        Nudger.evaluate(watch.app)
        watch.resetCost()
        watch.walk(3_000)
        watch.pass(10 * 60_000)
        costsAtMost(2.5, "3000 steps, plan")
    }

    @Test
    fun `an ordinary walk without a plan`() {
        watch.hasWalkedToday(100)
        watch.resetCost()
        watch.walk(3_000)
        watch.pass(10 * 60_000)
        costsAtMost(2.5, "3000 steps, no plan")
    }

    @Test
    fun `sitting still for the rest of the plan`() {
        watch.planBehindBy(0)
        watch.sendHealthBatch()
        Nudger.evaluate(watch.app)
        watch.resetCost()
        watch.pass(7 * 3_600_000L)
        costsAtMost(35.0, "sitting still 7 h") // eight nudges, each waiting 3 s for the latest steps
    }

    /** The app shows no emoji, so it shouldn't look up and load an emoji font each time it's opened. */
    @Test
    fun `no emoji font at startup`() {
        val startup = watch.app.packageManager.getProviderInfo(
            ComponentName(watch.app, "androidx.startup.InitializationProvider"), PackageManager.GET_META_DATA,
        ).metaData.keySet()
        assertFalse("$startup", startup.any { "emoji" in it })
        assertTrue("$startup", startup.any { "ProfileInstaller" in it }) // this one makes the app start faster
    }
}
