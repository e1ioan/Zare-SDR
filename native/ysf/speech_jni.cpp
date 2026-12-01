// SPDX-License-Identifier: GPL-3.0-or-later
#include "codec.h"
#include "speech.h"
#include <jni.h>
#include <new>
namespace {
struct LocalSpeech {
  ysf::Codec codec;
  uint64_t ordinal = 0;
  LocalSpeech() { codec.start(1); }
};
} // namespace
#define YSF_SPEECH(name) Java_dev_carpathian_sdr_YsfSpeech_##name
extern "C" JNIEXPORT jlong JNICALL YSF_SPEECH(open)(JNIEnv *, jobject) {
  return reinterpret_cast<jlong>(new (std::nothrow) LocalSpeech());
}
extern "C" JNIEXPORT void JNICALL YSF_SPEECH(close)(JNIEnv *, jobject,
                                                    jlong handle) {
  delete reinterpret_cast<LocalSpeech *>(handle);
}
extern "C" JNIEXPORT jint JNICALL YSF_SPEECH(decode)(JNIEnv *env, jobject,
                                                     jlong h, jint dt,
                                                     jboolean sub,
                                                     jbyteArray input,
                                                     jshortArray output) {
  int first = sub ? 3 : 0;
  if (!h || (dt != 0 && dt != 2 && dt != 3) || (sub && dt != 3) || !input ||
      env->GetArrayLength(input) != 90 || !output ||
      env->GetArrayLength(output) != (5 - first) * 160) {
    env->ThrowNew(env->FindClass("java/lang/IllegalArgumentException"),
                  "Invalid YSF voice frame");
    return 0;
  }
  std::array<uint8_t, 90> air{};
  short pcm[800];
  int erasures = 0;
  env->GetByteArrayRegion(input, 0, 90, reinterpret_cast<jbyte *>(air.data()));
  auto &local = *reinterpret_cast<LocalSpeech *>(h);
  // This compatibility entry point receives already admitted communication
  // frames.
  ysf::Fields fields{
      {0x40, static_cast<uint8_t>(sub ? 1 : 0), static_cast<uint8_t>(dt), 0}};
  std::array<ysf::Unit, 5> units{};
  unsigned count = ysf::recoverSpeech(fields, air, 1, local.ordinal, units);
  for (unsigned i = 0; i < count; ++i) {
    zare::speech::Result result;
    local.codec.decode(units[i], result);
    std::copy(result.pcm.begin(), result.pcm.end(), pcm + 160 * i);
    using zare::speech::Outcome;
    erasures += result.outcome == Outcome::Erasure ||
                result.outcome == Outcome::Concealed;
  }
  local.ordinal += count;
  env->SetShortArrayRegion(output, 0, (5 - first) * 160, pcm);
  return erasures;
}
