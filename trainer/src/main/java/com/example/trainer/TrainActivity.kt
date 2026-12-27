package com.example.trainer
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Bundle
import android.util.Base64
import android.widget.*
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.vision.imageembedder.ImageEmbedder
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors
import kotlin.math.exp

class Sample(val label: String, val x: FloatArray)

/** New classifier layer on top of frozen MobileNetV3 features (transfer learning). */
class Head(val labels: List<String>, data: List<Sample>) {
  private val dim = data[0].x.size
  val w = Array(labels.size) { FloatArray(dim + 1) }
  init {
    repeat(150) {
      for (s in data.shuffled()) {
        val p = probs(s.x)
        for (c in labels.indices) {
          val g = 0.5f * ((if (labels[c] == s.label) 1f else 0f) - p[c])
          for (i in 0 until dim) w[c][i] += g * s.x[i] - 0.0002f * w[c][i]
          w[c][dim] += g
        }
      }
    }
  }
  fun probs(x: FloatArray): FloatArray {
    val z = FloatArray(labels.size) { c -> var s = w[c][dim]; for (i in 0 until dim) s += w[c][i] * x[i]; s }
    val m = z.maxOrNull()!!
    val e = FloatArray(z.size) { exp(z[it] - m) }; val t = e.sum()
    return FloatArray(z.size) { e[it] / t }
  }
  fun best(x: FloatArray) = probs(x).let { p -> p.indices.maxByOrNull { p[it] }!!.let { labels[it] to p[it] } }
}

class TrainActivity : ComponentActivity() {
  private val worker = Executors.newSingleThreadExecutor()
  private val samples = ArrayList<Sample>()
  private var head: Head? = null
  private var testing = false
  private lateinit var status: TextView
  private lateinit var name: EditText
  private val data by lazy { File(filesDir, "samples.json") }
  private val embedder by lazy {
    ImageEmbedder.createFromOptions(this, ImageEmbedder.ImageEmbedderOptions.builder()
      .setBaseOptions(BaseOptions.builder().setModelAssetPath("mobilenet_v3_small.tflite").build())
      .setL2Normalize(true).build())
  }
  private val gallery = registerForActivityResult(ActivityResultContracts.GetMultipleContents()) { uris -> use(uris.map { load(it) }) }
  private val camera = registerForActivityResult(ActivityResultContracts.TakePicturePreview()) { b -> if (b != null) use(listOf({ b })) }

  private fun load(u: Uri): () -> Bitmap = {
    ImageDecoder.decodeBitmap(ImageDecoder.createSource(contentResolver, u)) { d, i, _ ->
      d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
      val big = maxOf(i.size.width, i.size.height)
      if (big > 640) d.setTargetSize(i.size.width * 640 / big, i.size.height * 640 / big)
    }
  }

  private fun say(s: String) = runOnUiThread { status.text = s }
  private fun job(block: () -> Unit) = worker.execute { try { block() } catch (e: Exception) { say("Error: ${e.message}") } }
  private fun counts() = samples.groupingBy { it.label }.eachCount().entries.joinToString("\n") { "${it.key}: ${it.value} photos" }

  private fun use(photos: List<() -> Bitmap>) {
    val label = name.text.toString().trim()
    val test = testing
    job {
      for (photo in photos) {
        val bmp = photo().copy(Bitmap.Config.ARGB_8888, false)
        val x = embedder.embed(BitmapImageBuilder(bmp).build()).embeddingResult().embeddings()[0].floatEmbedding()
        if (test) {
          val (l, p) = head!!.best(x); say("Looks like: $l (${(p * 100).toInt()}%)")
        } else samples.add(Sample(label, x))
      }
      if (!test) { head = null; save(); say(counts()) }
    }
  }

  private fun save() = data.writeText(JSONArray(samples.map { s ->
    JSONObject().put("l", s.label).put("x", JSONArray(s.x.map { it.toDouble() })) }).toString())

  private fun train() = job {
    val labels = samples.map { it.label }.distinct()
    if (labels.size < 2) { say("Add at least two classes"); return@job }
    say("Training…")
    // every 5th photo of each class is held out for evaluation
    val held = samples.groupBy { it.label }.values.flatMap { g -> g.filterIndexed { i, _ -> i % 5 == 4 } }
    val kept = samples.filter { it !in held }
    var score = "Add at least 5 photos per class to measure accuracy"
    if (held.isNotEmpty()) {
      val trial = Head(labels, kept)
      val m = Array(labels.size) { IntArray(labels.size) }
      for (x in held) m[labels.indexOf(x.label)][labels.indexOf(trial.best(x.x).first)]++
      val right = labels.indices.sumOf { m[it][it] }
      score = "Accuracy $right/${held.size} on held-out photos\n\nConfusion matrix (row = true, column = guess)\n" +
        labels.indices.joinToString("\n") { r -> "${labels[r]}: ${m[r].joinToString("  ")}" } + "\n\n" +
        labels.indices.joinToString("\n") { c ->
          val predicted = m.sumOf { it[c] }; val actual = m[c].sum()
          fun pct(n: Int, d: Int) = if (d == 0) "n/a" else "${n * 100 / d}%"
          "${labels[c]}: precision ${pct(m[c][c], predicted)}, recall ${pct(m[c][c], actual)}"
        }
    }
    head = Head(labels, samples)
    say("Trained\n$score")
  }

  private fun modelJson(h: Head) = JSONObject().put("backbone", "mobilenet_v3_small").put("labels", JSONArray(h.labels))
    .put("weights", JSONArray(h.w.map { r -> JSONArray(r.map { it.toDouble() }) })).toString()

  private fun saveModel() = job {
    val h = head ?: return@job say("Train first")
    val values = android.content.ContentValues().apply { put(android.provider.MediaStore.Downloads.DISPLAY_NAME, "classifier.json") }
    val uri = contentResolver.insert(android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)!!
    contentResolver.openOutputStream(uri)!!.use { it.write(modelJson(h).toByteArray()) }
    say("Saved to Downloads")
  }

  private fun push(repo: String, token: String) = job {
    val h = head ?: return@job say("Train first")
    val model = modelJson(h)
    fun open(method: String) = (URL("https://api.github.com/repos/$repo/contents/models/classifier.json")
      .openConnection() as HttpURLConnection).apply {
      requestMethod = method; connectTimeout = 8000; readTimeout = 30000
      setRequestProperty("Authorization", "Bearer $token")
    }
    val get = open("GET")
    val body = JSONObject().put("message", "Update classifier")
      .put("content", Base64.encodeToString(model.toByteArray(), Base64.NO_WRAP))
    if (get.responseCode == 200) body.put("sha", JSONObject(get.inputStream.bufferedReader().readText()).getString("sha"))
    val put = open("PUT"); put.doOutput = true
    put.outputStream.use { it.write(body.toString().toByteArray()) }
    say(if (put.responseCode in 200..201) "Pushed to $repo" else "GitHub error ${put.responseCode}")
  }

  override fun onCreate(b: Bundle?) {
    super.onCreate(b)
    val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(32, 64, 32, 32) }
    fun field(h: String) = EditText(this).apply { hint = h; root.addView(this) }
    fun button(t: String, f: () -> Unit) = root.addView(Button(this).apply { text = t; setOnClickListener { f() } })
    name = field("Class name, e.g. bottle")
    fun named(f: () -> Unit) { testing = false; if (name.text.isBlank()) say("Type a class name first") else f() }
    button("Add photos from gallery") { named { gallery.launch("image/*") } }
    button("Take photo") { named { camera.launch(null) } }
    button("Train") { train() }
    button("Test a photo") { if (head == null) say("Train first") else { testing = true; gallery.launch("image/*") } }
    val repo = field("GitHub user/repo")
    val token = field("GitHub token").apply { inputType = 129 }
    button("Save model to Downloads") { saveModel() }
    button("Push model to GitHub") { push(repo.text.toString().trim(), token.text.toString().trim()) }
    button("Delete this class") { val l = name.text.toString().trim(); job { samples.removeAll { it.label == l }; head = null; save(); say(counts()) } }
    status = TextView(this).apply { textSize = 18f; root.addView(this) }
    setContentView(ScrollView(this).apply { addView(root) })
    job {
      if (data.exists()) {
        val a = JSONArray(data.readText())
        for (i in 0 until a.length()) a.getJSONObject(i).let { o ->
          val x = o.getJSONArray("x"); samples.add(Sample(o.getString("l"), FloatArray(x.length()) { x.getDouble(it).toFloat() }))
        }
        say(counts())
      }
    }
  }
}
