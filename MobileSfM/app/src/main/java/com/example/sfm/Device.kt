package com.example.sfm
import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.os.PowerManager

/** Picks a starting profile, then adapts to measured frame time and heat. */
class Device(private val ctx: Context) {
  private val cores = Runtime.getRuntime().availableProcessors()
  private val ramGb = ActivityManager.MemoryInfo().also {
    (ctx.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager).getMemoryInfo(it)
  }.totalMem / 1e9
  val width = if (cores >= 8 && ramGb > 5.5) 1280 else if (ramGb > 3) 960 else 640
  val threads = (cores / 2).coerceIn(2, 4)
  private val ceiling = width * 3 / 2
  var features = width; private set
  var hot = false; private set

  fun update(ms: Long) {
    hot = Build.VERSION.SDK_INT >= 29 &&
      (ctx.getSystemService(Context.POWER_SERVICE) as PowerManager).currentThermalStatus >= 2
    features = when {
      hot || ms > 45 -> features * 9 / 10
      ms < 25 -> features * 21 / 20
      else -> features
    }.coerceIn(300, ceiling)
  }
}
