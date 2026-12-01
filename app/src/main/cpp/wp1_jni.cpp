#include <jni.h>
#include "../../../../native/common/input_rates.h"

#include "consumers/spectrum_consumer.h"
#include "consumers/vfo_consumer.h"
#include "pool/iq_pool.h"

#include <array>
#include <chrono>
#include <memory>
#include <stdexcept>

namespace {
using namespace sdr;

VfoSettings settingsFor(jint mode, jint offset, jint bandwidth, jboolean agc, jfloat squelch) {
    VfoMode vfoMode;
    switch (mode) {
        case 0: return {VfoMode::Wfm, double(offset), 200000, false, -120};
        case 1: vfoMode = VfoMode::Nfm; break;
        case 2: vfoMode = VfoMode::Am; break;
        case 3: vfoMode = VfoMode::Usb; break;
        case 4: vfoMode = VfoMode::Lsb; break;
        default: throw std::invalid_argument("Unsupported pooled VFO mode");
    }
    return {vfoMode, double(offset), uint32_t(bandwidth), bool(agc), squelch};
}

struct Stream {
    const int rate;
    const IqPool::Config config;
    const std::shared_ptr<VfoConsumer> vfo;
    const std::shared_ptr<SpectrumConsumer> spectrum = std::make_shared<SpectrumConsumer>();
    IqPool pool;
    std::array<uint8_t, 16384 * 8> ingress{};
    IqPool::Handle vfoHandle{}, spectrumHandle{};

    Stream(int rate, int blockComplex, jlong center, VfoSettings settings)
        : rate(rate),
          config(IqPool::Config::forDepth(rate, blockComplex, std::chrono::milliseconds(150))),
          vfo(std::make_shared<VfoConsumer>(
              center + static_cast<int64_t>(settings.offsetHz), 0, settings, config.slots, uint32_t(rate))),
          pool(config) {
        const auto audio = pool.attach(vfo);
        const auto display = pool.attach(spectrum);
        if (audio.status != IqPool::AttachStatus::Attached ||
            display.status != IqPool::AttachStatus::Attached)
            throw std::runtime_error("Cannot attach WP1 consumers");
        vfoHandle = audio.handle;
        spectrumHandle = display.handle;
    }
};

Stream& stream(jlong handle) {
    if (!handle) throw std::invalid_argument("Closed WP1 stream");
    return *reinterpret_cast<Stream*>(handle);
}

void fail(JNIEnv* env, const std::exception& error) {
    if (!env->ExceptionCheck())
        env->ThrowNew(env->FindClass("java/lang/IllegalStateException"), error.what());
}

void requireCapacity(JNIEnv* env, jarray array, jsize minimum) {
    if (!array || env->GetArrayLength(array) < minimum)
        throw std::invalid_argument("WP1 transfer buffer too small");
}
}  // namespace

sdr::IqPool& wp1IqPool(jlong handle) {
    return stream(handle).pool;
}

uint32_t wp1SourceRate(jlong handle) { return stream(handle).rate; }

sdr::IqPool& wp1PoolForAcars(jlong handle) {
    return stream(handle).pool;
}

sdr::IqPool& wp1PoolForDmr(jlong handle) {
    return stream(handle).pool;
}

uint32_t wp1AcarsQueueBlocks(jlong handle) {
    return stream(handle).config.retainedBlocks;
}

extern "C" JNIEXPORT jlong JNICALL Java_dev_carpathian_sdr_Wp1Native_open(
    JNIEnv* env, jobject, jint rate, jint blockComplex, jlong center, jint mode, jint offset,
    jint bandwidth, jboolean agc, jfloat squelch) {
    try {
        if (center <= 0 || blockComplex <= 0 ||
            rate < int(sdr::rate_conversion::minClock) || rate > int(sdr::rate_conversion::maxClock))
            throw std::invalid_argument("Unsupported WP1 input configuration");
        return reinterpret_cast<jlong>(
            new Stream(rate, blockComplex, center, settingsFor(mode, offset, bandwidth, agc, squelch)));
    } catch (const std::exception& e) { fail(env, e); return 0; }
}

extern "C" JNIEXPORT jlong JNICALL Java_dev_carpathian_sdr_Wp1Native_configure(
    JNIEnv* env, jobject, jlong handle, jint generation, jint mode, jint offset, jint bandwidth,
    jboolean agc, jfloat squelch) {
    try {
        if (generation < 0) throw std::invalid_argument("Invalid WP1 generation");
        const auto revision = stream(handle).vfo->configure(
            generation, settingsFor(mode, offset, bandwidth, agc, squelch));
        if (!revision) throw std::invalid_argument("Pooled VFO configuration rejected");
        return static_cast<jlong>(revision);
    } catch (const std::exception& e) { fail(env, e); return 0; }
}

extern "C" JNIEXPORT jboolean JNICALL Java_dev_carpathian_sdr_Wp1Native_trackOffset(
    JNIEnv* env, jobject, jlong handle, jint generation, jlong revision, jint offset) {
    try {
        if (generation < 0 || revision <= 0) return false;
        return stream(handle).vfo->trackOffset(generation, revision, offset);
    } catch (const std::exception& e) { fail(env, e); return false; }
}

extern "C" JNIEXPORT jboolean JNICALL Java_dev_carpathian_sdr_Wp1Native_pushSlice(
    JNIEnv* env, jobject, jlong handle, jbyteArray bytes, jint offset, jint complexCount,
    jint stride, jlong first, jlong center, jint generation, jboolean gap) {
    try {
        auto& s = stream(handle);
        if (complexCount <= 0 || uint32_t(complexCount) > s.config.maxComplex ||
            (stride != 2 && stride != 4 && stride != 8) || offset < 0 ||
            first < 0 || center <= 0 || generation < 0)
            throw std::invalid_argument("Invalid IQ block");
        const jint byteCount = complexCount * stride;
        requireCapacity(env, bytes, byteCount);
        if (offset > env->GetArrayLength(bytes) - byteCount)
            throw std::invalid_argument("IQ slice outside buffer");
        env->GetByteArrayRegion(bytes, offset, byteCount, reinterpret_cast<jbyte*>(s.ingress.data()));
        if (env->ExceptionCheck()) return false;
        const InputMeta input{uint64_t(first), uint32_t(s.rate), center, uint32_t(generation), bool(gap)};
        auto result = stride == 2 ? s.pool.pushCu8(s.ingress.data(), byteCount, complexCount, input)
                    : stride == 4 ? s.pool.pushCs16(s.ingress.data(), byteCount, complexCount, input)
                                  : s.pool.pushCf32(s.ingress.data(), byteCount, complexCount, input);
        if (result == IqPool::Push::Published) return true;
        if (result == IqPool::Push::Exhausted) return false;
        throw std::invalid_argument("WP1 IQ clock or format rejected");
    } catch (const std::exception& e) { fail(env, e); return false; }
}

// Keep the original CU8/CS16 host ABI; both entry points use the same ingress.
extern "C" JNIEXPORT jboolean JNICALL Java_dev_carpathian_sdr_Wp1Native_push(
    JNIEnv* env, jobject obj, jlong handle, jbyteArray bytes, jint count, jboolean cs16,
    jlong first, jlong center, jint generation, jboolean gap) {
    return Java_dev_carpathian_sdr_Wp1Native_pushSlice(env, obj, handle, bytes, 0, count,
        cs16 ? 4 : 2, first, center, generation, gap);
}

extern "C" JNIEXPORT jint JNICALL Java_dev_carpathian_sdr_Wp1Native_readPcm(
    JNIEnv* env, jobject, jlong handle, jint generation, jlong revision,
    jfloatArray raw, jfloatArray playback, jlongArray metadata) {
    try {
        requireCapacity(env, raw, kAmPcmMax);
        requireCapacity(env, playback, kAmPcmMax);
        requireCapacity(env, metadata, 5);
        VfoPcmBlock block;
        if (!stream(handle).vfo->read(generation, revision, block)) return 0;
        const jlong values[]{jlong(block.boundary.epoch), jlong(block.firstPcm),
                             jlong(block.revision), jlong(block.levelDbfs * 10),
                             jlong(block.squelchOpen)};
        env->SetFloatArrayRegion(raw, 0, block.count, block.raw.data());
        if (env->ExceptionCheck()) return 0;
        env->SetFloatArrayRegion(playback, 0, block.count, block.playback.data());
        if (env->ExceptionCheck()) return 0;
        env->SetLongArrayRegion(metadata, 0, 5, values);
        return block.count;
    } catch (const std::exception& e) { fail(env, e); return 0; }
}

extern "C" JNIEXPORT jint JNICALL Java_dev_carpathian_sdr_Wp1Native_readMpx(
    JNIEnv* env, jobject, jlong handle, jint generation, jlong revision,
    jfloatArray mpx, jlongArray metadata) {
    try {
        requireCapacity(env, mpx, kVfoMpxMax);
        requireCapacity(env, metadata, 3);
        VfoMpxBlock block;
        if (!stream(handle).vfo->readMpx(generation, revision, block)) return 0;
        const jlong values[]{jlong(block.boundary.epoch), jlong(block.revision), jlong(block.first)};
        env->SetFloatArrayRegion(mpx, 0, block.count, block.samples.data());
        if (env->ExceptionCheck()) return 0;
        env->SetLongArrayRegion(metadata, 0, 3, values);
        return block.count;
    } catch (const std::exception& e) { fail(env, e); return 0; }
}

extern "C" JNIEXPORT jlong JNICALL Java_dev_carpathian_sdr_Wp1Native_mpxDrops(
    JNIEnv* env, jobject, jlong handle) {
    try { return jlong(stream(handle).vfo->mpxDrops()); }
    catch (const std::exception& e) { fail(env, e); return 0; }
}

extern "C" JNIEXPORT jdouble JNICALL Java_dev_carpathian_sdr_Wp1Native_readSpectrum(
    JNIEnv* env, jobject, jlong handle, jint generation, jlong sequence, jfloatArray bins,
    jlongArray metadata) {
    try {
        requireCapacity(env, bins, FFT_SIZE);
        requireCapacity(env, metadata, 4);
        SpectrumFrame frame;
        if (!stream(handle).spectrum->readLatest(generation, sequence, frame)) return 0;
        const jlong values[]{jlong(frame.sequence), jlong(frame.source.end), frame.centerHz,
                             jlong(frame.boundary.epoch)};
        env->SetFloatArrayRegion(bins, 0, FFT_SIZE, frame.dbfs.data());
        if (env->ExceptionCheck()) return 0;
        env->SetLongArrayRegion(metadata, 0, 4, values);
        return frame.effectiveAverages;
    } catch (const std::exception& e) { fail(env, e); return 0; }
}

extern "C" JNIEXPORT jlong JNICALL Java_dev_carpathian_sdr_Wp1Native_waitSignal(
    JNIEnv* env, jobject, jlong handle) {
    try {
        return reinterpret_cast<jlong>(&stream(handle).vfo->outputSignal());
    } catch (const std::exception& e) { fail(env, e); return 0; }
}

extern "C" JNIEXPORT jlong JNICALL Java_dev_carpathian_sdr_Wp1Native_epoch(
    JNIEnv* env, jobject, jlong handle, jboolean audio) {
    try {
        auto& s = stream(handle);
        return audio ? s.vfo->epoch() : s.spectrum->epoch();
    } catch (const std::exception& e) { fail(env, e); return 0; }
}

extern "C" JNIEXPORT jboolean JNICALL Java_dev_carpathian_sdr_Wp1Native_snapshot(
    JNIEnv* env, jobject, jlong handle, jlongArray output) {
    try {
        requireCapacity(env, output, 16);
        auto& s = stream(handle);
        const auto p = s.pool.producerStats();
        const auto a = s.pool.consumerStats(s.vfoHandle);
        const auto f = s.pool.consumerStats(s.spectrumHandle);
        if (!p || !a || !f) return false;
        const auto pcm = s.vfo->stats();
        const jlong values[]{
            s.config.retainedBlocks, s.config.slots, jlong(p->publishedBlocks),
            jlong(p->droppedIncomingBlocks), jlong(p->droppedIncomingSamples), jlong(a->blocks),
            jlong(a->skippedBlocks), jlong(a->samples), jlong(f->skippedBlocks), jlong(f->samples),
            a->workerCpuNs ? jlong(*a->workerCpuNs) : -1,
            f->workerCpuNs ? jlong(*f->workerCpuNs) : -1,
            jlong(pcm.outputDroppedPcm), jlong(pcm.staleOutputBlocks),
            jlong(a->callbackFailures + f->callbackFailures),
            jlong(pcm.unconfiguredInputBlocks + pcm.unsupportedRateBlocks + pcm.outOfSpanBlocks)};
        env->SetLongArrayRegion(output, 0, 16, values);
        return !env->ExceptionCheck();
    } catch (const std::exception& e) { fail(env, e); return false; }
}

extern "C" JNIEXPORT jlongArray JNICALL Java_dev_carpathian_sdr_Wp1Native_rateCounters(
    JNIEnv* env, jobject, jlong handle) {
    auto& pool = stream(handle).pool;
    const auto producer = pool.producerStats();
    if (!producer) return nullptr;
    const jlong values[] = {jlong(producer->publishedBlocks), jlong(producer->droppedIncomingSamples),
                            jlong(pool.skippedReaderBlocks())};
    auto result = env->NewLongArray(3);
    if (result) env->SetLongArrayRegion(result, 0, 3, values);
    return result;
}

extern "C" JNIEXPORT void JNICALL Java_dev_carpathian_sdr_Wp1Native_close(
    JNIEnv*, jobject, jlong handle) {
    // Called once by acquisition cleanup after producer and both readers retire.
    delete reinterpret_cast<Stream*>(handle);
}
