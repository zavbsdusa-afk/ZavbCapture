package com.example.sfm
import android.app.AlertDialog
import android.app.Dialog
import android.widget.EditText
import android.widget.Toast
import androidx.activity.ComponentActivity
import java.io.File
import java.text.DateFormat
import java.util.Date

private fun points(f: File) = f.useLines { lines ->
  lines.take(5).firstOrNull { it.startsWith("element vertex") }?.substringAfterLast(' ') ?: "?"
}

/** Saved scans: open, rename, duplicate, export, delete. */
fun ComponentActivity.showProjects() {
  val dir = File(getExternalFilesDir(null), "projects")
  val files = dir.listFiles { f -> f.extension == "ply" }?.sortedByDescending { it.lastModified() } ?: emptyList()
  fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()
  if (files.isEmpty()) toast("No saved scans yet")
  val rows = files.map {
    "${it.nameWithoutExtension}\n${points(it)} points · ${DateFormat.getDateTimeInstance().format(Date(it.lastModified()))}"
  }
  AlertDialog.Builder(this).setTitle("Projects · ${files.sumOf { it.length() } / 1024} KB")
    .setItems(rows.toTypedArray()) { _, i -> actions(files[i]) }
    .setPositiveButton("Import PLY/OBJ") { _, _ -> importCloud() }.show()
}

private fun ComponentActivity.actions(file: File) {
  fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()
  AlertDialog.Builder(this).setTitle(file.nameWithoutExtension)
    .setItems(arrayOf("Open in 3D viewer", "Rename", "Duplicate", "Export GLB", "Delete", "Export OBJ", "Export PLY")) { _, i ->
      when (i) {
        0 -> Dialog(this, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
          .apply { setContentView(studio(context, file)) }.show()
        1 -> {
          val input = EditText(this).apply { setText(file.nameWithoutExtension) }
          AlertDialog.Builder(this).setTitle("Rename").setView(input).setPositiveButton("Save") { _, _ ->
            val name = input.text.toString().replace(Regex("[^\\p{L}\\p{N} _-]"), "").trim()
            val target = File(file.parentFile, "$name.ply")
            if (name.isEmpty() || target.exists() || !file.renameTo(target)) toast("Name is empty or already used")
            else showProjects()
          }.setNegativeButton("Cancel", null).show()
        }
        2 -> { file.copyTo(File(file.parentFile, "${file.nameWithoutExtension} copy ${System.currentTimeMillis()}.ply")); showProjects() }
        3 -> toast(try { exportGlb(this, file) } catch (e: Exception) { "Export failed: ${e.message}" })
        4 -> AlertDialog.Builder(this).setMessage("Delete this scan permanently?")
          .setPositiveButton("Delete") { _, _ -> file.delete(); showProjects() }
          .setNegativeButton("Cancel", null).show()
        5 -> toast(download(file, "obj") { Cloud.obj(it) })
        6 -> toast(download(file, "ply") { Cloud.ply(it) })
      }
    }.show()
}

private fun ComponentActivity.download(file: File, ext: String, write: (List<FloatArray>) -> String): String = try {
  val name = "${file.nameWithoutExtension}.$ext"
  val values = android.content.ContentValues().apply { put(android.provider.MediaStore.Downloads.DISPLAY_NAME, name) }
  val uri = contentResolver.insert(android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)!!
  contentResolver.openOutputStream(uri)!!.use { it.write(write(Cloud.parse(file.readLines())).toByteArray()) }
  "Saved Downloads/$name"
} catch (e: Exception) { "Export failed: ${e.message}" }

private fun ComponentActivity.importCloud() {
  activityResultRegistry.register("import-cloud", androidx.activity.result.contract.ActivityResultContracts.GetContent()) { uri ->
    if (uri == null) return@register
    try {
      val points = Cloud.parse(contentResolver.openInputStream(uri)!!.bufferedReader().readLines())
      require(points.isNotEmpty()) { "No vertices found" }
      val dir = File(getExternalFilesDir(null), "projects").apply { mkdirs() }
      File(dir, "import ${System.currentTimeMillis()}.ply").writeText(Cloud.ply(points))
      showProjects()
    } catch (e: Exception) { Toast.makeText(this, "Import failed: ${e.message}", Toast.LENGTH_LONG).show() }
  }.launch("*/*")
}
