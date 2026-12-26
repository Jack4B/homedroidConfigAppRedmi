package app.homeserver.configurator.scan

import app.homeserver.configurator.data.DeviceEntity

/** Urządzenie z listy konta chmurowego (Tuya, Xiaomi). */
data class CloudDevice(
    val id: String,
    val name: String,
    val model: String?,
    val mac: String?,
    val ip: String?,
    val category: String?,
    val key: String?,
    val bleOnly: Boolean,
    val ecosystem: Ecosystem,
)

object DeviceMerger {
    data class Result(val upsert: List<DeviceEntity>, val delete: List<String>)

    /** Wynik skanu zachowuje decyzje użytkownika i nazwy z chmury; zmiana IP nie tworzy duplikatu. */
    fun mergeScan(existing: List<DeviceEntity>, scanned: List<DeviceEntity>): Result {
        val stale = mutableSetOf<String>()
        val upsert = scanned.map { s ->
            val old = existing.firstOrNull { it.id == s.id }
                ?: existing.firstOrNull { s.mac != null && it.mac == s.mac }
                // Bez MAC-a jedynym tropem jest adres, ale tylko między wpisami bez trwałego ID.
                ?: existing.firstOrNull { it.ip == s.ip && it.protocolId == null && it.mac == null }
                ?: return@map s
            if (old.id != s.id) stale += old.id
            val keepCloud = old.fromCloud
            s.copy(
                name = if (keepCloud) old.name else s.name,
                model = if (keepCloud) old.model ?: s.model else s.model ?: old.model,
                mac = s.mac ?: old.mac,
                vendor = s.vendor ?: old.vendor,
                // Konto producenta wie lepiej niż heurystyka LAN (np. odkurzacz iLife na Tuya).
                detected = if (keepCloud || s.detected == Ecosystem.UNKNOWN) old.detected else s.detected,
                override = old.override,
                category = old.category,
                bleOnly = old.bleOnly,
                fromCloud = old.fromCloud,
                firstSeen = old.firstSeen,
            )
        }
        return Result(upsert, (stale - upsert.map { it.id }.toSet()).toList())
    }

    fun mergeCloud(existing: List<DeviceEntity>, cloud: List<CloudDevice>, now: Long): Result {
        val stale = mutableSetOf<String>()
        val upsert = cloud.map { c ->
            val mac = normalizeMac(c.mac)
            val old = existing.firstOrNull { it.id == c.id || it.protocolId == c.id }
                ?: existing.firstOrNull { mac != null && it.mac == mac }
            if (old != null && old.id != c.id) stale += old.id
            DeviceEntity(
                id = c.id,
                // Adres z chmury bywa publiczny albo nieaktualny; pierwszeństwo ma skan.
                ip = old?.ip ?: c.ip?.takeIf(::isPrivateIp),
                mac = mac ?: old?.mac,
                vendor = old?.vendor,
                name = c.name,
                model = c.model ?: old?.model,
                // Zawsze pewniejsze jest to, co urządzenie samo powiedziało w LAN (Tasmota, Yeelight).
                detected = old?.detected?.takeIf { it == Ecosystem.TASMOTA || it == Ecosystem.YEELIGHT } ?: c.ecosystem,
                override = old?.override,
                ports = old?.ports.orEmpty(),
                protocolId = c.id,
                protocolVersion = old?.protocolVersion,
                category = c.category,
                bleOnly = c.bleOnly,
                fromCloud = true,
                firstSeen = old?.firstSeen ?: now,
                lastSeen = old?.lastSeen ?: now,
            )
        }
        return Result(upsert, (stale - upsert.map { it.id }.toSet()).toList())
    }

    private fun isPrivateIp(ip: String): Boolean =
        ip.startsWith("192.168.") || ip.startsWith("10.") || Regex("""^172\.(1[6-9]|2\d|3[01])\..*""").matches(ip)
}
