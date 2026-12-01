// SPDX-License-Identifier: GPL-3.0-or-later
#include "../../../../native/dstar/modem.h"
#include "../../../../native/dstar/speech.h"
#include "consumers/framed_pool_consumer.h"
using BoundConsumer = sdr::FramedPoolConsumer<dstar::Modem, dstar::Frame>;
#define FRAMED_JNI(name) Java_dev_carpathian_sdr_DstarPoolNative_##name
#include "framed_pool_route_jni.inc"

extern "C" JNIEXPORT jint JNICALL FRAMED_JNI(read)(JNIEnv *env, jobject,
                                                   jlong h, jbyteArray header,
                                                   jbyteArray data,
                                                   jbyteArray bits,
                                                   jlongArray timing) {
  return guarded(env, [&]() -> jint {
    capacity(env, header, 41);
    capacity(env, data, 3);
    capacity(env, bits, 11);
    capacity(env, timing, 10);
    auto &c = *route(h).consumer;
    sdr::FramedOutput<dstar::Frame> out;
    if (!c.read(out))
      return 0;
    const auto &f = out.frame;
    zare::speech::HalfRate speech{};
    if (f.kind == dstar::Voice)
      speech = dstar::recover(f.bytes.data());
    std::array<jbyte, 11> packed{};
    std::copy(speech.bits.begin(), speech.bits.end(), packed.begin());
    env->SetByteArrayRegion(bits, 0, 11, packed.data());
    env->SetByteArrayRegion(
        data, 0, 3, reinterpret_cast<const jbyte *>(f.bytes.data() + 9));
    if (f.hasHeader)
      env->SetByteArrayRegion(header, 0, 41,
                              reinterpret_cast<const jbyte *>(f.header.data()));
    jlong meta[] = {
        jlong(out.epoch),     out.generation, c.center, jlong(f.sample),
        f.fraction,           f.hasHeader,    f.slot,   speech.quality.first,
        speech.quality.total, f.sync};
    env->SetLongArrayRegion(timing, 0, 10, meta);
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
