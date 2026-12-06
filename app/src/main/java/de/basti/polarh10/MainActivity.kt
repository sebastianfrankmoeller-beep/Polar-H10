package de.basti.polarh10

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import kotlin.math.sqrt

@SuppressLint("MissingPermission")
class MainActivity : Activity() {

    companion object {
        val HR_SERVICE: UUID = UUID.fromString("0000180d-0000-1000-8000-00805f9b34fb")
        val HR_CHAR: UUID = UUID.fromString("00002a37-0000-1000-8000-00805f9b34fb")
        val BAT_SERVICE: UUID = UUID.fromString("0000180f-0000-1000-8000-00805f9b34fb")
        val BAT_CHAR: UUID = UUID.fromString("00002a19-0000-1000-8000-00805f9b34fb")
        val CCC: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
        const val REQ = 42
        const val PREFS = "polar"
    }

    private val main = Handler(Looper.getMainLooper())
    private var adapter: BluetoothAdapter? = null
    private var gatt: BluetoothGatt? = null
    private var scanning = false
    private var wantConnection = true

    // Daten
    private var battery = -1
    private val hrHistory = ArrayList<Int>()
    private val rr = ArrayList<Double>()
    private var hrMin = 999
    private var hrMax = 0
    private var hrSum = 0L
    private var hrCount = 0
    private var sessionStart = 0L
    private var deviceName = ""

    // UI
    private lateinit var status: TextView
    private lateinit var batText: TextView
    private lateinit var batBar: ProgressBar
    private lateinit var batInfo: TextView
    private lateinit var hrText: TextView
    private lateinit var hrInfo: TextView
    private lateinit var hrvText: TextView
    private lateinit var chart: HrChart
    private lateinit var history: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        buildUi()
        adapter = (getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
        renderHistory()
    }

    override fun onStart() {
        super.onStart()
        wantConnection = true
        if (!hasPermissions()) {
            requestPermissions(neededPermissions(), REQ)
        } else {
            startConnection()
        }
    }

    override fun onStop() {
        super.onStop()
        wantConnection = false
        main.removeCallbacksAndMessages(null)
        stopScan()
        gatt?.close()
        gatt = null
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, res: IntArray) {
        if (code == REQ) {
            if (hasPermissions()) startConnection()
            else status.text = "Bluetooth-Berechtigung fehlt – bitte in den App-Einstellungen erlauben"
        }
    }

    private fun neededPermissions(): Array<String> =
        if (Build.VERSION.SDK_INT >= 31)
            arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        else arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)

    private fun hasPermissions() = neededPermissions().all {
        checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED
    }

    // ---------- Verbindung ----------

    private fun startConnection() {
        val ad = adapter
        if (ad == null || !ad.isEnabled) {
            status.text = "Bluetooth ist aus – bitte einschalten"
            main.postDelayed({ if (wantConnection) startConnection() }, 3000)
            return
        }
        if (gatt != null) return
        val saved = getSharedPreferences(PREFS, MODE_PRIVATE).getString("addr", null)
        if (saved != null) {
            status.text = "Verbinde mit gespeichertem Gurt …"
            connect(ad.getRemoteDevice(saved))
        } else {
            startScan()
        }
    }

    private fun startScan() {
        val scanner = adapter?.bluetoothLeScanner ?: return
        if (scanning) return
        scanning = true
        status.text = "Suche Polar H10 … (Gurt anfeuchten und anlegen)"
        scanner.startScan(scanCb)
        main.postDelayed({
            if (scanning) {
                stopScan()
                if (wantConnection && gatt == null) startScan()
            }
        }, 20000)
    }

    private fun stopScan() {
        if (!scanning) return
        scanning = false
        try { adapter?.bluetoothLeScanner?.stopScan(scanCb) } catch (_: Exception) {}
    }

    private val scanCb = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val name = result.device.name ?: result.scanRecord?.deviceName ?: return
            if (name.startsWith("Polar H10")) {
                stopScan()
                getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                    .putString("addr", result.device.address).apply()
                connect(result.device)
            }
        }

        override fun onScanFailed(errorCode: Int) {
            scanning = false
            status.text = "Scan fehlgeschlagen (Fehler $errorCode)"
        }
    }

    private fun connect(dev: BluetoothDevice) {
        main.post {
            status.text = "Verbinde …"
            gatt?.close()
            gatt = dev.connectGatt(this, false, gattCb, BluetoothDevice.TRANSPORT_LE)
        }
    }

    private fun scheduleReconnect() {
        gatt?.close(); gatt = null
        if (!wantConnection) return
        status.text = "Verbindung getrennt – versuche erneut …"
        main.postDelayed({ if (wantConnection && gatt == null) startConnection() }, 3000)
    }

    private val gattCb = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, st: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                main.post { status.text = "Verbunden – lese Dienste …" }
                g.discoverServices()
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                main.post { scheduleReconnect() }
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, st: Int) {
            deviceName = g.device.name ?: "Polar H10"
            sessionStart = System.currentTimeMillis()
            hrMin = 999; hrMax = 0; hrSum = 0; hrCount = 0
            main.post { status.text = "Verbunden: $deviceName" }
            val bat = g.getService(BAT_SERVICE)?.getCharacteristic(BAT_CHAR)
            if (bat != null) g.readCharacteristic(bat) else enableHr(g)
        }

        @Deprecated("Deprecated in Java")
        override fun onCharacteristicRead(g: BluetoothGatt, c: BluetoothGattCharacteristic, st: Int) {
            if (c.uuid == BAT_CHAR && st == BluetoothGatt.GATT_SUCCESS) {
                val v = c.value
                if (v != null && v.isNotEmpty()) main.post { setBattery(v[0].toInt() and 0xFF) }
            }
            enableHr(g)
        }

        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, st: Int) {
            if (d.characteristic.uuid == HR_CHAR) {
                // Danach Batterie-Benachrichtigung (falls vorhanden)
                val bat = g.getService(BAT_SERVICE)?.getCharacteristic(BAT_CHAR)
                if (bat != null && (bat.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0) {
                    g.setCharacteristicNotification(bat, true)
                    bat.getDescriptor(CCC)?.let {
                        it.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                        g.writeDescriptor(it)
                    }
                }
            }
        }

        @Deprecated("Deprecated in Java")
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
            val v = c.value ?: return
            when (c.uuid) {
                HR_CHAR -> parseHr(v)
                BAT_CHAR -> if (v.isNotEmpty()) main.post { setBattery(v[0].toInt() and 0xFF) }
            }
        }
    }

    private fun enableHr(g: BluetoothGatt) {
        val c = g.getService(HR_SERVICE)?.getCharacteristic(HR_CHAR) ?: return
        g.setCharacteristicNotification(c, true)
        c.getDescriptor(CCC)?.let {
            it.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
            g.writeDescriptor(it)
        }
    }

    // ---------- Daten ----------

    private fun parseHr(v: ByteArray) {
        if (v.isEmpty()) return
        val flags = v[0].toInt() and 0xFF
        var i = 1
        val hr: Int
        if (flags and 0x01 != 0) {
            hr = (v[i].toInt() and 0xFF) or ((v[i + 1].toInt() and 0xFF) shl 8); i += 2
        } else {
            hr = v[i].toInt() and 0xFF; i += 1
        }
        if (flags and 0x08 != 0) i += 2
        val rrList = ArrayList<Double>()
        if (flags and 0x10 != 0) {
            while (i + 1 < v.size) {
                val raw = (v[i].toInt() and 0xFF) or ((v[i + 1].toInt() and 0xFF) shl 8)
                rrList.add(raw * 1000.0 / 1024.0); i += 2
            }
        }
        val contactSupported = flags and 0x04 != 0
        val contact = if (contactSupported) (flags and 0x02 != 0) else true
        main.post { onHr(hr, rrList, contact) }
    }

    private fun onHr(hr: Int, rrNew: List<Double>, contact: Boolean) {
        hrText.text = if (hr > 0) "$hr" else "--"
        if (!contact) {
            hrInfo.text = "Kein Hautkontakt – Gurt anfeuchten / enger stellen"
            return
        }
        if (hr > 0) {
            hrHistory.add(hr)
            while (hrHistory.size > 300) hrHistory.removeAt(0)
            hrMin = minOf(hrMin, hr); hrMax = maxOf(hrMax, hr)
            hrSum += hr; hrCount++
            chart.setData(hrHistory)
        }
        rr.addAll(rrNew)
        while (rr.size > 60) rr.removeAt(0)
        val mins = (System.currentTimeMillis() - sessionStart) / 60000
        hrInfo.text = "Min $hrMin · Ø ${if (hrCount > 0) hrSum / hrCount else 0} · Max $hrMax · Dauer $mins min"
        hrvText.text = if (rr.size >= 5) {
            var s = 0.0
            for (k in 1 until rr.size) { val d = rr[k] - rr[k - 1]; s += d * d }
            val rmssd = sqrt(s / (rr.size - 1))
            "HRV (RMSSD): ${"%.0f".format(rmssd)} ms · Ø RR ${"%.0f".format(rr.average())} ms"
        } else "HRV: sammle Daten …"
    }

    private fun setBattery(level: Int) {
        battery = level
        batText.text = "$level %"
        batBar.progress = level
        val col = when {
            level <= 15 -> "#FF4D5A"
            level <= 40 -> "#FFB020"
            else -> "#34D399"
        }
        batText.setTextColor(Color.parseColor(col))
        batBar.progressTintList = android.content.res.ColorStateList.valueOf(Color.parseColor(col))
        batInfo.text = when {
            level <= 15 -> "Batterie fast leer – bald wechseln (CR2025)"
            level <= 40 -> "Batterie wird schwächer"
            else -> "Batterie in Ordnung"
        }
        // Verlauf nur bei Änderung speichern
        val sp = getSharedPreferences(PREFS, MODE_PRIVATE)
        val list = sp.getString("hist", "")!!.split("|").filter { it.isNotBlank() }.toMutableList()
        val last = list.lastOrNull()?.split(",")?.getOrNull(1)?.toIntOrNull()
        if (last != level) {
            list.add("${System.currentTimeMillis()},$level")
            while (list.size > 50) list.removeAt(0)
            sp.edit().putString("hist", list.joinToString("|")).apply()
            renderHistory()
        }
        // Batterie regelmäßig neu lesen (falls keine Notifications kommen)
        main.removeCallbacks(batPoll)
        main.postDelayed(batPoll, 60000)
    }

    private val batPoll = object : Runnable {
        override fun run() {
            val g = gatt ?: return
            g.getService(BAT_SERVICE)?.getCharacteristic(BAT_CHAR)?.let { g.readCharacteristic(it) }
            main.postDelayed(this, 60000)
        }
    }

    private fun renderHistory() {
        val sp = getSharedPreferences(PREFS, MODE_PRIVATE)
        val list = sp.getString("hist", "")!!.split("|").filter { it.isNotBlank() }
        if (list.isEmpty()) { history.text = "Noch keine Messungen gespeichert"; return }
        val f = SimpleDateFormat("dd.MM. HH:mm", Locale.GERMANY)
        history.text = list.takeLast(8).reversed().joinToString("\n") {
            val p = it.split(",")
            "${f.format(Date(p[0].toLong()))}   ${p[1]} %"
        }
    }

    // ---------- UI ----------

    private fun tv(size: Float, color: String, bold: Boolean = false) = TextView(this).apply {
        textSize = size; setTextColor(Color.parseColor(color))
        if (bold) typeface = Typeface.DEFAULT_BOLD
    }

    private fun buildUi() {
        val pad = (16 * resources.displayMetrics.density).toInt()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#111418"))
            setPadding(pad, pad * 2, pad, pad)
        }
        status = tv(14f, "#8A929C").apply { text = "Starte …" }
        root.addView(status)

        root.addView(tv(14f, "#8A929C").apply { text = "BATTERIE"; setPadding(0, pad, 0, 0) })
        batText = tv(56f, "#E6E9ED", true).apply { text = "-- %" }
        root.addView(batText)
        batBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply { max = 100 }
        root.addView(batBar, LinearLayout.LayoutParams(-1, pad))
        batInfo = tv(14f, "#8A929C").apply { text = "Warte auf Gurt …" }
        root.addView(batInfo)

        root.addView(tv(14f, "#8A929C").apply { text = "PULS (bpm)"; setPadding(0, pad, 0, 0) })
        hrText = tv(72f, "#FF4D5A", true).apply { text = "--" }
        root.addView(hrText)
        hrInfo = tv(14f, "#8A929C")
        root.addView(hrInfo)
        hrvText = tv(16f, "#E6E9ED").apply { setPadding(0, pad / 2, 0, pad / 2) }
        root.addView(hrvText)

        chart = HrChart(this)
        root.addView(chart, LinearLayout.LayoutParams(-1, pad * 12))

        root.addView(tv(14f, "#8A929C").apply { text = "AKKU-VERLAUF"; setPadding(0, pad, 0, 0) })
        history = tv(15f, "#E6E9ED")
        root.addView(history)

        setContentView(ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#111418"))
            addView(root)
        })
    }
}
