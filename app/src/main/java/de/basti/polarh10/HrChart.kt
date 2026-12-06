package de.basti.polarh10

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.view.View

/** Einfache Liniengrafik für die letzten Pulswerte. */
class HrChart(context: Context) : View(context) {
    private val values = ArrayList<Int>()
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FF4D5A"); style = Paint.Style.STROKE; strokeWidth = 5f
        strokeJoin = Paint.Join.ROUND
    }
    private val grid = Paint().apply { color = Color.parseColor("#2A2F36"); strokeWidth = 2f }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#8A929C"); textSize = 28f
    }

    fun setColors(accent: String, sub: String) {
        line.color = Color.parseColor(accent); text.color = Color.parseColor(sub)
    }

    fun setData(list: List<Int>) {
        values.clear(); values.addAll(list); invalidate()
    }

    override fun onDraw(c: Canvas) {
        val w = width.toFloat(); val h = height.toFloat()
        if (values.size < 2) {
            c.drawText("Warte auf Pulswerte …", 16f, h / 2, text); return
        }
        val lo = (values.min() - 5).coerceAtLeast(30)
        val hi = (values.max() + 5).coerceAtLeast(lo + 20)
        for (i in 0..3) {
            val y = h * i / 3f
            c.drawLine(0f, y, w, y, grid)
        }
        c.drawText("$hi", 8f, 30f, text)
        c.drawText("$lo", 8f, h - 8f, text)
        val path = Path()
        for (i in values.indices) {
            val x = w * i / (values.size - 1).toFloat()
            val y = h - (values[i] - lo) * h / (hi - lo).toFloat()
            if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
        }
        c.drawPath(path, line)
    }
}
