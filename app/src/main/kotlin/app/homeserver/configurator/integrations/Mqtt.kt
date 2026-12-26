package app.homeserver.configurator.integrations

import app.homeserver.configurator.core.ActionResult
import app.homeserver.configurator.core.shortMessage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.util.UUID

/** Minimalny klient MQTT 3.1.1: logowanie, a potem subskrypcja i publikacja testowa tam i z powrotem. */
class MqttTester {
    suspend fun test(mqtt: MqttSettings): ActionResult = withContext(Dispatchers.IO) {
        try {
            Socket().use { socket ->
                socket.connect(InetSocketAddress(mqtt.host, mqtt.port), 3_000)
                socket.soTimeout = 5_000
                val out = socket.getOutputStream()
                val input = DataInputStream(socket.getInputStream())
                val id = "hdconfig-" + UUID.randomUUID().toString().take(8)

                out.write(MqttPackets.connect(id, mqtt.user, mqtt.password))
                val (type, ack) = MqttPackets.read(input)
                if (type != 2 || ack.size < 2) return@withContext ActionResult(false, "Port odpowiada, ale to nie jest broker MQTT")
                when (ack[1].toInt()) {
                    0 -> Unit
                    4, 5 -> return@withContext ActionResult(false, "Mosquitto odrzucił login lub hasło")
                    else -> return@withContext ActionResult(false, "Mosquitto odmówił połączenia (kod ${ack[1]})")
                }

                val topic = "hdconfig/test/$id"
                out.write(MqttPackets.subscribe(topic))
                out.write(MqttPackets.publish(topic, "ok"))
                var echoed = false
                for (i in 0 until 5) {
                    val (t, _) = MqttPackets.read(input)
                    if (t == 3) {
                        echoed = true
                        break
                    }
                }
                out.write(MqttPackets.disconnect)
                if (echoed) ActionResult(true, "Mosquitto działa: logowanie i wymiana wiadomości OK")
                else ActionResult(false, "Logowanie OK, ale broker nie przekazał wiadomości (ACL?)")
            }
        } catch (e: IOException) {
            ActionResult(false, "Mosquitto ${mqtt.host}:${mqtt.port}: ${e.shortMessage()}")
        }
    }
}

object MqttPackets {
    val disconnect = byteArrayOf(0xE0.toByte(), 0)

    fun connect(clientId: String, user: String, password: String): ByteArray {
        var flags = 0x02 // clean session
        if (user.isNotEmpty()) flags = flags or 0x80
        if (user.isNotEmpty() && password.isNotEmpty()) flags = flags or 0x40
        val body = ByteArrayOutputStream().apply {
            write(string("MQTT"))
            write(byteArrayOf(4, flags.toByte(), 0, 30))
            write(string(clientId))
            if (flags and 0x80 != 0) write(string(user))
            if (flags and 0x40 != 0) write(string(password))
        }
        return packet(0x10, body.toByteArray())
    }

    fun subscribe(topic: String) = packet(0x82, byteArrayOf(0, 1) + string(topic) + byteArrayOf(0))

    fun publish(topic: String, payload: String) = packet(0x30, string(topic) + payload.toByteArray())

    /** @return typ pakietu (górne 4 bity) i jego treść. */
    fun read(input: DataInputStream): Pair<Int, ByteArray> {
        val type = input.readUnsignedByte() shr 4
        var length = 0
        var shift = 0
        while (true) {
            val b = input.readUnsignedByte()
            length = length or ((b and 0x7f) shl shift)
            if (b and 0x80 == 0) break
            shift += 7
            if (shift > 21) throw IOException("Uszkodzony pakiet MQTT")
        }
        if (length > 65_536) throw IOException("Zbyt duży pakiet MQTT")
        return type to ByteArray(length).also(input::readFully)
    }

    private fun string(s: String): ByteArray {
        val b = s.toByteArray()
        return byteArrayOf((b.size shr 8).toByte(), b.size.toByte()) + b
    }

    private fun packet(type: Int, body: ByteArray): ByteArray {
        val out = ByteArrayOutputStream().apply { write(type) }
        var n = body.size
        do {
            var b = n % 128
            n /= 128
            if (n > 0) b = b or 0x80
            out.write(b)
        } while (n > 0)
        out.write(body)
        return out.toByteArray()
    }
}
