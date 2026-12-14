package org.rax.talktalk

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.BlurredEdgeTreatment
import androidx.compose.ui.draw.blur
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import org.rax.talktalk.ui.theme.TalktalkTheme
import java.util.Locale
import kotlin.math.roundToInt
import kotlin.time.Duration.Companion.milliseconds

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Hardware volume keys control the media stream while this app is open.
        volumeControlStream = AudioManager.STREAM_MUSIC
        // Dark system bar icons in light and dark mode alike: the screen is always lime. Where the
        // navigation bar can't have dark icons (Android 7), a dark scrim keeps its light ones legible.
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.light(Color.TRANSPARENT, Color.argb(0x80, 0x1b, 0x1b, 0x1b)),
        )
        setContent {
            TalktalkTheme {
                Scaffold(modifier = Modifier.fillMaxSize()) { innerPadding ->
                    VolumeScreen(Modifier.padding(innerPadding))
                }
            }
        }
    }
}

/** A snapshot of the media output volume. */
data class VolumeReading(
    val index: Int,
    val min: Int,
    val max: Int,
    val db: Float?,          // attenuation applied for this device, null if unavailable
    val deviceName: String,
) {
    val fraction: Float get() = if (max > min) (index - min).toFloat() / (max - min) else 0f
}

// device.type comes from an output device, so it is a valid output type for getStreamVolumeDb;
// lint can't see that and reports WrongConstant.
@SuppressLint("WrongConstant")
fun readVolume(am: AudioManager): VolumeReading {
    val stream = AudioManager.STREAM_MUSIC
    val index = am.getStreamVolume(stream)
    val max = am.getStreamMaxVolume(stream)
    val min = if (Build.VERSION.SDK_INT >= 28) am.getStreamMinVolume(stream) else 0
    val device = currentOutputDevice(am)

    val db = if (Build.VERSION.SDK_INT >= 28 && device != null) {
        // Throws when the device type isn't supported by the volume curves; show no dB then.
        runCatching { am.getStreamVolumeDb(stream, index, device.type) }.getOrNull()
    } else null

    return VolumeReading(index, min, max, db, device?.let(::describe) ?: "Unknown")
}

/** The device media audio is currently routed to. */
// TYPE_USB_HEADSET (API 26) is an int constant inlined at compile time; on older devices no
// device reports that type, so the comparison is simply never true.
@SuppressLint("InlinedApi")
fun currentOutputDevice(am: AudioManager): AudioDeviceInfo? {
    if (Build.VERSION.SDK_INT >= 33) {
        val attrs = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build()
        am.getAudioDevicesForAttributes(attrs).firstOrNull()?.let { return it }
    }
    // Fallback: pick the highest-priority connected output, as Android's routing would.
    val outputs = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
    val priority = listOf(
        AudioDeviceInfo.TYPE_USB_HEADSET,
        AudioDeviceInfo.TYPE_USB_DEVICE,
        AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
        AudioDeviceInfo.TYPE_WIRED_HEADSET,
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER,
    )
    return priority.firstNotNullOfOrNull { t -> outputs.firstOrNull { it.type == t } }
}

@SuppressLint("InlinedApi") // see currentOutputDevice
fun describe(d: AudioDeviceInfo): String {
    val type = when (d.type) {
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "Built-in speaker"
        AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> "Earpiece"
        AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> "Wired headphones"
        AudioDeviceInfo.TYPE_WIRED_HEADSET -> "Wired headset"
        AudioDeviceInfo.TYPE_USB_HEADSET -> "USB headset"
        AudioDeviceInfo.TYPE_USB_DEVICE -> "USB audio device"
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> "Bluetooth"
        AudioDeviceInfo.TYPE_HDMI -> "HDMI"
        else -> "Device type ${d.type}"
    }
    val name = d.productName?.toString().orEmpty()
    return if (name.isNotBlank() && d.type != AudioDeviceInfo.TYPE_BUILTIN_SPEAKER) "$type ($name)" else type
}

/**
 * Set the system media volume, which every app's media playback follows.
 * Returns the index Android actually applied: it can be lower than [index] when Android's
 * headphone safe-volume limit holds it back.
 */
fun setMediaVolume(am: AudioManager, index: Int, showSystemUi: Boolean = false): Int {
    val stream = AudioManager.STREAM_MUSIC
    am.setStreamVolume(stream, index, if (showSystemUi) AudioManager.FLAG_SHOW_UI else 0)
    return am.getStreamVolume(stream)
}

/**
 * Raise the system media volume to 100%, which the amplifier gain sits on top of. If Android's
 * headphone safety limit holds it back, ask again with the system UI shown so Android can display
 * its "raise volume" confirmation.
 */
fun raiseToFullVolume(am: AudioManager) {
    val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
    if (setMediaVolume(am, max) < max) setMediaVolume(am, max, showSystemUi = true)
}

@Composable
fun VolumeScreen(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val am = remember { context.getSystemService(Context.AUDIO_SERVICE) as AudioManager }
    val fixedVolume = remember { am.isVolumeFixed }
    val boost by Booster.state.collectAsState()

    var reading by remember { mutableStateOf(readVolume(am)) }
    var dragging by remember { mutableStateOf(false) }
    var sliderValue by remember { mutableFloatStateOf(reading.index.toFloat()) }
    var boostText by remember { mutableStateOf(formatBoost(boost.gainMb)) }
    var editingBoost by remember { mutableStateOf(false) }
    val focusManager = LocalFocusManager.current

    // Keep the box showing the current gain (slider, volume keys) except while it's being typed in.
    LaunchedEffect(boost.gainMb, editingBoost) {
        if (!editingBoost) boostText = formatBoost(boost.gainMb)
    }

    val notificationPermission = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* The amplifier works either way; without it the amplifier's notification is hidden. */ }

    fun askForNotifications() {
        if (Build.VERSION.SDK_INT >= 33) notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
    }

    LaunchedEffect(Unit) { Booster.init(context) }

    // Slider positions above reading.max are amplifier gain, 1 dB per step, on top of full system volume.
    val top = reading.max + if (boost.unlocked) Booster.MAX_BOOST_DB else 0
    fun positionOf(r: VolumeReading) =
        if (boost.gainMb > 0 && r.index >= r.max) r.max + boost.gainMb / 100f else r.index.toFloat()

    /** Apply a typed gain. The amplifier sits on top of full volume, so raise the system volume first. */
    fun applyBoost(db: Float) {
        if (db > 0f && reading.index < reading.max) {
            raiseToFullVolume(am)
            reading = readVolume(am)
        }
        Booster.setGain(context, (db * 100).roundToInt())
        sliderValue = if (reading.index >= reading.max) reading.max + db else reading.index.toFloat()
    }

    // Poll so the display follows volume keys, other apps and device changes (headphones in/out).
    LaunchedEffect(Unit) {
        while (true) {
            val r = readVolume(am)
            reading = r
            if (!dragging) {
                // The amplifier only sits on top of full volume: once something lowers the system
                // volume (e.g. the volume keys, or a device switch), drop the gain too. Not remembered
                // for the device: a switch can lower the volume before its profile is restored.
                if (boost.gainMb > 0 && r.index < r.max) Booster.setGain(context, 0, remember = false)
                sliderValue = positionOf(r)
            }
            delay(250.milliseconds)
        }
    }

    val boostDb = boost.gainMb / 100f
    // Scrolls when the screen is too short. The fillMaxSize before verticalScroll keeps the column at
    // least screen-high, so the weighted spacers center the controls below the title when they fit.
    Column(
        modifier = modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        MirroredTitle(Modifier.align(Alignment.End))
        Spacer(Modifier.height(24.dp))
        Spacer(Modifier.weight(1f))
        Text("media volume", style = MaterialTheme.typography.titleMedium)
        Spacer(Modifier.height(8.dp))
        Text(
            text = reading.db?.let { formatDb(it + boostDb) } ?: "— db",
            style = MaterialTheme.typography.displayLarge,
            fontSize = 56.sp,
            modifier = Modifier.blur(0.6.dp, BlurredEdgeTreatment.Unbounded),
        )
        Text(
            if (boost.gainMb > 0) "100% + ${formatBoost(boost.gainMb)} db gain"
            else "${String.format(Locale.US, "%.1f", reading.fraction * 100)}%  ·  step ${reading.index} of ${reading.max}",
            style = MaterialTheme.typography.titleMedium,
        )
        Spacer(Modifier.height(16.dp))
        Slider(
            value = sliderValue.coerceIn(reading.min.toFloat(), top.toFloat()),
            onValueChange = { v ->
                dragging = true
                sliderValue = v
                val target = v.roundToInt()
                val system = minOf(target, reading.max)
                if (system != reading.index) {
                    setMediaVolume(am, system)
                    reading = readVolume(am)
                }
                Booster.setGain(context, (target - reading.max).coerceAtLeast(0) * 100)
            },
            onValueChangeFinished = {
                dragging = false
                val system = minOf(sliderValue.roundToInt(), reading.max)
                // If Android's headphone safety limit held the volume back, ask again with the
                // system UI shown so Android can display its "raise volume" confirmation.
                if (setMediaVolume(am, system) < system) {
                    setMediaVolume(am, system, showSystemUi = true)
                }
                reading = readVolume(am)
                if (reading.index < reading.max) Booster.setGain(context, 0)
                sliderValue = positionOf(reading)
            },
            valueRange = reading.min.toFloat()..top.toFloat(),
            steps = (top - reading.min - 1).coerceAtLeast(0),
            enabled = top > reading.min,
            modifier = Modifier.fillMaxWidth(),
        )
        if (boost.unlocked) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    "gain (0–${Booster.MAX_BOOST_DB})",
                    style = MaterialTheme.typography.bodyLarge,
                    modifier = Modifier.weight(1f),
                )
                OutlinedTextField(
                    value = boostText,
                    onValueChange = { input ->
                        // Digits with at most one decimal place; anything over the limit becomes the limit.
                        if (!Regex("""\d{0,2}(\.\d?)?""").matches(input)) return@OutlinedTextField
                        val db = input.toFloatOrNull()
                        if (db != null && db > Booster.MAX_BOOST_DB) {
                            boostText = Booster.MAX_BOOST_DB.toString()
                            applyBoost(Booster.MAX_BOOST_DB.toFloat())
                        } else {
                            boostText = input
                            if (db != null) applyBoost(db)
                        }
                    },
                    singleLine = true,
                    suffix = { Text("db") },
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Decimal,
                        imeAction = ImeAction.Done,
                    ),
                    keyboardActions = KeyboardActions(onDone = { focusManager.clearFocus() }),
                    modifier = Modifier.width(112.dp).onFocusChanged { editingBoost = it.isFocused },
                )
            }
        }
        Spacer(Modifier.height(8.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text("amplifier", style = MaterialTheme.typography.bodyLarge)
                Text(
                    when {
                        !boost.unlocked -> "amplify past 100%, up to +${Booster.MAX_BOOST_DB} db, for all apps"
                        boost.status == Booster.Status.Global -> "amplifying all audio output"
                        boost.status == Booster.Status.SessionsOnly ->
                            "this device blocks global effects: amplifying only players that " +
                                "announce their audio (${boost.appSessions} now)"
                        else -> "starting…"
                    },
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            Switch(
                checked = boost.unlocked,
                onCheckedChange = { on ->
                    if (on) askForNotifications()
                    Booster.setUnlocked(context, on)
                },
            )
        }
        Spacer(Modifier.height(8.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text("device profiles", style = MaterialTheme.typography.bodyLarge)
                Text(
                    buildString {
                        append(
                            "remembers the amplifier setting for each output device and restores " +
                                "it when the output switches. new devices start with it off. while " +
                                "the amplifier is off, a switch made with the app closed is applied " +
                                "when you next open the app."
                        )
                        if (boost.profilesOn) {
                            for ((device, profile) in boost.profiles.toSortedMap()) {
                                append("\n• ${device.lowercase()}: ${profile.summary}")
                            }
                        }
                    },
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            Switch(
                checked = boost.profilesOn,
                onCheckedChange = { on -> Booster.setProfilesOn(context, on) },
            )
        }
        Spacer(Modifier.height(16.dp))
        // Device names are lowercased only here: the profiles store them as describe() gives them.
        Text("output: ${reading.deviceName.lowercase()}", style = MaterialTheme.typography.bodyLarge)
        Spacer(Modifier.height(24.dp))
        Text(
            (if (fixedVolume) "this device uses a fixed system volume; only the amplifier can change it. "
            else "the slider sets the system media volume, so it controls whatever app is playing. ") +
                "db is the level relative to full scale; above 0 db is amplifier gain. " +
                "loud audio with too much gain clips and crackles.",
            style = MaterialTheme.typography.bodySmall,
        )
        Spacer(Modifier.weight(1f))
        // After the last weighted spacer, so it sits in the bottom-right corner when everything
        // fits on screen, and at the end of the content when the screen scrolls.
        Spacer(Modifier.height(24.dp))
        Text(
            "rax  ·  version ${BuildConfig.VERSION_NAME}",
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.align(Alignment.End),
        )
    }
}

/**
 * The app's name as the cover art has it: lowercase, stacked, mirrored and softly blurred. Only
 * Android 12 and newer can blur; older versions show it sharp.
 */
@Composable
private fun MirroredTitle(modifier: Modifier = Modifier) {
    Text(
        "talk\ntalk",
        style = MaterialTheme.typography.displayMedium,
        lineHeight = 46.sp,
        modifier = modifier
            .graphicsLayer { scaleX = -1f }
            .blur(1.dp, BlurredEdgeTreatment.Unbounded),
    )
}

/** A gain in millibels as dB for display: "6", or "7.5" when it has a fraction. */
fun formatBoost(mb: Int): String =
    if (mb % 100 == 0) (mb / 100).toString() else String.format(Locale.US, "%.1f", mb / 100f)

fun formatDb(db: Float): String =
    when {
        db.isInfinite() || db < -200f -> "muted"
        db > 0f -> String.format(Locale.US, "+%.2f db", db)
        else -> String.format(Locale.US, "%.2f db", db)
    }
