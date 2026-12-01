// SPDX-License-Identifier: GPL-3.0-or-later
#include "../../../../../native/dmr/dmr_framing.h"
#include "../../../../../native/vendor/dsdcc-dmr/fec.h"
#include "frontend.h"
#include "../pool/iq_convert.h"
#include "tap.h"
#include <jni.h>

sdr::IqPool &wp1IqPool(jlong);
namespace {
using namespace sdr;
using namespace sdr::signal_id;
struct Request {
  IqPool &pool;
  std::shared_ptr<Tap> tap;
  IqPool::Handle ticket{};
  Frontend front;
  std::array<cf32, MaxBlock> scratch{};
  uint64_t stamp = 0, next = 0;
  unsigned generation = 0;
  bool detached = false;
  Request(IqPool &p, unsigned rate, int64_t center, int64_t target,
          unsigned block, unsigned queue, unsigned span, unsigned width,
          unsigned flags)
      : pool(p), tap(std::make_shared<Tap>(block, queue)),
        front(rate, center, target, span, width, flags) {}
};
Request &req(jlong h) { return *reinterpret_cast<Request *>(h); }
template <class F> auto checked(JNIEnv *e, F fn) -> decltype(fn()) {
  try {
    return fn();
  } catch (const std::exception &ex) {
    if (!e->ExceptionCheck())
      e->ThrowNew(e->FindClass("java/lang/IllegalStateException"), ex.what());
    return {};
  }
}
void capacity(JNIEnv *e, jarray a, unsigned size) {
  if (!a || unsigned(e->GetArrayLength(a)) < size)
    throw std::invalid_argument("Signal ID transfer capacity");
}
#define ID(x) Java_dev_carpathian_sdr_SignalIdNative_##x
} // namespace
extern "C" JNIEXPORT jlong JNICALL ID(open)(JNIEnv *e, jobject, jlong pool,
                                            jint rate, jlong center,
                                            jlong target, jint block,
                                            jint queue, jint span, jint width,
                                            jint flags) {
  return checked(e, [&] {
    if (block <= 0 || unsigned(block) > input_rates::blockLimit(rate) ||
        queue < 2 || queue > 512 || width < 2500 || width > 2 * 1000 * 1000 ||
        span > rate || std::abs(target - center) * 2 + width > span)
      throw std::invalid_argument("Unsupported Signal ID pool bounds");
    auto r = std::make_unique<Request>(wp1IqPool(pool), rate, center, target,
                                       block, queue, span, width, flags);
    auto a = r->pool.attach(r->tap);
    if (a.status == IqPool::AttachStatus::Full)
      throw std::runtime_error("All IQ reader slots are busy");
    if (a.status != IqPool::AttachStatus::Attached)
      throw std::runtime_error("IQ source closed before Identify could attach");
    r->ticket = a.handle;
    return reinterpret_cast<jlong>(r.release());
  });
}
extern "C" JNIEXPORT jint JNICALL ID(read)(JNIEnv *e, jobject, jlong h,
                                           jlongArray timing, jfloatArray iq,
                                           jdoubleArray mag, jfloatArray mpx,
                                           jbyteArray m17, jint remaining) {
  return checked(e, [&]() -> jint {
    auto &r = req(h);
    auto &f = r.front;
    BlockMeta m;
    uint64_t stamp;
    if (!r.tap->next(r.scratch.data(), m, stamp))
      return -1;
    if (m.centerHz != f.center || m.sampleRate != f.rate)
      throw std::runtime_error("IQ tuning changed");
    if (remaining <= 0)
      throw std::invalid_argument("Signal ID sample budget exhausted");
    m.count = std::min<uint32_t>(m.count, remaining);
    if (r.stamp != stamp || r.next != m.first || r.generation != m.generation)
      f.reset(m.first);
    r.stamp = stamp;
    r.next = m.first + m.count;
    r.generation = m.generation;
    f.process(r.scratch.data(), m);
    capacity(e, timing, 16);
    capacity(e, iq, 4 * f.count);
    const jlong t[] = {jlong(stamp),
                       m.generation,
                       m.centerHz,
                       jlong(m.first),
                       jlong(r.next),
                       jlong(f.origin),
                       jlong(f.audioTick - f.count),
                       jlong(f.wide ? f.scannerTick - f.magCount : m.first),
                       f.magCount,
                       f.mpxCount,
                       f.haveFrame ? int(f.frame.kind) : 0,
                       f.haveFrame && f.frame.reliable,
                       f.haveFrame ? jlong(f.frame.sample) : 0,
                       m.clipped,
                       jlong(std::llround(2 * f.delaySamples())),
                       jlong(r.tap->drops + r.tap->skips())};
    e->SetLongArrayRegion(timing, 0, 16, t);
    e->SetFloatArrayRegion(iq, 0, 4 * f.count, f.channel.data());
    if (f.magCount) {
      capacity(e, mag, f.magCount);
      e->SetDoubleArrayRegion(mag, 0, f.magCount, f.mag.data());
    }
    if (f.mpxCount) {
      capacity(e, mpx, f.mpxCount);
      e->SetFloatArrayRegion(mpx, 0, f.mpxCount, f.mpx.data());
    }
    if (f.haveFrame) {
      capacity(e, m17, 30);
      e->SetByteArrayRegion(
          m17, 0, 30, reinterpret_cast<const jbyte *>(f.frame.bytes.data()));
    }
    return f.count;
  });
}
extern "C" JNIEXPORT jint JNICALL ID(ais)(JNIEnv *e, jobject, jlong h,
                                          jbooleanArray a, jbooleanArray b,
                                          jintArray offsets,
                                          jbyteArray recovered, jboolean tail) {
  return checked(e, [&]() -> jint {
    auto &bank = *req(h).front.ais;
    if (tail)
      bank.finishRecovery();
    auto &ch = bank.channels;
    int n = tail ? 0 : ch[0].count;
    capacity(e, a, n);
    capacity(e, b, n);
    capacity(e, offsets, n);
    e->SetBooleanArrayRegion(a, 0, n, ch[0].levels.data());
    e->SetBooleanArrayRegion(b, 0, n, ch[1].levels.data());
    e->SetIntArrayRegion(offsets, 0, n, ch[0].offsets.data());
    std::array<uint8_t, ais_detail::kRecoveryTransferBytes> wire{};
    ais_detail::encodeRecovery(ch, wire.data());
    capacity(e, recovered, wire.size());
    e->SetByteArrayRegion(recovered, 0, wire.size(),
                          reinterpret_cast<const jbyte *>(wire.data()));
    return n;
  });
}
extern "C" JNIEXPORT jint JNICALL ID(extra)(JNIEnv *e, jobject, jlong h,
                                            jlongArray records,
                                            jshortArray values,
                                            jintArray meta) {
  return checked(e, [&]() -> jint {
    auto &f = req(h).front;
    constexpr size_t maxRows = AirCount + 2 + std::tuple_size_v<decltype(BalloonProbes::proofs)>;
    std::array<jlong, 4 * maxRows> fields{};
    unsigned n = 0;
    auto add = [&](int id, int count, jlong first, jlong last) {
      fields[n++] = id;
      fields[n++] = count;
      fields[n++] = first;
      fields[n++] = last;
    };
    for (int i = 0; i < AirCount; ++i) {
      auto &x = f.air.hits[i];
      if (x.count)
        add(i, x.count, x.first, x.last);
    }
    if (f.air.ysfProof.count) {
      auto &x = f.air.ysfProof;
      add(7, x.count, x.first, x.last);
    }
    if (f.air.dstarProof.count) {
      auto &x = f.air.dstarProof;
      add(8, x.count, x.first, x.last);
    }
    if (f.balloons)
      for (unsigned i = 0; i < f.balloons->count; ++i) {
        auto b = f.balloons->proofs[i];
        add(16 + b.kind + (b.image ? 4 : 0), 1, b.through, b.through);
      }
    capacity(e, records, n);
    if (n)
      e->SetLongArrayRegion(records, 0, n, fields.data());
    if (f.weather) {
      auto &b = *f.weatherBatch;
      capacity(e, values, b.count);
      capacity(e, meta, 4);
      const jint m[]{1, b.count, b.firstOffset, b.stride};
      e->SetIntArrayRegion(meta, 0, 4, m);
      if (b.count)
        e->SetShortArrayRegion(values, 0, b.count, b.values[0].data());
    }
    return n / 4;
  });
}
extern "C" JNIEXPORT jint JNICALL ID(box)(JNIEnv *e, jobject, jlong h,
                                          jfloatArray powers, jfloatArray noise,
                                          jdoubleArray info) {
  return checked(e, [&]() -> jint {
    auto &b = *req(h).front.box;
    capacity(e, powers, b.count);
    capacity(e, noise, b.count);
    capacity(e, info, 2);
    e->SetFloatArrayRegion(powers, 0, b.count, b.energy.data());
    e->SetFloatArrayRegion(noise, 0, b.count, b.noise.data());
    const jdouble summary[]{b.stepMs(), b.obw()};
    e->SetDoubleArrayRegion(info, 0, 2, summary);
    return b.count;
  });
}
extern "C" JNIEXPORT void JNICALL ID(noiseCalibration)(JNIEnv *e, jobject,
                                                       jlong h,
                                                       jdoubleArray values) {
  checked(e, [&] {
    capacity(e, values, 2);
    const auto &cal = req(h).front.noiseCalibration;
    const jdouble result[]{cal.scale, cal.guardHz};
    e->SetDoubleArrayRegion(values, 0, 2, result);
    return true;
  });
}
extern "C" JNIEXPORT jlong JNICALL ID(signal)(JNIEnv *, jobject, jlong h) {
  return reinterpret_cast<jlong>(&req(h).tap->signal);
}
extern "C" JNIEXPORT jlong JNICALL ID(epoch)(JNIEnv *, jobject, jlong h) {
  return req(h).tap->epoch();
}
extern "C" JNIEXPORT jboolean JNICALL ID(current)(JNIEnv *, jobject, jlong h,
                                                  jlong epoch) {
  return req(h).tap->current(epoch);
}
extern "C" JNIEXPORT jboolean JNICALL ID(reached)(JNIEnv *, jobject, jlong h,
                                                  jint gen, jlong end) {
  return req(h).tap->reached(gen, end);
}
extern "C" JNIEXPORT void JNICALL ID(retire)(JNIEnv *, jobject, jlong h) {
  req(h).tap->retire();
}
extern "C" JNIEXPORT jboolean JNICALL ID(detach)(JNIEnv *, jobject, jlong h) {
  auto &r = req(h);
  if (!r.detached)
    r.detached = r.pool.detach(r.ticket, std::chrono::milliseconds(500)) ==
                 IqPool::Completion::Complete;
  return r.detached;
}
extern "C" JNIEXPORT void JNICALL ID(close)(JNIEnv *, jobject, jlong h) {
  delete reinterpret_cast<Request *>(h);
}

extern "C" JNIEXPORT jint JNICALL
Java_dev_carpathian_sdr_core_signalid_DmrBurstProof_check(JNIEnv *env, jobject,
                                                          jbyteArray wire) {
  if (env->GetArrayLength(wire) != 132)
    return 0;
  std::array<jbyte, 132> dibits{};
  env->GetByteArrayRegion(wire, 0, 132, dibits.data());
  unsigned char slot[20]{};
  uint8_t air[196]{};
  for (int i = 0; i < 20; ++i)
    slot[i] = (dibits[(i < 10 ? 49 : 73) + i / 2] >> (1 - i % 2)) & 1;
  // Golay tables become read-only after construction. decode() mutates only its
  // input.
  static DSDcc::Golay_20_8 golay;
  if (!golay.decode(slot))
    return 0;
  const int type = slot[4] * 8 + slot[5] * 4 + slot[6] * 2 + slot[7];
  if (type != 1 && type != 2 && type != 3 && type != 6)
    return 0;
  for (int i = 0; i < 196; ++i)
    air[i] = (dibits[(i < 98 ? 0 : 34) + i / 2] >> (1 - i % 2)) & 1;
  std::array<uint8_t, 12> p{};
  if (!zare::framing::dmrDataPayload(air, p))
    return 0;
  if (type < 3)
    return zare::framing::dmrFullLc(p, type, false) ? type : 0;
  const uint16_t received = (p[10] << 8) | p[11];
  const auto mask = type == 3 ? 0xa5a5 : 0xcccc;
  return received == (zare::framing::dmrDataCrc(p.data(), 10) ^ mask) ? type
                                                                      : 0;
}

// Inspector-owned frontend. No pool, service, protocol flags or wall-clock pacing.
namespace {
struct FileChannel {
  Frontend front;
  std::array<uint8_t, 1024 * 8> wire;
  std::array<cf32, 1024> input;
  FileChannel(unsigned rate, int offset, unsigned width)
      : front(rate, 0, offset, rate, width, 0) {}
};
#define FILE_CHANNEL(x) Java_dev_carpathian_sdr_core_spectrogram_FileChannelNative_##x
}
extern "C" JNIEXPORT jlong JNICALL FILE_CHANNEL(open)(
    JNIEnv *e, jobject, jint rate, jint offset, jint width, jdoubleArray settings) {
  return checked(e, [&] {
    if (rate < int(Audio) || unsigned(rate) > input_rates::maximum ||
        width < 2500 || width > 40000 || 2LL * std::abs(int64_t(offset)) + width > rate)
      throw std::invalid_argument("Unusable recording bandwidth for this channel");
    capacity(e, settings, 3);
    auto r = std::make_unique<FileChannel>(rate, offset, width);
    const auto &f = r->front;
    jdouble values[] = {f.delaySamples(), f.noiseCalibration.scale, f.noiseCalibration.guardHz};
    e->SetDoubleArrayRegion(settings, 0, 3, values);
    return reinterpret_cast<jlong>(r.release());
  });
}
extern "C" JNIEXPORT jint JNICALL FILE_CHANNEL(push)(
    JNIEnv *e, jobject, jlong handle, jbyteArray bytes, jint count, jint stride,
    jfloatArray output) {
  return checked(e, [&]() -> jint {
    if (count <= 0 || count > 1024 || (stride != 2 && stride != 4 && stride != 8))
      throw std::invalid_argument("Invalid recording block");
    auto &r = *reinterpret_cast<FileChannel *>(handle);
    const auto size = count * stride;
    capacity(e, bytes, size);
    capacity(e, output, 4 * MaxAudio);
    e->GetByteArrayRegion(bytes, 0, size, reinterpret_cast<jbyte *>(r.wire.data()));
    auto *src = r.wire.data();
    auto *dst = r.input.data();
    const auto capacity = r.input.size();
    const auto ok = stride == 2 ? convertCu8(src, size, count, dst, capacity)
                  : stride == 4 ? convertCs16(src, size, count, dst, capacity)
                                : convertCf32(src, size, count, dst, capacity);
    if (!ok.valid) throw std::invalid_argument("Invalid recording samples");
    BlockMeta meta{};
    meta.count = count;
    r.front.process(dst,meta);
    e->SetFloatArrayRegion(output,0,4*r.front.count,r.front.channel.data());
    return jint(r.front.count);
  });
}
extern "C" JNIEXPORT void JNICALL FILE_CHANNEL(close)(JNIEnv *, jobject, jlong handle) {
  delete reinterpret_cast<FileChannel *>(handle);
}
