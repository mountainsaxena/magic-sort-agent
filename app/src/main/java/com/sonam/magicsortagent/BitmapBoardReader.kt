package com.sonam.magicsortagent

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import magicsort.solver.UNKNOWN

/** Android Bitmap adapter + debug overlay for the pure BoardReader. */
class BitmapBoardReader(private val reader: BoardReader = BoardReader()) {
    fun read(frame: Bitmap): BoardReading =
        reader.read(frame.width, frame.height) { x, y -> frame.getPixel(x, y) }

    /** Booster-panel detection (undo/reshuffle/+bottle).
     *  v0.37: detection only — never tapped (guardrail). */
    fun rescueButtons(frame: Bitmap): List<BoardReader.RescueButton> =
        reader.detectRescueButtons(frame.width, frame.height) { x, y ->
            frame.getPixel(x, y) }

    fun debugOverlay(frame: Bitmap, reading: BoardReading): Bitmap {
        val out = frame.copy(Bitmap.Config.ARGB_8888, true)
        val canvas = Canvas(out)
        val paint = Paint().apply { strokeWidth = 4f; style = Paint.Style.STROKE }
        val text = Paint().apply { color = Color.YELLOW; textSize = 40f; isFakeBoldText = true }
        reading.bottles.forEachIndexed { i, b ->
            paint.color = if (b.tappable) Color.GREEN else Color.MAGENTA
            canvas.drawRect(b.left.toFloat(), b.top.toFloat(), b.right.toFloat(), b.bottom.toFloat(), paint)
            val label = "$i" + (if (b.bottle?.frozen == true) " ICE " else " ") +
                (b.bottle?.layers?.joinToString(",") {
                if (it == UNKNOWN) "?" else Palette.names.getOrElse(it) { it.toString() }
            } ?: b.kind.name)
            canvas.drawText(label, b.left.toFloat(), b.top - 10f, text)
        }
        reading.obstacles.forEach { o ->
            paint.color = Color.RED
            canvas.drawRect(o.left.toFloat(), o.top.toFloat(), o.right.toFloat(), o.bottom.toFloat(), paint)
            canvas.drawText(o.kind.name, o.left.toFloat(), o.top - 10f, text)
        }
        return out
    }
}
