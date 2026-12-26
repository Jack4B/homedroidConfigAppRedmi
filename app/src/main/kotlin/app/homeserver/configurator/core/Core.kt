package app.homeserver.configurator.core

import kotlinx.serialization.json.Json
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArraySet

val AppJson = Json {
    ignoreUnknownKeys = true
    isLenient = true
    encodeDefaults = true
    explicitNulls = false
}

fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }

fun String.hexToBytes(): ByteArray {
    require(length % 2 == 0) { "Nieparzysta długość hex" }
    return ByteArray(length / 2) { substring(it * 2, it * 2 + 2).toInt(16).toByte() }
}

fun digest(algorithm: String, data: ByteArray): ByteArray = MessageDigest.getInstance(algorithm).digest(data)

/** Wynik akcji pokazywany użytkownikowi (zielony/czerwony status). */
data class ActionResult(val ok: Boolean, val message: String)

/**
 * Usuwa sekrety z tekstu, zanim trafi on do dziennika, raportu albo komunikatu błędu.
 * Znane wartości rejestruje magazyn sekretów; wzorce łapią resztę.
 */
object Redactor {
    private const val MASK = "•••"
    private val known = CopyOnWriteArraySet<String>()
    private val patterns = listOf(
        Regex("""(?i)(://[^/\s:@]*:)[^@\s/]+(@)""") to "$1$MASK$2",
        Regex("""(?i)(MqttPassword\s+|WebPassword\s+)[^;\s]+""") to "$1$MASK",
        Regex("""(?i)(Bearer\s+)[\w.\-]+""") to "$1$MASK",
        Regex("""(?i)((?:password|passwd|token|secret|local_?key|pass)["']?\s*[=:]\s*["']?)[^&\s"',;]+""") to "$1$MASK",
        Regex("""(?i)(/api/webhook/)[^\s/?"]+""") to "$1$MASK",
    )

    fun register(secret: String?) {
        // Krótkie wartości maskowałyby przypadkowe fragmenty zwykłego tekstu.
        if (secret != null && secret.length >= 6) known.add(secret)
    }

    fun clean(text: String): String {
        var out = text
        known.sortedByDescending { it.length }.forEach { out = out.replace(it, MASK) }
        patterns.forEach { (regex, replacement) -> out = regex.replace(out, replacement) }
        return out
    }
}
