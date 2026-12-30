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
import app.homeserver.configurator.BuildConfig
import app.homeserver.configurator.MainActivity
import app.homeserver.configurator.R
import app.homeserver.configurator.container
import app.homeserver.configurator.core.Net
import app.homeserver.configurator.data.AppSettings
import app.homeserver.configurator.data.BatterySample
import app.homeserver.configurator.update.SelfUpdater
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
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
    private var alerted = false
    private var failingSince: Long? = null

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
            launch { app.refreshRivals() }
            // Osobno, bo gniazdko bez prądu odpowiada dopiero po limicie czasu, a strażnik nie może czekać.
            launch { every(PLUGS_MS, "Tasmota") { app.plugKeeper.check() } }
            launch {
                app.settings.settings.map { it.watchServer && !it.dryRun }.distinctUntilChanged().collectLatest { on ->
                    if (on) {
                        app.server.protect()
                        every(SERVER_MS, "Serwer") { app.serverWatch.check() }
                    }
                }
            }
            launch {
                // Zmiana ustawień działa od razu, bez czekania na kolejny obieg.
                app.settings.settings
                    .map { listOf(it.guard, it.manualOverride, it.backendMode, it.dryRun, it.chargerPlugIp) }
                    .distinctUntilChanged().drop(1).collect {
                        app.chargeController.forgetFailures()
                        runTick()
                    }
            }
            var tick = 0
            while (true) {
                // Przed pierwszą decyzją i potem co godzinę, bo historia przyrasta.
                if (tick++ % LEARN_TICKS == 0) learnSign()
                runTick()
                maintain()
                WatchdogReceiver.schedule(this@BatteryGuardService)
                delay(TICK_MS)
            }
        }
    }

    private suspend fun every(ms: Long, tag: String, work: suspend () -> Unit) {
        while (true) {
            try {
                work()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                app.events.error(tag, "Sprawdzanie: ${e.message ?: e.javaClass.simpleName}")
            }
            delay(ms)
        }
    }

    private suspend fun learnSign() {
        try {
            app.learnCurrentSign()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            app.events.error("Battery Guard", "Odczyt historii baterii: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    private suspend fun runTick() {
        try {
            val status = app.guard.tick()
            val haOnline = app.isHaOnline()
            app.guardStatus.value = status.copy(haOnline = haOnline)
            alertNotCharging(status)
            record(status)
            rescue(status)
            notify(notificationText(status, haOnline, app.settings.settings.value))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            app.events.error("Battery Guard", "Błąd obiegu: ${e.message ?: e.javaClass.simpleName}; włączam ładowanie")
            // Wyjątek stąd zakończyłby pętlę strażnika; nieudane przywrócenie ponowi następny obieg.
            runCatching { app.guard.shutdown() }
        }
    }

    /** Rzadkie sprawdziany sprzętu, uruchamiane bez udziału użytkownika. */
    private suspend fun maintain() {
        val status = app.guardStatus.value
        val s = app.settings.settings.value
        val now = System.currentTimeMillis()
        try {
            if (LevelTest.due(status, s, now)) {
                if (app.root.isRoot()) app.autoTune.levelTest()
            } else if (LevelTest.rehearsalDue(status, s, now)) {
                val ok = app.guard.rehearse() ?: return
                app.settings.update { it.copy(rehearsedAt = now, rehearsalOk = ok) }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            app.events.error("Battery Guard", "Sprawdzian ładowania: ${e.message ?: e.javaClass.simpleName}; włączam ładowanie")
            runCatching { app.guard.shutdown() }
        }
    }

    /** Osobne, głośne powiadomienie: cichy status strażnika łatwo przeoczyć, a serwer zaraz zgaśnie. */
    private fun alertNotCharging(status: GuardStatus) {
        if (status.notCharging == alerted) return
        alerted = status.notCharging
        val manager = getSystemService(NotificationManager::class.java)
        if (!alerted) {
            manager.cancel(ALERT_ID)
        } else if (canNotify()) {
            manager.notify(
                ALERT_ID,
                builder(ALERT_CHANNEL, "Bateria ${level(status)}: ${status.problem ?: "nie ładuje się"}")
                    .setContentTitle("Telefon-serwer się nie ładuje")
                    .setPriority(NotificationCompat.PRIORITY_HIGH)
                    .build(),
            )
        }
    }

    private suspend fun rescue(status: GuardStatus) {
        val now = System.currentTimeMillis()
        failingSince = if (status.notCharging) failingSince ?: now else null
        val s = app.settings.settings.value
        if (!s.rebootRescue || !RebootRescue.due(status, failingSince, s.lastRescueAt, now)) return
        app.settings.update { it.copy(lastRescueAt = now) }
        app.autoTune.reboot("Bateria ${level(status)} i ładowanie nie wraca: uruchamiam telefon ponownie")
    }

    private fun level(status: GuardStatus) = VoltageCheck.levelText(status.reading, app.settings.settings.value.peakMv)

    private suspend fun record(status: GuardStatus) {
        val r = status.reading ?: return
        val percent = r.percent ?: return
        val temperature = r.temperature ?: return
        if ((r.inflowMa ?: 0) > 0 && r.voltageMv in (app.settings.settings.value.peakMv + 10)..5_000) {
            app.settings.update { it.copy(peakMv = r.voltageMv) }
        }
        val now = System.currentTimeMillis()
        if (now - lastSampleAt < SAMPLE_MS) return
        lastSampleAt = now
        app.db.battery().insert(BatterySample(now, percent, temperature, r.currentMa, r.charging, VoltageCheck.realPercent(r, app.settings.settings.value.peakMv)))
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
        val alert = NotificationChannel(ALERT_CHANNEL, "Telefon się nie ładuje", NotificationManager.IMPORTANCE_HIGH).apply {
            description = "Alarm, gdy mimo ponawiania bateria nie przyjmuje prądu"
        }
        getSystemService(NotificationManager::class.java).createNotificationChannels(listOf(channel, alert))
    }

    private fun notification(text: String): Notification = builder(CHANNEL, text)
        .setContentTitle("Battery Guard")
        .setOngoing(true)
        .setSilent(true)
        .setOnlyAlertOnce(true)
        .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
        .build()

    private fun builder(channel: String, text: String): NotificationCompat.Builder {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Builder(this, channel)
            .setSmallIcon(R.drawable.ic_battery)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(open)
    }

    private fun canNotify() = Build.VERSION.SDK_INT < 33 ||
        ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    private fun notify(text: String) {
        if (canNotify()) getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification(text))
    }

    companion object {
        private const val CHANNEL = "battery_guard"
        private const val NOTIFICATION_ID = 1
        private const val ALERT_CHANNEL = "not_charging"
        private const val ALERT_ID = 2
        private const val PLUGS_MS = 3 * 60_000L
        private const val SERVER_MS = 60_000L
        private const val TICK_MS = 15_000L
        private const val LEARN_TICKS = 240
        private const val SAMPLE_MS = 60_000L
        private const val HISTORY_MS = 7 * 24 * 3_600_000L

        fun notificationText(status: GuardStatus, haOnline: Boolean, settings: AppSettings): String {
            val r = status.reading
            val mode = if (settings.dryRun) "dry-run" else status.backend?.label ?: settings.backendMode.label
            val cfg = settings.guard.normalized()
            return buildString {
                append("Bateria: ${VoltageCheck.levelText(r, settings.peakMv)} | ${r?.temperature?.toInt() ?: "?"}°C")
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
            if (intent.action == Intent.ACTION_MY_PACKAGE_REPLACED) {
                context.container.events.info(SelfUpdater.TAG, "Działa wersja ${BuildConfig.VERSION_NAME}")
            }
            BatteryGuardService.sync(context)
            if (intent.action == Intent.ACTION_BOOT_COMPLETED) context.container.autoTune.finishAfterBoot()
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
