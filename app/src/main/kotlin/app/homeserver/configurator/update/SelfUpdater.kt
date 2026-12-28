package app.homeserver.configurator.update

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import androidx.core.content.pm.PackageInfoCompat
import app.homeserver.configurator.BuildConfig
import app.homeserver.configurator.container
import app.homeserver.configurator.core.ActionResult
import app.homeserver.configurator.core.Net
import app.homeserver.configurator.core.fetchText
import app.homeserver.configurator.core.shortMessage
import app.homeserver.configurator.data.EventLog
import app.homeserver.configurator.data.SettingsStore
import app.homeserver.configurator.homedroid.ApkDownloader
import app.homeserver.configurator.homedroid.HomedroidRelease
import app.homeserver.configurator.homedroid.ReleaseAsset
import app.homeserver.configurator.homedroid.ReleaseParser
import app.homeserver.configurator.root.RootExecutor
import app.homeserver.configurator.root.shQuote
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException

/** Aktualizuje tę aplikację z wydań w jej repozytorium na GitHubie. */
class SelfUpdater(
    private val context: Context,
    private val root: RootExecutor,
    private val settings: SettingsStore,
    private val events: EventLog,
    private val http: OkHttpClient = Net.http,
    private val apiBase: String = "https://api.github.com",
) {
    private val lock = Mutex()

    /** @param manual użytkownik stoi przy telefonie, więc bez roota można otworzyć instalator systemowy. */
    suspend fun update(manual: Boolean, progress: (String) -> Unit = {}): ActionResult = lock.withLock {
        val result = try {
            run(manual, progress)
        } catch (e: IOException) {
            ActionResult(false, "Aktualizacja przerwana: ${e.shortMessage()}")
        } catch (_: IllegalArgumentException) {
            ActionResult(false, "GitHub zwrócił nieczytelną odpowiedź")
        }
        if (!result.ok) events.error(TAG, result.message)
        result
    }

    private suspend fun run(manual: Boolean, progress: (String) -> Unit): ActionResult {
        progress("Sprawdzam wydania…")
        val release = latest() ?: return ActionResult(true, "Nie ma jeszcze żadnego wydania aplikacji na GitHubie")
        val current = BuildConfig.VERSION_NAME
        if (!ReleaseParser.isNewer(release.version, current)) return ActionResult(true, "Masz najnowszą wersję ($current)")
        val asset = pickApk(release) ?: return ActionResult(false, "Wydanie ${release.tag} nie ma podpisanego APK")
        if (settings.settings.value.dryRun) return ActionResult(true, "[DRY-RUN] Zainstalowano by wersję ${release.version}")
        val rooted = root.isRoot()
        if (!rooted && !manual) return ActionResult(false, "Jest wersja ${release.version}, ale bez roota trzeba ją zainstalować ręcznie")

        val dir = File(context.cacheDir, "updates").apply { mkdirs() }
        dir.listFiles()?.forEach { it.delete() }
        val apk = File(dir, "update.apk")
        ApkDownloader(http).fetch(release, asset, apk) { text, _ -> progress(text) }

        // Zgodność podpisu sprawdza sam system: aktualizacji z innym kluczem nie przyjmie.
        val info = context.packageManager.getPackageArchiveInfo(apk.path, 0)
        val installed = PackageInfoCompat.getLongVersionCode(context.packageManager.getPackageInfo(context.packageName, 0))
        if (info?.packageName != context.packageName || PackageInfoCompat.getLongVersionCode(info) <= installed) {
            apk.delete()
            return ActionResult(false, "Plik z wydania ${release.tag} nie jest nowszą wersją tej aplikacji")
        }
        if (!rooted) return openInstaller(apk)
        progress("Instaluję ${release.version}, aplikacja uruchomi się ponownie…")
        events.info(TAG, "Instaluję wersję ${release.version}")
        return installWithRoot(apk)
    }

    private suspend fun latest(): HomedroidRelease? {
        val request = Request.Builder().url("$apiBase/repos/${BuildConfig.UPDATE_REPO}/releases/latest")
            .header("Accept", "application/vnd.github+json").header("User-Agent", "homedroid-config").build()
        val response = http.fetchText(request)
        return when (response.code) {
            200 -> ReleaseParser.parse(response.body)
            404 -> null
            else -> throw IOException("GitHub odpowiedział kodem ${response.code}")
        }
    }

    /**
     * System zamyka aplikację w trakcie jej podmiany, dlatego instalację kończy osobny proces roota.
     * Wynik trafia do pliku; po sukcesie nikt go już nie odczyta, bo działa nowa wersja.
     */
    private suspend fun installWithRoot(apk: File): ActionResult {
        val started = root.run(installCommand(apk.absolutePath, apk.length()), 60)
        apk.delete()
        if (!started.ok) return ActionResult(false, "Nie udało się rozpocząć instalacji: ${started.text.take(200)}")
        repeat(60) {
            delay(2_000)
            val text = root.run("cat $RESULT 2>/dev/null").text
            if (text.contains("DONE")) {
                val message = text.substringBefore("DONE").trim()
                return when {
                    message.contains("Success") -> ActionResult(true, "Zainstalowano")
                    message.contains("UPDATE_INCOMPATIBLE") -> ActionResult(false, "Wydanie ma inny podpis niż ta aplikacja; niczego nie zmieniono")
                    else -> ActionResult(false, "Instalacja odrzucona: ${message.take(200)}")
                }
            }
        }
        return ActionResult(false, "Instalacja nie zakończyła się w 2 minuty")
    }

    private fun openInstaller(apk: File): ActionResult {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.files", apk)
        val intent = Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        return try {
            context.startActivity(intent)
            ActionResult(true, "Potwierdź instalację w oknie systemowym")
        } catch (_: ActivityNotFoundException) {
            ActionResult(false, "System nie ma instalatora pakietów")
        }
    }

    companion object {
        const val TAG = "Aktualizacja"
        private const val APK = "/data/local/tmp/hdconfig_update.apk"
        private const val RESULT = "/data/local/tmp/hdconfig_update.log"

        /** Wersja debug z CI ma przypadkowy podpis, więc nadaje się tylko APK release. */
        fun pickApk(release: HomedroidRelease): ReleaseAsset? =
            release.assets.firstOrNull { it.name.endsWith("-release.apk", ignoreCase = true) }

        fun installCommand(source: String, size: Long): String {
            // Część polityk SELinux blokuje odczyt z pliku; strumień omija ten problem.
            val job = "pm install -r $APK > $RESULT 2>&1 || pm install -r -S $size < $APK > $RESULT 2>&1; rm -f $APK; echo DONE >> $RESULT"
            return "rm -f $RESULT; cp ${shQuote(source)} $APK && chmod 644 $APK && { nohup setsid sh -c ${shQuote(job)} >/dev/null 2>&1 & }"
        }
    }
}

/** Sprawdza wydania dwa razy na dobę, także gdy strażnik baterii jest wyłączony. */
class UpdateJob : JobService() {
    private var job: Job? = null

    override fun onStartJob(params: JobParameters): Boolean {
        val app = container
        if (!app.settings.settings.value.autoUpdate) return false
        job = app.scope.launch {
            app.updater.update(manual = false)
            jobFinished(params, false)
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        job?.cancel()
        return true
    }

    companion object {
        private const val ID = 7
        private const val PERIOD_MS = 12 * 3_600_000L

        fun schedule(context: Context) {
            val scheduler = context.getSystemService(JobScheduler::class.java) ?: return
            // Ponowne zaplanowanie zaczynałoby odliczanie od nowa przy każdym otwarciu aplikacji.
            if (scheduler.getPendingJob(ID) != null) return
            scheduler.schedule(
                JobInfo.Builder(ID, ComponentName(context, UpdateJob::class.java))
                    .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                    .setPeriodic(PERIOD_MS)
                    .setPersisted(true)
                    .build(),
            )
        }
    }
}
