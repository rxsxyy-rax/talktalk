package org.rax.talktalk

/**
 * The amplifier setting remembered for one output device. The app saves it whenever the amplifier
 * is changed by hand while that device is the output, and restores it when output switches back.
 */
data class DeviceProfile(val ampOn: Boolean, val gainMb: Int = 0) {
    /** For display: "amp on, +8 db" or "amp off". */
    val summary: String get() = if (ampOn) "amp on, +${formatBoost(gainMb)} db" else "amp off"

    /** As stored: the gain in millibels, or -1 for amp off. */
    fun encode(): Int = if (ampOn) gainMb else -1

    companion object {
        /** What a device gets before anything is remembered for it. */
        val OFF = DeviceProfile(ampOn = false)

        fun decode(stored: Int) = if (stored < 0) OFF else DeviceProfile(ampOn = true, gainMb = stored)
    }
}
