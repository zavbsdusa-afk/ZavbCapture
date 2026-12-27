package com.example.sfm
import android.content.Context
import android.graphics.*
import android.view.*
import java.io.File
import java.nio.ByteBuffer
import kotlin.math.*

object Motion {
  init { System.loadLibrary("tracker") }
  external fun reset()
  external fun update(y: ByteBuffer, w: Int, h: Int, stride: Int): FloatArray
}

fun drawMotion(c: Canvas, d: FloatArray, x0: Float, y0: Float, w: Float, h: Float) {
  val p = Paint().apply { textSize = 36f; strokeWidth = 4f; style = Paint.Style.STROKE }
  var i = 1
  while (i < d.size) {
    p.color = if (d[i + 5] > 0) Color.RED else Color.CYAN
    val x = x0 + d[i + 1] * w; val y = y0 + d[i + 2] * h
    c.drawRect(x, y, x + d[i + 3] * w, y + d[i + 4] * h, p)
    c.drawText("#${d[i].toInt()}${if (d[i + 5] > 0) " lost" else ""}", x, y - 8, p)
    val n = d[i + 6].toInt(); i += 7
    for (k in 1 until n) c.drawLine(x0 + d[i + 2*k - 2] * w, y0 + d[i + 2*k - 1] * h,
      x0 + d[i + 2*k] * w, y0 + d[i + 2*k + 1] * h, p)
    i += 2 * n
  }
  p.color = Color.WHITE
  c.drawText(if (d[0] >= 0.4f) "Large change (light or fast camera)" else "Motion tracking", 20f, y0 + h - 20, p)
}

