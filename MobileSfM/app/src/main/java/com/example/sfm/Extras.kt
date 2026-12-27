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

/** Orbit (drag) and zoom (pinch) viewer for the saved point clouds. */
class CloudView(ctx: Context, file: File) : View(ctx) {
  private val pts: List<FloatArray> = file.readLines().dropWhile { it != "end_header" }.drop(1)
    .map { l -> l.split(' ').map { it.toFloat() }.toFloatArray() }
  private val mid = FloatArray(3) { a -> pts.map { it[a] }.sorted().getOrElse(pts.size / 2) { 0f } }
  private val radius = pts.map { p -> sqrt((0..2).sumOf { ((p[it] - mid[it]) * (p[it] - mid[it])).toDouble() }).toFloat() }
    .sorted().getOrElse(pts.size * 9 / 10) { 1f }.coerceAtLeast(1e-3f)
  private var yaw = 0f; private var pitch = 0f; private var zoom = 1f
  private var lx = 0f; private var ly = 0f
  private val paint = Paint()
  private val pinch = ScaleGestureDetector(ctx, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
    override fun onScale(d: ScaleGestureDetector): Boolean { zoom *= d.scaleFactor; invalidate(); return true }
  })
  override fun onTouchEvent(e: MotionEvent): Boolean {
    pinch.onTouchEvent(e)
    if (e.actionMasked == MotionEvent.ACTION_MOVE && e.pointerCount == 1 && !pinch.isInProgress) {
      yaw += (e.x - lx) / 200; pitch += (e.y - ly) / 200; invalidate()
    }
    lx = e.x; ly = e.y; return true
  }
  override fun onDraw(c: Canvas) {
    c.drawColor(0xFF15171A.toInt())
    val s = min(width, height) * 0.4f * zoom / radius
    for (p in pts) {
      val x = p[0] - mid[0]; val y = p[1] - mid[1]; val z = p[2] - mid[2]
      val rx = x * cos(yaw) + z * sin(yaw); val rz = z * cos(yaw) - x * sin(yaw)
      val ry = y * cos(pitch) - rz * sin(pitch)
      val g = p[3].toInt(); paint.color = Color.rgb(g, g, g)
      c.drawCircle(width / 2 + rx * s, height / 2 + ry * s, 3f, paint)
    }
    paint.color = Color.WHITE; paint.textSize = 36f
    c.drawText("${pts.size} points", 20f, 50f, paint)
  }
}
