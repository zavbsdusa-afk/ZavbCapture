#include <jni.h>
#include <opencv2/opencv.hpp>
#include <fstream>
using namespace cv;
using std::vector;

struct Track { Point2f px, anchor, kfPx; int kf; int id; };
struct State {
  Mat prev; vector<Track> tracks; vector<Matx34d> poses;
  vector<Point3f> map; vector<uchar> gray;
  Mat rvec, tvec; int status = 0; // 0 init, 1 tracking, 2 lost
  std::string dir; bool object = false;
} S;

static Matx34d pose(const Mat& r, const Mat& t) {
  Matx33d R; Rodrigues(r, R);
  return Matx34d(R(0,0),R(0,1),R(0,2),t.at<double>(0), R(1,0),R(1,1),R(1,2),t.at<double>(1),
                 R(2,0),R(2,1),R(2,2),t.at<double>(2));
}
static Vec3d center(const Matx34d& P) { return -(P.get_minor<3,3>(0,0).t() * Vec3d(P(0,3),P(1,3),P(2,3))); }

static void detect(const Mat& img, int maxN) {
  int need = maxN - (int)S.tracks.size();
  if (need < 20) return;
  Mat mask(img.size(), CV_8U, Scalar(S.object ? 0 : 255));
  if (S.object) mask(Rect(img.cols/5, img.rows/5, img.cols*3/5, img.rows*3/5)).setTo(255);
  for (auto& t : S.tracks) circle(mask, t.px, 10, Scalar(0), -1);
  vector<Point2f> pts;
  goodFeaturesToTrack(img, pts, need, 0.01, 10, mask);
  for (auto& p : pts) S.tracks.push_back({p, p, p, (int)S.poses.size() - 1, -1});
}

static void keyframe(const Mat& img, const Matx34d& P) {
  imwrite(S.dir + format("/images/kf_%04d.jpg", (int)S.poses.size()), img, {IMWRITE_JPEG_QUALITY, 95});
  S.poses.push_back(P);
}

// Add 3D points for tracks seen from two views with enough angle and low error.
static int triangulate(const Mat& img, const Matx33d& K) {
  int added = 0; const Matx34d P1 = S.poses.back();
  for (auto& t : S.tracks) {
    if (t.id >= 0 || t.kf >= (int)S.poses.size() - 1 || S.map.size() > 200000) continue;
    const Matx34d P0 = S.poses[t.kf];
    Mat X;
    triangulatePoints(Mat(K * P0), Mat(K * P1), vector<Point2f>{t.anchor}, vector<Point2f>{t.px}, X);
    X.convertTo(X, CV_64F);
    double w = X.at<double>(3); if (std::abs(w) < 1e-9) continue;
    Vec3d p(X.at<double>(0)/w, X.at<double>(1)/w, X.at<double>(2)/w);
    auto ok = [&](const Matx34d& P, Point2f obs) {
      Vec3d c = K * (P * Vec4d(p[0], p[1], p[2], 1));
      return c[2] > 0 && norm(Point2d(c[0]/c[2], c[1]/c[2]) - Point2d(obs)) < 2.0;
    };
    Vec3d a = p - center(P0), b = p - center(P1);
    if (a.dot(b) / (norm(a) * norm(b)) > 0.99985 || !ok(P0, t.anchor) || !ok(P1, t.px)) continue;
    t.id = (int)S.map.size(); S.map.push_back(Point3f((float)p[0], (float)p[1], (float)p[2]));
    S.gray.push_back(img.at<uchar>(Point(t.px))); added++;
  }
  return added;
}

static void process(const Mat& img, const Matx33d& K, int maxN) {
  if (S.status == 2) return;
  if (S.prev.empty()) {
    S.tracks.clear(); S.poses.clear();
    keyframe(img, Matx34d::eye()); detect(img, maxN);
    img.copyTo(S.prev); return;
  }
  // KLT optical flow with forward-backward check
  vector<Point2f> p0, p1, back; vector<uchar> s1, s2; vector<float> err;
  for (auto& t : S.tracks) p0.push_back(t.px);
  if (!p0.empty()) {
    calcOpticalFlowPyrLK(S.prev, img, p0, p1, s1, err, Size(21,21), 3);
    calcOpticalFlowPyrLK(img, S.prev, p1, back, s2, err, Size(21,21), 3);
  }
  Rect bounds(1, 1, img.cols - 2, img.rows - 2);
  vector<Track> keep;
  for (size_t i = 0; i < p0.size(); i++)
    if (s1[i] && s2[i] && norm(p0[i] - back[i]) < 1.0 && bounds.contains(Point(p1[i]))) {
      Track t = S.tracks[i]; t.px = p1[i]; keep.push_back(t);
    }
  S.tracks.swap(keep);
  img.copyTo(S.prev);

  vector<float> move;
  for (auto& t : S.tracks) move.push_back((float)norm(t.px - t.kfPx));
  float med = 0;
  if (!move.empty()) { std::nth_element(move.begin(), move.begin() + move.size()/2, move.end()); med = move[move.size()/2]; }

  if (S.status == 0) {
    if (S.tracks.size() < 80) { S.prev.release(); return; }
    if (med < img.cols * 0.04f) return;
    vector<Point2f> a, b; for (auto& t : S.tracks) { a.push_back(t.anchor); b.push_back(t.px); }
    Mat mask, R, t, E = findEssentialMat(a, b, Mat(K), RANSAC, 0.999, 1.0, mask);
    if (E.rows != 3 || recoverPose(E, a, b, Mat(K), R, t, mask) < 60) return;
    Rodrigues(R, S.rvec); S.tvec = t.clone();
    keyframe(img, pose(S.rvec, S.tvec));
    if (triangulate(img, K) < 50) { S.prev.release(); S.map.clear(); S.gray.clear(); return; }
    S.status = 1;
  } else {
    vector<Point3f> obj; vector<Point2f> obs; vector<int> idx, in;
    for (size_t i = 0; i < S.tracks.size(); i++)
      if (S.tracks[i].id >= 0) { obj.push_back(S.map[S.tracks[i].id]); obs.push_back(S.tracks[i].px); idx.push_back((int)i); }
    if (obj.size() < 12 || !solvePnPRansac(obj, obs, Mat(K), noArray(), S.rvec, S.tvec, true, 60, 3.0f, 0.99, in)
        || in.size() < 12) { S.status = 2; return; }
    vector<Point3f> io; vector<Point2f> ip; vector<char> good(obj.size(), 0);
    for (int i : in) { io.push_back(obj[i]); ip.push_back(obs[i]); good[i] = 1; }
    solvePnPRefineLM(io, ip, Mat(K), noArray(), S.rvec, S.tvec);
    for (size_t i = 0; i < idx.size(); i++) if (!good[i]) S.tracks[idx[i]].id = -2;
    S.tracks.erase(std::remove_if(S.tracks.begin(), S.tracks.end(), [](const Track& t){ return t.id == -2; }), S.tracks.end());
    if (med < img.cols * 0.06f && (int)in.size() > maxN / 3) return;
    if (med < img.cols * 0.01f) return;
    keyframe(img, pose(S.rvec, S.tvec));
    triangulate(img, K);
  }
  for (auto& t : S.tracks) t.kfPx = t.px;
  detect(img, maxN);
}

#define JNI(ret, name) extern "C" JNIEXPORT ret JNICALL Java_com_example_sfm_Native_##name

JNI(void, reset)(JNIEnv* e, jobject, jstring d, jint threads, jboolean object) {
  const char* c = e->GetStringUTFChars(d, nullptr); S = State(); S.dir = c; S.object = object;
  e->ReleaseStringUTFChars(d, c); setNumThreads(threads);
}

JNI(jfloatArray, frame)(JNIEnv* e, jobject, jobject buf, jint w, jint h, jint stride, jfloat f, jint maxN) {
  Mat img(h, w, CV_8UC1, e->GetDirectBufferAddress(buf), stride);
  try { process(img, Matx33d(f,0,w/2.0, 0,f,h/2.0, 0,0,1), maxN); }
  catch (const cv::Exception&) { S.status = 2; }
  size_t step = S.map.size() / 1500 + 1;
  vector<float> o{(float)S.status, (float)S.tracks.size(), (float)S.map.size(), 0};
  for (auto& t : S.tracks) { o.push_back(t.px.x / w); o.push_back(t.px.y / h); o.push_back(t.id >= 0); }
  for (size_t i = 0; i < S.map.size(); i += step) { o.push_back(S.map[i].x); o.push_back(S.map[i].z); o[3]++; }
  Vec3d c = S.poses.empty() || S.tvec.empty() ? Vec3d() : center(pose(S.rvec, S.tvec));
  o.push_back((float)c[0]); o.push_back((float)c[2]);
  jfloatArray a = e->NewFloatArray(o.size()); e->SetFloatArrayRegion(a, 0, o.size(), o.data());
  return a;
}

JNI(jint, export)(JNIEnv*, jobject) {
  std::ofstream f(S.dir + "/map.ply");
  f << "ply\nformat ascii 1.0\nelement vertex " << S.map.size()
    << "\nproperty float x\nproperty float y\nproperty float z\nproperty uchar red\nproperty uchar green\nproperty uchar blue\nend_header\n";
  for (size_t i = 0; i < S.map.size(); i++) {
    auto& p = S.map[i]; int g = S.gray[i];
    f << p.x << ' ' << p.y << ' ' << p.z << ' ' << g << ' ' << g << ' ' << g << '\n';
  }
  return f.good() ? (jint)S.map.size() : -1;
}

static vector<int> picked; // map point ids chosen by tapping

JNI(void, clearMarks)(JNIEnv*, jobject) { picked.clear(); }

JNI(jfloatArray, pick)(JNIEnv* e, jobject, jfloat nx, jfloat ny) {
  Point2f p(nx * S.prev.cols, ny * S.prev.rows); double best = S.prev.cols * 0.06; int id = -1;
  for (auto& t : S.tracks) if (t.id >= 0 && norm(t.px - p) < best) { best = norm(t.px - p); id = t.id; }
  jfloatArray a = e->NewFloatArray(id < 0 ? 0 : 3);
  if (id >= 0) { picked.push_back(id); e->SetFloatArrayRegion(a, 0, 3, &S.map[id].x); }
  return a;
}

// screen positions of the chosen points in the current camera view
JNI(jfloatArray, marks)(JNIEnv* e, jobject, jfloat f) {
  vector<float> out;
  if (S.status == 1) {
    Matx34d P = pose(S.rvec, S.tvec);
    for (int id : picked) {
      if (id >= (int)S.map.size()) continue;
      Vec3d c = P * Vec4d(S.map[id].x, S.map[id].y, S.map[id].z, 1);
      if (c[2] <= 0) continue;
      out.push_back(float(f * c[0] / c[2] / S.prev.cols + 0.5)); out.push_back(float(f * c[1] / c[2] / S.prev.rows + 0.5));
    }
  }
  jfloatArray a = e->NewFloatArray(out.size()); e->SetFloatArrayRegion(a, 0, out.size(), out.data());
  return a;
}
