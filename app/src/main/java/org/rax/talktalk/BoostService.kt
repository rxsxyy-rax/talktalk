package org.rax.talktalk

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
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.audiofx.AudioEffect
import android.media.audiofx.DynamicsProcessing
import android.media.audiofx.LoudnessEnhancer
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.widget.RemoteViews
import androidx.annotation.RequiresApi
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlin.math.roundToInt

/**
 * Amplifier gain past 100%, shared between the UI and [BoostService].
 *
 * The gain is plain linear amplification ([LinearGain]). To reach every app it is attached to
 * audio session 0 (the global output mix). Android has deprecated session 0 and some devices
 * refuse it, so the gain is also attached to each session that players announce through
 * [AudioEffect.ACTION_OPEN_AUDIO_EFFECT_CONTROL_SESSION].
 *
 * With device profiles on, the amplifier setting is remembered for each output device (a
 * [DeviceProfile]) whenever it is changed by hand, and [BoostService] watches the output device to
 * restore the setting each time media output switches.
 */
object Booster {
    const val MAX_BOOST_DB = 15

    enum class Status { Off, Global, SessionsOnly }

    data class State(
        val unlocked: Boolean = false,
        val gainMb: Int = 0,           // amplifier gain in millibels (100 mB = 1 dB)
        val profilesOn: Boolean = true, // remember and restore the amplifier per output device
        val profiles: Map<String, DeviceProfile> = emptyMap(), // by device name, as describe() gives it
        val status: Status = Status.Off,
        val appSessions: Int = 0,      // per-app sessions the gain is attached to
    ) {
        /** The service runs while the amplifier is on, and while it watches the output device for profiles. */
        val serviceNeeded: Boolean get() = unlocked || profilesOn
    }

    private const val PREFS = "volume"
    private const val PROFILE_PREFS = "device_profiles" // device name → DeviceProfile.encode()
    private const val KEY_UNLOCKED = "max_unlocked"
    private const val KEY_GAIN = "boost_mb"
    private const val KEY_PROFILES = "device_profiles"
    private const val KEY_LAST_DEVICE = "last_output_device" // the device the last profile check saw

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()
    private var loaded = false

    internal var service: BoostService? = null

    /** Load saved settings, once per process. */
    fun load(context: Context) {
        if (loaded) return
        loaded = true
        val p = prefs(context)
        _state.update {
            it.copy(
                unlocked = p.getBoolean(KEY_UNLOCKED, false),
                gainMb = p.getInt(KEY_GAIN, 0),
                profilesOn = p.getBoolean(KEY_PROFILES, true),
                profiles = profilePrefs(context).all.mapNotNull { (device, stored) ->
                    (stored as? Int)?.let { mb -> device to DeviceProfile.decode(mb) }
                }.toMap(),
            )
        }
    }

    /** Load saved settings and start the service if the amplifier or device profiles are on. Call from the foreground UI. */
    fun init(context: Context) {
        load(context)
        if (_state.value.serviceNeeded) startService(context)
    }

    /**
     * Turn the amplifier on or off. [remember]: save the result as the current output device's
     * profile; true for changes made by hand, false for automatic ones.
     */
    fun setUnlocked(context: Context, on: Boolean, remember: Boolean = true) {
        val gain = if (on) _state.value.gainMb else 0
        prefs(context).edit { putBoolean(KEY_UNLOCKED, on); putInt(KEY_GAIN, gain) }
        _state.update { it.copy(unlocked = on, gainMb = gain) }
        updateService(context)
        if (remember) rememberForOutput(context)
    }

    fun setProfilesOn(context: Context, on: Boolean) {
        // Forget the last device seen: the next check then keeps the current settings for the
        // current device instead of treating it as a switch.
        prefs(context).edit { putBoolean(KEY_PROFILES, on); remove(KEY_LAST_DEVICE) }
        _state.update { it.copy(profilesOn = on) }
        updateService(context)
    }

    /** Set the amplifier gain. [remember]: as for [setUnlocked]. */
    fun setGain(context: Context, mb: Int, remember: Boolean = true) {
        val gain = mb.coerceIn(0, MAX_BOOST_DB * 100)
        if (gain == _state.value.gainMb) return
        prefs(context).edit { putInt(KEY_GAIN, gain) }
        _state.update { it.copy(gainMb = gain) }
        service?.applyGain()
        if (remember) rememberForOutput(context)
    }

    /**
     * Called by [BoostService] once media output has settled on [deviceName]. If that is a switch
     * from another device, restore this device's profile; a device with none gets the amplifier off.
     */
    internal fun onOutputDevice(context: Context, deviceName: String) {
        if (!_state.value.profilesOn) return
        val p = prefs(context)
        val last = p.getString(KEY_LAST_DEVICE, null)
        if (last == deviceName) return
        p.edit { putString(KEY_LAST_DEVICE, deviceName) }
        if (last == null) {
            // Profiles were just turned on, so nothing switched: keep the current settings for this device.
            saveProfile(context, deviceName)
            return
        }
        val profile = _state.value.profiles[deviceName] ?: DeviceProfile.OFF
        if (profile.ampOn) {
            // The gain sits on top of full system volume, the same as when it is typed in.
            if (profile.gainMb > 0) {
                raiseToFullVolume(context.getSystemService(Context.AUDIO_SERVICE) as AudioManager)
            }
            setUnlocked(context, true, remember = false)
            setGain(context, profile.gainMb, remember = false)
        } else {
            setUnlocked(context, false, remember = false)
        }
    }

    /** Save the current amplifier setting as the profile of the device media is playing on. */
    private fun rememberForOutput(context: Context) {
        if (!_state.value.profilesOn) return
        val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        currentOutputDevice(am)?.let { saveProfile(context, describe(it)) }
    }

    private fun saveProfile(context: Context, deviceName: String) {
        val profile = _state.value.let { DeviceProfile(ampOn = it.unlocked, gainMb = it.gainMb) }
        if (_state.value.profiles[deviceName] == profile) return
        profilePrefs(context).edit { putInt(deviceName, profile.encode()) }
        _state.update { it.copy(profiles = it.profiles + (deviceName to profile)) }
    }

    internal fun publish(status: Status, appSessions: Int) =
        _state.update { it.copy(status = status, appSessions = appSessions) }

    private fun updateService(context: Context) {
        val running = service
        when {
            !_state.value.serviceNeeded -> context.stopService(Intent(context, BoostService::class.java))
            running != null -> running.sync()
            else -> startService(context)
        }
    }

    private fun startService(context: Context) {
        val intent = Intent(context, BoostService::class.java)
        try {
            // Only the amplifier needs the foreground (and its notification); see BoostService.
            if (_state.value.unlocked) {
                ContextCompat.startForegroundService(context, intent.putExtra(BoostService.EXTRA_FOREGROUND, true))
            } else {
                context.startService(intent)
            }
        } catch (_: IllegalStateException) {
            // Not allowed to start a service right now (app in background).
        }
    }

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun profilePrefs(context: Context) =
        context.getSharedPreferences(PROFILE_PREFS, Context.MODE_PRIVATE)
}

/**
 * Keeps the amplifier effects alive while the app is in the background and, with device profiles
 * on, watches the output device to apply its profile.
 *
 * It is a foreground service, with a notification, only while the amplifier is on: that is what
 * keeps the effects running in the background. With the amplifier off it only watches the output
 * device, as a plain background service with no notification, which Android stops a while after
 * the app leaves the screen; the app restarts it, and catches up on a switch, when next opened.
 */
class BoostService : Service() {
    private val stages = mutableMapOf<Int, GainStage>()
    private val openSessions = mutableSetOf<Int>() // announced by players and not closed yet
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var am: AudioManager
    private var watchingDevices = false
    private var foreground = false

    private val sessionReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val session = intent.getIntExtra(AudioEffect.EXTRA_AUDIO_SESSION, 0)
            if (session <= 0) return
            when (intent.action) {
                AudioEffect.ACTION_OPEN_AUDIO_EFFECT_CONTROL_SESSION -> {
                    openSessions += session
                    if (Booster.state.value.unlocked) attach(session)
                }
                AudioEffect.ACTION_CLOSE_AUDIO_EFFECT_CONTROL_SESSION -> {
                    openSessions -= session
                    stages.remove(session)?.release()
                }
            }
            publishStatus()
        }
    }

    private val deviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) = scheduleDeviceCheck()
        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) = scheduleDeviceCheck()
    }

    private val deviceCheck = Runnable {
        currentOutputDevice(am)?.let { Booster.onOutputDevice(this@BoostService, describe(it)) }
    }

    private val notificationUpdate = Runnable {
        if (foreground) {
            getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, buildNotification())
        }
    }

    override fun onCreate() {
        super.onCreate()
        Booster.load(this) // the system can restart the service in a new process, before any UI
        am = getSystemService(AUDIO_SERVICE) as AudioManager
        if (Build.VERSION.SDK_INT >= 26) {
            getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(CHANNEL, "amplifier", NotificationManager.IMPORTANCE_LOW)
            )
        }
        Booster.service = this
        val filter = IntentFilter().apply {
            addAction(AudioEffect.ACTION_OPEN_AUDIO_EFFECT_CONTROL_SESSION)
            addAction(AudioEffect.ACTION_CLOSE_AUDIO_EFFECT_CONTROL_SESSION)
        }
        ContextCompat.registerReceiver(this, sessionReceiver, filter, ContextCompat.RECEIVER_EXPORTED)
        sync()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent != null) {
            when (intent.action) {
                ACTION_STOP -> Booster.setUnlocked(this, false)
                ACTION_SET_GAIN -> setGainFromNotification(intent.getIntExtra(EXTRA_GAIN_MB, 0))
                ACTION_ADJUST_GAIN ->
                    setGainFromNotification(Booster.state.value.gainMb + intent.getIntExtra(EXTRA_DELTA_MB, 0))
            }
            // Started with startForegroundService(): Android requires startForeground() even if the
            // amplifier was turned off in the meantime. updateForeground() then takes it back out.
            if (intent.getBooleanExtra(EXTRA_FOREGROUND, false)) enterForeground()
        }
        if (!Booster.state.value.serviceNeeded) {
            stopSelf()
            return START_NOT_STICKY
        }
        updateForeground()
        return START_STICKY
    }

    override fun onDestroy() {
        Booster.service = null
        watchDevices(false)
        handler.removeCallbacks(notificationUpdate)
        unregisterReceiver(sessionReceiver)
        releaseStages()
        Booster.publish(Booster.Status.Off, 0)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    /** Match the effects, the device watch and the notification to the current settings. */
    fun sync() {
        val s = Booster.state.value
        if (s.unlocked) {
            attach(0) // global output mix
            openSessions.forEach(::attach)
        } else {
            releaseStages()
        }
        publishStatus()
        watchDevices(s.profilesOn)
        updateForeground()
    }

    fun applyGain() {
        val gain = Booster.state.value.gainMb
        for (stage in stages.values) configure(stage, gain)
        publishStatus()
        // Dragging the slider in the app changes the gain faster than Android accepts notification
        // updates (it drops the excess), so update once the gain has held still for a moment.
        handler.removeCallbacks(notificationUpdate)
        handler.postDelayed(notificationUpdate, NOTIFICATION_UPDATE_MS)
    }

    /** A gain picked in the notification. Like a typed gain, it sits on top of full system volume. */
    private fun setGainFromNotification(mb: Int) {
        if (!Booster.state.value.unlocked) return
        if (mb > 0) raiseToFullVolume(am)
        Booster.setGain(this, mb)
    }

    private fun watchDevices(on: Boolean) {
        if (on == watchingDevices) return
        watchingDevices = on
        if (on) {
            am.registerAudioDeviceCallback(deviceCallback, handler)
            scheduleDeviceCheck() // the output may have changed while nothing was watching
        } else {
            am.unregisterAudioDeviceCallback(deviceCallback)
            handler.removeCallbacks(deviceCheck)
        }
    }

    private fun scheduleDeviceCheck() {
        // Connecting a device reports several (output, microphone) in quick succession, and media
        // routing follows shortly after: check once it has settled.
        handler.removeCallbacks(deviceCheck)
        handler.postDelayed(deviceCheck, DEVICE_SETTLE_MS)
    }

    private fun releaseStages() {
        stages.values.forEach { it.release() }
        stages.clear()
    }

    private fun attach(session: Int) {
        if (session in stages) return
        try {
            val stage = if (Build.VERSION.SDK_INT >= 28) LinearGain(session) else LoudnessGain(session)
            stages[session] = stage
            configure(stage, Booster.state.value.gainMb)
        } catch (_: RuntimeException) {
            // The device refuses an effect on this session (common for session 0 on newer devices).
        }
    }

    private fun configure(stage: GainStage, gainMb: Int) {
        try {
            stage.setGain(gainMb)
        } catch (_: RuntimeException) {
            // Another app with higher priority took control of this effect.
        }
    }

    private fun publishStatus() {
        val status = when {
            !Booster.state.value.unlocked -> Booster.Status.Off
            0 in stages -> Booster.Status.Global
            else -> Booster.Status.SessionsOnly
        }
        Booster.publish(status, stages.keys.count { it != 0 })
    }

    /** In the foreground, with the notification, while the amplifier is on; in the background, with none, while it is off. */
    private fun updateForeground() {
        val ampOn = Booster.state.value.unlocked
        if (ampOn == foreground) return
        if (ampOn) {
            enterForeground()
        } else {
            handler.removeCallbacks(notificationUpdate)
            stopForeground(STOP_FOREGROUND_REMOVE)
            foreground = false
        }
    }

    private fun enterForeground() {
        val notification = buildNotification()
        try {
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            foreground = true
        } catch (_: IllegalStateException) {
            // Android 12+ refuses to enter the foreground from the background, e.g. when a device
            // profile turns the amplifier on while the app is closed. The amplifier then runs for
            // as long as Android keeps the service; opening the app brings it into the foreground.
        }
    }

    private fun buildNotification(): Notification {
        val gainMb = Booster.state.value.gainMb
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        val stop = command(REQUEST_STOP, Intent(this, BoostService::class.java).setAction(ACTION_STOP))
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_lock_silent_mode_off)
            .setColor(ContextCompat.getColor(this, R.color.brat)) // tints the small icon and app name
            .setContentTitle("amplifier is on")
            .setContentText("+${formatBoost(gainMb)} db past 100%")
            .setStyle(NotificationCompat.DecoratedCustomViewStyle())
            .setCustomContentView(gainSlider(gainMb))
            .setCustomBigContentView(gainSlider(gainMb))
            .setContentIntent(open)
            .addAction(0, "turn off", stop)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
    }

    /**
     * The gain as a stepped slider: [STEP_IDS] are equal steps up to [Booster.MAX_BOOST_DB], and a tap
     * on one sets the gain to its top. − and + change it by 1 dB.
     */
    private fun gainSlider(gainMb: Int) = RemoteViews(packageName, R.layout.notification_gain).apply {
        val stepMb = Booster.MAX_BOOST_DB * 100 / STEP_IDS.size
        val filled = (gainMb.toFloat() / stepMb).roundToInt()
        setTextViewText(R.id.gain_label, "+${formatBoost(gainMb)} db")
        STEP_IDS.forEachIndexed { i, id ->
            val stepTop = (i + 1) * stepMb
            setImageViewResource(id, if (i < filled) R.drawable.notification_step_on else R.drawable.notification_step_off)
            setContentDescription(id, "Set gain to ${formatBoost(stepTop)} dB")
            setOnClickPendingIntent(
                id,
                command(
                    REQUEST_STEP + i,
                    Intent(this@BoostService, BoostService::class.java)
                        .setAction(ACTION_SET_GAIN).putExtra(EXTRA_GAIN_MB, stepTop),
                ),
            )
        }
        for ((id, delta) in listOf(R.id.gain_down to -100, R.id.gain_up to 100)) {
            setContentDescription(id, if (delta < 0) "Lower gain by 1 dB" else "Raise gain by 1 dB")
            setOnClickPendingIntent(
                id,
                command(
                    if (delta < 0) REQUEST_DOWN else REQUEST_UP,
                    Intent(this@BoostService, BoostService::class.java)
                        .setAction(ACTION_ADJUST_GAIN).putExtra(EXTRA_DELTA_MB, delta),
                ),
            )
        }
    }

    /** A tap in the notification that sends [intent] to this service. */
    private fun command(requestCode: Int, intent: Intent): PendingIntent =
        PendingIntent.getService(
            this, requestCode, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

    companion object {
        /** Set on startForegroundService() starts, which require a startForeground() call. */
        internal const val EXTRA_FOREGROUND = "org.rax.talktalk.FOREGROUND"

        private const val CHANNEL = "boost"
        private const val NOTIFICATION_ID = 1
        private const val ACTION_STOP = "org.rax.talktalk.STOP_BOOST"
        private const val ACTION_SET_GAIN = "org.rax.talktalk.SET_GAIN"
        private const val ACTION_ADJUST_GAIN = "org.rax.talktalk.ADJUST_GAIN"
        private const val EXTRA_GAIN_MB = "gain_mb"
        private const val EXTRA_DELTA_MB = "delta_mb"
        private const val REQUEST_STOP = 1
        private const val REQUEST_DOWN = 2
        private const val REQUEST_UP = 3
        private const val REQUEST_STEP = 10 // + the step's index
        private const val DEVICE_SETTLE_MS = 500L
        private const val NOTIFICATION_UPDATE_MS = 250L
        private val STEP_IDS = listOf(
            R.id.step1, R.id.step2, R.id.step3, R.id.step4,
            R.id.step5, R.id.step6, R.id.step7, R.id.step8,
        )
    }
}

/** A gain applied to one audio session. */
private interface GainStage {
    fun setGain(mb: Int)
    fun release()
}

/**
 * A plain linear amplifier, built on DynamicsProcessing with only its input gain in use: quiet
 * and loud passages are raised alike. Nothing protects against clipping, so peaks the gain lifts
 * past full scale clip (and crackle).
 */
@RequiresApi(28)
private class LinearGain(session: Int) : GainStage {
    private val dp = DynamicsProcessing(
        0, session,
        DynamicsProcessing.Config.Builder(
            DynamicsProcessing.VARIANT_FAVOR_FREQUENCY_RESOLUTION,
            2,            // channels
            false, 1,     // pre-EQ off
            false, 1,     // compressor off
            false, 1,     // post-EQ off
            false,        // limiter off
        ).build(),
    )

    override fun setGain(mb: Int) {
        dp.setInputGainAllChannelsTo(mb / 100f)
        dp.enabled = mb > 0
    }

    override fun release() = dp.release()
}

/** Android 8 and older have no DynamicsProcessing; LoudnessEnhancer is the closest effect there. */
private class LoudnessGain(session: Int) : GainStage {
    private val effect = LoudnessEnhancer(session)

    override fun setGain(mb: Int) {
        effect.setTargetGain(mb)
        effect.enabled = mb > 0
    }

    override fun release() = effect.release()
}
