package com.example.sfm
import android.content.ContentValues
import android.content.Context
import android.provider.MediaStore
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.*

/** Softmax classifier trained on the phone from patches the user taps. */
class Trainer(private val file: File) {
  private val samples = ArrayList<Pair<String, FloatArray>>()
  private var labels = listOf<String>()
  private var weights = arrayOf<FloatArray>()

  init {
    if (file.exists()) {
      val j = JSONObject(file.readText())
      fun floats(a: JSONArray) = FloatArray(a.length()) { a.getDouble(it).toFloat() }
      val l = j.getJSONArray("labels"); labels = List(l.length()) { l.getString(it) }
      val w = j.getJSONArray("weights"); weights = Array(w.length()) { floats(w.getJSONArray(it)) }
      val s = j.getJSONArray("samples")
      for (i in 0 until s.length()) s.getJSONObject(i).let { samples.add(it.getString("l") to floats(it.getJSONArray("x"))) }
    }
  }

  /** Edge-direction histograms (4x4 cells, 8 bins) plus a brightness histogram. */
  fun features(b: ByteBuffer, stride: Int, w: Int, h: Int, nx: Float, ny: Float): FloatArray {
    val size = w / 5
    val x0 = (nx * w).toInt() - size / 2; val y0 = (ny * h).toInt() - size / 2
    fun px(i: Int, j: Int) = b.get((y0 + j * size / 64).coerceIn(0, h - 1) * stride +
      (x0 + i * size / 64).coerceIn(0, w - 1)).toInt() and 255
    val f = FloatArray(144)
    for (j in 0 until 64) for (i in 0 until 64) {
      val gx = (px(i + 1, j) - px(i - 1, j)).toFloat(); val gy = (px(i, j + 1) - px(i, j - 1)).toFloat()
      val bin = (((atan2(gy, gx) + PI) / (2 * PI) * 8).toInt()) % 8
      f[(j / 16 * 4 + i / 16) * 8 + bin] += hypot(gx, gy) / 4000f
      f[128 + px(i, j) / 16] += 1f / 1024
    }
    return f
  }

  private fun probs(x: FloatArray): FloatArray {
    val z = FloatArray(weights.size) { c -> var s = weights[c][144]; for (i in 0 until 144) s += weights[c][i] * x[i]; s }
    val m = z.maxOrNull() ?: 0f
    val e = FloatArray(z.size) { exp(z[it] - m) }; val t = e.sum()
    return FloatArray(e.size) { e[it] / t }
  }

  fun add(label: String, x: FloatArray): String {
    samples.add(label to x)
    labels = samples.map { it.first }.distinct()
    weights = Array(labels.size) { FloatArray(145) }
    repeat(300) {
      for ((l, v) in samples.shuffled()) {
        val p = probs(v)
        for (c in labels.indices) {
          val g = 0.3f * ((if (labels[c] == l) 1f else 0f) - p[c])
          for (i in 0 until 144) weights[c][i] += g * v[i] - 0.0005f * weights[c][i]
          weights[c][144] += g
        }
      }
    }
    file.writeText(json(true))
    return "${samples.size} examples, ${labels.size} classes" + if (labels.size < 2) " (teach a second one)" else ""
  }

  fun predict(x: FloatArray): String {
    if (labels.size < 2) return ""
    val p = probs(x); val c = p.indices.maxByOrNull { p[it] }!!
    return "${labels[c]} ${(p[c] * 100).toInt()}%"
  }

  fun json(withSamples: Boolean): String {
    val j = JSONObject().put("labels", JSONArray(labels))
      .put("weights", JSONArray(weights.map { w -> JSONArray(w.map { it.toDouble() }) }))
    if (withSamples) j.put("samples", JSONArray(samples.map { s ->
      JSONObject().put("l", s.first).put("x", JSONArray(s.second.map { it.toDouble() })) }))
    return j.toString()
  }
}

fun pushToGitHub(repo: String, token: String, text: String): String {
  fun open(method: String) = (URL("https://api.github.com/repos/$repo/contents/models/model.json")
    .openConnection() as HttpURLConnection).apply {
    requestMethod = method; connectTimeout = 8000; readTimeout = 20000
    setRequestProperty("Authorization", "Bearer $token"); setRequestProperty("Accept", "application/vnd.github+json")
  }
  val get = open("GET")
  val body = JSONObject().put("message", "Update trained model")
    .put("content", Base64.encodeToString(text.toByteArray(), Base64.NO_WRAP))
  if (get.responseCode == 200) body.put("sha", JSONObject(get.inputStream.bufferedReader().readText()).getString("sha"))
  val put = open("PUT"); put.doOutput = true
  put.outputStream.use { it.write(body.toString().toByteArray()) }
  return if (put.responseCode in 200..201) "Model pushed to $repo" else "GitHub error ${put.responseCode}"
}

/** Writes the saved point cloud as a GLB (POINTS) file into Downloads. */
fun exportGlb(ctx: Context, ply: File): String {
  val pts = ply.readLines().dropWhile { it != "end_header" }.drop(1).map { l -> l.split(' ').map { it.toFloat() } }
  if (pts.isEmpty()) return "No map points yet"
  val bin = ByteBuffer.allocate(pts.size * 24).order(ByteOrder.LITTLE_ENDIAN)
  val xyz = pts.map { floatArrayOf(it[0], -it[1], -it[2]) }
  xyz.forEach { p -> p.forEach { bin.putFloat(it) } }
  pts.forEach { p -> for (k in 3..5) bin.putFloat(p[k] / 255f) }
  val lo = List(3) { a -> xyz.minOf { it[a] } }; val hi = List(3) { a -> xyz.maxOf { it[a] } }
  val n = pts.size; val half = n * 12
  var json = """{"asset":{"version":"2.0"},"scene":0,"scenes":[{"nodes":[0]}],"nodes":[{"mesh":0}],
"meshes":[{"primitives":[{"attributes":{"POSITION":0,"COLOR_0":1},"mode":0}]}],
"accessors":[{"bufferView":0,"componentType":5126,"count":$n,"type":"VEC3","min":$lo,"max":$hi},
{"bufferView":1,"componentType":5126,"count":$n,"type":"VEC3"}],
"bufferViews":[{"buffer":0,"byteLength":$half},{"buffer":0,"byteOffset":$half,"byteLength":$half}],
"buffers":[{"byteLength":${n * 24}}]}"""
  while (json.length % 4 != 0) json += " "
  val total = 12 + 8 + json.length + 8 + bin.capacity()
  val out = ByteBuffer.allocate(total).order(ByteOrder.LITTLE_ENDIAN)
  out.putInt(0x46546C67).putInt(2).putInt(total).putInt(json.length).putInt(0x4E4F534A).put(json.toByteArray())
  out.putInt(bin.capacity()).putInt(0x004E4942).put(bin.array())
  val name = "map_${System.currentTimeMillis()}.glb"
  val uri = ctx.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI,
    ContentValues().apply { put(MediaStore.Downloads.DISPLAY_NAME, name) }) ?: return "Could not save"
  ctx.contentResolver.openOutputStream(uri)?.use { it.write(out.array()) } ?: return "Could not save"
  return "Saved Downloads/$name"
}
