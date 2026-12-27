package com.example.sfm
import android.Manifest
import android.app.AlertDialog
import android.app.Dialog
import android.content.ContentValues
import android.net.Uri
import android.os.*
import android.provider.MediaStore
import android.util.LruCache
import android.view.*
import android.widget.*
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.*
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import java.io.File
import java.util.concurrent.Executors
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

object Sfm {
  init { System.loadLibrary("tracker") }
  external fun reset(maxSide: Int, features: Int)
  external fun add(path: String, focalRatio: Float): Int
  external fun save(path: String): Boolean
  external fun refine(): Double
  external fun surface(dir: String): Int
}

class CaptureActivity : ComponentActivity() {
  private val worker = Executors.newSingleThreadExecutor()
  private val handler = Handler(Looper.getMainLooper())
  private val shooter = ImageCapture.Builder().setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY).build()
  private val thumbs = LruCache<String, android.graphics.Bitmap>(60)
  private lateinit var preview: PreviewView
  private lateinit var status: TextView
  private lateinit var session: File
  private var camera: Camera? = null
  private var busy = false
  private var auto = false
  private var torch = false
  @Volatile private var cancelled = false
  private var running = false

  private val root by lazy { File(getExternalFilesDir(null), "capture") }
  private fun photos() = session.listFiles { f -> f.extension == "jpg" }?.sortedBy { it.name } ?: emptyList()
  private fun say(s: String) = runOnUiThread { status.text = "${photos().size} photos · $s" }
  private fun job(block: () -> Unit) = worker.execute { try { block() } catch (e: Exception) { say("Error: ${e.message}") } }

  private val permission = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
    if (it) start() else say("Camera permission denied")
  }
  private val importer = registerForActivityResult(ActivityResultContracts.GetMultipleContents()) { uris: List<Uri> ->
    job {
      uris.forEachIndexed { i, u ->
        val target = File(session, "img_${System.currentTimeMillis()}_$i.jpg")
        contentResolver.openInputStream(u)?.use { input -> target.outputStream().use { input.copyTo(it) } }
      }
      say("imported ${uris.size}")
    }
  }

  private fun start() {
    val future = ProcessCameraProvider.getInstance(this)
    future.addListener({
      val view = Preview.Builder().build()
      view.setSurfaceProvider(preview.surfaceProvider)
      future.get().unbindAll()
      camera = future.get().bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, view, shooter)
    }, ContextCompat.getMainExecutor(this))
  }

  private fun shoot() {
    if (busy || camera == null) return
    busy = true
    val file = File(session, "img_${System.currentTimeMillis()}.jpg")
    shooter.takePicture(ImageCapture.OutputFileOptions.Builder(file).build(), worker,
      object : ImageCapture.OnImageSavedCallback {
        override fun onImageSaved(r: ImageCapture.OutputFileResults) {
          try {
            val list = photos()
            val previous = list.getOrNull(list.indexOf(file) - 1)?.let { Quality.of(it) }
            val w = Quality.of(file).warnings(previous)
            say(if (w.isEmpty()) "good photo" else "check: ${w.joinToString()}")
            if (w.isNotEmpty()) preview.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
          } catch (e: Exception) { say("Could not analyse: ${e.message}") }
          busy = false
        }
        override fun onError(e: ImageCaptureException) { busy = false; say("Capture failed: ${e.message}") }
      })
  }

  private val tick = object : Runnable {
    override fun run() { if (auto) { shoot(); handler.postDelayed(this, 2000) } }
  }

  private fun gallery() {
    var files = photos()
    if (files.isEmpty()) { say("nothing to show yet"); return }
    val grid = GridView(this).apply { numColumns = 3; setBackgroundColor(0xFF17181B.toInt()) }
    val adapter = object : BaseAdapter() {
      override fun getCount() = files.size
      override fun getItem(i: Int) = files[i]
      override fun getItemId(i: Int) = i.toLong()
      override fun getView(i: Int, old: View?, parent: ViewGroup): View {
        val image = old as? ImageView ?: ImageView(this@CaptureActivity).apply {
          scaleType = ImageView.ScaleType.CENTER_CROP
          layoutParams = AbsListView.LayoutParams(-1, parent.width / 3)
          setPadding(4, 4, 4, 4)
        }
        val f = files[i]
        image.tag = f.path; image.setImageBitmap(thumbs.get(f.path))
        if (thumbs.get(f.path) == null) job {
          val b = Quality.decode(f, 300); thumbs.put(f.path, b)
          runOnUiThread { if (image.tag == f.path) image.setImageBitmap(b) }
        }
        return image
      }
    }
    grid.adapter = adapter
    grid.setOnItemClickListener { _, _, i, _ ->
      val f = files[i]
      job {
        val q = Quality.of(f); val big = Quality.decode(f, 1200)
        runOnUiThread {
          val info = "Sharpness %.0f · brightness %.0f · clipped %.0f%%\n%s".format(q.sharp, q.mean, q.clipped * 100,
            q.warnings(null).joinToString().ifEmpty { "No warnings" })
          AlertDialog.Builder(this).setMessage(info)
            .setView(ImageView(this).apply { setImageBitmap(big); adjustViewBounds = true })
            .setPositiveButton("Close", null)
            .setNeutralButton("Identify") { _, _ -> job { say(identify(this, Quality.decode(f, 640))) } }
            .setNegativeButton("Delete") { _, _ ->
              f.delete(); File(f.path + ".txt").delete()
              files = photos(); adapter.notifyDataSetChanged(); say("photo deleted")
            }.show()
        }
      }
    }
    Dialog(this, android.R.style.Theme_Black_NoTitleBar_Fullscreen).apply { setContentView(grid) }.show()
  }

  private fun zip() = job {
    val list = photos()
    if (list.isEmpty()) { say("nothing to zip"); return@job }
    val values = ContentValues().apply { put(MediaStore.Downloads.DISPLAY_NAME, "${session.name}.zip") }
    val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return@job say("could not save")
    contentResolver.openOutputStream(uri)!!.use { out ->
      ZipOutputStream(out).use { z ->
        for (f in list) { z.putNextEntry(ZipEntry("images/${f.name}")); f.inputStream().use { it.copyTo(z) }; z.closeEntry() }
      }
    }
    say("saved to Downloads/${session.name}.zip")
  }

  /** focal length / long sensor side of the back camera; imported photos are assumed to match it. */
  private fun focalRatio(): Float {
    val manager = getSystemService(android.hardware.camera2.CameraManager::class.java)
    for (id in manager.cameraIdList) {
      val c = manager.getCameraCharacteristics(id)
      if (c.get(android.hardware.camera2.CameraCharacteristics.LENS_FACING) != 1) continue
      val f = c.get(android.hardware.camera2.CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull() ?: break
      val s = c.get(android.hardware.camera2.CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE) ?: break
      return f / maxOf(s.width, s.height)
    }
    return 0.8f
  }

  private val presets = listOf("Low memory" to (800 to 2000), "Balanced" to (1200 to 4000), "High quality" to (1600 to 7000))
  private fun preset(): Int {
    val info = android.app.ActivityManager.MemoryInfo()
    getSystemService(android.app.ActivityManager::class.java).getMemoryInfo(info)
    return getSharedPreferences("settings", MODE_PRIVATE).getInt("preset", if (info.totalMem < 4_500_000_000L) 0 else 1)
  }
  private fun nextPreset() {
    val next = (preset() + 1) % presets.size
    getSharedPreferences("settings", MODE_PRIVATE).edit().putInt("preset", next).apply()
    say("processing: ${presets[next].first}")
  }

  private val modelPicker = registerForActivityResult(ActivityResultContracts.GetContent()) { uri: Uri? ->
    if (uri != null) job {
      val text = contentResolver.openInputStream(uri)!!.bufferedReader().readText()
      val json = org.json.JSONObject(text)
      require(json.has("labels") && json.has("weights")) { "Not a classifier.json" }
      File(filesDir, "classifier.json").writeText(text); say("AI model imported")
    }
  }

  private fun reconstruct() {
    if (running) return
    val list = photos()
    if (list.size < 3) { say("take at least 3 overlapping photos"); return }
    running = true; cancelled = false
    job {
      try {
        val (side, count) = presets[preset()].second
        Sfm.reset(side, count)
        val ratio = focalRatio(); var placed = 0; var points = 0
        for ((i, f) in list.withIndex()) {
          if (cancelled) { say("reconstruction cancelled"); return@job }
          say("reconstructing ${i + 1}/${list.size} · placed $placed · $points points")
          val n = Sfm.add(f.path, ratio)
          if (n >= 0) { placed++; points = n }
        }
        say("refining cameras and points")
        val error = Sfm.refine()
        val dir = File(getExternalFilesDir(null), "projects").apply { mkdirs() }
        if (Sfm.save(File(dir, "${session.name}.ply").path)) {
          say("done: $placed/${list.size} photos, $points points, error %.2f px, %s".format(error, exportSurface())); runOnUiThread { showProjects() }
        } else say("failed: take sideways steps with more overlap on a textured subject")
      } finally { running = false }
    }
  }

  private fun exportSurface(): String {
    val temp = File(cacheDir, "mesh").apply { deleteRecursively(); mkdirs() }
    val faces = Sfm.surface(temp.path)
    if (faces == 0) return "no surface"
    val values = ContentValues().apply { put(MediaStore.Downloads.DISPLAY_NAME, "${session.name}_mesh.zip") }
    val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return "surface not saved"
    ZipOutputStream(contentResolver.openOutputStream(uri)!!).use { z ->
      for (f in temp.listFiles()!!) { z.putNextEntry(ZipEntry(f.name)); f.inputStream().use { it.copyTo(z) }; z.closeEntry() }
    }
    return "$faces-triangle surface in Downloads"
  }

  private fun newSession() { session = File(root, "session_${System.currentTimeMillis()}").apply { mkdirs() } }

  override fun onCreate(b: Bundle?) {
    super.onCreate(b)
    window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    val last = root.listFiles { f -> f.isDirectory }?.maxByOrNull { it.name }
    if (last != null) session = last else newSession()
    preview = PreviewView(this)
    status = TextView(this).apply { setPadding(24, 12, 24, 12) }
    val page = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
    page.addView(preview, LinearLayout.LayoutParams(-1, 0, 1f))
    page.addView(status)
    fun row(vararg buttons: Pair<String, () -> Unit>) {
      val r = LinearLayout(this)
      for ((t, f) in buttons) r.addView(Button(this).apply { text = t; setOnClickListener { f() } },
        LinearLayout.LayoutParams(0, -2, 1f))
      page.addView(r)
    }
    row("Capture" to { shoot() },
      "Auto 2s" to { auto = !auto; handler.removeCallbacks(tick); if (auto) tick.run() else say("auto off") },
      "Light" to { torch = !torch; camera?.cameraControl?.enableTorch(torch); Unit })
    row("Gallery" to { gallery() }, "Import" to { importer.launch("image/*") },
      "New session" to { newSession(); say("new session") }, "Zip" to { zip() })
    row("Reconstruct" to { reconstruct() }, "Cancel" to { cancelled = true }, "Projects" to { showProjects() })
    row("Quality preset" to { nextPreset() }, "AI model" to { modelPicker.launch("*/*") })
    setContentView(page)
    say("overlap each photo with the last one")
    permission.launch(Manifest.permission.CAMERA)
  }

  override fun onPause() { super.onPause(); auto = false; handler.removeCallbacks(tick) }
  override fun onDestroy() { super.onDestroy(); worker.shutdown() }
}
