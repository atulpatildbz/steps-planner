package com.atul.stepnudge

import android.Manifest
import android.app.AlarmManager
import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.hardware.Sensor
import android.hardware.SensorManager
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import org.robolectric.Robolectric
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.ClassName
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.RealObject
import org.robolectric.shadows.SensorEventBuilder
import org.robolectric.shadows.ShadowNotificationManager
import org.robolectric.shadows.ShadowPowerManager
import org.robolectric.shadows.ShadowSensor
import org.robolectric.shadows.ShadowSystemClock
import org.robolectric.shadows.ShadowSystemVibrator
import java.time.Duration
import java.time.LocalDate
import java.time.ZoneId

/**
 * A watch on a wrist, with the real app running on it.
 *
 * The part that matters is sleep. With the screen off, the watch stops dead the instant nothing holds a wake
 * lock, even halfway through a function. The app can't wake it again by taking a new lock: only a wrist raise
 * or the system (an alarm, a step batch) can. Until then steps aren't delivered and alerts don't reach the wearer.
 * A real watch may take ~100 ms to doze off; stopping at once is the worst case, so races fail every time.
 */
object SimulatedWatch {
    /** Something the wearer gets: a buzz ([title] null) or a notification. */
    class Alert(val title: String?, val pattern: List<Long>?, val usage: String?) {
        var reachedWearerAt: Long? = null
        var handoffMs = 0L
    }

    private const val TICK_MS = 100L
    /** How long the watch must stay awake for an alert to get from the app to the wearer. */
    private const val HANDOFF_MS = 200L
    /** The app asks for steps in batches of up to this long. */
    const val STEP_BATCH_MS = 2_000L

    val app: Application get() = RuntimeEnvironment.getApplication()
    val now: Long get() = SystemClock.elapsedRealtime()

    private val locks = mutableListOf<PowerManager.WakeLock>()
    private val alerts = mutableListOf<Alert>()
    private val undeliveredSteps = mutableListOf<Float>()
    private var service: ServiceController<CatchUpService>? = null
    private var screenOn = false
    private var systemHold = false
    private var counter = 0
    private var lastDelivery = 0L
    var asleep = false
        private set

    val buzzes get() = alerts.filter { it.title == null && it.reachedWearerAt != null }
    val notifications get() = alerts.filter { it.title != null && it.reachedWearerAt != null }
    val walking get() = CatchUp.state.value != null

    /** A fresh watch at noon, asleep on the wrist. */
    fun reset() {
        locks.clear(); alerts.clear(); undeliveredSteps.clear()
        service = null; screenOn = false; systemHold = false; asleep = true
        counter = 5_000 // steps since boot, unrelated to today's count
        CatchUp.state.value = null
        SystemClock.setCurrentTimeMillis(LocalDate.now().atTime(12, 0).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli())
        lastDelivery = now
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS, Manifest.permission.ACTIVITY_RECOGNITION)
        shadowOf(app.getSystemService(SensorManager::class.java)).addSensor(ShadowSensor.newInstance(Sensor.TYPE_STEP_COUNTER))
    }

    /** A 10:00–18:00 plan at 10 steps a minute, currently behind by enough to need about [catchUp] steps. */
    fun planBehindBy(catchUp: Int, target: Long = 4_800) {
        val hour = 3_600_000L
        val wall = System.currentTimeMillis()
        val plan = Plan(wall - 2 * hour, 0, target, wall + 6 * hour, pace = 100)
        Store.startPlan(app, plan, 18 * 60)
        Store.saveSteps(app, plan.idealAt(wall) - catchUp * 9 / 10)
    }

    /** Taps "Catch up", then lowers the wrist. Returns the number of steps the watch asks for. */
    fun startCatchUp(): Int {
        raiseWrist()
        CatchUp.start(app)
        val intent = checkNotNull(shadowOf(app).nextStartedService) { "catch-up didn't start" }
        service = Robolectric.buildService(CatchUpService::class.java, intent).create().startCommand(0, 1)
        undeliveredSteps += counter.toFloat() // a new listener is told the current count straight away
        deliverSteps()
        val need = checkNotNull(CatchUp.state.value).need
        lowerWrist()
        return need
    }

    fun tapStop() {
        raiseWrist()
        CatchUp.stop(app)
        service!!.get().onStartCommand(shadowOf(app).nextStartedService, 0, 2)
        lowerWrist()
    }

    /** Walks [steps] with the wrist down and returns when the last one landed. */
    fun walk(steps: Int, perMinute: Int = 100, onStep: (Int) -> Unit = {}): Long {
        for (i in 1..steps) {
            pass(60_000L / perMinute)
            counter++
            undeliveredSteps += counter.toFloat()
            onStep(i)
        }
        return now
    }

    /** A glance at the screen, which wakes the watch for a second. */
    fun glance() {
        raiseWrist()
        pass(1_000)
        lowerWrist()
    }

    private fun raiseWrist() { screenOn = true; wake() }
    private fun lowerWrist() { screenOn = false; maybeSleep() }

    /** Lets time go by. */
    fun pass(ms: Long) {
        var left = ms
        while (left > 0) {
            val step = minOf(left, TICK_MS)
            ShadowSystemClock.advanceBy(Duration.ofMillis(step))
            left -= step
            maybeSleep() // a timed lock may have run out
            if (asleep) continue
            if (now - lastDelivery >= STEP_BATCH_MS) deliverSteps()
            shadowOf(Looper.getMainLooper()).idle()
            if (asleep) continue
            alerts.filter { it.reachedWearerAt == null }.forEach {
                it.handoffMs += step
                if (it.handoffMs >= HANDOFF_MS) it.reachedWearerAt = now
            }
        }
    }

    /** The system wakes the watch to call the app, and lets it sleep again the moment the call returns. */
    fun systemCall(block: () -> Unit) {
        systemHold = true
        wake()
        block()
        systemHold = false
        maybeSleep()
    }

    /** Sits still until the app's next alarm, then runs it. The system lets go as soon as the app has decided. */
    fun sitStillUntilAlarm() {
        val shadow = shadowOf(app.getSystemService(AlarmManager::class.java))
        val alarm = checkNotNull(shadow.peekNextScheduledAlarm()) { "no alarm set" }
        pass(alarm.triggerAtMs - System.currentTimeMillis())
        systemCall {
            val before = alerts.size
            shadow.fireAlarm(alarm)
            var waited = 0L
            while (alerts.size == before && waited < 5_000) { pass(TICK_MS); waited += TICK_MS }
        }
    }

    private fun wake() {
        asleep = false
        deliverSteps()
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun maybeSleep() {
        if (!screenOn && !systemHold && locks.none { it.isHeld }) asleep = true
    }

    private fun deliverSteps() {
        lastDelivery = now
        val sm = app.getSystemService(SensorManager::class.java)
        val batch = undeliveredSteps.toList().also { undeliveredSteps.clear() }
        for (count in batch) {
            shadowOf(sm).sendSensorEventToListeners(
                SensorEventBuilder.newBuilder().setValues(floatArrayOf(count)).setTimestamp(now * 1_000_000)
                    .setSensor(sm.getDefaultSensor(Sensor.TYPE_STEP_COUNTER)!!).build(),
            )
        }
    }

    // What the app does to the watch, reported by the shadows below.

    fun onLockAcquired(lock: PowerManager.WakeLock) { if (lock !in locks) locks += lock }
    fun onLockReleased() = maybeSleep()
    fun onAlert(alert: Alert) { alerts += alert }
}

@Implements(PowerManager.WakeLock::class)
class WatchWakeLock : ShadowPowerManager.ShadowWakeLock() {
    @RealObject lateinit var real: PowerManager.WakeLock

    @Implementation
    override fun acquire() { super.acquire(); SimulatedWatch.onLockAcquired(real) }

    @Implementation
    override fun acquire(timeout: Long) { super.acquire(timeout); SimulatedWatch.onLockAcquired(real) }

    @Implementation
    override fun release(flags: Int) { super.release(flags); SimulatedWatch.onLockReleased() }
}

@Implements(className = "android.os.SystemVibrator", isInAndroidSdk = false)
class WatchVibrator : ShadowSystemVibrator() {
    @Implementation
    override fun vibrate(
        uid: Int,
        opPkg: String?,
        @ClassName("android.os.VibrationEffect") effect: Any?,
        reason: String?,
        @ClassName("android.os.VibrationAttributes") attributes: Any?,
    ) {
        super.vibrate(uid, opPkg, effect, reason, attributes)
        SimulatedWatch.onAlert(SimulatedWatch.Alert(null, pattern?.toList(), attributes.toString()))
    }
}

@Implements(NotificationManager::class)
class WatchNotifications : ShadowNotificationManager() {
    @Implementation
    override fun notify(tag: String?, id: Int, notification: Notification) {
        super.notify(tag, id, notification)
        if (notification.channelId == "catchup") return // silent progress, not an alert
        SimulatedWatch.onAlert(SimulatedWatch.Alert(notification.extras.getCharSequence(Notification.EXTRA_TITLE).toString(), null, null))
    }
}
