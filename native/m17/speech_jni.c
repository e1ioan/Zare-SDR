// SPDX-License-Identifier: LGPL-2.1-only
#include <jni.h>
#include <stdint.h>

struct m17_speech;
struct m17_speech *m17_speech_open(int mode3200);
void m17_speech_decode(struct m17_speech *, const unsigned char *, short *);
void m17_speech_close(struct m17_speech *);
#define JNI_SPEECH(n) Java_dev_carpathian_sdr_M17Speech_##n
JNIEXPORT jlong JNICALL JNI_SPEECH(open)(JNIEnv *env, jobject self,
                                         jboolean high) {
  return (jlong)(intptr_t)m17_speech_open(high);
}
JNIEXPORT void JNICALL JNI_SPEECH(decode)(JNIEnv *env, jobject self,
                                          jlong handle, jbyteArray bytes,
                                          jshortArray pcm) {
  jsize size = bytes ? (*env)->GetArrayLength(env, bytes) : 0;
  if (!handle || (size != 8 && size != 16) || !pcm ||
      (*env)->GetArrayLength(env, pcm) != 320) {
    (*env)->ThrowNew(
        env, (*env)->FindClass(env, "java/lang/IllegalArgumentException"),
        "M17 speech frame size");
    return;
  }
  unsigned char bits[16] = {0};
  short out[320];
  (*env)->GetByteArrayRegion(env, bytes, 0, size, (jbyte *)bits);
  m17_speech_decode((struct m17_speech *)(intptr_t)handle, bits, out);
  (*env)->SetShortArrayRegion(env, pcm, 0, 320, out);
}
JNIEXPORT void JNICALL JNI_SPEECH(close)(JNIEnv *env, jobject self,
                                         jlong handle) {
  m17_speech_close((struct m17_speech *)(intptr_t)handle);
}
