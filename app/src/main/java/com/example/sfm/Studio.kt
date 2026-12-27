package com.example.sfm
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.view.*
import android.widget.*
import java.io.File
import kotlin.math.*

/** Point-cloud workspace: views, crop, denoise, undo, measure, save. */
class CloudView(ctx: Context, private val file: File) : View(ctx) {
  private var pts = Cloud.parse(file.readLines())
  private val history = ArrayList<List<FloatArray>>()
  private val mid = FloatArray(3) { a -> pts.map { it[a] }.sorted().getOrElse(pts.size / 2) { 0f } }
  private val radius = pts.map { p -> sqrt((p[0]-mid[0]).pow(2) + (p[1]-mid[1]).pow(2) + (p[2]-mid[2]).pow(2)) }
    .sorted().getOrElse(pts.size * 9 / 10) { 1f }.coerceAtLeast(1e-3f)
  private var yaw = 0f; private var pitch = 0f; private var zoom = 1f
  private var panX = 0f; private var panY = 0f; private var lx = 0f; private var ly = 0f
  private var downX = 0f; private var downY = 0f; private var fingers = 1
  var ortho = false; var grid = true; var measuring = false
  private val picked = ArrayList<FloatArray>()
  private val paint = Paint()
  private val pinch = ScaleGestureDetector(ctx, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
    override fun onScale(d: ScaleGestureDetector): Boolean { zoom *= d.scaleFactor; return true }
  })

  private fun project(x: Float, y: Float, z: Float): Pair<Float, Float>? {
    val a = x - mid[0]; val b = y - mid[1]; val c = z - mid[2]
    val rx = a * cos(yaw) + c * sin(yaw); val rz = c * cos(yaw) - a * sin(yaw)
    val ry = b * cos(pitch) - rz * sin(pitch); val depth = b * sin(pitch) + rz * cos(pitch)
    val dist = 3 * radius
    if (!ortho && dist + depth < radius * 0.1f) return null
    val s = min(width, height) * 0.4f * zoom / radius * (if (ortho) 1f else dist / (dist + depth))
    return (width / 2 + panX + rx * s) to (height / 2 + panY + ry * s)
  }

  fun look(y: Float, p: Float) { yaw = y; pitch = p; panX = 0f; panY = 0f; invalidate() }
  private fun edit(next: List<FloatArray>) { history.add(pts); if (history.size > 10) history.removeAt(0); pts = next; picked.clear(); invalidate() }
  fun undo() { if (history.isNotEmpty()) { pts = history.removeAt(history.size - 1); picked.clear(); invalidate() } }
  fun denoise() = edit(Cloud.denoise(pts, radius / 15))
  /** Keeps what is inside the dashed box in the current view. */
  fun crop() = edit(pts.filter { p ->
    val q = project(p[0], p[1], p[2])
    q != null && q.first in width * .2f..width * .8f && q.second in height * .2f..height * .8f
  })
  fun saveCopy(): String {
    val out = File(file.parentFile, "${file.nameWithoutExtension} edited ${System.currentTimeMillis()}.ply")
    out.writeText(Cloud.ply(pts)); return "Saved ${out.nameWithoutExtension}"
  }

  private fun tap(x: Float, y: Float) {
    var best = 50f; var hit: FloatArray? = null
    for (p in pts) {
      val q = project(p[0], p[1], p[2]) ?: continue
      val d = hypot(q.first - x, q.second - y)
      if (d < best) { best = d; hit = p }
    }
    if (hit != null) { if (picked.size == 2) picked.clear(); picked.add(hit) }
  }

  override fun onTouchEvent(e: MotionEvent): Boolean {
    pinch.onTouchEvent(e)
    // centroid of the fingers, leaving out one that is lifting
    val up = if (e.actionMasked == MotionEvent.ACTION_POINTER_UP) e.actionIndex else -1
    var x = 0f; var y = 0f; var n = 0
    for (i in 0 until e.pointerCount) if (i != up) { x += e.getX(i); y += e.getY(i); n++ }
    x /= n; y /= n
    when (e.actionMasked) {
      MotionEvent.ACTION_DOWN -> { downX = x; downY = y; fingers = 1 }
      MotionEvent.ACTION_POINTER_DOWN -> fingers = 2
      MotionEvent.ACTION_MOVE -> if (e.pointerCount > 1) { panX += x - lx; panY += y - ly }
        else { yaw += (x - lx) / 200; pitch += (y - ly) / 200 }
      MotionEvent.ACTION_UP -> if (measuring && fingers == 1 && hypot(x - downX, y - downY) < 20) tap(x, y)
    }
    lx = x; ly = y; invalidate(); return true
  }

  private fun line(c: Canvas, a: FloatArray, b: FloatArray, color: Int) {
    val p = project(a[0], a[1], a[2]) ?: return; val q = project(b[0], b[1], b[2]) ?: return
    paint.color = color; c.drawLine(p.first, p.second, q.first, q.second, paint)
  }

  override fun onDraw(c: Canvas) {
    c.drawColor(0xFF15171A.toInt()); paint.strokeWidth = 2f
    if (grid) {
      val floorY = mid[1] + radius
      for (i in -5..5) {
        val t = i * radius / 5
        line(c, floatArrayOf(mid[0] + t, floorY, mid[2] - radius), floatArrayOf(mid[0] + t, floorY, mid[2] + radius), 0xFF34373E.toInt())
        line(c, floatArrayOf(mid[0] - radius, floorY, mid[2] + t), floatArrayOf(mid[0] + radius, floorY, mid[2] + t), 0xFF34373E.toInt())
      }
      for ((a, color) in listOf(Color.RED, Color.GREEN, Color.BLUE).withIndex())
        line(c, mid, FloatArray(3) { mid[it] + if (it == a) radius / 2 else 0f }, color)
    }
    for (p in pts) {
      val q = project(p[0], p[1], p[2]) ?: continue
      paint.color = Color.rgb(p[3].toInt(), p[4].toInt(), p[5].toInt())
      c.drawCircle(q.first, q.second, 3f, paint)
    }
    paint.style = Paint.Style.STROKE; paint.color = 0x66FFFFFF
    c.drawRect(width * .2f, height * .2f, width * .8f, height * .8f, paint)
    paint.color = Color.MAGENTA
    for (p in picked) project(p[0], p[1], p[2])?.let { c.drawCircle(it.first, it.second, 14f, paint) }
    paint.style = Paint.Style.FILL; paint.color = Color.WHITE; paint.textSize = 34f
    var text = "${pts.size} points · ${if (ortho) "orthographic" else "perspective"}"
    if (picked.size == 2) {
      line(c, picked[0], picked[1], Color.MAGENTA); paint.color = Color.WHITE
      text += " · distance %.3f units".format(sqrt((0..2).map { (picked[0][it] - picked[1][it]).pow(2) }.sum()))
    } else if (measuring) text += " · tap two points"
    c.drawText(text, 16f, 40f, paint)
  }
}

fun studio(ctx: Context, file: File): View {
  val view = CloudView(ctx, file)
  val bar = LinearLayout(ctx)
  fun button(t: String, f: () -> Unit) = bar.addView(Button(ctx).apply { text = t; setOnClickListener { f(); view.invalidate() } })
  val h = (PI / 2).toFloat()
  button("Front") { view.look(0f, 0f) }; button("Back") { view.look(2 * h, 0f) }
  button("Left") { view.look(h, 0f) }; button("Right") { view.look(-h, 0f) }
  button("Top") { view.look(0f, h) }; button("Bottom") { view.look(0f, -h) }
  button("Ortho") { view.ortho = !view.ortho }; button("Grid") { view.grid = !view.grid }
  button("Measure") { view.measuring = !view.measuring }
  button("Crop") { view.crop() }; button("Denoise") { view.denoise() }; button("Undo") { view.undo() }
  button("Save copy") { Toast.makeText(ctx, view.saveCopy(), Toast.LENGTH_SHORT).show() }
  return LinearLayout(ctx).apply {
    orientation = LinearLayout.VERTICAL
    addView(HorizontalScrollView(ctx).apply { addView(bar) })
    addView(view, LinearLayout.LayoutParams(-1, 0, 1f))
  }
}
