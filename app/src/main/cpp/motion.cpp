#include <jni.h>
#include <opencv2/opencv.hpp>
#include <deque>
using namespace cv;
using std::vector;

struct Obj { int id, hits, missed; Rect box; KalmanFilter kf; std::deque<Point2f> trail; Point2f pred; };
static Mat prevImg; static vector<Obj> objs; static int nextId = 1;

extern "C" JNIEXPORT void JNICALL Java_com_example_sfm_Motion_reset(JNIEnv*, jobject) {
  prevImg.release(); objs.clear(); nextId = 1;
}

extern "C" JNIEXPORT jfloatArray JNICALL Java_com_example_sfm_Motion_update(
    JNIEnv* e, jobject, jobject buf, jint w, jint h, jint stride) {
  Mat full(h, w, CV_8UC1, e->GetDirectBufferAddress(buf), stride), img;
  resize(full, img, Size(320, 320 * h / w), 0, 0, INTER_AREA);
  float changed = 0;
  vector<Rect> blobs;
  if (!prevImg.empty()) {
    vector<Point2f> a, b, ga, gb; vector<uchar> ok; vector<float> err;
    goodFeaturesToTrack(prevImg, a, 200, 0.01, 8);
    if (a.size() >= 12) {
      calcOpticalFlowPyrLK(prevImg, img, a, b, ok, err);
      for (size_t i = 0; i < a.size(); i++) if (ok[i]) { ga.push_back(a[i]); gb.push_back(b[i]); }
    }
    Mat H = ga.size() >= 12 ? findHomography(ga, gb, RANSAC, 2.0) : Mat();
    if (!H.empty()) { // cancel camera movement, then difference
      Mat warped, valid, diff, labels, stats, centroids;
      warpPerspective(prevImg, warped, H, img.size());
      warpPerspective(Mat(img.size(), CV_8U, Scalar(255)), valid, H, img.size(), INTER_NEAREST);
      erode(valid, valid, Mat(), Point(-1,-1), 4);
      // remove overall exposure shift, smooth noise, then set the threshold from the noise level
      Mat cur, old; GaussianBlur(img, cur, Size(5,5), 0); GaussianBlur(warped, old, Size(5,5), 0);
      add(old, Scalar(mean(cur, valid)[0] - mean(old, valid)[0]), old);
      absdiff(cur, old, diff);
      threshold(diff, diff, std::max(20.0, 4 * mean(diff, valid)[0]), 255, THRESH_BINARY); diff &= valid;
      changed = (float)countNonZero(diff) / diff.total();
      if (changed < 0.4f) {
        morphologyEx(diff, diff, MORPH_OPEN, Mat()); dilate(diff, diff, Mat(), Point(-1,-1), 4);
        int n = connectedComponentsWithStats(diff, labels, stats, centroids);
        for (int i = 1; i < n; i++)
          if (stats.at<int>(i, CC_STAT_AREA) > 250)
            blobs.emplace_back(stats.at<int>(i,0), stats.at<int>(i,1), stats.at<int>(i,2), stats.at<int>(i,3));
      }
    }
  }
  img.copyTo(prevImg);
  vector<char> used(blobs.size(), 0);
  for (auto& o : objs) {
    Mat p = o.kf.predict(); o.pred = Point2f(p.at<float>(0), p.at<float>(1));
    int best = -1; double gate = 40 + 3 * o.missed;
    for (size_t i = 0; i < blobs.size(); i++) {
      Point2f c(blobs[i].x + blobs[i].width/2.f, blobs[i].y + blobs[i].height/2.f);
      if (!used[i] && norm(c - o.pred) < gate) { gate = norm(c - o.pred); best = (int)i; }
    }
    if (best < 0) { o.missed++; continue; }
    used[best] = 1; o.box = blobs[best]; o.hits++; o.missed = 0;
    Mat m = (Mat_<float>(2,1) << o.box.x + o.box.width/2.f, o.box.y + o.box.height/2.f);
    Mat s = o.kf.correct(m);
    o.trail.emplace_back(s.at<float>(0), s.at<float>(1));
    if (o.trail.size() > 60) o.trail.pop_front();
  }
  objs.erase(std::remove_if(objs.begin(), objs.end(),
    [](const Obj& o){ return o.missed > (o.hits < 3 ? 2 : 45); }), objs.end());
  for (size_t i = 0; i < blobs.size(); i++) {
    if (used[i] || objs.size() >= 8) continue;
    Obj o{nextId++, 1, 0, blobs[i], KalmanFilter(4, 2), {}, {}};
    setIdentity(o.kf.transitionMatrix); o.kf.transitionMatrix.at<float>(0,2) = o.kf.transitionMatrix.at<float>(1,3) = 1;
    setIdentity(o.kf.measurementMatrix); setIdentity(o.kf.processNoiseCov, Scalar(0.05));
    setIdentity(o.kf.measurementNoiseCov, Scalar(4)); setIdentity(o.kf.errorCovPost, Scalar(10));
    o.kf.statePost = (Mat_<float>(4,1) << blobs[i].x + blobs[i].width/2.f, blobs[i].y + blobs[i].height/2.f, 0, 0);
    objs.push_back(o);
  }
  float W = img.cols, H2 = img.rows;
  vector<float> out{changed};
  for (auto& o : objs) {
    if (o.hits < 3) continue;
    out.insert(out.end(), {(float)o.id, o.box.x/W, o.box.y/H2, o.box.width/W, o.box.height/H2, (float)(o.missed > 3), (float)o.trail.size()});
    for (auto& t : o.trail) { out.push_back(t.x/W); out.push_back(t.y/H2); }
  }
  jfloatArray r = e->NewFloatArray(out.size()); e->SetFloatArrayRegion(r, 0, out.size(), out.data());
  return r;
}
