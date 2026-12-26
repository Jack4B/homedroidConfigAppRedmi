package app.homeserver.configurator.scan

import android.annotation.SuppressLint
import app.homeserver.configurator.core.AppJson
import app.homeserver.configurator.core.digest
import app.homeserver.configurator.core.hexToBytes
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import java.nio.ByteBuffer
import java.security.GeneralSecurityException
import java.security.SecureRandom
import java.util.UUID
import java.util.zip.CRC32
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

data class YeelightInfo(
    val id: String,
    val ip: String,
    val port: Int,
    val model: String,
    val name: String,
    val on: Boolean,
    val brightness: Int?,
    val supports: Set<String>,
)

object YeelightSsdp {
    const val GROUP = "239.255.255.250"
    const val PORT = 1982
    val search: ByteArray =
        "M-SEARCH * HTTP/1.1\r\nHOST: $GROUP:$PORT\r\nMAN: \"ssdp:discover\"\r\nST: wifi_bulb\r\n".toByteArray()

    fun parse(packet: String): YeelightInfo? {
        val headers = packet.lineSequence().drop(1).mapNotNull { line ->
            val i = line.indexOf(':')
            if (i <= 0) null else line.take(i).trim().lowercase() to line.substring(i + 1).trim()
        }.toMap()
        val location = headers["location"]?.takeIf { it.startsWith("yeelight://") } ?: return null
        val host = location.removePrefix("yeelight://").substringBefore('/')
        val id = headers["id"]?.takeIf { it.isNotEmpty() } ?: return null
        return YeelightInfo(
            id = id,
            ip = host.substringBefore(':'),
            port = host.substringAfter(':', "").toIntOrNull() ?: 55443,
            model = headers["model"].orEmpty(),
            name = headers["name"].orEmpty(),
            on = headers["power"] == "on",
            brightness = headers["bright"]?.toIntOrNull(),
            supports = headers["support"].orEmpty().split(' ').filter { it.isNotEmpty() }.toSet(),
        )
    }
}

data class TuyaInfo(val gwId: String, val ip: String?, val productKey: String?, val version: String?)

/**
 * Rozgłoszenia urządzeń Tuya: 6666 jawny JSON (3.1), 6667 AES-ECB (3.3/3.4),
 * ramki 0x6699 z AES-GCM (3.5). Klucz rozgłoszeń jest wspólny i publicznie znany;
 * nie ma nic wspólnego z `local_key` urządzenia.
 */
object TuyaUdp {
    private const val PREFIX_55AA = 0x000055AA
    private const val PREFIX_6699 = 0x00006699
    private const val SUFFIX_6699 = 0x00009966
    private const val REQ_DEVINFO = 0x25
    private val key = SecretKeySpec(digest("MD5", "yGAdlopoPVldABfn".toByteArray()), "AES")

    fun parse(packet: ByteArray): TuyaInfo? {
        if (packet.size < 24) return null
        val json = try {
            when (ByteBuffer.wrap(packet).int) {
                PREFIX_55AA -> decode55aa(packet)
                PREFIX_6699 -> decode6699(packet)
                else -> null
            }
        } catch (_: GeneralSecurityException) {
            null
        } catch (_: RuntimeException) {
            null // uszkodzona ramka z sieci
        } ?: return null
        return fromJson(json)
    }

    @SuppressLint("GetInstance") // ECB narzuca protokół Tuya; to odczyt cudzych rozgłoszeń, nie ochrona danych
    private fun decode55aa(packet: ByteArray): String? {
        val end = packet.size - 8 // CRC + sufiks
        // Kod powrotu (4 B) bywa pomijany, stąd dwa możliwe początki danych.
        for (start in intArrayOf(20, 16)) {
            if (end <= start) continue
            val payload = packet.copyOfRange(start, end)
            jsonPart(payload)?.let { return it }
            if (payload.size % 16 == 0) {
                val plain = try {
                    Cipher.getInstance("AES/ECB/PKCS5Padding").run {
                        init(Cipher.DECRYPT_MODE, key)
                        doFinal(payload)
                    }
                } catch (_: GeneralSecurityException) {
                    continue
                }
                jsonPart(plain)?.let { return it }
            }
        }
        return null
    }

    private fun decode6699(packet: ByteArray): String? {
        val iv = packet.copyOfRange(18, 30)
        val sealed = packet.copyOfRange(30, packet.size - 4)
        val plain = Cipher.getInstance("AES/GCM/NoPadding").run {
            init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
            updateAAD(packet, 4, 14)
            doFinal(sealed)
        }
        return jsonPart(plain)
    }

    private fun jsonPart(data: ByteArray): String? {
        val text = String(data, Charsets.UTF_8)
        val start = text.indexOf('{').takeIf { it in 0..8 } ?: return null
        val end = text.lastIndexOf('}')
        return if (end > start) text.substring(start, end + 1) else null
    }

    private fun fromJson(json: String): TuyaInfo? {
        val obj: JsonObject = AppJson.parseToJsonElement(json).jsonObject
        fun str(name: String) = (obj[name] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
        val id = str("gwId") ?: return null
        return TuyaInfo(id, str("ip"), str("productKey"), str("version"))
    }

    /** Zapytanie, na które urządzenia 3.5 odpowiadają na port 7000 nadawcy. */
    fun discoveryRequest(myIp: String): ByteArray =
        frame6699(REQ_DEVINFO, """{"from":"app","ip":"$myIp"}""".toByteArray())

    internal fun frame6699(command: Int, payload: ByteArray): ByteArray {
        val iv = ByteArray(12).also { SecureRandom().nextBytes(it) }
        val header = ByteBuffer.allocate(18).putInt(PREFIX_6699).putShort(0).putInt(1).putInt(command)
            .putInt(iv.size + payload.size + 16).array()
        val sealed = Cipher.getInstance("AES/GCM/NoPadding").run {
            init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, iv))
            updateAAD(header, 4, 14)
            doFinal(payload)
        }
        return header + iv + sealed + ByteBuffer.allocate(4).putInt(SUFFIX_6699).array()
    }

    @SuppressLint("GetInstance")
    internal fun frame55aa(payload: ByteArray, encrypt: Boolean): ByteArray {
        val data = if (!encrypt) payload else Cipher.getInstance("AES/ECB/PKCS5Padding").run {
            init(Cipher.ENCRYPT_MODE, key)
            doFinal(payload)
        }
        val body = ByteBuffer.allocate(20 + data.size).putInt(PREFIX_55AA).putInt(0).putInt(0x13)
            .putInt(data.size + 12).putInt(0).put(data).array()
        val crc = CRC32().apply { update(body) }.value.toInt()
        return body + ByteBuffer.allocate(8).putInt(crc).putInt(0x0000AA55).array()
    }
}

/** Pakiet powitalny miIO; odpowiedź zdradza numeryczny DID urządzenia. */
object MiioPacket {
    const val PORT = 54321
    val hello: ByteArray = ("21310020" + "ff".repeat(28)).hexToBytes()

    fun deviceId(packet: ByteArray): Long? {
        if (packet.size < 32) return null
        val buf = ByteBuffer.wrap(packet)
        if (buf.short != 0x2131.toShort()) return null
        val id = buf.getInt(8).toLong() and 0xffffffffL
        return id.takeIf { it != 0L && it != 0xffffffffL }
    }
}

data class OnvifInfo(val name: String?, val hardware: String?, val address: String?)

object WsDiscovery {
    const val PORT = 3702

    fun probe(): ByteArray = """
        <?xml version="1.0" encoding="UTF-8"?>
        <e:Envelope xmlns:e="http://www.w3.org/2003/05/soap-envelope" xmlns:w="http://schemas.xmlsoap.org/ws/2004/08/addressing" xmlns:d="http://schemas.xmlsoap.org/ws/2005/04/discovery" xmlns:dn="http://www.onvif.org/ver10/network/wsdl">
        <e:Header><w:MessageID>uuid:${UUID.randomUUID()}</w:MessageID><w:To>urn:schemas-xmlsoap-org:ws:2005:04:discovery</w:To><w:Action>http://schemas.xmlsoap.org/ws/2005/04/discovery/Probe</w:Action></e:Header>
        <e:Body><d:Probe><d:Types>dn:NetworkVideoTransmitter</d:Types></d:Probe></e:Body>
        </e:Envelope>
    """.trimIndent().toByteArray()

    fun parse(xml: String): OnvifInfo? {
        if (!xml.contains("ProbeMatch")) return null
        fun scope(kind: String) = Regex("""onvif://www\.onvif\.org/$kind/([^\s<]+)""", RegexOption.IGNORE_CASE)
            .find(xml)?.groupValues?.get(1)?.let { java.net.URLDecoder.decode(it, "UTF-8") }
        val address = Regex("""XAddrs>\s*(http[^\s<]+)""").find(xml)?.groupValues?.get(1)
        return OnvifInfo(scope("name"), scope("hardware"), address)
    }
}

/** Wyjście `ip neigh` (wymaga roota od Androida 10). */
object ArpParser {
    private val line = Regex("""^(\d+\.\d+\.\d+\.\d+)\s+dev\s+\S+\s+lladdr\s+([0-9a-fA-F:]{17})""")

    fun parse(lines: List<String>): Map<String, String> = lines.mapNotNull { line.find(it.trim()) }
        .mapNotNull { m -> normalizeMac(m.groupValues[2])?.let { m.groupValues[1] to it } }.toMap()
}
