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
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Intent
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Color
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import android.text.InputType
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.WindowManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import kotlin.math.roundToInt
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
        const val REQ_LOC = 43
        const val REQ_NOTIF = 44
        const val PREFS = "polar"
    }

    private val main = Handler(Looper.getMainLooper())
    private var adapter: BluetoothAdapter? = null
    private var scanning = false
    private var scanRole: String? = null
    private var wantConnection = true
    private var screen = "live"

    private lateinit var profile: Profile
    private lateinit var ui: UiSettings

    // Live-Daten
    private var statusMsg = ""
    private var lastHr = 0
    private var contact = true
    private var activeSource = ""
    private val hrHistory = ArrayList<Int>()
    private val rr = ArrayList<Double>()
    private var hrMin = 999
    private var hrMax = 0
    private var hrSum = 0L
    private var hrCount = 0
    private var rmssd = -1.0
    private var avgRr = 0.0

    // Aufzeichnung
    private var recording = false
    private val samples = ArrayList<Sample>()
    private var recStart = 0L
    private var lastSampleT = 0L
    private var kcal = 0.0
    private var trimp = 0.0

    // Sportart, GPS, EKG/Beschleunigung
    private var sport = "Rudern"
    private var distance = 0.0
    private var curSpeed = 0.0
    private var lastLoc: Location? = null
    private var curLat = Double.NaN
    private var curLon = Double.NaN
    private val detector = StrokeDetector()
    private var strokeCount = 0
    private val ecgRing = FloatArray(Pmd.ECG_RATE * 5)
    private var ecgPos = 0
    private var ecgFilled = 0
    private val ecgRec = IntBuf()
    private val accRec = IntBuf()
    private var pmdStart = 0L

    // Sensor-Auswahl
    private val found = LinkedHashMap<String, String>()

    /** Ein verbundenes Gerät (Brustgurt oder Uhr), jeweils eigene Bluetooth-Verbindung. */
    inner class Sensor(val role: String, val label: String) {
        var gatt: BluetoothGatt? = null
        var battery = -1
        var hr = 0
        var hrTime = 0L
        var contact = true
        var connected = false
        var hrEnabled = false
        var name = ""
        var addr: String? = null
        var status = "nicht gewählt"

        fun load() {
            val sp = getSharedPreferences(PREFS, MODE_PRIVATE)
            addr = sp.getString("addr_$role", null)
            name = sp.getString("name_$role", "") ?: ""
            if (addr == null && role == "strap") { // alte Version: ein einzelner Sensor
                addr = sp.getString("addr", null); name = sp.getString("name", "") ?: ""
            }
            status = if (addr != null) "getrennt" else "nicht gewählt"
        }

        fun assign(a: String, n: String) {
            addr = a; name = n
            getSharedPreferences(PREFS, MODE_PRIVATE).edit().putString("addr_$role", a).putString("name_$role", n).apply()
        }

        fun clear() {
            gatt?.close(); gatt = null
            addr = null; name = ""; battery = -1; connected = false; hr = 0; hrEnabled = false
            status = "nicht gewählt"
            getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                .remove("addr_$role").remove("name_$role").remove("addr").remove("name").apply()
        }

        fun fresh(now: Long) = connected && contact && hr > 0 && now - hrTime < 4000

        // Warteschlange: immer nur eine Bluetooth-Operation gleichzeitig
        private val ops = java.util.ArrayDeque<(BluetoothGatt) -> Unit>()
        private var busy = false

        fun resetQueue() { ops.clear(); busy = false }

        fun enqueue(op: (BluetoothGatt) -> Unit) {
            ops.add(op)
            if (!busy) next()
        }

        private fun next() {
            val g = gatt ?: return
            val op = ops.poll()
            if (op == null) { busy = false; return }
            busy = true
            op(g)
        }

        fun done() { busy = false; next() }
    }

    private val strap = Sensor("strap", "Brustgurt")
    private val watch = Sensor("watch", "Uhr")
    private val sensors get() = listOf(strap, watch)

    // UI-Referenzen der Live-Seite
    private var tvStatus: TextView? = null
    private var tvBat: TextView? = null
    private var barBat: ProgressBar? = null
    private var tvBatInfo: TextView? = null
    private var tvHr: TextView? = null
    private var tvHrInfo: TextView? = null
    private var tvZone: TextView? = null
    private var tvZoneRange: TextView? = null
    private var tvHrv: TextView? = null
    private var tvKcal: TextView? = null
    private var tvLoad: TextView? = null
    private var tvStats: TextView? = null
    private var tvTime: TextView? = null
    private var chart: HrChart? = null
    private var tvHist: TextView? = null
    private var tvRec: TextView? = null
    private var deviceBox: LinearLayout? = null
    private var tvStroke: TextView? = null
    private var tvDist: TextView? = null
    private var tvPace: TextView? = null
    private var wave: WaveChart? = null
    private var tvSensorStrap: TextView? = null
    private var tvSensorWatch: TextView? = null
    private var tvWatchBat: TextView? = null

    private val ticker = object : Runnable {
        override fun run() {
            refreshUi()
            main.postDelayed(this, 1000)
        }
    }

    private val fast = object : Runnable {
        override fun run() {
            wave?.let { w ->
                if (ecgFilled > 0) {
                    val n = ecgFilled
                    val out = FloatArray(n)
                    val start = if (ecgFilled < ecgRing.size) 0 else ecgPos
                    for (i in 0 until n) out[i] = ecgRing[(start + i) % ecgRing.size]
                    w.setData(out)
                }
            }
            main.postDelayed(this, 250)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        profile = Profile(this)
        ui = UiSettings(this)
        adapter = (getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
        strap.load(); watch.load()
        sport = getSharedPreferences(PREFS, MODE_PRIVATE).getString("sport", "Rudern") ?: "Rudern"
        show("live")
    }

    override fun onStart() {
        super.onStart()
        wantConnection = true
        main.post(ticker)
        main.post(fast)
        if (!hasPermissions()) requestPermissions(neededPermissions(), REQ) else startConnection()
    }

    override fun onStop() {
        super.onStop()
        main.removeCallbacks(ticker)
        main.removeCallbacks(fast)
        if (!recording) {
            wantConnection = false
            main.removeCallbacksAndMessages(null)
            stopScan()
            for (x in sensors) { x.gatt?.close(); x.gatt = null; x.connected = false; x.hrEnabled = false; if (x.addr != null) x.status = "getrennt" }
        }
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, res: IntArray) {
        if (code == REQ_NOTIF) return
        if (code == REQ_LOC) {
            statusMsg = if (res.isNotEmpty() && res[0] == PackageManager.PERMISSION_GRANTED) "Standort erlaubt – jetzt Training starten" else "Ohne Standort keine Strecke beim Laufen"
            refreshUi()
            return
        }
        if (code == REQ) {
            if (hasPermissions()) startConnection()
            else { statusMsg = "Bluetooth-Berechtigung fehlt – bitte in den App-Einstellungen erlauben"; refreshUi() }
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (screen != "live") show("live") else super.onBackPressed()
    }

    private fun neededPermissions(): Array<String> =
        if (Build.VERSION.SDK_INT >= 31)
            arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        else arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)

    private fun hasPermissions() = neededPermissions().all {
        checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED
    }

    // ================= Verbindung =================

    private fun startConnection() {
        val ad = adapter
        if (ad == null || !ad.isEnabled) {
            statusMsg = "Bluetooth ist aus – bitte einschalten"; refreshUi()
            main.postDelayed({ if (wantConnection) startConnection() }, 3000)
            return
        }
        if (strap.addr == null && watch.addr == null) {
            if (!scanning) startScan("strap")
            return
        }
        for (x in sensors) {
            val a = x.addr
            if (a != null && x.gatt == null) {
                x.status = "verbinde …"
                connect(x, ad.getRemoteDevice(a))
            }
        }
        refreshUi()
    }

    private fun startScan(role: String) {
        val scanner = adapter?.bluetoothLeScanner ?: return
        stopScan()
        scanning = true
        scanRole = role
        found.clear()
        statusMsg = "Suche Pulssensoren für ${if (role == "strap") "den Brustgurt" else "die Uhr"} … (Uhr: Herzfrequenz senden aktivieren)"
        refreshUi(); rebuildDevices()
        val filters = listOf(ScanFilter.Builder().setServiceUuid(ParcelUuid(HR_SERVICE)).build())
        val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
        scanner.startScan(filters, settings, scanCb)
        main.postDelayed({ if (scanning) { stopScan(); statusMsg = "Suche beendet"; refreshUi() } }, 45000)
    }

    private fun stopScan() {
        if (!scanning) return
        scanning = false
        try { adapter?.bluetoothLeScanner?.stopScan(scanCb) } catch (_: Exception) {}
    }

    private val scanCb = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val addr = result.device.address
            if (addr == strap.addr || addr == watch.addr) return
            val name = result.device.name ?: result.scanRecord?.deviceName ?: "Pulssensor"
            val low = name.lowercase()
            val isWatch = Regex("fenix|fēnix|forerunner|garmin|venu|vivo|epix|instinct|enduro|descent").containsMatchIn(low)
            val isStrap = low.contains("h10") || low.contains("h9") || low.contains("polar")
            if (scanRole == "strap" && isWatch) return
            if (scanRole == "watch" && isStrap && !isWatch) return
            if (found[addr] != name) { found[addr] = name; rebuildDevices() }
        }

        override fun onScanFailed(errorCode: Int) {
            scanning = false; statusMsg = "Scan fehlgeschlagen (Fehler $errorCode)"; refreshUi()
        }
    }

    private fun chooseDevice(addr: String, name: String) {
        val role = scanRole ?: "strap"
        stopScan()
        val x = if (role == "strap") strap else watch
        x.gatt?.close(); x.gatt = null
        x.assign(addr, name)
        x.status = "verbinde …"
        statusMsg = ""
        found.clear(); rebuildDevices()
        connect(x, adapter!!.getRemoteDevice(addr))
    }

    private fun connect(x: Sensor, dev: BluetoothDevice) {
        main.post {
            x.gatt?.close()
            x.hrEnabled = false
            x.gatt = dev.connectGatt(this, false, gattCallback(x), BluetoothDevice.TRANSPORT_LE)
            refreshUi()
        }
    }

    private fun scheduleReconnect(x: Sensor) {
        x.gatt?.close(); x.gatt = null
        x.connected = false; x.hrEnabled = false
        if (x.addr == null) return
        x.status = "getrennt – versuche erneut …"
        refreshUi()
        if (!wantConnection) return
        main.postDelayed({
            val a = x.addr
            if (wantConnection && a != null && x.gatt == null) connect(x, adapter!!.getRemoteDevice(a))
        }, 3000)
    }

    private fun gattCallback(x: Sensor) = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, st: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                main.post { x.connected = true; x.status = "verbunden – lese Dienste …"; refreshUi() }
                g.discoverServices()
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                main.post { if (x.gatt === g) scheduleReconnect(x) else g.close() }
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, st: Int) {
            main.post {
                x.status = "verbunden"; refreshUi()
                x.resetQueue()
                setupSensor(x, g)
            }
        }

        @Deprecated("Deprecated in Java")
        override fun onCharacteristicRead(g: BluetoothGatt, c: BluetoothGattCharacteristic, st: Int) {
            if (c.uuid == BAT_CHAR && st == BluetoothGatt.GATT_SUCCESS) {
                val v = c.value
                if (v != null && v.isNotEmpty()) main.post { setBattery(x, v[0].toInt() and 0xFF) }
            }
            main.post { x.done() }
        }

        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, st: Int) {
            main.post { x.done() }
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, st: Int) {
            main.post { x.done() }
        }

        @Deprecated("Deprecated in Java")
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
            val v = c.value ?: return
            when (c.uuid) {
                HR_CHAR -> parseHr(x, v)
                BAT_CHAR -> if (v.isNotEmpty()) main.post { setBattery(x, v[0].toInt() and 0xFF) }
                Pmd.DATA -> parsePmd(v)
            }
        }
    }

    private fun writeDesc(x: Sensor, g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray) {
        g.setCharacteristicNotification(c, true)
        val d = c.getDescriptor(CCC)
        if (d == null) { x.done(); return }
        d.value = value
        if (!g.writeDescriptor(d)) x.done()
    }

    private fun setupSensor(x: Sensor, g: BluetoothGatt) {
        val bat = g.getService(BAT_SERVICE)?.getCharacteristic(BAT_CHAR)
        if (bat != null) x.enqueue { gg -> if (!gg.readCharacteristic(bat)) x.done() }
        val hrC = g.getService(HR_SERVICE)?.getCharacteristic(HR_CHAR)
        if (hrC != null) x.enqueue { gg -> writeDesc(x, gg, hrC, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) }
        if (bat != null && (bat.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0) {
            x.enqueue { gg -> writeDesc(x, gg, bat, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) }
        }
        // EKG und Beschleunigung (nur Polar H10 / Polar-Sensoren)
        val pmd = g.getService(Pmd.SERVICE)
        val ctrl = pmd?.getCharacteristic(Pmd.CONTROL)
        val data = pmd?.getCharacteristic(Pmd.DATA)
        if (ctrl != null && data != null) {
            x.enqueue { gg -> writeDesc(x, gg, ctrl, BluetoothGattDescriptor.ENABLE_INDICATION_VALUE) }
            x.enqueue { gg -> writeDesc(x, gg, data, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) }
            x.enqueue { gg ->
                ctrl.value = Pmd.ACC_START
                if (!gg.writeCharacteristic(ctrl)) x.done()
            }
            x.enqueue { gg ->
                ctrl.value = Pmd.ECG_START
                if (!gg.writeCharacteristic(ctrl)) x.done()
            }
        }
    }

    /** PMD-Datenpaket: Byte 0 = Typ (0 EKG, 2 Beschleunigung), Byte 9 = Rahmenart. */
    private fun parsePmd(v: ByteArray) {
        if (v.size < 11) return
        val type = v[0].toInt() and 0xFF
        val frame = v[9].toInt() and 0xFF
        if (frame and 0x80 != 0) return // komprimierte Rahmen werden nicht unterstützt
        val now = System.currentTimeMillis()
        if (type == 0 && frame == 0) {
            val n = (v.size - 10) / 3
            val vals = IntArray(n)
            for (i in 0 until n) {
                val o = 10 + i * 3
                var s = (v[o].toInt() and 0xFF) or ((v[o + 1].toInt() and 0xFF) shl 8) or ((v[o + 2].toInt() and 0xFF) shl 16)
                if (s and 0x800000 != 0) s = s or -0x1000000
                vals[i] = s
            }
            main.post { onEcg(vals) }
        } else if (type == 2 && frame == 1) {
            val n = (v.size - 10) / 6
            val xyz = IntArray(n * 3)
            for (i in 0 until n) {
                val o = 10 + i * 6
                for (k in 0..2) xyz[i * 3 + k] = ((v[o + k * 2].toInt() and 0xFF) or (v[o + k * 2 + 1].toInt() shl 8)).toShort().toInt()
            }
            main.post { onAcc(xyz, now) }
        }
    }

    private fun onEcg(vals: IntArray) {
        for (x in vals) {
            ecgRing[ecgPos] = x.toFloat()
            ecgPos = (ecgPos + 1) % ecgRing.size
            if (ecgFilled < ecgRing.size) ecgFilled++
            if (recording) ecgRec.add(x)
        }
    }

    private fun onAcc(xyz: IntArray, now: Long) {
        val n = xyz.size / 3
        val a = DoubleArray(3)
        for (i in 0 until n) {
            a[0] = xyz[i * 3].toDouble(); a[1] = xyz[i * 3 + 1].toDouble(); a[2] = xyz[i * 3 + 2].toDouble()
            val t = now - (n - 1 - i) * 1000L / Pmd.ACC_RATE
            detector.feed(t, a)
            if (recording) { accRec.add(xyz[i * 3]); accRec.add(xyz[i * 3 + 1]); accRec.add(xyz[i * 3 + 2]) }
        }
    }

    // ================= Daten =================

    private fun parseHr(x: Sensor, v: ByteArray) {
        if (v.isEmpty()) return
        val flags = v[0].toInt() and 0xFF
        var i = 1
        val hr: Int
        if (flags and 0x01 != 0) {
            hr = (v[i].toInt() and 0xFF) or ((v[i + 1].toInt() and 0xFF) shl 8); i += 2
        } else { hr = v[i].toInt() and 0xFF; i += 1 }
        if (flags and 0x08 != 0) i += 2
        val rrList = ArrayList<Double>()
        if (flags and 0x10 != 0) {
            while (i + 1 < v.size) {
                val raw = (v[i].toInt() and 0xFF) or ((v[i + 1].toInt() and 0xFF) shl 8)
                rrList.add(raw * 1000.0 / 1024.0); i += 2
            }
        }
        val supported = flags and 0x04 != 0
        val ct = if (supported) (flags and 0x02 != 0) else true
        main.post { onHr(x, hr, rrList, ct) }
    }

    private fun onHr(x: Sensor, hr: Int, rrNew: List<Double>, ct: Boolean) {
        val now = System.currentTimeMillis()
        x.hr = hr; x.hrTime = now; x.contact = ct
        // Brustgurt hat Vorrang. Die Uhr zählt nur, solange der Gurt keine gültigen Werte liefert.
        val accept = x === strap || !strap.fresh(now)
        if (!accept) { return }
        contact = ct
        lastHr = hr
        activeSource = x.label
        if (!ct || hr <= 0) { refreshUi(); return }
        hrHistory.add(hr)
        while (hrHistory.size > 300) hrHistory.removeAt(0)
        hrMin = minOf(hrMin, hr); hrMax = maxOf(hrMax, hr)
        hrSum += hr; hrCount++
        rr.addAll(rrNew)
        while (rr.size > 60) rr.removeAt(0)
        if (rr.size >= 5) {
            var s = 0.0
            for (k in 1 until rr.size) { val d = rr[k] - rr[k - 1]; s += d * d }
            rmssd = sqrt(s / (rr.size - 1)); avgRr = rr.average()
        }
        if (recording) {
            if (lastSampleT > 0) {
                val dtMin = (now - lastSampleT).coerceAtMost(5000) / 60000.0
                kcal += profile.kcalPerMin(hr) * dtMin
                trimp += profile.trimpPerMin(hr) * dtMin
            }
            if (lastSampleT == 0L || now - samples.last().t >= 1000) samples.add(Sample(now, hr, curLat, curLon, distance))
            lastSampleT = now
        }
        refreshUi()
    }

    private fun setBattery(x: Sensor, level: Int) {
        x.battery = level
        if (x === strap) {
            val sp = getSharedPreferences(PREFS, MODE_PRIVATE)
            val list = sp.getString("hist", "")!!.split("|").filter { it.isNotBlank() }.toMutableList()
            val last = list.lastOrNull()?.split(",")?.getOrNull(1)?.toIntOrNull()
            if (last != level) {
                list.add("${System.currentTimeMillis()},$level")
                while (list.size > 50) list.removeAt(0)
                sp.edit().putString("hist", list.joinToString("|")).apply()
            }
        }
        main.removeCallbacks(batPoll)
        main.postDelayed(batPoll, 60000)
        refreshUi()
    }

    private val batPoll = object : Runnable {
        override fun run() {
            for (x in sensors) {
                val g = x.gatt ?: continue
                if (x.connected) g.getService(BAT_SERVICE)?.getCharacteristic(BAT_CHAR)?.let { c ->
                    x.enqueue { gg -> if (!gg.readCharacteristic(c)) x.done() }
                }
            }
            main.postDelayed(this, 60000)
        }
    }

    // ================= Aufzeichnung =================

    private val locListener = object : LocationListener {
        override fun onLocationChanged(loc: Location) {
            if (!recording) return
            if (loc.hasAccuracy() && loc.accuracy > 30f) return
            lastLoc?.let { distance += it.distanceTo(loc).toDouble() }
            lastLoc = loc
            curLat = loc.latitude; curLon = loc.longitude
            curSpeed = if (loc.hasSpeed()) loc.speed.toDouble() else 0.0
        }
    }

    private fun startGps() {
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION), REQ_LOC)
            statusMsg = "Standort-Berechtigung erlauben, dann Training erneut starten"
            return
        }
        try {
            (getSystemService(Context.LOCATION_SERVICE) as LocationManager)
                .requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0f, locListener, Looper.getMainLooper())
        } catch (e: Exception) { statusMsg = "GPS nicht verfügbar" }
    }

    private fun stopGps() {
        try { (getSystemService(Context.LOCATION_SERVICE) as LocationManager).removeUpdates(locListener) } catch (_: Exception) {}
    }

    private fun toggleRecording() {
        if (!recording) {
            if (sport == "Laufen" && checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
                startGps(); refreshUi(); return
            }
            samples.clear(); kcal = 0.0; trimp = 0.0; lastSampleT = 0L
            distance = 0.0; curSpeed = 0.0; lastLoc = null; curLat = Double.NaN; curLon = Double.NaN
            strokeCount = 0; ecgRec.clear(); accRec.clear(); pmdStart = System.currentTimeMillis()
            detector.onStroke = { strokeCount++ }
            recStart = System.currentTimeMillis()
            recording = true
            if (Build.VERSION.SDK_INT >= 33 &&
                checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIF)
            }
            try {
                val gps = sport == "Laufen" &&
                    checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
                startForegroundService(Intent(this, RecordService::class.java).putExtra("gps", gps))
            } catch (e: Exception) { statusMsg = "Hintergrunddienst nicht gestartet" }
            if (sport == "Laufen") startGps()
        } else {
            recording = false
            stopService(Intent(this, RecordService::class.java))
            stopGps()
            detector.onStroke = null
            saveWorkout()
        }
        refreshUi()
    }

    private fun workoutsDir(): File = File(filesDir, "workouts").apply { mkdirs() }

    private fun saveWorkout() {
        if (samples.size < 10) { statusMsg = "Training zu kurz – nicht gespeichert"; return }
        val name = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date(recStart))
        val tcxSport = if (sport == "Laufen") "Running" else "Other"
        File(workoutsDir(), "$name.tcx").writeText(Tcx.build(samples, kcal.roundToInt(), tcxSport, distance))
        if (ecgRec.size > 0) {
            val sb = StringBuilder("# start=$pmdStart rate=${Pmd.ECG_RATE} unit=uV\n")
            for (i in 0 until ecgRec.size) sb.append(ecgRec.data[i]).append('\n')
            File(workoutsDir(), "${name}_ekg.csv").writeText(sb.toString())
        }
        if (accRec.size > 0) {
            val sb = StringBuilder("# start=$pmdStart rate=${Pmd.ACC_RATE} unit=mG x,y,z\n")
            var i = 0
            while (i + 2 < accRec.size) { sb.append(accRec.data[i]).append(',').append(accRec.data[i + 1]).append(',').append(accRec.data[i + 2]).append('\n'); i += 3 }
            File(workoutsDir(), "${name}_acc.csv").writeText(sb.toString())
        }
        val secs = (samples.last().t - samples.first().t) / 1000
        val avg = samples.map { it.hr }.average().roundToInt()
        val mx = samples.maxOf { it.hr }
        val avgSpm = if (sport == "Rudern" && secs > 0) (strokeCount * 60.0 / secs).roundToInt() else 0
        val sp = getSharedPreferences(PREFS, MODE_PRIVATE)
        val list = sp.getString("workouts", "")!!.split("|").filter { it.isNotBlank() }.toMutableList()
        list.add("$name,$secs,$avg,$mx,${kcal.roundToInt()},${trimp.roundToInt()},$sport,$avgSpm,${distance.roundToInt()}")
        sp.edit().putString("workouts", list.joinToString("|")).apply()
        statusMsg = "Training gespeichert (${fmt(secs)})"
    }

    private fun fmt(s: Long): String {
        val h = s / 3600; val m = (s % 3600) / 60; val sec = s % 60
        return if (h > 0) "%d:%02d:%02d".format(h, m, sec) else "%02d:%02d".format(m, sec)
    }

    // ================= UI-Helfer =================

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun tv(size: Float, color: String, bold: Boolean = false) = TextView(this).apply {
        textSize = size; setTextColor(Color.parseColor(color))
        if (bold) typeface = Typeface.DEFAULT_BOLD
    }

    private fun btn(text: String, filled: Boolean = false, onClick: () -> Unit) = TextView(this).apply {
        this.text = text; textSize = 14f; gravity = Gravity.CENTER
        setPadding(dp(12), dp(10), dp(12), dp(10))
        background = GradientDrawable().apply {
            cornerRadius = dp(12).toFloat()
            if (filled) setColor(Color.parseColor(ui.acc()))
            else { setColor(Color.TRANSPARENT); setStroke(dp(1), Color.parseColor(ui.sub())) }
        }
        setTextColor(if (filled) Color.WHITE else Color.parseColor(ui.text()))
        typeface = Typeface.DEFAULT_BOLD
        setOnClickListener { onClick() }
    }

    private fun card(title: String, content: View): LinearLayout {
        val c = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = GradientDrawable().apply {
                cornerRadius = dp(16).toFloat(); setColor(Color.parseColor(ui.card()))
            }
        }
        if (title.isNotEmpty()) c.addView(tv(12f, ui.sub()).apply { text = title.uppercase() })
        c.addView(content)
        c.layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(10) }
        return c
    }

    private fun show(s: String) {
        screen = s
        clearRefs()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor(ui.bg()))
        }
        val nav = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(10), dp(36), dp(10), dp(8))
        }
        fun navBtn(label: String, id: String) {
            nav.addView(btn(label, screen == id) { show(id) },
                LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(6) })
        }
        navBtn("Live", "live"); navBtn("Training", "workouts"); navBtn("Profil", "profile"); navBtn("Layout", "layout")
        root.addView(nav)

        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(4), dp(14), dp(24))
        }
        when (s) {
            "live" -> buildLive(body)
            "workouts" -> buildWorkouts(body)
            "profile" -> buildProfile(body)
            "layout" -> buildLayout(body)
        }
        root.addView(ScrollView(this).apply { addView(body) }, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(root)
        refreshUi()
    }

    private fun clearRefs() {
        tvStatus = null; tvBat = null; barBat = null; tvBatInfo = null; tvHr = null; tvHrInfo = null
        tvZone = null; tvZoneRange = null; tvHrv = null; tvKcal = null; tvLoad = null; tvStats = null
        tvTime = null; chart = null; tvHist = null; tvRec = null; deviceBox = null
        tvSensorStrap = null; tvSensorWatch = null; tvWatchBat = null
        tvStroke = null; tvDist = null; tvPace = null; wave = null
    }

    // ================= Live-Seite =================

    private fun numSize(size: Int, base: Float) = when (size) { 1 -> base * 0.55f; 2 -> base * 0.8f; else -> base }

    private fun buildLive(body: LinearLayout) {
        tvStatus = tv(13f, ui.sub())
        body.addView(tvStatus)

        fun sensorRow(x: Sensor): TextView {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(4), 0, dp(4))
            }
            val t = tv(14f, ui.text(), true)
            row.addView(t, LinearLayout.LayoutParams(0, -2, 1f))
            row.addView(btn(if (x.addr == null) "Wählen" else "Wechseln") { startScan(x.role) })
            body.addView(row)
            return t
        }
        tvSensorStrap = sensorRow(strap)
        tvSensorWatch = sensorRow(watch)

        deviceBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        body.addView(deviceBox)
        rebuildDevices()

        val sportRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, 0, 0, dp(8)) }
        for (sp in listOf("Rudern", "Laufen")) {
            sportRow.addView(btn(sp, sport == sp) {
                if (!recording) {
                    sport = sp
                    getSharedPreferences(PREFS, MODE_PRIVATE).edit().putString("sport", sp).apply()
                    show("live")
                }
            }, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(6) })
        }
        body.addView(sportRow)

        tvRec = btn("● Training starten", true) { toggleRecording() }
        body.addView(tvRec, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(10) })

        tileViews.clear()
        for ((id, size, vis) in ui.tiles()) {
            if (!vis) continue
            val before = body.childCount
            when (id) {
                "bat" -> {
                    val l = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
                    tvBat = tv(numSize(size, 56f), ui.text(), true); l.addView(tvBat)
                    barBat = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply { max = 100 }
                    l.addView(barBat, LinearLayout.LayoutParams(-1, dp(10)))
                    tvBatInfo = tv(13f, ui.sub()); l.addView(tvBatInfo)
                    body.addView(card("Batterie", l))
                }
                "stroke" -> if (sport == "Rudern") { tvStroke = tv(numSize(size, 56f), ui.text(), true); body.addView(card("Schlagzahl (Schläge/min)", tvStroke!!)) }
                "dist" -> if (sport == "Laufen") { tvDist = tv(numSize(size, 34f), ui.text(), true); body.addView(card("Strecke", tvDist!!)) }
                "pace" -> if (sport == "Laufen") { tvPace = tv(numSize(size, 34f), ui.text(), true); body.addView(card("Pace (min/km)", tvPace!!)) }
                "ecg" -> {
                    val w = WaveChart(this)
                    w.setColors(ui.acc(), ui.sub())
                    wave = w
                    val h = when (size) { 1 -> 90; 2 -> 130; else -> 180 }
                    val l = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
                    l.addView(w, LinearLayout.LayoutParams(-1, dp(h)))
                    body.addView(card("EKG (letzte 5 s)", l))
                }
                "watch" -> { tvWatchBat = tv(numSize(size, 34f), ui.text(), true); body.addView(card("Akku Uhr", tvWatchBat!!)) }
                "hr" -> {
                    val l = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
                    tvHr = tv(numSize(size, 72f), ui.acc(), true); l.addView(tvHr)
                    tvHrInfo = tv(13f, ui.sub()); l.addView(tvHrInfo)
                    body.addView(card("Puls (bpm)", l))
                }
                "zone" -> {
                    val l = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
                    tvZone = tv(numSize(size, 34f), ui.text(), true); l.addView(tvZone)
                    tvZoneRange = tv(13f, ui.sub()); l.addView(tvZoneRange)
                    body.addView(card("Pulszone", l))
                }
                "hrv" -> { tvHrv = tv(numSize(size, 34f), ui.text(), true); body.addView(card("HRV (RMSSD)", tvHrv!!)) }
                "kcal" -> { tvKcal = tv(numSize(size, 34f), ui.text(), true); body.addView(card("Kalorien (Training)", tvKcal!!)) }
                "load" -> { tvLoad = tv(numSize(size, 34f), ui.text(), true); body.addView(card("Belastung (TRIMP)", tvLoad!!)) }
                "stats" -> { tvStats = tv(15f, ui.text()); body.addView(card("Min / Ø / Max", tvStats!!)) }
                "time" -> { tvTime = tv(numSize(size, 34f), ui.text(), true); body.addView(card("Trainingszeit", tvTime!!)) }
                "chart" -> {
                    val c = HrChart(this)
                    c.setColors(ui.acc(), ui.sub())
                    chart = c
                    val h = when (size) { 1 -> 100; 2 -> 150; else -> 210 }
                    val l = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
                    l.addView(c, LinearLayout.LayoutParams(-1, dp(h)))
                    body.addView(card("Pulskurve", l))
                }
                "hist" -> { tvHist = tv(14f, ui.text()); body.addView(card("Akku-Verlauf", tvHist!!)) }
            }
            if (body.childCount > before) tileViews.add(Pair(id, body.getChildAt(body.childCount - 1)))
        }
    }

    // Zwei-Finger-Zoom auf einer Kachel: größer/kleiner
    private val tileViews = ArrayList<Pair<String, View>>()
    private var pinchId: String? = null
    private var pinchTotal = 1f
    private val pinch by lazy {
        ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScaleBegin(d: ScaleGestureDetector): Boolean {
                pinchTotal = 1f
                pinchId = null
                val fx = d.focusX; val fy = d.focusY
                val loc = IntArray(2)
                for ((id, v) in tileViews) {
                    v.getLocationOnScreen(loc)
                    if (fx >= loc[0] && fx <= loc[0] + v.width && fy >= loc[1] && fy <= loc[1] + v.height) { pinchId = id; break }
                }
                return pinchId != null
            }
            override fun onScale(d: ScaleGestureDetector): Boolean { pinchTotal *= d.scaleFactor; return true }
            override fun onScaleEnd(d: ScaleGestureDetector) {
                val id = pinchId ?: return
                val l = ui.tiles()
                val i = l.indexOfFirst { it.first == id }
                if (i < 0) return
                val old = l[i].second
                val nw = when { pinchTotal > 1.15f -> old + 1; pinchTotal < 0.87f -> old - 1; else -> old }.coerceIn(1, 3)
                pinchId = null
                if (nw != old) { l[i] = Triple(id, nw, l[i].third); ui.saveTiles(l); show("live") }
            }
        })
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (screen == "live") pinch.onTouchEvent(ev)
        return super.dispatchTouchEvent(ev)
    }

    private fun rebuildDevices() {
        val box = deviceBox ?: return
        box.removeAllViews()
        if (found.isEmpty()) return
        box.addView(tv(13f, ui.sub()).apply { text = "Gefunden für ${if (scanRole == "watch") "die Uhr" else "den Brustgurt"} – antippen:" })
        for ((addr, name) in found) {
            box.addView(btn(name, false) { chooseDevice(addr, name) },
                LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6) })
        }
        box.setPadding(0, 0, 0, dp(10))
    }

    private fun refreshUi() {
        if (screen != "live") return
        tvStatus?.text = statusMsg
        for ((x, t) in listOf(strap to tvSensorStrap, watch to tvSensorWatch)) {
            t?.text = "${x.label}: " + (if (x.addr == null) "nicht gewählt" else "${x.name} · ${x.status}")
        }
        tvWatchBat?.text = when {
            watch.addr == null -> "Uhr nicht gewählt"
            !watch.connected -> "Uhr nicht verbunden"
            watch.battery >= 0 -> "${watch.battery} %"
            else -> "Uhr sendet keinen Akkustand"
        }
        tvRec?.text = if (recording) "■ Training beenden" else "● Training starten"

        val battery = strap.battery
        tvBat?.let {
            if (battery >= 0) {
                it.text = "$battery %"
                val col = when { battery <= 15 -> "#FF4D5A"; battery <= 40 -> "#FFB020"; else -> "#34D399" }
                it.setTextColor(Color.parseColor(col))
                barBat?.progress = battery
                barBat?.progressTintList = android.content.res.ColorStateList.valueOf(Color.parseColor(col))
                tvBatInfo?.text = when {
                    battery <= 15 -> "Batterie fast leer – bald wechseln"
                    battery <= 40 -> "Batterie wird schwächer"
                    else -> "Batterie in Ordnung"
                }
            } else { it.text = "-- %"; tvBatInfo?.text = if (strap.addr == null) "Brustgurt nicht gewählt" else if (!strap.connected) "Brustgurt nicht verbunden" else "Gurt meldet keinen Akkustand" }
        }

        val ok = contact && lastHr > 0
        tvHr?.text = if (ok) "$lastHr" else "--"
        tvHrInfo?.text = if (!contact) "Kein Hautkontakt – Gurt anfeuchten / enger stellen"
        else "Quelle: ${if (activeSource.isEmpty()) "–" else activeSource} · ${if (ok) (lastHr * 100 / profile.maxHr()) else 0} % vom Max-Puls (${profile.maxHr()})"
        if (ok) {
            val z = profile.zone(lastHr)
            tvZone?.text = ZONE_NAMES[z]
            tvZoneRange?.text = profile.zoneRange(z)
        } else { tvZone?.text = "--"; tvZoneRange?.text = "" }

        tvHrv?.text = if (rmssd >= 0) "${rmssd.roundToInt()} ms  (Ø RR ${avgRr.roundToInt()} ms)" else "sammle Daten …"
        tvKcal?.text = if (recording) "${kcal.roundToInt()} kcal" else if (kcal > 0) "${kcal.roundToInt()} kcal (letztes)" else "Training starten"
        tvLoad?.text = if (recording || trimp > 0) "${trimp.roundToInt()}" else "–"
        tvStats?.text = if (hrCount > 0) "Min $hrMin · Ø ${hrSum / hrCount} · Max $hrMax bpm" else "–"
        tvTime?.text = if (recording) fmt((System.currentTimeMillis() - recStart) / 1000) else "–"
        chart?.setData(hrHistory)
        tvHist?.text = histText()
        tvStroke?.text = if (detector.spm > 0) "${detector.spm.roundToInt()} spm" else "–"
        tvDist?.text = if (recording || distance > 0) "%.2f km".format(Locale.GERMANY, distance / 1000.0) else "–"
        tvPace?.text = if (recording && curSpeed > 0.5) {
            val sec = (1000.0 / curSpeed).roundToInt()
            "%d:%02d".format(sec / 60, sec % 60)
        } else "–"
    }

    private fun histText(): String {
        val list = getSharedPreferences(PREFS, MODE_PRIVATE).getString("hist", "")!!.split("|").filter { it.isNotBlank() }
        if (list.isEmpty()) return "Noch keine Messungen"
        val f = SimpleDateFormat("dd.MM. HH:mm", Locale.GERMANY)
        return list.takeLast(6).reversed().joinToString("\n") {
            val p = it.split(","); "${f.format(Date(p[0].toLong()))}   ${p[1]} %"
        }
    }

    // ================= Training-Seite =================

    private fun buildWorkouts(body: LinearLayout) {
        val sp = getSharedPreferences(PREFS, MODE_PRIVATE)
        val list = sp.getString("workouts", "")!!.split("|").filter { it.isNotBlank() }
        if (list.isEmpty()) {
            body.addView(tv(15f, ui.sub()).apply { text = "Noch keine Trainings. Auf „Live“ „Training starten“ tippen." })
            return
        }
        val inf = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)
        val outf = SimpleDateFormat("dd.MM.yyyy HH:mm", Locale.GERMANY)
        for (entry in list.reversed()) {
            val p = entry.split(",")
            if (p.size < 6) continue
            val date = try { outf.format(inf.parse(p[0])!!) } catch (_: Exception) { p[0] }
            val l = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            val sportName = p.getOrNull(6) ?: ""
            val spmTxt = p.getOrNull(7)?.toIntOrNull()?.takeIf { it > 0 }?.let { " · Ø $it spm" } ?: ""
            val distTxt = p.getOrNull(8)?.toIntOrNull()?.takeIf { it > 0 }?.let { " · %.2f km".format(Locale.GERMANY, it / 1000.0) } ?: ""
            l.addView(tv(16f, ui.text(), true).apply { text = (if (sportName.isNotEmpty()) "$sportName · " else "") + fmt(p[1].toLong()) })
            l.addView(tv(14f, ui.text()).apply { text = "Ø ${p[2]} · Max ${p[3]} bpm · ${p[4]} kcal · Belastung ${p[5]}$spmTxt$distTxt" })
            l.addView(btn("Löschen") {
                File(workoutsDir(), "${p[0]}.tcx").delete()
                File(workoutsDir(), "${p[0]}_ekg.csv").delete()
                File(workoutsDir(), "${p[0]}_acc.csv").delete()
                sp.edit().putString("workouts", list.filter { it != entry }.joinToString("|")).apply()
                show("workouts")
            }, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(8) })
            body.addView(card(date, l))
        }
        body.addView(tv(12f, ui.sub()).apply { text = "Die Trainings liegen als TCX-Datei in der App (Upload zu Strava folgt). EKG und Beschleunigung liegen als CSV daneben.." })
    }

    // ================= Profil-Seite =================

    private fun field(value: String, type: Int) = EditText(this).apply {
        setText(value); inputType = type
        setTextColor(Color.parseColor(ui.text())); textSize = 16f
    }

    private fun buildProfile(body: LinearLayout) {
        var male = profile.male
        val saveHolder = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        body.addView(saveHolder)
        val sexRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        fun paintSex() {
            sexRow.removeAllViews()
            sexRow.addView(btn("männlich", male) { male = true; paintSex() },
                LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(8) })
            sexRow.addView(btn("weiblich", !male) { male = false; paintSex() },
                LinearLayout.LayoutParams(0, -2, 1f))
        }
        paintSex()
        body.addView(card("Geschlecht", sexRow))

        val num = InputType.TYPE_CLASS_NUMBER
        val dec = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
        val eBirth = field(profile.birth, InputType.TYPE_CLASS_DATETIME or InputType.TYPE_DATETIME_VARIATION_DATE)
        val eHeight = field(profile.height.toString(), num)
        val eWeight = field("%.1f".format(Locale.US, profile.weight), dec)
        val eRest = field(profile.rest.toString(), num)
        val eMax = field(if (profile.maxManual > 0) profile.maxManual.toString() else "", num)

        body.addView(card("Geburtsdatum (TT.MM.JJJJ)", eBirth))
        body.addView(card("Größe (cm)", eHeight))
        body.addView(card("Gewicht (kg)", eWeight))
        body.addView(card("Ruhepuls (bpm)", eRest))
        body.addView(card("Max-Puls (leer = automatisch)", eMax))

        val saved = tv(14f, "#34D399").apply { setPadding(0, 0, 0, dp(8)) }
        val info = tv(13f, ui.sub())
        fun updInfo() {
            info.text = "Alter ${profile.age()} · Max-Puls ${profile.maxHr()} bpm\n" +
                (0..5).joinToString("\n") { "${ZONE_NAMES[it]}: ${profile.zoneRange(it)}" }
        }
        updInfo()
        val doSave = {
            profile.male = male
            profile.birth = eBirth.text.toString().trim()
            profile.height = eHeight.text.toString().toIntOrNull() ?: profile.height
            profile.weight = eWeight.text.toString().replace(',', '.').toDoubleOrNull() ?: profile.weight
            profile.rest = eRest.text.toString().toIntOrNull() ?: profile.rest
            profile.maxManual = eMax.text.toString().toIntOrNull() ?: 0
            updInfo()
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager
            imm.hideSoftInputFromWindow(body.windowToken, 0)
            saved.text = "✓ Profil gespeichert: Alter ${profile.age()}, Max-Puls ${profile.maxHr()} bpm"
        }
        saveHolder.addView(btn("Speichern", true) { doSave() },
            LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(6) })
        saveHolder.addView(saved)
        body.addView(btn("Speichern", true) { doSave() }, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(10) })
        body.addView(info)
    }

    // ================= Layout-Seite =================

    private fun buildLayout(body: LinearLayout) {
        val themeRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        for (t in UiSettings.THEMES) {
            themeRow.addView(btn(t, ui.theme == t) { ui.theme = t; show("layout") },
                LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(6) })
        }
        body.addView(card("Design", themeRow))

        val accRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        for (a in UiSettings.ACCENTS.keys) {
            accRow.addView(btn(a, ui.accent == a) { ui.accent = a; show("layout") },
                LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(4) })
        }
        body.addView(card("Akzentfarbe", accRow))

        body.addView(tv(13f, ui.sub()).apply {
            text = "Kacheln antippen = auf dem Hauptbildschirm anzeigen oder verstecken. Die Größe änderst du dort mit zwei Fingern (auseinander ziehen = größer, zusammen = kleiner)."
            setPadding(0, dp(4), 0, dp(8))
        })

        val tiles = ui.tiles()
        for ((idx, t) in tiles.withIndex()) {
            val (id, size, vis) = t
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                setOnClickListener {
                    val l = tiles.toMutableList(); l[idx] = Triple(id, size, !vis)
                    ui.saveTiles(l); show("layout")
                }
            }
            row.addView(tv(16f, if (vis) ui.text() else ui.sub()).apply { text = UiSettings.TILES[id] },
                LinearLayout.LayoutParams(0, -2, 1f))
            row.addView(tv(20f, if (vis) ui.acc() else ui.sub(), true).apply { text = if (vis) "✓" else "○" })
            body.addView(card("", row))
        }
        body.addView(btn("Zurücksetzen") {
            ui.saveTiles(UiSettings.DEFAULT.split(",").map {
                val s = it.split(":"); Triple(s[0], s[1].toInt(), s[2] == "1")
            })
            show("layout")
        })
    }
}
