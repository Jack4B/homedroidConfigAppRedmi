package app.homeserver.configurator.homedroid

import app.homeserver.configurator.core.AppJson
import app.homeserver.configurator.core.toHex
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import okhttp3.ResponseBody
import retrofit2.Response
import retrofit2.http.GET
import retrofit2.http.Headers
import java.io.File
import java.security.MessageDigest

@Serializable
data class ReleaseAsset(
    val name: String,
    val size: Long = 0,
    @SerialName("browser_download_url") val url: String,
    /** GitHub podaje tu `sha256:<hex>`; starsze wydania nie mają tego pola. */
    val digest: String? = null,
)

@Serializable
data class HomedroidRelease(
    @SerialName("tag_name") val tag: String,
    val name: String? = null,
    @SerialName("published_at") val publishedAt: String? = null,
    val assets: List<ReleaseAsset> = emptyList(),
) {
    val version: String get() = tag.removePrefix("v")
}

interface GitHubApi {
    @Headers("Accept: application/vnd.github+json", "User-Agent: homedroid-config")
    @GET("repos/sudiptacmd/homedroid/releases/latest")
    suspend fun latest(): Response<ResponseBody>
}

object ReleaseParser {
    private val knownAbis = listOf("arm64-v8a", "armeabi-v7a", "x86_64", "x86")

    fun parse(json: String): HomedroidRelease = AppJson.decodeFromString(HomedroidRelease.serializer(), json)

    /** ABI urządzenia w kolejności preferencji, potem paczka uniwersalna; nigdy obca architektura. */
    fun selectApk(release: HomedroidRelease, abis: List<String>): ReleaseAsset? {
        val apks = release.assets.filter { it.name.endsWith(".apk", ignoreCase = true) }
        for (abi in abis) apks.firstOrNull { abiOf(it.name) == abi }?.let { return it }
        return apks.firstOrNull { it.name.contains("universal", ignoreCase = true) }
            ?: apks.singleOrNull()?.takeIf { abiOf(it.name) == null }
    }

    private fun abiOf(name: String): String? = knownAbis.firstOrNull { name.contains(it, ignoreCase = true) }

    fun checksumAsset(release: HomedroidRelease): ReleaseAsset? =
        release.assets.firstOrNull { it.name.equals("SHA256SUMS", ignoreCase = true) }
            ?: release.assets.firstOrNull { it.name.equals("SHA256SUMS.txt", ignoreCase = true) }

    /** Porównuje kolejne człony liczbowe; sufiks (`-beta`) jest starszy od wydania bez sufiksu. */
    fun isNewer(candidate: String, installed: String): Boolean {
        fun split(v: String): Pair<List<Int>, Boolean> {
            val clean = v.trim().removePrefix("v")
            val core = clean.substringBefore('-').substringBefore('+')
            return core.split('.').map { it.filter(Char::isDigit).toIntOrNull() ?: 0 } to clean.contains('-')
        }
        val (a, aPre) = split(candidate)
        val (b, bPre) = split(installed)
        for (i in 0 until maxOf(a.size, b.size)) {
            val d = a.getOrElse(i) { 0 } - b.getOrElse(i) { 0 }
            if (d != 0) return d > 0
        }
        return !aPre && bPre
    }
}

object Sha256Sums {
    private val line = Regex("""^([0-9a-fA-F]{64})\s+\*?(.+)$""")

    /** Format `sha256sum`: suma, odstęp, opcjonalna gwiazdka trybu binarnego, nazwa pliku. */
    fun parse(text: String): Map<String, String> = text.lineSequence()
        .mapNotNull { line.matchEntire(it.trim()) }
        .associate { it.groupValues[2].trim().substringAfterLast('/') to it.groupValues[1].lowercase() }

    fun hash(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(1 shl 16)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                md.update(buffer, 0, n)
            }
        }
        return md.digest().toHex()
    }

    /** Kasuje plik, jeśli suma się nie zgadza. */
    fun verifyOrDelete(file: File, expected: String): Boolean {
        val ok = expected.length == 64 && hash(file).equals(expected, ignoreCase = true)
        if (!ok) file.delete()
        return ok
    }
}
