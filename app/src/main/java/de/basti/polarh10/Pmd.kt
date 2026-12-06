package de.basti.polarh10

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.view.View
import java.util.UUID
import kotlin.math.sqrt

/** Polar Measurement Data (PMD): EKG und Beschleunigung des H10. */
object Pmd {
    val SERVICE: UUID = UUID.fromString("fb005c80-02e7-f387-1cad-8acd2d8df0c8")
    val CONTROL: UUID = UUID.fromString("fb005c81-02e7-f387-1cad-8acd2d8df0c8")
    val DATA: UUID = UUID.fromString("fb005c82-02e7-f387-1cad-8acd2d8df0c8")

    const val ECG_RATE = 130
    const val ACC_RATE = 50

    /** Start EKG: 130 Hz, 14 Bit. */
    val ECG_START = byteArrayOf(0x02, 0x00, 0x00, 0x01, 0x82.toByte(), 0x00, 0x01, 0x01, 0x0E, 0x00)

    /** Start Beschleunigung: 50 Hz, 16 Bit, Bereich 8 G. */
    val ACC_START = byteArrayOf(
        0x02, 0x02, 0x00, 0x01, 0x32, 0x00, 0x01, 0x01, 0x10, 0x00, 0x02, 0x01, 0x08, 0x00
    )
}

/** Wachsender Int-Puffer ohne Boxing. */
class IntBuf {
    var data = IntArray(4096)
    var size = 0
    fun add(v: Int) {
        if (size == data.size) data = data.copyOf(size * 2)
        data[size++] = v
    }
    fun clear() { size = 0 }
}

/** Erkennt Ruderschläge aus der Brustbeschleunigung (Schläge pro Minute). */
class StrokeDetector {
    private var init = false
    private val lp = DoubleArray(3)
    private val varr = DoubleArray(3)
    private var sm = 0.0
    private var prev2 = 0.0
    private var prev1 = 0.0
    private var lastPeak = 0L
    private val intervals = ArrayList<Double>()
    var spm = 0.0
        private set
    var onStroke: (() -> Unit)? = null

    fun reset() {
        init = false; sm = 0.0; prev1 = 0.0; prev2 = 0.0; lastPeak = 0L
        intervals.clear(); spm = 0.0
        for (i in 0..2) { lp[i] = 0.0; varr[i] = 0.0 }
    }

    fun feed(t: Long, a: DoubleArray) {
        if (!init) { for (i in 0..2) lp[i] = a[i]; init = true }
        val h = DoubleArray(3)
        for (i in 0..2) {
            lp[i] += (1.0 / (1.5 * Pmd.ACC_RATE)) * (a[i] - lp[i])
            h[i] = a[i] - lp[i]
            varr[i] += 0.005 * (h[i] * h[i] - varr[i])
        }
        var best = 0
        for (i in 1..2) if (varr[i] > varr[best]) best = i
        sm += 0.25 * (h[best] - sm)
        val cur = sm
        val thr = 0.5 * sqrt(varr[best])
        if (prev1 > prev2 && prev1 >= cur && prev1 > thr && t - lastPeak >= 1000) {
            if (lastPeak > 0) {
                val iv = (t - lastPeak) / 1000.0
                if (iv in 1.2..6.0) {
                    intervals.add(iv)
                    while (intervals.size > 5) intervals.removeAt(0)
                    val sorted = intervals.sorted()
                    spm = 60.0 / sorted[sorted.size / 2]
                    onStroke?.invoke()
                } else intervals.clear()
            }
            lastPeak = t
        }
        prev2 = prev1; prev1 = cur
        if (lastPeak > 0 && t - lastPeak > 6000) { spm = 0.0; intervals.clear() }
    }
}

/** Einfache Kurvenanzeige (z. B. EKG). */
class WaveChart(context: Context) : View(context) {
    private var values = FloatArray(0)
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FF4D5A"); style = Paint.Style.STROKE; strokeWidth = 3f
    }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#8A929C"); textSize = 28f }

    fun setColors(accent: String, sub: String) {
        line.color = Color.parseColor(accent); text.color = Color.parseColor(sub)
    }

    fun setData(v: FloatArray) { values = v; invalidate() }

    override fun onDraw(c: Canvas) {
        val w = width.toFloat(); val h = height.toFloat()
        if (values.size < 10) { c.drawText("Warte auf EKG …", 16f, h / 2, text); return }
        var lo = values[0]; var hi = values[0]
        for (x in values) { if (x < lo) lo = x; if (x > hi) hi = x }
        if (hi - lo < 1f) hi = lo + 1f
        val p = Path()
        for (i in values.indices) {
            val x = w * i / (values.size - 1).toFloat()
            val y = h - (values[i] - lo) * (h - 8f) / (hi - lo) - 4f
            if (i == 0) p.moveTo(x, y) else p.lineTo(x, y)
        }
        c.drawPath(p, line)
    }
}
