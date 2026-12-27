package com.example.sfm
import android.content.Context
import android.graphics.Bitmap
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.vision.imageembedder.ImageEmbedder
import org.json.JSONObject
import java.io.File
import kotlin.math.exp

/** Runs a classifier.json made by AI Trainer on a photo. */
fun identify(ctx: Context, photo: Bitmap): String {
  val file = File(ctx.filesDir, "classifier.json")
  if (!file.exists()) return "Import classifier.json first (AI model button)"
  val model = JSONObject(file.readText())
  val labels = model.getJSONArray("labels"); val weights = model.getJSONArray("weights")
  val options = ImageEmbedder.ImageEmbedderOptions.builder()
    .setBaseOptions(BaseOptions.builder().setModelAssetPath("mobilenet_v3_small.tflite").build())
    .setL2Normalize(true).build()
  val x = ImageEmbedder.createFromOptions(ctx, options).use {
    it.embed(BitmapImageBuilder(photo.copy(Bitmap.Config.ARGB_8888, false)).build())
      .embeddingResult().embeddings()[0].floatEmbedding()
  }
  val z = DoubleArray(labels.length()) { c ->
    val w = weights.getJSONArray(c)
    require(w.length() == x.size + 1) { "Model does not match this backbone" }
    var s = w.getDouble(x.size); for (i in x.indices) s += w.getDouble(i) * x[i]; s
  }
  val best = z.indices.maxByOrNull { z[it] }!!
  val p = 1 / z.sumOf { exp(it - z[best]) }
  return "${labels.getString(best)} (${(p * 100).toInt()}%)"
}
