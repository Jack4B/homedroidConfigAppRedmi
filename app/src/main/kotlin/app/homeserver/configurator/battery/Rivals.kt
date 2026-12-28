package app.homeserver.configurator.battery

/** Inny program, który sam włącza i wyłącza ładowanie. Dwa naraz potrafią odciąć je na dobre. */
enum class Rival(val label: String, val advice: String) {
    ACC("Moduł ACC", "Wyłącz go w Magisk → Moduły albo odinstaluj aplikację AccA, potem uruchom telefon ponownie."),
    LINEAGE("Kontrola ładowania w systemie", "Wyłącz ją: Ustawienia → Bateria → Kontrola ładowania, potem uruchom telefon ponownie."),
}

object Rivals {
    /**
     * Tylko odczyt. Sam folder ACC niczego nie dowodzi, bo zostaje też po odinstalowaniu; plik blokady
     * leży w pamięci RAM i powstaje dopiero wtedy, gdy ACC wystartuje po uruchomieniu telefonu.
     */
    const val SCRIPT = "[ -d /data/adb/modules/acc ] && echo acc_folder=1; [ -e /data/adb/modules/acc/module.prop ] && echo acc_module=1; " +
        "[ -e /data/adb/modules/acc/disable ] && echo acc_disabled=1; [ -e /dev/.vr25/acc/acc.lock ] && echo acc_running=1; " +
        "[ -d /data/data/mattecarra.accapp ] && echo acca_app=1; " +
        "content query --uri content://lineagesettings/system --projection name:value --where \"name LIKE 'charging_control%'\" 2>/dev/null; true"

    private val row = Regex("""name=(\w+), value=(\S+)""")

    fun parse(lines: List<String>): Set<Rival> = buildSet {
        val text = lines.map { it.trim() }
        if ("acc_running=1" in text) add(Rival.ACC)
        val lineage = text.mapNotNull { row.find(it) }.associate { it.groupValues[1] to it.groupValues[2] }
        if (lineage["charging_control_enabled"] == "1") add(Rival.LINEAGE)
    }
}
