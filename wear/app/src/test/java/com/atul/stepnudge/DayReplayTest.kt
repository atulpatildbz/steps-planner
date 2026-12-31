package com.atul.stepnudge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import java.io.File
import kotlin.math.abs
import kotlin.random.Random

/**
 * Twelve made-up days of sitting, strolling, glancing and catching up, compared with what the app did on the
 * same days before any optimisation. Re-record with RECORD_DAYS=1, only when a change in behaviour is intended.
 */
@RunWith(ParameterizedRobolectricTestRunner::class)
class DayReplayTest(private val day: Int) {
    private val watch = SimulatedWatch

    private fun live(): List<String> {
        val r = Random(day)
        val out = mutableListOf<String>()
        watch.reset(hour = 9)
        watch.answersAtOnce = true // as on a Pixel Watch 4
        Health.register(watch.app)
        val start = watch.now
        val target = 3_000L + r.nextInt(8) * 1_000
        watch.hasWalkedToday(r.nextLong(800))
        val plan = Plan(start, watch.todaysSteps, target, start + 9 * 3_600_000L, 100)
        Store.startPlan(watch.app, plan, 18 * 60)
        Nudger.evaluate(watch.app)
        while (watch.now < start + 10 * 3_600_000L) {
            when (r.nextInt(10)) {
                in 0..3 -> watch.pass(r.nextLong(5, 50) * 60_000)
                in 4..6 -> watch.walk(r.nextInt(20, 900), r.nextInt(70, 130))
                7 -> watch.glance()
                else -> if (!watch.walking && watch.catchUpOffered > 0) {
                    // Open the app, which fetches the latest steps, then walk until told, and a bit more.
                    watch.raiseWrist()
                    Health.flushThen(watch.app, 1_500) {}
                    watch.pass(1_600)
                    if (watch.catchUpOffered > 0) {
                        val need = watch.startCatchUp()
                        out += "${(watch.now - start) / 1000}|catch-up|$need"
                        watch.walk(need + r.nextInt(5, 60), r.nextInt(80, 130))
                        watch.pass(4_000)
                    } else watch.lowerWrist()
                }
            }
        }
        watch.pass(20 * 60_000)
        watch.glance()
        out += watch.notifications.map { "${(it.reachedWearerAt!! - start) / 1000}|${it.title}|${it.text}" }
        out += "0|end|${watch.todaysSteps} walked, ${Store.todaySteps(watch.app)} counted, ${watch.buzzes.size} buzzes"
        return out
    }

    @Test
    fun `same day, same alerts`() {
        val actual = live()
        println("COST day $day: ${watch.cost}")
        val file = File("src/test/resources/days/$day.txt")
        if (System.getenv("RECORD_DAYS") != null) return file.also { it.parentFile!!.mkdirs() }.writeText(actual.joinToString("\n"))
        val expected = file.readLines()
        val number = Regex("[0-9][0-9,]*")
        // The same alerts in the same order; a few steps either way is fine, and at this pace a step is worth 6 seconds.
        assertEquals(expected.map { it.replace(number, "#") }, actual.map { it.replace(number, "#") })
        expected.zip(actual).forEach { (e, a) ->
            fun numbers(s: String) = number.findAll(s).map { it.value.replace(",", "").toLong() }.toList()
            numbers(e).zip(numbers(a)).forEachIndexed { i, (x, y) ->
                assertTrue("$e became $a", abs(x - y) <= if (i == 0) 30 else 5)
            }
        }
    }

    companion object {
        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "day {0}")
        fun days() = (1..12).map { arrayOf<Any>(it) }
    }
}
