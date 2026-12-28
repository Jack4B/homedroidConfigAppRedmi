package app.homeserver.configurator.homedroid

import app.homeserver.configurator.core.Net
import app.homeserver.configurator.core.await
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

/** Pobiera APK z wydania GitHuba. Plik zostaje na dysku tylko wtedy, gdy zgadza się suma SHA-256. */
class ApkDownloader(private val client: OkHttpClient = Net.http.newBuilder().readTimeout(60, TimeUnit.SECONDS).build()) {
    suspend fun fetch(
        release: HomedroidRelease,
        asset: ReleaseAsset,
        target: File,
        step: (String, Float?) -> Unit = { _, _ -> },
    ) {
        step("Pobieranie sumy SHA-256", null)
        val expected = expectedHash(release, asset)
            ?: throw IOException("wydanie nie zawiera sumy SHA-256 dla ${asset.name}")
        try {
            download(asset, target, step)
            step("Weryfikacja SHA-256", null)
            if (!withContext(Dispatchers.IO) { Sha256Sums.verifyOrDelete(target, expected) }) {
                throw IOException("suma SHA-256 się nie zgadza, plik usunięto")
            }
        } catch (e: Exception) {
            target.delete()
            throw e
        }
    }

    private suspend fun expectedHash(release: HomedroidRelease, asset: ReleaseAsset): String? {
        val sums = ReleaseParser.checksumAsset(release)
        val listed = sums?.let {
            client.newCall(Request.Builder().url(it.url).build()).await().use { r ->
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

    private suspend fun download(asset: ReleaseAsset, target: File, step: (String, Float?) -> Unit) = withContext(Dispatchers.IO) {
        client.newCall(Request.Builder().url(asset.url).build()).await().use { response ->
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
}
