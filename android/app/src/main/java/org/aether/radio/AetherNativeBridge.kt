package org.aether.radio

import java.io.Closeable
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write

/**
 * Direct JNI bridge to `libaether_ffi.so` (Rust `aether-core` RFC-0001/0002 + CSS 19.5 kHz DSP).
 */
class AetherNativeBridge(maxBufferPackets: Int = 120) : Closeable {

    private var nativeHandle: Long = nativeCreateEngine(maxBufferPackets)

    // Wywołania natywne biorą blokadę odczytu, close() blokadę zapisu: silnik nie zostanie
    // zwolniony, gdy inny wątek (np. sesja L2CAP) jest jeszcze w środku wywołania JNI.
    private val lock = ReentrantReadWriteLock()

    private inline fun <T> withHandle(block: (Long) -> T): T = lock.read {
        check(nativeHandle != 0L) { "Engine already closed" }
        block(nativeHandle)
    }

    fun pairContact(
        contactId: Int,
        displayName: String,
        passphrase: String,
        isInitiator: Boolean,
        gnssEpochHour: Long
    ) = withHandle { nativePairContact(it, contactId, displayName, passphrase, isInitiator, gnssEpochHour) }

    fun composeMessage(
        contactId: Int,
        text: String,
        decayClass: Int = 0x08,
        gnssEpochHour: Long
    ): ByteArray = withHandle { nativeComposeMessage(it, contactId, text, decayClass, gnssEpochHour) }

    fun ingestFrame(frame254: ByteArray, gnssEpochHour: Long): String =
        withHandle { nativeIngestFrame(it, frame254, gnssEpochHour) }

    /** Odtwarza liczniki sesji po restarcie (tx = następny seq nadawczy, rx = najwyższy odebrany + 1). */
    fun restoreCounters(contactId: Int, txNextSeq: Int, rxNextSeq: Int, epochHour: Long) =
        withHandle { nativeRestoreCounters(it, contactId, txNextSeq, rxNextSeq, epochHour) }

    /** Liczniki sesji do zapisu jako (tx, rx) albo null, gdy kontakt nie jest sparowany. */
    fun sessionCounters(contactId: Int): Pair<Int, Int>? {
        val packed = withHandle { nativeSessionCounters(it, contactId) }
        if (packed < 0) return null
        return (packed ushr 32).toInt() to (packed and 0xFFFF_FFFFL).toInt()
    }

    /** Synchronizacja przy spotkaniu, krok 1: znane SID (8 B każdy). */
    fun syncHello(): ByteArray = withHandle { nativeSyncHello(it) }

    /** Synchronizacja przy spotkaniu, krok 2: sklejone ramki 254 B, których peer nie zna. */
    fun syncOffer(peerHello: ByteArray, epochHour: Long): ByteArray =
        withHandle { nativeSyncOffer(it, peerHello, epochHour) }

    /** Skrót oferowanego zbioru ramek (outbox + bufor kuriera) do beaconu BLE. */
    fun inventoryDigest(): Long = withHandle { nativeInventoryDigest(it) }

    fun exportMinisketch176B(): ByteArray = withHandle { nativeExportMinisketch(it) }

    fun encodeUltrasonicPcm16(frame254: ByteArray): ShortArray =
        withHandle { nativeEncodeUltrasonicPcm16(it, frame254) }

    fun decodeUltrasonicPcm16(pcm16: ShortArray): ByteArray =
        withHandle { nativeDecodeUltrasonicPcm16(it, pcm16) }

    fun bufferCount(): Int = lock.read {
        if (nativeHandle == 0L) 0 else nativeGetBufferCount(nativeHandle)
    }

    override fun close() = lock.write {
        val h = nativeHandle
        if (h != 0L) {
            nativeHandle = 0L
            nativeDestroyEngine(h)
        }
    }

    companion object {
        init {
            System.loadLibrary("aether_ffi")
        }

        @JvmStatic private external fun nativeCreateEngine(maxBufferPackets: Int): Long
        @JvmStatic private external fun nativeDestroyEngine(handle: Long)
        @JvmStatic private external fun nativePairContact(
            handle: Long, contactId: Int, displayName: String, passphrase: String,
            isInitiator: Boolean, gnssEpochHour: Long
        )
        @JvmStatic private external fun nativeComposeMessage(
            handle: Long, contactId: Int, text: String, decayClass: Int, gnssEpochHour: Long
        ): ByteArray
        @JvmStatic private external fun nativeIngestFrame(handle: Long, frame: ByteArray, gnssEpochHour: Long): String
        @JvmStatic private external fun nativeRestoreCounters(
            handle: Long, contactId: Int, txNextSeq: Int, rxNextSeq: Int, epochHour: Long
        )
        @JvmStatic private external fun nativeSessionCounters(handle: Long, contactId: Int): Long
        @JvmStatic private external fun nativeSyncHello(handle: Long): ByteArray
        @JvmStatic private external fun nativeSyncOffer(handle: Long, peerHello: ByteArray, epochHour: Long): ByteArray
        @JvmStatic private external fun nativeInventoryDigest(handle: Long): Long
        @JvmStatic private external fun nativeExportMinisketch(handle: Long): ByteArray
        @JvmStatic private external fun nativeEncodeUltrasonicPcm16(handle: Long, frame: ByteArray): ShortArray
        @JvmStatic private external fun nativeDecodeUltrasonicPcm16(handle: Long, pcm: ShortArray): ByteArray
        @JvmStatic private external fun nativeGetBufferCount(handle: Long): Int
    }
}
