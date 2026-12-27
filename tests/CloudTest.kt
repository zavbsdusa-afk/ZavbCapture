import com.example.sfm.Cloud
fun main() {
  val pts = listOf(floatArrayOf(0f,0f,0f,10f,20f,30f), floatArrayOf(0.1f,0f,0f,1f,2f,3f),
    floatArrayOf(0f,0.1f,0f,1f,2f,3f), floatArrayOf(0f,0f,0.1f,1f,2f,3f), floatArrayOf(9f,9f,9f,1f,2f,3f))
  val back = Cloud.parse(Cloud.ply(pts).lines())
  check(back.size == 5 && back[0].contentEquals(pts[0])) { "PLY round trip" }
  check(Cloud.denoise(pts, 0.5f).size == 4) { "outlier not removed" }
  val obj = Cloud.parse(Cloud.obj(pts).lines())
  check(obj.size == 5 && obj[4][0] == 9f) { "OBJ parse" }
  println("Cloud tests passed")
}
