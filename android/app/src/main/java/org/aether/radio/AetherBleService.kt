package org.aether.radio

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.BluetoothSocket
import android.bluetooth.le.*
import android.content.Intent
import android.os.Binder
import android.os.IBinder
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.*
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random

data class ChatMessage(
    val sender: String,
    val text: String,
    val isMine: Boolean,
    val transport: String, // "BLE L2CAP", "Ultradźwięk 19.5 kHz"
    val timestamp: String,
    val status: String = "Wysłano (254 B)"
)

/** Tryb pracy radia = tryb skanowania BLE, który kontroler realizuje sam, bez budzenia CPU. */
enum class PowerMode(val label: String, val scanMode: Int) {
    ECO_SLEEP("ECO", ScanSettings.SCAN_MODE_LOW_POWER),
    ACTIVE_CHAT("CZAT", ScanSettings.SCAN_MODE_LOW_LATENCY),
}

data class RadioTelemetry(
    val powerMode: PowerMode,
    val beaconOn: Boolean,
    val scanOn: Boolean,
    val relayBufferCount: Int,
    val syncCount: Int,
    val lastRssi: Int?,
    val pairedPeerName: String?,
    val role: String?
)

/**
 * AETHER Off-Grid Messenger Service (Faza 0):
 *  - Beacon: zwykła reklama BLE (31 B, 1M PHY) z digestem oferty — nadawana stale przez kontroler
 *  - Skan: jeden ciągły skan z filtrem sprzętowym (działa przy wyłączonym ekranie, bez limitu 5/30 s)
 *  - Transfer: przy spotkaniu kanał L2CAP CoC i wymiana hello → oferta (store-and-forward DTN)
 *  - Full E2E ChaCha20-Poly1305 + BLAKE3-PoW messaging via Rust JNI
 */
class AetherBleService : Service() {

    companion object {
        private const val TAG = "AETHER"
        private const val CONTACT_ID = 1
        private const val FRAME_SIZE = 254
        private const val SESSION_TIMEOUT_MS = 20_000L
        private const val RETRY_MS = 15_000L
        private const val MAX_FRAME_BYTES = 1 shl 20
    }

    inner class LocalBinder : Binder() {
        fun getService(): AetherBleService = this@AetherBleService
    }

    private val binder = LocalBinder()
    // Błąd w tle (np. brak uprawnienia, nieobsługiwane audio) trafia do logcat zamiast zabijać aplikację.
    private val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.Default +
            CoroutineExceptionHandler { _, e -> Log.e(TAG, "Błąd w tle", e) }
    )
    private val timeFmt = SimpleDateFormat("HH:mm", Locale.getDefault())

    private lateinit var bluetoothAdapter: BluetoothAdapter
    private lateinit var engine: AetherNativeBridge
    private lateinit var ultrasonicModem: AetherUltrasonicModem

    val messageHistory = ArrayList<ChatMessage>()

    // Losowy identyfikator węzła w beaconie: strona z mniejszym nonce inicjuje połączenie.
    private val nodeNonce = Random.nextInt()
    @Volatile private var powerMode = PowerMode.ECO_SLEEP
    @Volatile private var advertisingSet: AdvertisingSet? = null
    @Volatile private var beaconOn = false
    // Digest ogłaszany w beaconie. Callback skanu (wątek główny) porównuje się z nim, zamiast pytać
    // silnik — mutex silnika trzyma composeMessage przez cały PoW (1–3 s), co zamroziłoby UI.
    @Volatile private var advertisedDigest = 0L
    @Volatile private var scanOn = false
    private var serverSocket: BluetoothServerSocket? = null
    private var localPsm = 0
    private val openSockets = ConcurrentHashMap.newKeySet<BluetoothSocket>()
    // nonce peera -> (digest peera, mój digest) z ostatniej udanej wymiany
    private val syncedState = ConcurrentHashMap<Int, Pair<Long, Long>>()
    private val lastAttemptMs = ConcurrentHashMap<Int, Long>()
    private val clientBusy = AtomicBoolean(false)
    private val syncCount = AtomicInteger(0)
    @Volatile private var lastRssi: Int? = null
    private var pairedPeerName: String? = null
    private var role: String? = null

    @Volatile var onChatUpdated: ((ChatMessage) -> Unit)? = null
    @Volatile var onTelemetryUpdated: ((RadioTelemetry) -> Unit)? = null
    @Volatile var onStatusToast: ((String) -> Unit)? = null

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onCreate() {
        super.onCreate()
        val bm = getSystemService(BLUETOOTH_SERVICE) as BluetoothManager
        bluetoothAdapter = bm.adapter
        engine = AetherNativeBridge(maxBufferPackets = 120)
        ultrasonicModem = AetherUltrasonicModem(engine)

        startForeground(1001, buildNotification("AETHER Off-Grid • Czuwanie"))
        restoreSavedPairing()
        startRadio()
        pushTelemetry()
    }

    override fun onDestroy() {
        // Kolejność: zatrzymaj korutyny i gniazda (odblokowuje czytanie), dopiero potem zwolnij silnik.
        scope.cancel()
        stopRadio()
        engine.close()
        super.onDestroy()
    }

    fun setPowerMode(mode: PowerMode) {
        if (mode == powerMode) return
        powerMode = mode
        // Zmiana trybu to jedyny restart skanu, więc systemowy limit 5 startów / 30 s nie grozi.
        if (scanOn) {
            stopScan()
            startScan()
        }
        updateNotification("AETHER • ${mode.label} • Bufor DTN: ${engine.bufferCount()}")
        pushTelemetry()
    }

    fun configurePairing(peerName: String, passphrase: String, isInitiator: Boolean) {
        val epoch = currentEpochHour()
        engine.pairContact(CONTACT_ID, peerName, passphrase, isInitiator, epoch)
        pairedPeerName = peerName
        role = if (isInitiator) "A" else "B"
        prefs().edit()
            .putString("peer_name", peerName)
            .putString("passphrase", passphrase)
            .putBoolean("is_initiator", isInitiator)
            // Nowe parowanie = nowe liczniki wiadomości.
            .putInt("tx_next_seq", 0)
            .putInt("rx_next_seq", 0)
            .apply()
        onStatusToast?.invoke("Sparowano offline z: $peerName (rola $role)")
        pushTelemetry()
    }

    private fun restoreSavedPairing() {
        val prefs = prefs()
        val name = prefs.getString("peer_name", null) ?: return
        val pass = prefs.getString("passphrase", null) ?: return
        val init = prefs.getBoolean("is_initiator", true)
        val epoch = currentEpochHour()
        engine.pairContact(CONTACT_ID, name, pass, init, epoch)
        // Bez odtworzenia liczników nadawca po restarcie wróciłby do seq 0, a odbiorca by go nie rozpoznał.
        engine.restoreCounters(CONTACT_ID, prefs.getInt("tx_next_seq", 0), prefs.getInt("rx_next_seq", 0), epoch)
        pairedPeerName = name
        role = if (init) "A" else "B"
    }

    private fun saveCounters() {
        val (tx, rx) = engine.sessionCounters(CONTACT_ID) ?: return
        prefs().edit().putInt("tx_next_seq", tx).putInt("rx_next_seq", rx).apply()
    }

    fun isPaired(): Boolean = pairedPeerName != null

    /** Szyfruje wiadomość do outboxu silnika; wyjdzie przy najbliższym spotkaniu BLE (DTN). */
    fun sendTextViaBle(text: String, urgent: Boolean = false) {
        if (pairedPeerName == null) {
            onStatusToast?.invoke("Najpierw sparuj telefon (przycisk PARUJ u góry).")
            return
        }
        scope.launch {
            val decay = if (urgent) 0x0F else 0x08
            val t0 = System.nanoTime()
            val pkt254 = engine.composeMessage(CONTACT_ID, text, decay, currentEpochHour())
            val powMs = (System.nanoTime() - t0) / 1_000_000L
            if (pkt254.size != FRAME_SIZE) {
                onStatusToast?.invoke("Wiadomość za długa (limit atomowej ramki: 182 bajty UTF-8).")
                return@launch
            }
            saveCounters()
            // Nowy digest w beaconie ściąga peerów w zasięgu do synchronizacji.
            refreshBeacon()
            val msg = ChatMessage(
                sender = "Ty",
                text = text,
                isMine = true,
                transport = "BLE • DTN",
                timestamp = timeFmt.format(Date()),
                status = "Zaszyfrowano 254 B • PoW ${powMs} ms • czeka na spotkanie"
            )
            synchronized(messageHistory) { messageHistory.add(msg) }
            onChatUpdated?.invoke(msg)
            pushTelemetry()
        }
    }

    /** Sends an E2E encrypted UTF-8 message over 19.5 kHz Ultrasonic CSS (100% Airplane Mode!). */
    fun sendTextViaUltrasonic(text: String) {
        if (pairedPeerName == null) {
            onStatusToast?.invoke("Najpierw sparuj telefon (przycisk PARUJ u góry).")
            return
        }
        scope.launch {
            val pkt254 = engine.composeMessage(CONTACT_ID, text, 0x08, currentEpochHour())
            if (pkt254.size != FRAME_SIZE) {
                onStatusToast?.invoke("Limit ramki: 182 bajty UTF-8.")
                return@launch
            }
            saveCounters()
            refreshBeacon()
            val msg = ChatMessage(
                sender = "Ty",
                text = text,
                isMine = true,
                transport = "Ultradźwięk 19.5 kHz",
                timestamp = timeFmt.format(Date()),
                status = "Nadawanie akustyczne (10.3 s)..."
            )
            synchronized(messageHistory) { messageHistory.add(msg) }
            onChatUpdated?.invoke(msg)
            ultrasonicModem.transmitFrame254(pkt254)
            onStatusToast?.invoke("Zakończono nadawanie ultradźwiękiem 19.5 kHz.")
        }
    }

    /** Listens for 15 seconds on the 48 kHz UNPROCESSED microphone for an air-gapped 19.5 kHz frame. */
    fun listenUltrasonic() {
        scope.launch {
            onStatusToast?.invoke("Nasłuch ultradźwięku 19.5 kHz (15 s)...")
            val pkt254 = ultrasonicModem.listenForFrame254(15)
            if (pkt254 != null) {
                handleIncomingFrame(pkt254, "Ultradźwięk 19.5 kHz", null)
                refreshBeacon()
            } else {
                onStatusToast?.invoke("Brak ramki 19.5 kHz w tym oknie.")
            }
        }
    }

    // ------------------------------------------------------------------------------------------
    // Radio: beacon + ciągły skan + serwer L2CAP
    // ------------------------------------------------------------------------------------------

    private fun startRadio() {
        if (!bluetoothAdapter.isEnabled) {
            notifyError("Bluetooth jest wyłączony — włącz go i uruchom AETHER ponownie.")
            return
        }
        startL2capServer()
        startBeacon()
        startScan()
    }

    @SuppressLint("MissingPermission")
    private fun stopRadio() {
        stopScan()
        runCatching { bluetoothAdapter.bluetoothLeAdvertiser?.stopAdvertisingSet(advCallback) }
        advertisingSet = null
        beaconOn = false
        runCatching { serverSocket?.close() }
        openSockets.forEach { runCatching { it.close() } }
    }

    @SuppressLint("MissingPermission")
    private fun startL2capServer() {
        val server = runCatching { bluetoothAdapter.listenUsingInsecureL2capChannel() }
            .onFailure { notifyError("L2CAP: nie można otworzyć nasłuchu (${it.message})") }
            .getOrNull() ?: return
        serverSocket = server
        localPsm = server.psm
        Log.i(TAG, "L2CAP: nasłuch na PSM $localPsm")
        scope.launch(Dispatchers.IO) {
            while (isActive) {
                val socket = try {
                    server.accept()
                } catch (e: IOException) {
                    Log.w(TAG, "L2CAP: nasłuch zakończony (${e.message})")
                    break
                }
                // Sesja jako dziecko `scope` (SupervisorJob): jej awaria nie zatrzymuje nasłuchu.
                scope.launch(Dispatchers.IO) { runSyncSession(socket, "przychodząca") }
            }
        }
    }

    private fun currentBeacon(): AetherBeacon {
        advertisedDigest = engine.inventoryDigest()
        return AetherBeacon(psm = localPsm, nonce = nodeNonce, digest = advertisedDigest)
    }

    @SuppressLint("MissingPermission")
    private fun startBeacon() {
        val advertiser = bluetoothAdapter.bluetoothLeAdvertiser
            ?: return notifyError("Ten telefon nie obsługuje nadawania reklam BLE.")
        val params = AdvertisingSetParameters.Builder()
            .setLegacyMode(true)   // 31 B na 1M PHY: odbiera to każdy telefon z BLE
            .setConnectable(true)  // peer otwiera do nas kanał L2CAP
            .setScannable(true)    // Android wymaga tego dla łączalnej reklamy legacy
            .setInterval(AdvertisingSetParameters.INTERVAL_MEDIUM) // ~250 ms, cykl pracy w kontrolerze
            .setTxPowerLevel(AdvertisingSetParameters.TX_POWER_MEDIUM)
            .build()
        runCatching {
            advertiser.startAdvertisingSet(params, currentBeacon().toAdvertiseData(), null, null, null, advCallback)
        }.onFailure { notifyError("Beacon BLE odrzucony: ${it.message}") }
    }

    @SuppressLint("MissingPermission")
    private fun refreshBeacon() {
        val beacon = currentBeacon()
        val set = advertisingSet ?: return
        runCatching { set.setAdvertisingData(beacon.toAdvertiseData()) }
            .onFailure { Log.w(TAG, "Beacon: aktualizacja danych nieudana", it) }
    }

    private val advCallback = object : AdvertisingSetCallback() {
        override fun onAdvertisingSetStarted(set: AdvertisingSet?, txPower: Int, status: Int) {
            if (status == AdvertisingSetCallback.ADVERTISE_SUCCESS && set != null) {
                advertisingSet = set
                beaconOn = true
                Log.i(TAG, "Beacon nadaje (txPower=$txPower dBm, PSM=$localPsm)")
            } else {
                beaconOn = false
                notifyError("Beacon BLE nie wystartował (kod $status)")
            }
            pushTelemetry()
        }

        override fun onAdvertisingDataSet(set: AdvertisingSet?, status: Int) {
            if (status != AdvertisingSetCallback.ADVERTISE_SUCCESS) {
                Log.w(TAG, "Beacon: nowe dane odrzucone (kod $status)")
            }
        }

        override fun onAdvertisingSetStopped(set: AdvertisingSet?) {
            beaconOn = false
        }
    }

    @SuppressLint("MissingPermission")
    private fun startScan() {
        val scanner = bluetoothAdapter.bluetoothLeScanner
            ?: return notifyError("Skaner BLE niedostępny.")
        val settings = ScanSettings.Builder().setScanMode(powerMode.scanMode).build()
        runCatching { scanner.startScan(listOf(AetherBeacon.scanFilter()), settings, scanCallback) }
            .onSuccess { scanOn = true }
            .onFailure { notifyError("Skan BLE odrzucony: ${it.message}") }
    }

    @SuppressLint("MissingPermission")
    private fun stopScan() {
        runCatching { bluetoothAdapter.bluetoothLeScanner?.stopScan(scanCallback) }
        scanOn = false
    }

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val beacon = AetherBeacon.parse(result.scanRecord) ?: return
            lastRssi = result.rssi
            maybeSync(result.device, beacon)
        }

        override fun onScanFailed(errorCode: Int) {
            scanOn = false
            notifyError("Skan BLE nie działa (kod $errorCode)")
            pushTelemetry()
        }
    }

    /**
     * Decyzja o połączeniu po odebraniu beaconu: łączymy się tylko, gdy oferty się różnią i zmieniły
     * od ostatniej udanej wymiany z tym peerem. Strona z mniejszym nonce inicjuje od razu, druga
     * dopiero po RETRY_MS — na wypadek, gdyby peer nas nie słyszał (asymetria anten / trybów skanu).
     */
    @SuppressLint("MissingPermission")
    private fun maybeSync(device: BluetoothDevice, peer: AetherBeacon) {
        if (peer.nonce == nodeNonce || peer.psm == 0) return
        val myDigest = advertisedDigest
        if (peer.digest == myDigest || syncedState[peer.nonce] == (peer.digest to myDigest)) return
        val now = SystemClock.elapsedRealtime()
        val last = lastAttemptMs[peer.nonce]
        if (last == null && nodeNonce > peer.nonce) {
            lastAttemptMs[peer.nonce] = now
            return
        }
        if (last != null && now - last < RETRY_MS) return
        if (!clientBusy.compareAndSet(false, true)) return
        lastAttemptMs[peer.nonce] = now
        scope.launch(Dispatchers.IO) {
            try {
                runSyncSession(device.createInsecureL2capChannel(peer.psm), "wychodząca", connectFirst = true)
            } catch (e: IOException) {
                Log.w(TAG, "L2CAP: nie można utworzyć kanału (${e.message})")
            } finally {
                clientBusy.set(false)
            }
        }
    }

    /**
     * Jedna wymiana przy spotkaniu, symetryczna dla obu stron:
     *   → [nonce][digest][znane SID]      ← to samo od peera
     *   → oferta (ramki, których peer nie zna)      ← oferta peera
     *   → potwierdzenie odbioru      ← potwierdzenie (dopiero wtedy wolno zamknąć gniazdo)
     * Zapis idzie w osobnej korutynie, żeby duże oferty nie zakleszczyły obu stron.
     */
    @SuppressLint("MissingPermission")
    private suspend fun runSyncSession(socket: BluetoothSocket, direction: String, connectFirst: Boolean = false) {
        openSockets.add(socket)
        val watchdog = scope.launch {
            delay(SESSION_TIMEOUT_MS)
            runCatching { socket.close() }
        }
        try {
            if (connectFirst) socket.connect()
            val epoch = currentEpochHour()
            var sentFrames = 0
            var receivedFrames = 0
            coroutineScope {
                val input = DataInputStream(socket.inputStream)
                val output = DataOutputStream(socket.outputStream)
                val offerForPeer = CompletableDeferred<ByteArray>()
                val peerOfferReceived = CompletableDeferred<Unit>()
                val writer = launch(Dispatchers.IO) {
                    val header = ByteBuffer.allocate(12).putInt(nodeNonce).putLong(engine.inventoryDigest()).array()
                    writeFrame(output, header + engine.syncHello())
                    writeFrame(output, offerForPeer.await())
                    peerOfferReceived.await()
                    writeFrame(output, ByteArray(0))
                }

                val peerHello = readFrame(input)
                if (peerHello.size < 12) throw IOException("za krótkie hello (${peerHello.size} B)")
                val header = ByteBuffer.wrap(peerHello, 0, 12)
                val peerNonce = header.int
                val peerDigest = header.long
                val offer = engine.syncOffer(peerHello.copyOfRange(12, peerHello.size), epoch)
                sentFrames = offer.size / FRAME_SIZE
                offerForPeer.complete(offer)

                val peerOffer = readFrame(input)
                peerOfferReceived.complete(Unit)
                readFrame(input) // potwierdzenie: peer odebrał całą naszą ofertę
                writer.join()

                receivedFrames = peerOffer.size / FRAME_SIZE
                for (i in 0 until receivedFrames) {
                    val frame = peerOffer.copyOfRange(i * FRAME_SIZE, (i + 1) * FRAME_SIZE)
                    handleIncomingFrame(frame, "BLE L2CAP", lastRssi)
                }
                syncedState[peerNonce] = peerDigest to engine.inventoryDigest()
            }
            syncCount.incrementAndGet()
            Log.i(TAG, "Sync $direction OK: wysłano $sentFrames, odebrano $receivedFrames ramek")
            refreshBeacon()
            updateNotification("AETHER • ${powerMode.label} • Bufor DTN: ${engine.bufferCount()}")
            pushTelemetry()
        } catch (e: IOException) {
            Log.w(TAG, "Sync $direction przerwany: ${e.message}")
        } finally {
            watchdog.cancel()
            runCatching { socket.close() }
            openSockets.remove(socket)
        }
    }

    private fun writeFrame(out: DataOutputStream, payload: ByteArray) {
        out.writeInt(payload.size)
        out.write(payload)
        out.flush()
    }

    private fun readFrame(input: DataInputStream): ByteArray {
        val len = input.readInt()
        if (len < 0 || len > MAX_FRAME_BYTES) throw IOException("nieprawidłowa długość ramki: $len")
        return ByteArray(len).also { input.readFully(it) }
    }

    private fun handleIncomingFrame(pkt254: ByteArray, transport: String, rssi: Int?) {
        val res = engine.ingestFrame(pkt254, currentEpochHour())
        when {
            res.startsWith("MSG|") -> {
                val parts = res.split("|", limit = 5)
                if (parts.size == 5) {
                    saveCounters()
                    val senderName = parts[2]
                    val seq = parts[3]
                    val text = parts[4]
                    val rssiLabel = if (rssi != null) " • ${rssi} dBm" else ""
                    val msg = ChatMessage(
                        sender = senderName,
                        text = text,
                        isMine = false,
                        transport = "$transport$rssiLabel",
                        timestamp = timeFmt.format(Date()),
                        status = "Odszyfrowano E2E (#$seq)"
                    )
                    synchronized(messageHistory) { messageHistory.add(msg) }
                    onChatUpdated?.invoke(msg)
                }
            }
            res.startsWith("REJ|") -> Log.d(TAG, "Ramka odrzucona: $res")
        }
    }

    private fun currentEpochHour(): Long = System.currentTimeMillis() / 3_600_000L

    private fun prefs() = getSharedPreferences("aether_prefs", MODE_PRIVATE)

    /** Każda awaria radia trafia do logcat (tag AETHER), powiadomienia i — jeśli UI jest podpięte — toastu. */
    private fun notifyError(msg: String) {
        Log.e(TAG, msg)
        updateNotification("Błąd: $msg")
        onStatusToast?.invoke(msg)
    }

    fun pushTelemetry() {
        onTelemetryUpdated?.invoke(
            RadioTelemetry(
                powerMode = powerMode,
                beaconOn = beaconOn,
                scanOn = scanOn,
                relayBufferCount = engine.bufferCount(),
                syncCount = syncCount.get(),
                lastRssi = lastRssi,
                pairedPeerName = pairedPeerName,
                role = role
            )
        )
    }

    private fun updateNotification(text: String) {
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(1001, buildNotification(text))
    }

    private fun buildNotification(text: String): Notification {
        val channelId = "aether_l0_radio"
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(channelId, "AETHER Off-Grid Radio", NotificationManager.IMPORTANCE_LOW)
        )
        return NotificationCompat.Builder(this, channelId)
            .setContentTitle("AETHER Zero-Infrastructure")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setOngoing(true)
            .build()
    }
}
