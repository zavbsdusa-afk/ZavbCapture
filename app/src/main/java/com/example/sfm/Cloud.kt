package com.example.sfm
import kotlin.math.*

/** Point rows are x y z r g b. */
object Cloud {
  /** Reads ASCII PLY or OBJ vertices. */
  fun parse(lines: List<String>): List<FloatArray> {
    val end = lines.indexOfFirst { it.trim() == "end_header" }
    fun words(l: String) = l.trim().split(Regex("\\s+"))
    if (end < 0) return lines.filter { it.startsWith("v ") }.map { l ->
      val v = words(l).drop(1).map { it.toFloat() }
      FloatArray(6) { if (it < 3) v[it] else if (v.size >= 6) v[it] * 255 else 200f }
    }
    val header = lines.take(end)
    require(header.any { it.startsWith("format ascii") }) { "Only ASCII PLY is supported" }
    var vertex = false; var count = 0; val props = ArrayList<String>()
    for (l in header) {
      val w = words(l)
      if (w[0] == "element") { vertex = w[1] == "vertex"; if (vertex) count = w[2].toInt() }
      else if (w[0] == "property" && vertex) props.add(w.last())
    }
    val col = listOf("x", "y", "z", "red", "green", "blue").map { props.indexOf(it) }
    require(col.take(3).all { it >= 0 }) { "PLY has no x y z" }
    return lines.subList(end + 1, end + 1 + count).map { l ->
      val w = words(l)
      FloatArray(6) { if (col[it] >= 0) w[col[it]].toFloat() else 200f }
    }
  }

  fun ply(p: List<FloatArray>) = buildString {
    append("ply\nformat ascii 1.0\nelement vertex ${p.size}\n")
    for (n in listOf("x", "y", "z")) append("property float $n\n")
    for (n in listOf("red", "green", "blue")) append("property uchar $n\n")
    append("end_header\n")
    for (q in p) append("${q[0]} ${q[1]} ${q[2]} ${q[3].toInt()} ${q[4].toInt()} ${q[5].toInt()}\n")
  }

  fun obj(p: List<FloatArray>) = p.joinToString("\n") { "v ${it[0]} ${-it[1]} ${-it[2]} ${it[3] / 255} ${it[4] / 255} ${it[5] / 255}" }

  /** Drops points with fewer than [min] other points in the surrounding voxels. */
  fun denoise(p: List<FloatArray>, cell: Float, min: Int = 3): List<FloatArray> {
    fun key(q: FloatArray) = Triple(floor(q[0] / cell).toInt(), floor(q[1] / cell).toInt(), floor(q[2] / cell).toInt())
    val grid = p.groupingBy { key(it) }.eachCount()
    return p.filter { q ->
      val (a, b, c) = key(q); var n = -1
      for (x in -1..1) for (y in -1..1) for (z in -1..1) n += grid[Triple(a + x, b + y, c + z)] ?: 0
      n >= min
    }
  }
}
