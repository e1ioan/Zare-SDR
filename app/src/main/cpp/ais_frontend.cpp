#include "pool/iq_convert.h"
#include "consumers/ais_channelizer.h"
#include <jni.h>

namespace {
using namespace sdr::ais_detail;
using Frontend = Bank;
}
extern "C" JNIEXPORT jlong JNICALL Java_dev_carpathian_sdr_core_decoders_ais_NativeAisFrontend_createV2(JNIEnv*,jobject,jint rate,jlong center) {
    if(!accepts(rate,center))return 0;
    try {return reinterpret_cast<jlong>(new Frontend(rate,center));}catch(...){return 0;}
}
extern "C" JNIEXPORT void JNICALL Java_dev_carpathian_sdr_core_decoders_ais_NativeAisFrontend_processNativeV2(JNIEnv* env,jobject,jlong handle,jbyteArray bytes,jint count,jobjectArray levels,jobjectArray offsets,jintArray counts,jbyteArray recovered) {
    if(!recovered || env->GetArrayLength(recovered)<kRecoveryTransferBytes || !handle || count<1 || count>kMaxComplex || env->GetArrayLength(bytes)<2*count) {
        env->ThrowNew(env->FindClass("java/lang/IllegalArgumentException"),"Invalid native AIS input");return;
    }
    auto* bank=reinterpret_cast<Frontend*>(handle);
    std::array<jbyte,2*kMaxComplex> input;
    env->GetByteArrayRegion(bytes,0,2*count,input.data());
    if(env->ExceptionCheck())return;
    bank->beginBlock();
    std::array<sdr::cf32, 1024> normalized;
    for (int first = 0; first < count;) {
        const int copied = std::min(count - first, 1024);
        sdr::convertCu8(reinterpret_cast<const uint8_t*>(input.data() + 2 * first),
                        copied * 2, copied, normalized.data(), normalized.size());
        for (int n = 0; n < copied; ++n) {
            bank->push(normalized[n].real(), normalized[n].imag(), first + n);
        }
        first += copied;
    }
    std::array<jint,2> sizes{};
    for(int c=0;c<2;c++) {
        auto output=static_cast<jbooleanArray>(env->GetObjectArrayElement(levels,c));
        if(!output)return;
        auto indices=static_cast<jintArray>(env->GetObjectArrayElement(offsets,c));
        if(!indices){env->DeleteLocalRef(output);return;}
        auto& channel=bank->channels[c];sizes[c]=channel.count;
        env->SetBooleanArrayRegion(output,0,channel.count,channel.levels.data());
        env->SetIntArrayRegion(indices,0,channel.count,channel.offsets.data());
        env->DeleteLocalRef(output);env->DeleteLocalRef(indices);
        if(env->ExceptionCheck())return;
    }
    env->SetIntArrayRegion(counts,0,2,sizes.data());
    std::array<uint8_t,kRecoveryTransferBytes> recovery{};
    encodeRecovery(bank->channels,recovery.data());
    env->SetByteArrayRegion(recovered,0,recovery.size(),reinterpret_cast<const jbyte*>(recovery.data()));
}
extern "C" JNIEXPORT void JNICALL Java_dev_carpathian_sdr_core_decoders_ais_NativeAisFrontend_destroy(JNIEnv*,jobject,jlong handle) {delete reinterpret_cast<Frontend*>(handle);}

extern "C" JNIEXPORT void JNICALL Java_dev_carpathian_sdr_core_decoders_ais_NativeAisFrontend_finishRecoveryV2(
    JNIEnv* env,jobject,jlong handle,jbyteArray output) {
    if(!handle || !output || env->GetArrayLength(output)<kRecoveryTransferBytes) {
        env->ThrowNew(env->FindClass("java/lang/IllegalArgumentException"),"Invalid AIS recovery tail");return;
    }
    auto* bank=reinterpret_cast<Frontend*>(handle);bank->finishRecovery();
    std::array<uint8_t,kRecoveryTransferBytes> recovery{};encodeRecovery(bank->channels,recovery.data());
    env->SetByteArrayRegion(output,0,recovery.size(),reinterpret_cast<const jbyte*>(recovery.data()));
}
