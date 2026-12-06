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
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import android.text.InputType
import android.view.Gravity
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
        const val PREFS = "polar"
    }

    private val main = Handler(Looper.getMainLooper())
    private var adapter: BluetoothAdapter? = null
    private var gatt: BluetoothGatt? = null
    private var scanning = false
    private var wantConnection = true
    private var screen = "live"

    private lateinit var profile: Profile
    private lateinit var ui: UiSettings

    // Live-Daten
    private var battery = -1
    private var statusMsg = "Starte …"
    private var sensorName = ""
    private var lastHr = 0
    private var contact = true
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

    // Sensor-Auswahl
    private val found = LinkedHashMap<String, String>()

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
    private var tvSensor: TextView? = null

    private val ticker = object : Runnable {
        override fun run() {
            refreshUi()
            main.postDelayed(this, 1000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        profile = Profile(this)
        ui = UiSettings(this)
        adapter = (getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
        sensorName = getSharedPreferences(PREFS, MODE_PRIVATE).getString("name", "") ?: ""
        show("live")
    }

    override fun onStart() {
        super.onStart()
        wantConnection = true
        main.post(ticker)
        if (!hasPermissions()) requestPermissions(neededPermissions(), REQ) else startConnection()
    }

    override fun onStop() {
        super.onStop()
        main.removeCallbacks(ticker)
        if (!recording) {
            wantConnection = false
            main.removeCallbacksAndMessages(null)
            stopScan()
            gatt?.close(); gatt = null
        }
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, res: IntArray) {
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

    private fun savedAddr() = getSharedPreferences(PREFS, MODE_PRIVATE).getString("addr", null)

    private fun startConnection() {
        val ad = adapter
        if (ad == null || !ad.isEnabled) {
            statusMsg = "Bluetooth ist aus – bitte einschalten"; refreshUi()
            main.postDelayed({ if (wantConnection) startConnection() }, 3000)
            return
        }
        if (gatt != null) return
        val saved = savedAddr()
        if (saved != null) {
            statusMsg = "Verbinde mit $sensorName …"; refreshUi()
            connect(ad.getRemoteDevice(saved))
        } else startScan()
    }

    private fun startScan() {
        val scanner = adapter?.bluetoothLeScanner ?: return
        if (scanning) return
        scanning = true
        found.clear()
        statusMsg = "Suche Pulssensoren … (Gurt anfeuchten / Uhr: Puls senden)"
        refreshUi(); rebuildDevices()
        val filters = listOf(ScanFilter.Builder().setServiceUuid(ParcelUuid(HR_SERVICE)).build())
        val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
        scanner.startScan(filters, settings, scanCb)
        main.postDelayed({
            if (scanning) { stopScan(); if (wantConnection && gatt == null && savedAddr() == null) startScan() }
        }, 30000)
    }

    private fun stopScan() {
        if (!scanning) return
        scanning = false
        try { adapter?.bluetoothLeScanner?.stopScan(scanCb) } catch (_: Exception) {}
    }

    private val scanCb = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val name = result.device.name ?: result.scanRecord?.deviceName ?: "Pulssensor"
            if (found[result.device.address] != name) {
                found[result.device.address] = name
                rebuildDevices()
            }
        }

        override fun onScanFailed(errorCode: Int) {
            scanning = false; statusMsg = "Scan fehlgeschlagen (Fehler $errorCode)"; refreshUi()
        }
    }

    private fun chooseDevice(addr: String, name: String) {
        stopScan()
        getSharedPreferences(PREFS, MODE_PRIVATE).edit().putString("addr", addr).putString("name", name).apply()
        sensorName = name
        found.clear(); rebuildDevices()
        connect(adapter!!.getRemoteDevice(addr))
    }

    private fun changeSensor() {
        getSharedPreferences(PREFS, MODE_PRIVATE).edit().remove("addr").remove("name").apply()
        sensorName = ""
        gatt?.close(); gatt = null
        battery = -1
        startScan()
    }

    private fun connect(dev: BluetoothDevice) {
        main.post {
            statusMsg = "Verbinde …"; refreshUi()
            gatt?.close()
            gatt = dev.connectGatt(this, false, gattCb, BluetoothDevice.TRANSPORT_LE)
        }
    }

    private fun scheduleReconnect() {
        gatt?.close(); gatt = null
        if (!wantConnection) return
        statusMsg = "Verbindung getrennt – versuche erneut …"; refreshUi()
        main.postDelayed({ if (wantConnection && gatt == null) startConnection() }, 3000)
    }

    private val gattCb = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, st: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                main.post { statusMsg = "Verbunden – lese Dienste …"; refreshUi() }
                g.discoverServices()
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                main.post { scheduleReconnect() }
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, st: Int) {
            main.post { statusMsg = "Verbunden: $sensorName"; refreshUi() }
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

    // ================= Daten =================

    private fun parseHr(v: ByteArray) {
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
        main.post { onHr(hr, rrList, ct) }
    }

    private fun onHr(hr: Int, rrNew: List<Double>, ct: Boolean) {
        contact = ct
        lastHr = hr
        if (!ct || hr <= 0) { refreshUi(); return }
        val now = System.currentTimeMillis()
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
            if (lastSampleT == 0L || now - samples.last().t >= 1000) samples.add(Sample(now, hr))
            lastSampleT = now
        }
        refreshUi()
    }

    private fun setBattery(level: Int) {
        battery = level
        val sp = getSharedPreferences(PREFS, MODE_PRIVATE)
        val list = sp.getString("hist", "")!!.split("|").filter { it.isNotBlank() }.toMutableList()
        val last = list.lastOrNull()?.split(",")?.getOrNull(1)?.toIntOrNull()
        if (last != level) {
            list.add("${System.currentTimeMillis()},$level")
            while (list.size > 50) list.removeAt(0)
            sp.edit().putString("hist", list.joinToString("|")).apply()
        }
        main.removeCallbacks(batPoll)
        main.postDelayed(batPoll, 60000)
        refreshUi()
    }

    private val batPoll = object : Runnable {
        override fun run() {
            val g = gatt ?: return
            g.getService(BAT_SERVICE)?.getCharacteristic(BAT_CHAR)?.let { g.readCharacteristic(it) }
            main.postDelayed(this, 60000)
        }
    }

    // ================= Aufzeichnung =================

    private fun toggleRecording() {
        if (!recording) {
            samples.clear(); kcal = 0.0; trimp = 0.0; lastSampleT = 0L
            recStart = System.currentTimeMillis()
            recording = true
        } else {
            recording = false
            saveWorkout()
        }
        refreshUi()
    }

    private fun workoutsDir(): File = File(filesDir, "workouts").apply { mkdirs() }

    private fun saveWorkout() {
        if (samples.size < 10) { statusMsg = "Training zu kurz – nicht gespeichert"; return }
        val name = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date(recStart))
        File(workoutsDir(), "$name.tcx").writeText(Tcx.build(samples, kcal.roundToInt(), "Other"))
        val secs = (samples.last().t - samples.first().t) / 1000
        val avg = samples.map { it.hr }.average().roundToInt()
        val mx = samples.maxOf { it.hr }
        val sp = getSharedPreferences(PREFS, MODE_PRIVATE)
        val list = sp.getString("workouts", "")!!.split("|").filter { it.isNotBlank() }.toMutableList()
        list.add("$name,$secs,$avg,$mx,${kcal.roundToInt()},${trimp.roundToInt()}")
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
        tvTime = null; chart = null; tvHist = null; tvRec = null; deviceBox = null; tvSensor = null
    }

    // ================= Live-Seite =================

    private fun numSize(size: Int, base: Float) = when (size) { 1 -> base * 0.55f; 2 -> base * 0.8f; else -> base }

    private fun buildLive(body: LinearLayout) {
        tvStatus = tv(13f, ui.sub())
        body.addView(tvStatus)

        val sensorRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(6), 0, dp(6))
        }
        tvSensor = tv(14f, ui.text(), true)
        sensorRow.addView(tvSensor, LinearLayout.LayoutParams(0, -2, 1f))
        sensorRow.addView(btn("Sensor wechseln") { changeSensor() })
        body.addView(sensorRow)

        deviceBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        body.addView(deviceBox)
        rebuildDevices()

        tvRec = btn("● Training starten", true) { toggleRecording() }
        body.addView(tvRec, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(10) })

        for ((id, size, vis) in ui.tiles()) {
            if (!vis) continue
            when (id) {
                "bat" -> {
                    val l = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
                    tvBat = tv(numSize(size, 56f), ui.text(), true); l.addView(tvBat)
                    barBat = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply { max = 100 }
                    l.addView(barBat, LinearLayout.LayoutParams(-1, dp(10)))
                    tvBatInfo = tv(13f, ui.sub()); l.addView(tvBatInfo)
                    body.addView(card("Batterie", l))
                }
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
        }
    }

    private fun rebuildDevices() {
        val box = deviceBox ?: return
        box.removeAllViews()
        if (found.isEmpty()) return
        box.addView(tv(13f, ui.sub()).apply { text = "Gefundene Sensoren – antippen zum Verbinden:" })
        for ((addr, name) in found) {
            box.addView(btn(name, false) { chooseDevice(addr, name) },
                LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6) })
        }
        box.setPadding(0, 0, 0, dp(10))
    }

    private fun refreshUi() {
        if (screen != "live") return
        tvStatus?.text = statusMsg
        tvSensor?.text = if (sensorName.isNotEmpty()) "Sensor: $sensorName" else "Kein Sensor gewählt"
        tvRec?.text = if (recording) "■ Training beenden" else "● Training starten"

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
            } else { it.text = "-- %"; tvBatInfo?.text = "Sensor meldet keinen Akkustand" }
        }

        val ok = contact && lastHr > 0
        tvHr?.text = if (ok) "$lastHr" else "--"
        tvHrInfo?.text = if (!contact) "Kein Hautkontakt – Gurt anfeuchten / enger stellen"
        else "Max-Puls ${profile.maxHr()} bpm · ${if (ok) (lastHr * 100 / profile.maxHr()) else 0} %"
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
            l.addView(tv(16f, ui.text(), true).apply { text = fmt(p[1].toLong()) })
            l.addView(tv(14f, ui.text()).apply { text = "Ø ${p[2]} · Max ${p[3]} bpm · ${p[4]} kcal · Belastung ${p[5]}" })
            l.addView(btn("Löschen") {
                File(workoutsDir(), "${p[0]}.tcx").delete()
                sp.edit().putString("workouts", list.filter { it != entry }.joinToString("|")).apply()
                show("workouts")
            }, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(8) })
            body.addView(card(date, l))
        }
        body.addView(tv(12f, ui.sub()).apply { text = "Die Trainings liegen als TCX-Datei in der App (Upload zu Strava folgt)." })
    }

    // ================= Profil-Seite =================

    private fun field(value: String, type: Int) = EditText(this).apply {
        setText(value); inputType = type
        setTextColor(Color.parseColor(ui.text())); textSize = 16f
    }

    private fun buildProfile(body: LinearLayout) {
        var male = profile.male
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

        val info = tv(13f, ui.sub())
        fun updInfo() {
            info.text = "Alter ${profile.age()} · Max-Puls ${profile.maxHr()} bpm\n" +
                (0..5).joinToString("\n") { "${ZONE_NAMES[it]}: ${profile.zoneRange(it)}" }
        }
        updInfo()
        body.addView(btn("Speichern", true) {
            profile.male = male
            profile.birth = eBirth.text.toString().trim()
            profile.height = eHeight.text.toString().toIntOrNull() ?: profile.height
            profile.weight = eWeight.text.toString().replace(',', '.').toDoubleOrNull() ?: profile.weight
            profile.rest = eRest.text.toString().toIntOrNull() ?: profile.rest
            profile.maxManual = eMax.text.toString().toIntOrNull() ?: 0
            updInfo()
            statusMsg = "Profil gespeichert"
        }, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(10) })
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
            text = "Kacheln: An/Aus · S/M/L Größe · ▲▼ Reihenfolge"; setPadding(0, dp(4), 0, dp(8))
        })

        val tiles = ui.tiles()
        for ((idx, t) in tiles.withIndex()) {
            val (id, size, vis) = t
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
            row.addView(tv(15f, if (vis) ui.text() else ui.sub()).apply { text = UiSettings.TILES[id] },
                LinearLayout.LayoutParams(0, -2, 1f))
            fun save(l: List<Triple<String, Int, Boolean>>) { ui.saveTiles(l); show("layout") }
            row.addView(btn(if (vis) "An" else "Aus") {
                val l = tiles.toMutableList(); l[idx] = Triple(id, size, !vis); save(l)
            }, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(4) })
            row.addView(btn(when (size) { 1 -> "S"; 2 -> "M"; else -> "L" }) {
                val l = tiles.toMutableList(); l[idx] = Triple(id, size % 3 + 1, vis); save(l)
            }, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(4) })
            row.addView(btn("▲") {
                if (idx > 0) { val l = tiles.toMutableList(); val x = l.removeAt(idx); l.add(idx - 1, x); save(l) }
            }, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(4) })
            row.addView(btn("▼") {
                if (idx < tiles.size - 1) { val l = tiles.toMutableList(); val x = l.removeAt(idx); l.add(idx + 1, x); save(l) }
            })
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
