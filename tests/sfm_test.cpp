#include "sfm_core.hpp"
#include <cstdio>
using namespace cv;
static Mat texture(int w, int h, int seed) {
  RNG r(seed); Mat m(h, w, CV_8UC3, Scalar(120,120,120));
  for (int i = 0; i < 2500; i++) circle(m, Point(r.uniform(0,w), r.uniform(0,h)), r.uniform(2,12), Scalar(r.uniform(0,255), r.uniform(0,255), r.uniform(0,255)), -1);
  return m;
}
int main() {
  Mat bg = texture(1600, 900, 1), fg = texture(500, 450, 2); sfm::Model M; int placed = 0;
  for (int k = 0; k < 5; k++) { // camera steps sideways 0.25; planes at depth 6 and 4, f = 960
    Mat img = bg(Rect(200 + 40 * k, 0, 1200, 900)).clone();
    fg.copyTo(img(Rect(450 - 60 * k, 220, 500, 450)));
    placed += sfm::add(M, sfm::extract(img, 0.8));
  }
  double before = sfm::refine(M, 0), after = sfm::refine(M);
  int faces = sfm::saveSurface(M, "/tmp");
  printf("rms %.3f -> %.3f px, surface triangles %d\n", before, after, faces);
  if (after > before + 0.01 || faces < 500) return 1;
  std::vector<float> z; for (auto& p : M.pts) z.push_back(p.z);
  std::sort(z.begin(), z.end());
  float nearZ = z.empty() ? 0 : z[z.size()/10], farZ = z.empty() ? 0 : z[z.size()*9/10];
  printf("placed %d/5, points %zu, depth ratio %.3f (expected 1.5)\n", placed, M.pts.size(), farZ / nearZ);
  return !(placed == 5 && M.pts.size() > 200 && std::abs(farZ / nearZ - 1.5) < 0.1);
}
