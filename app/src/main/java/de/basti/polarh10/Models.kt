package de.basti.polarh10

import android.content.Context
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlin.math.exp
import kotlin.math.roundToInt

/** Sportlerprofil (lokal gespeichert). Neutrale Startwerte, im Profil änderbar. */
class Profile(ctx: Context) {
    private val sp = ctx.getSharedPreferences("profile", Context.MODE_PRIVATE)

    var male: Boolean
        get() = sp.getBoolean("male", true)
        set(v) { sp.edit().putBoolean("male", v).apply() }
    var birth: String
        get() = sp.getString("birth", "01.01.1990")!!
        set(v) { sp.edit().putString("birth", v).apply() }
    var height: Int
        get() = sp.getInt("height", 175)
        set(v) { sp.edit().putInt("height", v).apply() }
    var weight: Double
        get() = sp.getFloat("weight", 75f).toDouble()
        set(v) { sp.edit().putFloat("weight", v.toFloat()).apply() }
    var rest: Int
        get() = sp.getInt("rest", 60)
        set(v) { sp.edit().putInt("rest", v).apply() }
    var maxManual: Int
        get() = sp.getInt("maxManual", 0)
        set(v) { sp.edit().putInt("maxManual", v).apply() }

    /** Korrektur der Keytel-Formel (liegt bei fitten Sportlern zu hoch); abgeglichen mit Garmin. */
    var kcalFactor: Double
        get() = sp.getFloat("kcalFactor", 0.78f).toDouble()
        set(v) { sp.edit().putFloat("kcalFactor", v.toFloat()).apply() }

    fun age(): Int {
        return try {
            val d = SimpleDateFormat("dd.MM.yyyy", Locale.GERMANY).parse(birth)!!
            val b = Calendar.getInstance().apply { time = d }
            val n = Calendar.getInstance()
            var a = n.get(Calendar.YEAR) - b.get(Calendar.YEAR)
            if (n.get(Calendar.DAY_OF_YEAR) < b.get(Calendar.DAY_OF_YEAR)) a--
            a.coerceIn(10, 100)
        } catch (_: Exception) { 40 }
    }

    /** Max-Puls: manuell oder nach Tanaka (208 - 0,7 x Alter). */
    fun maxHr(): Int = if (maxManual > 0) maxManual else (208 - 0.7 * age()).roundToInt()

    /** Kalorien pro Minute aus Puls (Keytel et al. 2005). */
    fun kcalPerMin(hr: Int): Double {
        val a = age(); val w = weight
        val kj = if (male) -55.0969 + 0.6309 * hr + 0.1988 * w + 0.2017 * a
        else -20.4022 + 0.4472 * hr - 0.1263 * w + 0.074 * a
        return (kj / 4.184).coerceAtLeast(0.0)
    }

    /** Grundumsatz pro Minute (Mifflin-St Jeor), für die Aktivkalorien. */
    fun bmrPerMin(): Double {
        val d = 10 * weight + 6.25 * height - 5 * age() + (if (male) 5 else -161)
        return d / 1440.0
    }

    /** Belastung nach Banister (TRIMP) pro Minute. */
    fun trimpPerMin(hr: Int): Double {
        val x = ((hr - rest).toDouble() / (maxHr() - rest).coerceAtLeast(1)).coerceIn(0.0, 1.0)
        return if (male) x * 0.64 * exp(1.92 * x) else x * 0.86 * exp(1.67 * x)
    }

    /** 0 = Erholung (<50 %), 1..5 = Zonen nach % vom Max-Puls. */
    fun zone(hr: Int): Int {
        val p = hr * 100.0 / maxHr()
        return when {
            p < 50 -> 0
            p < 60 -> 1
            p < 70 -> 2
            p < 80 -> 3
            p < 90 -> 4
            else -> 5
        }
    }

    fun zoneRange(z: Int): String {
        val m = maxHr()
        val lo = intArrayOf(0, 50, 60, 70, 80, 90)
        val hi = intArrayOf(50, 60, 70, 80, 90, 100)
        return "${(m * lo[z] / 100.0).roundToInt()}–${(m * hi[z] / 100.0).roundToInt()} bpm"
    }
}

val ZONE_NAMES = arrayOf("Erholung", "Zone 1 · leicht", "Zone 2 · Grundlage", "Zone 3 · Tempo", "Zone 4 · Schwelle", "Zone 5 · Maximum")

/** Anzeige-Einstellungen: Theme, Akzentfarbe, Kacheln (Reihenfolge, Größe, sichtbar). */
class UiSettings(ctx: Context) {
    private val sp = ctx.getSharedPreferences("ui", Context.MODE_PRIVATE)

    companion object {
        val TILES = linkedMapOf(
            "clock" to "Uhrzeit",
            "bat" to "Batterie Brustgurt",
            "hr" to "Puls",
            "zone" to "Pulszone",
            "hrv" to "HRV",
            "kcal" to "Kalorien",
            "load" to "Belastung (TRIMP)",
            "stats" to "Min / Ø / Max",
            "time" to "Trainingszeit",
            "chart" to "Pulskurve",
            "hist" to "Akku-Verlauf"
        )
        val THEMES = listOf("Dunkel", "AMOLED", "Hell")
        val ACCENTS = linkedMapOf("Rot" to "#FF4D5A", "Grün" to "#34D399", "Blau" to "#4DA3FF", "Orange" to "#FFB020", "Violett" to "#B18CFF")
        const val DEFAULT = "clock:80:1,bat:80:1,hr:80:1,zone:80:1,hrv:80:0,kcal:80:1,load:80:0,stats:80:0,time:80:1,chart:80:1,hist:80:0"
    }

    var theme: String
        get() = sp.getString("theme", "Dunkel")!!
        set(v) { sp.edit().putString("theme", v).apply() }
    var accent: String
        get() = sp.getString("accent", "Rot")!!
        set(v) { sp.edit().putString("accent", v).apply() }

    /** Alte Stufen 1..3 werden in Prozent umgerechnet, neue Werte sind schon Prozent (40..200). */
    private fun sizeToPct(v: Int) = when (v) { 1 -> 55; 2 -> 80; 3 -> 100; else -> v.coerceIn(40, 200) }

    /** Liste aus (id, Größe in Prozent, sichtbar). Fehlende Kacheln werden hinten ergänzt. */
    fun tiles(): MutableList<Triple<String, Int, Boolean>> {
        val out = ArrayList<Triple<String, Int, Boolean>>()
        for (p in sp.getString("tiles", DEFAULT)!!.split(",")) {
            val s = p.split(":")
            if (s.size == 3 && TILES.containsKey(s[0]))
                out.add(Triple(s[0], sizeToPct(s[1].toIntOrNull() ?: 2), s[2] == "1"))
        }
        for (id in TILES.keys) if (out.none { it.first == id }) { if (id == "clock") out.add(0, Triple(id, 80, true)) else out.add(Triple(id, 80, true)) }
        return out
    }

    /** Einmalig auf die neue freie Fläche umstellen: Standard-Kacheln, keine alten Positionen. */
    fun migrate() {
        if (!sp.contains("canvas_init")) {
            sp.edit().putString("tiles", DEFAULT).remove("rects_p").remove("rects_l").putBoolean("canvas_init", true).apply()
        }
    }

    fun resetCanvas() { sp.edit().remove("rects_p").remove("rects_l").apply() }

    /** Position und Größe je Kachel in Promille der Fläche: x, y, Breite, Höhe. */
    fun rects(land: Boolean): MutableMap<String, IntArray> {
        val out = LinkedHashMap<String, IntArray>()
        for (p in sp.getString(if (land) "rects_l" else "rects_p", "")!!.split(";")) {
            val s = p.split(":")
            if (s.size != 5) continue
            val v = s.drop(1).map { it.toIntOrNull() }
            if (v.any { it == null }) continue
            out[s[0]] = intArrayOf(v[0]!!, v[1]!!, v[2]!!, v[3]!!)
        }
        return out
    }

    fun saveRects(land: Boolean, m: Map<String, IntArray>) {
        sp.edit().putString(if (land) "rects_l" else "rects_p",
            m.entries.joinToString(";") { "${it.key}:${it.value[0]}:${it.value[1]}:${it.value[2]}:${it.value[3]}" }).apply()
    }

    fun saveTiles(l: List<Triple<String, Int, Boolean>>) {
        sp.edit().putString("tiles", l.joinToString(",") { "${it.first}:${it.second}:${if (it.third) 1 else 0}" }).apply()
    }

    fun bg() = when (theme) { "AMOLED" -> "#000000"; "Hell" -> "#F2F4F7"; else -> "#111418" }
    fun card() = when (theme) { "AMOLED" -> "#101215"; "Hell" -> "#FFFFFF"; else -> "#1A1E24" }
    fun text() = if (theme == "Hell") "#14181D" else "#E6E9ED"
    fun sub() = if (theme == "Hell") "#5B6570" else "#8A929C"
    fun acc() = ACCENTS[accent] ?: "#FF4D5A"
}

/** Ein aufgezeichnetes Training. */
class Sample(val t: Long, val hr: Int, val lat: Double = Double.NaN, val lon: Double = Double.NaN, val dist: Double = 0.0)

object Tcx {
    private fun iso(ms: Long): String {
        val f = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US)
        f.timeZone = TimeZone.getTimeZone("UTC")
        return f.format(Date(ms))
    }

    fun build(samples: List<Sample>, kcal: Int, sport: String, distance: Double = 0.0): String {
        val start = samples.first().t
        val secs = ((samples.last().t - start) / 1000).toInt()
        val avg = samples.map { it.hr }.average().toInt()
        val max = samples.maxOf { it.hr }
        val sb = StringBuilder()
        sb.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n")
        sb.append("<TrainingCenterDatabase xmlns=\"http://www.garmin.com/xmlschemas/TrainingCenterDatabase/v2\">\n<Activities>\n")
        sb.append("<Activity Sport=\"$sport\">\n<Id>${iso(start)}</Id>\n<Lap StartTime=\"${iso(start)}\">\n")
        sb.append("<TotalTimeSeconds>$secs</TotalTimeSeconds>\n<DistanceMeters>${distance.toInt()}</DistanceMeters>\n<Calories>$kcal</Calories>\n")
        sb.append("<AverageHeartRateBpm><Value>$avg</Value></AverageHeartRateBpm>\n<MaximumHeartRateBpm><Value>$max</Value></MaximumHeartRateBpm>\n")
        sb.append("<Intensity>Active</Intensity>\n<TriggerMethod>Manual</TriggerMethod>\n<Track>\n")
        for (s in samples) {
            sb.append("<Trackpoint><Time>${iso(s.t)}</Time>")
            if (!s.lat.isNaN() && !s.lon.isNaN()) {
                sb.append("<Position><LatitudeDegrees>${s.lat}</LatitudeDegrees><LongitudeDegrees>${s.lon}</LongitudeDegrees></Position>")
                sb.append("<DistanceMeters>${"%.1f".format(Locale.US, s.dist)}</DistanceMeters>")
            }
            sb.append("<HeartRateBpm><Value>${s.hr}</Value></HeartRateBpm></Trackpoint>\n")
        }
        sb.append("</Track>\n</Lap>\n</Activity>\n</Activities>\n</TrainingCenterDatabase>\n")
        return sb.toString()
    }
}
