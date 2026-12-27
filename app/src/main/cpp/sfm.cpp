#include <jni.h>
#include "sfm_core.hpp"
static sfm::Model model;
static int maxSide = 1200, features = 4000;
static std::string str(JNIEnv* e, jstring s) { const char* c = e->GetStringUTFChars(s, nullptr); std::string o = c; e->ReleaseStringUTFChars(s, c); return o; }

extern "C" JNIEXPORT void JNICALL Java_com_example_sfm_Sfm_reset(JNIEnv*, jobject, jint side, jint count) { model = sfm::Model(); maxSide = side; features = count; }

// returns total points, or -1 if this photo could not be placed
extern "C" JNIEXPORT jint JNICALL Java_com_example_sfm_Sfm_add(JNIEnv* e, jobject, jstring path, jfloat focalRatio) {
  try {
    cv::Mat img = cv::imread(str(e, path));
    if (img.empty() || !sfm::add(model, sfm::extract(img, focalRatio, maxSide, features))) return -1;
    return (jint)model.pts.size();
  } catch (const cv::Exception&) { return -1; }
}

extern "C" JNIEXPORT jboolean JNICALL Java_com_example_sfm_Sfm_save(JNIEnv* e, jobject, jstring path) {
  return !model.pts.empty() && sfm::savePly(model, str(e, path));
}

extern "C" JNIEXPORT jdouble JNICALL Java_com_example_sfm_Sfm_refine(JNIEnv*, jobject) {
  try { return sfm::refine(model); } catch (const cv::Exception&) { return -1; }
}
extern "C" JNIEXPORT jint JNICALL Java_com_example_sfm_Sfm_surface(JNIEnv* e, jobject, jstring dir) {
  try { return sfm::saveSurface(model, str(e, dir)); } catch (const cv::Exception&) { return 0; }
}
