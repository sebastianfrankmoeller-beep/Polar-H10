package de.basti.fernseher

import android.app.Activity
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Fernseher: zwei Knoepfe (verbinden / trennen) fuer den PC-Server.
 * Die App findet den PC selbst im Netz, egal ob das Handy im Fritzbox-WLAN ist
 * oder der PC im Hotspot des Handys haengt. Das Token steht nicht im Code,
 * es wird einmal aus der Zwischenablage uebernommen.
 */
class MainActivity : Activity() {

    private val port = 8765
    private val knownHosts = listOf("192.168.178.76", "10.58.144.223")
    @Volatile private var lastScan = ""
    private val ui = Handler(Looper.getMainLooper())
    private val pool = Executors.newFixedThreadPool(48)
    private val running = AtomicBoolean(true)
    private val scanning = AtomicBoolean(false)

    @Volatile private var host: String? = null
    @Volatile private var token: String? = null
    private lateinit var root: LinearLayout
    private lateinit var statusView: TextView
    private lateinit var hostView: TextView

    private fun prefs() = getSharedPreferences("p", Context.MODE_PRIVATE)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        token = prefs().getString("token", null)
        host = prefs().getString("host", null)
        root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#111111"))
            setPadding(dp(24), dp(48), dp(24), dp(24))
        }
        setContentView(root)
        if (token == null) buildSetup() else buildMain()
    }

    private fun title() = TextView(this).apply {
        text = "PC \u2192 Fernseher"
        setTextColor(Color.WHITE)
        textSize = 24f
        gravity = Gravity.CENTER
        typeface = Typeface.DEFAULT_BOLD
    }

    private fun buildSetup() {
        root.removeAllViews()
        root.addView(title())
        root.addView(TextView(this).apply {
            text = "Einmalig: Zugangscode einfuegen"
            setTextColor(Color.parseColor("#DDDDDD"))
            textSize = 16f
            gravity = Gravity.CENTER
            setPadding(0, dp(24), 0, dp(12))
        })
        val input = EditText(this).apply {
            setTextColor(Color.WHITE)
            setHintTextColor(Color.GRAY)
            hint = "Code"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            setSingleLine(true)
        }
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val clip = try { cm.primaryClip?.getItemAt(0)?.text?.toString()?.trim() } catch (e: Exception) { null }
        if (clip != null && Regex("[0-9a-fA-F]{24}").containsMatchIn(clip)) {
            input.setText(Regex("[0-9a-fA-F]{24}").find(clip)!!.value)
        }
        root.addView(input)
        root.addView(bigButton("Speichern", "#1B7F3B") {
            val t = input.text.toString().trim()
            if (t.length >= 8) {
                prefs().edit().putString("token", t).apply()
                token = t
                buildMain()
                poll()
            }
        })
    }

    private fun buildMain() {
        root.removeAllViews()
        root.addView(title())
        root.addView(bigButton("Mit Fernseher verbinden", "#1B7F3B") { send("connect") })
        root.addView(bigButton("Trennen", "#8A2A2A") { send("disconnect") })
        statusView = TextView(this).apply {
            text = "Suche PC ..."
            setTextColor(Color.parseColor("#DDDDDD"))
            textSize = 18f
            gravity = Gravity.CENTER
            setPadding(0, dp(28), 0, 0)
        }
        root.addView(statusView)
        hostView = TextView(this).apply {
            setTextColor(Color.parseColor("#777777"))
            textSize = 13f
            gravity = Gravity.CENTER
            setPadding(0, dp(8), 0, 0)
        }
        root.addView(hostView)
        root.addView(TextView(this).apply {
            text = "Version " + (try { packageManager.getPackageInfo(packageName, 0).versionName } catch (e: Exception) { "?" })
            setTextColor(Color.parseColor("#777777"))
            textSize = 13f
            gravity = Gravity.CENTER
            setPadding(0, dp(24), 0, 0)
        })
    }

    private fun bigButton(label: String, color: String, onClick: () -> Unit): Button =
        Button(this).apply {
            text = label
            textSize = 22f
            isAllCaps = false
            setTextColor(Color.WHITE)
            background = GradientDrawable().apply {
                setColor(Color.parseColor(color))
                cornerRadius = dp(16).toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(96)
            ).apply { topMargin = dp(24) }
            setOnClickListener { onClick() }
        }

    override fun onResume() {
        super.onResume()
        running.set(true)
        if (token != null) poll()
    }

    override fun onPause() {
        super.onPause()
        running.set(false)
        ui.removeCallbacksAndMessages(null)
    }

    private fun poll() {
        if (!running.get() || token == null) return
        pool.execute {
            val st = status()
            ui.post {
                if (token != null && ::statusView.isInitialized) {
                    if (st != null) {
                        statusView.text = "Status: $st"
                        hostView.text = host ?: ""
                    } else {
                        statusView.text = "Suche PC ..."
                        hostView.text = lastScan
                        discover()
                    }
                }
                if (running.get()) ui.postDelayed({ poll() }, 4000)
            }
        }
    }

    private fun send(action: String) {
        statusView.text = "..."
        pool.execute {
            val h = host ?: findHost()
            if (h == null) {
                ui.post { statusView.text = "PC nicht erreichbar"; hostView.text = lastScan }
                return@execute
            }
            if (get(h, "/$action") == null) {
                host = null
                ui.post { statusView.text = "PC nicht erreichbar"; discover() }
            } else {
                Thread.sleep(1500)
                val st = status()
                ui.post { if (st != null) statusView.text = "Status: $st" }
            }
        }
    }

    private fun status(): String? {
        val h = host ?: return null
        val r = get(h, "/status")
        if (r == null) host = null
        return r
    }

    private fun get(h: String, path: String, timeout: Int = 2500): String? {
        val t = token ?: return null
        return try {
            val c = URL("http://$h:$port$path?t=$t").openConnection() as HttpURLConnection
            c.connectTimeout = timeout
            c.readTimeout = timeout
            c.useCaches = false
            val body = if (c.responseCode == 200) c.inputStream.bufferedReader().readText().trim() else null
            c.disconnect()
            body
        } catch (e: Exception) { null }
    }

    private fun discover() {
        if (!scanning.compareAndSet(false, true)) return
        pool.execute { try { findHost() } finally { scanning.set(false) } }
    }

    /** Zuletzt benutzte Adresse zuerst, danach das eigene /24-Netz absuchen. */
    private fun findHost(): String? {
        val cands = (listOfNotNull(prefs().getString("host", null)) + knownHosts).distinct()
        for (h in cands) { if (get(h, "/status", 1500) != null) return remember(h) }
        val prefixes = (ownPrefixes() + knownHosts.map { it.substringBeforeLast('.') }).distinct()
        lastScan = prefixes.joinToString(", ") { "$it.x" }
        for (p in prefixes) {
            val found = arrayOfNulls<String>(1)
            val latch = CountDownLatch(254)
            for (i in 1..254) {
                pool.execute {
                    try {
                        if (found[0] == null) {
                            val h = "$p.$i"
                            if (get(h, "/status", 500) != null) found[0] = h
                        }
                    } finally { latch.countDown() }
                }
            }
            latch.await(20, TimeUnit.SECONDS)
            found[0]?.let { return remember(it) }
        }
        return null
    }

    private fun remember(h: String): String {
        host = h
        prefs().edit().putString("host", h).apply()
        return h
    }

    private fun ownPrefixes(): List<String> {
        val out = mutableListOf<String>()
        try {
            for (ni in NetworkInterface.getNetworkInterfaces()) {
                if (!ni.isUp || ni.isLoopback) continue
                for (a in ni.inetAddresses) {
                    if (a is Inet4Address && a.isSiteLocalAddress) {
                        out.add((a.hostAddress ?: continue).substringBeforeLast('.'))
                    }
                }
            }
        } catch (e: Exception) { }
        return out.distinct()
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
}
