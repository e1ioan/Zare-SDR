#include <jni.h>
#include <memory>

#include "acars_channel_bank.h"
#include "pool/iq_convert.h"

namespace {
using namespace sdr::acars_detail;

struct Frontend {
    ChannelBank bank;
    uint32_t channels = 0;
    std::array<sdr::cf32, sdr::kMaxIqComplex> input;

    Frontend(int rate, int64_t center, const int64_t* frequencies, uint32_t count)
        : channels(count) {
        bank.reset(rate, center, frequencies, count);
    }
};
}

extern "C" JNIEXPORT jlong JNICALL
Java_dev_carpathian_sdr_core_decoders_acars_NativeAcarsFrontend_create(
    JNIEnv* env, jobject, jint rate, jlong center, jlongArray frequencies) {
    if (!sdr::input_rates::acarsRate(rate)) return 0;
    const int count = env->GetArrayLength(frequencies);
    if (count < 1 || count > int(kMaxChannels)) return 0;
    std::array<jlong, kMaxChannels> javaFrequencies{};
    env->GetLongArrayRegion(frequencies, 0, count, javaFrequencies.data());
    if (env->ExceptionCheck()) return 0;
    std::array<int64_t, kMaxChannels> values{};
    for (int i = 0; i < count; ++i) values[i] = javaFrequencies[i];
    try {
        return reinterpret_cast<jlong>(new Frontend(rate, center, values.data(), count));
    } catch (...) {
        return 0;
    }
}

extern "C" JNIEXPORT void JNICALL
Java_dev_carpathian_sdr_core_decoders_acars_NativeAcarsFrontend_processNative(
    JNIEnv* env, jobject, jlong handle, jbyteArray bytes, jint count,
    jobjectArray output, jintArray counts) {
    if (!handle || !bytes || count < 1 || count > int(sdr::kMaxIqComplex) ||
        env->GetArrayLength(bytes) < 2 * count) {
        env->ThrowNew(env->FindClass("java/lang/IllegalArgumentException"), "Invalid native ACARS input");
        return;
    }
    auto& state = *reinterpret_cast<Frontend*>(handle);
    std::array<jbyte, 2 * sdr::kMaxIqComplex> raw;
    env->GetByteArrayRegion(bytes, 0, count * 2, raw.data());
    if (env->ExceptionCheck()) return;
    sdr::convertCu8(reinterpret_cast<const uint8_t*>(raw.data()), 2 * count, count,
                    state.input.data(), state.input.size());

    std::array<jint, kMaxChannels> sizes{};
    std::array<float, sdr::kMaxIqComplex> pcm;
    for (uint32_t c = 0; c < state.channels; ++c) {
        sizes[c] = state.bank.process(c, state.input.data(), count, pcm.data());
        auto dest = static_cast<jfloatArray>(env->GetObjectArrayElement(output, c));
        if (!dest) return;
        env->SetFloatArrayRegion(dest, 0, sizes[c], pcm.data());
        env->DeleteLocalRef(dest);
        if (env->ExceptionCheck()) return;
    }
    env->SetIntArrayRegion(counts, 0, state.channels, sizes.data());
}

extern "C" JNIEXPORT void JNICALL
Java_dev_carpathian_sdr_core_decoders_acars_NativeAcarsFrontend_destroy(
    JNIEnv*, jobject, jlong handle) {
    delete reinterpret_cast<Frontend*>(handle);
}
