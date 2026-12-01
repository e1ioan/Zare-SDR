#include "pool/iq_convert.h"
#include "consumers/ism_envelope.h"
#include <jni.h>

namespace {
using namespace sdr::ism_detail;

struct Frontend {
    Envelope envelope;
    PulseBatch output;
    bool initialized = false;

    explicit Frontend(int rate) : envelope(rate) {}
};
}

extern "C" JNIEXPORT jlong JNICALL Java_dev_carpathian_sdr_core_decoders_ism_NativeIsmFrontend_create(JNIEnv*,jobject,jint rate) {
    if(!acceptsRate(rate))return 0;
    try {return reinterpret_cast<jlong>(new Frontend(rate));}catch(...){return 0;}
}
extern "C" JNIEXPORT jint JNICALL Java_dev_carpathian_sdr_core_decoders_ism_NativeIsmFrontend_processNative(JNIEnv* env,jobject,jlong handle,jbyteArray bytes,jint count,jlong first,jintArray types,jdoubleArray highs,jdoubleArray gaps,jintArray offsets) {
    if(!handle || count<1 || count>kMaxComplex || first<0 || first>INT64_MAX/2-count || env->GetArrayLength(bytes)<2*count ||
        env->GetArrayLength(types)<kMaxEvents || env->GetArrayLength(highs)<kMaxEvents || env->GetArrayLength(gaps)<kMaxEvents || env->GetArrayLength(offsets)<kMaxEvents) {
        env->ThrowNew(env->FindClass("java/lang/IllegalArgumentException"),"Invalid native ISM input");return 0;
    }
    auto* state=reinterpret_cast<Frontend*>(handle);
    if(!state->initialized){state->envelope.reset(first);state->initialized=true;}
    std::array<jbyte,2*kMaxComplex> input;
    env->GetByteArrayRegion(bytes,0,2*count,input.data());
    if(env->ExceptionCheck())return 0;
    auto& out = state->output;
    out.count = 0;
    std::array<sdr::cf32, 1024> normalized;
    for (int at = 0; at < count;) {
        const int copied = std::min(count - at, 1024);
        sdr::convertCu8(reinterpret_cast<const uint8_t*>(input.data() + 2 * at),
                        copied * 2, copied, normalized.data(), normalized.size());
        for (int n = 0; n < copied; ++n) {
            state->envelope.push(normalized[n].real(), normalized[n].imag(),
                                 first + at + n, at + n, out);
        }
        at += copied;
    }
    env->SetIntArrayRegion(types, 0, out.count, out.types.data());
    if (env->ExceptionCheck()) return 0;
    env->SetDoubleArrayRegion(highs, 0, out.count, out.highs.data());
    if (env->ExceptionCheck()) return 0;
    env->SetDoubleArrayRegion(gaps, 0, out.count, out.gaps.data());
    if (env->ExceptionCheck()) return 0;
    env->SetIntArrayRegion(offsets, 0, out.count, out.offsetsComplex.data());
    return out.count;
}
extern "C" JNIEXPORT void JNICALL Java_dev_carpathian_sdr_core_decoders_ism_NativeIsmFrontend_destroy(JNIEnv*,jobject,jlong handle) {delete reinterpret_cast<Frontend*>(handle);}
