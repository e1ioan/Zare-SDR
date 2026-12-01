// SPDX-License-Identifier: GPL-3.0-or-later
#include "consumers/m17_pool_consumer.h"
using BoundConsumer=sdr::M17PoolConsumer;
#define FRAMED_JNI(name) Java_dev_carpathian_sdr_M17PoolNative_##name
#include "framed_pool_route_jni.inc"
extern "C" JNIEXPORT jint JNICALL FRAMED_JNI(read)(JNIEnv *env, jobject,
                                                     jlong handle,
                                                     jbyteArray bytes,
                                                     jlongArray timing) {
  return guarded(env, [&]() -> jint {
    capacity(env, bytes, 30);
    capacity(env, timing, 6);
    M17Output out;
    auto &consumer = *route(handle).consumer;
    if (!consumer.read(out))
      return 0;
    const jlong stamp[] = {jlong(out.epoch),   out.generation,
                           consumer.center,    jlong(out.frame.sample),
                           out.frame.fraction, out.frame.reliable};
    env->SetByteArrayRegion(
        bytes, 0, 30, reinterpret_cast<const jbyte *>(out.frame.bytes.data()));
    env->SetLongArrayRegion(timing, 0, 6, stamp);
    return out.frame.kind;
  });
}
