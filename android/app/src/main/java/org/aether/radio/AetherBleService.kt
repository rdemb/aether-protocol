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
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.util.AtomicFile
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.*
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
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
    var status: String = "Wysłano (254 B)",
    // Własna wiadomość czeka na potwierdzoną wymianę z peerem (wtedy status „Przekazano ✓”).
    var awaitingHandover: Boolean = false,
    val createdMs: Long = SystemClock.elapsedRealtime()
)

/**
 * Tryb pracy radia = tryb skanowania BLE, który kontroler realizuje sam, bez budzenia CPU.
 * ECO to BALANCED, nie LOW_POWER: przy zgaszonym ekranie AOSP (ScanManager, Android 13+) zamienia
 * LOW_POWER na okno 512 ms co 10,24 s — dwie osoby mijające się na ulicy by się nie zauważyły.
 */
enum class PowerMode(val label: String, val scanMode: Int) {
    ECO_SLEEP("ECO", ScanSettings.SCAN_MODE_BALANCED),
    ACTIVE_CHAT("CZAT", ScanSettings.SCAN_MODE_LOW_LATENCY),
}

data class RadioTelemetry(
    val powerMode: PowerMode,
    val bluetoothOn: Boolean,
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
        // Ile czekamy przed close(): stos BT porzuca dane, których jeszcze nie wysłał w eter.
        private const val LINGER_MS = 600L
        private const val RETRY_MS = 15_000L
        private const val MAX_FRAME_BYTES = 1 shl 20
        private const val MAX_LOG_LINES = 300
    }

    inner class LocalBinder : Binder() {
        fun getService(): AetherBleService = this@AetherBleService
    }

    private val binder = LocalBinder()
    // Błąd w tle (np. brak uprawnienia, nieobsługiwane audio) trafia do logu zamiast zabijać aplikację.
    private val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.Default +
            CoroutineExceptionHandler { _, e -> trace("Błąd w tle", e) }
    )
    private val timeFmt = SimpleDateFormat("HH:mm", Locale.getDefault())
    private val logTimeFmt = SimpleDateFormat("HH:mm:ss", Locale.getDefault())
    private val diag = ArrayDeque<String>()
    private val stateFile by lazy { AtomicFile(File(filesDir, "engine_state.bin")) }

    private lateinit var bluetoothAdapter: BluetoothAdapter
    private lateinit var engine: AetherNativeBridge
    private lateinit var ultrasonicModem: AetherUltrasonicModem

    private val messageHistory = ArrayList<ChatMessage>()

    // Losowy identyfikator węzła w beaconie: strona z mniejszym nonce inicjuje połączenie.
    private val nodeNonce = Random.nextInt()
    @Volatile private var powerMode = PowerMode.ECO_SLEEP
    @Volatile private var radioRunning = false
    @Volatile private var advertisingSet: AdvertisingSet? = null
    @Volatile private var beaconOn = false
    // Digest ogłaszany w beaconie. Callback skanu (wątek główny) porównuje się z nim, zamiast pytać
    // silnik — mutex silnika trzyma composeMessage przez cały PoW (1–3 s), co zamroziłoby UI.
    @Volatile private var advertisedDigest = 0L
    @Volatile private var scanOn = false
    // Nowe obiekty callbacków przy każdym starcie: po wyłączeniu Bluetooth stos może dalej trzymać
    // stare i odrzucić ponowny start („already started”).
    private var advCallback: AdvertisingSetCallback? = null
    private var scanCallback: ScanCallback? = null
    private var serverSocket: BluetoothServerSocket? = null
    private var localPsm = 0
    private val openSockets = ConcurrentHashMap.newKeySet<BluetoothSocket>()
    private val knownPeers = ConcurrentHashMap.newKeySet<Int>()
    // nonce peera -> (digest peera, mój digest) z ostatniej udanej wymiany
    private val syncedState = ConcurrentHashMap<Int, Pair<Long, Long>>()
    private val lastAttemptMs = ConcurrentHashMap<Int, Long>()
    private val clientBusy = AtomicBoolean(false)
    private val syncCount = AtomicInteger(0)
    @Volatile private var lastRssi: Int? = null
    private var pairedPeerName: String? = null
    private var role: String? = null

    @Volatile var onChatUpdated: ((ChatMessage) -> Unit)? = null
    @Volatile var onHistoryChanged: (() -> Unit)? = null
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
        val version = runCatching { packageManager.getPackageInfo(packageName, 0).versionName }.getOrNull()
        trace("Start AETHER $version: ${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}), węzeł ${nodeNonce.hex()}")
        restoreSavedState()
        // EXPORTED: broadcast wysyła proces Bluetooth (nie system_server), a akcja jest chroniona
        // przez system — obca aplikacja nie może jej podrobić.
        ContextCompat.registerReceiver(
            this, btStateReceiver, IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED), ContextCompat.RECEIVER_EXPORTED
        )
        startRadio()
        pushTelemetry()
    }

    override fun onDestroy() {
        // Kolejność: zatrzymaj korutyny i gniazda (odblokowuje czytanie), zapisz stan, dopiero potem zwolnij silnik.
        runCatching { unregisterReceiver(btStateReceiver) }
        scope.cancel()
        stopRadio()
        persistState()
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
            .apply()
        // Nowe parowanie = nowe liczniki wiadomości w pliku stanu.
        persistState()
        trace("Sparowano z „$peerName”, rola $role")
        onStatusToast?.invoke("Sparowano offline z: $peerName (rola $role)")
        pushTelemetry()
    }

    /** Parowanie z zapisanego hasła + stan silnika z pliku (liczniki, znane SID, niewysłane wiadomości). */
    private fun restoreSavedState() {
        val prefs = prefs()
        val epoch = currentEpochHour()
        val name = prefs.getString("peer_name", null)
        val pass = prefs.getString("passphrase", null)
        if (name != null && pass != null) {
            val init = prefs.getBoolean("is_initiator", true)
            engine.pairContact(CONTACT_ID, name, pass, init, epoch)
            pairedPeerName = name
            role = if (init) "A" else "B"
        }
        val blob = runCatching { stateFile.readFully() }.getOrNull()
        when {
            blob == null -> trace("Brak zapisanego stanu (pierwsze uruchomienie)")
            engine.importState(blob, epoch) -> trace("Stan odtworzony z pliku (${blob.size} B)")
            else -> trace("Plik stanu uszkodzony — start od zera", warn = true)
        }
    }

    /** Zapis stanu silnika w jednym pliku atomowym: awaria w trakcie zapisu nie psuje poprzedniej wersji. */
    private fun persistState() {
        val blob = runCatching { engine.exportState() }.getOrElse { return }
        synchronized(stateFile) {
            val out = try {
                stateFile.startWrite()
            } catch (e: IOException) {
                trace("Zapis stanu nieudany", e)
                return
            }
            try {
                out.write(blob)
                stateFile.finishWrite(out)
            } catch (e: IOException) {
                stateFile.failWrite(out)
                trace("Zapis stanu nieudany", e)
            }
        }
    }

    fun isPaired(): Boolean = pairedPeerName != null

    fun historySnapshot(): List<ChatMessage> = synchronized(messageHistory) { ArrayList(messageHistory) }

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
            persistState()
            // Nowy digest w beaconie ściąga peerów w zasięgu do synchronizacji.
            refreshBeacon()
            trace("Wiadomość w outboxie (PoW $powMs ms), czeka na spotkanie")
            val msg = ChatMessage(
                sender = "Ty",
                text = text,
                isMine = true,
                transport = "BLE • DTN",
                timestamp = clock(),
                status = "Zaszyfrowano 254 B • PoW ${powMs} ms • czeka na spotkanie",
                awaitingHandover = true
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
            persistState()
            refreshBeacon()
            val msg = ChatMessage(
                sender = "Ty",
                text = text,
                isMine = true,
                transport = "Ultradźwięk 19.5 kHz",
                timestamp = clock(),
                status = "Nadawanie akustyczne (10.3 s)...",
                // Ramka jest też w outboxie, więc wyjdzie również przez BLE.
                awaitingHandover = true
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
                val kind = handleIncomingFrame(pkt254, "Ultradźwięk 19.5 kHz", null)
                trace("Ultradźwięk: odebrano ramkę ($kind)")
                afterExchange()
            } else {
                onStatusToast?.invoke("Brak ramki 19.5 kHz w tym oknie.")
            }
        }
    }

    // ------------------------------------------------------------------------------------------
    // Radio: beacon + ciągły skan + serwer L2CAP
    // ------------------------------------------------------------------------------------------

    /** Wyłączenie Bluetooth (np. tryb samolotowy) zabija beacon, skan i serwer L2CAP — wznawiamy je po włączeniu. */
    private val btStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)) {
                BluetoothAdapter.STATE_TURNING_OFF, BluetoothAdapter.STATE_OFF -> if (radioRunning) {
                    stopRadio()
                    notifyError("Bluetooth wyłączony — AETHER nie widzi innych telefonów (tryb samolotowy też go wyłącza).")
                    pushTelemetry()
                }
                BluetoothAdapter.STATE_ON -> if (!radioRunning) {
                    trace("Bluetooth włączony — wznawiam radio")
                    startRadio()
                    updateNotification("AETHER • ${powerMode.label} • Bufor DTN: ${engine.bufferCount()}")
                    pushTelemetry()
                }
            }
        }
    }

    private fun startRadio() {
        if (!bluetoothAdapter.isEnabled) {
            notifyError("Bluetooth jest wyłączony — włącz go, AETHER wystartuje sam.")
            return
        }
        radioRunning = true
        startL2capServer()
        startBeacon()
        startScan()
    }

    @SuppressLint("MissingPermission")
    private fun stopRadio() {
        radioRunning = false
        stopScan()
        advCallback?.let { cb -> runCatching { bluetoothAdapter.bluetoothLeAdvertiser?.stopAdvertisingSet(cb) } }
        advCallback = null
        advertisingSet = null
        beaconOn = false
        runCatching { serverSocket?.close() }
        serverSocket = null
        localPsm = 0
        openSockets.forEach { runCatching { it.close() } }
    }

    @SuppressLint("MissingPermission")
    private fun startL2capServer() {
        val server = runCatching { bluetoothAdapter.listenUsingInsecureL2capChannel() }
            .onFailure { notifyError("L2CAP: nie można otworzyć nasłuchu (${it.message})") }
            .getOrNull() ?: return
        serverSocket = server
        localPsm = server.psm
        trace("L2CAP: nasłuch na PSM $localPsm")
        scope.launch(Dispatchers.IO) {
            while (isActive) {
                val socket = try {
                    server.accept()
                } catch (e: IOException) {
                    trace("L2CAP: nasłuch zakończony (${e.message})")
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
        val callback = newAdvCallback()
        advCallback = callback
        runCatching {
            advertiser.startAdvertisingSet(params, currentBeacon().toAdvertiseData(), null, null, null, callback)
        }.onFailure { notifyError("Beacon BLE odrzucony: ${it.message}") }
    }

    @SuppressLint("MissingPermission")
    private fun refreshBeacon() {
        val beacon = currentBeacon()
        val set = advertisingSet ?: return
        runCatching { set.setAdvertisingData(beacon.toAdvertiseData()) }
            .onFailure { trace("Beacon: aktualizacja danych nieudana", it) }
    }

    private fun newAdvCallback() = object : AdvertisingSetCallback() {
        override fun onAdvertisingSetStarted(set: AdvertisingSet?, txPower: Int, status: Int) {
            if (status == AdvertisingSetCallback.ADVERTISE_SUCCESS && set != null) {
                advertisingSet = set
                beaconOn = true
                trace("Beacon nadaje (txPower=$txPower dBm, PSM=$localPsm)")
            } else {
                beaconOn = false
                notifyError("Beacon BLE nie wystartował (kod $status)")
            }
            pushTelemetry()
        }

        override fun onAdvertisingDataSet(set: AdvertisingSet?, status: Int) {
            if (status != AdvertisingSetCallback.ADVERTISE_SUCCESS) {
                trace("Beacon: nowe dane odrzucone (kod $status)", warn = true)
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
        val callback = newScanCallback()
        runCatching { scanner.startScan(listOf(AetherBeacon.scanFilter()), settings, callback) }
            .onSuccess {
                scanCallback = callback
                scanOn = true
                trace("Skan BLE działa (tryb ${powerMode.label})")
            }
            .onFailure { notifyError("Skan BLE odrzucony: ${it.message}") }
    }

    @SuppressLint("MissingPermission")
    private fun stopScan() {
        scanCallback?.let { cb -> runCatching { bluetoothAdapter.bluetoothLeScanner?.stopScan(cb) } }
        scanCallback = null
        scanOn = false
    }

    private fun newScanCallback() = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val beacon = AetherBeacon.parse(result.scanRecord) ?: return
            if (beacon.nonce == nodeNonce) return
            lastRssi = result.rssi
            if (knownPeers.add(beacon.nonce)) {
                trace("Widzę telefon AETHER ${beacon.nonce.hex()} (${result.rssi} dBm, PSM ${beacon.psm})")
            }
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
        if (peer.psm == 0) return
        val myDigest = advertisedDigest
        if (peer.digest == myDigest || syncedState[peer.nonce] == (peer.digest to myDigest)) return
        val now = SystemClock.elapsedRealtime()
        val last = lastAttemptMs[peer.nonce]
        if (last == null && nodeNonce > peer.nonce) {
            lastAttemptMs[peer.nonce] = now
            trace("${peer.nonce.hex()}: oferty się różnią — czekam, aż połączy się sam (zapas ${RETRY_MS / 1000} s)")
            return
        }
        if (last != null && now - last < RETRY_MS) return
        if (!clientBusy.compareAndSet(false, true)) return
        lastAttemptMs[peer.nonce] = now
        trace("${peer.nonce.hex()}: łączę (PSM ${peer.psm}, ${lastRssi} dBm)")
        scope.launch(Dispatchers.IO) {
            try {
                runSyncSession(device.createInsecureL2capChannel(peer.psm), "wychodząca", connectFirst = true)
            } catch (e: IOException) {
                trace("L2CAP: nie można utworzyć kanału (${e.message})", warn = true)
            } finally {
                clientBusy.set(false)
            }
        }
    }

    /**
     * Jedna wymiana przy spotkaniu, symetryczna dla obu stron:
     *   → [nonce][digest][znane SID]      ← to samo od peera
     *   → oferta (ramki, których peer nie zna)      ← oferta peera (przyjmowana od razu)
     *   → potwierdzenie odbioru      ← potwierdzenie
     * Zapis idzie w osobnej korutynie, żeby duże oferty nie zakleszczyły obu stron.
     */
    @SuppressLint("MissingPermission")
    private suspend fun runSyncSession(socket: BluetoothSocket, direction: String, connectFirst: Boolean = false) {
        openSockets.add(socket)
        // Przy zgaszonym ekranie (Doze) CPU nie może zasnąć w połowie wymiany.
        val wakeLock = (getSystemService(POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "aether:sync")
            .apply { acquire(SESSION_TIMEOUT_MS + LINGER_MS) }
        val watchdog = scope.launch {
            delay(SESSION_TIMEOUT_MS)
            runCatching { socket.close() }
        }
        val t0 = SystemClock.elapsedRealtime()
        var stage = if (connectFirst) "łączenie" else "hello"
        var peer = "?"
        var sentFrames = 0
        val received = HashMap<String, Int>()
        var confirmed = false
        try {
            if (connectFirst) socket.connect()
            stage = "hello"
            val epoch = currentEpochHour()
            val input = DataInputStream(socket.inputStream)
            val output = DataOutputStream(socket.outputStream)
            coroutineScope {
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
                peer = peerNonce.hex()
                val offerStartMs = SystemClock.elapsedRealtime()
                val offer = engine.syncOffer(peerHello.copyOfRange(12, peerHello.size), epoch)
                sentFrames = offer.size / FRAME_SIZE
                offerForPeer.complete(offer)

                stage = "oferta"
                val peerOffer = readFrame(input)
                peerOfferReceived.complete(Unit)
                // Ramki peera przyjmujemy od razu: doręczenie nie może zależeć od tego, czy przed
                // zerwaniem łącza zdążymy wymienić potwierdzenia.
                ingestOffer(peerOffer, received)

                stage = "potwierdzenie"
                readFrame(input) // peer odebrał całą naszą ofertę
                writer.join()
                confirmed = true
                syncedState[peerNonce] = peerDigest to engine.inventoryDigest()
                lastAttemptMs.remove(peerNonce)
                markHandedOver(offerStartMs)
            }
            syncCount.incrementAndGet()
            trace("Sync $direction z $peer OK: wysłano $sentFrames, odebrano ${received.describe()} (${SystemClock.elapsedRealtime() - t0} ms)")
            // close() porzuca dane, których stos BT jeszcze nie wysłał — tak ginęło nasze potwierdzenie
            // i peer odrzucał całą wymianę. Dajemy mu czas na wyjście w eter.
            delay(LINGER_MS)
        } catch (e: IOException) {
            trace(
                "Sync $direction z $peer przerwany na etapie „$stage” po ${SystemClock.elapsedRealtime() - t0} ms: " +
                    "${e.message} (wysłano $sentFrames, odebrano ${received.describe()})",
                warn = true
            )
        } finally {
            watchdog.cancel()
            runCatching { socket.close() }
            openSockets.remove(socket)
            if (currentCoroutineContext().isActive && (confirmed || received.isNotEmpty())) afterExchange()
            if (wakeLock.isHeld) wakeLock.release()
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

    private fun ingestOffer(offer: ByteArray, tally: MutableMap<String, Int>) {
        for (i in 0 until offer.size / FRAME_SIZE) {
            val frame = offer.copyOfRange(i * FRAME_SIZE, (i + 1) * FRAME_SIZE)
            tally.merge(handleIncomingFrame(frame, "BLE L2CAP", lastRssi), 1) { a, b -> a + b }
        }
    }

    /** Po wymianie: zapis stanu, nowy digest w beaconie, odświeżenie powiadomienia i UI. */
    private fun afterExchange() {
        persistState()
        refreshBeacon()
        updateNotification("AETHER • ${powerMode.label} • Bufor DTN: ${engine.bufferCount()}")
        pushTelemetry()
    }

    /**
     * Peer potwierdził odbiór oferty, więc każda moja ramka, która była w outboxie, zanim policzyłem
     * ofertę, jest już u niego (wysłana teraz albo znana wcześniej).
     */
    private fun markHandedOver(offerStartMs: Long) {
        val now = clock()
        var changed = false
        synchronized(messageHistory) {
            for (m in messageHistory) {
                if (m.awaitingHandover && m.createdMs < offerStartMs) {
                    m.awaitingHandover = false
                    m.status = "Przekazano przez BLE ✓ $now"
                    changed = true
                }
            }
        }
        if (changed) onHistoryChanged?.invoke()
    }

    /** Zwraca rodzaj wyniku (MSG / RELAY / DUP / DECAY / REJ|powód) do podsumowania sesji w logu. */
    private fun handleIncomingFrame(pkt254: ByteArray, transport: String, rssi: Int?): String {
        val res = engine.ingestFrame(pkt254, currentEpochHour())
        if (!res.startsWith("MSG|")) return if (res.startsWith("REJ|")) res else res.substringBefore('|')
        val parts = res.split("|", limit = 5)
        if (parts.size == 5) {
            val senderName = parts[2]
            val seq = parts[3]
            val text = parts[4]
            val rssiLabel = if (rssi != null) " • ${rssi} dBm" else ""
            val msg = ChatMessage(
                sender = senderName,
                text = text,
                isMine = false,
                transport = "$transport$rssiLabel",
                timestamp = clock(),
                status = "Odszyfrowano E2E (#$seq)"
            )
            synchronized(messageHistory) { messageHistory.add(msg) }
            onChatUpdated?.invoke(msg)
            trace("Odebrano wiadomość #$seq od $senderName ($transport)")
        }
        return "MSG"
    }

    private fun Map<String, Int>.describe(): String =
        if (isEmpty()) "0 ramek" else entries.joinToString { "${it.key}×${it.value}" }

    private fun Int.hex(): String = "%08x".format(this)

    private fun currentEpochHour(): Long = System.currentTimeMillis() / 3_600_000L

    private fun clock(): String = synchronized(timeFmt) { timeFmt.format(Date()) }

    private fun prefs() = getSharedPreferences("aether_prefs", MODE_PRIVATE)

    /** Log do logcat (tag AETHER) i do bufora widocznego w aplikacji (przycisk LOG) — testy bez komputera. */
    private fun trace(msg: String, error: Throwable? = null, warn: Boolean = false) {
        when {
            error != null -> Log.e(TAG, msg, error)
            warn -> Log.w(TAG, msg)
            else -> Log.i(TAG, msg)
        }
        val mark = if (error != null || warn) "!" else " "
        val detail = error?.let { " [${it.javaClass.simpleName}: ${it.message}]" } ?: ""
        synchronized(diag) {
            diag.addLast("${logTimeFmt.format(Date())}$mark $msg$detail")
            while (diag.size > MAX_LOG_LINES) diag.removeFirst()
        }
    }

    fun diagnosticLog(): String = synchronized(diag) { diag.joinToString("\n") }

    /** Każda awaria radia trafia do logu, powiadomienia i — jeśli UI jest podpięte — toastu. */
    private fun notifyError(msg: String) {
        trace(msg, warn = true)
        updateNotification("Błąd: $msg")
        onStatusToast?.invoke(msg)
    }

    fun pushTelemetry() {
        onTelemetryUpdated?.invoke(
            RadioTelemetry(
                powerMode = powerMode,
                bluetoothOn = bluetoothAdapter.isEnabled,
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
