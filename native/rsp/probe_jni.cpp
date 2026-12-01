// SPDX-License-Identifier: GPL-3.0-or-later
#include "probe.h"
#include <jni.h>
#include <mutex>
using zare::rsp::Probe;
namespace {
std::mutex registryMutex;
std::shared_ptr<Probe> active;
uint64_t ticket = 0;
std::shared_ptr<Probe> lookup(jlong id) {
    std::lock_guard<std::mutex> lock(registryMutex);
    if (!active || uint64_t(id) != ticket) throw std::logic_error("Retired RSP probe handle");
    return active;
}
void fail(JNIEnv* e, const std::exception& x) {
    e->ThrowNew(e->FindClass("java/io/IOException"), x.what());
}
void stats(JNIEnv* e, jlongArray out, const Probe& p, const zare::rsp::Block* b = nullptr) {
    const auto length = out ? e->GetArrayLength(out) : 0;
    if (length < 20) throw std::invalid_argument("RSP metadata requires 20 longs");
    auto s = p.stats(); auto c = p.config();
    const auto startup = p.startupCounterGaps();
    const jlong values[] = {
        jlong(b ? b->first : 0), jlong(b ? b->count : 0), jlong(b ? b->flags : 0), c.rate, c.rate,
        jlong(s.packets), jlong(s.queued), jlong(s.droppedSamples), jlong(s.overflowEvents),
        jlong(s.counterGapSamples), jlong(s.unknownGaps), jlong(s.malformed), jlong(s.alignmentBytes),
        jlong(s.discardedSamples), jlong(s.highWater), jlong(s.processingNs), jlong(p.transferErrors()),
        jlong(p.initialDiscarded()), c.hz, jlong(p.ownerProcessingNs()), // unpack wall time, excluding waits/JNI/consumer
        jlong(startup), jlong(s.counterGapSamples - startup),
        jlong(s.counterGapEvents), jlong(s.counterGapsWithinTransfer), jlong(s.unknownCounterJumps),
        jlong(s.lastCounterGap >> 32), jlong(uint32_t(s.lastCounterGap)),
        p.autoIf().state, p.autoIf().confirmed, p.autoIf().commanded,
        jlong(p.autoIf().writes), jlong(p.autoIf().acks), jlong(p.autoIf().holds),
        p.tunerBandwidthHz()
    };
    const auto written = length >= 34 ? 34 : length >= 33 ? 33 : length >= 27 ? 27 : length >= 22 ? 22 : 20;
    e->SetLongArrayRegion(out, 0, written, values);
    // Optional on Start: verified profile, count, then (delivered Hz, IF filter Hz, delivered IQ bits).
    // Derive it from the same array used by Config::validate and startProtocol.
    constexpr jsize prefix = 34;
    constexpr jsize catalogSize = 2 + 3 * zare::rsp::acquisitionModes.size();
    if (length >= prefix + catalogSize && b && (b->flags & zare::rsp::Start)) {
        std::array<jlong, catalogSize> catalog{};
        catalog[0] = static_cast<jlong>(p.profile());
        catalog[1] = zare::rsp::acquisitionModes.size();
        size_t at = 2;
        for (const auto& mode : zare::rsp::acquisitionModes) {
            catalog[at++] = mode.rate;
            catalog[at++] = static_cast<jlong>(mode.filter) * 1000;
            catalog[at++] = mode.deliveredBits;
        }
        e->SetLongArrayRegion(out, prefix, catalogSize, catalog.data());
    }
}
}
extern "C" {
JNIEXPORT jlong JNICALL Java_dev_carpathian_sdr_rsp_NativeRsp_create(JNIEnv* e, jclass) {
    try {
        std::lock_guard<std::mutex> lock(registryMutex);
        if (active) throw std::logic_error("Another RSP probe owns the device session");
        active = std::make_shared<Probe>(); return jlong(++ticket);
    } catch (const std::exception& x) { fail(e, x); return 0; }
}
JNIEXPORT void JNICALL Java_dev_carpathian_sdr_rsp_NativeRsp_open(JNIEnv* e, jclass, jlong id, jint fd,
    jint profile, jint rate, jlong hz, jint lna, jint gr) {
    try { lookup(id)->open(fd, zare::rsp::Profile(profile), {rate, hz, lna, gr}); }
    catch (const std::exception& x) { fail(e, x); }
}
JNIEXPORT void JNICALL Java_dev_carpathian_sdr_rsp_NativeRsp_openFm(JNIEnv* e, jclass, jlong id, jint fd,
    jint profile, jint rate, jlong hz, jint lna, jint gr, jboolean biasT) {
    try { lookup(id)->openFm(fd, zare::rsp::Profile(profile), {rate, hz, lna, gr}, biasT != JNI_FALSE); }
    catch (const std::exception& x) { fail(e, x); }
}
JNIEXPORT void JNICALL Java_dev_carpathian_sdr_rsp_NativeRsp_openWithAutoIf(JNIEnv* e, jclass, jlong id, jint fd,
    jint profile, jint rate, jlong hz, jint lna, jint gr, jboolean autoIf) {
    try { lookup(id)->open(fd, zare::rsp::Profile(profile), {rate, hz, lna, gr, autoIf != JNI_FALSE}); }
    catch (const std::exception& x) { fail(e, x); }
}
JNIEXPORT void JNICALL Java_dev_carpathian_sdr_rsp_NativeRsp_uploadFirmware(JNIEnv* e, jclass, jlong id, jint fd, jint profile) {
    try { lookup(id)->uploadFirmware(fd, zare::rsp::Profile(profile)); }
    catch (const std::exception& x) { fail(e, x); }
}
JNIEXPORT jint JNICALL Java_dev_carpathian_sdr_rsp_NativeRsp_read(JNIEnv* e, jclass, jlong id, jbyteArray bytes, jlongArray meta) {
    try {
        if (!bytes || e->GetArrayLength(bytes) < jsize(zare::rsp::maxComplex * 4) || !meta || e->GetArrayLength(meta) < 20)
            throw std::invalid_argument("Invalid RSP block buffers");
        auto p = lookup(id); zare::rsp::Block b;
        bool got = p->read(b); stats(e, meta, *p, got ? &b : nullptr);
        if (got) e->SetByteArrayRegion(bytes, 0, jint(b.count * 4), reinterpret_cast<jbyte*>(b.bytes.data()));
        return got ? jint(b.count * 4) : 0;
    } catch (const std::exception& x) { fail(e, x); return -1; }
}
JNIEXPORT void JNICALL Java_dev_carpathian_sdr_rsp_NativeRsp_configure(JNIEnv* e, jclass, jlong id,
    jint rate, jlong hz, jint lna, jint gr) {
    try { lookup(id)->configure({rate, hz, lna, gr}); }
    catch (const std::exception& x) { fail(e, x); }
}
JNIEXPORT void JNICALL Java_dev_carpathian_sdr_rsp_NativeRsp_configureWithAutoIf(JNIEnv* e, jclass, jlong id,
    jint rate, jlong hz, jint lna, jint gr, jboolean autoIf) {
    try { lookup(id)->configure({rate, hz, lna, gr, autoIf != JNI_FALSE}); }
    catch (const std::exception& x) { fail(e, x); }
}
JNIEXPORT void JNICALL Java_dev_carpathian_sdr_rsp_NativeRsp_cancel(JNIEnv*, jclass, jlong id) {
    std::lock_guard<std::mutex> lock(registryMutex);
    if (active && uint64_t(id) == ticket) active->cancel();
}
JNIEXPORT void JNICALL Java_dev_carpathian_sdr_rsp_NativeRsp_close(JNIEnv* e, jclass, jlong id, jlongArray meta) {
    try {
        std::shared_ptr<Probe> p;
        { std::lock_guard<std::mutex> lock(registryMutex);
          if (!active || uint64_t(id) != ticket) return;
          p = active; }
        p->close(); // owner only; context survives any concurrent cancellation
        { std::lock_guard<std::mutex> lock(registryMutex);
          if (active == p) active.reset(); }
        // Diagnostic output must not keep an already closed session registered.
        if (meta) stats(e, meta, *p);
    } catch (const std::exception& x) { fail(e, x); }
}
}

extern "C" JNIEXPORT jint JNICALL Java_dev_carpathian_sdr_rsp_NativeRsp_preview(JNIEnv* e,jclass,jlong id,jbyteArray input,jint count,jint flags,jfloatArray pcm,jfloatArray spectrum) {
    try {
        if(!input||count<0||count>16128||count%4||e->GetArrayLength(input)<count||!pcm||e->GetArrayLength(pcm)<101||!spectrum||e->GetArrayLength(spectrum)!=1024)throw std::invalid_argument("Invalid preview arrays");
        auto p=lookup(id);auto& dsp=p->preview();
        if(p->config().rate!=2000000)throw std::invalid_argument("RSP FM preview requires 2.000 MS/s");
        if(flags)dsp.reset();
        std::array<uint8_t,16128> bytes{};std::array<float,101> samples{};
        e->GetByteArrayRegion(input,0,count,reinterpret_cast<jbyte*>(bytes.data()));if(e->ExceptionCheck())return 0;
        int n=dsp.process(bytes.data(),count,samples.data(),101);
        e->SetFloatArrayRegion(pcm,0,n,samples.data());e->SetFloatArrayRegion(spectrum,0,1024,dsp.spectrum.data());return n;
    }catch(const std::exception& x){fail(e,x);return 0;}
}
