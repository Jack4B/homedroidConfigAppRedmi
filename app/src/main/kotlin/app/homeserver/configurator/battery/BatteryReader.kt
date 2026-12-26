package app.homeserver.configurator.battery

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import androidx.core.content.ContextCompat
import kotlin.math.abs

class BatteryReader(private val context: Context) {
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
        return BatteryReading(
            percent = if (level >= 0 && scale > 0) level * 100 / scale else null,
            temperature = if (temp == Int.MIN_VALUE) null else temp / 10f,
            charging = status == BatteryManager.BATTERY_STATUS_CHARGING,
            plugged = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0,
            currentMa = toMilliamps(raw),
            voltageMv = intent.getIntExtra(BatteryManager.EXTRA_VOLTAGE, 0),
        )
    }

    companion object {
        /** Dokumentacja mówi o µA, ale część jąder zwraca mA. */
        fun toMilliamps(raw: Int): Int = when {
            raw == Int.MIN_VALUE -> 0
            abs(raw.toLong()) >= 15_000 -> raw / 1000
            else -> raw
        }
    }
}
