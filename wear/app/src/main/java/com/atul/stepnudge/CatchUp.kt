package com.atul.stepnudge

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.view.Display
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.wear.ongoing.OngoingActivity
import androidx.wear.ongoing.Status
import kotlinx.coroutines.flow.MutableStateFlow

/** A live catch-up walk: counts steps on the raw sensor until you're back on the plan line. */
object CatchUp {
    data class Progress(val walked: Int, val need: Int)

    /** Non-null while a catch-up is running; the UI watches this. */
    val state = MutableStateFlow<Progress?>(null)

    fun stepsNeeded(c: Context): Int {
        val plan = Store.plan(c) ?: return 0
        return plan.status(Store.todaySteps(c), System.currentTimeMillis()).catchUpSteps.toInt()
    }

    fun start(c: Context) {
        val need = stepsNeeded(c)
        if (need <= 0 || state.value != null) return
        ContextCompat.startForegroundService(c, Intent(c, CatchUpService::class.java).putExtra("need", need))
    }

    fun stop(c: Context) {
        c.startService(Intent(c, CatchUpService::class.java).setAction(CatchUpService.ACTION_STOP))
    }
}

/**
 * Counts the walk without keeping the watch awake.
 *
 * With the screen off, the step sensor collects steps by itself while the processor sleeps. We ask it to wake us
 * at the earliest moment the goal could be reached if you broke into a sprint, then ask again with what's left, so
 * a long walk takes a dozen short wake-ups. With the screen lit we count live. Standing still costs nothing.
 */
class CatchUpService : Service(), SensorEventListener {
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var sensors: SensorManager
    private lateinit var wake: PowerManager.WakeLock
    private var sensor: Sensor? = null
    private var baseline = -1f
    private var startedAt = 0L // ms since boot
    private var startDay = ""
    private var need = 0
    private var walked = 0
    private var startSteps = 0L
    private var lastNotified = 0
    private var running = false
    private var givingUp = false // listening again would let the watch sleep before we're done
    private var deadline = 0L // ms since boot
    private var live = false
    private var stopped = false
    private var latencyMs = 0L

    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) if (running) stop() else stopSelf()
        if (intent?.action == ACTION_STOP || running) return START_NOT_STICKY
        running = true
        need = intent?.getIntExtra("need", 0) ?: 0
        startSteps = Store.todaySteps(this)
        startedAt = SystemClock.elapsedRealtime()
        startDay = Store.today()
        ServiceCompat.startForeground(this, NOTIF_ID, progressNotification(need), ServiceInfo.FOREGROUND_SERVICE_TYPE_HEALTH)

        // Give up after 3x the expected walk (min 15 min) so a forgotten catch-up doesn't linger.
        val maxMs = maxOf(15, need * 3 / (Store.plan(this)?.pace ?: 100)) * 60_000L
        deadline = startedAt + maxMs
        // Even if the watch is lying still on a table, when it puts off ordinary alarms.
        ContextCompat.registerReceiver(this, giveUp, IntentFilter(ACTION_GIVE_UP), ContextCompat.RECEIVER_NOT_EXPORTED)
        getSystemService(AlarmManager::class.java)
            .setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, deadline, giveUpIntent())

        wake = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "stepnudge:catchup")
        wake.setReferenceCounted(false)
        sensors = getSystemService(SensorManager::class.java)
        sensor = sensors.getDefaultSensor(Sensor.TYPE_STEP_COUNTER, true)
        if (sensor == null) { // no sensor that can wake us, so stay awake for the walk
            sensor = sensors.getDefaultSensor(Sensor.TYPE_STEP_COUNTER)
            wake.acquire(maxMs)
        }
        getSystemService(DisplayManager::class.java).registerDisplayListener(screen, handler)
        CatchUp.state.value = CatchUp.Progress(0, need)
        sensors.registerListener(keeper, sensor, SensorManager.SENSOR_DELAY_NORMAL, (MAX_LATENCY_MS * 1_000).toInt())
        listen()
        return START_NOT_STICKY
    }

    /** Keeps the sensor counting while [listen] swaps one request for the next, and passes on anything it hears. */
    private val keeper = object : SensorEventListener {
        override fun onSensorChanged(e: SensorEvent) = this@CatchUpService.onSensorChanged(e)
        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
    }

    /** The screen moves on at once; the last steps are counted a moment later, and can't buzz anymore. */
    private fun stop() {
        stopped = true
        CatchUp.state.value = null
        finishSoon()
    }

    private val giveUp = object : BroadcastReceiver() {
        override fun onReceive(c: Context, intent: Intent) = finishSoon()
    }

    private fun giveUpIntent() =
        PendingIntent.getBroadcast(this, 3, Intent(ACTION_GIVE_UP).setPackage(packageName), PendingIntent.FLAG_IMMUTABLE)

    /** Collects the steps the sensor is still holding first, so they count. */
    private fun finishSoon() {
        if (!running || givingUp) return
        wake.acquire(2 * FLUSH_MS)
        givingUp = true
        sensors.flush(this)
        sensors.flush(keeper) // in case it's the only one listening
        handler.postDelayed({ finish(done = false) }, FLUSH_MS)
    }

    private val screen = object : DisplayManager.DisplayListener {
        override fun onDisplayChanged(displayId: Int) { if (running && !givingUp && live != screenLit()) listen() }
        override fun onDisplayAdded(displayId: Int) = Unit
        override fun onDisplayRemoved(displayId: Int) = Unit
    }

    /** Also true for an always-on display, which shows the walk too. */
    private fun screenLit() =
        getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY).state != Display.STATE_OFF

    /** The longest the sensor may hold steps back without risking a late finish. */
    private fun allowedLatency() = if (live) LIVE_MS
        else ((need - walked - HELD_BACK) * 1_000L / SPRINT_PER_SEC).coerceIn(LIVE_MS, MAX_LATENCY_MS)

    /** (Re)starts the sensor. The counter runs since boot, so no steps are lost in between. */
    private fun listen() {
        handler.removeCallbacks(relisten) // this is it; one left waiting would hold up the next
        live = screenLit()
        // The sensor answers a new request with the current count right away. Leave room for the steps in it, or
        // that answer would call for yet another request, about once a second for the whole walk.
        latencyMs = maxOf(LIVE_MS, allowedLatency() * 3 / 4)
        stayAwake()
        sensors.unregisterListener(this)
        if (!sensors.registerListener(this, sensor, SensorManager.SENSOR_DELAY_NORMAL, (latencyMs * 1_000).toInt())) {
            // Shouldn't happen, but sleeping now would miss the goal: stay up and keep trying.
            wake.acquire(maxOf(AWAKE_MS, deadline - SystemClock.elapsedRealtime()))
            sensors.flush(keeper)
            handler.postDelayed(relisten, LIVE_MS)
            return
        }
        if (live || baseline < 0) sensors.flush(this) // hand over the current count straight away
        if (sensor!!.isWakeUpSensor) wake.release() // the sensor wakes us from here
    }

    /** The sensor only holds the watch awake while it's registered and calling us, so cover the gaps ourselves. */
    private fun stayAwake() { if (sensor!!.isWakeUpSensor) wake.acquire(AWAKE_MS) }

    override fun onSensorChanged(e: SensorEvent) {
        if (!running) return
        val at = e.timestamp / 1_000_000
        // Readings from before the start only set the starting point; the first can be another app's old one.
        if (baseline < 0 || at <= startedAt) baseline = maxOf(baseline, e.values[0])
        if (at > deadline) return finish(done = false)
        walked = maxOf(walked, (e.values[0] - baseline).toInt()) // an old count may come after a newer one
        if (stopped) return
        CatchUp.state.value = CatchUp.Progress(walked, need)
        if (walked >= need) return finish(done = true)
        if (live && walked - lastNotified >= 100) { // no one sees it while the screen is off
            lastNotified = walked
            progressNotification(need - walked) // posts itself
        }
        // Steps arrive one call each; look again once, after the whole batch.
        if (latencyMs > allowedLatency() && !handler.hasCallbacks(relisten)) {
            stayAwake()
            handler.post(relisten)
        }
    }

    private val relisten = Runnable { if (running && !givingUp) listen() }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    private fun finish(done: Boolean) {
        if (!running) return stopSelf()
        running = false
        // Before anything else: with the screen off, letting go of the sensor lets the watch sleep, buzz unsent.
        wake.acquire(AWAKE_MS)
        sensors.unregisterListener(this)
        sensors.unregisterListener(keeper)
        handler.removeCallbacksAndMessages(null)
        getSystemService(AlarmManager::class.java).cancel(giveUpIntent())
        unregisterReceiver(giveUp)
        getSystemService(DisplayManager::class.java).unregisterDisplayListener(screen)

        // Count the walk straight away rather than waiting for Health Services' next batch.
        if (walked > 0 && startDay == Store.today()) Store.countWalk(this, startSteps + walked)
        CatchUp.state.value = null

        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
        if (done) Nudger.notifyCaughtUp(this)
        Nudger.evaluate(this)
        if (wake.isHeld) wake.release()
    }

    /** If the system ends the service, don't leave the app thinking a walk is still on. */
    override fun onDestroy() {
        if (running) finish(done = false)
        super.onDestroy()
    }

    private var notif: NotificationCompat.Builder? = null
    private var ongoing: OngoingActivity? = null

    /**
     * The progress notification, marked as an Ongoing Activity: Wear OS then treats the walk like a
     * workout, showing an icon on the watch face that returns here.
     */
    private fun progressNotification(toGo: Int): Notification {
        val text = "${fmt(toGo.toLong())} steps to go"
        val status = Status.Builder().addTemplate(text).build()
        notif?.let {
            it.setContentText(text)
            ongoing?.update(this, status) // also posts the notification
            return it.build()
        }
        NotificationManagerCompat.from(this).createNotificationChannel(
            NotificationChannel(CHANNEL, "Catch-up walk", NotificationManager.IMPORTANCE_LOW),
        )
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val b = NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle("Catching up")
            .setContentText(text)
            .setCategory(NotificationCompat.CATEGORY_WORKOUT)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(open)
            .addAction(0, "Stop", PendingIntent.getService(this, 2,
                Intent(this, CatchUpService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE))
        ongoing = OngoingActivity.Builder(this, NOTIF_ID, b)
            .setStaticIcon(R.drawable.ic_launcher_foreground)
            .setTouchIntent(open)
            .setStatus(status)
            .build()
            .also { it.apply(this) }
        notif = b
        return b.build()
    }

    companion object {
        private const val ACTION_GIVE_UP = "com.atul.stepnudge.GIVE_UP_CATCH_UP"
        const val ACTION_STOP = "com.atul.stepnudge.STOP_CATCH_UP"
        private const val CHANNEL = "catchup"
        private const val NOTIF_ID = 2
        /** How often steps arrive when it matters: with the screen on, and near the finish. */
        private const val LIVE_MS = 2_000L
        /** Faster than anyone keeps up, so the sensor always wakes us before the goal, never after. */
        private const val SPRINT_PER_SEC = 4
        /** Slack for the first steps after a rest, which sensors may sit on for 10 s and then report all at once. */
        private const val HELD_BACK = 20
        private const val FLUSH_MS = 1_000L
        private const val AWAKE_MS = 1_000L
        private const val MAX_LATENCY_MS = 30 * 60_000L // in µs it has to fit an Int, or Android ignores the request
    }
}
