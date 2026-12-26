package app.homeserver.configurator.battery

import android.Manifest
import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import app.homeserver.configurator.AppContainer
import app.homeserver.configurator.MainActivity
import app.homeserver.configurator.R
import app.homeserver.configurator.container
import app.homeserver.configurator.core.Net
import app.homeserver.configurator.data.AppSettings
import app.homeserver.configurator.data.BatterySample
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull

class BatteryGuardService : LifecycleService() {
    private lateinit var app: AppContainer
    private var wakeLock: PowerManager.WakeLock? = null
    private var loop: Job? = null
    /** `false`, gdy pętla służy tylko do przywrócenia ładowania po wyłączeniu strażnika. */
    private var guarding = false
    private var lastSampleAt = 0L

    override fun onCreate() {
        super.onCreate()
        app = container
        createChannel()
        // Usługa działa na telefonie-serwerze stale podłączonym do zasilania; bez blokady
        // uśpienia procesor zasnąłby w trakcie pauzy i przegapił próg wznowienia.
        wakeLock = getSystemService(PowerManager::class.java)
            ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "HomedroidConfig:guard")
            ?.apply { setReferenceCounted(false) }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        val type = if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0
        ServiceCompat.startForeground(this, NOTIFICATION_ID, notification("Uruchamianie strażnika baterii…"), type)

        if (!app.settings.settings.value.guardEnabled) {
            guarding = false
            // Usługa wywołana tylko po to, by oddać ładowanie systemowi.
            loop?.cancel()
            loop = lifecycleScope.launch(Dispatchers.IO) {
                // Gniazdko mogło chwilowo zniknąć z sieci; bez ponawiania telefon by się rozładował.
                while (!app.guard.shutdown()) {
                    notify("Nie udało się włączyć ładowania, ponawiam…")
                    delay(TICK_MS)
                }
                stopSelf()
            }
            return START_NOT_STICKY
        }
        if (!guarding || loop?.isActive != true) {
            loop?.cancel()
            startLoop()
        }
        return START_STICKY
    }

    @Suppress("WakelockTimeout") // celowo bez limitu; zwalniana w onDestroy
    private fun startLoop() {
        guarding = true
        wakeLock?.acquire()
        app.events.info("Battery Guard", "Strażnik uruchomiony")
        loop = lifecycleScope.launch(Dispatchers.IO) {
            launch {
                // Zmiana ustawień działa od razu, bez czekania na kolejny obieg.
                app.settings.settings
                    .map { listOf(it.guard, it.manualOverride, it.backendMode, it.dryRun, it.chargerPlugIp) }
                    .distinctUntilChanged().drop(1).collect {
                        app.chargeController.forgetFailures()
                        runTick()
                    }
            }
            while (true) {
                runTick()
                WatchdogReceiver.schedule(this@BatteryGuardService)
                delay(TICK_MS)
            }
        }
    }

    private suspend fun runTick() {
        try {
            val status = app.guard.tick()
            val haOnline = app.isHaOnline()
            app.guardStatus.value = status.copy(haOnline = haOnline)
            record(status)
            notify(notificationText(status, haOnline, app.settings.settings.value))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            app.events.error("Battery Guard", "Błąd obiegu: ${e.message ?: e.javaClass.simpleName}; włączam ładowanie")
            app.guard.shutdown()
        }
    }

    private suspend fun record(status: GuardStatus) {
        val r = status.reading ?: return
        val percent = r.percent ?: return
        val temperature = r.temperature ?: return
        val now = System.currentTimeMillis()
        if (now - lastSampleAt < SAMPLE_MS) return
        lastSampleAt = now
        app.db.battery().insert(BatterySample(now, percent, temperature, r.currentMa, r.charging))
        app.db.battery().prune(now - HISTORY_MS)
    }

    override fun onDestroy() {
        loop?.cancel()
        // Proces może zniknąć zaraz po powrocie z tej metody, dlatego czekamy (z limitem).
        runBlocking(Dispatchers.IO) { withTimeoutOrNull(4_000) { app.guard.shutdown() } }
        app.guardStatus.value = GuardStatus()
        app.events.info("Battery Guard", "Strażnik zatrzymany")
        if (wakeLock?.isHeld == true) wakeLock?.release()
        super.onDestroy()
    }

    private fun createChannel() {
        val channel = NotificationChannel(CHANNEL, "Battery Guard", NotificationManager.IMPORTANCE_LOW).apply {
            description = "Stały status strażnika ładowania"
            setShowBadge(false)
        }
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    private fun notification(text: String): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_battery)
            .setContentTitle("Battery Guard")
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(open)
            .setOngoing(true)
            .setSilent(true)
            .setOnlyAlertOnce(true)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }

    private fun notify(text: String) {
        val allowed = Build.VERSION.SDK_INT < 33 ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        if (allowed) getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification(text))
    }

    companion object {
        private const val CHANNEL = "battery_guard"
        private const val NOTIFICATION_ID = 1
        private const val TICK_MS = 15_000L
        private const val SAMPLE_MS = 60_000L
        private const val HISTORY_MS = 7 * 24 * 3_600_000L

        fun notificationText(status: GuardStatus, haOnline: Boolean, settings: AppSettings): String {
            val r = status.reading
            val mode = if (settings.dryRun) "dry-run" else status.backend?.label ?: settings.backendMode.label
            val cfg = settings.guard.normalized()
            return buildString {
                append("Bateria: ${r?.percent ?: "?"}% | ${r?.temperature?.toInt() ?: "?"}°C")
                append(" | Tryb: $mode (${cfg.startPercent}–${cfg.stopPercent}%)")
                append(" | HA: ${if (haOnline) "OK" else "brak"}")
                status.problem?.let { append(" | $it") }
            }
        }

        /** Uruchamia strażnika albo, gdy jest wyłączony, jednorazowe przywrócenie ładowania. */
        fun sync(context: Context) {
            val app = context.container
            val enabled = app.settings.settings.value.guardEnabled
            val intent = Intent(context, BatteryGuardService::class.java)
            if (!enabled) WatchdogReceiver.cancel(context)
            if (!enabled && !app.chargeController.hasPendingRestore()) {
                context.stopService(intent)
                return
            }
            try {
                ContextCompat.startForegroundService(context, intent)
            } catch (e: IllegalStateException) {
                // Android 12+ blokuje start z tła, dopóki aplikacja nie jest zwolniona z Doze.
                app.events.error("Battery Guard", "System zablokował start w tle; wyłącz optymalizację baterii dla aplikacji")
            }
        }
    }
}

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED || intent.action == Intent.ACTION_MY_PACKAGE_REPLACED) {
            BatteryGuardService.sync(context)
        }
    }
}

/** Alarm odświeżany w każdym obiegu; odpala się tylko wtedy, gdy pętla strażnika zamilknie. */
class WatchdogReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) = BatteryGuardService.sync(context)

    companion object {
        private const val DELAY_MS = 5 * 60_000L

        private fun pending(context: Context) = PendingIntent.getBroadcast(
            context, 1, Intent(context, WatchdogReceiver::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        fun schedule(context: Context) {
            context.getSystemService(AlarmManager::class.java)?.setAndAllowWhileIdle(
                AlarmManager.ELAPSED_REALTIME_WAKEUP, SystemClock.elapsedRealtime() + DELAY_MS, pending(context),
            )
        }

        fun cancel(context: Context) {
            context.getSystemService(AlarmManager::class.java)?.cancel(pending(context))
        }
    }
}
