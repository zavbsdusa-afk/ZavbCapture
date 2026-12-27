#pragma once
#include <opencv2/opencv.hpp>
#include <fstream>
#include <set>

namespace sfm {
using namespace cv;
struct View { std::vector<KeyPoint> kp; Mat desc; Matx33d K; Matx34d P; std::vector<int> id; Mat colors, tex; };
struct Model { std::vector<View> views; std::vector<Point3f> pts; std::vector<Vec3b> rgb; };

inline View extract(const Mat& bgr, double focalRatio, int maxSide = 1200, int features = 4000) {
  Mat img = bgr, gray; double s = (double)maxSide / std::max(bgr.cols, bgr.rows);
  if (s < 1) resize(bgr, img, Size(), s, s, INTER_AREA);
  cvtColor(img, gray, COLOR_BGR2GRAY);
  View v; v.tex = img; SIFT::create(features)->detectAndCompute(gray, noArray(), v.kp, v.desc);
  double f = focalRatio * std::max(img.cols, img.rows);
  v.K = Matx33d(f, 0, img.cols / 2.0, 0, f, img.rows / 2.0, 0, 0, 1);
  v.id.assign(v.kp.size(), -1);
  v.colors = Mat((int)v.kp.size(), 1, CV_8UC3);
  for (size_t i = 0; i < v.kp.size(); i++) v.colors.at<Vec3b>((int)i) = img.at<Vec3b>(Point(v.kp[i].pt));
  return v;
}

// ratio test, each train feature used once
inline std::vector<DMatch> match(const View& q, const View& t) {
  std::vector<std::vector<DMatch>> knn; std::vector<DMatch> out; std::set<int> used;
  if (q.desc.rows < 2 || t.desc.rows < 2) return out;
  BFMatcher(NORM_L2).knnMatch(q.desc, t.desc, knn, 2);
  for (auto& m : knn) if (m.size() == 2 && m[0].distance < 0.75f * m[1].distance && used.insert(m[0].trainIdx).second) out.push_back(m[0]);
  return out;
}

inline int triangulate(Model& M, View& a, View& b, const std::vector<DMatch>& ms) {
  int added = 0;
  for (auto& m : ms) {
    int &ib = b.id[m.queryIdx], &ia = a.id[m.trainIdx];
    Point2f pa = a.kp[m.trainIdx].pt, pb = b.kp[m.queryIdx].pt;
    if (ia >= 0 || ib >= 0) continue;
    Mat X; triangulatePoints(Mat(a.K * a.P), Mat(b.K * b.P), std::vector<Point2f>{pa}, std::vector<Point2f>{pb}, X);
    X.convertTo(X, CV_64F); double w = X.at<double>(3); if (std::abs(w) < 1e-9) continue;
    Vec3d p(X.at<double>(0) / w, X.at<double>(1) / w, X.at<double>(2) / w);
    auto ok = [&](const View& v, Point2f o) {
      Vec3d c = v.K * (v.P * Vec4d(p[0], p[1], p[2], 1));
      return c[2] > 0 && norm(Point2d(c[0] / c[2], c[1] / c[2]) - Point2d(o)) < 3.0;
    };
    auto centre = [](const View& v) { Vec3d t(v.P(0,3), v.P(1,3), v.P(2,3)); Matx31d c = v.P.get_minor<3,3>(0,0).t() * t; return Vec3d(-c(0), -c(1), -c(2)); };
    Vec3d ra = p - centre(a), rb = p - centre(b);
    if (ra.dot(rb) / (norm(ra) * norm(rb)) > 0.99985 || !ok(a, pa) || !ok(b, pb)) continue;
    ia = ib = (int)M.pts.size(); added++;
    M.pts.emplace_back((float)p[0], (float)p[1], (float)p[2]); M.rgb.push_back(b.colors.at<Vec3b>(m.queryIdx));
  }
  return added;
}

// Returns true if the photo was placed in the model.
inline bool add(Model& M, View v) {
  if (v.kp.size() < 50) return false;
  if (!M.views.empty()) v.tex.release(); // only the first view textures the surface
  if (M.views.empty()) { v.P = Matx34d::eye(); M.views.push_back(v); return true; }
  if (M.views.size() == 1) {
    View& a = M.views[0]; auto ms = match(v, a);
    if (ms.size() < 60) return false;
    std::vector<Point2f> pa, pb; for (auto& m : ms) { pa.push_back(a.kp[m.trainIdx].pt); pb.push_back(v.kp[m.queryIdx].pt); }
    Mat mask, R, t, E = findEssentialMat(pa, pb, Mat(a.K), RANSAC, 0.999, 1.5, mask);
    if (E.rows != 3 || recoverPose(E, pa, pb, Mat(a.K), R, t, mask) < 50) return false;
    Mat P; hconcat(R, t, P); v.P = Matx34d((double*)P.data);
    std::vector<DMatch> in; for (size_t i = 0; i < ms.size(); i++) if (mask.at<uchar>((int)i)) in.push_back(ms[i]);
    if (triangulate(M, a, v, in) < 50) { M.pts.clear(); M.rgb.clear(); a.id.assign(a.kp.size(), -1); return false; }
    M.views.push_back(v); return true;
  }
  int first = std::max(0, (int)M.views.size() - 3);
  std::vector<std::vector<DMatch>> all; std::vector<Point3f> obj; std::vector<Point2f> img;
  std::vector<std::pair<int,int>> link; std::set<int> seen;
  for (int i = first; i < (int)M.views.size(); i++) {
    all.push_back(match(v, M.views[i]));
    for (auto& m : all.back()) {
      int id = M.views[i].id[m.trainIdx];
      if (id >= 0 && seen.insert(m.queryIdx).second) { obj.push_back(M.pts[id]); img.push_back(v.kp[m.queryIdx].pt); link.push_back({m.queryIdx, id}); }
    }
  }
  Mat r, t, R; std::vector<int> in;
  if (obj.size() < 20 || !solvePnPRansac(obj, img, Mat(v.K), noArray(), r, t, false, 200, 4.0f, 0.999, in) || in.size() < 20) return false;
  std::vector<Point3f> io; std::vector<Point2f> ii;
  for (int i : in) { io.push_back(obj[i]); ii.push_back(img[i]); v.id[link[i].first] = link[i].second; }
  solvePnPRefineLM(io, ii, Mat(v.K), noArray(), r, t);
  Rodrigues(r, R); Mat P; hconcat(R, t, P); v.P = Matx34d((double*)P.data);
  for (int i = first; i < (int)M.views.size(); i++) triangulate(M, M.views[i], v, all[i - first]);
  M.views.push_back(v); return true;
}

inline bool savePly(const Model& M, const std::string& path) {
  std::ofstream f(path);
  f << "ply\nformat ascii 1.0\nelement vertex " << M.pts.size()
    << "\nproperty float x\nproperty float y\nproperty float z\nproperty uchar red\nproperty uchar green\nproperty uchar blue\nend_header\n";
  for (size_t i = 0; i < M.pts.size(); i++)
    f << M.pts[i].x << ' ' << M.pts[i].y << ' ' << M.pts[i].z << ' ' << (int)M.rgb[i][2] << ' ' << (int)M.rgb[i][1] << ' ' << (int)M.rgb[i][0] << '\n';
  return f.good();
}

inline double error(const View& v, const Point3f& p, Point2f o) {
  Vec3d c = v.K * (v.P * Vec4d(p.x, p.y, p.z, 1));
  return c[2] > 0 ? norm(Point2d(c[0] / c[2], c[1] / c[2]) - Point2d(o)) : 1e6;
}

// Alternates point and camera updates (not a joint bundle adjustment). Returns RMS reprojection error in pixels.
inline double refine(Model& M, int rounds = 4) {
  std::vector<std::vector<std::pair<int,int>>> obs(M.pts.size());
  for (int i = 0; i < (int)M.views.size(); i++)
    for (int k = 0; k < (int)M.views[i].id.size(); k++) if (M.views[i].id[k] >= 0) obs[M.views[i].id[k]].push_back({i, k});
  for (int r = 0; r < rounds; r++) {
    for (size_t j = 0; j < M.pts.size(); j++) {
      if (obs[j].size() < 2) continue;
      Mat A; double before = 0, after = 0;
      for (auto& o : obs[j]) {
        const View& v = M.views[o.first]; Point2f x = v.kp[o.second].pt; Matx34d P = v.K * v.P;
        A.push_back(Mat(Mat(P.row(2) * (double)x.x - P.row(0)))); A.push_back(Mat(Mat(P.row(2) * (double)x.y - P.row(1))));
      }
      Mat X; SVD::solveZ(A, X); double w = X.at<double>(3); if (std::abs(w) < 1e-12) continue;
      Point3f p(float(X.at<double>(0) / w), float(X.at<double>(1) / w), float(X.at<double>(2) / w));
      for (auto& o : obs[j]) {
        const View& v = M.views[o.first];
        before += error(v, M.pts[j], v.kp[o.second].pt); after += error(v, p, v.kp[o.second].pt);
      }
      if (after < before) M.pts[j] = p;
    }
    for (size_t i = 1; i < M.views.size(); i++) { // first camera stays fixed
      View& v = M.views[i]; std::vector<Point3f> obj; std::vector<Point2f> img;
      for (size_t k = 0; k < v.id.size(); k++)
        if (v.id[k] >= 0 && error(v, M.pts[v.id[k]], v.kp[k].pt) < 4) { obj.push_back(M.pts[v.id[k]]); img.push_back(v.kp[k].pt); }
      if (obj.size() < 20) continue;
      Matx33d R = v.P.get_minor<3,3>(0,0); Mat rv, t = (Mat_<double>(3,1) << v.P(0,3), v.P(1,3), v.P(2,3)), Rn, P;
      Rodrigues(Mat(R), rv); solvePnPRefineLM(obj, img, Mat(v.K), noArray(), rv, t);
      Rodrigues(rv, Rn); hconcat(Rn, t, P); v.P = Matx34d((double*)P.data);
    }
  }
  double sum = 0; int n = 0;
  for (auto& v : M.views) for (size_t k = 0; k < v.id.size(); k++) if (v.id[k] >= 0) {
    double e = error(v, M.pts[v.id[k]], v.kp[k].pt); if (e < 10) { sum += e * e; n++; }
  }
  return n ? std::sqrt(sum / n) : -1;
}

// Textured surface seen from the first camera: Delaunay over its points. Returns triangle count.
inline int saveSurface(const Model& M, const std::string& dir) {
  if (M.views.empty() || M.views[0].tex.empty()) return 0;
  const View& v = M.views[0]; int W = v.tex.cols, H = v.tex.rows;
  Subdiv2D div(Rect(0, 0, W, H)); std::map<std::pair<int,int>, int> at;
  std::vector<Point3f> P; std::vector<Point2f> uv;
  for (auto& p : M.pts) {
    Vec3d c = v.K * (v.P * Vec4d(p.x, p.y, p.z, 1)); if (c[2] <= 0) continue;
    int x = cvRound(c[0] / c[2]), y = cvRound(c[1] / c[2]);
    if (x < 1 || y < 1 || x >= W - 1 || y >= H - 1 || at.count({x, y})) continue;
    at[{x, y}] = (int)P.size(); P.push_back(p); uv.emplace_back((float)x, (float)y); div.insert(uv.back());
  }
  std::vector<Vec6f> tris; if (P.size() >= 3) div.getTriangleList(tris);
  std::vector<Vec3i> faces; std::vector<double> len;
  for (auto& t : tris) {
    Vec3i f; bool ok = true;
    for (int k = 0; k < 3; k++) { auto it = at.find({cvRound(t[2*k]), cvRound(t[2*k+1])}); if (it == at.end()) ok = false; else f[k] = it->second; }
    if (!ok) continue;
    faces.push_back(f); for (int k = 0; k < 3; k++) len.push_back(norm(P[f[k]] - P[f[(k+1)%3]]));
  }
  if (faces.empty()) return 0;
  std::vector<double> sorted = len; std::nth_element(sorted.begin(), sorted.begin() + sorted.size()/2, sorted.end());
  double limit = 4 * sorted[sorted.size()/2];
  std::ofstream o(dir + "/mesh.obj"); o << "mtllib mesh.mtl\n";
  for (auto& p : P) o << "v " << p.x << ' ' << -p.y << ' ' << -p.z << '\n';
  for (auto& q : uv) o << "vt " << q.x / W << ' ' << 1 - q.y / H << '\n';
  o << "usemtl photo\n"; int n = 0;
  for (size_t i = 0; i < faces.size(); i++) {
    if (std::max({len[3*i], len[3*i+1], len[3*i+2]}) > limit) continue;
    Vec3i f = faces[i]; Point2f a = uv[f[1]] - uv[f[0]], b = uv[f[2]] - uv[f[0]];
    if (a.x * b.y - a.y * b.x > 0) std::swap(f[1], f[2]); // face the camera
    o << 'f'; for (int k = 0; k < 3; k++) o << ' ' << f[k] + 1 << '/' << f[k] + 1; o << '\n'; n++;
  }
  std::ofstream(dir + "/mesh.mtl") << "newmtl photo\nKd 1 1 1\nmap_Kd mesh.jpg\n";
  return imwrite(dir + "/mesh.jpg", v.tex) && o.good() ? n : 0;
}
}
