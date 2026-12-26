package app.homeserver.configurator.integrations

import app.homeserver.configurator.core.ActionResult
import app.homeserver.configurator.core.Net
import app.homeserver.configurator.core.digest
import app.homeserver.configurator.core.fetchText
import app.homeserver.configurator.core.shortMessage
import app.homeserver.configurator.core.toHex
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.BufferedReader
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URLEncoder
import java.security.SecureRandom

data class RtspTarget(val host: String, val path: String, val user: String, val password: String, val port: Int = 554) {
    val url: String get() = "rtsp://$host:$port$path"

    /** Pełny adres do wklejenia w HA; zawiera hasło. */
    val urlWithCredentials: String
        get() = "rtsp://${enc(user)}:${enc(password)}@$host:$port$path"

    private fun enc(v: String) = URLEncoder.encode(v, "UTF-8").replace("+", "%20")
}

object CameraPaths {
    const val TAPO_MAIN = "/stream1"
    const val TAPO_SUB = "/stream2"
    const val EZVIZ = "/h264_stream"

    /** Ścieżka ze standardu Hikvision, używana przez część modeli EZVIZ zamiast /h264_stream. */
    const val EZVIZ_ALT = "/Streaming/Channels/102"
}

object RtspAuth {
    fun parameters(header: String): Map<String, String> =
        Regex("""(\w+)=(?:"([^"]*)"|([^,\s]+))""").findAll(header)
            .associate { it.groupValues[1].lowercase() to it.groupValues[2].ifEmpty { it.groupValues[3] } }

    fun digestHeader(
        challenge: String, user: String, password: String, method: String, uri: String, cnonce: String,
    ): String {
        val p = parameters(challenge)
        val realm = p["realm"].orEmpty()
        val nonce = p["nonce"].orEmpty()
        val sha = p["algorithm"].equals("SHA-256", ignoreCase = true)
        fun h(s: String) = digest(if (sha) "SHA-256" else "MD5", s.toByteArray()).toHex()
        val ha1 = h("$user:$realm:$password")
        val ha2 = h("$method:$uri")
        val qop = p["qop"]?.split(',')?.map { it.trim() }?.firstOrNull { it == "auth" }
        val response = if (qop != null) h("$ha1:$nonce:00000001:$cnonce:auth:$ha2") else h("$ha1:$nonce:$ha2")
        return buildString {
            append("""Digest username="$user", realm="$realm", nonce="$nonce", uri="$uri", response="$response"""")
            if (sha) append(", algorithm=SHA-256")
            if (qop != null) append(""", qop=auth, nc=00000001, cnonce="$cnonce"""")
            p["opaque"]?.let { append(""", opaque="$it"""") }
        }
    }
}

class CameraClient {
    private data class RtspResponse(val code: Int, val headers: List<Pair<String, String>>, val body: String)

    /** Logowanie i DESCRIBE: potwierdza hasło i istnienie strumienia bez pobierania wideo. */
    suspend fun testRtsp(target: RtspTarget): ActionResult = withContext(Dispatchers.IO) {
        try {
            Socket().use { socket ->
                socket.connect(InetSocketAddress(target.host, target.port), 3_000)
                socket.soTimeout = 5_000
                val reader = socket.getInputStream().bufferedReader()
                fun describe(cseq: Int, auth: String?): RtspResponse {
                    val request = buildString {
                        append("DESCRIBE ${target.url} RTSP/1.0\r\nCSeq: $cseq\r\nAccept: application/sdp\r\n")
                        auth?.let { append("Authorization: $it\r\n") }
                        append("\r\n")
                    }
                    socket.getOutputStream().write(request.toByteArray())
                    return read(reader)
                }
                var response = describe(1, null)
                if (response.code == 401) {
                    val challenges = response.headers.filter { it.first == "www-authenticate" }.map { it.second }
                    val digest = challenges.firstOrNull { it.startsWith("Digest", ignoreCase = true) }
                    val auth = if (digest != null) {
                        val cnonce = ByteArray(8).also { SecureRandom().nextBytes(it) }.toHex()
                        RtspAuth.digestHeader(digest, target.user, target.password, "DESCRIBE", target.url, cnonce)
                    } else {
                        okhttp3.Credentials.basic(target.user, target.password)
                    }
                    response = describe(2, auth)
                }
                when (response.code) {
                    200 -> {
                        val codec = Regex("""a=rtpmap:\d+ (H26[45])""", RegexOption.IGNORE_CASE).find(response.body)?.groupValues?.get(1)
                        ActionResult(true, "${target.path}: strumień działa${codec?.let { " ($it)" }.orEmpty()}")
                    }
                    401, 403 -> ActionResult(false, "${target.path}: kamera odrzuciła login lub hasło")
                    404, 454 -> ActionResult(false, "${target.path}: kamera nie ma takiego strumienia")
                    else -> ActionResult(false, "${target.path}: RTSP ${response.code}")
                }
            }
        } catch (e: IOException) {
            ActionResult(false, "RTSP ${target.host}:${target.port} nie odpowiada (${e.shortMessage()})")
        }
    }

    private fun read(reader: BufferedReader): RtspResponse {
        val status = reader.readLine() ?: throw IOException("Kamera zamknęła połączenie")
        val code = status.split(' ').getOrNull(1)?.toIntOrNull() ?: throw IOException("To nie jest serwer RTSP")
        val headers = generateSequence { reader.readLine()?.takeIf { it.isNotEmpty() } }
            .map { it.substringBefore(':').trim().lowercase() to it.substringAfter(':').trim() }.toList()
        val length = headers.firstOrNull { it.first == "content-length" }?.second?.toIntOrNull()?.coerceIn(0, 65_536) ?: 0
        val body = CharArray(length)
        var off = 0
        while (off < length) {
            val n = reader.read(body, off, length - off)
            if (n < 0) break
            off += n
        }
        return RtspResponse(code, headers, String(body, 0, off))
    }

    /** GetSystemDateAndTime to jedyne wywołanie ONVIF, które standard każe obsłużyć bez logowania. */
    suspend fun testOnvif(host: String, port: Int = 2020): ActionResult {
        val soap = """<?xml version="1.0" encoding="utf-8"?><s:Envelope xmlns:s="http://www.w3.org/2003/05/soap-envelope"><s:Body><GetSystemDateAndTime xmlns="http://www.onvif.org/ver10/device/wsdl"/></s:Body></s:Envelope>"""
        return try {
            val r = Net.lanHttp.fetchText(
                Request.Builder().url("http://$host:$port/onvif/device_service")
                    .post(soap.toRequestBody("application/soap+xml; charset=utf-8".toMediaType())).build(),
            )
            if (r.body.contains("GetSystemDateAndTimeResponse")) ActionResult(true, "ONVIF $port: odpowiada")
            else ActionResult(false, "ONVIF $port: HTTP ${r.code}")
        } catch (e: IOException) {
            ActionResult(false, "ONVIF $port: brak odpowiedzi")
        }
    }
}
