package com.example.sfm
import android.Manifest
import android.app.DownloadManager
import android.content.Intent
import android.graphics.*
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.webkit.*
import androidx.activity.ComponentActivity
import androidx.activity.compose.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.*
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import org.json.JSONArray
import org.json.JSONObject
import java.io.*
import java.net.*
import java.util.concurrent.Executors
import kotlin.concurrent.thread

private fun call(url: String, jpeg: ByteArray? = null): JSONObject {
  val c = URL(url).openConnection() as HttpURLConnection
  c.connectTimeout = 8000; c.readTimeout = 60000
  if (jpeg != null) {
    c.requestMethod = "POST"; c.doOutput = true
    c.setRequestProperty("Content-Type", "multipart/form-data; boundary=XX")
    c.outputStream.use {
      it.write("--XX\r\nContent-Disposition: form-data; name=\"file\"; filename=\"a.jpg\"\r\nContent-Type: image/jpeg\r\n\r\n".toByteArray())
      it.write(jpeg); it.write("\r\n--XX--\r\n".toByteArray())
    }
  }
  if (c.responseCode != 200) throw IOException("Server error ${c.responseCode}")
  return JSONObject(c.inputStream.bufferedReader().readText())
}
private fun Bitmap.jpeg() = ByteArrayOutputStream().also { compress(Bitmap.CompressFormat.JPEG, 90, it) }.toByteArray()

class ShapeActivity : ComponentActivity() {
  override fun onCreate(b: Bundle?) {
    super.onCreate(b)
    setContent { MaterialTheme(colorScheme = darkColorScheme(primary = Color(0xFFFF9F43))) {
      Surface(Modifier.fillMaxSize(), color = Color(0xFF17181B)) { App() }
    } }
  }

  @Composable private fun App() {
    val prefs = remember { getSharedPreferences("s2m", MODE_PRIVATE) }
    var server by remember { mutableStateOf(prefs.getString("url", "http://192.168.1.10:8000")!!) }
    var screen by remember { mutableStateOf("home") }
    var photo by remember { mutableStateOf<Bitmap?>(null) }
    var status by remember { mutableStateOf("") }
    var job by remember { mutableStateOf("") }
    val base = server.trim().trimEnd('/')

    fun load(uri: Uri) {
      try {
        photo = ImageDecoder.decodeBitmap(ImageDecoder.createSource(contentResolver, uri)) { d, info, _ ->
          d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
          val big = maxOf(info.size.width, info.size.height)
          if (big > 1536) d.setTargetSize(info.size.width * 1536 / big, info.size.height * 1536 / big)
        }
        status = ""; screen = "import"
      } catch (e: Exception) { status = "Could not open image: ${e.message}" }
    }
    val shot = remember { FileProvider.getUriForFile(this, "com.example.sfm.files", File(cacheDir, "shot.jpg")) }
    val gallery = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { it?.let(::load) }
    val camera = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { if (it) load(shot) }
    var next by remember { mutableStateOf("camera") }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
      if (!it) status = "Camera permission denied" else if (next == "live") screen = "live" else camera.launch(shot)
    }

    fun generate(bmp: Bitmap) {
      screen = "processing"; status = "Uploading"
      thread {
        try {
          val id = call("$base/jobs", bmp.jpeg()).getString("id")
          while (true) {
            val s = call("$base/jobs/$id")
            status = s.getString("stage")
            if (s.getString("state") == "done") { job = id; screen = "editor"; break }
            if (s.getString("state") == "error") break
            Thread.sleep(1500)
          }
        } catch (e: Exception) { status = "Failed: ${e.message}" }
      }
    }

    BackHandler(screen != "home") { screen = "home"; status = "" }
    when (screen) {
      "live" -> Live(base)
      "editor" -> Editor("$base/viewer/$job")
      else -> Column(Modifier.fillMaxSize().padding(24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("Shape2Mesh AI", style = MaterialTheme.typography.headlineMedium)
        if (screen == "home") {
          OutlinedTextField(server, { server = it; prefs.edit().putString("url", it).apply() },
            label = { Text("Backend address") }, modifier = Modifier.fillMaxWidth())
          Button({ gallery.launch("image/*") }, Modifier.fillMaxWidth()) { Text("Import from gallery") }
          Button({ next = "camera"; permission.launch(Manifest.permission.CAMERA) }, Modifier.fillMaxWidth()) { Text("Take photo") }
          Button({ next = "live"; permission.launch(Manifest.permission.CAMERA) }, Modifier.fillMaxWidth()) { Text("Live video detection") }
          OutlinedButton({ startActivity(Intent(this@ShapeActivity, MainActivity::class.java)) }, Modifier.fillMaxWidth()) { Text("3D scanner") }
          OutlinedButton({ startActivity(Intent(this@ShapeActivity, CaptureActivity::class.java)) }, Modifier.fillMaxWidth()) { Text("Photo capture") }
        } else photo?.let { p ->
          Image(p.asImageBitmap(), "Selected photo", Modifier.fillMaxWidth().weight(1f))
          if (screen == "import") Button({ generate(p) }, Modifier.fillMaxWidth()) { Text("Generate 3D model") }
          else {
            if (!status.startsWith("Failed")) LinearProgressIndicator(Modifier.fillMaxWidth())
            else Button({ generate(p) }) { Text("Retry") }
          }
        }
        Text(status)
      }
    }
  }

  @Composable private fun Live(base: String) {
    var boxes by remember { mutableStateOf(JSONArray()) }
    var note by remember { mutableStateOf("Connecting") }
    val view = remember { PreviewView(this).apply { scaleType = PreviewView.ScaleType.FIT_CENTER } }
    DisposableEffect(Unit) {
      val worker = Executors.newSingleThreadExecutor()
      val future = ProcessCameraProvider.getInstance(this@ShapeActivity)
      var alive = true
      future.addListener({
        if (alive) {
          val preview = Preview.Builder().setTargetAspectRatio(AspectRatio.RATIO_4_3).build()
          preview.setSurfaceProvider(view.surfaceProvider)
          val analysis = ImageAnalysis.Builder().setTargetAspectRatio(AspectRatio.RATIO_4_3)
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST).build()
          analysis.setAnalyzer(worker) { img -> img.use {
            try {
              val raw = it.toBitmap()
              val turn = Matrix().apply { postRotate(it.imageInfo.rotationDegrees.toFloat()) }
              val upright = Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, turn, true)
              boxes = call("$base/detect", upright.jpeg()).getJSONArray("objects")
              note = "${boxes.length()} objects"
            } catch (e: Exception) { note = "Error: ${e.message}"; boxes = JSONArray(); Thread.sleep(1000) }
          } }
          future.get().unbindAll()
          future.get().bindToLifecycle(this@ShapeActivity, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis)
        }
      }, ContextCompat.getMainExecutor(this@ShapeActivity))
      onDispose { alive = false; if (future.isDone) future.get().unbindAll(); worker.shutdown() }
    }
    Column {
      Box(Modifier.fillMaxWidth().aspectRatio(3f / 4f)) {
        AndroidView({ view }, Modifier.fillMaxSize())
        Canvas(Modifier.fillMaxSize()) {
          val paint = Paint().apply { color = android.graphics.Color.CYAN; textSize = 40f }
          for (i in 0 until boxes.length()) {
            val o = boxes.getJSONObject(i); val x = o.getJSONArray("box")
            val l = x.getDouble(0).toFloat() * size.width; val t = x.getDouble(1).toFloat() * size.height
            drawRect(Color.Cyan, Offset(l, t), Size(x.getDouble(2).toFloat() * size.width - l,
              x.getDouble(3).toFloat() * size.height - t), style = Stroke(4f))
            drawContext.canvas.nativeCanvas.drawText(o.getString("label"), l, t - 8, paint)
          }
        }
      }
      Text(note, Modifier.padding(16.dp))
    }
  }

  @Composable private fun Editor(url: String) {
    AndroidView({ ctx -> WebView(ctx).apply {
      settings.javaScriptEnabled = true
      webViewClient = WebViewClient()
      setDownloadListener { link, _, disposition, mime, _ ->
        val name = URLUtil.guessFileName(link, disposition, mime)
        getSystemService(DownloadManager::class.java).enqueue(DownloadManager.Request(Uri.parse(link))
          .setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, name)
          .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED))
      }
      loadUrl(url)
    } }, Modifier.fillMaxSize())
  }
}
