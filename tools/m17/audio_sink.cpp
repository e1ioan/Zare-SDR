// The host has no AAudio device. Capture precisely the frames offered to the
// service mixer.
#include <jni.h>
#include <vector>
static std::vector<jshort> sink;
extern "C" JNIEXPORT void JNICALL Java_dev_carpathian_sdr_NativeAudio_voiceMode(
    JNIEnv *, jobject, jlong, jboolean, jlong) {}
extern "C" JNIEXPORT jlong JNICALL
Java_dev_carpathian_sdr_NativeAudio_queuedPcm(JNIEnv *, jobject, jlong) {
  return 0;
}
extern "C" JNIEXPORT void JNICALL Java_dev_carpathian_sdr_NativeAudio_pushVoice(
    JNIEnv *e, jobject, jlong, jshortArray pcm, jfloat, jlong) {
  auto n = e->GetArrayLength(pcm);
  auto i = sink.size();
  sink.resize(i + n);
  e->GetShortArrayRegion(pcm, 0, n, sink.data() + i);
}
extern "C" JNIEXPORT jshortArray JNICALL
Java_dev_carpathian_sdr_ReplayCheck_take(JNIEnv *e, jobject) {
  auto a = e->NewShortArray(sink.size());
  e->SetShortArrayRegion(a, 0, sink.size(), sink.data());
  sink.clear();
  return a;
}
