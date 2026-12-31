package com.atul.stepnudge

import android.content.Intent
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import com.google.android.wearable.compat.WearableActivityController
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

/** What the screens show and what the buttons do, wrist up. */
@RunWith(RobolectricTestRunner::class)
class ScreenTest {
    @get:Rule val ui = createEmptyComposeRule()
    private val watch = SimulatedWatch
    private val c get() = watch.app
    private lateinit var app: ActivityScenario<MainActivity>

    @Before fun setUp() = watch.reset()
    @After fun tearDown() = app.close()

    private fun open(action: String? = null) {
        watch.raiseWrist()
        app = ActivityScenario.launch(Intent(c, MainActivity::class.java).setAction(action))
        ui.waitForIdle()
    }

    private fun sees(text: String) = ui.onNodeWithText(text, substring = true).assertIsDisplayed()
    private fun doesNotSee(text: String) = ui.onNodeWithText(text, substring = true).assertDoesNotExist()
    private fun tap(text: String) { ui.onNode(hasText(text, substring = true) and hasClickAction()).performClick(); ui.waitForIdle() }

    @Test
    fun `before any steps arrive a plan can't start`() {
        open()
        sees("Waiting for step data…")
        ui.onNode(hasText("Start plan") and hasClickAction()).assertIsNotEnabled()
    }

    @Test
    fun `setting up and starting a plan`() {
        watch.hasWalkedToday(1_234)
        open()
        sees("1,234 steps so far"); sees("10,000"); sees("18:00"); sees("steps/hr")
        ui.onNode(hasText("Start plan") and hasClickAction()).assertIsEnabled()
        tap("Start plan")
        val plan = Store.plan(c)
        assertEquals(1_234L, plan?.anchorSteps)
        assertEquals(10_000L, plan?.target)
        assertNotNull(watch.nextAlarmAt)
        sees("On track"); sees("1,234 / 10,000 by 18:00")
    }

    @Test
    fun `a plan in progress`() {
        watch.planBehindBy(500)
        open()
        sees("Behind"); sees("Walk ~5 min to catch up"); sees("750 / 4,800 by 18:00"); sees("Catch up · 500")
        sees("600 steps/hr"); sees("Mute today"); sees("Re-plan"); sees("updated just now")
    }

    @Test
    fun `the count moves by itself when steps arrive`() {
        watch.planBehindBy(0)
        open()
        Store.saveSteps(c, 1_600)
        ui.waitForIdle()
        sees("1,600 / 4,800"); sees("Ahead 400")
    }

    @Test
    fun `steps count live while the screen is on`() {
        Health.register(c)
        watch.planBehindBy(0)
        open()
        watch.sendHealthBatch()
        watch.pass(3_000)
        watch.walk(30)
        watch.pass(3_000)
        ui.waitForIdle()
        sees("1,230 / 4,800")
    }

    @Test
    fun `the screen keeps up while you sit still`() {
        Health.register(c)
        watch.planBehindBy(0)
        watch.sendHealthBatch()
        open()
        sees("On track"); doesNotSee("Catch up")
        repeat(20) { watch.pass(57_000); ui.mainClock.advanceTimeBy(60_000); watch.pass(3_000); ui.waitForIdle() }
        sees("Catch up"); sees("updated just now")
    }

    @Test
    fun `Refresh fetches the steps Health Services is holding`() {
        Health.register(c)
        watch.planBehindBy(0)
        watch.walk(50)
        open()
        tap("Refresh")
        watch.pass(3_000)
        ui.waitForIdle()
        sees("1,250 / 4,800")
        ui.onNode(hasText("Refresh") and hasClickAction()).assertIsEnabled()
    }

    @Test
    fun `mute and re-plan`() {
        watch.planBehindBy(0)
        open()
        tap("Mute today")
        assertTrue(Store.nudgeState(c).muted)
        tap("Mute today")
        assertFalse(Store.nudgeState(c).muted)
        tap("Re-plan")
        assertNull(Store.plan(c))
        assertNull(watch.nextAlarmAt)
        sees("Start plan")
    }

    @Test
    fun `a catch-up from tap to finish`() {
        watch.planBehindBy(100)
        open()
        tap("Catch up")
        watch.pass(2_000)
        watch.runCatchUpService()
        ui.waitForIdle()
        val need = CatchUp.state.value!!.need
        sees("Catching up"); sees("$need"); sees("steps to go"); sees("Stop")
        watch.walk(30)
        watch.pass(3_000)
        ui.waitForIdle()
        sees("${need - 30}")
        watch.walk(need - 30)
        watch.pass(3_000)
        ui.waitForIdle()
        doesNotSee("Catching up"); sees("Mute today")
        assertEquals(1, watch.buzzes.size)
    }

    @Test
    fun `raising the wrist mid-walk shows the real count at once`() {
        watch.planBehindBy(300)
        open()
        tap("Catch up")
        watch.pass(2_000)
        watch.runCatchUpService()
        val need = CatchUp.state.value!!.need
        WearableActivityController.current.onEnterAmbient(null)
        app.moveToState(Lifecycle.State.STARTED)
        watch.lowerWrist()
        watch.walk(120)
        watch.raiseWrist()
        app.moveToState(Lifecycle.State.RESUMED)
        WearableActivityController.current.onExitAmbient()
        watch.pass(2_500)
        ui.waitForIdle()
        sees("${need - 120}")
    }

    @Test
    fun `the Catch up button on a nudge starts the walk`() {
        watch.planBehindBy(500)
        open(MainActivity.ACTION_CATCH_UP)
        watch.pass(2_000)
        watch.runCatchUpService()
        ui.waitForIdle()
        sees("Catching up")
    }

    @Test
    fun `a recreated screen doesn't start the walk again`() {
        watch.planBehindBy(500)
        open(MainActivity.ACTION_CATCH_UP)
        watch.pass(2_000)
        watch.runCatchUpService()
        ui.waitForIdle()
        watch.tapStop()
        app.recreate()
        watch.pass(2_000)
        assertNull(shadowOf(c).nextStartedService)
        assertFalse(watch.walking)
    }

    @Test
    fun `the dimmed screen keeps the walk but hides Stop`() {
        watch.planBehindBy(100)
        open()
        tap("Catch up")
        watch.pass(2_000)
        watch.runCatchUpService()
        ui.waitForIdle()
        WearableActivityController.current.onEnterAmbient(null)
        ui.waitForIdle()
        sees("Catching up"); doesNotSee("Stop")
        WearableActivityController.current.onUpdateAmbient()
        app.onActivity { assertFalse(it.isFinishing) }
        WearableActivityController.current.onExitAmbient()
        ui.waitForIdle()
        sees("Stop")
    }
}
