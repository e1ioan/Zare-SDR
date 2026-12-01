// SPDX-License-Identifier: GPL-3.0-or-later
#include "../../../../native/ysf/modem.h"
#include "consumers/framed_pool_consumer.h"
using BoundConsumer = sdr::FramedPoolConsumer<ysf::Modem, ysf::Frame>;
#define FRAMED_JNI(name) Java_dev_carpathian_sdr_YsfPoolNative_##name
#include "framed_pool_route_jni.inc"

extern "C" JNIEXPORT jint JNICALL FRAMED_JNI(read)(JNIEnv *env, jobject,
                                                   jlong handle,
                                                   jbyteArray bytes,
                                                   jbyteArray payload,
                                                   jlongArray timing) {
  return guarded(env, [&]() -> jint {
    capacity(env, bytes, 46);
    capacity(env, payload, 90);
    capacity(env, timing, 6);
    auto &consumer = *route(handle).consumer;
    sdr::FramedOutput<ysf::Frame> out;
    if (!consumer.read(out))
      return 0;
    const auto &f = out.frame;
    jlong stamp[] = {jlong(out.epoch), out.generation, consumer.center,
                     jlong(f.sample),  f.fraction,     f.channels.rejects};
    env->SetLongArrayRegion(timing, 0, 6, stamp);
    if (f.kind == ysf::Accepted) {
      jbyte wire[46]{};
      std::copy_n(f.fields.bytes.begin(), 4, wire);
      for (int i = 0; i < 2; i++) {
        const auto &ch = f.channels.data[i];
        wire[4 + i] = ch.size;
        std::copy_n(ch.bytes.begin(), ch.size, wire + 6 + 20 * i);
      }
      env->SetByteArrayRegion(bytes, 0, 46, wire);
      env->SetByteArrayRegion(
          payload, 0, 90, reinterpret_cast<const jbyte *>(f.payload.data()));
    }
    return f.kind;
  });
}
extern "C" JNIEXPORT void JNICALL FRAMED_JNI(loss)(JNIEnv *env, jobject,
                                                   jlong h, jlongArray output) {
  guarded(env, [&] {
    capacity(env, output, 3);
    auto &c = *route(h).consumer;
    jlong values[] = {jlong(c.gaps()), jlong(c.unknownGaps()),
                      jlong(c.ingressDroppedBlocks())};
    env->SetLongArrayRegion(output, 0, 3, values);
    return 0;
  });
}
