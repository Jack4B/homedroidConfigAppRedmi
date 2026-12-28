package app.homeserver.configurator.homedroid

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.core.content.FileProvider
import androidx.core.content.IntentCompat
import androidx.core.content.pm.PackageInfoCompat
import androidx.core.net.toUri
import app.homeserver.configurator.container
import app.homeserver.configurator.core.ActionResult
import app.homeserver.configurator.core.Net
import app.homeserver.configurator.core.await
import app.homeserver.configurator.core.shortMessage
import app.homeserver.configurator.data.EventLog
import app.homeserver.configurator.data.SettingsStore
import app.homeserver.configurator.root.RootExecutor
import app.homeserver.configurator.root.shQuote
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Request
import retrofit2.Retrofit
import java.io.File
import java.io.IOException
import java.text.DateFormat
import java.util.Date
import java.util.concurrent.TimeUnit

data class InstalledHomedroid(val packageName: String, val versionName: String, val versionCode: Long)

data class HomedroidState(
    val installed: InstalledHomedroid? = null,
    val latest: HomedroidRelease? = null,
    val checking: Boolean = false,
    /** Etap instalacji pokazywany użytkownikowi; `null`, gdy nic nie trwa. */
    val step: String? = null,
    val progress: Float? = null,
    val message: ActionResult? = null,
) {
    val updateAvailable: Boolean
        get() = latest != null && (installed == null || ReleaseParser.isNewer(latest.version, installed.versionName))
}

class HomedroidManager(
    private val context: Context,
    private val scope: CoroutineScope,
    private val root: RootExecutor,
    private val settings: SettingsStore,
    private val events: EventLog,
) {
    private val _state = MutableStateFlow(HomedroidState())
    val state: StateFlow<HomedroidState> = _state.asStateFlow()

    private val api = Retrofit.Builder().baseUrl("https://api.github.com/").client(Net.http).build()
        .create(GitHubApi::class.java)
    private val downloader = Net.http.newBuilder().readTimeout(60, TimeUnit.SECONDS).build()
    private var installJob: Job? = null

    /**
     * Nazwa pakietu Homedroida nie jest wpisana na sztywno: pewną nazwę daje manifest pobranego
     * APK, a dopóki go nie ma, szukamy aplikacji z ikoną podpisaną „Homedroid”.
     */
    fun refreshInstalled() {
        val pm = context.packageManager
        val name = settings.settings.value.homedroidPackage?.takeIf { packageInfo(it) != null } ?: findByLabel(pm)
        val info = name?.let(::packageInfo)
        _state.update {
            it.copy(installed = info?.let { i ->
                InstalledHomedroid(i.packageName, i.versionName.orEmpty(), PackageInfoCompat.getLongVersionCode(i))
            })
        }
    }

    private fun findByLabel(pm: PackageManager): String? {
        val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        return pm.queryIntentActivities(launcher, 0)
            .filter { it.activityInfo.packageName != context.packageName }
            .firstOrNull { it.loadLabel(pm).toString().trim().equals("homedroid", ignoreCase = true) }
            ?.activityInfo?.packageName
    }

    private fun packageInfo(name: String): PackageInfo? = try {
        context.packageManager.getPackageInfo(name, 0)
    } catch (_: PackageManager.NameNotFoundException) {
        null
    }

    fun checkForUpdates() {
        if (_state.value.checking) return
        _state.update { it.copy(checking = true, message = null) }
        scope.launch {
            val error = fetchLatest()
            _state.update { it.copy(checking = false, message = error) }
        }
    }

    private suspend fun fetchLatest(): ActionResult? = try {
        val response = api.latest()
        val limited = response.code() == 429 || (response.code() == 403 && response.headers()["X-RateLimit-Remaining"] == "0")
        when {
            response.isSuccessful -> {
                val body = withContext(Dispatchers.IO) { response.body()?.string().orEmpty() }
                _state.update { it.copy(latest = ReleaseParser.parse(body)) }
                null
            }
            limited -> {
                val reset = response.headers()["X-RateLimit-Reset"]?.toLongOrNull()
                val at = reset?.let { " Spróbuj po ${DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(it * 1000))}." }
                ActionResult(false, "Limit zapytań GitHuba wyczerpany.${at.orEmpty()}")
            }
            else -> ActionResult(false, "GitHub odpowiedział kodem ${response.code()}")
        }
    } catch (e: IOException) {
        ActionResult(false, "Brak połączenia z GitHubem: ${e.shortMessage()}")
    } catch (_: IllegalArgumentException) {
        ActionResult(false, "GitHub zwrócił nieczytelną odpowiedź")
    }

    fun install() {
        if (installJob?.isActive == true) return
        installJob = scope.launch {
            step("Sprawdzanie najnowszego wydania")
            val result = try {
                fetchLatest() ?: runInstall()
            } catch (e: CancellationException) {
                _state.update { it.copy(step = null, progress = null) }
                throw e
            } catch (e: IOException) {
                ActionResult(false, "Instalacja przerwana: ${e.shortMessage()}")
            }
            if (result.ok) events.info("Homedroid", result.message) else events.error("Homedroid", result.message)
            refreshInstalled()
            _state.update { it.copy(step = null, progress = null, message = result) }
        }
    }

    fun cancelInstall() {
        installJob?.cancel()
    }

    fun postResult(result: ActionResult) {
        refreshInstalled()
        _state.update { it.copy(message = result) }
    }

    private suspend fun runInstall(): ActionResult {
        val release = _state.value.latest ?: return ActionResult(false, "Brak danych o wydaniu")
        val asset = ReleaseParser.selectApk(release, Build.SUPPORTED_ABIS.toList())
            ?: return ActionResult(false, "Wydanie ${release.tag} nie ma APK dla ${Build.SUPPORTED_ABIS.firstOrNull()}")

        if (settings.settings.value.dryRun) {
            for (i in 1..10) {
                step("[DRY-RUN] Pobieranie ${asset.name}", i / 10f)
                delay(120)
            }
            return ActionResult(true, "[DRY-RUN] Pobrano by, zweryfikowano i zainstalowano ${asset.name}. Nic nie zmieniono.")
        }

        step("Pobieranie sumy SHA-256")
        val expected = expectedHash(release, asset)
            ?: return ActionResult(false, "Wydanie nie zawiera sumy SHA-256 dla ${asset.name}; instalacja zablokowana")
        val dir = File(context.cacheDir, "homedroid").apply { mkdirs() }
        dir.listFiles()?.forEach { it.delete() }
        val apk = File(dir, "homedroid.apk")
        try {
            download(asset, apk)
            step("Weryfikacja SHA-256")
            if (!withContext(Dispatchers.IO) { Sha256Sums.verifyOrDelete(apk, expected) }) {
                return ActionResult(false, "Suma SHA-256 się nie zgadza. Plik usunięto, niczego nie zainstalowano.")
            }
        } catch (e: Exception) {
            apk.delete()
            throw e
        }
        context.packageManager.getPackageArchiveInfo(apk.path, 0)?.packageName?.let { name ->
            settings.update { it.copy(homedroidPackage = name) }
        } ?: return ActionResult(false, "Pobrany plik nie jest poprawnym APK")

        if (root.isRoot()) {
            step("Cicha instalacja (root)")
            val silent = installWithRoot(apk)
            if (silent.ok) {
                apk.delete()
                return ActionResult(true, "Zainstalowano Homedroida ${release.version}")
            }
            events.error("Homedroid", "pm install: ${silent.message}; używam instalatora systemowego")
        }
        step("Instalator systemowy")
        return withContext(Dispatchers.IO) { installWithSystem(apk) }
    }

    private suspend fun expectedHash(release: HomedroidRelease, asset: ReleaseAsset): String? {
        val sums = ReleaseParser.checksumAsset(release)
        val listed = sums?.let {
            downloader.newCall(Request.Builder().url(it.url).build()).await().use { r ->
                if (!r.isSuccessful) throw IOException("SHA256SUMS: HTTP ${r.code}")
                withContext(Dispatchers.IO) { Sha256Sums.parse(r.body?.string().orEmpty())[asset.name] }
            }
        }
        val api = asset.digest?.removePrefix("sha256:")?.takeIf { it.length == 64 }
        // Gdy są oba źródła, muszą mówić to samo.
        if (listed != null && api != null && !listed.equals(api, ignoreCase = true)) {
            throw IOException("SHA256SUMS i GitHub API podają różne sumy dla ${asset.name}")
        }
        return listed ?: api
    }

    private suspend fun download(asset: ReleaseAsset, target: File) = withContext(Dispatchers.IO) {
        downloader.newCall(Request.Builder().url(asset.url).build()).await().use { response ->
            val body = response.body
            if (!response.isSuccessful || body == null) throw IOException("Pobieranie: HTTP ${response.code}")
            val total = body.contentLength().takeIf { it > 0 } ?: asset.size
            var done = 0L
            var shown = -1
            body.byteStream().use { input ->
                target.outputStream().use { output ->
                    val buffer = ByteArray(1 shl 16)
                    while (true) {
                        ensureActive()
                        val n = input.read(buffer)
                        if (n < 0) break
                        output.write(buffer, 0, n)
                        done += n
                        val percent = if (total > 0) (done * 100 / total).toInt() else 0
                        if (percent != shown) {
                            shown = percent
                            step("Pobieranie ${asset.name} (${done shr 20} z ${total shr 20} MB)", percent / 100f)
                        }
                    }
                }
            }
        }
    }

    private companion object {
        const val INSTALL_TIMEOUT_S = 600L
    }

    private suspend fun installWithRoot(apk: File): ActionResult {
        // system_server nie czyta cache aplikacji, stąd kopia w /data/local/tmp.
        val tmp = "/data/local/tmp/hdconfig_homedroid.apk"
        val src = shQuote(apk.absolutePath)
        val direct = root.run("cp $src $tmp && chmod 644 $tmp && pm install -r $tmp; rc=\$?; rm -f $tmp; (exit \$rc)", INSTALL_TIMEOUT_S)
        if (direct.ok && direct.text.contains("Success")) return ActionResult(true, "OK")
        // Część polityk SELinux blokuje odczyt z pliku; strumień omija ten problem.
        val stream = root.run("cat $src | pm install -S ${apk.length()} -r", INSTALL_TIMEOUT_S)
        if (stream.ok && stream.text.contains("Success")) return ActionResult(true, "OK")
        return ActionResult(false, stream.text.ifEmpty { direct.text }.take(200))
    }

    private fun installWithSystem(apk: File): ActionResult {
        if (!context.packageManager.canRequestPackageInstalls()) {
            start(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, "package:${context.packageName}".toUri()))
            return ActionResult(false, "Zezwól tej aplikacji na instalowanie i naciśnij przycisk ponownie")
        }
        return try {
            val installer = context.packageManager.packageInstaller
            val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
            val id = installer.createSession(params)
            installer.openSession(id).use { session ->
                session.openWrite("homedroid", 0, apk.length()).use { out ->
                    apk.inputStream().use { it.copyTo(out) }
                    session.fsync(out)
                }
                val callback = PendingIntent.getBroadcast(
                    context, id, Intent(context, InstallResultReceiver::class.java),
                    PendingIntent.FLAG_UPDATE_CURRENT or if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0,
                )
                session.commit(callback.intentSender)
            }
            ActionResult(true, "Potwierdź instalację w oknie systemowym")
        } catch (e: Exception) {
            events.error("Homedroid", "PackageInstaller: ${e.shortMessage()}")
            val uri: Uri = FileProvider.getUriForFile(context, "${context.packageName}.files", apk)
            start(
                Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive")
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION),
            )
            ActionResult(true, "Potwierdź instalację w oknie systemowym")
        }
    }

    // --- Checklista po instalacji ---

    fun isIgnoringDoze(packageName: String): Boolean =
        context.getSystemService(PowerManager::class.java)?.isIgnoringBatteryOptimizations(packageName) == true

    suspend fun disableDoze(): ActionResult {
        val packages = listOfNotNull(context.packageName, _state.value.installed?.packageName)
        if (settings.settings.value.dryRun) return ActionResult(true, "[DRY-RUN] Wyłączono by Doze dla: ${packages.joinToString()}")
        if (root.isRoot()) {
            val ok = packages.map { root.run("dumpsys deviceidle whitelist +${shQuote(it)}").ok }.all { it }
            if (ok) return ActionResult(true, "Doze wyłączone dla: ${packages.joinToString()}")
        }
        start(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        return ActionResult(false, "Ustaw „Bez ograniczeń” dla Homedroida i tej aplikacji na liście systemowej")
    }

    fun open(): Boolean {
        val name = _state.value.installed?.packageName ?: return false
        val intent = context.packageManager.getLaunchIntentForPackage(name) ?: return false
        return start(intent)
    }

    private fun start(intent: Intent): Boolean = try {
        context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        true
    } catch (_: android.content.ActivityNotFoundException) {
        false
    }

    private fun step(text: String, progress: Float? = null) =
        _state.update { it.copy(step = text, progress = progress, message = null) }
}

class InstallResultReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                val confirm = IntentCompat.getParcelableExtra(intent, Intent.EXTRA_INTENT, Intent::class.java) ?: return
                context.startActivity(confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
            PackageInstaller.STATUS_SUCCESS ->
                context.container.homedroid.postResult(ActionResult(true, "Homedroid zainstalowany"))
            else -> {
                val reason = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE).orEmpty()
                context.container.homedroid.postResult(ActionResult(false, "Instalacja nieudana: $reason"))
            }
        }
    }
}
