package com.example.sfm
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import java.io.File

class Quality(val sharp: Double, val mean: Double, val clipped: Double, val hash: Long) {
  fun warnings(previous: Quality?) = buildList {
    if (sharp < 60) add("blurry or plain")
    if (mean < 55) add("too dark") else if (mean > 200) add("too bright")
    if (clipped > 0.25) add("clipped highlights/shadows")
    if (previous != null && java.lang.Long.bitCount(hash xor previous.hash) <= 4) add("very similar to previous")
  }

  companion object {
    fun decode(file: File, max: Int): Bitmap = ImageDecoder.decodeBitmap(ImageDecoder.createSource(file)) { d, i, _ ->
      d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
      val big = maxOf(i.size.width, i.size.height)
      if (big > max) d.setTargetSize(i.size.width * max / big, i.size.height * max / big)
    }

    /** Measured once per photo and cached next to it. */
    fun of(file: File): Quality {
      val cache = File(file.path + ".txt")
      if (cache.exists()) cache.readText().split(',').let {
        return Quality(it[0].toDouble(), it[1].toDouble(), it[2].toDouble(), it[3].toLong())
      }
      val bmp = decode(file, 512); val w = bmp.width; val h = bmp.height
      val px = IntArray(w * h); bmp.getPixels(px, 0, w, 0, 0, w, h)
      val g = IntArray(px.size) { val c = px[it]; ((c shr 16 and 255) * 30 + (c shr 8 and 255) * 59 + (c and 255) * 11) / 100 }
      var sum = 0.0; var sq = 0.0; var n = 0
      for (y in 1 until h - 1) for (x in 1 until w - 1) {
        val i = y * w + x
        val l = (4 * g[i] - g[i - 1] - g[i + 1] - g[i - w] - g[i + w]).toDouble()
        sum += l; sq += l * l; n++
      }
      val small = IntArray(64) { g[(it / 8 * h / 8 + h / 16) * w + it % 8 * w / 8 + w / 16] }
      val avg = small.average()
      var hash = 0L
      for (i in 0 until 64) if (small[i] > avg) hash = hash or (1L shl i)
      val q = Quality(sq / n - (sum / n) * (sum / n), g.average(), g.count { it < 6 || it > 249 }.toDouble() / g.size, hash)
      cache.writeText("${q.sharp},${q.mean},${q.clipped},${q.hash}")
      return q
    }
  }
}
