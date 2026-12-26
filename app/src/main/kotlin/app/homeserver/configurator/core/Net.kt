package app.homeserver.configurator.core

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

data class LanInfo(val address: String, val prefix: Int, val gateway: String?)

object Net {
    /** Klient bez interceptorów logujących: URL-e Tasmoty zawierają hasła. */
    val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .writeTimeout(10, TimeUnit.SECONDS)
        .build()

    val lanHttp: OkHttpClient = http.newBuilder()
        .connectTimeout(1500, TimeUnit.MILLISECONDS)
        .readTimeout(4, TimeUnit.SECONDS)
        .callTimeout(6, TimeUnit.SECONDS)
        .followRedirects(false)
        .build()

    suspend fun isPortOpen(host: String, port: Int, timeoutMs: Int = 800): Boolean = withContext(Dispatchers.IO) {
        try {
            Socket().use { it.connect(InetSocketAddress(host, port), timeoutMs) }
            true
        } catch (_: IOException) {
            false
        }
    }

    /** Trzy próby z rosnącym czasem: uśpione ESP8266 potrafi odpowiedzieć dopiero po sekundzie. */
    suspend fun isPortOpenPatient(host: String, port: Int): Boolean =
        listOf(800, 1_500, 3_000).any { isPortOpen(host, port, it) }

    /** Przyjmuje `118`, `.118`, pełny adres albo wklejony link; brakującą część bierze z adresu telefonu. */
    fun completeAddress(input: String, phone: String): String? {
        val text = input.trim().substringAfter("://").substringBefore('/').substringBefore(':').trim('.')
        val full = if (text.isNotEmpty() && '.' !in text) "${phone.substringBeforeLast('.')}.$text" else text
        return full.takeIf(::isValidIpv4)
    }

    suspend fun isReachable(host: String): Boolean = withContext(Dispatchers.IO) {
        try {
            java.net.InetAddress.getByName(host).isReachable(1_500)
        } catch (_: IOException) {
            false
        }
    }

    fun lanInfo(context: Context): LanInfo? {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return null
        @Suppress("DEPRECATION") // jedyny sposób na pominięcie VPN-a (Tailscale) i wybór fizycznej sieci
        val candidates = cm.allNetworks.mapNotNull { network ->
            val caps = cm.getNetworkCapabilities(network) ?: return@mapNotNull null
            val physical = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
            if (!physical || caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return@mapNotNull null
            val link = cm.getLinkProperties(network) ?: return@mapNotNull null
            val addr = link.linkAddresses.firstOrNull { it.address is Inet4Address } ?: return@mapNotNull null
            val gateway = link.routes.firstOrNull { it.isDefaultRoute && it.gateway is Inet4Address }?.gateway?.hostAddress
            LanInfo(addr.address.hostAddress ?: return@mapNotNull null, addr.prefixLength, gateway)
        }
        return candidates.firstOrNull()
    }

    private fun ipToInt(ip: String): Int = ip.split('.').fold(0) { acc, part -> (acc shl 8) or part.toInt() }

    private fun intToIp(v: Int): String =
        "${(v ushr 24) and 255}.${(v ushr 16) and 255}.${(v ushr 8) and 255}.${v and 255}"

    /** Lista hostów podsieci. Sieci większe niż /22 są zawężane do /24 wokół telefonu. */
    fun subnetHosts(address: String, prefix: Int): List<String> {
        if (prefix >= 31) return emptyList()
        val effective = if (prefix < 22) 24 else prefix
        val mask = -1 shl (32 - effective)
        val ip = ipToInt(address)
        val network = ip and mask
        val size = 1 shl (32 - effective)
        return (1 until size - 1).map { network + it }.filter { it != ip }.map(::intToIp)
    }

    fun isValidIpv4(ip: String): Boolean =
        ip.split('.').let { p -> p.size == 4 && p.all { s -> s.length in 1..3 && s.all(Char::isDigit) && s.toInt() in 0..255 } }
}

suspend fun Call.await(): Response = suspendCancellableCoroutine { cont ->
    cont.invokeOnCancellation { cancel() }
    enqueue(object : Callback {
        override fun onFailure(call: Call, e: IOException) {
            if (cont.isActive) cont.resumeWithException(e)
        }

        override fun onResponse(call: Call, response: Response) {
            if (cont.isActive) cont.resume(response) else response.close()
        }
    })
}

data class HttpText(val code: Int, val body: String)

suspend fun OkHttpClient.fetchText(request: Request): HttpText = withContext(Dispatchers.IO) {
    newCall(request).await().use { HttpText(it.code, it.body?.string().orEmpty()) }
}

fun Throwable.shortMessage(limit: Int = 160): String = Redactor.clean(message?.take(limit) ?: javaClass.simpleName)
