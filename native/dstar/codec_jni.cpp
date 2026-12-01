// SPDX-License-Identifier: GPL-3.0-or-later
#include "codec.h"
#include <jni.h>
#include <new>
extern "C" JNIEXPORT jlong JNICALL
Java_dev_carpathian_sdr_DstarFullSpeech_open(JNIEnv *, jobject) {
  return reinterpret_cast<jlong>(new (std::nothrow) dstar::Codec);
}
extern "C" JNIEXPORT void JNICALL
Java_dev_carpathian_sdr_DstarFullSpeech_close(JNIEnv *, jobject, jlong handle) {
  delete reinterpret_cast<dstar::Codec *>(handle);
}
extern "C" JNIEXPORT jint JNICALL
Java_dev_carpathian_sdr_DstarFullSpeech_decode(JNIEnv *env, jobject,
                                               jlong handle, jbyteArray bits,
                                               jint first, jint total,
                                               jboolean erasure,
                                               jshortArray pcm) {
  if (!handle || !bits || !pcm || env->GetArrayLength(bits) != 11 ||
      env->GetArrayLength(pcm) != 160 || first < 0 || total < first ||
      first > 3 || total - first > 3)
    return -1;
  zare::speech::Unit u;
  u.profile = zare::speech::Profile::DstarAmbe2400;
  u.quality = {uint8_t(first), uint8_t(total), bool(erasure)};
  env->GetByteArrayRegion(bits, 0, 11,
                          reinterpret_cast<jbyte *>(u.bits.data()));
  auto r = reinterpret_cast<dstar::Codec *>(handle)->decode(u);
  env->SetShortArrayRegion(pcm, 0, 160, r.pcm.data());
  return int(r.outcome);
}
