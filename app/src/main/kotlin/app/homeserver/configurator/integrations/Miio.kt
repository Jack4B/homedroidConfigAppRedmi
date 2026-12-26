package app.homeserver.configurator.integrations

import app.homeserver.configurator.core.AppJson
import app.homeserver.configurator.core.digest
import app.homeserver.configurator.core.hexToBytes
import app.homeserver.configurator.scan.MiioPacket
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.security.GeneralSecurityException
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/** Ramka miIO: 32 bajty nagłówka z sumą MD5, potem JSON w AES-CBC kluczem z tokenu urządzenia. */
object MiioFrame {
    private const val HEADER = 32
    private val tokenFormat = Regex("[0-9a-fA-F]{32}")

    fun isToken(token: String?): Boolean = token != null && tokenFormat.matches(token)

    /** @param hello odpowiedź na powitanie; niesie identyfikator i zegar urządzenia. */
    fun request(hello: ByteArray, token: ByteArray, json: String): ByteArray {
        val data = cipher(Cipher.ENCRYPT_MODE, token).doFinal(json.toByteArray() + 0)
        val stamp = ByteBuffer.wrap(hello).getInt(12) + 1
        val start = ByteBuffer.allocate(16).putShort(0x2131).putShort((HEADER + data.size).toShort())
            .put(hello, 4, 8).putInt(stamp).array()
        return start + digest("MD5", start + token + data) + data
    }

    fun payload(packet: ByteArray, token: ByteArray): String? {
        if (packet.size <= HEADER) return null
        return try {
            String(cipher(Cipher.DECRYPT_MODE, token).doFinal(packet, HEADER, packet.size - HEADER)).trimEnd('\u0000')
        } catch (_: GeneralSecurityException) {
            null
        }
    }

    private fun cipher(mode: Int, token: ByteArray): Cipher {
        val key = digest("MD5", token)
        return Cipher.getInstance("AES/CBC/PKCS5Padding").apply {
            init(mode, SecretKeySpec(key, "AES"), IvParameterSpec(digest("MD5", key + token)))
        }
    }
}

/** Lokalne polecenia do urządzeń Xiaomi, dla których konto Mi Home podało token. */
class MiioClient(private val port: Int = MiioPacket.PORT) {
    /** To samo polecenie, którego używa python-miio (`set_developer_mode`). */
    suspend fun enableYeelightLan(ip: String, token: String) {
        call(ip, token, "set_ps", listOf(JsonPrimitive("cfg_lan_ctrl"), JsonPrimitive("1")))
    }

    private suspend fun call(ip: String, token: String, method: String, params: List<JsonElement>) = withContext(Dispatchers.IO) {
        if (!MiioFrame.isToken(token)) throw IOException("Token lampy ma nieznany format")
        val key = token.hexToBytes()
        val json = """{"id":1,"method":"$method","params":${JsonArray(params)}}"""
        DatagramSocket().use { socket ->
            socket.soTimeout = 1_500
            socket.connect(InetAddress.getByName(ip), port)
            repeat(3) {
                val hello = exchange(socket, MiioPacket.hello)?.takeIf { MiioPacket.deviceId(it) != null } ?: return@repeat
                val reply = exchange(socket, MiioFrame.request(hello, key, json)) ?: return@repeat
                val text = MiioFrame.payload(reply, key) ?: throw IOException("Lampa odrzuciła token; pobierz go ponownie testem konta Xiaomi")
                val answer = try {
                    AppJson.parseToJsonElement(text) as? JsonObject
                } catch (_: SerializationException) {
                    null
                }
                (answer?.get("error") as? JsonObject)?.let {
                    throw IOException("Lampa odmówiła: ${(it["message"] as? JsonPrimitive)?.contentOrNull}")
                }
                if (answer?.get("result") != null) return@withContext
            }
            throw IOException("Lampa $ip nie odpowiada na polecenia Xiaomi")
        }
    }

    private fun exchange(socket: DatagramSocket, data: ByteArray): ByteArray? = try {
        socket.send(DatagramPacket(data, data.size))
        val packet = DatagramPacket(ByteArray(4096), 4096)
        socket.receive(packet)
        packet.data.copyOf(packet.length)
    } catch (_: SocketTimeoutException) {
        null
    }
}
