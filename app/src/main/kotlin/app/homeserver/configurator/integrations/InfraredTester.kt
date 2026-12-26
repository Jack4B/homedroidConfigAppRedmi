package app.homeserver.configurator.integrations

import android.content.Context
import android.hardware.ConsumerIrManager
import app.homeserver.configurator.core.ActionResult

class InfraredTester(private val context: Context) {
    val available: Boolean
        get() = context.getSystemService(ConsumerIrManager::class.java)?.hasIrEmitter() == true

    /** Ramka NEC z adresem 0x00 i komendą 0x00; dioda mignie, a typowe odbiorniki ją zignorują. */
    fun test(): ActionResult {
        val ir = context.getSystemService(ConsumerIrManager::class.java)
        if (ir == null || !ir.hasIrEmitter()) return ActionResult(false, "System nie widzi nadajnika IR")
        return try {
            repeat(3) { ir.transmit(38_000, necPattern(0x00, 0x00)) }
            ActionResult(true, "Wysłano 3 ramki IR 38 kHz. Diodę widać przez aparat innego telefonu.")
        } catch (e: RuntimeException) {
            ActionResult(false, "Nadajnik IR zgłosił błąd: ${e.javaClass.simpleName}")
        }
    }

    companion object {
        fun necPattern(address: Int, command: Int): IntArray {
            val out = mutableListOf(9000, 4500)
            for (byte in listOf(address, address.inv() and 255, command, command.inv() and 255)) {
                for (bit in 0..7) {
                    out += 560
                    out += if ((byte shr bit) and 1 == 1) 1690 else 560
                }
            }
            out += 560
            return out.toIntArray()
        }
    }
}
