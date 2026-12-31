package com.atul.stepnudge

import android.Manifest
import android.app.AlarmManager
import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.content.SharedPreferences
import android.hardware.Sensor
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import androidx.health.services.client.ExerciseClient
import androidx.health.services.client.HealthServices
import androidx.health.services.client.HealthServicesClient
import androidx.health.services.client.MeasureClient
import androidx.health.services.client.PassiveListenerCallback
import androidx.health.services.client.PassiveListenerService
import androidx.health.services.client.PassiveMonitoringClient
import androidx.health.services.client.data.DataPointContainer
import androidx.health.services.client.data.DataType
import androidx.health.services.client.data.IntervalDataPoint
import androidx.health.services.client.data.PassiveListenerConfig
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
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
import org.robolectric.shadows.ShadowSensorManager
import org.robolectric.shadows.ShadowSystemClock
import org.robolectric.shadows.ShadowSystemVibrator
import java.time.Duration
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.Executor

/**
 * A watch on a wrist, with the real app running on it.
 *
 * The part that matters is sleep. With the screen off, the watch stops dead the instant nothing holds a wake
 * lock, even halfway through a function. The app can't wake it again by taking a new lock: only a wrist raise
 * or the system (an alarm, a step batch, a wake-up sensor) can. Until then ordinary sensors aren't delivered
 * and alerts don't reach the wearer. A real watch may take ~100 ms to doze off; stopping at once is the worst
 * case, so races fail every time.
 */
object SimulatedWatch {
    /** Something the wearer gets: a buzz ([title] null) or a notification. */
    class Alert(val title: String?, val text: String?, val pattern: List<Long>?, val usage: String?) {
        var reachedWearerAt: Long? = null
        var handoffMs = 0L
    }

    private class Registration(val listener: SensorEventListener, val sensor: Sensor, val latencyMs: Long) {
        val queue = mutableListOf<Pair<Float, Long>>() // count, time of the step
        var flush = false
    }

    private const val TICK_MS = 100L
    /** How long the watch must stay awake for an alert to get from the app to the wearer. */
    private const val HANDOFF_MS = 200L
    /** The most a buzz may trail the step that earned it. */
    const val PROMPT_MS = 3_000L
    /** Health Services hands steps over about this often while you walk. */
    private const val HEALTH_BATCH_MS = 5 * 60_000L

    val app: Application get() = RuntimeEnvironment.getApplication()
    val now: Long get() = SystemClock.elapsedRealtime()
    private val looper get() = shadowOf(Looper.getMainLooper())

    private val locks = mutableListOf<PowerManager.WakeLock>()
    private val alerts = mutableListOf<Alert>()
    private val sensors = mutableListOf<Registration>()
    private var service: ServiceController<CatchUpService>? = null
    private var screenOn = false
    private var systemHold = false
    private var counter = 0
    private var lastStepAt = 0L
    var asleep = false
        private set

    // Health Services' side.
    var healthListener: Class<out PassiveListenerService>? = null
    private var healthSteps = 0L
    private var healthSent = 0L
    private var healthSentAt = 0L
    private var healthFlush = false

    // What the app costs. Screen-on time isn't the app's doing, so it's left out.
    class Cost(var awakeMs: Long = 0, var wakeUps: Int = 0, var sensorEvents: Int = 0, var healthBatches: Int = 0, var alarms: Int = 0, var writes: Int = 0) {
        override fun toString() = "awake ${awakeMs / 1000.0}s, wake-ups $wakeUps, sensor events $sensorEvents, health batches $healthBatches, alarms $alarms, writes $writes"
    }
    var cost = Cost()
        private set
    private val countWrites = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> cost.writes++ }

    val buzzes get() = alerts.filter { it.title == null && it.reachedWearerAt != null }
    val notifications get() = alerts.filter { it.title != null && it.reachedWearerAt != null }
    val walking get() = CatchUp.state.value != null
    val todaysSteps get() = healthSteps

    /** A fresh watch at noon, asleep on the wrist. */
    fun reset(hour: Int = 12) {
        locks.clear(); alerts.clear(); sensors.clear()
        service = null; screenOn = false; systemHold = false; asleep = true; inAlarm = false
        counter = 5_000 // steps since boot, unrelated to today's count
        CatchUp.state.value = null
        SystemClock.setCurrentTimeMillis(LocalDate.now().atTime(hour, 0).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli())
        lastStepAt = now
        healthListener = null; healthSteps = 0; healthSent = 0; healthSentAt = now; healthFlush = false
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS, Manifest.permission.ACTIVITY_RECOGNITION)
        val sm = shadowOf(app.getSystemService(SensorManager::class.java))
        sm.addSensor(ShadowSensor.newInstance(Sensor.TYPE_STEP_COUNTER))
        sm.addSensor(ShadowSensor.newInstance(Sensor.TYPE_STEP_COUNTER).also { shadowOf(it).setWakeUpFlag(true) })
        cost = Cost()
        app.getSharedPreferences("nudge", 0).registerOnSharedPreferenceChangeListener(countWrites)
    }

    fun resetCost() { cost = Cost() }

    /** A 10:00–18:00 plan at 10 steps a minute, currently behind by enough to need about [catchUp] steps. */
    fun planBehindBy(catchUp: Int, target: Long = 4_800) {
        val hour = 3_600_000L
        val wall = System.currentTimeMillis()
        val plan = Plan(wall - 2 * hour, 0, target, wall + 6 * hour, pace = 100)
        Store.startPlan(app, plan, 18 * 60)
        hasWalkedToday(plan.idealAt(wall) - catchUp * 9 / 10)
    }

    /** Today's count so far, as the app last heard it from Health Services. */
    fun hasWalkedToday(steps: Long) {
        healthSteps = steps; healthSent = steps
        Store.saveSteps(app, steps)
    }

    /** Taps "Catch up", then lowers the wrist. Returns the number of steps the watch asks for. */
    fun startCatchUp(): Int {
        raiseWrist()
        CatchUp.start(app)
        runCatchUpService()
        val need = checkNotNull(CatchUp.state.value).need
        lowerWrist()
        return need
    }

    val catchUpOffered get() = CatchUp.stepsNeeded(app)

    /** Does what Android does after startForegroundService(). */
    fun runCatchUpService() {
        val intent = checkNotNull(shadowOf(app).nextStartedService) { "catch-up didn't start" }
        service = Robolectric.buildService(CatchUpService::class.java, intent).create().startCommand(0, 1)
        looper.idle()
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
            healthSteps++
            lastStepAt = now
            sensors.forEach { it.queue += counter.toFloat() to now }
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

    fun raiseWrist() { screenOn = true; wake() }
    fun lowerWrist() { screenOn = false; maybeSleep() }

    /** Lets time go by. */
    fun pass(ms: Long) {
        var left = ms
        while (left > 0) {
            val step = minOf(left, TICK_MS)
            ShadowSystemClock.advanceBy(Duration.ofMillis(step))
            left -= step
            if (!asleep && !screenOn) cost.awakeMs += step
            maybeSleep() // a timed lock may have run out
            hardware()
            if (asleep) continue
            looper.idle()
            if (asleep) continue
            alerts.filter { it.reachedWearerAt == null }.forEach {
                it.handoffMs += step
                if (it.handoffMs >= HANDOFF_MS) it.reachedWearerAt = now
            }
        }
    }

    /** The parts that keep going while the processor sleeps: sensor batching, Health Services, alarms. */
    private fun hardware() {
        for (r in sensors.toList()) {
            val due = r.flush || (r.queue.isNotEmpty() && now - r.queue.first().second >= r.latencyMs)
            if (!due || r !in sensors) continue
            if (!asleep) deliver(r)
            else if (r.sensor.isWakeUpSensor) systemCall { deliver(r) }
        }
        val listener = healthListener
        if (listener != null && healthSteps != healthSent && (now - healthSentAt >= HEALTH_BATCH_MS || (healthFlush && !asleep))) {
            systemCall { sendHealthBatch() }
        }
        healthFlush = false
        if (!inAlarm) runDueAlarm()
    }

    private fun deliver(r: Registration) {
        val batch = r.queue.toList().also { r.queue.clear(); r.flush = false }
        for ((count, at) in batch) {
            if (r !in sensors) return // unregistered itself partway through
            cost.sensorEvents++
            r.listener.onSensorChanged(
                SensorEventBuilder.newBuilder().setValues(floatArrayOf(count)).setTimestamp(at * 1_000_000).setSensor(r.sensor).build(),
            )
        }
    }

    /** Health Services calls the app with today's total. */
    fun sendHealthBatch(steps: Long = healthSteps, endedAt: Long = now) {
        val listener = healthListener ?: return
        healthSent = steps; healthSentAt = now
        cost.healthBatches++
        val end = Duration.ofMillis(endedAt)
        val point = IntervalDataPoint(DataType.STEPS_DAILY, steps, Duration.ZERO, end)
        val s = Robolectric.buildService(listener).create()
        s.get().onNewDataPointsReceived(DataPointContainer(listOf(point)))
        s.destroy()
    }

    /** The system wakes the watch to call the app, and lets it sleep again the moment the call returns. */
    fun systemCall(block: () -> Unit) {
        val nested = systemHold
        systemHold = true
        wake()
        block()
        systemHold = nested
        maybeSleep()
    }

    private val alarms get() = shadowOf(app.getSystemService(AlarmManager::class.java))
    val nextAlarmAt: Long? get() = alarms.peekNextScheduledAlarm()?.triggerAtMs

    private var inAlarm = false

    /** Sits still until the app's next alarm has run. */
    fun sitStillUntilAlarm() = pass(checkNotNull(nextAlarmAt) { "no alarm set" } - System.currentTimeMillis())

    /** Runs an alarm that's due. The system lets go as soon as the app has decided. */
    private fun runDueAlarm() {
        val alarm = alarms.peekNextScheduledAlarm() ?: return
        if (alarm.triggerAtMs > System.currentTimeMillis()) return
        inAlarm = true
        cost.alarms++
        systemCall {
            val before = alerts.size
            alarms.fireAlarm(alarm)
            var waited = 0L
            while (alerts.size == before && waited < 4_000) { pass(TICK_MS); waited += TICK_MS }
        }
        inAlarm = false
    }

    /** Midnight passes: Health Services starts the new day from zero. */
    fun newDay() { healthSteps = 0; healthSent = 0 }

    private fun wake() {
        if (!asleep) return
        asleep = false
        if (!screenOn) cost.wakeUps++
        // Waking hands over whatever ordinary sensors were holding back.
        sensors.toList().filter { !it.sensor.isWakeUpSensor && it.queue.isNotEmpty() }.forEach(::deliver)
        looper.idle()
    }

    private fun maybeSleep() {
        if (!screenOn && !systemHold && locks.none { it.isHeld }) asleep = true
    }

    // What the app does to the watch, reported by the shadows below.

    fun onLockAcquired(lock: PowerManager.WakeLock) { if (lock !in locks) locks += lock }
    fun onLockReleased() = maybeSleep()
    fun onAlert(alert: Alert) { alerts += alert }

    fun onRegister(listener: SensorEventListener, sensor: Sensor, latencyMs: Long) {
        // A new listener is told the current count, but like any other reading it may sit in the batch.
        sensors.removeAll { it.listener === listener && it.sensor === sensor }
        sensors += Registration(listener, sensor, latencyMs).also { it.queue += counter.toFloat() to maxOf(lastStepAt, now - 1) }
    }

    fun onUnregister(listener: SensorEventListener) { sensors.removeAll { it.listener === listener } }
    fun onFlush(listener: SensorEventListener) { sensors.filter { it.listener === listener }.forEach { it.flush = true } }
    fun onHealthFlush() { healthFlush = true }
    val sensorsInUse get() = sensors.size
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
        SimulatedWatch.onAlert(SimulatedWatch.Alert(null, null, pattern?.toList(), attributes.toString()))
    }
}

@Implements(NotificationManager::class)
class WatchNotifications : ShadowNotificationManager() {
    @Implementation
    override fun notify(tag: String?, id: Int, notification: Notification) {
        super.notify(tag, id, notification)
        if (notification.channelId == "catchup") return // silent progress, not an alert
        val x = notification.extras
        SimulatedWatch.onAlert(
            SimulatedWatch.Alert("${x.getCharSequence(Notification.EXTRA_TITLE)}", "${x.getCharSequence(Notification.EXTRA_TEXT)}", null, null),
        )
    }
}

@Implements(SensorManager::class)
class WatchSensors : ShadowSensorManager() {
    private fun add(l: SensorEventListener, s: Sensor?, latencyUs: Int): Boolean {
        SimulatedWatch.onRegister(l, s ?: return false, latencyUs / 1_000L)
        return true
    }

    @Implementation
    override fun registerListener(listener: SensorEventListener, sensor: Sensor?, rate: Int) = add(listener, sensor, 0)

    @Implementation
    override fun registerListener(listener: SensorEventListener, sensor: Sensor?, rate: Int, handler: Handler?) = add(listener, sensor, 0)

    @Implementation
    override fun registerListener(listener: SensorEventListener, sensor: Sensor?, rate: Int, latencyUs: Int) = add(listener, sensor, latencyUs)

    @Implementation
    override fun registerListener(listener: SensorEventListener, sensor: Sensor?, rate: Int, latencyUs: Int, handler: Handler?) =
        add(listener, sensor, latencyUs)

    @Implementation
    override fun unregisterListener(listener: SensorEventListener) = SimulatedWatch.onUnregister(listener)

    @Implementation
    override fun unregisterListener(listener: SensorEventListener, sensor: Sensor?) = SimulatedWatch.onUnregister(listener)

    @Implementation
    override fun flush(listener: SensorEventListener): Boolean { SimulatedWatch.onFlush(listener); return true }
}

@Implements(HealthServices::class)
class WatchHealthServices {
    companion object {
        @JvmStatic
        @Implementation
        fun getClient(context: android.content.Context): HealthServicesClient = FakeHealthServices
    }
}

private object FakeHealthServices : HealthServicesClient, PassiveMonitoringClient {
    override val exerciseClient: ExerciseClient get() = TODO()
    override val measureClient: MeasureClient get() = TODO()
    override val passiveMonitoringClient: PassiveMonitoringClient get() = this
    private val done: ListenableFuture<Void> get() = Futures.immediateFuture(null)

    override fun setPassiveListenerServiceAsync(service: Class<out PassiveListenerService>, config: PassiveListenerConfig): ListenableFuture<Void> {
        check(DataType.STEPS_DAILY in config.dataTypes)
        SimulatedWatch.healthListener = service
        return done
    }
    override fun clearPassiveListenerServiceAsync(): ListenableFuture<Void> { SimulatedWatch.healthListener = null; return done }
    override fun flushAsync(): ListenableFuture<Void> { SimulatedWatch.onHealthFlush(); return done }
    override fun setPassiveListenerCallback(config: PassiveListenerConfig, callback: PassiveListenerCallback) = TODO()
    override fun setPassiveListenerCallback(config: PassiveListenerConfig, executor: Executor, callback: PassiveListenerCallback) = TODO()
    override fun clearPassiveListenerCallbackAsync(): ListenableFuture<Void> = TODO()
    override fun getCapabilitiesAsync() = TODO()
}
