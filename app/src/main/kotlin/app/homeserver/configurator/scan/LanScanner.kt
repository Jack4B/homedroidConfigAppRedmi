package app.homeserver.configurator.scan

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import app.homeserver.configurator.core.Net
import app.homeserver.configurator.data.DeviceEntity
import app.homeserver.configurator.data.EventLog
import app.homeserver.configurator.integrations.TasmotaClient
import app.homeserver.configurator.root.RootExecutor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.resume

class LanScanner(
    private val context: Context,
    private val root: RootExecutor,
    private val tasmota: TasmotaClient,
    private val events: EventLog,
) {
    private val oui by lazy {
        context.resources.openRawResource(app.homeserver.configurator.R.raw.oui).bufferedReader()
            .useLines { OuiTable(it.toList().asSequence()) }
    }

    fun vendor(mac: String?): String? = oui.vendor(mac)

    /** @throws IOException gdy telefon nie jest w sieci lokalnej. */
    suspend fun scan(onProgress: (Float, String) -> Unit): List<DeviceEntity> = withContext(Dispatchers.IO) {
        val lan = Net.lanInfo(context) ?: throw IOException("Telefon nie jest połączony z Wi-Fi ani Ethernetem")
        val hosts = Net.subnetHosts(lan.address, lan.prefix)
        val found = ConcurrentHashMap<String, Evidence>()
        fun merge(ip: String, change: (Evidence) -> Evidence) {
            // Telefon sam nie jest urządzeniem IoT, a jego porty to usługi Homedroida.
            if (ip != lan.address) found.compute(ip) { _, old -> change(old ?: Evidence(ip, isGateway = ip == lan.gateway)) }
        }

        val multicast = context.applicationContext.getSystemService(WifiManager::class.java)
            ?.createMulticastLock("HomedroidConfig:scan")?.apply { setReferenceCounted(false); acquire() }
        try {
            onProgress(0f, "Skanuję ${hosts.size} adresów i nasłuchuję rozgłoszeń…")
            coroutineScope {
                launch { yeelight(::merge) }
                launch { onvif(::merge) }
                launch { miio(hosts, ::merge) }
                launch { mdns(::merge) }
                launch { tuyaProbe(lan.address) }
                listOf(6666, 6667, 7000).forEach { port -> launch { tuyaListen(port, ::merge) } }
                launch { ports(hosts, onProgress, ::merge) }
            }
        } finally {
            multicast?.release()
        }

        onProgress(0.9f, "Rozpoznaję urządzenia…")
        val macs = if (root.isRoot()) ArpParser.parse(root.run("ip neigh show").out) else emptyMap()
        val list = coroutineScope {
            found.values.map { e ->
                async {
                    val status = if (80 in e.ports) tasmota.status(e.ip, quick = true) else null
                    val mac = normalizeMac(status?.mac) ?: macs[e.ip]
                    e.copy(
                        tasmota = status,
                        mac = mac,
                        vendor = oui.vendor(mac),
                        hostname = status?.hostname ?: withTimeoutOrNull(1_500) { reverseName(e.ip) },
                    )
                }
            }.awaitAll()
        }.map { toEntity(it) }.sortedBy { it.ip?.substringAfterLast('.')?.toIntOrNull() ?: 0 }
        onProgress(1f, "Znaleziono: ${list.size}")
        events.info("Skaner", "Skan zakończony, urządzeń: ${list.size}")
        list
    }

    private fun reverseName(ip: String): String? =
        InetAddress.getByName(ip).canonicalHostName.takeIf { it != ip }

    private suspend fun ports(hosts: List<String>, onProgress: (Float, String) -> Unit, merge: Merge) = coroutineScope {
        val gate = Semaphore(96)
        val done = AtomicInteger()
        for (host in hosts) launch {
            gate.withPermit {
                // Porty jednego hosta po kolei: słabe mikrokontrolery źle znoszą wiele połączeń naraz.
                for (port in PORTS) {
                    ensureActive()
                    if (Net.isPortOpen(host, port, 350)) merge(host) { it.copy(ports = it.ports + port) }
                }
            }
            val n = done.incrementAndGet()
            if (n % 8 == 0 || n == hosts.size) onProgress(0.88f * n / hosts.size, "Sprawdzono $n z ${hosts.size} adresów")
        }
    }

    private suspend fun yeelight(merge: Merge) = udp(null) { socket ->
        repeat(2) { socket.sendTo(YeelightSsdp.search, YeelightSsdp.GROUP, YeelightSsdp.PORT) }
        socket.receiveFor(3_500) { packet ->
            YeelightSsdp.parse(String(packet.data, 0, packet.length))?.let { info -> merge(info.ip) { it.copy(yeelight = info) } }
        }
    }

    private suspend fun onvif(merge: Merge) = udp(null) { socket ->
        repeat(2) { socket.sendTo(WsDiscovery.probe(), YeelightSsdp.GROUP, WsDiscovery.PORT) }
        socket.receiveFor(4_000) { packet ->
            val ip = packet.address.hostAddress ?: return@receiveFor
            WsDiscovery.parse(String(packet.data, 0, packet.length))?.let { info -> merge(ip) { it.copy(onvif = info) } }
        }
    }

    private suspend fun miio(hosts: List<String>, merge: Merge) = udp(null) { socket ->
        for (chunk in hosts.chunked(32)) {
            chunk.forEach { socket.sendTo(MiioPacket.hello, it, MiioPacket.PORT) }
            delay(40)
        }
        socket.receiveFor(3_000) { packet ->
            val ip = packet.address.hostAddress ?: return@receiveFor
            MiioPacket.deviceId(packet.data.copyOf(packet.length))?.let { id -> merge(ip) { it.copy(miioId = id) } }
        }
    }

    private suspend fun tuyaProbe(myIp: String) = udp(null) { socket ->
        socket.broadcast = true
        repeat(3) {
            socket.sendTo(TuyaUdp.discoveryRequest(myIp), "255.255.255.255", 7000)
            delay(2_000)
        }
    }

    private suspend fun tuyaListen(port: Int, merge: Merge) = udp(port) { socket ->
        // Urządzenia nadają co ok. 5 s; 11 s daje dwie szanse.
        socket.receiveFor(11_000) { packet ->
            val info = TuyaUdp.parse(packet.data.copyOf(packet.length)) ?: return@receiveFor
            val ip = packet.address.hostAddress ?: return@receiveFor
            merge(ip) { it.copy(tuya = info) }
        }
    }

    private suspend fun udp(port: Int?, block: suspend (DatagramSocket) -> Unit) {
        try {
            DatagramSocket(null).use { socket ->
                socket.reuseAddress = true
                socket.bind(InetSocketAddress(port ?: 0))
                block(socket)
            }
        } catch (e: IOException) {
            val hint = if (port != null) " (port $port może zajmować integracja Tuya w Home Assistancie)" else ""
            events.error("Skaner", "UDP: ${e.message}$hint")
        }
    }

    private fun DatagramSocket.sendTo(data: ByteArray, host: String, port: Int) {
        try {
            send(DatagramPacket(data, data.size, InetAddress.getByName(host), port))
        } catch (_: IOException) {
            // Pojedynczy nieosiągalny adres nie przerywa skanu.
        }
    }

    private suspend fun DatagramSocket.receiveFor(millis: Long, onPacket: (DatagramPacket) -> Unit) = coroutineScope {
        val deadline = System.nanoTime() + millis * 1_000_000
        soTimeout = 300
        val buffer = ByteArray(8192)
        while (System.nanoTime() < deadline) {
            ensureActive()
            val packet = DatagramPacket(buffer, buffer.size)
            try {
                receive(packet)
            } catch (_: SocketTimeoutException) {
                continue
            }
            onPacket(packet)
        }
    }

    private suspend fun mdns(merge: Merge) {
        val nsd = context.getSystemService(NsdManager::class.java) ?: return
        coroutineScope { MDNS_TYPES.forEach { type -> launch { mdnsType(nsd, type, merge) } } }
    }

    private suspend fun mdnsType(nsd: NsdManager, type: String, merge: Merge) {
        val services = Channel<NsdServiceInfo>(Channel.UNLIMITED)
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String) = Unit
            override fun onDiscoveryStopped(serviceType: String) = Unit
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) { services.close() }
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
            override fun onServiceFound(info: NsdServiceInfo) { services.trySend(info) }
            override fun onServiceLost(info: NsdServiceInfo) = Unit
        }
        try {
            nsd.discoverServices(type, NsdManager.PROTOCOL_DNS_SD, listener)
        } catch (_: RuntimeException) {
            return
        }
        withTimeoutOrNull(9_000) {
            for (service in services) {
                val ip = withTimeoutOrNull(2_500) { resolve(nsd, service) } ?: continue
                merge(ip) { it.copy(mdns = (it.mdns + "${service.serviceName} $type").distinct()) }
            }
        }
        try {
            nsd.stopServiceDiscovery(listener)
        } catch (_: IllegalArgumentException) {
            // wyszukiwanie nigdy się nie zaczęło
        }
    }

    @Suppress("DEPRECATION") // następca wymaga API 34, a minSdk to 26
    private suspend fun resolve(nsd: NsdManager, service: NsdServiceInfo): String? = suspendCancellableCoroutine { cont ->
        nsd.resolveService(service, object : NsdManager.ResolveListener {
            override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) {
                if (cont.isActive) cont.resume(null)
            }

            override fun onServiceResolved(info: NsdServiceInfo) {
                if (cont.isActive) cont.resume(info.host?.hostAddress?.takeIf(Net::isValidIpv4))
            }
        })
    }

    companion object {
        val PORTS = listOf(80, 443, 554, 2020, 6668, 8000, 55443, 6053)
        private val MDNS_TYPES = listOf("_miio._udp", "_esphomelib._tcp", "_http._tcp")

        fun toEntity(e: Evidence, now: Long = System.currentTimeMillis()): DeviceEntity {
            val protocolId = e.tuya?.gwId ?: e.miioId?.toString() ?: e.yeelight?.id
            val mdnsName = e.mdns.firstOrNull()?.substringBefore(" _")
            val name = listOf(
                e.tasmota?.name, e.yeelight?.name, e.onvif?.name, mdnsName, e.hostname,
                e.yeelight?.model?.let { "Yeelight $it" },
                e.vendor?.let { "Urządzenie $it" },
            ).firstOrNull { !it.isNullOrBlank() } ?: "Urządzenie ${e.ip}"
            return DeviceEntity(
                id = protocolId ?: e.mac ?: e.ip,
                ip = e.ip,
                mac = e.mac,
                vendor = e.vendor,
                name = name,
                model = e.tasmota?.model ?: e.yeelight?.model ?: e.onvif?.hardware ?: e.tuya?.productKey,
                detected = DeviceClassifier.classify(e),
                ports = e.ports.sorted().joinToString(","),
                protocolId = protocolId,
                protocolVersion = e.tuya?.version ?: e.tasmota?.version,
                firstSeen = now,
                lastSeen = now,
            )
        }
    }
}

private typealias Merge = (String, (Evidence) -> Evidence) -> Unit
