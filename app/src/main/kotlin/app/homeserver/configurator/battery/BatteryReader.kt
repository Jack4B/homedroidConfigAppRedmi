package app.homeserver.configurator.battery

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import androidx.core.content.ContextCompat
import kotlin.math.abs

class BatteryReader(private val context: Context) {
    @Volatile private var micro = false

    /** Wynik [CurrentSign.charging]. */
    @Volatile var chargingSign = 0

    fun read(): BatteryReading {
        val intent = ContextCompat.registerReceiver(
            context, null, IntentFilter(Intent.ACTION_BATTERY_CHANGED), ContextCompat.RECEIVER_NOT_EXPORTED,
        ) ?: return BatteryReading(null, null, charging = false, plugged = false)
        val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
        val temp = intent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
        val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
        val raw = context.getSystemService(BatteryManager::class.java)
            ?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW) ?: 0
        if (isMicro(raw)) micro = true
        val reading = BatteryReading(
            percent = if (level >= 0 && scale > 0) level * 100 / scale else null,
            temperature = if (temp == Int.MIN_VALUE) null else temp / 10f,
            charging = status == BatteryManager.BATTERY_STATUS_CHARGING,
            plugged = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0,
            currentMa = toMilliamps(raw, micro),
            voltageMv = intent.getIntExtra(BatteryManager.EXTRA_VOLTAGE, 0),
            discharging = status == BatteryManager.BATTERY_STATUS_DISCHARGING,
            full = status == BatteryManager.BATTERY_STATUS_FULL,
        )
        return CurrentSign.correct(reading, chargingSign)
    }

    companion object {
        /** Żaden telefon nie pobiera 10 A, więc taka liczba to mikroampery. */
        private const val MICRO_FROM = 10_000L

        /**
         * Dokumentacja mówi o µA, ale część jąder zwraca mA. Małych liczb nie da się rozróżnić,
         * dlatego jeden odczyt rozpoznany jako µA przesądza o wszystkich następnych.
         */
        fun toMilliamps(raw: Int, knownMicro: Boolean = false): Int = when {
            raw == Int.MIN_VALUE -> 0
            knownMicro || isMicro(raw) -> raw / 1000
            else -> raw
        }

        fun isMicro(raw: Int) = raw != Int.MIN_VALUE && abs(raw.toLong()) >= MICRO_FROM
    }
}
