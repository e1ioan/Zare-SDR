// SPDX-License-Identifier: LGPL-2.1-or-later
#include "stream.h"
#include <jni.h>

extern "C" JNIEXPORT jboolean JNICALL
Java_dev_carpathian_sdr_M17CryptoNative_openPayload(JNIEnv *env, jobject,
                                                    jint profile,
                                                    jbyteArray secret,
                                                    jbyteArray lsf, jint fn,
                                                    jbyteArray payload) {
  if (!secret || !lsf || !payload || env->GetArrayLength(lsf) != 30 ||
      env->GetArrayLength(payload) != 16 || fn < 0 || fn > 65535)
    return JNI_FALSE;
  jsize len = env->GetArrayLength(secret);
  if (len <= 0 || len > 32)
    return JNI_FALSE;
  jbyte key[32]{}, meta[14]{}, block[16]{};
  env->GetByteArrayRegion(secret, 0, len, key);
  env->GetByteArrayRegion(lsf, 14, 14, meta);
  env->GetByteArrayRegion(payload, 0, 16, block);
  int ok = !env->ExceptionCheck() &&
           m17_open_payload(profile, (uint8_t *)key, len, (uint8_t *)meta,
                            uint16_t(fn), (uint8_t *)block);
  if (ok)
    env->SetByteArrayRegion(payload, 0, 16, block);
  for (volatile jbyte &b : key)
    b = 0;
  for (volatile jbyte &b : block)
    b = 0;
  return ok && !env->ExceptionCheck();
}
