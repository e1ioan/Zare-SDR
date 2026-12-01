#include "pool/iq_convert.h"
#include "consumers/rs41_discriminator.h"
#include <array>
#include <jni.h>

namespace {
using namespace sdr::rs41_detail;

struct Frontend {
    Discriminator discriminator;
    explicit Frontend(int rate) : discriminator(rate) {}
};
}

extern "C" JNIEXPORT jlong JNICALL Java_dev_carpathian_sdr_core_decoders_rs41_NativeRs41Frontend_create(JNIEnv*,jobject,jint rate) {
    if(!acceptsRate(rate))return 0;
    try {return reinterpret_cast<jlong>(new Frontend(rate));}catch(...){return 0;}
}
extern "C" JNIEXPORT jint JNICALL Java_dev_carpathian_sdr_core_decoders_rs41_NativeRs41Frontend_processNative(JNIEnv* env,jobject,jlong handle,jbyteArray bytes,jint count,jdoubleArray samples,jintArray offsets) {
    if(!handle || count<1 || count>kMaxComplex || env->GetArrayLength(bytes)<2*count || env->GetArrayLength(samples)<kMaxDiscriminator || env->GetArrayLength(offsets)<kMaxDiscriminator) {
        env->ThrowNew(env->FindClass("java/lang/IllegalArgumentException"),"Invalid native RS41 input");return 0;
    }
    auto* state=reinterpret_cast<Frontend*>(handle);
    std::array<jbyte,2*kMaxComplex> input;
    std::array<jdouble,kMaxDiscriminator> output;
    std::array<jint,kMaxDiscriminator> indices;
    env->GetByteArrayRegion(bytes,0,2*count,input.data());
    if(env->ExceptionCheck())return 0;
    int size=0;
    std::array<sdr::cf32, 1024> normalized;
    for (int first = 0; first < count;) {
        const int copied = std::min(count - first, 1024);
        sdr::convertCu8(reinterpret_cast<const uint8_t*>(input.data() + 2 * first),
                        copied * 2, copied, normalized.data(), normalized.size());
        for (int n = 0; n < copied; ++n) {
            double value;
            if (state->discriminator.push(normalized[n].real(), normalized[n].imag(), value)) {
                output[size] = value;
                indices[size++] = first + n;
            }
        }
        first += copied;
    }
    env->SetDoubleArrayRegion(samples,0,size,output.data());
    if(env->ExceptionCheck())return 0;
    env->SetIntArrayRegion(offsets,0,size,indices.data());
    return size;
}
extern "C" JNIEXPORT void JNICALL Java_dev_carpathian_sdr_core_decoders_rs41_NativeRs41Frontend_destroy(JNIEnv*,jobject,jlong handle) {delete reinterpret_cast<Frontend*>(handle);}
