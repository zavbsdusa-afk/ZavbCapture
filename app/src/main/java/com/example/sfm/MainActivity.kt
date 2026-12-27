package com.example.sfm
import android.Manifest
import android.content.Context
import android.graphics.*
import android.hardware.camera2.CameraCharacteristics
import android.os.Bundle
import android.os.SystemClock
import android.util.Size
import android.view.*
import android.widget.*
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.core.*
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.Executors

object Native {
  init { System.loadLibrary("tracker") }
  external fun reset(dir: String, threads: Int, objectOnly: Boolean)
  external fun frame(y: ByteBuffer, w: Int, h: Int, stride: Int, focalPx: Float, maxFeatures: Int): FloatArray
  external fun export(): Int
  external fun clearMarks()
  external fun pick(x: Float, y: Float): FloatArray
  external fun marks(focalPx: Float): FloatArray
}

class MainActivity : ComponentActivity() {
  private val worker = Executors.newSingleThreadExecutor()
  private lateinit var device: Device
  private lateinit var preview: PreviewView
  private lateinit var overlay: Overlay
  private var focalRatio = 0.8f   // focal length / image width, fallback
  private var running = false
  private var objectMode = false
  private var motionMode = false
  private val trainer by lazy { Trainer(File(filesDir, "model.json")) }
  @Volatile private var tap: Pair<Float, Float>? = null
  @Volatile private var teaching = false
  private val chosen = ArrayList<FloatArray>()
  private var count = 0
  private val ask = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
    if (it) startCamera() else finish()
  }

  override fun onCreate(b: Bundle?) {
    super.onCreate(b)
    window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    device = Device(this)
    preview = PreviewView(this).apply { scaleType = PreviewView.ScaleType.FIT_CENTER }
    overlay = Overlay(this)
    val bar = LinearLayout(this)
    fun button(label: String, action: () -> Unit) =
      bar.addView(Button(this).apply { text = label; setOnClickListener { action() } })
    button("Scan scene") { worker.execute { objectMode = false; newScan(); running = true } }
    button("Scan moving object") { worker.execute { objectMode = true; newScan(); running = true } }
    button("Stop + Save") { worker.execute {
      running = false
      val n = if (motionMode) 0 else Native.export()
      if (n > 0) File(getExternalFilesDir(null), "scan/map.ply")
        .copyTo(File(getExternalFilesDir(null), "projects/scan_${System.currentTimeMillis()}.ply"), true)
      runOnUiThread { Toast.makeText(this, "Saved $n points", Toast.LENGTH_LONG).show() }
    } }
    button("Motion tracking") { worker.execute {
      Motion.reset(); overlay.data = null; motionMode = true; running = true
    } }
    button("My scans") { showScans() }
    button("Teach AI") { teaching = true; toast("Start a scan, then tap the object") }
    button("Export GLB") { worker.execute {
      val ply = File(getExternalFilesDir(null), "scan/map.ply")
      toast(try { if (Native.export() > 0) exportGlb(this, ply) else "No map points yet" }
        catch (e: Exception) { "Export failed: ${e.message}" })
    } }
    button("Push model") { askGitHub() }
    overlay.setOnTouchListener { v, e ->
      if (e.action == MotionEvent.ACTION_DOWN) {
        val w = minOf(v.width.toFloat(), v.height * 4f / 3); val h = w * 3 / 4
        val x = (e.x - (v.width - w) / 2) / w; val y = (e.y - (v.height - h) / 2) / h
        if (x in 0f..1f && y in 0f..1f) tap = x to y
      }
      true
    }
    setContentView(FrameLayout(this).apply { addView(preview); addView(this@MainActivity.overlay); addView(HorizontalScrollView(context).apply { addView(bar) }, FrameLayout.LayoutParams(-2, -2)) })
    ask.launch(Manifest.permission.CAMERA)
  }

  private fun toast(s: String) = runOnUiThread { Toast.makeText(this, s, Toast.LENGTH_LONG).show() }

  private fun askLabel(feat: FloatArray) {
    val name = EditText(this).apply { hint = "Object name" }
    android.app.AlertDialog.Builder(this).setView(name).setPositiveButton("Train") { _, _ ->
      val label = name.text.toString().trim()
      if (label.isNotEmpty()) worker.execute { toast(trainer.add(label, feat)) }
    }.show()
  }

  private fun askGitHub() {
    val prefs = getSharedPreferences("gh", MODE_PRIVATE)
    val repo = EditText(this).apply { hint = "user/repo"; setText(prefs.getString("repo", "")) }
    val token = EditText(this).apply { hint = "GitHub token"; inputType = 129; setText(prefs.getString("token", "")) }
    val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; addView(repo); addView(token) }
    android.app.AlertDialog.Builder(this).setView(box).setPositiveButton("Push") { _, _ ->
      val r = repo.text.toString().trim(); val t = token.text.toString().trim()
      prefs.edit().putString("repo", r).putString("token", t).apply()
      worker.execute { toast(try { pushToGitHub(r, t, trainer.json(false)) } catch (e: Exception) { "Push failed: ${e.message}" }) }
    }.show()
  }

  private fun showScans() {
    val files = File(getExternalFilesDir(null), "projects").listFiles()?.sortedDescending() ?: emptyList()
    if (files.isEmpty()) { Toast.makeText(this, "No saved scans", Toast.LENGTH_SHORT).show(); return }
    android.app.AlertDialog.Builder(this).setTitle("My scans")
      .setItems(files.map { it.name }.toTypedArray()) { _, i ->
        val dialog = android.app.Dialog(this, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
        dialog.setContentView(CloudView(this, files[i])); dialog.show()
      }.show()
  }

  private fun newScan() {
    motionMode = false; overlay.motion = null
    chosen.clear(); Native.clearMarks()
    val dir = File(getExternalFilesDir(null), "scan")
    dir.deleteRecursively(); File(dir, "images").mkdirs()
    Native.reset(dir.path, device.threads, objectMode)
    overlay.box = objectMode
  }

  @Suppress("DEPRECATION")
  @androidx.annotation.OptIn(androidx.camera.camera2.interop.ExperimentalCamera2Interop::class)
  private fun startCamera() {
    val future = ProcessCameraProvider.getInstance(this)
    future.addListener({
      val view = Preview.Builder().setTargetAspectRatio(AspectRatio.RATIO_4_3).build()
      view.setSurfaceProvider(preview.surfaceProvider)
      val analysis = ImageAnalysis.Builder()
        .setTargetResolution(Size(device.width, device.width * 3 / 4))
        .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST).build()
      analysis.setAnalyzer(worker) { img -> img.use { analyze(it) } }
      val camera = future.get().bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, view, analysis)
      val info = Camera2CameraInfo.from(camera.cameraInfo)
      val f = info.getCameraCharacteristic(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull()
      val s = info.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
      if (f != null && s != null) focalRatio = f / s.width
    }, mainExecutor())
  }

  private fun mainExecutor() = androidx.core.content.ContextCompat.getMainExecutor(this)

  private fun analyze(img: ImageProxy) {
    if (!running || (device.hot && count++ % 2 == 0)) return
    val t = SystemClock.elapsedRealtime()
    val y = img.planes[0]
    if (motionMode) {
      overlay.motion = Motion.update(y.buffer, img.width, img.height, y.rowStride)
      overlay.postInvalidate(); return
    }
    val out = Native.frame(y.buffer, img.width, img.height, y.rowStride, focalRatio * img.width, device.features)
    val ms = SystemClock.elapsedRealtime() - t
    tap?.let { (x, ty) ->
      tap = null
      val feat = trainer.features(y.buffer, y.rowStride, img.width, img.height, x, ty)
      if (teaching) { teaching = false; runOnUiThread { askLabel(feat) } }
      else {
        val p = Native.pick(x, ty)
        var text = trainer.predict(feat)
        if (p.isNotEmpty()) {
          chosen.add(p); text += "  point ${chosen.size} selected"
          if (chosen.size > 1) {
            val q = chosen[chosen.size - 2]
            val d = kotlin.math.sqrt((0..2).sumOf { ((p[it] - q[it]) * (p[it] - q[it])).toDouble() })
            text += "  distance %.2f map units".format(d)
          }
        } else text += "  no mapped point there"
        overlay.note = text
      }
    }
    overlay.marks = Native.marks(focalRatio * img.width)
    device.update(ms)
    overlay.data = out
    overlay.info = "${img.width}x${img.height}  $ms ms  max ${device.features}${if (device.hot) "  HOT" else ""}"
    overlay.postInvalidate()
  }

  override fun onDestroy() { super.onDestroy(); worker.shutdown() }
}

class Overlay(c: Context) : View(c) {
  @Volatile var data: FloatArray? = null
  @Volatile var info = ""
  @Volatile var box = false
  @Volatile var note = ""
  @Volatile var marks = FloatArray(0)
  @Volatile var motion: FloatArray? = null
  private val p = Paint().apply { textSize = 36f }

  override fun onDraw(c: Canvas) {
    motion?.let {
      val mw = minOf(width.toFloat(), height * 4f / 3); val mh = mw * 3 / 4
      drawMotion(c, it, (width - mw) / 2, (height - mh) / 2, mw, mh); return
    }
    val d = data ?: return
    val w = minOf(width.toFloat(), height * 4f / 3); val h = w * 3 / 4
    val x0 = (width - w) / 2; val y0 = (height - h) / 2
    if (box) {
      p.color = Color.WHITE; p.style = Paint.Style.STROKE
      c.drawRect(x0 + w * .2f, y0 + h * .2f, x0 + w * .8f, y0 + h * .8f, p)
      p.style = Paint.Style.FILL
    }
    p.color = Color.MAGENTA
    for (i in 0 until marks.size / 2) c.drawCircle(x0 + marks[2 * i] * w, y0 + marks[2 * i + 1] * h, 14f, p)
    c.drawText(note, 20f, height - 70f, p)
    val n = d[1].toInt(); val shown = d[3].toInt()
    for (i in 0 until n) {
      val k = 4 + i * 3
      p.color = if (d[k + 2] > 0) Color.GREEN else Color.YELLOW
      c.drawCircle(x0 + d[k] * w, y0 + d[k + 1] * h, 4f, p)
    }
    // top-down map (X/Z), scale is arbitrary with one camera
    val size = height * 0.4f; val cx = width - size / 2; val cy = height - size / 2
    p.color = 0xAA000000.toInt(); c.drawRect(width - size, height - size, width.toFloat(), height.toFloat(), p)
    val m = 4 + n * 3; val s = size / 40
    c.save(); c.clipRect(width - size, height - size, width.toFloat(), height.toFloat())
    p.color = Color.WHITE
    for (i in 0 until shown) c.drawCircle(cx + d[m + i * 2] * s, cy - d[m + i * 2 + 1] * s, 2f, p)
    p.color = Color.RED; c.drawCircle(cx + d[d.size - 2] * s, cy - d[d.size - 1] * s, 8f, p)
    c.restore()
    p.color = Color.CYAN
    val state = listOf("Get a side view slowly", "Tracking", "Lost: start again")[d[0].toInt()]
    c.drawText("$state  |  ${d[2].toInt()} pts  |  $info", 20f, height - 20f, p)
  }
}
