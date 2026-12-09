package org.aether.radio

import android.Manifest
import android.annotation.SuppressLint
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.location.LocationManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.PowerManager
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView

/**
 * AETHER v0.4.0 — Ultra-Lightweight, True-Black OLED Modern Off-Grid Messenger UI.
 *
 * Design principles:
 *  - Pure #000000 OLED canvas (pixels physically OFF -> minimal screen power)
 *  - Zero heavy UI frameworks -> < 3 MB APK, instant launch, minimal RAM
 *  - Skan BLE w trybie LOW_POWER po zminimalizowaniu, LOW_LATENCY gdy aplikacja jest na ekranie
 *  - Parowanie offline (hasło + jawny wybór roli A/B) + transport BLE L2CAP (DTN) i ultradźwięk 19.5 kHz
 */
class MainActivity : AppCompatActivity() {

    private var bleService: AetherBleService? = null
    private lateinit var statusLine: TextView
    private lateinit var telemetryPills: TextView
    private lateinit var powerBtn: Button
    private lateinit var recycler: RecyclerView
    private lateinit var inputBox: EditText
    private lateinit var adapter: ChatAdapter
    private var manualEcoLock = false

    private val permLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { granted ->
        // Bez uprawnień radiowych serwis padłby na SecurityException — mówimy wprost, czego brakuje.
        val missing = requiredRadioPermissions().filter { granted[it] != true && !hasPermission(it) }
        if (missing.isEmpty()) {
            startAndBindService()
        } else {
            statusLine.text = "Brak uprawnień: ${missing.joinToString { it.substringAfterLast('.') }}"
            Toast.makeText(this, "AETHER potrzebuje uprawnień Bluetooth, by działać offline.", Toast.LENGTH_LONG).show()
        }
    }

    private val conn = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val svc = (service as AetherBleService.LocalBinder).getService()
            bleService = svc
            adapter.replaceAll(svc.historySnapshot())
            svc.onChatUpdated = { msg ->
                runOnUiThread {
                    adapter.addMessage(msg)
                    recycler.scrollToPosition((adapter.itemCount - 1).coerceAtLeast(0))
                }
            }
            // Status „Przekazano ✓” zmienia istniejące dymki, więc odświeżamy całą listę.
            svc.onHistoryChanged = {
                runOnUiThread { adapter.replaceAll(svc.historySnapshot()) }
            }
            svc.onTelemetryUpdated = { tel ->
                runOnUiThread { renderTelemetry(tel) }
            }
            svc.onStatusToast = { msg ->
                runOnUiThread { Toast.makeText(this@MainActivity, msg, Toast.LENGTH_SHORT).show() }
            }
            if (!manualEcoLock) svc.setPowerMode(PowerMode.ACTIVE_CHAT)
            svc.pushTelemetry()
            if (!svc.isPaired()) showPairingDialog()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            bleService = null
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(buildOledUi())
        requestRadioPermissions()
    }

    override fun onResume() {
        super.onResume()
        if (!manualEcoLock) bleService?.setPowerMode(PowerMode.ACTIVE_CHAT)
    }

    override fun onPause() {
        super.onPause()
        // Drop to ultra-low-power ECO_SLEEP (0.8% duty cycle) immediately when screen turns off!
        bleService?.setPowerMode(PowerMode.ECO_SLEEP)
    }

    private fun buildOledUi(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#000000"))
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        // --- TOP HEADER BAR (OLED Dark Surface) ---
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.parseColor("#090D16"))
            setPadding(dp(16), dp(14), dp(12), dp(12))
        }

        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val title = TextView(this).apply {
            text = "AETHER"
            textSize = 18f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#F8FAFC"))
            letterSpacing = 0.08f
        }
        statusLine = TextView(this).apply {
            text = "Zero-Internet • Inicjalizacja..."
            textSize = 11.5f
            setTextColor(Color.parseColor("#10B981"))
        }
        titleCol.addView(title)
        titleCol.addView(statusLine)

        powerBtn = makePillButton("ECO", "#0F172A", "#38BDF8") {
            manualEcoLock = !manualEcoLock
            val next = if (manualEcoLock) PowerMode.ECO_SLEEP else PowerMode.ACTIVE_CHAT
            bleService?.setPowerMode(next)
            Toast.makeText(this, "Tryb zasilania: ${next.label}", Toast.LENGTH_SHORT).show()
        }
        val pairBtn = makePillButton("PARUJ", "#1E293B", "#F8FAFC") { showPairingDialog() }
        val logBtn = makePillButton("LOG", "#1E293B", "#94A3B8") { showDiagnosticLog() }

        header.addView(titleCol)
        header.addView(powerBtn)
        header.addView(spaceX(6))
        header.addView(pairBtn)
        header.addView(spaceX(6))
        header.addView(logBtn)
        root.addView(header)

        // --- TELEMETRY STRIP (beacon / skan / bufor kuriera DTN) ---
        telemetryPills = TextView(this).apply {
            text = "Beacon — • Skan — • Kurier DTN: 0"
            textSize = 10.5f
            setTextColor(Color.parseColor("#94A3B8"))
            setBackgroundColor(Color.parseColor("#05080F"))
            setPadding(dp(16), dp(6), dp(16), dp(6))
        }
        root.addView(telemetryPills)

        // --- MESSAGE STREAM ---
        adapter = ChatAdapter()
        recycler = RecyclerView(this).apply {
            layoutManager = LinearLayoutManager(this@MainActivity).apply { stackFromEnd = true }
            adapter = this@MainActivity.adapter
            setPadding(dp(12), dp(8), dp(12), dp(8))
            clipToPadding = false
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        root.addView(recycler)

        // --- AIR-GAP ULTRASONIC QUICK BAR ---
        val airGapBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.parseColor("#070B12"))
            setPadding(dp(12), dp(6), dp(12), dp(6))
        }
        val btnAudioTx = makePillButton("🔊 Wyślij 19.5 kHz", "#172554", "#93C5FD") {
            val txt = inputBox.text.toString().trim()
            if (txt.isEmpty()) {
                Toast.makeText(this, "Wpisz najpierw wiadomość poniżej", Toast.LENGTH_SHORT).show()
            } else {
                inputBox.text.clear()
                bleService?.sendTextViaUltrasonic(txt)
            }
        }
        val btnAudioRx = makePillButton("🎙 Nasłuch 19.5 kHz", "#14532D", "#86EFAC") {
            bleService?.listenUltrasonic()
        }
        airGapBar.addView(btnAudioTx)
        airGapBar.addView(spaceX(8))
        airGapBar.addView(btnAudioRx)
        root.addView(airGapBar)

        // --- COMPOSER BAR ---
        val composer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.parseColor("#0B1120"))
            setPadding(dp(10), dp(8), dp(10), dp(10))
        }
        inputBox = EditText(this).apply {
            hint = "Napisz bez internetu (maks. 182 B)..."
            setHintTextColor(Color.parseColor("#64748B"))
            setTextColor(Color.parseColor("#F8FAFC"))
            textSize = 14.5f
            background = roundedBg("#111827", "#1E293B", 20f)
            setPadding(dp(14), dp(10), dp(14), dp(10))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val sendBtn = makePillButton("WYŚLIJ", "#1F6FEB", "#FFFFFF") {
            val txt = inputBox.text.toString().trim()
            if (txt.isNotEmpty()) {
                inputBox.text.clear()
                bleService?.sendTextViaBle(txt, urgent = false)
            }
        }
        composer.addView(inputBox)
        composer.addView(spaceX(8))
        composer.addView(sendBtn)
        root.addView(composer)

        return root
    }

    private fun renderTelemetry(tel: RadioTelemetry) {
        val peer = tel.pairedPeerName?.let { "$it (rola ${tel.role})" } ?: "Niesparowany (kliknij PARUJ)"
        statusLine.text = "$peer • ${tel.powerMode.label}"
        val rssi = tel.lastRssi?.let { " • ${it} dBm" } ?: ""
        telemetryPills.text = if (!tel.bluetoothOn) {
            "Bluetooth WYŁĄCZONY — włącz go (tryb samolotowy też go wyłącza)"
        } else {
            val beacon = if (tel.beaconOn) "Beacon ON" else "Beacon OFF"
            val scan = if (tel.scanOn) "Skan ON" else "Skan OFF"
            "$beacon • $scan • Kurier DTN: ${tel.relayBufferCount} • Synchronizacje: ${tel.syncCount}$rssi"
        }
        powerBtn.text = if (manualEcoLock) "ECO ON" else "AUTO"
    }

    private fun showPairingDialog() {
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(16), dp(20), dp(8))
        }
        val etName = EditText(this).apply {
            hint = "Nazwa kontaktu (np. Żona / Mąż)"
        }
        val etPass = EditText(this).apply {
            hint = "Wspólne hasło parowania offline"
        }
        layout.addView(etName)
        layout.addView(etPass)

        // Role muszą być RÓŻNE na obu telefonach (A/A albo B/B = klucze się nie zgodzą),
        // więc nie ma wartości domyślnej — każdy telefon wybiera rolę świadomie.
        fun pair(isInitiator: Boolean) {
            val pass = etPass.text.toString()
            if (pass.isBlank()) {
                Toast.makeText(this, "Hasło nie może być puste.", Toast.LENGTH_LONG).show()
                return
            }
            val name = etName.text.toString().ifBlank { "Kontakt" }
            bleService?.configurePairing(name, pass, isInitiator)
        }

        AlertDialog.Builder(this)
            .setTitle("Parowanie Offline (Zero Serwerów)")
            .setMessage("Wpiszcie to samo hasło na obu telefonach. Na jednym naciśnij „Jestem A”, na drugim „Jestem B”.")
            .setView(layout)
            .setPositiveButton("Jestem A") { _, _ -> pair(isInitiator = true) }
            .setNeutralButton("Jestem B") { _, _ -> pair(isInitiator = false) }
            .setNegativeButton("Później", null)
            .show()
    }

    /** Uprawnienia, bez których radio nie wystartuje (mikrofon i powiadomienia są opcjonalne). */
    private fun requiredRadioPermissions(): List<String> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            listOf(
                Manifest.permission.BLUETOOTH_ADVERTISE,
                Manifest.permission.BLUETOOTH_SCAN,
                Manifest.permission.BLUETOOTH_CONNECT,
            )
        } else {
            // Android 10–11: skan BLE wymaga lokalizacji.
            listOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }

    private fun hasPermission(perm: String) =
        ContextCompat.checkSelfPermission(this, perm) == PackageManager.PERMISSION_GRANTED

    private fun requestRadioPermissions() {
        val perms = requiredRadioPermissions().toMutableList()
        perms += Manifest.permission.RECORD_AUDIO
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            perms += Manifest.permission.POST_NOTIFICATIONS
        }
        permLauncher.launch(perms.toTypedArray())
    }

    /** Log diagnostyczny radia do skopiowania i wklejenia — test w terenie bez komputera. */
    private fun showDiagnosticLog() {
        val log = bleService?.diagnosticLog()?.ifEmpty { null }
            ?: "Brak wpisów — serwis radia nie działa (sprawdź uprawnienia)."
        val body = TextView(this).apply {
            text = log
            typeface = Typeface.MONOSPACE
            textSize = 10f
            setTextIsSelectable(true)
            setPadding(dp(16), dp(8), dp(16), dp(8))
        }
        val scroll = ScrollView(this).apply {
            addView(body)
            post { fullScroll(View.FOCUS_DOWN) }
        }
        AlertDialog.Builder(this)
            .setTitle("Log diagnostyczny AETHER")
            .setView(scroll)
            .setPositiveButton("Kopiuj") { _, _ ->
                getSystemService(ClipboardManager::class.java)
                    .setPrimaryClip(ClipData.newPlainText("AETHER log", log))
                Toast.makeText(this, "Skopiowano — wklej w czacie z Claude", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Zamknij", null)
            .show()
    }

    /**
     * Bez wyjątku od optymalizacji baterii Doze i nakładki producentów (Samsung, Xiaomi, Huawei)
     * usypiają AETHER przy zgaszonym ekranie — a telefon w kieszeni to cały sens kuriera DTN.
     */
    @SuppressLint("BatteryLife")
    private fun requestBatteryExemption() {
        val pm = getSystemService(PowerManager::class.java)
        if (pm.isIgnoringBatteryOptimizations(packageName)) return
        runCatching {
            startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
        }
    }

    private fun startAndBindService() {
        // Android 10–11 przy wyłączonej lokalizacji zwraca pusty skan BLE bez żadnego błędu.
        val lm = getSystemService(LocationManager::class.java)
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S && !lm.isLocationEnabled) {
            Toast.makeText(this, "Włącz lokalizację — bez niej Android 10/11 nie widzi innych telefonów.", Toast.LENGTH_LONG).show()
        }
        val intent = Intent(this, AetherBleService::class.java)
        ContextCompat.startForegroundService(this, intent)
        bindService(intent, conn, Context.BIND_AUTO_CREATE)
        requestBatteryExemption()
    }

    override fun onDestroy() {
        bleService?.onChatUpdated = null
        bleService?.onTelemetryUpdated = null
        bleService?.onStatusToast = null
        bleService?.onHistoryChanged = null
        runCatching { unbindService(conn) }
        super.onDestroy()
    }

    // --- UI Helpers ---
    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
    private fun spaceX(v: Int) = View(this).apply { layoutParams = LinearLayout.LayoutParams(dp(v), 1) }

    private fun roundedBg(fillHex: String, strokeHex: String, radiusDp: Float) = GradientDrawable().apply {
        setColor(Color.parseColor(fillHex))
        setStroke(dp(1), Color.parseColor(strokeHex))
        cornerRadius = radiusDp * resources.displayMetrics.density
    }

    private fun makePillButton(label: String, bgHex: String, fgHex: String, onClick: () -> Unit): Button =
        Button(this).apply {
            text = label
            textSize = 11.5f
            isAllCaps = false
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor(fgHex))
            background = roundedBg(bgHex, bgHex, 16f)
            minHeight = 0
            minimumHeight = 0
            minWidth = 0
            minimumWidth = 0
            setPadding(dp(12), dp(7), dp(12), dp(7))
            setOnClickListener { onClick() }
        }

    // --- Ultra-Lightweight Chat Bubble Adapter ---
    inner class ChatAdapter : RecyclerView.Adapter<ChatAdapter.VH>() {
        private val items = ArrayList<ChatMessage>()

        fun replaceAll(list: List<ChatMessage>) {
            items.clear()
            items.addAll(list)
            notifyDataSetChanged()
        }

        fun addMessage(m: ChatMessage) {
            items.add(m)
            notifyItemInserted(items.size - 1)
        }

        inner class VH(val container: LinearLayout, val bubble: LinearLayout, val body: TextView, val meta: TextView) :
            RecyclerView.ViewHolder(container)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val container = LinearLayout(parent.context).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { setMargins(0, dp(4), 0, dp(4)) }
            }
            val bubble = LinearLayout(parent.context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(14), dp(9), dp(14), dp(8))
            }
            val body = TextView(parent.context).apply {
                textSize = 15f
                setTextColor(Color.parseColor("#F8FAFC"))
            }
            val meta = TextView(parent.context).apply {
                textSize = 10.5f
                setTextColor(Color.parseColor("#94A3B8"))
                setPadding(0, dp(3), 0, 0)
            }
            bubble.addView(body)
            bubble.addView(meta)
            container.addView(bubble)
            return VH(container, bubble, body, meta)
        }

        override fun onBindViewHolder(holder: VH, position: Int) {
            val m = items[position]
            holder.container.gravity = if (m.isMine) Gravity.END else Gravity.START
            holder.bubble.background = if (m.isMine) {
                roundedBg("#1D4ED8", "#2563EB", 16f)
            } else {
                roundedBg("#111827", "#1F2937", 16f)
            }
            holder.body.text = m.text
            holder.meta.text = "${m.sender} • ${m.timestamp} • ${m.transport} • ${m.status}"
        }

        override fun getItemCount(): Int = items.size
    }
}
