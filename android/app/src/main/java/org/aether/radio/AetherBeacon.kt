package org.aether.radio

import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanRecord
import java.nio.ByteBuffer

/**
 * Beacon odkrywczy AETHER w zwykłej (legacy) reklamie BLE — 31 B, 1M PHY, odbierany przez każdy
 * telefon z BLE. Niesie tylko tyle, ile trzeba, by zdecydować o połączeniu L2CAP:
 *
 *   [0..2) magic "AE" | [2] wersja | [3..5) PSM L2CAP | [5..9) nonce węzła | [9..17) digest oferty
 *
 * Stały identyfikator producenta + magic pozwalają ustawić sprzętowy ScanFilter, bez którego
 * Android od 8.1 wstrzymuje skanowanie przy wyłączonym ekranie (telefon w kieszeni = kurier DTN).
 */
data class AetherBeacon(val psm: Int, val nonce: Int, val digest: Long) {

    fun toAdvertiseData(): AdvertiseData {
        val payload = ByteBuffer.allocate(PAYLOAD_SIZE)
            .put(MAGIC)
            .put(VERSION)
            .putShort(psm.toShort())
            .putInt(nonce)
            .putLong(digest)
            .array()
        return AdvertiseData.Builder()
            .setIncludeDeviceName(false)
            .setIncludeTxPowerLevel(false)
            .addManufacturerData(COMPANY_ID, payload)
            .build()
    }

    companion object {
        // 0xFFFF: identyfikator SIG do testów i prototypów (przed przydziałem własnego Company ID).
        const val COMPANY_ID = 0xFFFF
        const val VERSION: Byte = 1
        const val PAYLOAD_SIZE = 17
        private val MAGIC = byteArrayOf('A'.code.toByte(), 'E'.code.toByte())

        /** Filtr sprzętowy (APCF): ID producenta + magic + wersja. */
        fun scanFilter(): ScanFilter = ScanFilter.Builder()
            .setManufacturerData(
                COMPANY_ID,
                MAGIC + VERSION,
                byteArrayOf(0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte())
            )
            .build()

        fun parse(record: ScanRecord?): AetherBeacon? {
            val data = record?.getManufacturerSpecificData(COMPANY_ID) ?: return null
            if (data.size != PAYLOAD_SIZE) return null
            val buf = ByteBuffer.wrap(data)
            if (buf.get() != MAGIC[0] || buf.get() != MAGIC[1] || buf.get() != VERSION) return null
            val psm = buf.short.toInt() and 0xFFFF
            return AetherBeacon(psm = psm, nonce = buf.int, digest = buf.long)
        }
    }
}
